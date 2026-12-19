package com.netcam.pro.codec

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList

/** Helpers for locating hardware encoders and checking their limits. */
object EncoderSupport {
    fun findEncoder(mime: String): MediaCodecInfo? {
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
        return all.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly } ?: all.firstOrNull()
    }

    fun isHardware(mime: String): Boolean = findEncoder(mime)?.let { it.isHardwareAccelerated && !it.isSoftwareOnly } ?: false

    fun supports(mime: String, w: Int, h: Int, fps: Int): Boolean {
        val info = findEncoder(mime) ?: return false
        return try {
            val v = info.getCapabilitiesForType(mime).videoCapabilities
            v.isSizeSupported(w, h) && v.areSizeAndRateSupported(w, h, fps.toDouble())
        } catch (e: Exception) {
            false
        }
    }

    fun create(mime: String): MediaCodec {
        val info = findEncoder(mime) ?: throw IllegalStateException("No encoder for $mime")
        return MediaCodec.createByCodecName(info.name)
    }

    fun suggestedBitrateKbps(w: Int, h: Int, fps: Int): Int {
        val px = w * h
        val base = when {
            px >= 3840 * 2160 -> 25000
            px >= 2560 * 1440 -> 14000
            px >= 1920 * 1080 -> 8000
            px >= 1280 * 720 -> 4000
            else -> 2000
        }
        return if (fps >= 50) (base * 1.5).toInt() else base
    }
}
