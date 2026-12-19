package com.netcam.pro.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.netcam.pro.NetCamApp
import com.netcam.pro.R
import com.netcam.pro.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

/**
 * Foreground service that keeps camera, encoder and servers alive when the screen is off or the app
 * is in the background. Holds a partial wake lock and a low-latency Wi-Fi lock while streaming.
 */
class StreamingService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var notifJob: Job? = null

    private val manager get() = (application as NetCamApp).manager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            manager.stopStreaming()
            release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        val notif = buildNotification("Starting stream…")
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (manager.hasMicPermission() && manager.settings.value.audioEnabled) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            startForeground(NOTIF_ID, notif, type)
        } catch (e: Exception) {
            stopSelf(); return START_NOT_STICKY
        }
        acquire()
        manager.startStreaming()
        notifJob?.cancel()
        notifJob = scope.launch {
            combine(manager.service, manager.stats, manager.network.state) { s, st, n -> Triple(s, st, n) }.collect { (s, st, n) ->
                val text = when {
                    s.error != null -> s.error
                    n.ip == null -> "Waiting for network…"
                    else -> "${manager.rtspUrl()}  •  ${st.clients} client(s)  •  ${st.bitrateKbps} kbps"
                }
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text ?: ""))
            }
        }
        return START_STICKY
    }

    private fun acquire() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "netcam:stream").apply { setReferenceCounted(false); acquire() }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "netcam:wifi").apply { setReferenceCounted(false); acquire() }
    }

    private fun release() {
        notifJob?.cancel()
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wake = null; wifiLock = null
    }

    override fun onDestroy() {
        release()
        scope.cancel()
        if (manager.service.value.streaming) manager.stopStreaming()
        super.onDestroy()
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_LOW)
        ch.description = "Shown while NetCam Pro is streaming"
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, StreamingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("NetCam Pro is streaming")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.netcam.pro.STOP"
        private const val CHANNEL = "stream"
        private const val NOTIF_ID = 42

        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, StreamingService::class.java))
        fun stop(ctx: Context) { ctx.startService(Intent(ctx, StreamingService::class.java).setAction(ACTION_STOP)) }
    }
}
