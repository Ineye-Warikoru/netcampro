package com.netcam.pro.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.util.Log
import com.netcam.pro.codec.EncoderSupport
import com.netcam.pro.data.CameraCaps
import com.netcam.pro.data.LensInfo
import com.netcam.pro.data.StreamPreset
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Enumerates every camera / physical lens and reads their capabilities from CameraCharacteristics.
 * Nothing is hardcoded for a specific device: unsupported features are reported as unsupported and
 * the UI disables the matching controls.
 */
class CameraCatalog(context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cachedLenses: List<LensInfo>? = null
    private val capsCache = HashMap<String, CameraCaps>()

    @Synchronized
    fun lenses(refresh: Boolean = false): List<LensInfo> {
        if (!refresh) cachedLenses?.let { return it }
        val out = ArrayList<LensInfo>()
        val topIds = try { manager.cameraIdList.toList() } catch (e: Exception) { emptyList() }
        for (id in topIds) {
            val ch = chars(id) ?: continue
            if (!isColorCamera(ch)) continue
            val physical = physicalIds(ch)
            out += lensFrom(id, null, ch, if (physical.isNotEmpty()) " (auto lens)" else "")
            for (pid in physical) {
                if (pid in topIds) continue
                val pch = chars(pid) ?: continue
                if (!isColorCamera(pch)) continue
                out += lensFrom(id, pid, pch, "")
            }
        }
        cachedLenses = out
        return out
    }

    fun find(key: String): LensInfo? = lenses().firstOrNull { it.key == key }

    fun defaultLens(): LensInfo? {
        val all = lenses()
        return all.firstOrNull { it.facing == CameraCharacteristics.LENS_FACING_BACK && it.physicalId == null }
            ?: all.firstOrNull()
    }

    /** Next lens in the list, wrapping; used by the "Switch camera" button. */
    fun next(currentKey: String): LensInfo? {
        val all = lenses()
        if (all.isEmpty()) return null
        val i = all.indexOfFirst { it.key == currentKey }
        return all[(i + 1) % all.size]
    }

    private fun chars(id: String): CameraCharacteristics? = try {
        manager.getCameraCharacteristics(id)
    } catch (e: Exception) {
        Log.w(TAG, "No characteristics for $id: ${e.message}")
        null
    }

    private fun isColorCamera(ch: CameraCharacteristics): Boolean {
        val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: return true
        if (1 !in caps) return false // BACKWARD_COMPATIBLE
        if (caps.contains(16) && caps.size == 2) return false // MONOCHROME only edge case
        return true
    }

    private fun physicalIds(ch: CameraCharacteristics): List<String> = try {
        ch.physicalCameraIds.toList()
    } catch (e: Exception) {
        emptyList()
    }

    private fun lensFrom(id: String, physicalId: String?, ch: CameraCharacteristics, suffix: String): LensInfo {
        val facing = ch.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val equiv = if (size != null && size.width > 0 && focal > 0)
            focal * 43.27f / hypot(size.width, size.height) else 0f
        val face = when (facing) {
            CameraCharacteristics.LENS_FACING_FRONT -> "Front"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "External"
            else -> "Back"
        }
        val kind = when {
            equiv <= 0f -> "Lens"
            equiv < 18f -> "Ultra-wide"
            equiv < 35f -> "Wide"
            equiv < 60f -> "Short tele"
            else -> "Telephoto"
        }
        val eq = if (equiv > 0) " ${equiv.roundToInt()}mm eq." else ""
        val label = "$face · $kind$eq · id ${physicalId ?: id}$suffix"
        return LensInfo(
            key = if (physicalId == null) id else "$id|$physicalId",
            cameraId = id, physicalId = physicalId, facing = facing, label = label,
            focalLengthMm = focal, equivalentMm = equiv
        )
    }

    fun characteristics(lens: LensInfo): CameraCharacteristics? = chars(lens.physicalId ?: lens.cameraId)

    @Synchronized
    fun caps(lens: LensInfo): CameraCaps? {
        capsCache[lens.key]?.let { return it }
        val ch = characteristics(lens) ?: return null
        val c = buildCaps(lens, ch)
        capsCache[lens.key] = c
        return c
    }

    private fun buildCaps(lens: LensInfo, ch: CameraCharacteristics): CameraCaps {
        val capSet = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
        val level = when (ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }
        val iso = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exp = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val ev = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val evStep = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        val ois = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(1) ?: false
        val eis = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contains(1) ?: false
        val tonemapModes = ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toSet() ?: emptySet()
        val maxCurve = ch.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
        val fps = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower..it.upper } ?: emptyList()
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = (map?.getOutputSizes(MediaCodec::class.java)
            ?: map?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray())
            .map { it.width to it.height }.distinct().sortedByDescending { it.first * it.second }
        val presets = buildPresets(sizes, fps)

        return CameraCaps(
            lens = lens,
            hardwareLevel = level,
            manualSensor = 2 in capSet,
            manualPostProcessing = 4 in capSet,
            isoMin = iso?.lower ?: 0, isoMax = iso?.upper ?: 0,
            exposureMinNs = exp?.lower ?: 0L, exposureMaxNs = exp?.upper ?: 0L,
            evMin = ev?.lower ?: 0, evMax = ev?.upper ?: 0, evStep = evStep,
            aeLock = ch.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: false,
            awbLock = ch.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: false,
            minFocusDiopters = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet() ?: emptySet(),
            awbModes = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toSet() ?: emptySet(),
            ois = ois, eis = eis,
            maxZoom = (ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f).coerceAtMost(8f),
            tonemapCurve = 0 in tonemapModes && maxCurve >= 16,
            edgeModes = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toSet() ?: emptySet(),
            fpsRanges = fps,
            sizes = sizes,
            presets = presets,
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            timestampRealtime = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            physicalIds = physicalIds(ch)
        )
    }

    private fun buildPresets(sizes: List<Pair<Int, Int>>, fps: List<IntRange>): List<StreamPreset> {
        val out = ArrayList<StreamPreset>()
        val resolutions = listOf(
            Triple(1280, 720, "720p"), Triple(1920, 1080, "1080p"),
            Triple(2560, 1440, "1440p"), Triple(3840, 2160, "4K")
        )
        for ((w, h, name) in resolutions) {
            if ((w to h) !in sizes) continue
            for (f in listOf(30, 60)) {
                val cameraOk = fps.any { it.last >= f && it.first <= f }
                val encOk = EncoderSupport.supports("video/avc", w, h, f) || EncoderSupport.supports("video/hevc", w, h, f)
                if (cameraOk && encOk) out += StreamPreset("$name $f fps", w, h, f)
            }
        }
        return out
    }

    companion object { private const val TAG = "CameraCatalog" }
}
