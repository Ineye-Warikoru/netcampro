# NetCam Pro – Android network camera (RTSP + ONVIF Profile S)

Turns an Android phone (tuned for the Samsung Galaxy S22+, nothing hard-coded) into a manually
controllable network camera that

* streams **H.264** (optional **H.265**) + optional **AAC audio** over **RTSP** from a server running on the phone,
* is discoverable by **Windows 11** through **WS-Discovery + ONVIF Profile S** (Device, Media, Imaging, PTZ services),
* works with **OBS Studio**, VLC, ffplay, and – through *OBS Virtual Camera* – Discord, Zoom, Teams, Meet …
* works fully offline on the local network: no cloud, no account, no telemetry.

> **Build status:** the project compiles and packages (`assembleDebug`, `assembleRelease`) with
> Kotlin 2.0.21 / AGP 8.7.3 / compileSdk 35. It was **not** exercised on a physical Galaxy S22+ or a
> Windows 11 PC in the environment where it was written – see *Test plan* and *Known limitations*.

---------------------------------------------------------------------

## 1. Install the debug APK (no Android Studio needed)

1. Copy `NetCamPro-debug.apk` to the phone (USB, cloud drive, `adb install`).
2. On the phone open the file; allow *Install unknown apps* for your file manager/browser when asked.
3. Open **NetCam Pro** and grant **Camera** (required), **Microphone** (optional) and **Notifications**.

With ADB:

```
adb install -r NetCamPro-debug.apk
```

## 2. Build from source

Requirements: JDK 17, Android SDK (platform 35, build-tools 35), or just Android Studio Ladybug+.

```
cd android
echo "sdk.dir=/path/to/Android/Sdk" > local.properties     # Android Studio does this for you
./gradlew assembleDebug            # → app/build/outputs/apk/debug/app-debug.apk
```

### Release APK

```
keytool -genkeypair -v -keystore netcam-release.jks -alias netcam -keyalg RSA -keysize 2048 -validity 10000
cat > keystore.properties <<EOF
storeFile=netcam-release.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=netcam
keyPassword=YOUR_KEY_PASSWORD
EOF
./gradlew assembleRelease          # → app/build/outputs/apk/release/app-release.apk (signed, R8-minified)
```

Without `keystore.properties` the release build is produced **unsigned** (`app-release-unsigned.apk`); sign it with
`apksigner sign --ks netcam-release.jks app-release-unsigned.apk`. Keep the keystore and passwords out of git.

---------------------------------------------------------------------

## 3. Using the app

| Tab | What it does |
|---|---|
| **Camera** | Live preview, camera status, lens/resolution/fps/bitrate/ISO/shutter/focus/WB read-out, Start/Stop, Switch camera, Restart camera, IP + RTSP URL |
| **Controls** | Professional panel – lens, exposure, focus, white balance, image, zoom/stabilisation. Unsupported controls are greyed out with the reason |
| **Stream** | Server status, RTSP/ONVIF URLs + copy buttons, clients, bitrate, fps, latency/RTT, credentials, quality presets, bitrate, codec, audio |
| **Guide** | Step-by-step Windows 11 / OBS / VLC instructions filled in with your live addresses |
| **Settings** | Ports, camera name, RTSP path, username/password, IP allow-list, thermal protection, auto-start, battery exemption, full capability report |

Default URLs

```
RTSP : rtsp://PHONE_IP:8554/live
ONVIF: http://PHONE_IP:8080/onvif/device_service
```

Authentication is **on by default** with a random password generated on first start (shown on the *Stream* tab).

---------------------------------------------------------------------

## 4. Windows 11 integration guide

### 4.1 What Windows requires

Windows' native *network camera* support (Settings → Bluetooth & devices → Cameras → **Add camera**) discovers devices
with **WS-Discovery** (UDP multicast 239.255.255.250:3702, type `dn:NetworkVideoTransmitter`), reads the
**ONVIF Profile S** services (`GetCapabilities`, `GetProfiles`, `GetStreamUri`, …) and then pulls an **H.264 RTSP** stream.
NetCam Pro implements exactly those pieces:

