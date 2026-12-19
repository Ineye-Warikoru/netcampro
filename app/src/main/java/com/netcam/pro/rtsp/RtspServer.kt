package com.netcam.pro.rtsp

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.netcam.pro.core.AuthConfig
import com.netcam.pro.core.HttpAuth
import com.netcam.pro.core.IpFilter
import com.netcam.pro.data.VideoCodec
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

data class MediaInfo(val codec: VideoCodec, val paramSets: List<ByteArray>, val audio: Boolean, val name: String)

/**
 * RTSP 1.0 server (RFC 2326) for H.264 / H.265 video + optional AAC audio.
 * Supports RTP over TCP (interleaved) and RTP over UDP, Digest/Basic authentication, RTCP sender
 * reports and receiver-report based round-trip-time measurement.
 */
class RtspServer(
    private val port: Int,
    private val mediaProvider: () -> MediaInfo?,
    private val authProvider: () -> AuthConfig,
    private val allowListProvider: () -> String,
    private val onKeyFrameRequest: () -> Unit,
    private val onClientCount: (Int) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private val conns = CopyOnWriteArrayList<Conn>()
    private val httpAuth = HttpAuth()
    @Volatile private var running = false
    private var srThread: Thread? = null

    val bytesSent = AtomicLong()
    val droppedFrames = AtomicLong()
    val rttMs = AtomicInteger(-1)

    private class StreamCounter {
        @Volatile var ssrc = 0
        @Volatile var lastTs = 0
        @Volatile var lastWallNs = 0L
        @Volatile var packets = 0L
        @Volatile var octets = 0L
        val clock: Int get() = 0
    }
    private val vCounter = StreamCounter()
    private val aCounter = StreamCounter()

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        serverSocket = ss
        running = true
        Thread({
            while (running) {
                try {
                    val s = ss.accept()
                    if (!IpFilter.allows(s.inetAddress, allowListProvider())) {
                        Log.w(TAG, "Rejected ${s.inetAddress} (not in allow list)")
                        s.close(); continue
                    }
                    s.tcpNoDelay = true
                    s.keepAlive = true
                    Conn(s).also { conns += it; it.start() }
                } catch (e: Exception) {
                    if (running) Log.w(TAG, "accept: ${e.message}")
                }
            }
        }, "RtspAccept").start()
        srThread = Thread({
            while (running) {
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                conns.forEach { if (it.playing) it.sendSenderReports() }
            }
        }, "RtspSR").also { it.start() }
        Log.i(TAG, "RTSP server listening on $port")
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        srThread?.interrupt()
        conns.forEach { it.close() }
        conns.clear()
        notifyCount()
    }

    val clientCount: Int get() = conns.count { it.playing }

    private fun notifyCount() = onClientCount(clientCount)

    /** Called from the encoder thread with ready-made RTP packets. Never blocks. */
    fun broadcastVideo(packets: List<ByteArray>, key: Boolean) {
        if (packets.isEmpty()) return
        val first = packets[0]
        vCounter.ssrc = int(first, 8)
        vCounter.lastTs = int(first, 4)
        vCounter.lastWallNs = SystemClock.elapsedRealtimeNanos()
        vCounter.packets += packets.size
        vCounter.octets += packets.sumOf { it.size - 12 }
        val f = Frame(packets, key, false)
        for (c in conns) c.offer(f)
    }

    fun broadcastAudio(packet: ByteArray) {
        aCounter.ssrc = int(packet, 8)
        aCounter.lastTs = int(packet, 4)
        aCounter.lastWallNs = SystemClock.elapsedRealtimeNanos()
        aCounter.packets++
        aCounter.octets += packet.size - 12
        val f = Frame(listOf(packet), false, true)
        for (c in conns) c.offer(f)
    }

    private class Frame(val packets: List<ByteArray>, val key: Boolean, val audio: Boolean)

    private class Track(val audio: Boolean) {
        var tcp = false
        var rtpCh = 0
        var rtcpCh = 1
        var clientRtp = 0
        var clientRtcp = 0
        var rtpSock: DatagramSocket? = null
        var rtcpSock: DatagramSocket? = null
        var remote: InetAddress? = null
        var srMid = LongArray(4)           // last sent SR "middle 32" NTP values
        var srSentNs = LongArray(4)
        var srIdx = 0
        fun close() {
            try { rtpSock?.close() } catch (_: Exception) {}
            try { rtcpSock?.close() } catch (_: Exception) {}
        }
    }

    private inner class Conn(val sock: Socket) : Thread("RtspConn-${sock.inetAddress.hostAddress}") {
        private val input = BufferedInputStream(sock.getInputStream(), 16384)
        private val out: OutputStream = sock.getOutputStream()
        private val writeLock = Any()
        private val queue = ArrayBlockingQueue<Frame>(180)
        private val sessionId = Random.nextInt(10_000_000, 99_999_999).toString()
        private var video: Track? = null
        private var audioTrack: Track? = null
        @Volatile var playing = false
        @Volatile private var needKey = true
        @Volatile private var alive = true
        @Volatile private var lastActivity = SystemClock.elapsedRealtime()
        private var overflowSince = 0L
        private var writer: Thread? = null

        override fun run() {
            sock.soTimeout = 5000
            try {
                while (alive) {
                    val req = readRequest() ?: break
                    lastActivity = SystemClock.elapsedRealtime()
                    handle(req)
                }
            } catch (e: Exception) {
                if (alive) Log.d(TAG, "conn closed: ${e.message}")
            } finally {
                close()
            }
        }

        // ---- request parsing -------------------------------------------------------------
        private inner class Req(val method: String, val url: String, val headers: Map<String, String>, val body: String) {
            val cseq get() = headers["cseq"] ?: "0"
        }

        private fun readLine(): String? {
            val sb = StringBuilder()
            while (true) {
                val b = try { input.read() } catch (e: SocketTimeoutException) {
                    // idle: drop UDP-only sessions that stopped sending keep-alives
                    if (!alive) return null
                    if (SystemClock.elapsedRealtime() - lastActivity > 75_000 && !(video?.tcp ?: false)) return null
                    continue
                }
                if (b < 0) return null
                if (b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar())
                if (sb.length > 16384) return null
            }
        }

        private fun readRequest(): Req? {
            // Handle interleaved RTCP frames ('$') sent by TCP clients between requests.
            while (true) {
                input.mark(1)
                val b = try { input.read() } catch (e: SocketTimeoutException) {
                    if (SystemClock.elapsedRealtime() - lastActivity > 75_000 && !(video?.tcp ?: false)) return null
                    if (!alive) return null
                    continue
                }
                if (b < 0) return null
                if (b == '$'.code) {
                    val ch = input.read(); val hi = input.read(); val lo = input.read()
                    if (ch < 0 || hi < 0 || lo < 0) return null
                    val len = (hi shl 8) or lo
                    val buf = ByteArray(len)
                    var off = 0
                    while (off < len) { val n = input.read(buf, off, len - off); if (n < 0) return null; off += n }
                    lastActivity = SystemClock.elapsedRealtime()
                    val t = if (video?.tcp == true && video?.rtcpCh == ch) video else if (audioTrack?.tcp == true && audioTrack?.rtcpCh == ch) audioTrack else null
                    if (t != null) parseRtcp(buf, len, t)
                    continue
                }
                input.reset()
                break
            }
            var line = readLine() ?: return null
            while (line.isEmpty()) line = readLine() ?: return null
            val parts = line.split(' ')
            if (parts.size < 2) return null
            val headers = HashMap<String, String>()
            while (true) {
                val l = readLine() ?: return null
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            var body = ""
            if (len > 0) {
                val buf = ByteArray(len); var off = 0
                while (off < len) { val n = input.read(buf, off, len - off); if (n < 0) return null; off += n }
                body = String(buf)
            }
            return Req(parts[0].uppercase(), parts[1], headers, body)
        }

        // ---- request handling ------------------------------------------------------------
        private fun handle(r: Req) {
            if (r.method != "OPTIONS") {
                val cfg = authProvider()
                if (cfg.enabled && !httpAuth.verify(r.method, r.headers["authorization"], cfg)) {
                    respond(r, 401, "Unauthorized", httpAuth.challengeHeaders())
                    return
                }
            }
            when (r.method) {
                "OPTIONS" -> respond(r, 200, "OK", listOf("Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER"))
                "DESCRIBE" -> describe(r)
                "SETUP" -> setup(r)
                "PLAY" -> {
                    if (video == null && audioTrack == null) { respond(r, 455, "Method Not Valid in This State"); return }
                    needKey = true
                    queue.clear()
                    playing = true
                    respond(r, 200, "OK", listOf("Session: $sessionId", "Range: npt=0.000-"))
                    onKeyFrameRequest()
                    notifyCount()
                }
                "PAUSE" -> { playing = false; respond(r, 200, "OK", listOf("Session: $sessionId")); notifyCount() }
                "TEARDOWN" -> { respond(r, 200, "OK", listOf("Session: $sessionId")); alive = false }
                "GET_PARAMETER", "SET_PARAMETER" -> respond(r, 200, "OK", listOf("Session: $sessionId"))
                else -> respond(r, 501, "Not Implemented")
            }
        }

        private fun describe(r: Req) {
            var media = mediaProvider()
            var waited = 0
            while ((media == null || media.paramSets.isEmpty()) && waited < 3000) {
                Thread.sleep(100); waited += 100; media = mediaProvider()
            }
            if (media == null || media.paramSets.isEmpty()) { respond(r, 503, "Service Unavailable (stream not started)"); return }
            val host = sock.localAddress.hostAddress ?: "0.0.0.0"
            val sdp = buildSdp(media, host)
            val base = "rtsp://$host:$port${pathOf(r.url)}".trimEnd('/') + "/"
            respond(r, 200, "OK", listOf("Content-Base: $base", "Content-Type: application/sdp"), sdp)
        }

        private fun pathOf(url: String): String = try {
            URI(url.replace(" ", "%20")).rawPath.ifEmpty { "/" }
        } catch (e: Exception) { "/" }

        private fun buildSdp(m: MediaInfo, host: String): String {
            val sb = StringBuilder()
            sb.append("v=0\r\n")
            sb.append("o=- ${System.currentTimeMillis() / 1000} 1 IN IP4 $host\r\n")
            sb.append("s=${m.name}\r\n")
            sb.append("c=IN IP4 0.0.0.0\r\n")
            sb.append("t=0 0\r\n")
            sb.append("a=control:*\r\n")
            sb.append("a=range:npt=0-\r\n")
            sb.append("m=video 0 RTP/AVP 96\r\n")
            if (m.codec == VideoCodec.H264) {
                val sps = m.paramSets.firstOrNull { (it[0].toInt() and 0x1F) == 7 }
                val pps = m.paramSets.firstOrNull { (it[0].toInt() and 0x1F) == 8 }
                val profile = if (sps != null && sps.size >= 4) "%02X%02X%02X".format(sps[1], sps[2], sps[3]) else "640028"
                sb.append("a=rtpmap:96 H264/90000\r\n")
                sb.append("a=fmtp:96 packetization-mode=1;profile-level-id=$profile")
                if (sps != null && pps != null) sb.append(";sprop-parameter-sets=${b64(sps)},${b64(pps)}")
                sb.append("\r\n")
            } else {
                fun of(t: Int) = m.paramSets.firstOrNull { ((it[0].toInt() shr 1) and 0x3F) == t }
                sb.append("a=rtpmap:96 H265/90000\r\n")
                sb.append("a=fmtp:96")
                val vps = of(32); val sps = of(33); val pps = of(34)
                if (vps != null && sps != null && pps != null)
                    sb.append(" sprop-vps=${b64(vps)};sprop-sps=${b64(sps)};sprop-pps=${b64(pps)}")
                sb.append("\r\n")
            }
            sb.append("a=control:trackID=0\r\n")
            if (m.audio) {
                sb.append("m=audio 0 RTP/AVP 97\r\n")
                sb.append("a=rtpmap:97 MPEG4-GENERIC/48000/1\r\n")
                sb.append("a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=1188\r\n")
                sb.append("a=control:trackID=1\r\n")
            }
            return sb.toString()
        }

        private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

        private fun setup(r: Req) {
            val isAudio = r.url.contains("trackID=1")
            if (isAudio && mediaProvider()?.audio != true) { respond(r, 404, "Not Found"); return }
            val transport = r.headers["transport"] ?: run { respond(r, 461, "Unsupported Transport"); return }
            val t = Track(isAudio)
            val resp: String
            if (transport.contains("/TCP", true) || transport.contains("interleaved", true)) {
                t.tcp = true
                val m = Regex("interleaved=(\\d+)(?:-(\\d+))?").find(transport)
                t.rtpCh = m?.groupValues?.get(1)?.toIntOrNull() ?: if (isAudio) 2 else 0
                t.rtcpCh = m?.groupValues?.get(2)?.toIntOrNull() ?: (t.rtpCh + 1)
                resp = "RTP/AVP/TCP;unicast;interleaved=${t.rtpCh}-${t.rtcpCh}"
            } else {
                val m = Regex("client_port=(\\d+)(?:-(\\d+))?").find(transport)
                    ?: run { respond(r, 461, "Unsupported Transport"); return }
                t.clientRtp = m.groupValues[1].toInt()
                t.clientRtcp = m.groupValues[2].toIntOrNull() ?: (t.clientRtp + 1)
                t.remote = sock.inetAddress
                val rtp = DatagramSocket(0)
                rtp.sendBufferSize = 1 shl 20
                val rtcp = DatagramSocket(0)
                t.rtpSock = rtp; t.rtcpSock = rtcp
                Thread({
                    val buf = ByteArray(1500)
                    val p = DatagramPacket(buf, buf.size)
                    while (alive) {
                        try { rtcp.receive(p); parseRtcp(buf, p.length, t) } catch (e: Exception) { break }
                    }
                }, "RtcpRx").apply { isDaemon = true; start() }
                resp = "RTP/AVP;unicast;client_port=${t.clientRtp}-${t.clientRtcp};server_port=${rtp.localPort}-${rtcp.localPort}"
            }
            if (isAudio) audioTrack = t else video = t
            if (writer == null) writer = Thread({ writeLoop() }, "RtspWriter").also { it.isDaemon = true; it.start() }
            respond(r, 200, "OK", listOf("Transport: $resp", "Session: $sessionId;timeout=60"))
        }

        // ---- media output ----------------------------------------------------------------
        fun offer(f: Frame) {
            if (!playing) return
            if (f.audio) { if (audioTrack == null || needKey) return }
            else {
                if (video == null) return
                if (needKey) { if (!f.key) return; needKey = false }
            }
            if (!queue.offer(f)) {
                // Client too slow: drop backlog, resync at the next key frame. The encoder is never blocked.
                queue.clear()
                needKey = true
                droppedFrames.incrementAndGet()
                if (overflowSince == 0L) overflowSince = SystemClock.elapsedRealtime()
                else if (SystemClock.elapsedRealtime() - overflowSince > 15_000) close()
                onKeyFrameRequest()
            } else if (queue.size < 20) overflowSince = 0L
        }

        private fun writeLoop() {
            val head = ByteArray(4)
            while (alive) {
                val f = try { queue.poll(500, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { break } ?: continue
                val t = (if (f.audio) audioTrack else video) ?: continue
                try {
                    if (t.tcp) {
                        synchronized(writeLock) {
                            for (p in f.packets) {
                                head[0] = '$'.code.toByte(); head[1] = t.rtpCh.toByte()
                                head[2] = (p.size shr 8).toByte(); head[3] = p.size.toByte()
                                out.write(head); out.write(p)
                                bytesSent.addAndGet(p.size + 4L)
                            }
                            out.flush()
                        }
                    } else {
                        val sock = t.rtpSock ?: continue
                        val ip = t.remote ?: continue
                        for (p in f.packets) {
                            sock.send(DatagramPacket(p, p.size, ip, t.clientRtp))
                            bytesSent.addAndGet(p.size + 28L)
                        }
                    }
                } catch (e: Exception) {
                    if (alive) Log.d(TAG, "write failed: ${e.message}")
                    close(); break
                }
            }
        }

        // ---- RTCP -------------------------------------------------------------------------
        fun sendSenderReports() {
            video?.let { sendSr(it, vCounter, 90000) }
            audioTrack?.let { sendSr(it, aCounter, 48000) }
        }

        private fun sendSr(t: Track, c: StreamCounter, clock: Int) {
            if (c.lastWallNs == 0L) return
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val rtpTs = c.lastTs + ((nowNs - c.lastWallNs) * clock / 1_000_000_000L).toInt()
            val wallMs = System.currentTimeMillis()
            val secs = wallMs / 1000 + 2208988800L
            val frac = ((wallMs % 1000) shl 32) / 1000
            val pkt = ByteArray(28)
            pkt[0] = 0x80.toByte(); pkt[1] = 200.toByte(); pkt[3] = 6
            putInt(pkt, 4, c.ssrc); putInt(pkt, 8, secs.toInt()); putInt(pkt, 12, frac.toInt())
            putInt(pkt, 16, rtpTs); putInt(pkt, 20, c.packets.toInt()); putInt(pkt, 24, c.octets.toInt())
            val mid = ((secs and 0xFFFF) shl 16) or ((frac shr 16) and 0xFFFF)
            t.srMid[t.srIdx] = mid; t.srSentNs[t.srIdx] = nowNs; t.srIdx = (t.srIdx + 1) % t.srMid.size
            try {
                if (t.tcp) synchronized(writeLock) {
                    out.write(byteArrayOf('$'.code.toByte(), t.rtcpCh.toByte(), 0, pkt.size.toByte())); out.write(pkt); out.flush()
                } else t.rtcpSock?.send(DatagramPacket(pkt, pkt.size, t.remote, t.clientRtcp))
            } catch (e: Exception) { /* writer loop handles dead sockets */ }
        }

        private fun parseRtcp(b: ByteArray, len: Int, t: Track) {
            var o = 0
            while (o + 8 <= len) {
                val pt = b[o + 1].toInt() and 0xFF
                val words = ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
                val rc = b[o].toInt() and 0x1F
                if ((pt == 201 || pt == 200) && rc > 0) {
                    val blockOff = o + (if (pt == 200) 28 else 8)
                    if (blockOff + 24 <= len) {
                        val lsr = int(b, blockOff + 16).toLong() and 0xFFFFFFFFL
                        val dlsr = int(b, blockOff + 20).toLong() and 0xFFFFFFFFL
                        if (lsr != 0L) {
                            val idx = t.srMid.indexOf(lsr)
                            if (idx >= 0) {
                                val elapsedMs = (SystemClock.elapsedRealtimeNanos() - t.srSentNs[idx]) / 1_000_000L
                                val rtt = elapsedMs - dlsr * 1000L / 65536L
                                if (rtt in 0..5000) rttMs.set(rtt.toInt())
                            }
                        }
                    }
                }
                o += (words + 1) * 4
            }
        }

        // ---- responses --------------------------------------------------------------------
        private fun respond(r: Req, code: Int, text: String, extra: List<String> = emptyList(), body: String? = null) {
            val sb = StringBuilder()
            sb.append("RTSP/1.0 $code $text\r\n")
            sb.append("CSeq: ${r.cseq}\r\n")
            sb.append("Server: NetCamPro/1.0\r\n")
            extra.forEach { sb.append(it).append("\r\n") }
            if (body != null) sb.append("Content-Length: ${body.toByteArray().size}\r\n")
            sb.append("\r\n")
            if (body != null) sb.append(body)
            synchronized(writeLock) {
                out.write(sb.toString().toByteArray())
                out.flush()
            }
        }

        fun close() {
            if (!alive && sock.isClosed) return
            alive = false
            val wasPlaying = playing
            playing = false
            video?.close(); audioTrack?.close()
            try { sock.close() } catch (_: Exception) {}
            writer?.interrupt()
            if (conns.remove(this) || wasPlaying) notifyCount()
        }
    }

    private fun int(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun putInt(b: ByteArray, o: Int, v: Int) {
        b[o] = (v shr 24).toByte(); b[o + 1] = (v shr 16).toByte(); b[o + 2] = (v shr 8).toByte(); b[o + 3] = v.toByte()
    }

    companion object { private const val TAG = "RtspServer" }
}
