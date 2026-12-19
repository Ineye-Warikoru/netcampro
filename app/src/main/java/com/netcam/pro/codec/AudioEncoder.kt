package com.netcam.pro.codec

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log

/** Microphone -> AAC-LC (48 kHz mono) encoder. Emits raw AAC access units (no ADTS). */
class AudioEncoder(private val onFrame: (ByteArray, Long) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return false
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
            )
        } catch (e: Exception) { return false }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return false }

        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
        }
        val codec = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); it.start()
            }
        } catch (e: Exception) { rec.release(); return false }

        running = true
        thread = Thread({
            val info = MediaCodec.BufferInfo()
            var totalSamples = 0L
            val pcm = ByteArray(2048)
            try {
                rec.startRecording()
                while (running) {
                    val n = rec.read(pcm, 0, pcm.size)
                    if (n > 0) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val ib = codec.getInputBuffer(i)!!
                            ib.clear(); ib.put(pcm, 0, n)
                            codec.queueInputBuffer(i, 0, n, totalSamples * 1_000_000L / SAMPLE_RATE, 0)
                            totalSamples += n / 2
                        }
                    }
                    while (true) {
                        val o = codec.dequeueOutputBuffer(info, 0)
                        if (o < 0) break
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val ob = codec.getOutputBuffer(o)!!
                            ob.position(info.offset); ob.limit(info.offset + info.size)
                            val b = ByteArray(info.size); ob.get(b)
                            onFrame(b, info.presentationTimeUs)
                        }
                        codec.releaseOutputBuffer(o, false)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "audio loop ended: ${e.message}")
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                try { codec.stop() } catch (_: Exception) {}
                codec.release()
            }
        }, "AudioEncoder").also { it.start() }
        return true
    }

    fun stop() {
        running = false
        try { thread?.join(800) } catch (_: Exception) {}
        thread = null
    }

    companion object {
        const val SAMPLE_RATE = 48000
        private const val TAG = "AudioEncoder"
    }
}
