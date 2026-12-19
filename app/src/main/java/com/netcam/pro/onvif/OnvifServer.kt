package com.netcam.pro.onvif

import android.os.Build
import android.util.Base64
import android.util.Log
import com.netcam.pro.core.AuthConfig
import com.netcam.pro.core.HttpAuth
import com.netcam.pro.core.IpFilter
import com.netcam.pro.data.CameraCaps
import com.netcam.pro.data.CameraControls
import com.netcam.pro.data.FocusMode
import com.netcam.pro.data.LiveCameraInfo
import com.netcam.pro.data.StreamSettings
import com.netcam.pro.data.WbMode
import com.netcam.pro.discovery.WsDiscovery
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/** What the ONVIF services need from the rest of the app. */
interface OnvifBackend {
    fun settings(): StreamSettings
    fun caps(): CameraCaps?
    fun controls(): CameraControls
    fun live(): LiveCameraInfo
    fun updateControls(f: (CameraControls) -> CameraControls)
    fun applyVideoConfig(width: Int, height: Int, fps: Int, bitrateKbps: Int)
    fun requestKeyFrame()
    fun deviceUuid(): String
    fun rtspPort(): Int
}

/**
 * ONVIF Profile S device (Core + Media + Imaging + PTZ) implemented as a small SOAP 1.2 / HTTP server.
 * Authentication: WS-Security UsernameToken (PasswordDigest and PasswordText) and HTTP Digest/Basic.
 */
