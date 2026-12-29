package com.dreadriel.voicecam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Everything the user can change by voice. Null manual values mean "automatic". */
data class CamState(
    var camera: String = "back",            // back | front
    var mode: String = "photo",             // photo | night | portrait | hdr | auto_enhance | face_retouch
    var iso: Int? = null,
    var shutterSec: Double? = null,
    var ev: Double = 0.0,
    var whiteBalance: String = "auto",
    var focus: String = "auto",             // auto | macro | manual
    var focusDistanceM: Double? = null,     // used when focus == manual; very large = infinity
    var zoom: Double = 1.0,
    var flash: String = "off",              // off | on | auto
    var torch: Boolean = false,
    var colorEffect: String = "none",
    var scene: String = "none",
    var sharpness: String = "normal",       // off | normal | high
    var noiseReduction: String = "normal",  // off | normal | high
    var stabilization: Boolean = true,
    var exposureLock: Boolean = false,
    var whiteBalanceLock: Boolean = false,
    var aspectRatio: String = "4:3",        // 4:3 | 16:9
    var timerSec: Int = 0,
)

/** What this phone's selected camera can actually do. */
data class CamCaps(
    var manualSensor: Boolean = false,
    var isoMin: Int = 100, var isoMax: Int = 3200,
    var shutterMinSec: Double = 1.0 / 8000, var shutterMaxSec: Double = 0.5,
    var evMin: Double = -2.0, var evMax: Double = 2.0, var evStep: Double = 1.0 / 3,
    var zoomMin: Double = 1.0, var zoomMax: Double = 10.0,
    var minFocusDiopters: Float = 0f,
    var hasFlash: Boolean = false,
    var hasOis: Boolean = false,
    var effects: List<String> = emptyList(),
    var scenes: List<String> = emptyList(),
    var whiteBalances: List<String> = listOf("auto"),
    var modes: List<String> = listOf("photo"),
)

