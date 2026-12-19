package com.netcam.pro.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netcam.pro.core.StreamManager
import com.netcam.pro.data.*
import kotlin.math.min
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ControlsScreen(manager: StreamManager) {
    val c by manager.controls.collectAsStateWithLifecycle()
    val capsOrNull by manager.engine.caps.collectAsStateWithLifecycle()
    val live by manager.engine.live.collectAsStateWithLifecycle()
    val lenses by manager.lenses.collectAsStateWithLifecycle()
    val active by manager.activeLens.collectAsStateWithLifecycle()
    val settings by manager.settings.collectAsStateWithLifecycle()
    val cap = capsOrNull

    if (cap == null) {
        SectionCard("Camera controls") { Text("No camera capabilities detected yet. Grant camera permission and wait for the camera to open.", fontSize = 13.sp) }
        return
    }

    // ---------------------------------------------------------------- lens
    SectionCard("Lens", "Detected via CameraManager (${lenses.size} available). Physical lenses behind a logical camera are listed separately.") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            lenses.forEach { l ->
                FilterChip(selected = l.key == active?.key, onClick = { manager.selectLens(l.key) },
                    label = { Text(l.label, fontSize = 12.sp) })
            }
        }
        Text("Hardware level ${cap.hardwareLevel} · sensor orientation ${cap.sensorOrientation}° · " +
            "${cap.sizes.size} output sizes", fontSize = 11.sp, color = TextDim)
    }

    // ---------------------------------------------------------------- exposure
    val noManual = "Camera reports no MANUAL_SENSOR capability"
    val frameNs = 1_000_000_000L / settings.fps
    val expMax = if (cap.manualExposureSupported) min(cap.exposureMaxNs, frameNs).toDouble() else 1.0
    val expMin = cap.exposureMinNs.toDouble().coerceAtLeast(1.0)
    SectionCard("Exposure", "Manual ISO / shutter are written to SENSOR_SENSITIVITY / SENSOR_EXPOSURE_TIME. " +
        "Mixing one manual + one auto value runs a software AE loop on a tiny luma stream.") {
        SwitchRow("Auto ISO", c.isoAuto, cap.manualExposureSupported, noManual) { manager.update { s -> s.copy(isoAuto = it) } }
        SliderRow(
            "ISO", if (c.isoAuto) "Auto · ${live.iso}" else "${c.iso}",
            logFraction(c.iso.toDouble(), cap.isoMin.coerceAtLeast(1).toDouble(), cap.isoMax.coerceAtLeast(2).toDouble()), 0f..1f,
            enabled = cap.manualExposureSupported && !c.isoAuto, reason = if (!cap.manualExposureSupported) noManual else "Turn off Auto ISO to adjust"
        ) { t ->
            manager.update { s -> s.copy(iso = logValue(t, cap.isoMin.coerceAtLeast(1).toDouble(), cap.isoMax.coerceAtLeast(2).toDouble()).roundToInt()) }
        }
        SwitchRow("Auto shutter", c.shutterAuto, cap.manualExposureSupported, noManual) { manager.update { s -> s.copy(shutterAuto = it) } }
        SliderRow(
            "Shutter speed", if (c.shutterAuto) "Auto · ${fmtShutter(live.exposureNs)}" else fmtShutter(c.exposureNs),
            logFraction(c.exposureNs.toDouble().coerceIn(expMin, expMax), expMin, expMax.coerceAtLeast(expMin * 2)), 0f..1f,
            enabled = cap.manualExposureSupported && !c.shutterAuto,
            reason = if (!cap.manualExposureSupported) noManual else "Turn off Auto shutter to adjust (max = frame time at ${settings.fps} fps)"
        ) { t -> manager.update { s -> s.copy(exposureNs = logValue(t, expMin, expMax.coerceAtLeast(expMin * 2)).toLong()) } }
        SliderRow(
            "Exposure compensation", "%+.1f EV".format(c.evIndex * cap.evStep), c.evIndex.toFloat(),
            cap.evMin.toFloat()..cap.evMax.coerceAtLeast(cap.evMin + 1).toFloat(),
            enabled = cap.evSupported, reason = "Camera has no exposure compensation range",
            steps = (cap.evMax - cap.evMin - 1).coerceAtLeast(0)
        ) { v -> manager.update { s -> s.copy(evIndex = v.roundToInt()) } }
        SwitchRow("Exposure lock (AE lock)", c.aeLock, cap.aeLock && !c.manualExposure,
            if (!cap.aeLock) "AE lock not available on this lens" else "Already fixed while ISO/shutter are manual") {
            manager.update { s -> s.copy(aeLock = it) }
        }
    }

    // ---------------------------------------------------------------- focus
    SectionCard("Focus") {
        val modes = listOf(FocusMode.CONTINUOUS, FocusMode.SINGLE, FocusMode.MANUAL)
        Segmented(
            listOf("Continuous AF", "Single AF", "Manual"), modes.indexOf(c.focusMode),
            listOf(cap.continuousAf, cap.singleAf, cap.manualFocusSupported)
        ) { manager.update { s -> s.copy(focusMode = modes[it], focusLock = false) } }
        if (!cap.manualFocusSupported) Text("Manual focus unavailable: this lens is fixed-focus (minimum focus distance 0).", fontSize = 11.sp, color = Warn)
        if (c.focusMode == FocusMode.SINGLE && cap.singleAf) {
            GhostButton("Run autofocus now", Modifier.fillMaxWidth()) { manager.triggerAutofocus() }
        }
        val minF = cap.minFocusDiopters.coerceAtLeast(0.1f)
        val dist = if (c.focusDistance < 0.01f) "∞" else "%.0f cm".format(100f / c.focusDistance)
        SliderRow("Focus distance", dist, c.focusDistance, 0f..minF,
            enabled = cap.manualFocusSupported && c.focusMode == FocusMode.MANUAL && !c.focusLock,
            reason = if (!cap.manualFocusSupported) "Not supported on this lens" else "Select Manual focus mode") {
            manager.update { s -> s.copy(focusDistance = it) }
        }
        Text("Live lens position: " + if (live.focusDiopters < 0.01f) "∞" else "%.0f cm".format(100f / live.focusDiopters), fontSize = 11.sp, color = TextDim)
        SwitchRow("Focus lock", c.focusLock, cap.manualFocusSupported, "Needs a focus motor that accepts a manual distance") {
            manager.update { s -> s.copy(focusLock = it) }
        }
    }

    // ---------------------------------------------------------------- white balance
    SectionCard("White balance", "Kelvin mode applies calibrated RGGB channel gains to the sensor (COLOR_CORRECTION_GAINS).") {
        val kelvinOk = cap.manualWbSupported && live.kelvinReady
        val presetOk = WbPreset.values().any { it.awbMode in cap.awbModes }
        Segmented(
            listOf("Auto", "Preset", "Kelvin"), c.wbMode.ordinal, listOf(true, presetOk, kelvinOk)
        ) { manager.update { s -> s.copy(wbMode = WbMode.values()[it], awbLock = false) } }
        if (!cap.manualWbSupported) Text("Manual Kelvin unavailable: needs MANUAL_POST_PROCESSING + AWB_MODE_OFF.", fontSize = 11.sp, color = Warn)
        else if (!live.kelvinReady) Text("Calibrating sensor white balance…", fontSize = 11.sp, color = TextDim)
        if (c.wbMode == WbMode.PRESET) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WbPreset.values().forEach { p ->
                    FilterChip(selected = c.wbPreset == p, enabled = p.awbMode in cap.awbModes,
                        onClick = { manager.update { s -> s.copy(wbPreset = p) } }, label = { Text(p.label, fontSize = 12.sp) })
                }
            }
        }
        SliderRow("Temperature", "${c.kelvin} K", c.kelvin.toFloat(), 2000f..10000f,
            enabled = kelvinOk && c.wbMode == WbMode.KELVIN, reason = if (!kelvinOk) "Not supported on this lens" else "Select Kelvin mode") {
            manager.update { s -> s.copy(kelvin = (it / 50).roundToInt() * 50) }
        }
        SliderRow("Tint", "%+.2f".format(c.tint), c.tint, -1f..1f,
            enabled = kelvinOk && c.wbMode == WbMode.KELVIN, reason = if (!kelvinOk) "Not supported on this lens" else "Select Kelvin mode") {
            manager.update { s -> s.copy(tint = it) }
        }
        SwitchRow("Lock auto white balance", c.awbLock, cap.awbLock && c.wbMode != WbMode.KELVIN, "AWB lock not available / not applicable") {
            manager.update { s -> s.copy(awbLock = it) }
        }
    }

    // ---------------------------------------------------------------- image
    SectionCard("Image", "Brightness/contrast use the sensor pipeline's tone-map curve; saturation uses the colour-correction matrix.") {
        SliderRow("Brightness", "%+.2f".format(c.brightness), c.brightness, -1f..1f, enabled = cap.tonemapCurve,
            reason = "Camera has no contrast-curve tone mapping") { manager.update { s -> s.copy(brightness = it) } }
        SliderRow("Contrast", "%+.2f".format(c.contrast), c.contrast, -1f..1f, enabled = cap.tonemapCurve,
            reason = "Camera has no contrast-curve tone mapping") { manager.update { s -> s.copy(contrast = it) } }
        SliderRow("Saturation", "%.2f×".format(c.saturation), c.saturation, 0f..2f, enabled = cap.saturationSupported,
            reason = "Needs MANUAL_POST_PROCESSING (colour-correction matrix)") { manager.update { s -> s.copy(saturation = it) } }
        if (cap.saturationSupported && c.saturation != 1f && c.wbMode != WbMode.KELVIN)
            Text("With Auto/Preset WB the current white balance is held while saturation ≠ 1.0.", fontSize = 11.sp, color = TextDim)
        Text("Sharpness (edge enhancement)", fontSize = 13.sp)
        Segmented(listOf("Off", "Normal", "High"), c.sharpness, List(3) { cap.sharpnessSupported }) { manager.update { s -> s.copy(sharpness = it) } }
        if (!cap.sharpnessSupported) Text("Camera exposes a single edge mode – not adjustable.", fontSize = 11.sp, color = Warn)
    }

    // ---------------------------------------------------------------- optics
    SectionCard("Zoom & stabilisation") {
        SliderRow("Digital zoom", "%.1f×".format(c.zoom), c.zoom, 1f..cap.maxZoom.coerceAtLeast(1.1f), enabled = cap.zoomSupported,
            reason = "No digital zoom on this lens") { manager.update { s -> s.copy(zoom = it) } }
        SliderRow("Pan", "%+.2f".format(c.panX), c.panX, -1f..1f, enabled = cap.zoomSupported && c.zoom > 1.01f,
            reason = "Zoom in to pan") { manager.update { s -> s.copy(panX = it) } }
        SliderRow("Tilt", "%+.2f".format(-c.panY), -c.panY, -1f..1f, enabled = cap.zoomSupported && c.zoom > 1.01f,
            reason = "Zoom in to tilt") { manager.update { s -> s.copy(panY = -it) } }
        SwitchRow("Optical stabilisation (OIS)", c.ois, cap.ois, "No OIS on this lens") { manager.update { s -> s.copy(ois = it, eis = if (it) false else s.eis) } }
        SwitchRow("Electronic stabilisation (EIS)", c.eis, cap.eis, "No video stabilisation mode reported") { manager.update { s -> s.copy(eis = it, ois = if (it) false else s.ois) } }
        Text("OIS and EIS are mutually exclusive. EIS crops the frame and adds a little latency.", fontSize = 11.sp, color = TextDim)
    }

    GhostButton("Reset all camera controls", Modifier.fillMaxWidth()) { manager.resetControls() }
    CapabilityReport(manager)
}