class OnvifServer(
    private val port: Int,
    private val backend: OnvifBackend,
    private val authProvider: () -> AuthConfig,
    private val allowListProvider: () -> String
) {
    private var server: ServerSocket? = null
    @Volatile private var running = false
    private val pool = Executors.newCachedThreadPool()
    private val httpAuth = HttpAuth()
    private val ptz = PtzController(backend)
    private val open = CopyOnWriteArrayList<Socket>()
    @Volatile var requestsServed = 0L

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        server = ss
        running = true
        Thread({
            while (running) {
                try {
                    val s = ss.accept()
                    if (!IpFilter.allows(s.inetAddress, allowListProvider())) { s.close(); continue }
                    open += s
                    pool.execute { serve(s) }
                } catch (e: Exception) {
                    if (running) Log.w(TAG, "accept: ${e.message}")
                }
            }
        }, "OnvifAccept").start()
        Log.i(TAG, "ONVIF server on :$port")
    }

    fun stop() {
        running = false
        ptz.stopAll()
        try { server?.close() } catch (_: Exception) {}
        open.forEach { try { it.close() } catch (_: Exception) {} }
        open.clear()
    }

    // ------------------------------------------------------------------------------------------
    // Minimal HTTP/1.1 layer
    // ------------------------------------------------------------------------------------------

    private class HttpReq(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private fun serve(s: Socket) {
        try {
            s.soTimeout = 20_000
            val input = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()
            while (running) {
                val req = readReq(input) ?: break
                val local = s.localAddress.hostAddress ?: "127.0.0.1"
                val (code, extra, body) = route(req, local)
                val text = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; else -> "Error" }
                val bytes = body.toByteArray(Charsets.UTF_8)
                val sb = StringBuilder("HTTP/1.1 $code $text\r\n")
                sb.append("Content-Type: ${if (req.method == "GET") "text/plain" else "application/soap+xml; charset=utf-8"}\r\n")
                sb.append("Content-Length: ${bytes.size}\r\n")
                sb.append("Connection: keep-alive\r\n")
                extra.forEach { sb.append(it).append("\r\n") }
                sb.append("\r\n")
                out.write(sb.toString().toByteArray()); out.write(bytes); out.flush()
                requestsServed++
            }
        } catch (e: Exception) {
            // client closed / timeout
        } finally {
            try { s.close() } catch (_: Exception) {}
            open.remove(s)
        }
    }

    private fun readLine(i: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = try { i.read() } catch (e: SocketTimeoutException) { return null }
            if (b < 0) return null
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 16384) return null
        }
    }

    private fun readReq(i: BufferedInputStream): HttpReq? {
        var line = readLine(i) ?: return null
        while (line.isEmpty()) line = readLine(i) ?: return null
        val p = line.split(' ')
        if (p.size < 2) return null
        val h = HashMap<String, String>()
        while (true) {
            val l = readLine(i) ?: return null
            if (l.isEmpty()) break
            val k = l.indexOf(':')
            if (k > 0) h[l.substring(0, k).trim().lowercase()] = l.substring(k + 1).trim()
        }
        val body: ByteArray = if (h["transfer-encoding"]?.contains("chunked", true) == true) {
            val bo = ByteArrayOutputStream()
            while (true) {
                val sz = readLine(i)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: return null
                if (sz == 0) { readLine(i); break }
                val buf = ByteArray(sz); var off = 0
                while (off < sz) { val n = i.read(buf, off, sz - off); if (n < 0) return null; off += n }
                bo.write(buf); readLine(i)
            }
            bo.toByteArray()
        } else {
            val len = h["content-length"]?.toIntOrNull() ?: 0
            val buf = ByteArray(len); var off = 0
            while (off < len) { val n = i.read(buf, off, len - off); if (n < 0) return null; off += n }
            buf
        }
        return HttpReq(p[0].uppercase(), p[1].substringBefore('?'), h, String(body, Charsets.UTF_8))
    }

    private data class Resp(val code: Int, val headers: List<String>, val body: String)

    // ------------------------------------------------------------------------------------------
    // Routing + authentication
    // ------------------------------------------------------------------------------------------

    private val openOps = setOf(
        "GetSystemDateAndTime", "GetCapabilities", "GetServices", "GetServiceCapabilities",
        "GetWsdlUrl", "GetEndpointReference", "GetDiscoveryMode"
    )

    private fun route(r: HttpReq, host: String): Resp {
        if (r.method == "GET") {
            val s = backend.settings()
            return Resp(200, emptyList(), "${s.cameraName} – ONVIF Profile S device service. POST SOAP requests to /onvif/device_service\n")
        }
        val service = when {
            r.path.contains("device_service") || r.path == "/" -> "device"
            r.path.contains("media") -> "media"
            r.path.contains("imaging") -> "imaging"
            r.path.contains("ptz") -> "ptz"
            else -> return Resp(404, emptyList(), "Not found")
        }
        val op = Regex("<(?:[\\w-]+:)?Body[^>]*>\\s*<(?:[\\w-]+:)?([\\w-]+)").find(r.body)?.groupValues?.get(1)
            ?: return Resp(400, emptyList(), fault("Sender", "ter:InvalidArgVal", "Malformed SOAP request"))

        val cfg = authProvider()
        if (cfg.enabled && op !in openOps) {
            val ok = httpAuth.verify("POST", r.headers["authorization"], cfg) || verifyWsse(r.body, cfg)
            if (!ok) {
                return Resp(401, httpAuth.challengeHeaders(), fault("Sender", "ter:NotAuthorized", "Sender not authorized"))
            }
        }
        val xml = try {
            when (service) {
                "device" -> device(op, r.body, host)
                "media" -> media(op, r.body, host)
                "imaging" -> imaging(op, r.body)
                else -> ptzService(op, r.body)
            }
        } catch (e: Exception) {
            Log.w(TAG, "op $op failed: ${e.message}")
            return Resp(400, emptyList(), fault("Receiver", "ter:Action", "Operation failed: ${esc(e.message ?: "")}"))
        } ?: return Resp(400, emptyList(), fault("Sender", "ter:ActionNotSupported", "Optional action not implemented: $op"))
        return Resp(200, emptyList(), envelope(xml))
    }

    private fun verifyWsse(body: String, cfg: AuthConfig): Boolean {
        val user = tag(body, "Username") ?: return false
        if (user != cfg.username) return false
        val pwEl = Regex("<(?:\\w+:)?Password([^>]*)>([^<]*)</", RegexOption.IGNORE_CASE).find(body) ?: return false
        val type = pwEl.groupValues[1]
        val pw = pwEl.groupValues[2]
        return if (type.contains("PasswordDigest", true)) {
            val nonce = tag(body, "Nonce") ?: return false
            val created = tag(body, "Created") ?: return false
            val sha = MessageDigest.getInstance("SHA-1")
            sha.update(Base64.decode(nonce, Base64.DEFAULT)); sha.update(created.toByteArray()); sha.update(cfg.password.toByteArray())
            MessageDigest.isEqual(Base64.encodeToString(sha.digest(), Base64.NO_WRAP).toByteArray(), pw.trim().toByteArray())
        } else MessageDigest.isEqual(pw.toByteArray(), cfg.password.toByteArray())
    }

    // ------------------------------------------------------------------------------------------
    // XML helpers
    // ------------------------------------------------------------------------------------------

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun tag(xml: String, name: String): String? =
        Regex("<(?:[\\w-]+:)?$name(?:\\s[^>]*)?>([^<]*)</", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)?.trim()

    private fun attrOf(xml: String, element: String, attr: String): Float? {
        val el = Regex("<(?:[\\w-]+:)?$element(\\s[^>]*)?/?>", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1) ?: return null
        return Regex("$attr\\s*=\\s*\"([^\"]*)\"").find(el)?.groupValues?.get(1)?.toFloatOrNull()
    }

    private fun envelope(body: String) =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" " +
            "xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\" xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" " +
            "xmlns:timg=\"http://www.onvif.org/ver20/imaging/wsdl\" xmlns:tptz=\"http://www.onvif.org/ver20/ptz/wsdl\" " +
            "xmlns:tt=\"http://www.onvif.org/ver10/schema\" xmlns:ter=\"http://www.onvif.org/ver10/error\">" +
            "<s:Body>$body</s:Body></s:Envelope>"

    private fun fault(role: String, sub: String, reason: String) = envelope(
        "<s:Fault><s:Code><s:Value>s:$role</s:Value><s:Subcode><s:Value>$sub</s:Value></s:Subcode></s:Code>" +
            "<s:Reason><s:Text xml:lang=\"en\">$reason</s:Text></s:Reason></s:Fault>"
    )

    // ------------------------------------------------------------------------------------------
    // Device service
    // ------------------------------------------------------------------------------------------

    private fun xaddr(host: String, svc: String) = "http://$host:$port/onvif/$svc"

    private fun device(op: String, body: String, host: String): String? {
        val s = backend.settings()
        return when (op) {
            "GetSystemDateAndTime" -> {
                val t = ZonedDateTime.now(ZoneOffset.UTC)
                val dt = "<tt:Time><tt:Hour>${t.hour}</tt:Hour><tt:Minute>${t.minute}</tt:Minute><tt:Second>${t.second}</tt:Second></tt:Time>" +
                    "<tt:Date><tt:Year>${t.year}</tt:Year><tt:Month>${t.monthValue}</tt:Month><tt:Day>${t.dayOfMonth}</tt:Day></tt:Date>"
                "<tds:GetSystemDateAndTimeResponse><tds:SystemDateAndTime><tt:DateTimeType>NTP</tt:DateTimeType>" +
                    "<tt:DaylightSavings>false</tt:DaylightSavings><tt:TimeZone><tt:TZ>UTC0</tt:TZ></tt:TimeZone>" +
                    "<tt:UTCDateTime>$dt</tt:UTCDateTime><tt:LocalDateTime>$dt</tt:LocalDateTime>" +
                    "</tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse>"
            }
            "GetDeviceInformation" ->
                "<tds:GetDeviceInformationResponse><tds:Manufacturer>${esc(Build.MANUFACTURER)}</tds:Manufacturer>" +
                    "<tds:Model>${esc(Build.MODEL)}</tds:Model><tds:FirmwareVersion>Android ${Build.VERSION.RELEASE} / NetCam Pro 1.0.0</tds:FirmwareVersion>" +
                    "<tds:SerialNumber>${backend.deviceUuid().take(18).replace("-", "")}</tds:SerialNumber>" +
                    "<tds:HardwareId>${esc(Build.HARDWARE)}</tds:HardwareId></tds:GetDeviceInformationResponse>"
            "GetCapabilities" ->
                "<tds:GetCapabilitiesResponse><tds:Capabilities>" +
                    "<tt:Device><tt:XAddr>${xaddr(host, "device_service")}</tt:XAddr>" +
                    "<tt:Network><tt:IPFilter>false</tt:IPFilter><tt:ZeroConfiguration>false</tt:ZeroConfiguration><tt:IPVersion6>false</tt:IPVersion6><tt:DynDNS>false</tt:DynDNS></tt:Network>" +
                    "<tt:System><tt:DiscoveryResolve>true</tt:DiscoveryResolve><tt:DiscoveryBye>true</tt:DiscoveryBye><tt:RemoteDiscovery>false</tt:RemoteDiscovery>" +
                    "<tt:SystemBackup>false</tt:SystemBackup><tt:SystemLogging>false</tt:SystemLogging><tt:FirmwareUpgrade>false</tt:FirmwareUpgrade>" +
                    "<tt:SupportedVersions><tt:Major>2</tt:Major><tt:Minor>60</tt:Minor></tt:SupportedVersions></tt:System>" +
                    "<tt:Security><tt:TLS1.1>false</tt:TLS1.1><tt:TLS1.2>false</tt:TLS1.2><tt:OnboardKeyGeneration>false</tt:OnboardKeyGeneration>" +
                    "<tt:AccessPolicyConfig>false</tt:AccessPolicyConfig><tt:X.509Token>false</tt:X.509Token><tt:SAMLToken>false</tt:SAMLToken>" +
                    "<tt:KerberosToken>false</tt:KerberosToken><tt:RELToken>false</tt:RELToken></tt:Security></tt:Device>" +
                    "<tt:Imaging><tt:XAddr>${xaddr(host, "imaging_service")}</tt:XAddr></tt:Imaging>" +
                    "<tt:Media><tt:XAddr>${xaddr(host, "media_service")}</tt:XAddr><tt:StreamingCapabilities><tt:RTPMulticast>false</tt:RTPMulticast>" +
                    "<tt:RTP_TCP>true</tt:RTP_TCP><tt:RTP_RTSP_TCP>true</tt:RTP_RTSP_TCP></tt:StreamingCapabilities></tt:Media>" +
                    "<tt:PTZ><tt:XAddr>${xaddr(host, "ptz_service")}</tt:XAddr></tt:PTZ>" +
                    "</tds:Capabilities></tds:GetCapabilitiesResponse>"
            "GetServices" -> {
                fun svc(ns: String, path: String, caps: String) =
                    "<tds:Service><tds:Namespace>$ns</tds:Namespace><tds:XAddr>${xaddr(host, path)}</tds:XAddr>$caps" +
                        "<tds:Version><tt:Major>2</tt:Major><tt:Minor>60</tt:Minor></tds:Version></tds:Service>"
                val withCaps = tag(body, "IncludeCapability") == "true"
                "<tds:GetServicesResponse>" +
                    svc("http://www.onvif.org/ver10/device/wsdl", "device_service", if (withCaps) "<tds:Capabilities>${deviceCaps()}</tds:Capabilities>" else "") +
                    svc("http://www.onvif.org/ver10/media/wsdl", "media_service", if (withCaps) "<tds:Capabilities>${mediaCaps()}</tds:Capabilities>" else "") +
                    svc("http://www.onvif.org/ver20/imaging/wsdl", "imaging_service", if (withCaps) "<tds:Capabilities><timg:Capabilities ImageStabilization=\"false\"/></tds:Capabilities>" else "") +
                    svc("http://www.onvif.org/ver20/ptz/wsdl", "ptz_service", if (withCaps) "<tds:Capabilities>${ptzCaps()}</tds:Capabilities>" else "") +
                    "</tds:GetServicesResponse>"
            }
            "GetServiceCapabilities" -> "<tds:GetServiceCapabilitiesResponse>${deviceCaps()}</tds:GetServiceCapabilitiesResponse>"
            "GetScopes" -> "<tds:GetScopesResponse>" + WsDiscovery.scopes(s.cameraName).joinToString("") {
                "<tds:Scopes><tt:ScopeDef>Fixed</tt:ScopeDef><tt:ScopeItem>$it</tt:ScopeItem></tds:Scopes>"
            } + "</tds:GetScopesResponse>"
            "GetHostname" -> "<tds:GetHostnameResponse><tds:HostnameInformation><tt:FromDHCP>true</tt:FromDHCP><tt:Name>${esc(s.cameraName.replace(' ', '-'))}</tt:Name></tds:HostnameInformation></tds:GetHostnameResponse>"
            "GetNetworkInterfaces" -> {
                val mac = backend.deviceUuid().replace("-", "").take(10).chunked(2).let { listOf("02") + it.take(5) }.joinToString(":")
                "<tds:GetNetworkInterfacesResponse><tds:NetworkInterfaces token=\"wlan0\"><tt:Enabled>true</tt:Enabled>" +
                    "<tt:Info><tt:Name>wlan0</tt:Name><tt:HwAddress>$mac</tt:HwAddress><tt:MTU>1500</tt:MTU></tt:Info>" +
                    "<tt:IPv4><tt:Enabled>true</tt:Enabled><tt:Config><tt:FromDHCP><tt:Address>$host</tt:Address><tt:PrefixLength>24</tt:PrefixLength></tt:FromDHCP>" +
                    "<tt:DHCP>true</tt:DHCP></tt:Config></tt:IPv4></tds:NetworkInterfaces></tds:GetNetworkInterfacesResponse>"
            }
            "GetNetworkProtocols" ->
                "<tds:GetNetworkProtocolsResponse><tds:NetworkProtocols><tt:Name>HTTP</tt:Name><tt:Enabled>true</tt:Enabled><tt:Port>$port</tt:Port></tds:NetworkProtocols>" +
                    "<tds:NetworkProtocols><tt:Name>RTSP</tt:Name><tt:Enabled>true</tt:Enabled><tt:Port>${backend.rtspPort()}</tt:Port></tds:NetworkProtocols></tds:GetNetworkProtocolsResponse>"
            "GetDiscoveryMode" -> "<tds:GetDiscoveryModeResponse><tds:DiscoveryMode>Discoverable</tds:DiscoveryMode></tds:GetDiscoveryModeResponse>"
            "GetEndpointReference" -> "<tds:GetEndpointReferenceResponse><tds:GUID>urn:uuid:${backend.deviceUuid()}</tds:GUID></tds:GetEndpointReferenceResponse>"
            "GetDNS" -> "<tds:GetDNSResponse><tds:DNSInformation><tt:FromDHCP>true</tt:FromDHCP></tds:DNSInformation></tds:GetDNSResponse>"
            "GetNTP" -> "<tds:GetNTPResponse><tds:NTPInformation><tt:FromDHCP>false</tt:FromDHCP></tds:NTPInformation></tds:GetNTPResponse>"
            "GetNetworkDefaultGateway" -> "<tds:GetNetworkDefaultGatewayResponse><tds:NetworkGateway/></tds:GetNetworkDefaultGatewayResponse>"
            "GetRelayOutputs" -> "<tds:GetRelayOutputsResponse/>"
            "GetUsers" -> "<tds:GetUsersResponse><tds:User><tt:Username>${esc(s.username)}</tt:Username><tt:UserLevel>Administrator</tt:UserLevel></tds:User></tds:GetUsersResponse>"
            "GetWsdlUrl" -> "<tds:GetWsdlUrlResponse><tds:WsdlUrl>https://www.onvif.org/specs/srv/media/ONVIF-Media-Service-Spec.pdf</tds:WsdlUrl></tds:GetWsdlUrlResponse>"
            "SetSystemDateAndTime" -> "<tds:SetSystemDateAndTimeResponse/>"
            else -> null
        }
    }

    private fun deviceCaps() =
        "<tds:Capabilities><tds:Network IPFilter=\"false\" ZeroConfiguration=\"false\" IPVersion6=\"false\" DynDNS=\"false\"/>" +
            "<tds:Security UsernameToken=\"true\" HttpDigest=\"true\" TLS1.1=\"false\" TLS1.2=\"false\"/>" +
            "<tds:System DiscoveryResolve=\"true\" DiscoveryBye=\"true\" RemoteDiscovery=\"false\"/></tds:Capabilities>"

    private fun mediaCaps() =
        "<trt:Capabilities SnapshotUri=\"false\" Rotation=\"false\" VideoSourceMode=\"false\" OSD=\"false\">" +
            "<trt:ProfileCapabilities MaximumNumberOfProfiles=\"1\"/>" +
            "<trt:StreamingCapabilities RTPMulticast=\"false\" RTP_TCP=\"true\" RTP_RTSP_TCP=\"true\" NonAggregateControl=\"false\" NoRTSPStreaming=\"false\"/></trt:Capabilities>"

    private fun ptzCaps() = "<tptz:Capabilities EFlip=\"false\" Reverse=\"false\" GetCompatibleConfigurations=\"false\" MoveStatus=\"false\" StatusPosition=\"true\"/>"

    // ------------------------------------------------------------------------------------------
    // Media service
    // ------------------------------------------------------------------------------------------

    private fun videoSourceCfg(s: StreamSettings, wrap: String) =
        "<trt:$wrap token=\"vsc_1\"><tt:Name>VideoSourceConfig</tt:Name><tt:UseCount>1</tt:UseCount><tt:SourceToken>video_source_1</tt:SourceToken>" +
            "<tt:Bounds x=\"0\" y=\"0\" width=\"${s.width}\" height=\"${s.height}\"/></trt:$wrap>"

    private fun encoderCfg(s: StreamSettings, ns: String, wrap: String) =
        "<$ns:$wrap token=\"vec_1\"><tt:Name>H264_Main</tt:Name><tt:UseCount>1</tt:UseCount><tt:Encoding>H264</tt:Encoding>" +
            "<tt:Resolution><tt:Width>${s.width}</tt:Width><tt:Height>${s.height}</tt:Height></tt:Resolution><tt:Quality>5</tt:Quality>" +
            "<tt:RateControl><tt:FrameRateLimit>${s.fps}</tt:FrameRateLimit><tt:EncodingInterval>1</tt:EncodingInterval><tt:BitrateLimit>${s.bitrateKbps}</tt:BitrateLimit></tt:RateControl>" +
            "<tt:H264><tt:GovLength>${s.fps * s.keyFrameIntervalSec}</tt:GovLength><tt:H264Profile>High</tt:H264Profile></tt:H264>" +
            "<tt:Multicast><tt:Address><tt:Type>IPv4</tt:Type><tt:IPv4Address>0.0.0.0</tt:IPv4Address></tt:Address><tt:Port>0</tt:Port><tt:TTL>1</tt:TTL><tt:AutoStart>false</tt:AutoStart></tt:Multicast>" +
            "<tt:SessionTimeout>PT60S</tt:SessionTimeout></$ns:$wrap>"

    private fun ptzCfg(wrap: String) =
        "<$wrap token=\"ptz_config_1\"><tt:Name>DigitalPTZ</tt:Name><tt:UseCount>1</tt:UseCount><tt:NodeToken>ptz_node_1</tt:NodeToken>" +
            "<tt:DefaultAbsolutePantTiltPositionSpace>$PT_POS</tt:DefaultAbsolutePantTiltPositionSpace>" +
            "<tt:DefaultAbsoluteZoomPositionSpace>$Z_POS</tt:DefaultAbsoluteZoomPositionSpace>" +
            "<tt:DefaultContinuousPanTiltVelocitySpace>$PT_VEL</tt:DefaultContinuousPanTiltVelocitySpace>" +
            "<tt:DefaultContinuousZoomVelocitySpace>$Z_VEL</tt:DefaultContinuousZoomVelocitySpace>" +
            "<tt:DefaultPTZTimeout>PT5S</tt:DefaultPTZTimeout></$wrap>"

    private fun profile(s: StreamSettings, wrap: String) =
        "<trt:$wrap token=\"profile_1\" fixed=\"true\"><tt:Name>MainStream</tt:Name>" +
            videoSourceCfg(s, "VideoSourceConfiguration").replace("trt:", "tt:") +
            encoderCfg(s, "tt", "VideoEncoderConfiguration") +
            ptzCfg("tt:PTZConfiguration") +
            "</trt:$wrap>"

    private fun media(op: String, body: String, host: String): String? {
        val s = backend.settings()
        val c = backend.caps()
        return when (op) {
            "GetServiceCapabilities" -> "<trt:GetServiceCapabilitiesResponse>${mediaCaps()}</trt:GetServiceCapabilitiesResponse>"
            "GetProfiles" -> "<trt:GetProfilesResponse>${profile(s, "Profiles")}</trt:GetProfilesResponse>"
            "GetProfile" -> "<trt:GetProfileResponse>${profile(s, "Profile")}</trt:GetProfileResponse>"
            "GetVideoSources" ->
                "<trt:GetVideoSourcesResponse><trt:VideoSources token=\"video_source_1\"><tt:Framerate>${s.fps}</tt:Framerate>" +
                    "<tt:Resolution><tt:Width>${s.width}</tt:Width><tt:Height>${s.height}</tt:Height></tt:Resolution></trt:VideoSources></trt:GetVideoSourcesResponse>"
            "GetVideoSourceConfigurations", "GetCompatibleVideoSourceConfigurations" ->
                "<trt:${op}Response>${videoSourceCfg(s, "Configurations")}</trt:${op}Response>"
            "GetVideoSourceConfiguration" -> "<trt:GetVideoSourceConfigurationResponse>${videoSourceCfg(s, "Configuration")}</trt:GetVideoSourceConfigurationResponse>"
            "GetVideoEncoderConfigurations", "GetCompatibleVideoEncoderConfigurations" ->
                "<trt:${op}Response>${encoderCfg(s, "trt", "Configurations")}</trt:${op}Response>"
            "GetVideoEncoderConfiguration" -> "<trt:GetVideoEncoderConfigurationResponse>${encoderCfg(s, "trt", "Configuration")}</trt:GetVideoEncoderConfigurationResponse>"
            "GetVideoEncoderConfigurationOptions" -> {
                val res = (c?.presets?.map { it.width to it.height }?.distinct()?.ifEmpty { null } ?: listOf(s.width to s.height))
                val maxFps = c?.presets?.maxOfOrNull { it.fps } ?: s.fps
                "<trt:GetVideoEncoderConfigurationOptionsResponse><trt:Options><tt:QualityRange><tt:Min>1</tt:Min><tt:Max>10</tt:Max></tt:QualityRange>" +
                    "<tt:H264>" + res.joinToString("") { "<tt:ResolutionsAvailable><tt:Width>${it.first}</tt:Width><tt:Height>${it.second}</tt:Height></tt:ResolutionsAvailable>" } +
                    "<tt:GovLengthRange><tt:Min>1</tt:Min><tt:Max>120</tt:Max></tt:GovLengthRange>" +
                    "<tt:FrameRateRange><tt:Min>1</tt:Min><tt:Max>$maxFps</tt:Max></tt:FrameRateRange>" +
                    "<tt:EncodingIntervalRange><tt:Min>1</tt:Min><tt:Max>1</tt:Max></tt:EncodingIntervalRange>" +
                    "<tt:H264ProfilesSupported>Main</tt:H264ProfilesSupported><tt:H264ProfilesSupported>High</tt:H264ProfilesSupported></tt:H264>" +
                    "<tt:Extension><tt:H264><tt:ResolutionsAvailable><tt:Width>${s.width}</tt:Width><tt:Height>${s.height}</tt:Height></tt:ResolutionsAvailable>" +
                    "<tt:GovLengthRange><tt:Min>1</tt:Min><tt:Max>120</tt:Max></tt:GovLengthRange><tt:FrameRateRange><tt:Min>1</tt:Min><tt:Max>$maxFps</tt:Max></tt:FrameRateRange>" +
                    "<tt:EncodingIntervalRange><tt:Min>1</tt:Min><tt:Max>1</tt:Max></tt:EncodingIntervalRange>" +
                    "<tt:H264ProfilesSupported>High</tt:H264ProfilesSupported>" +
                    "<tt:BitrateRange><tt:Min>500</tt:Min><tt:Max>60000</tt:Max></tt:BitrateRange></tt:H264></tt:Extension>" +
                    "</trt:Options></trt:GetVideoEncoderConfigurationOptionsResponse>"
            }
            "GetStreamUri" -> {
                val path = s.rtspPath.trim('/')
                "<trt:GetStreamUriResponse><trt:MediaUri><tt:Uri>rtsp://$host:${backend.rtspPort()}/$path</tt:Uri>" +
                    "<tt:InvalidAfterConnect>false</tt:InvalidAfterConnect><tt:InvalidAfterReboot>false</tt:InvalidAfterReboot><tt:Timeout>PT0S</tt:Timeout></trt:MediaUri></trt:GetStreamUriResponse>"
            }
            "GetAudioSources" -> "<trt:GetAudioSourcesResponse/>"
            "GetAudioSourceConfigurations" -> "<trt:GetAudioSourceConfigurationsResponse/>"
            "GetAudioEncoderConfigurations" -> "<trt:GetAudioEncoderConfigurationsResponse/>"
            "GetMetadataConfigurations" -> "<trt:GetMetadataConfigurationsResponse/>"
            "GetAudioOutputs" -> "<trt:GetAudioOutputsResponse/>"
            "SetSynchronizationPoint" -> { backend.requestKeyFrame(); "<trt:SetSynchronizationPointResponse/>" }
            "SetVideoEncoderConfiguration" -> {
                val w = tag(body, "Width")?.toIntOrNull() ?: s.width
                val h = tag(body, "Height")?.toIntOrNull() ?: s.height
                val f = tag(body, "FrameRateLimit")?.toIntOrNull() ?: s.fps
                val b = tag(body, "BitrateLimit")?.toIntOrNull() ?: s.bitrateKbps
                backend.applyVideoConfig(w, h, f, b)
                "<trt:SetVideoEncoderConfigurationResponse/>"
            }
            "AddVideoEncoderConfiguration", "AddVideoSourceConfiguration", "RemoveVideoEncoderConfiguration", "RemoveVideoSourceConfiguration",
            "AddPTZConfiguration", "RemovePTZConfiguration" -> "<trt:${op}Response/>"
            else -> null
        }
    }

    // ------------------------------------------------------------------------------------------
    // Imaging service
    // ------------------------------------------------------------------------------------------

    private fun isoToDb(iso: Int) = (20 * log10(iso.coerceAtLeast(1) / 100.0)).toFloat()
    private fun dbToIso(db: Float) = (100 * 10.0.pow(db / 20.0)).roundToInt()

    private fun imaging(op: String, body: String): String? {
        val c = backend.controls()
        val cap = backend.caps()
        val live = backend.live()
        return when (op) {
            "GetServiceCapabilities" -> "<timg:GetServiceCapabilitiesResponse><timg:Capabilities ImageStabilization=\"false\"/></timg:GetServiceCapabilitiesResponse>"
            "GetImagingSettings" -> {
                val manual = c.manualExposure
                val expUs = (if (live.exposureNs > 0) live.exposureNs else c.exposureNs) / 1000
                val iso = if (live.iso > 0) live.iso else c.iso
                "<timg:GetImagingSettingsResponse><timg:ImagingSettings>" +
                    "<tt:Brightness>${((c.brightness + 1) * 50)}</tt:Brightness>" +
                    "<tt:ColorSaturation>${c.saturation * 50}</tt:ColorSaturation>" +
                    "<tt:Contrast>${((c.contrast + 1) * 50)}</tt:Contrast>" +
                    "<tt:Exposure><tt:Mode>${if (manual) "MANUAL" else "AUTO"}</tt:Mode><tt:ExposureTime>$expUs</tt:ExposureTime><tt:Gain>${isoToDb(iso)}</tt:Gain></tt:Exposure>" +
                    "<tt:Focus><tt:AutoFocusMode>${if (c.focusMode == FocusMode.MANUAL) "MANUAL" else "AUTO"}</tt:AutoFocusMode><tt:DefaultSpeed>1</tt:DefaultSpeed></tt:Focus>" +
                    "<tt:Sharpness>${c.sharpness * 50}</tt:Sharpness>" +
                    "<tt:WhiteBalance><tt:Mode>${if (c.wbMode == WbMode.KELVIN) "MANUAL" else "AUTO"}</tt:Mode></tt:WhiteBalance>" +
                    "</timg:ImagingSettings></timg:GetImagingSettingsResponse>"
            }
            "SetImagingSettings" -> {
                backend.updateControls { cur ->
                    var n = cur
                    tag(body, "Brightness")?.toFloatOrNull()?.let { n = n.copy(brightness = (it / 50f - 1f).coerceIn(-1f, 1f)) }
                    tag(body, "Contrast")?.toFloatOrNull()?.let { n = n.copy(contrast = (it / 50f - 1f).coerceIn(-1f, 1f)) }
                    tag(body, "ColorSaturation")?.toFloatOrNull()?.let { n = n.copy(saturation = (it / 50f).coerceIn(0f, 2f)) }
                    tag(body, "Sharpness")?.toFloatOrNull()?.let { n = n.copy(sharpness = if (it < 33) 0 else if (it < 66) 1 else 2) }
                    when (tag(body, "Mode")?.uppercase()) {
                        "AUTO" -> n = n.copy(isoAuto = true, shutterAuto = true)
                        "MANUAL" -> {
                            val us = tag(body, "ExposureTime")?.toFloatOrNull()
                            val g = tag(body, "Gain")?.toFloatOrNull()
                            n = n.copy(isoAuto = false, shutterAuto = false,
                                exposureNs = if (us != null) (us * 1000).toLong() else n.exposureNs,
                                iso = if (g != null) dbToIso(g) else n.iso)
                        }
                    }
                    when (tag(body, "AutoFocusMode")?.uppercase()) {
                        "AUTO" -> n = n.copy(focusMode = FocusMode.CONTINUOUS)
                        "MANUAL" -> n = n.copy(focusMode = FocusMode.MANUAL)
                    }
                    n
                }
                "<timg:SetImagingSettingsResponse/>"
            }
            "GetOptions" -> {
                val minUs = (cap?.exposureMinNs ?: 100_000) / 1000
                val maxUs = (cap?.exposureMaxNs ?: 100_000_000) / 1000
                val minDb = isoToDb(cap?.isoMin ?: 50); val maxDb = isoToDb(cap?.isoMax ?: 3200)
                val modes = if (cap?.manualExposureSupported == true) "<tt:Mode>AUTO</tt:Mode><tt:Mode>MANUAL</tt:Mode>" else "<tt:Mode>AUTO</tt:Mode>"
                "<timg:GetOptionsResponse><timg:ImagingOptions>" +
                    "<tt:Brightness><tt:Min>0</tt:Min><tt:Max>100</tt:Max></tt:Brightness>" +
                    "<tt:ColorSaturation><tt:Min>0</tt:Min><tt:Max>100</tt:Max></tt:ColorSaturation>" +
                    "<tt:Contrast><tt:Min>0</tt:Min><tt:Max>100</tt:Max></tt:Contrast>" +
                    "<tt:Exposure>$modes<tt:MinExposureTime><tt:Min>$minUs</tt:Min><tt:Max>$maxUs</tt:Max></tt:MinExposureTime>" +
                    "<tt:MaxExposureTime><tt:Min>$minUs</tt:Min><tt:Max>$maxUs</tt:Max></tt:MaxExposureTime>" +
                    "<tt:MinGain><tt:Min>$minDb</tt:Min><tt:Max>$maxDb</tt:Max></tt:MinGain><tt:MaxGain><tt:Min>$minDb</tt:Min><tt:Max>$maxDb</tt:Max></tt:MaxGain>" +
                    "<tt:ExposureTime><tt:Min>$minUs</tt:Min><tt:Max>$maxUs</tt:Max></tt:ExposureTime><tt:Gain><tt:Min>$minDb</tt:Min><tt:Max>$maxDb</tt:Max></tt:Gain></tt:Exposure>" +
                    "<tt:Focus><tt:AutoFocusModes>AUTO</tt:AutoFocusModes>" + (if (cap?.manualFocusSupported == true) "<tt:AutoFocusModes>MANUAL</tt:AutoFocusModes>" else "") +
                    "<tt:DefaultSpeed><tt:Min>1</tt:Min><tt:Max>1</tt:Max></tt:DefaultSpeed></tt:Focus>" +
                    "<tt:Sharpness><tt:Min>0</tt:Min><tt:Max>100</tt:Max></tt:Sharpness>" +
                    "<tt:WhiteBalance><tt:Mode>AUTO</tt:Mode></tt:WhiteBalance>" +
                    "</timg:ImagingOptions></timg:GetOptionsResponse>"
            }
            "GetStatus" -> "<timg:GetStatusResponse><timg:Status><tt:FocusStatus20><tt:Position>${live.focusDiopters}</tt:Position><tt:MoveStatus>IDLE</tt:MoveStatus></tt:FocusStatus20></timg:Status></timg:GetStatusResponse>"
            else -> null
        }
    }

    // ------------------------------------------------------------------------------------------
    // PTZ service (digital pan / tilt / zoom via sensor crop region)
    // ------------------------------------------------------------------------------------------

    private fun ptzService(op: String, body: String): String? {
        val cap = backend.caps()
        val maxZoom = cap?.maxZoom ?: 1f
        return when (op) {
            "GetServiceCapabilities" -> "<tptz:GetServiceCapabilitiesResponse>${ptzCaps()}</tptz:GetServiceCapabilitiesResponse>"
            "GetNodes" -> "<tptz:GetNodesResponse>${ptzNode()}</tptz:GetNodesResponse>"
            "GetNode" -> "<tptz:GetNodeResponse>${ptzNode()}</tptz:GetNodeResponse>"
            "GetConfigurations" -> "<tptz:GetConfigurationsResponse>${ptzCfg("tptz:PTZConfiguration")}</tptz:GetConfigurationsResponse>"
            "GetConfiguration" -> "<tptz:GetConfigurationResponse>${ptzCfg("tptz:PTZConfiguration")}</tptz:GetConfigurationResponse>"
            "GetConfigurationOptions" ->
                "<tptz:GetConfigurationOptionsResponse><tptz:PTZConfigurationOptions><tt:Spaces>${ptzSpaces()}</tt:Spaces>" +
                    "<tt:PTZTimeout><tt:Min>PT0S</tt:Min><tt:Max>PT60S</tt:Max></tt:PTZTimeout></tptz:PTZConfigurationOptions></tptz:GetConfigurationOptionsResponse>"
            "GetStatus" -> {
                val c = backend.controls()
                val z = if (maxZoom > 1f) (c.zoom - 1f) / (maxZoom - 1f) else 0f
                "<tptz:GetStatusResponse><tptz:PTZStatus><tt:Position><tt:PanTilt x=\"${c.panX}\" y=\"${-c.panY}\" space=\"$PT_POS\"/>" +
                    "<tt:Zoom x=\"$z\" space=\"$Z_POS\"/></tt:Position><tt:MoveStatus><tt:PanTilt>IDLE</tt:PanTilt><tt:Zoom>IDLE</tt:Zoom></tt:MoveStatus>" +
                    "<tt:UtcTime>${ZonedDateTime.now(ZoneOffset.UTC).toString().substringBefore('[')}</tt:UtcTime></tptz:PTZStatus></tptz:GetStatusResponse>"
            }
            "ContinuousMove" -> {
                val vx = attrOf(body, "PanTilt", "x") ?: 0f
                val vy = attrOf(body, "PanTilt", "y") ?: 0f
                val vz = attrOf(body, "Zoom", "x") ?: 0f
                val timeout = tag(body, "Timeout")?.let { parseDurationMs(it) } ?: 5000L
                ptz.continuous(vx, vy, vz, timeout)
                "<tptz:ContinuousMoveResponse/>"
            }
            "Stop" -> { ptz.stopAll(); "<tptz:StopResponse/>" }
            "AbsoluteMove" -> {
                val px = attrOf(body, "PanTilt", "x"); val py = attrOf(body, "PanTilt", "y"); val pz = attrOf(body, "Zoom", "x")
                backend.updateControls { c ->
                    c.copy(
                        panX = px?.coerceIn(-1f, 1f) ?: c.panX,
                        panY = py?.let { -it.coerceIn(-1f, 1f) } ?: c.panY,
                        zoom = pz?.let { 1f + it.coerceIn(0f, 1f) * (maxZoom - 1f) } ?: c.zoom
                    )
                }
                "<tptz:AbsoluteMoveResponse/>"
            }
            "RelativeMove" -> {
                val dx = attrOf(body, "PanTilt", "x") ?: 0f; val dy = attrOf(body, "PanTilt", "y") ?: 0f; val dz = attrOf(body, "Zoom", "x") ?: 0f
                backend.updateControls { c ->
                    c.copy(
                        panX = (c.panX + dx).coerceIn(-1f, 1f), panY = (c.panY - dy).coerceIn(-1f, 1f),
                        zoom = (c.zoom + dz * (maxZoom - 1f)).coerceIn(1f, maxZoom)
                    )
                }
                "<tptz:RelativeMoveResponse/>"
            }
            "GotoHomePosition" -> {
                backend.updateControls { it.copy(panX = 0f, panY = 0f, zoom = 1f) }
                "<tptz:GotoHomePositionResponse/>"
            }
            "GetPresets" -> "<tptz:GetPresetsResponse/>"
            else -> null
        }
    }

    private fun parseDurationMs(d: String): Long {
        val m = Regex("PT(?:(\\d+)M)?(?:(\\d+(?:\\.\\d+)?)S)?").find(d) ?: return 5000
        return ((m.groupValues[1].toLongOrNull() ?: 0) * 60_000 + ((m.groupValues[2].toDoubleOrNull() ?: 0.0) * 1000).toLong())
            .coerceAtLeast(200)
    }

    private fun ptzSpaces() =
        "<tt:AbsolutePanTiltPositionSpace><tt:URI>$PT_POS</tt:URI><tt:XRange><tt:Min>-1</tt:Min><tt:Max>1</tt:Max></tt:XRange><tt:YRange><tt:Min>-1</tt:Min><tt:Max>1</tt:Max></tt:YRange></tt:AbsolutePanTiltPositionSpace>" +
            "<tt:AbsoluteZoomPositionSpace><tt:URI>$Z_POS</tt:URI><tt:XRange><tt:Min>0</tt:Min><tt:Max>1</tt:Max></tt:XRange></tt:AbsoluteZoomPositionSpace>" +
            "<tt:ContinuousPanTiltVelocitySpace><tt:URI>$PT_VEL</tt:URI><tt:XRange><tt:Min>-1</tt:Min><tt:Max>1</tt:Max></tt:XRange><tt:YRange><tt:Min>-1</tt:Min><tt:Max>1</tt:Max></tt:YRange></tt:ContinuousPanTiltVelocitySpace>" +
            "<tt:ContinuousZoomVelocitySpace><tt:URI>$Z_VEL</tt:URI><tt:XRange><tt:Min>-1</tt:Min><tt:Max>1</tt:Max></tt:XRange></tt:ContinuousZoomVelocitySpace>"

    private fun ptzNode() =
        "<tptz:PTZNode token=\"ptz_node_1\" FixedHomePosition=\"true\"><tt:Name>Digital PTZ</tt:Name><tt:SupportedPTZSpaces>${ptzSpaces()}</tt:SupportedPTZSpaces>" +
            "<tt:MaximumNumberOfPresets>0</tt:MaximumNumberOfPresets><tt:HomeSupported>true</tt:HomeSupported></tptz:PTZNode>"

    companion object {
        private const val TAG = "OnvifServer"
        const val PT_POS = "http://www.onvif.org/ver10/tptz/PanTiltSpaces/PositionGenericSpace"
        const val Z_POS = "http://www.onvif.org/ver10/tptz/ZoomSpaces/PositionGenericSpace"
        const val PT_VEL = "http://www.onvif.org/ver10/tptz/PanTiltSpaces/VelocityGenericSpace"
        const val Z_VEL = "http://www.onvif.org/ver10/tptz/ZoomSpaces/VelocityGenericSpace"
    }
}