| Requirement | Implementation |
|---|---|
| WS-Discovery Probe/ProbeMatches, Resolve, Hello, Bye | `discovery/WsDiscovery.kt` (multicast lock, per-interface join, scopes `Profile/Streaming`, `Profile/S`, `type/video_encoder`) |
| `GetSystemDateAndTime`, `GetCapabilities`, `GetServices`, `GetDeviceInformation`, `GetScopes`, `GetNetworkInterfaces`, … | `onvif/OnvifServer.kt` device service |
| `GetProfiles`, `GetVideoSources`, `GetVideoSourceConfigurations`, `GetVideoEncoderConfiguration(s/Options)`, `GetStreamUri`, `SetVideoEncoderConfiguration` | media service |
| `Get/SetImagingSettings`, `GetOptions`, `GetStatus` | imaging service → real Camera2 controls |
| `ContinuousMove`, `AbsoluteMove`, `RelativeMove`, `Stop`, `GetStatus`, `GotoHomePosition`, `GetNodes/Configurations` | PTZ service = digital pan/tilt/zoom via `SCALER_CROP_REGION` |
| Authentication | WS-Security UsernameToken (digest + text) **and** HTTP Digest/Basic; discovery-time calls (`GetSystemDateAndTime`, `GetCapabilities`, `GetServices`) stay open as the ONVIF spec requires |
| H.264 over RTSP (TCP interleaved or UDP) | `rtsp/RtspServer.kt` + `codec/VideoEncoder.kt` |

### 4.2 Steps

1. PC and phone on the same Wi-Fi/LAN; the PC's network profile must be **Private**.
2. Phone: *Stream* tab → codec **H.264** → **Start streaming**.
3. PC: *Settings → Bluetooth & devices → Cameras → Add camera*. Choose **NetCam Pro** and enter the credentials from the app.
4. It appears in the Cameras list (preview/test there). Apps that use Windows camera devices can then use it.

If it is not found: check the Windows firewall (allow *Network Discovery* on Private networks), disable router *AP/client isolation*
and verify multicast works (some mesh systems filter it). You can always add the RTSP URL manually in OBS/VLC.

### 4.3 Windows restrictions (documented, not hidden)

* Windows lists the camera in **Settings and the Camera app / apps using Media Foundation**. Several conferencing apps
  (Zoom, Teams, Discord, Meet) only enumerate *virtual or USB-class* cameras and may not show Windows network cameras.
  **Closest guaranteed route:** OBS Studio → Media Source (RTSP URL) → **Start Virtual Camera** → pick "OBS Virtual Camera".
* Windows only uses **H.264** from ONVIF Profile S devices. H.265 is available over plain RTSP only, so ONVIF/WS-Discovery
  are disabled while H.265 is selected instead of advertising something Windows cannot play.
* Windows' network-camera client reads **video only**; audio is delivered to RTSP clients such as OBS/VLC.
* Profile S is being retired by ONVIF in favour of Profile T (H.264/H.265, TLS); this app targets Profile S as requested.

### 4.4 OBS Studio

*Sources → + → Media Source →* untick **Local File** → Input `rtsp://admin:PASSWORD@PHONE_IP:8554/live` →
Network buffering 0 MB (lowest latency). Alternative: *VLC Video Source*.

---------------------------------------------------------------------

## 5. Architecture

```
com.netcam.pro
├─ camera/    CameraCatalog   – enumerates lenses (+ physical sub-cameras) and reads CameraCharacteristics
│             CameraEngine    – Camera2 device/session, manual controls, software AE loop, WB calibration
├─ codec/     VideoEncoder    – MediaCodec H.264/H.265, Surface input, CBR, low-latency, live bitrate / IDR requests
│             AudioEncoder    – AudioRecord → AAC-LC
│             EncoderSupport  – hardware encoder lookup, size/fps validation
├─ rtsp/      RtspServer      – RTSP 1.0, TCP-interleaved + UDP RTP, Digest/Basic, RTCP SR/RR (RTT)
│             RtpPacketizer   – RFC 6184 (H.264), RFC 7798 (H.265), RFC 3640 (AAC)
├─ onvif/     OnvifServer     – SOAP 1.2/HTTP: Device, Media, Imaging, PTZ; WS-Security + HTTP auth
├─ discovery/ WsDiscovery, NsdAdvertiser (mDNS _rtsp._tcp), NetworkMonitor (IP/band/hotspot)
├─ core/      StreamManager   – orchestrates everything; StreamingService – foreground service, wake + Wi-Fi lock
├─ data/      Models, SettingsRepository (Keystore AES-GCM encrypted password)
└─ ui/        Jetpack Compose screens
```

