package com.netcam.pro.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.netcam.pro.core.IpFilter
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * WS-Discovery (OASIS WS-Discovery 1.1, SOAP-over-UDP, multicast 239.255.255.250:3702).
 * This is what Windows 11 ("Add a camera" -> network camera discovery), ONVIF Device Manager, VLC,
 * Synology etc. use to find ONVIF cameras. The device answers Probe/Resolve and sends Hello/Bye.
 */
class WsDiscovery(
    private val context: Context,
    private val deviceUuid: String,
    private val deviceName: () -> String,
    private val xaddrs: () -> List<String>,
    private val allowList: () -> String
) {
    private var socket: MulticastSocket? = null
    private var thread: Thread? = null
    private var lock: WifiManager.MulticastLock? = null
    @Volatile private var running = false
    private var ni: NetworkInterface? = null
    private val group = InetAddress.getByName("239.255.255.250")
    private val instanceId = (System.currentTimeMillis() / 1000)
    private val msgNo = AtomicInteger(0)
    val probesAnswered = AtomicInteger(0)

    fun start(ifaceName: String?) {
        stop()
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        lock = wm.createMulticastLock("netcam-wsd").apply { setReferenceCounted(false); acquire() }
        ni = ifaceName?.let { try { NetworkInterface.getByName(it) } catch (e: Exception) { null } }
        val s = MulticastSocket(null)
        s.reuseAddress = true
        s.bind(InetSocketAddress(3702))
        s.timeToLive = 1
        try {
            val n = ni
            if (n != null) { s.networkInterface = n; s.joinGroup(InetSocketAddress(group, 3702), n) }
            else s.joinGroup(group)
        } catch (e: Exception) {
            Log.w(TAG, "joinGroup failed: ${e.message}")
            try { s.joinGroup(group) } catch (_: Exception) {}
        }
        socket = s
        running = true
        thread = Thread({ loop(s) }, "WsDiscovery").also { it.start() }
        // announce presence a few times (UDP is unreliable)
        Thread({
            repeat(3) { try { send(hello("Hello"), group, 3702) } catch (_: Exception) {}; Thread.sleep(400) }
        }, "WsdHello").start()
        Log.i(TAG, "WS-Discovery running on ${ifaceName ?: "default iface"}")
    }

    fun stop() {
        if (socket != null && running) {
            try { send(hello("Bye"), group, 3702) } catch (_: Exception) {}
        }
        running = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        thread = null
        try { lock?.release() } catch (_: Exception) {}
        lock = null
    }

    private fun loop(s: MulticastSocket) {
        val buf = ByteArray(65535)
        while (running) {
            try {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                if (!IpFilter.allows(p.address, allowList())) continue
                val text = String(p.data, 0, p.length, Charsets.UTF_8)
                handle(text, p.address, p.port)
            } catch (e: Exception) {
                if (running) Log.w(TAG, "recv: ${e.message}")
                if (!running || s.isClosed) break
            }
        }
    }

    private fun handle(text: String, from: InetAddress, port: Int) {
        val msgId = tag(text, "MessageID") ?: return
        when {
            text.contains("/Probe</") || Regex("<(\\w+:)?Probe[\\s>/]").containsMatchIn(text) && !text.contains("ProbeMatches") -> {
                val types = tag(text, "Types")?.trim().orEmpty()
                val match = types.isEmpty() || types.contains("NetworkVideoTransmitter") || types.contains("Device")
                if (!match) return
                val xa = xaddrs()
                if (xa.isEmpty()) return
                Thread.sleep((Math.random() * 120).toLong()) // spec: small random back-off
                send(match("ProbeMatches", "ProbeMatch", msgId), from, port)
                probesAnswered.incrementAndGet()
            }
            Regex("<(\\w+:)?Resolve[\\s>]").containsMatchIn(text) && text.contains(deviceUuid) -> {
                send(match("ResolveMatches", "ResolveMatch", msgId), from, port)
            }
        }
    }

    private fun tag(xml: String, name: String): String? =
        Regex("<(?:\\w+:)?$name[^>]*>([^<]*)</", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)

    private fun send(xml: String, to: InetAddress, port: Int) {
        val b = xml.toByteArray(Charsets.UTF_8)
        socket?.send(DatagramPacket(b, b.size, to, port))
    }

    private fun header(action: String, relatesTo: String?, to: String): String =
        "<e:Header><w:MessageID>urn:uuid:${UUID.randomUUID()}</w:MessageID>" +
            (if (relatesTo != null) "<w:RelatesTo>$relatesTo</w:RelatesTo>" else "") +
            "<w:To>$to</w:To><w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/$action</w:Action>" +
            "<d:AppSequence InstanceId=\"$instanceId\" MessageNumber=\"${msgNo.incrementAndGet()}\"/></e:Header>"

    private fun payload(): String =
        "<w:EndpointReference><w:Address>urn:uuid:$deviceUuid</w:Address></w:EndpointReference>" +
            "<d:Types>dn:NetworkVideoTransmitter tds:Device</d:Types>" +
            "<d:Scopes>${scopes(deviceName()).joinToString(" ")}</d:Scopes>" +
            "<d:XAddrs>${xaddrs().joinToString(" ")}</d:XAddrs><d:MetadataVersion>1</d:MetadataVersion>"

    private fun envelope(inner: String) =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\" " +
            "xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" " +
            "xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" " +
            "xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\" " +
            "xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\">$inner</e:Envelope>"

    private fun hello(kind: String): String {
        val body = if (kind == "Hello")
            "<d:Hello>${payload()}</d:Hello>"
        else "<d:Bye><w:EndpointReference><w:Address>urn:uuid:$deviceUuid</w:Address></w:EndpointReference></d:Bye>"
        return envelope(header(kind, null, "urn:schemas-xmlsoap-org:ws:2005:04:discovery") + "<e:Body>$body</e:Body>")
    }

    private fun match(wrapper: String, item: String, relatesTo: String): String {
        val action = if (wrapper == "ProbeMatches") "ProbeMatches" else "ResolveMatches"
        return envelope(
            header(action, relatesTo, "http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous") +
                "<e:Body><d:$wrapper><d:$item>${payload()}</d:$item></d:$wrapper></e:Body>"
        )
    }

    companion object {
        private const val TAG = "WsDiscovery"

        fun scopes(name: String): List<String> {
            val n = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
            val model = URLEncoder.encode(Build.MODEL, "UTF-8").replace("+", "%20")
            return listOf(
                "onvif://www.onvif.org/type/video_encoder",
                "onvif://www.onvif.org/type/ptz",
                "onvif://www.onvif.org/Profile/Streaming",
                "onvif://www.onvif.org/Profile/S",
                "onvif://www.onvif.org/name/$n",
                "onvif://www.onvif.org/hardware/$model",
                "onvif://www.onvif.org/location/country/local"
            )
        }
    }
}

/** Advertises the RTSP stream via mDNS/DNS-SD (_rtsp._tcp) for apps that browse the network. */
class NsdAdvertiser(context: Context) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var listener: NsdManager.RegistrationListener? = null

    fun start(name: String, rtspPort: Int) {
        stop()
        val info = NsdServiceInfo().apply {
            serviceName = name; serviceType = "_rtsp._tcp"; port = rtspPort
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w("Nsd", "registration failed $code") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l); listener = l } catch (e: Exception) { Log.w("Nsd", e.message ?: "") }
    }

    fun stop() {
        listener?.let { try { nsd.unregisterService(it) } catch (_: Exception) {} }
        listener = null
    }
}
