package com.netcam.pro.data

enum class VideoCodec(val label: String, val mime: String) {
    H264("H.264", "video/avc"),
    H265("H.265", "video/hevc")
}

enum class FocusMode(val label: String) { CONTINUOUS("Continuous"), SINGLE("Single AF"), MANUAL("Manual") }

enum class WbMode(val label: String) { AUTO("Auto"), PRESET("Preset"), KELVIN("Kelvin") }

/** White-balance presets. [awbMode] is the CONTROL_AWB_MODE_* constant. */
enum class WbPreset(val label: String, val awbMode: Int) {
    INCANDESCENT("Incandescent", 2),
    FLUORESCENT("Fluorescent", 3),
    WARM_FLUORESCENT("Warm fluor.", 4),
    DAYLIGHT("Daylight", 5),
    CLOUDY("Cloudy", 6),
    TWILIGHT("Twilight", 7),
    SHADE("Shade", 8)
}

/** Persistent streaming / server configuration. */
data class StreamSettings(
    val cameraName: String = "NetCam Pro",
    val rtspPort: Int = 8554,
    val onvifPort: Int = 8080,
    val rtspPath: String = "live",
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 30,
    val bitrateKbps: Int = 8000,
    val codec: VideoCodec = VideoCodec.H264,
    val keyFrameIntervalSec: Int = 1,
    val audioEnabled: Boolean = false,
    val authEnabled: Boolean = true,
    val username: String = "admin",
    val password: String = "",
    /** Comma separated list of IPv4 addresses or CIDR blocks. Empty = allow every LAN client. */
    val ipAllowList: String = "",
    val onvifEnabled: Boolean = true,
    val lensKey: String = "",
    val autoStartStreaming: Boolean = false,
    val thermalProtection: Boolean = true
)

/** Live camera controls; every field maps to a CaptureRequest key when the hardware supports it. */
data class CameraControls(
    // Exposure
    val isoAuto: Boolean = true,
    val shutterAuto: Boolean = true,
    val iso: Int = 200,
    val exposureNs: Long = 16_666_666L,
    val evIndex: Int = 0,
    val aeLock: Boolean = false,
    // Focus
    val focusMode: FocusMode = FocusMode.CONTINUOUS,
    val focusDistance: Float = 0f, // diopters; 0 = infinity
    val focusLock: Boolean = false,
    // White balance
    val wbMode: WbMode = WbMode.AUTO,
    val wbPreset: WbPreset = WbPreset.DAYLIGHT,
    val kelvin: Int = 5500,
    val tint: Float = 0f, // -1 green .. +1 magenta
    val awbLock: Boolean = false,
    // Image
    val brightness: Float = 0f, // -1..1
    val contrast: Float = 0f, // -1..1
    val saturation: Float = 1f, // 0..2
    val sharpness: Int = 1, // 0 off, 1 normal, 2 high
    // Optics / geometry
    val zoom: Float = 1f,
    val panX: Float = 0f, // -1..1
    val panY: Float = 0f,
    val ois: Boolean = false,
    val eis: Boolean = false
) {
    val manualExposure: Boolean get() = !isoAuto || !shutterAuto
}

/** One selectable lens (logical camera or physical sub-camera). */
data class LensInfo(
    val key: String,          // unique: "id" or "logical|physical"
    val cameraId: String,     // id used for CameraManager.openCamera
    val physicalId: String?,  // set when this lens is a physical sub-camera of [cameraId]
    val facing: Int,          // CameraCharacteristics.LENS_FACING_*
    val label: String,
    val focalLengthMm: Float,
    val equivalentMm: Float
)

data class StreamPreset(val label: String, val width: Int, val height: Int, val fps: Int)

/** Everything detected from CameraCharacteristics for one lens. */
data class CameraCaps(
    val lens: LensInfo,
    val hardwareLevel: String,
    val manualSensor: Boolean,
    val manualPostProcessing: Boolean,
    val isoMin: Int, val isoMax: Int,
    val exposureMinNs: Long, val exposureMaxNs: Long,
    val evMin: Int, val evMax: Int, val evStep: Float,
    val aeLock: Boolean, val awbLock: Boolean,
    val minFocusDiopters: Float,
    val afModes: Set<Int>,
    val awbModes: Set<Int>,
    val ois: Boolean, val eis: Boolean,
    val maxZoom: Float,
    val tonemapCurve: Boolean,
    val edgeModes: Set<Int>,
    val fpsRanges: List<IntRange>,
    val sizes: List<Pair<Int, Int>>,
    val presets: List<StreamPreset>,
    val sensorOrientation: Int,
    val timestampRealtime: Boolean,
    val physicalIds: List<String>
) {
    val manualExposureSupported get() = manualSensor && isoMax > 0 && exposureMaxNs > 0
    val manualFocusSupported get() = minFocusDiopters > 0f && 0 in afModes
    val continuousAf get() = 3 in afModes || 4 in afModes
    val singleAf get() = 1 in afModes
    val manualWbSupported get() = manualPostProcessing && 0 in awbModes
    val saturationSupported get() = manualPostProcessing && 0 in awbModes
    val evSupported get() = evMax > evMin
    val zoomSupported get() = maxZoom > 1.01f
    val sharpnessSupported get() = edgeModes.size > 1
}

data class StreamStats(
    val clients: Int = 0,
    val bitrateKbps: Int = 0,
    val fps: Float = 0f,
    val pipelineLatencyMs: Int = -1,
    val rttMs: Int = -1,
    val droppedFrames: Long = 0
)

data class ServiceState(
    val streaming: Boolean = false,
    val rtspRunning: Boolean = false,
    val onvifRunning: Boolean = false,
    val discoveryRunning: Boolean = false,
    val message: String = "Idle",
    val error: String? = null,
    val thermalStatus: Int = 0,
    val effectiveBitrateKbps: Int = 0
)

data class LiveCameraInfo(
    val iso: Int = 0,
    val exposureNs: Long = 0,
    val focusDiopters: Float = 0f,
    val captureFps: Float = 0f,
    val afState: Int = -1,
    val kelvinReady: Boolean = false
)

data class CameraStatus(
    val open: Boolean = false,
    val message: String = "Camera closed",
    val error: String? = null,
    val previewWidth: Int = 0,
    val previewHeight: Int = 0
)

data class NetState(
    val ip: String? = null,
    val iface: String = "",
    val isWifi: Boolean = false,
    val band: String = "",
    val linkMbps: Int = 0,
    val rssi: Int = 0
)