/** Runs ONVIF ContinuousMove requests as smooth digital pan/tilt/zoom until Stop or timeout. */
class PtzController(private val backend: OnvifBackend) {
    @Volatile private var vx = 0f
    @Volatile private var vy = 0f
    @Volatile private var vz = 0f
    @Volatile private var until = 0L
    private var thread: Thread? = null

    @Synchronized
    fun continuous(x: Float, y: Float, z: Float, timeoutMs: Long) {
        vx = x; vy = y; vz = z
        until = System.currentTimeMillis() + timeoutMs
        if (thread?.isAlive == true) return
        thread = Thread({
            var last = System.currentTimeMillis()
            while (System.currentTimeMillis() < until && (vx != 0f || vy != 0f || vz != 0f)) {
                Thread.sleep(40)
                val now = System.currentTimeMillis()
                val dt = (now - last) / 1000f
                last = now
                backend.updateControls { c ->
                    val maxZ = backend.caps()?.maxZoom ?: 1f
                    c.copy(
                        panX = (c.panX + vx * dt * 0.6f).coerceIn(-1f, 1f),
                        panY = (c.panY - vy * dt * 0.6f).coerceIn(-1f, 1f),
                        zoom = (c.zoom + vz * dt * (maxZ - 1f) * 0.5f).coerceIn(1f, maxZ)
                    )
                }
            }
        }, "PtzMove").also { it.isDaemon = true; it.start() }
    }

    fun stopAll() { vx = 0f; vy = 0f; vz = 0f; until = 0L }
}
