package com.netcam.pro.codec

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.netcam.pro.data.VideoCodec

class EncodedVideo(val data: ByteArray, val ptsUs: Long, val key: Boolean)

/** Splits an Annex-B buffer (00 00 01 / 00 00 00 01 start codes) into raw NAL units. */
object AnnexB {
    fun split(d: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>() // index of first byte after a start code
        var i = 0
        while (i + 2 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) { starts += i + 3; i += 3 }
            else i++
        }
        val out = ArrayList<ByteArray>()
        for ((n, s) in starts.withIndex()) {
            var e = if (n + 1 < starts.size) starts[n + 1] - 3 else d.size
            while (e > s && d[e - 1].toInt() == 0) e-- // trailing zero / 4-byte start code prefix
            if (e > s) out += d.copyOfRange(s, e)
        }
        return out
    }
}

/**
 * Hardware MediaCodec encoder with Surface input: the camera writes straight into the encoder
 * (no CPU copies, no GL pass). Output is delivered on its own thread so a slow network can never
 * block the camera pipeline.
 */
class VideoEncoder(
    private val onParamSets: (List<ByteArray>) -> Unit,
    private val onFrame: (EncodedVideo) -> Unit
) {
    private var codec: MediaCodec? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile var paramSets: List<ByteArray> = emptyList()
        private set
    var codecName: String = ""
        private set
    var isHardware: Boolean = false
        private set

    fun start(codecType: VideoCodec, w: Int, h: Int, fps: Int, bitrateKbps: Int, keyIntervalSec: Int): Surface {
        val mime = codecType.mime
        val info = EncoderSupport.findEncoder(mime) ?: throw IllegalStateException("No ${codecType.label} encoder on this device")
        isHardware = info.isHardwareAccelerated && !info.isSoftwareOnly
        codecName = info.name
        val caps = info.getCapabilitiesForType(mime)

        fun format(withProfile: Boolean): MediaFormat {
            val f = MediaFormat.createVideoFormat(mime, w, h)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyIntervalSec.coerceAtLeast(1))
            f.setInteger(MediaFormat.KEY_PRIORITY, 0)
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
            f.setInteger(MediaFormat.KEY_LATENCY, 1)
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            f.setInteger("prepend-sps-pps-to-idr-frames", 1)
            val br = caps.encoderCapabilities
            f.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                if (br.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            if (withProfile) {
                if (codecType == VideoCodec.H264) f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                else f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            }
            return f
        }

        var c = MediaCodec.createByCodecName(info.name)
        try {
            c.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w(TAG, "Configure with profile failed (${e.message}); retrying without profile")
            c.release()
            c = MediaCodec.createByCodecName(info.name)
            c.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = c.createInputSurface()
        c.start()
        codec = c
        running = true
        thread = Thread({ drain(c) }, "VideoEncoderOut").apply { priority = Thread.MAX_PRIORITY; start() }
        return surface
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try { c.dequeueOutputBuffer(info, 100_000) } catch (e: Exception) { break }
            when {
                idx >= 0 -> {
                    try {
                        val buf = c.getOutputBuffer(idx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            buf.get(bytes)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                val sets = AnnexB.split(bytes)
                                paramSets = sets
                                onParamSets(sets)
                            } else {
                                onFrame(EncodedVideo(bytes, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0))
                            }
                        }
                    } finally {
                        try { c.releaseOutputBuffer(idx, false) } catch (_: Exception) {}
                    }
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                else -> Unit
            }
        }
    }

    fun setBitrate(kbps: Int) {
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000) })
        } catch (e: Exception) { Log.w(TAG, "setBitrate: ${e.message}") }
    }

    fun requestKeyFrame() {
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: Exception) { Log.w(TAG, "keyframe: ${e.message}") }
    }

    fun stop() {
        running = false
        try { thread?.join(500) } catch (_: Exception) {}
        thread = null
        codec?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        codec = null
        paramSets = emptyList()
    }

    companion object { private const val TAG = "VideoEncoder" }
}
