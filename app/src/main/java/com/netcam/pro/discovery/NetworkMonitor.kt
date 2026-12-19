package com.netcam.pro.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import com.netcam.pro.data.NetState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Watches the active LAN interface (Wi-Fi client, Wi-Fi hotspot or Ethernet/USB tether) and publishes
 * its IPv4 address. Combines ConnectivityManager callbacks with light polling so hotspot mode
 * (which has no "default network") is also detected.
 */
class NetworkMonitor(private val context: Context) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val handler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(NetState())
    val state: StateFlow<NetState> = _state.asStateFlow()
    private var started = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) = refresh()
    }

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            if (started) handler.postDelayed(this, 3000)
        }
    }

    fun start() {
        if (started) return
        started = true
        try { cm.registerDefaultNetworkCallback(callback) } catch (_: Exception) {}
        handler.post(poll)
    }

    fun stop() {
        started = false
        handler.removeCallbacks(poll)
        try { cm.unregisterNetworkCallback(callback) } catch (_: Exception) {}
    }

    fun refresh() {
        val s = read()
        if (s != _state.value) _state.value = s
    }

    @Suppress("DEPRECATION")
    private fun read(): NetState {
        var best: Triple<Int, String, String>? = null
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback || ni.isPointToPoint && !ni.name.startsWith("rndis")) continue
                val n = ni.name.lowercase()
                if (n.startsWith("rmnet") || n.startsWith("dummy") || n.startsWith("tun") || n.startsWith("p2p") || n.startsWith("v4-") || n.startsWith("ccmni")) continue
                val ip = ni.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    ?: continue
                val rank = when {
                    n.startsWith("wlan") -> 0
                    n.startsWith("swlan") || n.startsWith("ap") -> 1
                    n.startsWith("eth") -> 2
                    n.startsWith("rndis") -> 3
                    else -> 5
                }
                if (best == null || rank < best.first) best = Triple(rank, ni.name, ip.hostAddress ?: "")
            }
        } catch (_: Exception) {}
        val b = best ?: return NetState()
        var band = ""; var link = 0; var rssi = 0
        if (b.first == 0) {
            try {
                val info = wifi.connectionInfo
                val f = info.frequency
                band = when { f in 2400..2500 -> "2.4 GHz"; f in 4900..5900 -> "5 GHz"; f >= 5925 -> "6 GHz"; else -> "" }
                link = info.linkSpeed; rssi = info.rssi
            } catch (_: Exception) {}
        }
        return NetState(ip = b.third, iface = b.second, isWifi = b.first <= 1, band = band, linkMbps = link, rssi = rssi)
    }
}
