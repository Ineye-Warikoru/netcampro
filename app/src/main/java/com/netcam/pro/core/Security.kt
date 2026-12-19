package com.netcam.pro.core

import android.util.Base64
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom

data class AuthConfig(val enabled: Boolean, val username: String, val password: String)

fun md5Hex(s: String): String = MessageDigest.getInstance("MD5").digest(s.toByteArray())
    .joinToString("") { "%02x".format(it) }

/** HTTP/RTSP Digest (RFC 7616 MD5 / RFC 2617) and Basic authentication, shared by RTSP and ONVIF servers. */
class HttpAuth(private val realm: String = "NetCam Pro") {
    private val nonces = object : LinkedHashMap<String, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 200
    }
    private val rnd = SecureRandom()

    fun challengeHeaders(): List<String> {
        val bytes = ByteArray(16).also { rnd.nextBytes(it) }
        val nonce = bytes.joinToString("") { "%02x".format(it) }
        synchronized(nonces) { nonces[nonce] = System.currentTimeMillis() }
        return listOf(
            "WWW-Authenticate: Digest realm=\"$realm\", qop=\"auth\", nonce=\"$nonce\", algorithm=MD5",
            "WWW-Authenticate: Basic realm=\"$realm\""
        )
    }

    fun verify(method: String, header: String?, cfg: AuthConfig): Boolean {
        if (!cfg.enabled) return true
        if (header == null) return false
        val h = header.trim()
        return when {
            h.startsWith("Basic ", true) -> try {
                val dec = String(Base64.decode(h.substring(6).trim(), Base64.DEFAULT))
                val i = dec.indexOf(':')
                i > 0 && safeEq(dec.substring(0, i), cfg.username) && safeEq(dec.substring(i + 1), cfg.password)
            } catch (e: Exception) { false }
            h.startsWith("Digest ", true) -> verifyDigest(method, h.substring(7), cfg)
            else -> false
        }
    }

    private fun verifyDigest(method: String, params: String, cfg: AuthConfig): Boolean {
        val map = HashMap<String, String>()
        Regex("(\\w+)=(\"([^\"]*)\"|[^,\\s]*)").findAll(params).forEach {
            map[it.groupValues[1].lowercase()] = it.groupValues[3].ifEmpty { it.groupValues[2] }
        }
        val user = map["username"] ?: return false
        val nonce = map["nonce"] ?: return false
        val uri = map["uri"] ?: return false
        val resp = map["response"] ?: return false
        if (!safeEq(user, cfg.username)) return false
        synchronized(nonces) { if (!nonces.containsKey(nonce)) return false }
        val ha1 = md5Hex("${cfg.username}:$realm:${cfg.password}")
        val ha2 = md5Hex("$method:$uri")
        val expected = if (map["qop"] != null)
            md5Hex("$ha1:$nonce:${map["nc"]}:${map["cnonce"]}:${map["qop"]}:$ha2")
        else md5Hex("$ha1:$nonce:$ha2")
        return safeEq(expected, resp.lowercase())
    }

    private fun safeEq(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}

/** Optional IP restriction. Entries: single IPv4 addresses or CIDR blocks, comma/space separated. */
object IpFilter {
    fun allows(addr: InetAddress, list: String): Boolean {
        val entries = list.split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (entries.isEmpty() || addr.isLoopbackAddress) return true
        if (addr !is Inet4Address) return false
        val ip = toInt(addr.address)
        return entries.any { e ->
            try {
                val parts = e.split('/')
                val base = toInt(InetAddress.getByName(parts[0]).address)
                val bits = if (parts.size > 1) parts[1].toInt() else 32
                val mask = if (bits == 0) 0 else -1 shl (32 - bits)
                (ip and mask) == (base and mask)
            } catch (ex: Exception) { false }
        }
    }

    private fun toInt(b: ByteArray) =
        ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
}
