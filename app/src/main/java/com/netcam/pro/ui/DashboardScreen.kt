package com.netcam.pro.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netcam.pro.core.StreamManager
import com.netcam.pro.data.FocusMode
import com.netcam.pro.data.WbMode

@Composable
fun DashboardScreen(manager: StreamManager, onToggleStream: (Boolean) -> Unit, goStream: () -> Unit) {
    val ctx = LocalContext.current
    val settings by manager.settings.collectAsStateWithLifecycle()
    val service by manager.service.collectAsStateWithLifecycle()
    val stats by manager.stats.collectAsStateWithLifecycle()
    val cam by manager.engine.status.collectAsStateWithLifecycle()
    val live by manager.engine.live.collectAsStateWithLifecycle()
    val controls by manager.controls.collectAsStateWithLifecycle()
    val lens by manager.activeLens.collectAsStateWithLifecycle()
    val net by manager.network.state.collectAsStateWithLifecycle()

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PrimaryButton(
            if (service.streaming) "■  Stop streaming" else "▶  Start streaming",
            Modifier.weight(1.4f), danger = service.streaming
        ) { onToggleStream(!service.streaming) }
        GhostButton("Switch camera", Modifier.weight(1f)) { manager.switchCamera() }
        GhostButton("Restart", Modifier.weight(0.8f)) { manager.restartCamera() }
    }

    service.error?.let { Text("⚠ $it", color = Bad, fontSize = 12.sp) }
    cam.error?.let { Text("⚠ $it", color = Bad, fontSize = 12.sp) }

    SectionCard("Camera") {
        StatusRow("Status", cam.message, if (cam.open) Good else Warn, ok = cam.open)
        StatusRow("Lens", lens?.label ?: "—")
        StatusRow("Resolution", "${settings.width}×${settings.height}")
        StatusRow("Frame rate", "${settings.fps} fps target · ${"%.1f".format(live.captureFps)} actual")
        StatusRow("Bitrate", "${settings.bitrateKbps} kbps ${settings.codec.label}")
        StatusRow("ISO", if (controls.isoAuto) "Auto (${live.iso})" else "${controls.iso}")
        StatusRow("Shutter", if (controls.shutterAuto) "Auto (${fmtShutter(live.exposureNs)})" else fmtShutter(controls.exposureNs))
        StatusRow("Focus", when (controls.focusMode) {
            FocusMode.CONTINUOUS -> "Continuous AF"
            FocusMode.SINGLE -> "Single AF"
            FocusMode.MANUAL -> "Manual"
        } + if (controls.focusLock) " (locked)" else "")
        StatusRow("White balance", when (controls.wbMode) {
            WbMode.AUTO -> "Auto"
            WbMode.PRESET -> controls.wbPreset.label
            WbMode.KELVIN -> "${controls.kelvin} K"
        })
    }

    SectionCard("Connection") {
        StatusRow("Streaming", service.message, if (service.streaming) Good else TextDim, ok = service.streaming)
        StatusRow("Network", if (net.ip != null) "${net.ip}  (${net.iface}${if (net.band.isNotEmpty()) ", ${net.band}" else ""})" else "Not connected",
            ok = net.ip != null)
        StatusRow("Connected clients", stats.clients.toString())
        manager.rtspUrl()?.let { StatusRow("RTSP", it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostButton("Copy RTSP URL", Modifier.weight(1f), enabled = manager.rtspUrl() != null) {
                manager.rtspUrl()?.let { copyToClipboard(ctx, "RTSP URL", it) }
            }
            GhostButton("Streaming dashboard", Modifier.weight(1f)) { goStream() }
        }
    }
}