@OptIn(ExperimentalCamera2Interop::class)
class CameraEngine(
    private val ctx: Context,
    private val owner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onChanged: () -> Unit,
) {
    val state = CamState()
    val caps = CamCaps()

    // Live values reported by the camera while it runs in auto.
    @Volatile var liveIso: Int? = null
    @Volatile var liveShutterNs: Long? = null

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var boundKey: String? = null
    private val main = Handler(Looper.getMainLooper())

    fun start(onReady: () -> Unit) {
        val f = ProcessCameraProvider.getInstance(ctx)
        f.addListener({
            provider = f.get()
            val ef = ExtensionsManager.getInstanceAsync(ctx, provider!!)
            ef.addListener({
                extensions = try { ef.get() } catch (e: Exception) { null }
                bind()
                onReady()
            }, ContextCompat.getMainExecutor(ctx))
        }, ContextCompat.getMainExecutor(ctx))
    }

    // ---------------------------------------------------------------- binding

    private fun bindKey() = "${state.camera}|${state.mode}|${state.aspectRatio}"

    private fun bind() {
        val p = provider ?: return
        val facing = if (state.camera == "front") CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        val base = CameraSelector.Builder().requireLensFacing(facing).build()

        // Which Samsung "extension" modes (Night, Portrait/Bokeh, HDR...) does this lens offer?
        val ext = extensions
        val modes = mutableListOf("photo")
        if (ext != null) {
            for ((name, m) in EXT_MODES) if (runCatching { ext.isExtensionAvailable(base, m) }.getOrDefault(false)) modes += name
        }
        caps.modes = modes
        if (state.mode !in modes) state.mode = "photo"

        val selector = EXT_MODES[state.mode]?.let { ext?.getExtensionEnabledCameraSelector(base, it) } ?: base

        val ratio = if (state.aspectRatio == "16:9") AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
        val res = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
            .build()

        val pb = Preview.Builder().setResolutionSelector(res)
        Camera2Interop.Extender(pb).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                liveIso = result.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY)
                liveShutterNs = result.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME)
            }
        })
        val preview = pb.build()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        val ic = ImageCapture.Builder()
            .setResolutionSelector(res)
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .build()

        p.unbindAll()
        camera = try {
            p.bindToLifecycle(owner, selector, preview, ic)
        } catch (e: Exception) {
            Log.e(TAG, "bind failed, falling back to plain photo mode", e)
            state.mode = "photo"
            p.bindToLifecycle(owner, base, preview, ic)
        }
        imageCapture = ic
        boundKey = bindKey()
        readCaps()
        applyAll()
    }

    private fun readCaps() {
        val cam = camera ?: return
        val info = Camera2CameraInfo.from(cam.cameraInfo)
        fun <T> c(k: CameraCharacteristics.Key<T>): T? = runCatching { info.getCameraCharacteristic(k) }.getOrNull()

        val capsList = c(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        caps.manualSensor = capsList.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        c(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { caps.isoMin = it.lower; caps.isoMax = it.upper }
        c(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
            caps.shutterMinSec = it.lower / 1e9; caps.shutterMaxSec = it.upper / 1e9
        }
        caps.minFocusDiopters = c(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        caps.hasFlash = c(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
        caps.hasOis = (c(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0))
            .contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        caps.effects = namesFor(c(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS), EFFECTS)
        caps.scenes = namesFor(c(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES), SCENES)
        caps.whiteBalances = namesFor(c(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES), WB).ifEmpty { listOf("auto") }

        val es = cam.cameraInfo.exposureState
        if (es.isExposureCompensationSupported) {
            val step = es.exposureCompensationStep.toDouble()
            caps.evStep = step
            caps.evMin = es.exposureCompensationRange.lower * step
            caps.evMax = es.exposureCompensationRange.upper * step
        } else {
            caps.evMin = 0.0; caps.evMax = 0.0
        }
        cam.cameraInfo.zoomState.value?.let { caps.zoomMin = it.minZoomRatio.toDouble(); caps.zoomMax = it.maxZoomRatio.toDouble() }
    }

    private fun namesFor(values: IntArray?, table: Map<String, Int>): List<String> {
        val out = ArrayList<String>()
        if (values != null) for (v in values) table.entries.firstOrNull { it.value == v }?.let { out.add(it.key) }
        return out
    }

    // ---------------------------------------------------------------- applying

    /**
     * Apply a set of changes using the shared vocabulary (same keys as Claude's tool).
     * Returns human-readable notes about anything that could not be done exactly.
     */
    fun applyChanges(ch: Map<String, Any?>): List<String> {
        val notes = mutableListOf<String>()
        val s = state
        if (ch.bool("reset") == true) {
            val keepCam = s.camera
            val fresh = CamState(camera = keepCam)
            copyState(fresh)
        }
        ch["camera"]?.str()?.let { v ->
            s.camera = when (v) { "front", "selfie" -> "front"; "toggle", "switch" -> if (s.camera == "front") "back" else "front"; else -> "back" }
        }
        ch["mode"]?.str()?.let { s.mode = it }
        ch["aspect_ratio"]?.str()?.let { if (it == "16:9" || it == "4:3") s.aspectRatio = it }

        ch["iso"]?.let { v -> s.iso = if (v.str() == "auto") null else v.num()?.roundToInt() }
        ch["shutter"]?.let { v -> s.shutterSec = if (v.str() == "auto") null else v.num() }
        ch.num("exposure_compensation")?.let { s.ev = it }
        ch.num("exposure_compensation_delta")?.let { s.ev += it }
        ch["white_balance"]?.str()?.let { s.whiteBalance = normalizeWb(it) }
        ch["focus"]?.str()?.let { s.focus = it; if (it != "manual") s.focusDistanceM = null }
        ch.num("focus_distance_m")?.let { s.focus = "manual"; s.focusDistanceM = it }
        ch.num("zoom")?.let { s.zoom = it }
        ch.num("zoom_delta")?.let { s.zoom = (s.zoom + it) }
        ch["flash"]?.str()?.let { s.flash = it }
        ch.bool("torch")?.let { s.torch = it }
        ch["color_effect"]?.str()?.let { s.colorEffect = it }
        ch["scene"]?.str()?.let { s.scene = it }
        ch["sharpness"]?.str()?.let { s.sharpness = it }
        ch["noise_reduction"]?.str()?.let { s.noiseReduction = it }
        ch.bool("stabilization")?.let { s.stabilization = it }
        ch.bool("exposure_lock")?.let { s.exposureLock = it }
        ch.bool("white_balance_lock")?.let { s.whiteBalanceLock = it }
        ch.num("timer_seconds")?.let { s.timerSec = it.roundToInt().coerceIn(0, 30) }

        if (bindKey() != boundKey) {
            val wanted = s.mode
            bind()
            if (s.mode != wanted) notes += "${pretty(wanted)} mode isn't available on this camera, so I stayed in photo mode."
        }
        notes += applyAll()
        onChanged()
        return notes
    }

    private fun copyState(f: CamState) {
        val s = state
        s.camera = f.camera; s.mode = f.mode; s.iso = f.iso; s.shutterSec = f.shutterSec; s.ev = f.ev
        s.whiteBalance = f.whiteBalance; s.focus = f.focus; s.focusDistanceM = f.focusDistanceM; s.zoom = f.zoom
        s.flash = f.flash; s.torch = f.torch; s.colorEffect = f.colorEffect; s.scene = f.scene
        s.sharpness = f.sharpness; s.noiseReduction = f.noiseReduction; s.stabilization = f.stabilization
        s.exposureLock = f.exposureLock; s.whiteBalanceLock = f.whiteBalanceLock; s.aspectRatio = f.aspectRatio; s.timerSec = f.timerSec
    }

    /** Push the whole state to the camera. Returns notes about clamped/unsupported values. */
    private fun applyAll(): List<String> {
        val cam = camera ?: return emptyList()
        val notes = mutableListOf<String>()
        val s = state
        val extensionMode = s.mode != "photo"

        // Clamp to hardware.
        s.zoom = s.zoom.coerceIn(caps.zoomMin, caps.zoomMax)
        s.ev = (s.ev / caps.evStep).roundToInt() * caps.evStep
        if (s.ev < caps.evMin || s.ev > caps.evMax) { s.ev = s.ev.coerceIn(caps.evMin, caps.evMax); notes += "Exposure compensation is limited to ${fmtEv(caps.evMin)} to ${fmtEv(caps.evMax)}." }
        s.iso?.let { if (it < caps.isoMin || it > caps.isoMax) { s.iso = it.coerceIn(caps.isoMin, caps.isoMax); notes += "ISO range here is ${caps.isoMin} to ${caps.isoMax}." } }
        s.shutterSec?.let { if (it < caps.shutterMinSec || it > caps.shutterMaxSec) { s.shutterSec = it.coerceIn(caps.shutterMinSec, caps.shutterMaxSec); notes += "Shutter range here is ${fmtShutter(caps.shutterMinSec)} to ${fmtShutter(caps.shutterMaxSec)}." } }

        val cc = cam.cameraControl
        cc.setZoomRatio(s.zoom.toFloat())
        if (caps.evMax > caps.evMin) cc.setExposureCompensationIndex((s.ev / caps.evStep).roundToInt())
        if (caps.hasFlash) cc.enableTorch(s.torch) else if (s.torch) { s.torch = false; notes += "This camera has no flash light." }
        imageCapture?.flashMode = when (s.flash) { "on" -> ImageCapture.FLASH_MODE_ON; "auto" -> ImageCapture.FLASH_MODE_AUTO; else -> ImageCapture.FLASH_MODE_OFF }

        if (extensionMode) {
            if (s.iso != null || s.shutterSec != null || s.whiteBalance != "auto" || s.focus == "manual" || s.colorEffect != "none")
                notes += "${pretty(s.mode)} mode handles exposure and colour itself, so manual settings are paused."
            return notes
        }

        val b = CaptureRequestOptions.Builder()
        val manualExposure = s.iso != null || s.shutterSec != null
        if (manualExposure && !caps.manualSensor) {
            s.iso = null; s.shutterSec = null
            notes += "This camera doesn't allow manual ISO or shutter from apps."
        } else if (manualExposure) {
            val iso = s.iso ?: (liveIso ?: 100).coerceIn(caps.isoMin, caps.isoMax)
            val expNs = s.shutterSec?.let { (it * 1e9).toLong() } ?: (liveShutterNs ?: 16_666_666L)
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(expNs, 33_333_333L))
            // Remember the filled-in half so the readout shows real numbers.
            s.iso = iso; s.shutterSec = expNs / 1e9
        }
        if (s.exposureLock) b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)

        if (s.whiteBalance != "auto") {
            val wb = WB[s.whiteBalance]
            if (wb != null && s.whiteBalance in caps.whiteBalances) b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, wb)
            else { notes += "White balance '${s.whiteBalance}' isn't supported here."; s.whiteBalance = "auto" }
        }
        if (s.whiteBalanceLock) b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)

        when (s.focus) {
            "manual" -> if (caps.minFocusDiopters > 0f) {
                val m = s.focusDistanceM ?: 1000.0
                val diopters = if (m >= 100) 0f else (1.0 / m.coerceAtLeast(0.01)).toFloat().coerceIn(0f, caps.minFocusDiopters)
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
            } else { notes += "This lens has fixed focus."; s.focus = "auto" }
            "macro" -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO)
        }

        if (s.colorEffect != "none") {
            val e = EFFECTS[s.colorEffect]
            if (e != null && s.colorEffect in caps.effects) b.setCaptureRequestOption(CaptureRequest.CONTROL_EFFECT_MODE, e)
            else { notes += "The '${s.colorEffect}' effect isn't supported here."; s.colorEffect = "none" }
        }
        if (s.scene != "none") {
            val sc = SCENES[s.scene]
            if (sc != null && s.scene in caps.scenes && !manualExposure) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                b.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, sc)
            } else { notes += "The '${s.scene}' scene isn't available right now."; s.scene = "none" }
        }
        b.setCaptureRequestOption(CaptureRequest.EDGE_MODE, LEVEL_EDGE[s.sharpness] ?: CaptureRequest.EDGE_MODE_FAST)
        b.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, LEVEL_NR[s.noiseReduction] ?: CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        if (caps.hasOis) b.setCaptureRequestOption(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (s.stabilization) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
        )

        try {
            Camera2CameraControl.from(cc).setCaptureRequestOptions(b.build())
        } catch (e: Exception) {
            Log.e(TAG, "could not apply capture options", e)
            notes += "The camera refused some settings."
        }
        return notes
    }

    fun tapToFocus(x: Float, y: Float) {
        val cam = camera ?: return
        if (state.focus == "manual") { state.focus = "auto"; applyAll(); onChanged() }
        val pt = previewView.meteringPointFactory.createPoint(x, y)
        cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
    }

    fun pinchZoom(scale: Float) {
        state.zoom = (state.zoom * scale).coerceIn(caps.zoomMin, caps.zoomMax)
        camera?.cameraControl?.setZoomRatio(state.zoom.toFloat())
        onChanged()
    }

    // ---------------------------------------------------------------- capture

    @SuppressLint("SimpleDateFormat")
    fun takePhotos(count: Int, onTick: (Int) -> Unit, onSaved: (Uri?, String?) -> Unit) {
        val n = count.coerceIn(1, 20)
        fun shoot(i: Int) {
            val ic = imageCapture ?: return onSaved(null, "Camera not ready")
            val name = "VoiceCam_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                // Same folder as Samsung Camera, so Gallery swipes through all camera shots together.
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
            }
            val opts = ImageCapture.OutputFileOptions.Builder(
                ctx.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ).build()
            ic.takePicture(opts, ContextCompat.getMainExecutor(ctx), object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                    onSaved(r.savedUri, null)
                    if (i + 1 < n) main.postDelayed({ shoot(i + 1) }, 150)
                }
                override fun onError(e: ImageCaptureException) { onSaved(null, e.message) }
            })
        }
        val t = state.timerSec
        if (t <= 0) { shoot(0); return }
        for (k in t downTo 1) main.postDelayed({ onTick(k) }, ((t - k) * 1000).toLong())
        main.postDelayed({ onTick(0); shoot(0) }, t * 1000L)
    }

    // ---------------------------------------------------------------- describing

    fun statusLine(): String {
        val s = state
        val parts = mutableListOf<String>()
        if (s.mode != "photo") parts += pretty(s.mode).uppercase()
        parts += if (s.iso != null) "ISO ${s.iso}" else "ISO ${liveIso ?: "auto"}A"
        parts += if (s.shutterSec != null) fmtShutter(s.shutterSec!!) else (liveShutterNs?.let { fmtShutter(it / 1e9) + "A" } ?: "auto")
        if (abs(s.ev) > 0.01) parts += "EV " + fmtEv(s.ev)
        parts += "WB " + pretty(s.whiteBalance)
        parts += String.format(Locale.US, "%.1fx", s.zoom)
        if (s.focus != "auto") parts += if (s.focus == "manual") "MF " + (s.focusDistanceM?.let { if (it >= 100) "∞" else String.format(Locale.US, "%.2fm", it) } ?: "∞") else "Macro"
        if (s.flash != "off") parts += "Flash " + s.flash
        if (s.torch) parts += "Torch"
        if (s.colorEffect != "none") parts += pretty(s.colorEffect)
        if (s.scene != "none") parts += pretty(s.scene)
        if (s.timerSec > 0) parts += "⏱${s.timerSec}s"
        if (s.aspectRatio != "4:3") parts += s.aspectRatio
        if (s.camera == "front") parts += "Front"
        return parts.joinToString(" · ")
    }

    /** Compact JSON-ish description of state + capabilities for Claude. */
    fun describeForModel(): String {
        val s = state; val c = caps
        return """
            |Current settings: camera=${s.camera}, mode=${s.mode}, iso=${s.iso ?: "auto (currently ${liveIso ?: "?"})"}, shutter=${s.shutterSec?.let { fmtShutter(it) } ?: "auto (currently ${liveShutterNs?.let { fmtShutter(it / 1e9) } ?: "?"})"}, exposure_compensation=${fmtEv(s.ev)}, white_balance=${s.whiteBalance}, focus=${s.focus}${s.focusDistanceM?.let { " at ${it}m" } ?: ""}, zoom=${s.zoom}, flash=${s.flash}, torch=${s.torch}, color_effect=${s.colorEffect}, scene=${s.scene}, sharpness=${s.sharpness}, noise_reduction=${s.noiseReduction}, stabilization=${s.stabilization}, exposure_lock=${s.exposureLock}, white_balance_lock=${s.whiteBalanceLock}, aspect_ratio=${s.aspectRatio}, timer_seconds=${s.timerSec}
            |This camera supports: modes=${c.modes}, manual_iso_shutter=${c.manualSensor}, iso ${c.isoMin}-${c.isoMax}, shutter ${fmtShutter(c.shutterMinSec)}-${fmtShutter(c.shutterMaxSec)}, exposure_compensation ${fmtEv(c.evMin)}..${fmtEv(c.evMax)} EV, zoom ${c.zoomMin}-${c.zoomMax}x, manual_focus=${c.minFocusDiopters > 0f} (closest ${if (c.minFocusDiopters > 0f) String.format(Locale.US, "%.2fm", 1 / c.minFocusDiopters) else "n/a"}), flash=${c.hasFlash}, white_balances=${c.whiteBalances}, color_effects=${c.effects}, scenes=${c.scenes}
        """.trimMargin()
    }

    companion object {
        private const val TAG = "VoiceCam"

        val EXT_MODES = linkedMapOf(
            "night" to ExtensionMode.NIGHT,
            "portrait" to ExtensionMode.BOKEH,
            "hdr" to ExtensionMode.HDR,
            "auto_enhance" to ExtensionMode.AUTO,
            "face_retouch" to ExtensionMode.FACE_RETOUCH,
        )
        val WB = linkedMapOf(
            "auto" to CaptureRequest.CONTROL_AWB_MODE_AUTO,
            "daylight" to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
            "cloudy" to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            "shade" to CaptureRequest.CONTROL_AWB_MODE_SHADE,
            "twilight" to CaptureRequest.CONTROL_AWB_MODE_TWILIGHT,
            "incandescent" to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
            "fluorescent" to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
            "warm_fluorescent" to CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT,
        )
        val EFFECTS = linkedMapOf(
            "none" to CaptureRequest.CONTROL_EFFECT_MODE_OFF,
            "mono" to CaptureRequest.CONTROL_EFFECT_MODE_MONO,
            "sepia" to CaptureRequest.CONTROL_EFFECT_MODE_SEPIA,
            "negative" to CaptureRequest.CONTROL_EFFECT_MODE_NEGATIVE,
            "solarize" to CaptureRequest.CONTROL_EFFECT_MODE_SOLARIZE,
            "posterize" to CaptureRequest.CONTROL_EFFECT_MODE_POSTERIZE,
            "aqua" to CaptureRequest.CONTROL_EFFECT_MODE_AQUA,
            "whiteboard" to CaptureRequest.CONTROL_EFFECT_MODE_WHITEBOARD,
            "blackboard" to CaptureRequest.CONTROL_EFFECT_MODE_BLACKBOARD,
        )
        val SCENES = linkedMapOf(
            "action" to CaptureRequest.CONTROL_SCENE_MODE_ACTION,
            "portrait_scene" to CaptureRequest.CONTROL_SCENE_MODE_PORTRAIT,
            "landscape" to CaptureRequest.CONTROL_SCENE_MODE_LANDSCAPE,
            "night_scene" to CaptureRequest.CONTROL_SCENE_MODE_NIGHT,
            "sunset" to CaptureRequest.CONTROL_SCENE_MODE_SUNSET,
            "sports" to CaptureRequest.CONTROL_SCENE_MODE_SPORTS,
            "party" to CaptureRequest.CONTROL_SCENE_MODE_PARTY,
            "candlelight" to CaptureRequest.CONTROL_SCENE_MODE_CANDLELIGHT,
            "snow" to CaptureRequest.CONTROL_SCENE_MODE_SNOW,
            "beach" to CaptureRequest.CONTROL_SCENE_MODE_BEACH,
            "fireworks" to CaptureRequest.CONTROL_SCENE_MODE_FIREWORKS,
            "backlight_hdr" to CaptureRequest.CONTROL_SCENE_MODE_HDR,
        )
        val LEVEL_EDGE = mapOf(
            "off" to CaptureRequest.EDGE_MODE_OFF,
            "normal" to CaptureRequest.EDGE_MODE_FAST,
            "high" to CaptureRequest.EDGE_MODE_HIGH_QUALITY,
        )
        val LEVEL_NR = mapOf(
            "off" to CaptureRequest.NOISE_REDUCTION_MODE_OFF,
            "normal" to CaptureRequest.NOISE_REDUCTION_MODE_FAST,
            "high" to CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
        )

        fun normalizeWb(v: String): String = when (v.lowercase().replace(' ', '_')) {
            "sunny", "sun", "daylight", "outdoor" -> "daylight"
            "cloudy", "overcast", "cloudy_daylight" -> "cloudy"
            "tungsten", "incandescent", "indoor", "indoors" -> "incandescent"
            "fluorescent", "office" -> "fluorescent"
            else -> v.lowercase().replace(' ', '_')
        }

        fun pretty(v: String) = v.replace('_', ' ').replaceFirstChar { it.uppercase() }

        fun fmtShutter(sec: Double): String =
            if (sec >= 0.95) String.format(Locale.US, "%.1fs", sec).replace(".0s", "s")
            else "1/" + (1.0 / sec).roundToInt()

        fun fmtEv(ev: Double): String = (if (ev > 0) "+" else "") + String.format(Locale.US, "%.1f", ev)
    }
}

// Loose helpers for maps coming from JSON or the local parser.
private fun Any.str(): String = toString().trim().lowercase()
private fun Any.num(): Double? = when (this) {
    is Number -> toDouble()
    else -> toString().trim().toDoubleOrNull()
}
private fun Map<String, Any?>.num(k: String): Double? = this[k]?.num()
private fun Map<String, Any?>.bool(k: String): Boolean? = when (val v = this[k]) {
    null -> null
    is Boolean -> v
    else -> v.toString().trim().lowercase().let { it == "true" || it == "on" || it == "yes" }
}
