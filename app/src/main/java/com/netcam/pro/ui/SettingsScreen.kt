package com.netcam.pro.ui

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netcam.pro.core.StreamManager
import com.netcam.pro.data.SettingsRepository

@Composable
private fun Field(label: String, value: String, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard), modifier = Modifier.fillMaxWidth()
    )
}

@Composable
fun SettingsScreen(manager: StreamManager) {
    val ctx = LocalContext.current
    val s by manager.settings.collectAsStateWithLifecycle()
    var name by remember(s.cameraName) { mutableStateOf(s.cameraName) }
    var rtspPort by remember(s.rtspPort) { mutableStateOf(s.rtspPort.toString()) }
    var onvifPort by remember(s.onvifPort) { mutableStateOf(s.onvifPort.toString()) }
    var path by remember(s.rtspPath) { mutableStateOf(s.rtspPath) }
    var user by remember(s.username) { mutableStateOf(s.username) }
    var pass by remember(s.password) { mutableStateOf(s.password) }
    var allow by remember(s.ipAllowList) { mutableStateOf(s.ipAllowList) }
    var msg by remember { mutableStateOf<String?>(null) }

    SectionCard("Network & identity", "Port changes restart the servers while streaming.") {
        Field("Camera name (shown in Windows)", name) { name = it }
        Field("RTSP port", rtspPort, KeyboardType.Number) { rtspPort = it.filter(Char::isDigit) }
        Field("ONVIF HTTP port", onvifPort, KeyboardType.Number) { onvifPort = it.filter(Char::isDigit) }
        Field("RTSP path", path) { path = it.trim('/') }
        SwitchRow("ONVIF + WS-Discovery (Windows camera discovery)", s.onvifEnabled) { manager.applySettings { st -> st.copy(onvifEnabled = it) } }
    }

    SectionCard("Security", "Credentials are stored encrypted with a non-exportable Android Keystore key.") {
        SwitchRow("Require username / password", s.authEnabled) { manager.applySettings { st -> st.copy(authEnabled = it) } }
        Field("Username", user) { user = it.trim() }
        Field("Password", pass) { pass = it }
        GhostButton("Generate random password", Modifier.fillMaxWidth()) { pass = SettingsRepository.randomPassword() }
        Field("Allowed client IPs / CIDR (empty = whole LAN)", allow) { allow = it }
        Text("Example: 192.168.1.50, 192.168.1.0/28", fontSize = 11.sp, color = TextDim)
    }

    PrimaryButton("Apply & save", Modifier.fillMaxWidth()) {
        val rp = rtspPort.toIntOrNull(); val op = onvifPort.toIntOrNull()
        when {
            rp == null || rp !in 1024..65535 || op == null || op !in 1024..65535 -> msg = "Ports must be between 1024 and 65535"
            rp == op -> msg = "RTSP and ONVIF ports must differ"
            pass.length < 4 && s.authEnabled -> msg = "Password must have at least 4 characters"
            user.isEmpty() -> msg = "Username cannot be empty"
            else -> {
                manager.applySettings {
                    it.copy(cameraName = name.ifBlank { "NetCam Pro" }, rtspPort = rp, onvifPort = op,
                        rtspPath = path.ifBlank { "live" }, username = user, password = pass, ipAllowList = allow)
                }
                msg = "Saved"
            }
        }
    }
    msg?.let { Text(it, fontSize = 12.sp, color = if (it == "Saved") Good else Bad) }

    SectionCard("Reliability & power") {
        SwitchRow("Thermal protection (lower bitrate when hot)", s.thermalProtection) { manager.applySettings { st -> st.copy(thermalProtection = it) } }
        SwitchRow("Start streaming when the app opens", s.autoStartStreaming) { manager.applySettings { st -> st.copy(autoStartStreaming = it) } }
        Text("Keyframe interval", fontSize = 13.sp)
        Segmented(listOf("1 s", "2 s", "4 s"), listOf(1, 2, 4).indexOf(s.keyFrameIntervalSec).coerceAtLeast(0)) {
            manager.applySettings { st -> st.copy(keyFrameIntervalSec = listOf(1, 2, 4)[it]) }
        }
        val pm = ctx.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(ctx.packageName)
        StatusRow("Battery optimisation exemption", if (ignoring) "Granted" else "Not granted", ok = ignoring)
        if (!ignoring) GhostButton("Allow unrestricted background activity", Modifier.fillMaxWidth()) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
            } catch (e: Exception) {
                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        Text("Tip: for multi-hour sessions keep the phone on a charger, in a cool place, and set a 1080p30 preset.", fontSize = 11.sp, color = TextDim)
    }

    CapabilityReport(manager)
}

@Composable
fun CapabilityReport(manager: StreamManager) {
    val lenses by manager.lenses.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    SectionCard("Camera capability report", "Everything below is read from CameraCharacteristics at runtime.") {
        GhostButton(if (open) "Hide report" else "Show report for ${lenses.size} lens(es)", Modifier.fillMaxWidth()) { open = !open }
        if (open) {
            lenses.forEach { l ->
                val c = remember(l.key) { manager.catalog.caps(l) }
                Text(l.label, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, fontSize = 13.sp)
                if (c == null) { Text("  characteristics unavailable", fontSize = 11.sp, color = Warn); return@forEach }
                fun yn(b: Boolean) = if (b) "✔" else "✘"
                val lines = listOf(
                    "Hardware level ${c.hardwareLevel}",
                    "Manual sensor ${yn(c.manualSensor)} · Manual post-processing ${yn(c.manualPostProcessing)}",
                    "ISO ${c.isoMin}–${c.isoMax} · Exposure ${fmtShutter(c.exposureMinNs)}…${fmtShutter(c.exposureMaxNs)}",
                    "EV ${c.evMin}…${c.evMax} (step %.2f) · AE lock ${yn(c.aeLock)} · AWB lock ${yn(c.awbLock)}".format(c.evStep),
                    "Focus: min distance ${if (c.minFocusDiopters > 0) "%.0f cm".format(100 / c.minFocusDiopters) else "fixed"} · AF modes ${c.afModes.sorted()}",
                    "AWB modes ${c.awbModes.sorted()} · Kelvin-capable ${yn(c.manualWbSupported)}",
                    "OIS ${yn(c.ois)} · EIS ${yn(c.eis)} · Max digital zoom %.1f×".format(c.maxZoom),
                    "Tone curve ${yn(c.tonemapCurve)} · Edge modes ${c.edgeModes.sorted()}",
                    "FPS ranges ${c.fpsRanges.joinToString { "${it.first}-${it.last}" }}",
                    "Stream presets: ${c.presets.joinToString { it.label }.ifEmpty { "none" }}",
                    "Timestamp source ${if (c.timestampRealtime) "REALTIME" else "UNKNOWN"} · physical ids ${c.physicalIds}"
                )
                lines.forEach { Text("  $it", fontSize = 11.sp, color = TextDim) }
            }
        }
    }
}
