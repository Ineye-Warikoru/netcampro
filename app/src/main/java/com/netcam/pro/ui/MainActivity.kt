package com.netcam.pro.ui

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.netcam.pro.NetCamApp
import com.netcam.pro.core.StreamManager
import com.netcam.pro.core.StreamingService

class MainActivity : ComponentActivity() {
    private val manager: StreamManager get() = (application as NetCamApp).manager
    private var permissionTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NetCamTheme {
                val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                    manager.onPermissionsChanged()
                    permissionTick++
                }
                val perms = buildList {
                    add(Manifest.permission.CAMERA)
                    add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                }.toTypedArray()
                AppRoot(
                    manager = manager,
                    permissionTick = permissionTick,
                    requestPermissions = { launcher.launch(perms) },
                    onToggleStream = { start ->
                        if (start) StreamingService.start(this) else StreamingService.stop(this)
                    }
                )
            }
        }
        if (manager.settings.value.autoStartStreaming && manager.hasCameraPermission()) StreamingService.start(this)
    }

    override fun onStart() {
        super.onStart()
        manager.network.refresh()
        manager.setAppVisible(true)
    }

    override fun onStop() {
        super.onStop()
        manager.setAppVisible(false)
    }
}
