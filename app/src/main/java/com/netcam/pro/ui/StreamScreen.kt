package com.netcam.pro.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netcam.pro.codec.EncoderSupport
import com.netcam.pro.core.StreamManager
import com.netcam.pro.data.VideoCodec
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StreamScreen(manager: StreamManager, onToggleStream: (Boolean) -> Unit, goSettings: () -> Unit) {
    val ctx = LocalContext.current
    val s by manager.settings.collectAsStateWithLifecycle()
    val service by manager.service.collectAsStateWithLifecycle()
    val stats by manager.stats.collectAsStateWithLifecycle()
    val net by manager.network.state.collectAsStateWithLifecycle()
    val caps by manager.engine.caps.collectAsStateWithLifecycle()
    var showPw by remember { mutableStateOf(false) }
    val rtsp = manager.rtspUrl()
    val onvif = manager.onvifUrl()

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PrimaryButton(if (service.streaming) "■  Stop streaming" else "▶  Start streaming", Modifier.weight(1f), danger = service.streaming) {
            onToggleStream(!service.streaming)
        }
        GhostButton("Advanced settings", Modifier.weight(0.8f)) { goSettings() }
    }
    service.error?.let { Text("⚠ $it", color = Bad, fontSize = 12.sp) }
    if (service.thermalStatus >= 3) Text("🌡 Device is hot – bitrate reduced to ${service.effectiveBitrateKbps} kbps", color = Warn, fontSize = 12.sp)

    SectionCard("Servers") {
        StatusRow("RTSP server", if (service.rtspRunning) "Running on :${s.rtspPort}" else "Stopped", ok = service.rtspRunning)
        StatusRow("ONVIF server", when {
            service.onvifRunning -> "Running on :${s.onvifPort}"
            s.codec != VideoCodec.H264 -> "Off (needs H.264)"
            !s.onvifEnabled -> "Disabled in settings"
            else -> "Stopped"
        }, ok = service.onvifRunning)
        StatusRow("WS-Discovery", if (service.discoveryRunning) "Announcing on LAN (UDP 3702)" else "Not announcing", ok = service.discoveryRunning)
        StatusRow("IP address", net.ip ?: "no network", ok = net.ip != null)
        if (net.isWifi) StatusRow("Wi-Fi link", "${net.band} · ${net.linkMbps} Mbps · ${net.rssi} dBm")
        StatusRow("RTSP URL", rtsp ?: "—")
        StatusRow("ONVIF address", onvif ?: "—")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostButton("Copy RTSP URL", Modifier.weight(1f), enabled = rtsp != null) { copyToClipboard(ctx, "RTSP URL", rtsp!!) }
            GhostButton("Copy ONVIF address", Modifier.weight(1f), enabled = onvif != null) { copyToClipboard(ctx, "ONVIF address", onvif!!) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostButton("Restart camera", Modifier.weight(1f)) { manager.restartCamera() }
            GhostButton("Switch camera", Modifier.weight(1f)) { manager.switchCamera() }
        }
    }

    SectionCard("Live statistics") {
        StatusRow("Connected clients", stats.clients.toString())
        StatusRow("Outgoing bitrate", "${stats.bitrateKbps} kbps")
        StatusRow("Encoder frame rate", "%.1f fps".format(stats.fps))
        StatusRow("Capture→send latency", if (stats.pipelineLatencyMs >= 0) "${stats.pipelineLatencyMs} ms" else "n/a (non-realtime sensor clock)")
        StatusRow("Network RTT (RTCP)", if (stats.rttMs >= 0) "${stats.rttMs} ms" else "n/a – no RTCP receiver report yet")
        StatusRow("Dropped (slow client) events", stats.droppedFrames.toString())
        val hw = EncoderSupport.isHardware(s.codec.mime)
        StatusRow("Encoder", "${s.codec.label} · ${if (hw) "hardware" else "software"}", ok = hw)
    }

    SectionCard("Credentials", "Used for RTSP (Digest/Basic) and ONVIF (WS-Security / HTTP Digest).") {
        StatusRow("Authentication", if (s.authEnabled) "Enabled" else "DISABLED – anyone on your LAN can view", if (s.authEnabled) Good else Bad)
        StatusRow("Username", s.username)
        StatusRow("Password", if (showPw) s.password else "••••••••••")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostButton(if (showPw) "Hide password" else "Show password", Modifier.weight(1f)) { showPw = !showPw }
            GhostButton("Copy password", Modifier.weight(1f)) { copyToClipboard(ctx, "Password", s.password) }
        }
    }

    SectionCard("Video quality", "Only modes supported by this lens and the hardware encoder are listed.") {
        val presets = caps?.presets.orEmpty()
        if (presets.isEmpty()) Text("No presets detected for this lens.", fontSize = 12.sp, color = Warn)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            presets.forEach { p ->
                FilterChip(
                    selected = p.width == s.width && p.height == s.height && p.fps == s.fps,
                    onClick = { manager.applyPreset(p) }, label = { Text(p.label, fontSize = 12.sp) }
                )
            }
        }
        var br by remember(s.bitrateKbps) { mutableFloatStateOf(s.bitrateKbps.toFloat()) }
        SliderRow("Bitrate", "${(br / 100).roundToInt() * 100} kbps", br, 1000f..60000f,
            onFinished = { manager.applySettings { it.copy(bitrateKbps = (br / 100).roundToInt() * 100) } }) { br = it }
        Text("Codec", fontSize = 13.sp)
        val h265 = EncoderSupport.findEncoder("video/hevc") != null
        Segmented(listOf("H.264", "H.265"), s.codec.ordinal, listOf(true, h265)) {
            manager.applySettings { st -> st.copy(codec = VideoCodec.values()[it]) }
        }
        if (s.codec == VideoCodec.H265) Text("H.265 is RTSP-only: Windows network cameras and ONVIF Profile S require H.264, so ONVIF/WS-Discovery are switched off while H.265 is active.", fontSize = 11.sp, color = Warn)
        SwitchRow("Include microphone audio (AAC)", s.audioEnabled, manager.hasMicPermission(), "Grant the microphone permission first") {
            manager.applySettings { st -> st.copy(audioEnabled = it) }
        }
        Text("Changing resolution, frame rate, codec or audio restarts the encoder; clients reconnect automatically.", fontSize = 11.sp, color = TextDim)
    }
}
