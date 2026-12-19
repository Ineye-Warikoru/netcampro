package com.netcam.pro.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netcam.pro.core.StreamManager

@Composable
private fun Step(n: Int, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$n.", color = Accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        Text(text, fontSize = 13.sp)
    }
}

@Composable
private fun Note(text: String, warn: Boolean = false) {
    Text(text, fontSize = 12.sp, color = if (warn) Warn else TextDim)
}

@Composable
fun GuideScreen(manager: StreamManager) {
    val s by manager.settings.collectAsStateWithLifecycle()
    val net by manager.network.state.collectAsStateWithLifecycle()
    val ip = net.ip ?: "PHONE_IP"
    val rtsp = "rtsp://$ip:${s.rtspPort}/${s.rtspPath.trim('/')}"
    val onvif = "http://$ip:${s.onvifPort}/onvif/device_service"

    SectionCard("1 · Get streaming") {
        Step(1, "Connect the phone and the PC to the same Wi-Fi network (guest/isolated networks block discovery). 5 GHz is strongly recommended.")
        Step(2, "Open the Stream tab and tap Start streaming. A notification keeps the stream alive when the screen is off.")
        Step(3, "Your addresses:  RTSP  $rtsp   ·   ONVIF  $onvif")
        Step(4, "Username: ${s.username}. The password is shown on the Stream tab (tap Show password).")
        Note("Mount the phone in landscape with the camera on the left side (looking at the screen). The stream is sensor-oriented, so the image is upright in that position. If it is upside-down, rotate it 180° in OBS (Transform → Rotate).")
    }

    SectionCard("2 · Windows 11 – appear as a network camera", "Settings → Bluetooth & devices → Cameras") {
        Step(1, "Make sure streaming is running and H.264 is selected (Stream tab → Video quality). ONVIF is turned off for H.265.")
        Step(2, "On the PC open Settings → Bluetooth & devices → Cameras and choose “Add camera” (labelled “Add device / Add a network camera” on some builds).")
        Step(3, "Windows probes the LAN using WS-Discovery (UDP 239.255.255.250:3702). “${s.cameraName}” should be listed – select it.")
        Step(4, "Enter the username and password from this app. Windows then reads the ONVIF profile and registers the camera in the Cameras list, where you can preview it and use the Camera app.")
        Step(5, "If it is not listed: allow the PC's network to be “Private” (Settings → Network → Wi-Fi → Properties), check the Windows firewall allows discovery, and try adding by address: $onvif")
        Note("Windows only accepts ONVIF Profile S devices that stream H.264 over RTSP. This app implements WS-Discovery, Device, Media, Imaging and PTZ services with WS-Security and HTTP Digest authentication, but Windows' behaviour differs between builds – verify on your own PC.", warn = true)
        Note("Many conferencing apps (Zoom, Teams, Discord) only list cameras that expose a Media Foundation/DirectShow interface and may not list Windows network cameras. If your app does not show it, use route 3 (OBS Virtual Camera) – it works everywhere.")
    }

    SectionCard("3 · OBS Studio → Discord, Zoom, Teams") {
        Step(1, "OBS: Sources → + → Media Source. Untick “Local File”.")
        Step(2, "Input:  $rtsp   (if authentication is on, use rtsp://${s.username}:PASSWORD@$ip:${s.rtspPort}/${s.rtspPath.trim('/')}).")
        Step(3, "Untick “Use hardware decoding when available” only if you see artefacts. Set Network Buffering to 0 MB / Reconnect delay 2 s for lowest latency.")
        Step(4, "Alternative: add a “VLC Video Source” with the same URL if you prefer VLC's decoder.")
        Step(5, "Click Start Virtual Camera in OBS, then choose “OBS Virtual Camera” in Discord, Zoom, Teams, Google Meet, etc.")
        Note("For audio enable “Include microphone audio” on the Stream tab; OBS plays it from the Media Source.")
    }

    SectionCard("4 · VLC / ffplay / other players") {
        Text("vlc $rtsp\nffplay -rtsp_transport tcp $rtsp", fontSize = 12.sp)
        Note("TCP transport is the most robust over Wi-Fi. UDP is also supported.")
    }

    SectionCard("5 · Troubleshooting") {
        Step(1, "No video / black: confirm the Camera tab shows a live preview and the Stream tab shows RTSP “Running”.")
        Step(2, "Stutter over Wi-Fi: lower the bitrate (e.g. 8 Mbps for 1080p30), use 5 GHz, or pick 720p.")
        Step(3, "Stream stops after a while: grant the battery-optimisation exemption (Settings tab) and keep the phone cool/charging.")
        Step(4, "Discovery fails: some routers block multicast (“AP isolation”, “IGMP snooping”). Use the manual RTSP URL.")
        Step(5, "Phone hotspot: works – connect the PC to the phone's hotspot; the app detects the hotspot interface automatically.")
    }

    SectionCard("6 · Honest limitations") {
        Note("• Audio and video use separate RTP streams; Windows' ONVIF client only consumes video.")
        Note("• Camera2 offers no true shutter-priority AE. Mixed manual/auto exposure is implemented with a software loop driven by a small luma stream.")
        Note("• Kelvin white balance is derived from calibrated sensor gains and a blackbody model: accurate relative changes, not a spectrophotometer.")
        Note("• Samsung exposes some lenses only through the logical camera; lens availability, 60 fps at 4K and manual controls depend on the firmware.")
        Note("• ONVIF Profile S + H.264 only; no HTTPS/TLS yet – use only on trusted networks.")
    }
}
