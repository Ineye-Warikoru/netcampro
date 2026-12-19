package com.netcam.pro.rtsp

import com.netcam.pro.data.VideoCodec
import kotlin.random.Random

/** RFC 6184 (H.264) and RFC 7798 (H.265) RTP packetizer. Packets are built once and shared by all clients. */
class VideoPacketizer(private val codec: VideoCodec, val ssrc: Int, private val payloadType: Int = 96) {
    private var seq = Random.nextInt(0, 0xFFFF)
    var packetCount = 0L; private set
    var octetCount = 0L; private set

    fun packetize(nals: List<ByteArray>, rtpTs: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>(nals.size + 8)
        for (nal in nals) {
            if (nal.isEmpty()) continue
            if (codec == VideoCodec.H264 && (nal[0].toInt() and 0x1F) == 9) continue // AUD
            if (nal.size <= MAX_PAYLOAD) {
                out += packet(rtpTs, nal, 0, nal.size, null)
            } else if (codec == VideoCodec.H264) {
                val ind = ((nal[0].toInt() and 0xE0) or 28).toByte()
                val type = nal[0].toInt() and 0x1F
                var off = 1
                while (off < nal.size) {
                    val n = minOf(MAX_PAYLOAD - 2, nal.size - off)
                    val start = off == 1
                    val end = off + n >= nal.size
                    val fu = ((if (start) 0x80 else 0) or (if (end) 0x40 else 0) or type).toByte()
                    out += packet(rtpTs, nal, off, n, byteArrayOf(ind, fu))
                    off += n
                }
            } else {
                val type = (nal[0].toInt() shr 1) and 0x3F
                val h0 = ((nal[0].toInt() and 0x81) or (49 shl 1)).toByte()
                val h1 = nal[1]
                var off = 2
                while (off < nal.size) {
                    val n = minOf(MAX_PAYLOAD - 3, nal.size - off)
                    val start = off == 2
                    val end = off + n >= nal.size
                    val fu = ((if (start) 0x80 else 0) or (if (end) 0x40 else 0) or type).toByte()
                    out += packet(rtpTs, nal, off, n, byteArrayOf(h0, h1, fu))
                    off += n
                }
            }
        }
        if (out.isNotEmpty()) out[out.size - 1][1] = (out.last()[1].toInt() or 0x80).toByte() // marker bit
        return out
    }

    private fun packet(ts: Int, data: ByteArray, off: Int, len: Int, prefix: ByteArray?): ByteArray {
        val pl = (prefix?.size ?: 0) + len
        val p = ByteArray(12 + pl)
        writeHeader(p, payloadType, seq, ts, ssrc)
        seq = (seq + 1) and 0xFFFF
        var o = 12
        if (prefix != null) { System.arraycopy(prefix, 0, p, o, prefix.size); o += prefix.size }
        System.arraycopy(data, off, p, o, len)
        packetCount++; octetCount += pl
        return p
    }

    companion object { const val MAX_PAYLOAD = 1380 }
}

/** RFC 3640 AAC-hbr packetizer (one access unit per packet). */
class AacPacketizer(val ssrc: Int, private val payloadType: Int = 97) {
    private var seq = Random.nextInt(0, 0xFFFF)
    var packetCount = 0L; private set
    var octetCount = 0L; private set

    fun packetize(aac: ByteArray, rtpTs: Int): ByteArray {
        val p = ByteArray(12 + 4 + aac.size)
        writeHeader(p, payloadType, seq, rtpTs, ssrc)
        p[1] = (p[1].toInt() or 0x80).toByte()
        seq = (seq + 1) and 0xFFFF
        p[12] = 0x00; p[13] = 0x10 // AU-headers-length = 16 bits
        val h = aac.size shl 3
        p[14] = (h shr 8).toByte(); p[15] = h.toByte()
        System.arraycopy(aac, 0, p, 16, aac.size)
        packetCount++; octetCount += aac.size + 4
        return p
    }
}

internal fun writeHeader(p: ByteArray, pt: Int, seq: Int, ts: Int, ssrc: Int) {
    p[0] = 0x80.toByte()
    p[1] = pt.toByte()
    p[2] = (seq shr 8).toByte(); p[3] = seq.toByte()
    p[4] = (ts shr 24).toByte(); p[5] = (ts shr 16).toByte(); p[6] = (ts shr 8).toByte(); p[7] = ts.toByte()
    p[8] = (ssrc shr 24).toByte(); p[9] = (ssrc shr 16).toByte(); p[10] = (ssrc shr 8).toByte(); p[11] = ssrc.toByte()
}
