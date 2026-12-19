package com.netcam.pro.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import com.netcam.pro.data.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Camera2 engine. Owns the camera device and capture session, feeds the preview TextureView and the
 * MediaCodec input surface from the same capture session (zero-copy, no re-processing), and applies
 * every manual control as real CaptureRequest parameters.
 *
 * All mutable state is confined to [handler]'s thread.
 */
@SuppressLint("MissingPermission")
class CameraEngine(private val context: Context, private val catalog: CameraCatalog) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("CameraEngine").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private val _status = MutableStateFlow(CameraStatus())
    val status: StateFlow<CameraStatus> = _status.asStateFlow()
    private val _live = MutableStateFlow(LiveCameraInfo())
    val live: StateFlow<LiveCameraInfo> = _live.asStateFlow()
    private val _caps = MutableStateFlow<CameraCaps?>(null)
    val caps: StateFlow<CameraCaps?> = _caps.asStateFlow()

    // ---- desired state --------------------------------------------------------------------
    private var active = false
    private var lens: LensInfo? = null
    private var videoW = 1920
    private var videoH = 1080
    private var fps = 30
    private var previewTexture: SurfaceTexture? = null
    private var encoderSurface: Surface? = null
    private var controls = CameraControls()

    // ---- runtime ---------------------------------------------------------------------------
    private var device: CameraDevice? = null
    private var deviceKey: String? = null
    private var session: CameraCaptureSession? = null
    private var sessionDirty = false
    private var opening = false
    private var generation = 0
    private var previewSurface: Surface? = null
    private var activeSurfaces: List<Surface> = emptyList()
    private var activeArray = Rect(0, 0, 1, 1)
    private var lumaReader: ImageReader? = null
    private val waiters = ArrayList<CompletableDeferred<Unit>>()

    // auto-component values for mixed (shutter/ISO priority) exposure
    private var autoIso = 200
    private var autoExp = 16_666_666L
    private var lastLumaMs = 0L

    // white-balance calibration + freeze data
    private class Calib(val gains: RggbChannelVector, val transform: FloatArray)
    private val calibrations = HashMap<String, Calib>()
    private var calibrating = false
    private var calibFrames = 0
    private var lastAutoGains: RggbChannelVector? = null
    private var lastAutoTransform: FloatArray? = null
    private var lockedFocus: Float? = null
    private var lastFocusDiopters = 0f
    private var frameCount = 0
    private var fpsWindowStart = SystemClock.elapsedRealtime()
    private var lastLiveEmit = 0L
    private var pendingApply = false

    // ====================================================================================
    // Public API (thread-safe: everything is posted onto the camera thread)
    // ====================================================================================

    fun configure(lens: LensInfo, width: Int, height: Int, fps: Int) = handler.post {
        val lensChanged = this.lens?.key != lens.key
        val changed = lensChanged || videoW != width || videoH != height || this.fps != fps
        this.lens = lens
        this.videoW = width; this.videoH = height; this.fps = fps
        _caps.value = catalog.caps(lens)
        if (lensChanged) lockedFocus = null
        if (changed) sessionDirty = true
        reconcile()
    }

    fun start() = handler.post { active = true; reconcile() }

    fun stop() = handler.post { active = false; reconcile() }

    fun restart() = handler.post {
        closeAll()
        if (active) handler.postDelayed({ reconcile() }, 300)
    }

    fun setPreview(texture: SurfaceTexture?) = handler.post {
        if (previewTexture === texture) return@post
        previewTexture = texture
        sessionDirty = true
        reconcile()
    }

    /** Attach/detach the MediaCodec input surface. Completes once the session no longer / now uses it. */
    suspend fun setEncoderSurface(surface: Surface?) {
        val d = CompletableDeferred<Unit>()
        handler.post {
            encoderSurface = surface
            sessionDirty = true
            synchronized(waiters) { waiters += d }
            reconcile()
        }
        withTimeoutOrNull(4000) { d.await() }
    }

    fun setControls(c: CameraControls) = handler.post {
        val old = controls
        controls = c
        val cap = _caps.value
        if (!old.manualExposure && c.manualExposure) {
            val l = _live.value
            if (l.iso > 0) autoIso = l.iso
            if (l.exposureNs > 0) autoExp = l.exposureNs
        }
        if (cap != null && c.manualExposure && (c.isoAuto != old.isoAuto || c.shutterAuto != old.shutterAuto)) {
            val l = _live.value
            if (l.iso > 0 && c.isoAuto) autoIso = l.iso
            if (l.exposureNs > 0 && c.shutterAuto) autoExp = l.exposureNs
        }
        lockedFocus = if (c.focusLock) (lockedFocus ?: lastFocusDiopters) else null
        applyRepeating()
    }

    /** Fire a single autofocus scan (Single AF mode). */
    fun triggerAutofocus() = handler.post {
        val s = session ?: return@post
        try {
            val b = buildRequest() ?: return@post
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "AF trigger failed: ${e.message}")
        }
    }

    fun shutdown() {
        handler.post { active = false; closeAll(); thread.quitSafely() }
    }

    // ====================================================================================
    // Device / session lifecycle
    // ====================================================================================

    private fun hasPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun reconcile() {
        val l = lens
        if (!active || l == null) {
            closeAll()
            completeWaiters()
            return
        }
        if (!hasPermission()) {
            setStatus(false, "Camera permission required", "Grant the camera permission to continue")
            completeWaiters()
            return
        }
        if (device != null && deviceKey != l.cameraId) {
            closeAll()
            handler.postDelayed({ reconcile() }, 300)
            return
        }
        if (device == null) {
            if (!opening) openDevice(l)
            return
        }
        if (sessionDirty || session == null) createSession()
    }

    private fun openDevice(l: LensInfo) {
        opening = true
        val gen = ++generation
        setStatus(false, "Opening camera ${l.cameraId}…")
        try {
            manager.openCamera(l.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != generation || !active) { camera.close(); opening = false; return }
                    opening = false
                    device = camera
                    deviceKey = l.cameraId
                    sessionDirty = true
                    activeArray = catalog.characteristics(
                        LensInfo(l.cameraId, l.cameraId, null, l.facing, "", 0f, 0f)
                    )?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)
                    createSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "Camera disconnected")
                    camera.close()
                    if (gen == generation) { device = null; session = null; opening = false; sessionDirty = true }
                    setStatus(false, "Camera disconnected – retrying…")
                    scheduleRetry()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(TAG, "Camera error $error")
                    camera.close()
                    if (gen == generation) { device = null; session = null; opening = false; sessionDirty = true }
                    setStatus(false, "Camera error $error – retrying…", "Camera error code $error")
                    scheduleRetry()
                }

                override fun onClosed(camera: CameraDevice) {
                    if (device === camera) { device = null; session = null }
                }
            }, handler)
        } catch (e: Exception) {
            opening = false
            setStatus(false, "Cannot open camera", e.message)
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        completeWaiters()
        if (active) handler.postDelayed({ if (active && device == null && !opening) reconcile() }, 2500)
    }

    private fun closeAll() {
        generation++
        opening = false
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        deviceKey = null
        lumaReader?.close(); lumaReader = null
        previewSurface?.release(); previewSurface = null
        activeSurfaces = emptyList()
        sessionDirty = true
        if (!active) setStatus(false, "Camera closed")
    }

    private fun completeWaiters() {
        synchronized(waiters) { waiters.forEach { it.complete(Unit) }; waiters.clear() }
    }

    private fun createSession() {
        val dev = device ?: return
        val l = lens ?: return
        val cap = _caps.value
        sessionDirty = false
        try { session?.close() } catch (_: Exception) {}
        session = null
        lumaReader?.close(); lumaReader = null
        previewSurface?.release(); previewSurface = null

        val surfaces = ArrayList<Surface>()
        val tex = previewTexture
        if (tex != null) {
            val (pw, ph) = pickPreviewSize(l)
            tex.setDefaultBufferSize(pw, ph)
            previewSurface = Surface(tex).also { surfaces += it }
            _status.value = _status.value.copy(previewWidth = pw, previewHeight = ph)
        }
        encoderSurface?.let { if (it.isValid) surfaces += it }
        if (surfaces.isEmpty()) {
            setStatus(true, "Camera idle")
            completeWaiters()
            return
        }
        // Tiny YUV stream used for the software auto-component of shutter/ISO priority exposure.
        if (cap != null && cap.manualExposureSupported) {
            pickLumaSize(l)?.let { (w, h) ->
                try {
                    val r = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 2)
                    r.setOnImageAvailableListener({ rd -> onLuma(rd) }, handler)
                    lumaReader = r
                    surfaces += r.surface
                } catch (e: Exception) { Log.w(TAG, "luma reader: ${e.message}") }
            }
        }
        activeSurfaces = surfaces
        val outputs = surfaces.map {
            OutputConfiguration(it).apply { l.physicalId?.let { pid -> setPhysicalCameraId(pid) } }
        }
        val gen = generation
        calibrating = cap != null && cap.manualWbSupported && !calibrations.containsKey(l.key)
        calibFrames = 0
        try {
            val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (gen != generation || device !== dev) { s.close(); return }
                        session = s
                        setStatus(true, "Camera live")
                        startRepeating()
                        completeWaiters()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.e(TAG, "Session configure failed")
                        setStatus(false, "Session configuration failed",
                            "The camera rejected this stream combination (${videoW}x$videoH @ $fps)")
                        completeWaiters()
                    }

                    override fun onClosed(s: CameraCaptureSession) { completeWaiters() }
                })
            dev.createCaptureSession(cfg)
        } catch (e: Exception) {
            setStatus(false, "Cannot create session", e.message)
            completeWaiters()
        }
    }

    private fun pickPreviewSize(l: LensInfo): Pair<Int, Int> {
        val ch = catalog.characteristics(l)
        val sizes = ch?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val target = videoW.toFloat() / videoH
        val best = sizes.filter { abs(it.width.toFloat() / it.height - target) < 0.02f && it.width <= 1920 }
            .maxByOrNull { it.width * it.height }
            ?: sizes.filter { it.width <= 1920 }.minByOrNull { abs(it.width.toFloat() / it.height - target) }
        return if (best != null) best.width to best.height else videoW to videoH
    }

    private fun pickLumaSize(l: LensInfo): Pair<Int, Int>? {
        val ch = catalog.characteristics(l) ?: return null
        val sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        val target = videoW.toFloat() / videoH
        val s = sizes.filter { it.width in 320..800 && abs(it.width.toFloat() / it.height - target) < 0.05f }
            .minByOrNull { it.width * it.height } ?: sizes.filter { it.width in 320..800 }.minByOrNull { it.width * it.height }
        return s?.let { it.width to it.height }
    }

    // ====================================================================================
    // Capture request construction (the heart of the manual controls)
    // ====================================================================================

    private fun buildRequest(): CaptureRequest.Builder? {
        val dev = device ?: return null
        val cap = _caps.value ?: return null
        if (activeSurfaces.isEmpty()) return null
        val c = controls
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        activeSurfaces.forEach { b.addTarget(it) }
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        // ---- frame rate
        val range = cap.fpsRanges.filter { it.first <= fps && it.last >= fps }
            .minByOrNull { (fps - it.first) + (it.last - fps) } ?: cap.fpsRanges.minByOrNull { abs(it.last - fps) }
        range?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.first, it.last)) }
        val frameNs = 1_000_000_000L / fps

        // ---- exposure
        if (c.manualExposure && cap.manualExposureSupported) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val iso = if (c.isoAuto) autoIso else c.iso
            val exp = if (c.shutterAuto) autoExp else c.exposureNs
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(cap.isoMin, cap.isoMax))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME,
                exp.coerceIn(cap.exposureMinNs, min(cap.exposureMaxNs, frameNs)))
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            if (cap.evSupported) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c.evIndex.coerceIn(cap.evMin, cap.evMax))
            if (cap.aeLock) b.set(CaptureRequest.CONTROL_AE_LOCK, c.aeLock)
        }

        // ---- focus
        val lockedF = lockedFocus
        when {
            c.focusLock && cap.manualFocusSupported && lockedF != null -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedF.coerceIn(0f, cap.minFocusDiopters))
            }
            c.focusMode == FocusMode.MANUAL && cap.manualFocusSupported -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, c.focusDistance.coerceIn(0f, cap.minFocusDiopters))
            }
            c.focusMode == FocusMode.SINGLE && cap.singleAf ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            cap.continuousAf -> b.set(
                CaptureRequest.CONTROL_AF_MODE,
                if (3 in cap.afModes) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
        }

        // ---- white balance / saturation (shared colour-correction path)
        applyColor(b, cap, c)

        // ---- tone curve: brightness + contrast
        if (cap.tonemapCurve && (c.brightness != 0f || c.contrast != 0f)) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            val curve = buildCurve(c.brightness, c.contrast)
            b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(curve, curve, curve))
        }

        // ---- sharpness (edge enhancement)
        if (cap.sharpnessSupported) {
            val pref = when (c.sharpness) {
                0 -> listOf(CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST)
                2 -> listOf(CameraMetadata.EDGE_MODE_HIGH_QUALITY, CameraMetadata.EDGE_MODE_FAST)
                else -> listOf(CameraMetadata.EDGE_MODE_FAST, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            }
            pref.firstOrNull { it in cap.edgeModes }?.let { b.set(CaptureRequest.EDGE_MODE, it) }
        }

        // ---- stabilisation
        if (cap.ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (c.ois && !c.eis) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        if (cap.eis) b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (c.eis) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)

        // ---- digital zoom / pan (crop region)
        b.set(CaptureRequest.SCALER_CROP_REGION, cropRegion(c, cap))
        return b
    }

    private fun applyColor(b: CaptureRequest.Builder, cap: CameraCaps, c: CameraControls) {
        val calib = lens?.let { calibrations[it.key] }
        val wantSat = abs(c.saturation - 1f) > 0.02f && cap.saturationSupported
        val awbAvailable = 1 in cap.awbModes
        when {
            calibrating && cap.manualWbSupported -> {
                // short daylight-preset phase used to learn this sensor's neutral gains
                b.set(CaptureRequest.CONTROL_AWB_MODE,
                    if (5 in cap.awbModes) CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT else CameraMetadata.CONTROL_AWB_MODE_AUTO)
            }
            c.wbMode == WbMode.KELVIN && cap.manualWbSupported && calib != null -> {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                val rel = kelvinRel(c.kelvin)
                val g = calib.gains
                val tintG = 1f - 0.35f * c.tint
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(
                    g.red * rel.first, g.greenEven * tintG, g.greenOdd * tintG, g.blue * rel.second))
                b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, toTransform(saturate(calib.transform, c.saturation)))
            }
            wantSat && lastAutoGains != null && lastAutoTransform != null -> {
                // Saturation needs the manual colour path; hold the most recent auto-WB estimate.
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS, lastAutoGains)
                b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, toTransform(saturate(lastAutoTransform!!, c.saturation)))
            }
            c.wbMode == WbMode.PRESET && c.wbPreset.awbMode in cap.awbModes -> {
                b.set(CaptureRequest.CONTROL_AWB_MODE, c.wbPreset.awbMode)
                if (cap.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, c.awbLock)
            }
            awbAvailable -> {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                if (cap.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, c.awbLock)
            }
        }
    }

    private fun cropRegion(c: CameraControls, cap: CameraCaps): Rect {
        val a = activeArray
        val z = c.zoom.coerceIn(1f, max(1f, cap.maxZoom))
        val w = (a.width() / z).roundToInt()
        val h = (a.height() / z).roundToInt()
        val cx = a.centerX() + (c.panX.coerceIn(-1f, 1f) * (a.width() - w) / 2f).roundToInt()
        val cy = a.centerY() + (c.panY.coerceIn(-1f, 1f) * (a.height() - h) / 2f).roundToInt()
        return Rect(cx - w / 2, cy - h / 2, cx - w / 2 + w, cy - h / 2 + h)
    }

    /** Contrast/brightness curve including the sRGB OETF, because CONTRAST_CURVE replaces the HAL tone map. */
    private fun buildCurve(brightness: Float, contrast: Float): FloatArray {
        val n = 32
        val out = FloatArray(n * 2)
        val k = if (contrast >= 0) 1f + contrast * 1.2f else 1f + contrast * 0.8f
        for (i in 0 until n) {
            val x = i / (n - 1f)
            val srgb = if (x <= 0.0031308f) 12.92f * x else 1.055f * x.toDouble().pow(1 / 2.4).toFloat() - 0.055f
            val y = ((srgb - 0.5f) * k + 0.5f + brightness * 0.25f).coerceIn(0f, 1f)
            out[2 * i] = x
            out[2 * i + 1] = y
        }
        return out
    }

    // ---- colour maths ----------------------------------------------------------------------

    private fun blackbody(kelvin: Int): FloatArray {
        val t = kelvin.coerceIn(1500, 15000) / 100.0
        val r = if (t <= 66) 255.0 else 329.698727446 * (t - 60).pow(-0.1332047592)
        val g = if (t <= 66) 99.4708025861 * ln(t) - 161.1195681661 else 288.1221695283 * (t - 60).pow(-0.0755148492)
        val bl = if (t >= 66) 255.0 else if (t <= 19) 0.0 else 138.5177312231 * ln(t - 10) - 305.0447927307
        return floatArrayOf(
            (r.coerceIn(1.0, 255.0) / 255).toFloat(), (g.coerceIn(1.0, 255.0) / 255).toFloat(),
            (bl.coerceIn(1.0, 255.0) / 255).toFloat()
        )
    }

    /** Gain multipliers (R,B) relative to the 5500 K calibration reference. */
    private fun kelvinRel(k: Int): Pair<Float, Float> {
        val a = blackbody(k)
        val ref = blackbody(5500)
        val gr = (a[1] / a[0]) / (ref[1] / ref[0])
        val gb = (a[1] / a[2]) / (ref[1] / ref[2])
        return gr.coerceIn(0.3f, 3f) to gb.coerceIn(0.3f, 3f)
    }

    private fun saturate(t: FloatArray, s: Float): FloatArray {
        val w = floatArrayOf(0.2126f, 0.7152f, 0.0722f)
        val m = FloatArray(9)
        for (i in 0..2) for (j in 0..2) m[i * 3 + j] = (1 - s) * w[j] + if (i == j) s else 0f
        val out = FloatArray(9)
        for (i in 0..2) for (j in 0..2) {
            var sum = 0f
            for (k in 0..2) sum += m[i * 3 + k] * t[k * 3 + j]
            out[i * 3 + j] = sum
        }
        return out
    }

    private fun toTransform(m: FloatArray): ColorSpaceTransform {
        val d = 65536
        val e = IntArray(18)
        for (i in 0 until 9) { e[2 * i] = (m[i] * d).roundToInt(); e[2 * i + 1] = d }
        return ColorSpaceTransform(e)
    }

    private fun readTransform(t: ColorSpaceTransform): FloatArray {
        val out = FloatArray(9)
        for (row in 0..2) for (col in 0..2) out[row * 3 + col] = t.getElement(col, row).toFloat()
        return out
    }

    // ====================================================================================
    // Repeating request + result handling
    // ====================================================================================

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, r: TotalCaptureResult) {
            onResult(req, r)
        }
    }

    private fun startRepeating() {
        val s = session ?: return
        try {
            val b = buildRequest() ?: return
            s.setRepeatingRequest(b.build(), captureCallback, handler)
        } catch (e: Exception) {
            Log.w(TAG, "setRepeatingRequest: ${e.message}")
            setStatus(false, "Capture request failed", e.message)
        }
    }

    /** Debounced re-submit so slider drags don't flood the HAL. */
    private fun applyRepeating() {
        if (session == null || pendingApply) return
        pendingApply = true
        handler.postDelayed({ pendingApply = false; startRepeating() }, 40)
    }

    private fun onResult(req: CaptureRequest, r: TotalCaptureResult) {
        val cap = _caps.value
        frameCount++
        val now = SystemClock.elapsedRealtime()
        r.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDiopters = it }

        val reqAwb = req.get(CaptureRequest.CONTROL_AWB_MODE)
        val gains = r.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val tr = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        if (reqAwb != null && reqAwb != CameraMetadata.CONTROL_AWB_MODE_OFF && gains != null && tr != null) {
            lastAutoGains = gains
            lastAutoTransform = readTransform(tr)
            if (calibrating && ++calibFrames >= 8) {
                lens?.let { calibrations[it.key] = Calib(gains, readTransform(tr)) }
                calibrating = false
                applyRepeating()
            }
        } else if (calibrating && ++calibFrames >= 20) {
            // device does not report gains → manual Kelvin is not available on this lens
            calibrating = false
            applyRepeating()
        }

        if (now - lastLiveEmit >= 250) {
            val elapsed = (now - fpsWindowStart).coerceAtLeast(1)
            val f = frameCount * 1000f / elapsed
            frameCount = 0; fpsWindowStart = now; lastLiveEmit = now
            _live.value = LiveCameraInfo(
                iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                exposureNs = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                focusDiopters = lastFocusDiopters,
                captureFps = f,
                afState = r.get(CaptureResult.CONTROL_AF_STATE) ?: -1,
                kelvinReady = cap != null && lens?.let { calibrations.containsKey(it.key) } == true
            )
        }
    }

    /** Software auto-component for shutter-priority / ISO-priority modes, driven by a tiny luma stream. */
    private fun onLuma(reader: ImageReader) {
        val img = try { reader.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            val c = controls
            val cap = _caps.value
            if (cap == null || now - lastLumaMs < 130 || !c.manualExposure || (!c.isoAuto && !c.shutterAuto)) return
            lastLumaMs = now
            val plane = img.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            var sum = 0L; var n = 0
            var y = 0
            while (y < img.height) {
                var x = 0
                while (x < img.width) {
                    sum += buf.get(y * rs + x * ps).toInt() and 0xFF
                    n++; x += 6
                }
                y += 6
            }
            if (n == 0) return
            val mean = sum.toFloat() / n
            val target = 112f * 2f.pow(c.evIndex * (if (cap.evStep > 0) cap.evStep else 0.33f))
            val ratio = (target / max(mean, 2f)).coerceIn(0.25f, 4f)
            if (abs(ratio - 1f) < 0.07f) return
            val f = ratio.pow(0.4f)
            val frameNs = 1_000_000_000L / fps
            if (c.isoAuto && c.shutterAuto) return
            if (c.isoAuto) autoIso = (autoIso * f).roundToInt().coerceIn(cap.isoMin, cap.isoMax)
            else autoExp = (autoExp * f).toLong().coerceIn(cap.exposureMinNs, min(cap.exposureMaxNs, frameNs))
            applyRepeating()
        } finally {
            img.close()
        }
    }

    private fun setStatus(open: Boolean, msg: String, err: String? = null) {
        _status.value = _status.value.copy(open = open, message = msg, error = err)
    }

    companion object { private const val TAG = "CameraEngine" }
}
