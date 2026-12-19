package com.netcam.pro.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.netcam.pro.camera.CameraCatalog
import com.netcam.pro.camera.CameraEngine
import com.netcam.pro.codec.AnnexB
import com.netcam.pro.codec.AudioEncoder
import com.netcam.pro.codec.EncodedVideo
import com.netcam.pro.codec.EncoderSupport
import com.netcam.pro.codec.VideoEncoder
import com.netcam.pro.data.*
import com.netcam.pro.discovery.NetworkMonitor
import com.netcam.pro.discovery.NsdAdvertiser
import com.netcam.pro.discovery.WsDiscovery
import com.netcam.pro.onvif.OnvifBackend
import com.netcam.pro.onvif.OnvifServer
import com.netcam.pro.rtsp.AacPacketizer
import com.netcam.pro.rtsp.MediaInfo
import com.netcam.pro.rtsp.RtspServer
import com.netcam.pro.rtsp.VideoPacketizer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Orchestrates camera capture, hardware encoding and the network servers.
 * Capture -> encoder is a direct surface link; encoder -> network is decoupled by per-client queues,
 * so a slow client or a network stall can never block the camera or the encoder.
 */
class StreamManager(private val app: Context) : OnvifBackend {
    val repo = SettingsRepository(app)
    val catalog = CameraCatalog(app)
    val engine = CameraEngine(app, catalog)
    val network = NetworkMonitor(app)
    private val nsd = NsdAdvertiser(app)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    val settings: StateFlow<StreamSettings> = repo.settings
    private val _controls = MutableStateFlow(CameraControls())
    val controls: StateFlow<CameraControls> = _controls.asStateFlow()
    private val _service = MutableStateFlow(ServiceState())
    val service: StateFlow<ServiceState> = _service.asStateFlow()
    private val _stats = MutableStateFlow(StreamStats())
    val stats: StateFlow<StreamStats> = _stats.asStateFlow()
    private val _lenses = MutableStateFlow<List<LensInfo>>(emptyList())
    val lenses: StateFlow<List<LensInfo>> = _lenses.asStateFlow()
    private val _activeLens = MutableStateFlow<LensInfo?>(null)
    val activeLens: StateFlow<LensInfo?> = _activeLens.asStateFlow()

    private var encoder: VideoEncoder? = null
    private var audio: AudioEncoder? = null
    private var rtsp: RtspServer? = null
    private var onvif: OnvifServer? = null
    private var wsd: WsDiscovery? = null
    private var vPack: VideoPacketizer? = null
    private var aPack: AacPacketizer? = null
    @Volatile private var audioActive = false
    @Volatile private var appVisible = false
    private var statsJob: Job? = null
    private var netJob: Job? = null
    private var lastIp: String? = null
    private var lastKeyReq = 0L

    // counters for stats
    private val frames = AtomicLong()
    private val latencySumMs = AtomicLong()
    private val latencyCount = AtomicLong()
    private var lastBytes = 0L
    private var thermalFactor = 1f