Decoupling: Camera → (`Surface`) → MediaCodec is a zero-copy hardware path. The encoder thread packetises once and
hands packets to **per-client bounded queues**; a slow client drops its backlog and resynchronises on the next IDR – it can never
stall the encoder or camera.

### Manual controls → CaptureRequest mapping

| Control | Camera2 keys |
|---|---|
| ISO / shutter | `CONTROL_AE_MODE_OFF`, `SENSOR_SENSITIVITY`, `SENSOR_EXPOSURE_TIME`, `SENSOR_FRAME_DURATION` |
| Mixed (auto ISO + manual shutter, or vice-versa) | same keys + software loop fed by a 320 px YUV `ImageReader` (Camera2 has no shutter-priority AE) |
| EV / AE lock | `CONTROL_AE_EXPOSURE_COMPENSATION`, `CONTROL_AE_LOCK` |
| Focus | `CONTROL_AF_MODE_CONTINUOUS_VIDEO / AUTO + AF_TRIGGER / OFF + LENS_FOCUS_DISTANCE` |
| White balance presets / lock | `CONTROL_AWB_MODE_*`, `CONTROL_AWB_LOCK` |
| Kelvin + tint | `AWB_MODE_OFF`, `COLOR_CORRECTION_MODE_TRANSFORM_MATRIX`, `COLOR_CORRECTION_GAINS`, `COLOR_CORRECTION_TRANSFORM` (reference gains calibrated per lens from the sensor's own Daylight preset) |
| Brightness / contrast | `TONEMAP_MODE_CONTRAST_CURVE` + `TONEMAP_CURVE` (sRGB OETF baked in) |
| Saturation | colour-correction transform × saturation matrix (holds current auto-WB gains when WB is not manual) |
| Sharpness | `EDGE_MODE_OFF / FAST / HIGH_QUALITY` |
| Zoom / pan / tilt | `SCALER_CROP_REGION` |
| OIS / EIS | `LENS_OPTICAL_STABILIZATION_MODE`, `CONTROL_VIDEO_STABILIZATION_MODE` |

Everything is gated by `CameraCharacteristics` (`MANUAL_SENSOR`, `MANUAL_POST_PROCESSING`, available modes and ranges).

---------------------------------------------------------------------

## 6. Test plan (run on the real S22+ / Windows 11 PC)

| # | Scenario | How to verify |
|---|---|---|
| 1 | Windows discovers the camera | Cameras → Add camera lists *NetCam Pro*; optionally `Get-NetNeighbor`/Wireshark filter `udp.port==3702` shows ProbeMatches |
| 2 | Windows registers it | Appears under Cameras; preview works |
| 3 | OBS receives the stream | Media Source with RTSP URL shows video; Stream tab shows 1 client |
| 4 | Audio | Enable audio, OBS Media Source meters move |
| 5 | ISO / shutter visibly change the picture | Controls → turn off Auto ISO, drag ISO; the preview and OBS image brighten / noise rises. Same for shutter |
| 6 | Manual focus | Focus → Manual, drag; the lens position read-out follows and the image sharpens/blurs |
| 7 | Camera switching | Switch camera / pick lens; stream continues (restarts only if resolution is not supported on the new lens) |
| 8 | Network interruption | Toggle Wi-Fi off/on for 10 s; servers restart, clients reconnect, discovery re-announces |
| 9 | Long run | 1080p30 @ 8 Mbps on charger for hours; watch *Thermal* banner and dropped-frame counter |

## 7. Known limitations / hardware notes

* Not validated against real hardware in the authoring environment – expect to tune per-device behaviour (esp. Samsung's
  handling of physical lens IDs, `COLOR_CORRECTION_*` in manual mode and 4K60).
* Stream orientation = sensor orientation (landscape). Mount the phone in landscape or rotate in OBS.
* Switching lens/resolution restarts the capture session (≈0.3–1 s glitch).
* Kelvin WB is an approximation (blackbody model relative to a calibrated reference); Samsung may ignore manual colour gains on some lenses – the control is then disabled automatically.
* Brightness/contrast replace the HAL tone map with a simple curve, so the picture looks flatter than the vendor's default processing.
* No TLS (ONVIF/RTSP over plain HTTP/RTSP). Use on trusted networks and keep authentication enabled.
* No snapshot URI, no multicast streaming, one media profile.
* Android 14+/16 foreground-service rules: streaming must be started while the app is visible.
