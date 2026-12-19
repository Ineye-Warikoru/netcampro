package com.netcam.pro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netcam.pro.core.StreamManager

private data class Tab(val icon: String, val label: String)

private val tabs = listOf(
    Tab("📷", "Camera"), Tab("🎛", "Controls"), Tab("📡", "Stream"), Tab("📖", "Guide"), Tab("⚙", "Settings")
)

@Composable
fun AppRoot(
    manager: StreamManager,
    permissionTick: Int,
    requestPermissions: () -> Unit,
    onToggleStream: (Boolean) -> Unit
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var asStreamed by rememberSaveable { mutableStateOf(false) }
    val hasCam = remember(permissionTick) { manager.hasCameraPermission() }
    val net by manager.network.state.collectAsStateWithLifecycle()
    val service by manager.service.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { if (!manager.hasCameraPermission()) requestPermissions() }

    Scaffold(
        containerColor = Bg,
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = {
            NavigationBar(containerColor = Surface1) {
                tabs.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i, onClick = { tab = i },
                        icon = { Text(t.icon, fontSize = 18.sp) },
                        label = { Text(t.label, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedTextColor = Accent, indicatorColor = AccentDim.copy(alpha = 0.45f),
                            unselectedTextColor = TextDim
                        )
                    )
                }
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("NetCam Pro", fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.weight(1f))
                if (net.ip != null) Pill("${net.ip}${if (net.band.isNotEmpty()) " · ${net.band}" else ""}", Good)
                else Pill("No network", Bad)
            }
            if (!hasCam) {
                PermissionPrompt(requestPermissions)
                return@Column
            }
            if (tab <= 2) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CameraPreview(manager, asStreamed, Modifier.fillMaxWidth(if (tab == 1) 0.62f else 1f))
                }
                if (tab == 0) {
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (asStreamed) "Preview shows the frame exactly as Windows/OBS receive it (sensor orientation)."
                            else "Upright preview. The stream itself is sensor-oriented landscape – mount the phone in landscape.",
                            fontSize = 11.sp, color = TextDim, modifier = Modifier.weight(1f)
                        )
                        Switch(checked = asStreamed, onCheckedChange = { asStreamed = it })
                    }
                }
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (tab) {
                    0 -> DashboardScreen(manager, onToggleStream, goStream = { tab = 2 })
                    1 -> ControlsScreen(manager)
                    2 -> StreamScreen(manager, onToggleStream, goSettings = { tab = 4 })
                    3 -> GuideScreen(manager)
                    else -> SettingsScreen(manager)
                }
            }
        }
    }
}

@Composable
private fun PermissionPrompt(request: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("📷", fontSize = 48.sp)
        Spacer(Modifier.height(12.dp))
        Text("Camera access needed", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Spacer(Modifier.height(8.dp))
        Text(
            "NetCam Pro streams directly from your camera over your local network. Nothing is uploaded and no account is required. " +
                "Microphone access is optional (for audio in the RTSP stream).",
            color = TextDim, textAlign = TextAlign.Center, fontSize = 13.sp
        )
        Spacer(Modifier.height(16.dp))
        PrimaryButton("Grant permissions", onClick = request)
    }
}