    init {
        network.start()
        _lenses.value = try { catalog.lenses() } catch (e: Exception) { emptyList() }
        configureEngine()
        scope.launch {
            network.state.collect { n ->
                val ip = n.ip
                if (_service.value.streaming && ip != lastIp) {
                    Log.i(TAG, "Network changed: $lastIp -> $ip")
                    lastIp = ip
                    restartNetworkServices()
                } else lastIp = ip
            }
        }
        try {
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.addThermalStatusListener(app.mainExecutor) { status ->
                _service.update { it.copy(thermalStatus = status) }
                applyThermal(status)
            }
        } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ permissions
    fun hasCameraPermission() = ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    fun hasMicPermission() = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ camera lifecycle
    fun setAppVisible(v: Boolean) {
        appVisible = v
        updateCameraActive()
    }

    private fun updateCameraActive() {
        if ((appVisible || _service.value.streaming) && hasCameraPermission()) {
            configureEngine()
            engine.start()
        } else if (!_service.value.streaming) engine.stop()
    }

    fun onPermissionsChanged() {
        _lenses.value = try { catalog.lenses(refresh = true) } catch (e: Exception) { emptyList() }
        updateCameraActive()
    }

    /** Picks the lens + valid resolution for the engine and publishes capability info. */
    private fun configureEngine() {
        val lenses = catalog.lenses()
        if (_lenses.value.isEmpty() && lenses.isNotEmpty()) _lenses.value = lenses
        val s = settings.value
        val lens = catalog.find(s.lensKey) ?: catalog.defaultLens() ?: return
        _activeLens.value = lens
        if (s.lensKey != lens.key) repo.update { it.copy(lensKey = lens.key) }
        val caps = catalog.caps(lens)
        var st = settings.value
        if (caps != null && caps.presets.isNotEmpty() && caps.presets.none { it.width == st.width && it.height == st.height && it.fps == st.fps }) {
            val best = caps.presets.minByOrNull {
                Math.abs(it.width * it.height - st.width * st.height) / 1000 + Math.abs(it.fps - st.fps) * 100
            }!!
            repo.update { it.copy(width = best.width, height = best.height, fps = best.fps) }
            st = settings.value
        }
        engine.configure(lens, st.width, st.height, st.fps)
    }

    fun restartCamera() { engine.restart() }

    fun switchCamera() {
        val cur = settings.value.lensKey
        val next = catalog.next(cur) ?: return
        selectLens(next.key)
    }

    fun selectLens(key: String) {
        if (key == settings.value.lensKey) return
        val wasStreaming = _service.value.streaming
        val oldW = settings.value.width; val oldH = settings.value.height; val oldFps = settings.value.fps
        repo.update { it.copy(lensKey = key) }
        _controls.update { it.copy(zoom = 1f, panX = 0f, panY = 0f, focusLock = false) }
        configureEngine()
        engine.setControls(_controls.value)
        val s = settings.value
        if (wasStreaming && (s.width != oldW || s.height != oldH || s.fps != oldFps)) restartStreaming()
    }

    // ------------------------------------------------------------------ controls
    fun setControls(c: CameraControls) {
        _controls.value = c
        engine.setControls(c)
    }

    fun update(f: (CameraControls) -> CameraControls) {
        val n = _controls.updateAndGet(f)
        engine.setControls(n)
    }

    fun resetControls() = setControls(CameraControls())
    fun triggerAutofocus() = engine.triggerAutofocus()

    // ------------------------------------------------------------------ settings
    fun applySettings(f: (StreamSettings) -> StreamSettings) {
        val old = settings.value
        repo.update(f)
        val n = settings.value
        val pipeline = old.width != n.width || old.height != n.height || old.fps != n.fps ||
            old.codec != n.codec || old.keyFrameIntervalSec != n.keyFrameIntervalSec || old.audioEnabled != n.audioEnabled
        val net = old.rtspPort != n.rtspPort || old.onvifPort != n.onvifPort || old.onvifEnabled != n.onvifEnabled ||
            old.cameraName != n.cameraName || old.rtspPath != n.rtspPath
        configureEngine()
        if (_service.value.streaming) {
            if (pipeline) restartStreaming()
            else {
                if (old.bitrateKbps != n.bitrateKbps) encoder?.setBitrate((n.bitrateKbps * thermalFactor).toInt())
                if (net) scope.launch { mutex.withLock { restartNetworkServicesLocked() } }
            }
        }
    }

    fun applyPreset(p: StreamPreset) = applySettings {
        it.copy(width = p.width, height = p.height, fps = p.fps,
            bitrateKbps = EncoderSupport.suggestedBitrateKbps(p.width, p.height, p.fps))
    }

    // ------------------------------------------------------------------ streaming
    fun startStreaming() { scope.launch { mutex.withLock { doStart() } } }
    fun stopStreaming() { scope.launch { mutex.withLock { doStop() } } }
    fun restartStreaming() {
        scope.launch { mutex.withLock { doStop(); delay(300); doStart() } }
    }

    private suspend fun doStart() {
        if (_service.value.streaming) return
        if (!hasCameraPermission()) { _service.update { it.copy(error = "Camera permission is required", message = "Permission missing") }; return }
        _service.update { it.copy(message = "Starting…", error = null) }
        configureEngine()
        val s = settings.value
        engine.setControls(_controls.value)
        engine.start()

        val enc = VideoEncoder(onParamSets = { }, onFrame = { handleVideo(it) })
        val surface = try {
            enc.start(s.codec, s.width, s.height, s.fps, s.bitrateKbps, s.keyFrameIntervalSec)
        } catch (e: Exception) {
            Log.e(TAG, "encoder start failed", e)
            _service.update { it.copy(error = "Encoder failed: ${e.message}", message = "Encoder error") }
            enc.stop()
            return
        }
        encoder = enc
        vPack = VideoPacketizer(s.codec, Random.nextInt())
        engine.setEncoderSurface(surface)

        audioActive = false
        if (s.audioEnabled && hasMicPermission()) {
            aPack = AacPacketizer(Random.nextInt())
            val a = AudioEncoder { aac, _ -> handleAudio(aac) }
            if (a.start()) { audio = a; audioActive = true }
        }

        frames.set(0); latencySumMs.set(0); latencyCount.set(0); lastBytes = 0
        _service.update { it.copy(streaming = true, effectiveBitrateKbps = s.bitrateKbps) }
        lastIp = network.state.value.ip
        startNetworkServices()
        startStatsLoop()
        applyThermal(_service.value.thermalStatus)
    }

    private suspend fun doStop() {
        statsJob?.cancel(); statsJob = null
        stopNetworkServices()
        audio?.stop(); audio = null; audioActive = false
        if (encoder != null) {
            engine.setEncoderSurface(null)
            encoder?.stop(); encoder = null
        }
        _service.update { it.copy(streaming = false, rtspRunning = false, onvifRunning = false, discoveryRunning = false, message = "Stopped") }
        _stats.value = StreamStats()
        if (!appVisible) engine.stop()
    }

    // ------------------------------------------------------------------ media path
    private fun handleVideo(ev: EncodedVideo) {
        val server = rtsp ?: return
        val pack = vPack ?: return
        val enc = encoder ?: return
        val nals = AnnexB.split(ev.data)
        val withParams = if (ev.key && enc.paramSets.isNotEmpty() && nals.none { isParam(it) }) enc.paramSets + nals else nals
        val nowUs = SystemClock.elapsedRealtimeNanos() / 1000
        val realtime = _activeCaps()?.timestampRealtime == true
        val pts = if (realtime && ev.ptsUs > 0 && Math.abs(nowUs - ev.ptsUs) < 5_000_000) ev.ptsUs else nowUs
        if (realtime) { latencySumMs.addAndGet(((nowUs - ev.ptsUs) / 1000).coerceIn(0, 5000)); latencyCount.incrementAndGet() }
        val packets = pack.packetize(withParams, (pts * 9 / 100).toInt())
        frames.incrementAndGet()
        server.broadcastVideo(packets, ev.key)
    }

    private fun isParam(nal: ByteArray): Boolean {
        val s = settings.value
        return if (s.codec == VideoCodec.H264) (nal[0].toInt() and 0x1F) in 7..8 else ((nal[0].toInt() shr 1) and 0x3F) in 32..34
    }

    private fun handleAudio(aac: ByteArray) {
        val server = rtsp ?: return
        val pack = aPack ?: return
        val nowUs = SystemClock.elapsedRealtimeNanos() / 1000
        server.broadcastAudio(pack.packetize(aac, (nowUs * 48 / 1000).toInt()))
    }

    private fun _activeCaps(): CameraCaps? = engine.caps.value

    private fun requestKey() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyReq > 400) { lastKeyReq = now; encoder?.requestKeyFrame() }
    }

    // ------------------------------------------------------------------ network services
    private fun mediaInfo(): MediaInfo? {
        val sets = encoder?.paramSets ?: return null
        if (sets.isEmpty()) return null
        val s = settings.value
        return MediaInfo(s.codec, sets, audioActive, s.cameraName)
    }

    private fun authCfg() = settings.value.let { AuthConfig(it.authEnabled, it.username, it.password) }

    private fun startNetworkServices() {
        val s = settings.value
        var err: String? = null
        val r = RtspServer(s.rtspPort, { mediaInfo() }, { authCfg() }, { settings.value.ipAllowList },
            { requestKey() }, { n -> _stats.update { it.copy(clients = n) } })
        try { r.start(); rtsp = r } catch (e: Exception) {
            err = "RTSP port ${s.rtspPort} unavailable: ${e.message}"; rtsp = null
        }
        var onvifOk = false
        var wsdOk = false
        val ip = network.state.value.ip
        if (s.onvifEnabled && s.codec == VideoCodec.H264) {
            val o = OnvifServer(s.onvifPort, this, { authCfg() }, { settings.value.ipAllowList })
            try { o.start(); onvif = o; onvifOk = true } catch (e: Exception) {
                err = (err?.plus("; ") ?: "") + "ONVIF port ${s.onvifPort} unavailable: ${e.message}"
            }
            if (onvifOk && ip != null) {
                try {
                    val w = WsDiscovery(app, repo.deviceUuid, { settings.value.cameraName },
                        { network.state.value.ip?.let { listOf("http://$it:${settings.value.onvifPort}/onvif/device_service") } ?: emptyList() },
                        { settings.value.ipAllowList })
                    w.start(network.state.value.iface)
                    wsd = w; wsdOk = true
                } catch (e: Exception) { Log.w(TAG, "WS-Discovery failed", e); err = (err?.plus("; ") ?: "") + "WS-Discovery: ${e.message}" }
            }
        }
        if (ip != null) nsd.start(s.cameraName, s.rtspPort)
        val msg = when {
            rtsp == null -> "RTSP failed"
            ip == null -> "Streaming – waiting for network"
            else -> "Streaming"
        }
        _service.update { it.copy(rtspRunning = rtsp != null, onvifRunning = onvifOk, discoveryRunning = wsdOk, message = msg, error = err) }
    }

    private fun stopNetworkServices() {
        nsd.stop()
        try { wsd?.stop() } catch (_: Exception) {}; wsd = null
        try { onvif?.stop() } catch (_: Exception) {}; onvif = null
        try { rtsp?.stop() } catch (_: Exception) {}; rtsp = null
    }

    private fun restartNetworkServices() {
        scope.launch { mutex.withLock { delay(800); restartNetworkServicesLocked() } }
    }

    private suspend fun restartNetworkServicesLocked() {
        if (!_service.value.streaming) return
        stopNetworkServices()
        delay(300)
        startNetworkServices()
    }

    private fun startStatsLoop() {
        statsJob?.cancel()
        statsJob = scope.launch {
            var lastFrames = 0L
            var lastT = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(1000)
                val r = rtsp
                val now = SystemClock.elapsedRealtime()
                val dt = (now - lastT).coerceAtLeast(1) / 1000f
                lastT = now
                val bytes = r?.bytesSent?.get() ?: 0L
                val f = frames.get()
                val kbps = ((bytes - lastBytes) * 8 / 1000 / dt).toInt().coerceAtLeast(0)
                lastBytes = bytes
                val fps = (f - lastFrames) / dt
                lastFrames = f
                val lc = latencyCount.getAndSet(0)
                val ls = latencySumMs.getAndSet(0)
                _stats.update {
                    it.copy(
                        clients = r?.clientCount ?: 0, bitrateKbps = kbps, fps = fps,
                        pipelineLatencyMs = if (lc > 0) (ls / lc).toInt() else it.pipelineLatencyMs,
                        rttMs = r?.rttMs?.get() ?: -1, droppedFrames = r?.droppedFrames?.get() ?: 0
                    )
                }
            }
        }
    }

    private fun applyThermal(status: Int) {
        val s = settings.value
        thermalFactor = if (!s.thermalProtection) 1f else when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> 0.35f
            status >= PowerManager.THERMAL_STATUS_SEVERE -> 0.5f
            else -> 1f
        }
        val eff = (s.bitrateKbps * thermalFactor).toInt()
        _service.update { it.copy(effectiveBitrateKbps = eff) }
        if (_service.value.streaming) encoder?.setBitrate(eff)
    }

    // ------------------------------------------------------------------ helpers for UI
    fun rtspUrl(): String? {
        val ip = network.state.value.ip ?: return null
        val s = settings.value
        return "rtsp://$ip:${s.rtspPort}/${s.rtspPath.trim('/')}"
    }

    fun onvifUrl(): String? {
        val ip = network.state.value.ip ?: return null
        return "http://$ip:${settings.value.onvifPort}/onvif/device_service"
    }

    fun shutdown() {
        scope.launch { mutex.withLock { doStop() } }
    }

    // ------------------------------------------------------------------ OnvifBackend
    override fun settings(): StreamSettings = settings.value
    override fun caps(): CameraCaps? = engine.caps.value
    override fun controls(): CameraControls = _controls.value
    override fun live(): LiveCameraInfo = engine.live.value
    override fun updateControls(f: (CameraControls) -> CameraControls) = update(f)
    override fun applyVideoConfig(width: Int, height: Int, fps: Int, bitrateKbps: Int) {
        val caps = engine.caps.value
        val p = caps?.presets?.firstOrNull { it.width == width && it.height == height && it.fps == fps }
            ?: caps?.presets?.filter { it.width == width && it.height == height }?.minByOrNull { Math.abs(it.fps - fps) }
        applySettings {
            it.copy(width = p?.width ?: it.width, height = p?.height ?: it.height, fps = p?.fps ?: it.fps,
                bitrateKbps = bitrateKbps.coerceIn(500, 80_000))
        }
    }
    override fun requestKeyFrame() = requestKey()
    override fun deviceUuid(): String = repo.deviceUuid
    override fun rtspPort(): Int = settings.value.rtspPort

    companion object { private const val TAG = "StreamManager" }
}
