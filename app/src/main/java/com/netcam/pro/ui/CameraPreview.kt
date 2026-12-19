package com.netcam.pro.ui

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netcam.pro.core.StreamManager

/**
 * Live Camera2 preview. In "as streamed" mode the preview is rotated to match the sensor-native
 * landscape frame that is actually encoded and sent to Windows/OBS; in "upright" mode it is shown
 * the way a normal camera app would.
 */
@Composable
fun CameraPreview(manager: StreamManager, asStreamed: Boolean, modifier: Modifier = Modifier) {
    val settings by manager.settings.collectAsStateWithLifecycle()
    val status by manager.engine.status.collectAsStateWithLifecycle()
    val caps by manager.engine.caps.collectAsStateWithLifecycle()
    val service by manager.service.collectAsStateWithLifecycle()
    val sensor = caps?.sensorOrientation ?: 90

    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(settings.width.toFloat() / settings.height)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { manager.engine.setPreview(st) }
                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { manager.engine.setPreview(null); return true }
                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                    }
                }
            },
            update = { tv ->
                val bw = status.previewWidth; val bh = status.previewHeight
                tv.post { applyTransform(tv, asStreamed, sensor, bw, bh) }
                tv.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> applyTransform(v as TextureView, asStreamed, sensor, bw, bh) }
            }
        )
        if (!status.open) {
            Column(Modifier.align(Alignment.Center).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(status.message, color = Color.White, fontSize = 13.sp)
                status.error?.let { Text(it, color = Bad, fontSize = 11.sp) }
            }
        }
        Row(Modifier.align(Alignment.TopStart).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (service.streaming) Pill("● STREAMING", Bad) else if (status.open) Pill("● PREVIEW", Good)
            Pill("${settings.width}×${settings.height} · ${settings.fps}", Accent)
        }
    }
}

private fun applyTransform(tv: TextureView, asStreamed: Boolean, sensor: Int, bw: Int, bh: Int) {
    val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
    if (vw <= 0f || vh <= 0f) return
    val cx = vw / 2f; val cy = vh / 2f
    val m = Matrix()
    val swapped = sensor % 180 == 90
    if (asStreamed) {
        if (swapped) m.postScale(vh / vw, vw / vh, cx, cy)
        m.postRotate(-sensor.toFloat(), cx, cy)
    } else {
        val bufAspect = if (bw > 0 && bh > 0) bw.toFloat() / bh else vw / vh
        val upright = if (swapped) 1f / bufAspect else bufAspect
        val va = vw / vh
        if (upright < va) m.postScale(upright / va, 1f, cx, cy) else m.postScale(1f, va / upright, cx, cy)
    }
    tv.setTransform(m)
}
