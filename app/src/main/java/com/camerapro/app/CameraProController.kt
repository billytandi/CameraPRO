package com.camerapro.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.WindowManager
import android.util.Range
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class CamDesc(
    val id: String,
    val facing: Int,
    val focalMm: Float,
    val flash: Boolean,
    val physicalIds: List<String>,
    val sixteenNineSizes: List<Size>,
    val qualities: Set<Quality>,
    val qualityNames: List<String>,
    val fpsRanges: List<Pair<Int, Int>>,
    val videoStabSupported: Boolean,
    val previewStabSupported: Boolean,
    val videoStabModes: List<Int>
) {
    val facingLabel: String get() = if (facing == CameraCharacteristics.LENS_FACING_BACK) "BACK" else "FRONT"
    val isLogical: Boolean get() = physicalIds.isNotEmpty()
    fun label(): String {
        val q = qualityNames.joinToString(",")
        return "ID $id $facingLabel ${focalMm}mm flash=${if (flash) "Y" else "N"} phys=${if (isLogical) physicalIds.joinToString("+") else "-"} Q[$q] stabV=${videoStabSupported} stabP=${previewStabSupported}"
    }
}

enum class SelectorMode { LOGICAL_UW, LOGICAL_1X, LOGICAL_3X, PHYSICAL }

enum class VendorMode { OFF, SW_VIDEO, SUPER, BOTH, SW_VIDEO_MAXFPS60, REC_FPS60_ONLY }

/** Where the vendor keys are placed in the direct Camera2 probe (decomposition test). */
enum class DirectPlacement { NONE, REPEATING_ONLY, SESSION_ONLY, BOTH }

/** One direct-probe run. fps/optical == null means "use controller default / unset". */
data class DirectProbeConfig(
    val cameraId: String = "52",
    val vendorMode: VendorMode = VendorMode.OFF,
    val placement: DirectPlacement = DirectPlacement.BOTH,
    val fullSamsungSession: Boolean = false,
    val fps: Int? = null,
    val opticalMode: Int? = null,
    val forceAe60: Boolean = false,
    val usePreviewStream: Boolean = false,
    val maxRecordWidth: Int? = null,
    val streamUseCaseRecord: Boolean = false,
    val durationSec: Int = 6,
    /** Subset bitmask of the Samsung FULL session companion keys (null = all bits).
     *  bit0 shootingMode, bit1 cameraClient, bit2 recordingDrMode, bit3 ssmShotMode,
     *  bit4 recordingExtraMode, bit5 fastCaptureOption, bit6 specialImageQualityPolicy,
     *  bit7 recordingMax/MinFps pair. Vendor stab keys are controlled by placement,
     *  not by this mask. */
    val fullMask: Int? = null,
    /** android.hardware.camera2.params.SessionConfiguration session type
     *  (0 = SESSION_REGULAR, 1 = SESSION_HIGH_SPEED). */
    val sessionType: Int = 0,
    /** Optional session keys whose Samsung values are not yet proven (set only via adb). */
    val clientHint: Int? = null,
    val operationVerification: Int? = null,
    val videoMode: Int? = null,
    val videoVdisMode: Int? = null,
    /** Force HEVC for a non-high-speed run (4K60 drop mitigation experiment). */
    val forceHevc: Boolean = false,
    /** Save direct recordings into MediaStore Movies/CameraPRO (visible in Gallery). */
    val saveToGallery: Boolean = true
) {
    override fun toString(): String =
        "cam=$cameraId vendor=$vendorMode placement=$placement fullSession=$fullSamsungSession fullMask=$fullMask sessionType=$sessionType clientHint=$clientHint opVerify=$operationVerification videoMode=$videoMode videoVdis=$videoVdisMode fpsReq=$fps optical=$opticalMode forceAe60=$forceAe60 preview=$usePreviewStream maxW=$maxRecordWidth usecaseRec=$streamUseCaseRecord hevc=$forceHevc dur=${durationSec}s gallery=$saveToGallery"
}

class CameraProController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val log: (String) -> Unit,
    private val onCamerasReady: (List<CamDesc>) -> Unit,
    private val gpsTracker: GpsTelemetryTracker
) {
    private val gyroLogger = GyroLogger(context, log)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val executor = ContextCompat.getMainExecutor(context)

    private var provider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    var isRecording: Boolean by mutableStateOf(false)
        private set

    var descs: List<CamDesc> = emptyList()
        private set

    // ---- Settings (mutated by UI, then bindCurrent()) ----
    var selectorMode: SelectorMode = SelectorMode.PHYSICAL
    var physicalId: String? = null   // for PHYSICAL mode; default = ultrawide direct
    var quality: Quality = Quality.FHD
    var fps: Int = 30
    var stabilizationEnabled: Boolean = true
    var vendorMode: VendorMode = VendorMode.OFF
    val superSteadyAttempt: Boolean get() = vendorMode != VendorMode.OFF
    var torchOn: Boolean = false
    var torchCrossCam: Boolean = true
    var gpsEnabled: Boolean = false
    var logFrameTimestamps: Boolean = false

    // ---- Direct-probe settings (UI chips / adb intent extras) ----
    var directCameraId: String = "52"
    var directPlacement: DirectPlacement = DirectPlacement.SESSION_ONLY
    var directFullSession: Boolean = true
    var directFpsOverride: Int? = null
    var directOpticalMode: Int? = null
    /** Set from an adb intent before init(); consumed once after the hidden-id probe. */
    var autoDirectRequest: DirectProbeConfig? = null

    var boundCameraId: String by mutableStateOf("-")
        private set
    var boundStabVideoApplied: Boolean by mutableStateOf(false)
        private set
    var boundStabPreviewApplied: Boolean by mutableStateOf(false)
        private set

    private var lastBaseName: String? = null
    private var vendorDisabledAfterFailure: Boolean = false

    // Per-frame sensor timestamps (elapsedRealtimeNanos domain, same as gyro)
    val frameTimestamps = mutableListOf<Long>()
    val frameRotations = mutableListOf<Int>()
    @Volatile var collectingFrames: Boolean = false

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            log("TORCH cb: id=$cameraId enabled=$enabled")
        }
        override fun onTorchModeUnavailable(cameraId: String) {
            log("TORCH unavailable: id=$cameraId")
        }
    }

    companion object {
        // Samsung vendor capture keys discovered in SamsungCamera dex.
        private val KEY_SW_SUPER_STEADY =
            CaptureRequest.Key<Boolean>("samsung.android.control.swSuperVideoStabilization", Boolean::class.java)
        private val KEY_SW_STAB =
            CaptureRequest.Key<Byte>("samsung.android.control.swVideoStabilization", Byte::class.java)
        private val KEY_REC_MAX_FPS =
            CaptureRequest.Key<Int>("samsung.android.control.recordingMaxFps", Int::class.java)
        private val KEY_REC_MIN_FPS =
            CaptureRequest.Key<Int>("samsung.android.control.recordingMinFps", Int::class.java)
        // --- Keys below verified against SamsungCamera.apk strings + live logcat of
        // com.sec.android.app.camera (BeautyVideoMaker.setSessionKeys, 2026-12-11) ---
        private val KEY_SHOOTING_MODE =
            CaptureRequest.Key<Int>("samsung.android.control.shootingMode", Int::class.java)
        private val KEY_CAMERA_CLIENT =
            CaptureRequest.Key<Int>("samsung.android.control.cameraClient", Int::class.java)
        private val KEY_CAMERA_CLIENT_HINT =
            CaptureRequest.Key<Int>("samsung.android.control.cameraClientHint", Int::class.java)
        private val KEY_OPTICAL_STAB_OP_MODE =
            CaptureRequest.Key<Int>("samsung.android.lens.opticalStabilizationOperationMode", Int::class.java)
        private val KEY_RECORDING_DR_MODE =
            CaptureRequest.Key<Int>("samsung.android.control.recordingDrMode", Int::class.java)
        private val KEY_SSM_SHOT_MODE =
            CaptureRequest.Key<Int>("samsung.android.control.ssmShotMode", Int::class.java)
        private val KEY_RECORDING_EXTRA_MODE =
            CaptureRequest.Key<Int>("samsung.android.control.recordingExtraMode", Int::class.java)
        private val KEY_FAST_CAPTURE_OPTION =
            CaptureRequest.Key<Int>("samsung.android.control.fastCaptureOption", Int::class.java)
        private val KEY_SPECIAL_IMAGE_QUALITY_POLICY =
            CaptureRequest.Key<Long>("samsung.android.control.specialImageQualityPolicy", Long::class.java)
        private val KEY_VIDEO_BEAUTY_FACE =
            CaptureRequest.Key<Boolean>("samsung.android.control.videoBeautyFace", Boolean::class.java)
        // UniHAL keys, names confirmed via dumpsys media.camera (2026-12-14).
        // Values are not yet proven; set only when explicitly requested via adb extras.
        private val KEY_OPERATION_VERIFICATION =
            CaptureRequest.Key<Int>("samsung.android.unihal.operationVerification", Int::class.java)
        private val KEY_VIDEO_MODE_UNIHAL =
            CaptureRequest.Key<Int>("samsung.android.unihal.videoMode", Int::class.java)
        private val KEY_VIDEO_VDIS_MODE =
            CaptureRequest.Key<Int>("samsung.android.unihal.videoVdisMode", Int::class.java)
    }

    fun init() {
        runCatching { cameraManager.registerTorchCallback(torchCallback, mainHandler) }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            provider = future.get()
            descs = buildDescs()
            log("=== CAMERA TOPOLOGY (${descs.size} ids) ===")
            descs.forEach { log(it.label()) }
            probeHiddenIds()
            // Probe direct-open of hidden ids BEFORE binding any preview camera,
            // on a worker thread so the main thread is not blocked.
            Thread {
                // NOTE: probeOpenHidden opens logical ID20 [0,52,2]; while/after that,
                // cameraserver rejects physical 52 with CAMERA_DISABLED (observed
                // 2026-12-11). Skip the probe entirely for automated direct runs.
                if (autoDirectRequest == null) {
                    probeOpenHidden()
                } else {
                    log("HIDDEN-OPEN probe skipped (auto-direct run will open cameras itself)")
                }
                mainHandler.post {
                    // Default physical = back ultrawide (smallest focal) if present.
                    if (physicalId == null) {
                        physicalId = descs.filter { it.facing == CameraCharacteristics.LENS_FACING_BACK }
                            .minByOrNull { it.focalMm }?.id ?: descs.firstOrNull()?.id
                    }
                    val defDesc = descs.firstOrNull { it.id == physicalId }
                    pickDefaultQualityFps(defDesc)
                    onCamerasReady(descs)
                    val auto = autoDirectRequest
                    if (auto != null) {
                        // Do NOT bind CameraX first: opening ID2 (a member of logical
                        // group [0,52,2]) makes cameraserver reject physical 52 with
                        // CAMERA_DISABLED afterwards (observed 2026-12-11/12).
                        log("AUTO-DIRECT scheduled from intent (CameraX bind skipped): $auto")
                        mainHandler.postDelayed({ runDirectRecordProbe(auto) }, 500)
                    } else {
                        bindCurrent()
                    }
                }
            }.start()
        }, executor)
    }

    // Diagnostic: try characteristics for HAL ids that are hidden from cameraIdList.
    // Success means cameraserver permits this package to access hidden ids.
    private fun probeHiddenIds() {
        val candidates = listOf("20", "21", "23", "50", "52", "56", "58", "4")
        for (cid in candidates) {
            try {
                val ch = cameraManager.getCameraCharacteristics(cid)
                val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList()
                val facing = ch.get(CameraCharacteristics.LENS_FACING)
                val hwLevel = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                var phys: List<String> = emptyList()
                try {
                    val key = CameraCharacteristics.Key<ByteArray>("android.logicalMultiCamera.physicalIds", ByteArray::class.java)
                    val raw = ch.get(key)
                    if (raw != null) phys = String(raw, Charsets.UTF_8).split('\u0000').map { it.trim() }.filter { it.isNotEmpty() }
                } catch (_: Exception) { }
                val stabModes = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList()
                log("HIDDEN-PROBE id=$cid OK facing=$facing focal=$focal hwLevel=$hwLevel phys=$phys stabModes=$stabModes")
            } catch (e: Exception) {
                log("HIDDEN-PROBE id=$cid FAIL ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    // Diagnostic: open hidden ids directly via Camera2 and verify frames stream.
    private fun probeOpenHidden() {
        val candidates = listOf("52", "20", "21")
        val thread = HandlerThread("hidden-probe")
        thread.start()
        val handler = Handler(thread.looper)
        for (cid in candidates) {
            var reader: ImageReader? = null
            var device: CameraDevice? = null
            var session: CameraCaptureSession? = null
            try {
                val r = ImageReader.newInstance(1280, 720, ImageFormat.YUV_420_888, 4)
                reader = r
                val frames = AtomicInteger(0)
                val frameLatch = CountDownLatch(1)
                r.setOnImageAvailableListener({ reader2 ->
                    val img = reader2.acquireLatestImage()
                    if (img != null) {
                        img.close()
                        if (frames.incrementAndGet() >= 5) frameLatch.countDown()
                    }
                }, handler)
                val openLatch = CountDownLatch(1)
                var openError: String? = null
                cameraManager.openCamera(cid, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) { device = camera; openLatch.countDown() }
                    override fun onDisconnected(camera: CameraDevice) { camera.close(); openLatch.countDown() }
                    override fun onError(camera: CameraDevice, error: Int) { openError = "error=$error"; camera.close(); openLatch.countDown() }
                }, handler)
                if (!openLatch.await(5, TimeUnit.SECONDS)) {
                    log("HIDDEN-OPEN id=$cid TIMEOUT waiting open")
                    continue
                }
                val cam = device
                if (cam == null) {
                    log("HIDDEN-OPEN id=$cid FAIL open $openError")
                    continue
                }
                val sessLatch = CountDownLatch(1)
                var sessFailed = false
                cam.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { session = s; sessLatch.countDown() }
                    override fun onConfigureFailed(s: CameraCaptureSession) { sessFailed = true; sessLatch.countDown() }
                }, handler)
                if (!sessLatch.await(5, TimeUnit.SECONDS) || sessFailed || session == null) {
                    log("HIDDEN-OPEN id=$cid FAIL session failed=$sessFailed")
                    continue
                }
                val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                req.addTarget(r.surface)
                session?.setRepeatingRequest(req.build(), null, handler)
                val ok = frameLatch.await(5, TimeUnit.SECONDS)
                log("HIDDEN-OPEN id=$cid frames=${frames.get()} streamed=$ok")
            } catch (e: Exception) {
                log("HIDDEN-OPEN id=$cid EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                try { session?.close() } catch (_: Exception) { }
                try { device?.close() } catch (_: Exception) { }
                try { reader?.close() } catch (_: Exception) { }
                Thread.sleep(300)
            }
        }
        thread.quitSafely()
        log("HIDDEN-OPEN probe done")
    }

    // ---------- Direct Camera2 recording probe (hidden physical ids) ----------
    private var directProbing = false
    private var directActiveCameraId: String? = null
    private var directTorchEngagedId: String? = null
    @Volatile private var directCancelRequested = false

    private fun applyDirectVendorKeys(builder: CaptureRequest.Builder, mode: VendorMode = vendorMode) {
        when (mode) {
            VendorMode.OFF -> {}
            VendorMode.SW_VIDEO -> builder.set(KEY_SW_STAB, 1.toByte())
            VendorMode.SUPER -> builder.set(KEY_SW_SUPER_STEADY, true)
            VendorMode.BOTH -> {
                builder.set(KEY_SW_STAB, 1.toByte())
                builder.set(KEY_SW_SUPER_STEADY, true)
            }
            VendorMode.SW_VIDEO_MAXFPS60 -> {
                builder.set(KEY_SW_STAB, 1.toByte())
                builder.set(KEY_REC_MAX_FPS, 60)
                builder.set(KEY_REC_MIN_FPS, 60)
            }
            VendorMode.REC_FPS60_ONLY -> {
                builder.set(KEY_REC_MAX_FPS, 60)
                builder.set(KEY_REC_MIN_FPS, 60)
            }
        }
    }

    /**
     * Full Samsung Camera VIDEO-mode session-parameter set, as logged live by
     * BeautyVideoMaker.setSessionKeys (2026-12-11, SM-G996B):
     * shootingMode=3 (UNI_SHOOTING_MODE_VIDEO), cameraClient=0, recordingMaxFps=60,
     * recordingMinFps=30, swVideoStabilization=1, swSuperVideoStabilization=<per mode>,
     * recordingDrMode/ssmShotMode/recordingExtraMode/fastCaptureOption=0,
     * specialImageQualityPolicy=0 (int64). cameraClientHint/operationVerification
     * values are not yet known from runtime logs, so they are deliberately omitted.
     */
    private fun applySamsungVideoSessionKeys(
        builder: CaptureRequest.Builder, mode: VendorMode, fpsReq: Int, mask: Int? = null
    ) {
        // Subset ablation (2026-12-14): bit set in mask (or mask == null) = send that key.
        fun on(bit: Int) = mask == null || (mask and (1 shl bit)) != 0
        if (on(0)) builder.set(KEY_SHOOTING_MODE, 3)
        if (on(1)) builder.set(KEY_CAMERA_CLIENT, 0)
        if (on(2)) builder.set(KEY_RECORDING_DR_MODE, 0)
        if (on(3)) builder.set(KEY_SSM_SHOT_MODE, 0)
        if (on(4)) builder.set(KEY_RECORDING_EXTRA_MODE, 0)
        if (on(5)) builder.set(KEY_FAST_CAPTURE_OPTION, 0)
        if (on(6)) builder.set(KEY_SPECIAL_IMAGE_QUALITY_POLICY, 0L)
        if (on(7)) {
            if (mode == VendorMode.SW_VIDEO_MAXFPS60 || mode == VendorMode.REC_FPS60_ONLY || fpsReq >= 60) {
                builder.set(KEY_REC_MAX_FPS, 60)
                builder.set(KEY_REC_MIN_FPS, 60)
            } else {
                builder.set(KEY_REC_MAX_FPS, 60)
                builder.set(KEY_REC_MIN_FPS, 30)
            }
        }
        // Samsung pairs swVideoStabilization=1 whenever SuperSteady is on (UI SUPER == our BOTH).
        if (mode == VendorMode.SW_VIDEO || mode == VendorMode.BOTH || mode == VendorMode.SUPER ||
            mode == VendorMode.SW_VIDEO_MAXFPS60
        ) {
            builder.set(KEY_SW_STAB, 1.toByte())
        }
        if (mode == VendorMode.SUPER || mode == VendorMode.BOTH) {
            builder.set(KEY_SW_SUPER_STEADY, true)
        }
    }

    fun runDirectRecordProbe(config: DirectProbeConfig? = null) {
        if (directProbing) { log("DIRECT-REC already running"); return }
        if (isRecording) { log("DIRECT-REC skipped: recording already active"); return }
        val fromAutoIntent = config != null
        val baseCfg = config ?: DirectProbeConfig(
            cameraId = directCameraId,
            vendorMode = vendorMode,
            placement = directPlacement,
            fullSamsungSession = directFullSession,
            fps = directFpsOverride ?: fps,
            opticalMode = directOpticalMode
        )
        // Proven 2026-12-12: vendor stabilization session params are rejected by
        // the HAL at 3840x2160 but accepted at 1920x1080 -> cap width for stab modes.
        val stabModes = setOf(VendorMode.SW_VIDEO, VendorMode.SUPER, VendorMode.BOTH, VendorMode.SW_VIDEO_MAXFPS60)
        var cfg = baseCfg
        // Repeating vendor stab keys are a proven permanent 0-frame stall (2026-12-12).
        // BOTH placement duplicates them into the repeating request, so coerce it to
        // SESSION_ONLY for stab modes instead of silently producing a dead take.
        if (cfg.placement == DirectPlacement.BOTH && cfg.vendorMode in stabModes) {
            log("DIRECT-REC WARNING: BOTH + vendor stab would duplicate stab keys in repeating (proven 0-frame stall) -> SESSION_ONLY")
            cfg = cfg.copy(placement = DirectPlacement.SESSION_ONLY)
        }
        if (cfg.maxRecordWidth == null && cfg.vendorMode in stabModes) {
            cfg = cfg.copy(maxRecordWidth = 1920)
        }
        autoDirectRequest = null
        directCancelRequested = false
        directProbing = true
        // Free CameraX cameras first (called on main thread from UI).
        try { provider?.unbindAll() } catch (e: Exception) { log("DIRECT-REC unbindAll failed: ${e.message}") }
        Thread {
            try {
                directRecordProbeInternal(cfg)
            } catch (e: Exception) {
                log("DIRECT-REC EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                directProbing = false
                isRecording = false
                disengageDirectTorch()
                directActiveCameraId = null
                // Automated intent runs do not need CameraX preview afterwards;
                // keeping the camera closed avoids racing the next adb case.
                if (!fromAutoIntent) mainHandler.post { bindCurrent() }
            }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun displayRotationDegrees(): Int {
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display?.rotation ?: android.view.Surface.ROTATION_0
        } else {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
        }
        return when (rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun orientationHintFor(ch: CameraCharacteristics): Int {
        val sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val facing = ch.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        val display = displayRotationDegrees()
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensor + display) % 360
        } else {
            (sensor - display + 360) % 360
        }
    }

    private fun engageDirectTorch(cameraId: String) {
        if (!torchOn) return
        val flashId = flashCameraId()
        if (flashId == null) { log("TORCH direct: no flash camera"); return }
        if (flashId == cameraId) {
            log("TORCH direct: recording camera $cameraId owns the flash; FLASH_MODE_TORCH is set in the request")
            return
        }
        runCatching { cameraManager.setTorchMode(flashId, true) }
            .onSuccess {
                directTorchEngagedId = flashId
                log("TORCH direct cross-cam id=$flashId while recording $cameraId")
            }
            .onFailure {
                log("TORCH direct cross-cam FAILED id=$flashId: ${it.javaClass.simpleName}: ${it.message}")
            }
    }

    private fun disengageDirectTorch() {
        val id = directTorchEngagedId ?: return
        runCatching { cameraManager.setTorchMode(id, false) }
        log("TORCH direct cross-cam off id=$id")
        directTorchEngagedId = null
    }

    private fun directRecordProbeInternal(cfg: DirectProbeConfig) {
        val cid = cfg.cameraId
        directActiveCameraId = cid
        val effectiveOptical = cfg.opticalMode ?: if (cfg.fullSamsungSession) 1 else null
        log("DIRECT-REC start $cfg effectiveOptical=$effectiveOptical")
        Thread.sleep(600) // let CameraX fully release the previously bound camera (open retries cover the rest)
        val ch = cameraManager.getCameraCharacteristics(cid)
        val orientationHint = orientationHintFor(ch)
        log("DIRECT-REC orientationHint=$orientationHint sensor=${ch.get(CameraCharacteristics.SENSOR_ORIENTATION)} display=${displayRotationDegrees()}")
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val recSizes = map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
        val distinct = recSizes.distinctBy { it.width to it.height }
        log("DIRECT-REC recorder sizes: " + distinct.sortedByDescending { it.width * it.height }.take(14).joinToString(",") { "${it.width}x${it.height}" })
        val fpsRanges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        log("DIRECT-REC ae fps ranges: " + fpsRanges.joinToString(",") { "[${it.lower},${it.upper}]" })
        val maxW = cfg.maxRecordWidth ?: 3840
        val wantFps = cfg.fps
            ?: if (cfg.vendorMode == VendorMode.SW_VIDEO_MAXFPS60 || cfg.vendorMode == VendorMode.REC_FPS60_ONLY) 60 else fps
        val isHighSpeed = cfg.sessionType == SessionConfiguration.SESSION_HIGH_SPEED
        // Public Camera2 API: exposes the exact sizes/ranges supported by the
        // constrained high-speed session (no hidden metadata keys needed).
        val hsSizes = if (isHighSpeed) {
            runCatching { map?.highSpeedVideoSizes?.toList() }.getOrNull()
        } else null
        val hsFpsRanges = if (isHighSpeed) {
            runCatching { map?.highSpeedVideoFpsRanges?.toList() }.getOrNull()
        } else null
        if (isHighSpeed) {
            log("DIRECT-REC HS sizes: " + (hsSizes?.joinToString(",") { "${it.width}x${it.height}" } ?: "unavailable"))
            log("DIRECT-REC HS fps ranges: " + (hsFpsRanges?.joinToString(",") { "[${it.lower},${it.upper}]" } ?: "unavailable"))
            log("DIRECT-REC HIGH-SPEED session requested, target fps=$wantFps")
        } else if (wantFps >= 60 && fpsRanges.none { it.lower == 60 && it.upper == 60 }) {
            log("DIRECT-REC NOTE: no exact [60,60] AE range for id=$cid (ranges=$fpsRanges); vendor recordingMax/MinFps keys will be relied on")
        }
        val sizePool = if (isHighSpeed && !hsSizes.isNullOrEmpty()) hsSizes else distinct
        val chosen = sizePool.filter { it.height > 0 && it.width <= maxW && kotlin.math.abs(it.width.toDouble() / it.height - 16.0 / 9.0) < 0.02 }
            .maxByOrNull { it.width * it.height }
            ?: sizePool.filter { it.width <= maxW }.maxByOrNull { it.width * it.height }
            ?: sizePool.maxByOrNull { it.width * it.height }
            ?: throw IllegalStateException("no recorder sizes for $cid")
        val hsFpsForChosen = if (isHighSpeed) {
            runCatching { map?.getHighSpeedVideoFpsRangesFor(chosen)?.toList() }.getOrNull()
        } else null
        val hsRangesForSize = hsFpsForChosen?.takeIf { it.isNotEmpty() } ?: hsFpsRanges
        if (isHighSpeed) {
            log("DIRECT-REC HS ranges for ${chosen.width}x${chosen.height}: " +
                (hsRangesForSize?.joinToString(",") { "[${it.lower},${it.upper}]" } ?: "none"))
        }
        val chosenFps = if (isHighSpeed) {
            // Prefer the exact target rate. A broad range like [30,120] lets the
            // HAL stay at 30 fps indoors, which is not high-speed video.
            val exact = hsRangesForSize?.firstOrNull { it.lower == wantFps && it.upper == wantFps }
            val narrowest = hsRangesForSize
                ?.filter { it.lower <= wantFps && wantFps <= it.upper }
                ?.minByOrNull { it.upper - it.lower }
            val hs = exact ?: narrowest ?: Range(wantFps, wantFps)
            log("DIRECT-REC HIGH-SPEED AE range [${hs.lower},${hs.upper}] (exact=${exact != null})")
            hs
        } else if (cfg.forceAe60 && wantFps >= 60) {
            log("DIRECT-REC NOTE: FORCING AE range [60,60] even though not in characteristics")
            Range(60, 60)
        } else {
            fpsRanges.firstOrNull { it.lower == wantFps && it.upper == wantFps }
                ?: fpsRanges.filter { it.upper <= wantFps }.maxByOrNull { it.upper }
                ?: Range(30, 30)
        }
        log("DIRECT-REC chosen size=${chosen.width}x${chosen.height} fpsRange=[${chosenFps.lower},${chosenFps.upper}] wantFps=$wantFps highSpeed=$isHighSpeed")

        val outDir = File(context.getExternalFilesDir(null), "Movies/CameraPRO_C2").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val suffix = buildString {
            if (cfg.fullSamsungSession) append("_FULL")
            if (cfg.fullMask != null) append("_FM${cfg.fullMask}")
            if (cfg.sessionType != 0) append("_ST${cfg.sessionType}")
            if (cfg.clientHint != null) append("_CH${cfg.clientHint}")
            if (cfg.operationVerification != null) append("_OV${cfg.operationVerification}")
            if (cfg.videoMode != null) append("_VM${cfg.videoMode}")
            if (cfg.videoVdisMode != null) append("_VD${cfg.videoVdisMode}")
        }
        val outFile = File(outDir, "C2_${cid}_${cfg.vendorMode}_${cfg.placement}${suffix}_$stamp.mp4")
        var galleryUri: Uri? = null
        var galleryPfd: ParcelFileDescriptor? = null
        var galleryPending = false
        var outputSizeBytes = -1L
        val recorder: MediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
        val thread = HandlerThread("direct-rec")
        thread.start()
        val handler = Handler(thread.looper)
        val exec = Executor { r: Runnable -> handler.post(r) }
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var recorderStarted = false
        var previewReader: ImageReader? = null
        val previewFrames = AtomicInteger(0)
        try {
            // Open the camera BEFORE preparing MediaRecorder. Empirically (2026-12-12)
            // openCamera(52) right after recorder.prepare() is rejected by cameraserver
            // ("Access has been restricted" / CAMERA_DISABLED), while opening first works.
            var cam: CameraDevice? = null
            var lastOpenError: String? = null
            for (attempt in 1..15) {
                val openLatch = CountDownLatch(1)
                var openError: String? = null
                try {
                    cameraManager.openCamera(cid, object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) { device = camera; openLatch.countDown() }
                        override fun onDisconnected(camera: CameraDevice) { camera.close(); openLatch.countDown() }
                        override fun onError(camera: CameraDevice, error: Int) { openError = "error=$error"; camera.close(); openLatch.countDown() }
                    }, handler)
                } catch (e: Exception) {
                    lastOpenError = "exception ${e.javaClass.simpleName}: ${e.message}"
                    log("DIRECT-REC open attempt $attempt exception $lastOpenError")
                    Thread.sleep(800)
                    continue
                }
                if (!openLatch.await(5, TimeUnit.SECONDS)) {
                    lastOpenError = "timeout"
                    log("DIRECT-REC open attempt $attempt TIMEOUT")
                    Thread.sleep(800)
                    continue
                }
                if (device != null) { cam = device; break }
                lastOpenError = openError
                log("DIRECT-REC open attempt $attempt failed $openError, retrying")
                Thread.sleep(800)
            }
            if (cam == null) throw IllegalStateException("open failed after retries $lastOpenError")
            log("DIRECT-REC camera opened")
            if (torchOn) engageDirectTorch(cid)
            recorder.setOnErrorListener { _, what, extra ->
                log("DIRECT-REC recorder ERROR what=$what extra=$extra")
            }
            recorder.setOnInfoListener { _, what, extra ->
                log("DIRECT-REC recorder INFO what=$what extra=$extra")
            }

            var outputToGallery = false
            if (cfg.saveToGallery && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, outFile.name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/CameraPRO")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    val pfd = uri?.let { context.contentResolver.openFileDescriptor(it, "rw") }
                    if (uri != null && pfd != null) {
                        galleryUri = uri
                        galleryPfd = pfd
                        galleryPending = true
                        outputToGallery = true
                        log("DIRECT-REC output -> MediaStore Movies/CameraPRO/${outFile.name} uri=$uri")
                    } else {
                        if (uri != null) context.contentResolver.delete(uri, null, null)
                        log("DIRECT-REC MediaStore open failed; falling back to app file")
                    }
                } catch (e: Exception) {
                    log("DIRECT-REC MediaStore setup failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            if (!outputToGallery) {
                log("DIRECT-REC output -> app file ${outFile.absolutePath}")
            }
            val vendor60 = cfg.vendorMode == VendorMode.SW_VIDEO_MAXFPS60 ||
                cfg.vendorMode == VendorMode.REC_FPS60_ONLY
            val recorderFps = if (isHighSpeed || vendor60) wantFps else chosenFps.upper
            val bitrate = when {
                chosen.width >= 3840 -> 48_000_000
                chosen.width >= 1920 && recorderFps >= 120 -> 40_000_000
                chosen.width >= 1920 -> 20_000_000
                else -> 8_000_000
            }
            fun configureRecorder(encoder: Int) {
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                val pfd = galleryPfd
                if (outputToGallery && pfd != null) {
                    recorder.setOutputFile(pfd.fileDescriptor)
                } else {
                    recorder.setOutputFile(outFile.absolutePath)
                }
                recorder.setVideoEncodingBitRate(bitrate)
                recorder.setVideoFrameRate(recorderFps)
                recorder.setVideoSize(chosen.width, chosen.height)
                recorder.setVideoEncoder(encoder)
                recorder.setOrientationHint(orientationHint)
            }
            // 1080p120 usually exceeds the H.264 encoder's level; Samsung's own
            // slow-motion modes use HEVC. Fall back to H.264 if HEVC prepare fails.
            var activeEncoder = if (isHighSpeed || cfg.forceHevc) MediaRecorder.VideoEncoder.HEVC
                else MediaRecorder.VideoEncoder.H264
            configureRecorder(activeEncoder)
            try {
                recorder.prepare()
            } catch (e: Exception) {
                log("DIRECT-REC prepare failed encoder=$activeEncoder: ${e.javaClass.simpleName}: ${e.message}")
                runCatching { recorder.reset() }
                recorder.setOnErrorListener { _, what, extra ->
                    log("DIRECT-REC recorder ERROR what=$what extra=$extra")
                }
                recorder.setOnInfoListener { _, what, extra ->
                    log("DIRECT-REC recorder INFO what=$what extra=$extra")
                }
                activeEncoder = MediaRecorder.VideoEncoder.H264
                configureRecorder(activeEncoder)
                recorder.prepare()
                log("DIRECT-REC prepare retry with H264 succeeded")
            }
            val recSurface = recorder.surface
            val encoderLabel = if (activeEncoder == MediaRecorder.VideoEncoder.HEVC) "HEVC" else "H264"
            log("DIRECT-REC recorder prepared fps=$recorderFps bitrate=$bitrate orientation=$orientationHint gallery=$outputToGallery encoder=$encoderLabel")

            var sessionParamRequest: CaptureRequest? = null
            val hasOptionalKeys = cfg.clientHint != null || cfg.operationVerification != null ||
                cfg.videoMode != null || cfg.videoVdisMode != null
            val useSessionKeys = (cfg.placement == DirectPlacement.SESSION_ONLY ||
                cfg.placement == DirectPlacement.BOTH) &&
                (cfg.vendorMode != VendorMode.OFF || cfg.fullSamsungSession || hasOptionalKeys)
            if (useSessionKeys) {
                val sp = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                applyDirectVendorKeys(sp, cfg.vendorMode)
                if (cfg.fullSamsungSession) applySamsungVideoSessionKeys(sp, cfg.vendorMode, wantFps, cfg.fullMask)
                cfg.clientHint?.let { sp.set(KEY_CAMERA_CLIENT_HINT, it) }
                cfg.operationVerification?.let { sp.set(KEY_OPERATION_VERIFICATION, it) }
                cfg.videoMode?.let { sp.set(KEY_VIDEO_MODE_UNIHAL, it) }
                cfg.videoVdisMode?.let { sp.set(KEY_VIDEO_VDIS_MODE, it) }
                sessionParamRequest = sp.build()
                log("DIRECT-REC session keys placed (placement=${cfg.placement} full=${cfg.fullSamsungSession} mask=${cfg.fullMask} hint=${cfg.clientHint} ov=${cfg.operationVerification} vm=${cfg.videoMode} vd=${cfg.videoVdisMode})")
            } else {
                log("DIRECT-REC no session keys (placement=${cfg.placement} full=${cfg.fullSamsungSession})")
            }
            if (cfg.usePreviewStream && isHighSpeed) {
                log("DIRECT-REC preview stream skipped: constrained high-speed session")
            } else if (cfg.usePreviewStream) {
                // Samsung Camera always runs a preview stream next to the record
                // stream; the vendor VDIS pipeline may require it (stall hypothesis).
                val pr = ImageReader.newInstance(1920, 1080, ImageFormat.YUV_420_888, 4)
                pr.setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage()
                    if (img != null) {
                        img.close()
                        previewFrames.incrementAndGet()
                    }
                }, handler)
                previewReader = pr
                log("DIRECT-REC preview stream added 1920x1080 YUV ImageReader")
            }
            val sessLatch = CountDownLatch(1)
            var sessFailed = false
            val recOutConfig = OutputConfiguration(recSurface)
            if (cfg.streamUseCaseRecord && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // STREAM_USE_CASE_VIDEO_RECORD (value 1; constant not exposed in SDK stub javap)
                recOutConfig.setStreamUseCase(1L)
                log("DIRECT-REC record streamUseCase=VIDEO_RECORD")
            }
            val outputConfigs = mutableListOf(recOutConfig)
            previewReader?.let { outputConfigs.add(OutputConfiguration(it.surface)) }
            val config = SessionConfiguration(cfg.sessionType, outputConfigs, exec, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session = s; sessLatch.countDown() }
                override fun onConfigureFailed(s: CameraCaptureSession) { sessFailed = true; sessLatch.countDown() }
            })
            if (sessionParamRequest != null) config.setSessionParameters(sessionParamRequest)
            cam.createCaptureSession(config)
            if (!sessLatch.await(6, TimeUnit.SECONDS) || sessFailed || session == null) {
                throw IllegalStateException("session configure failed=$sessFailed")
            }
            log("DIRECT-REC session configured")

            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosenFps)
            val useRepeatingKeys = cfg.placement == DirectPlacement.REPEATING_ONLY ||
                cfg.placement == DirectPlacement.BOTH
            if (cfg.vendorMode == VendorMode.OFF) {
                req.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            } else if (useRepeatingKeys) {
                applyDirectVendorKeys(req, cfg.vendorMode)
            }
            if (effectiveOptical != null) {
                req.set(KEY_OPTICAL_STAB_OP_MODE, effectiveOptical)
            }
            if (torchOn && flashCameraId() == cid) {
                req.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                log("DIRECT-REC FLASH_MODE_TORCH on recording camera $cid")
            }
            log("DIRECT-REC repeating keys placed=$useRepeatingKeys optical=$effectiveOptical")
            req.addTarget(recSurface)
            previewReader?.let { req.addTarget(it.surface) }
            val captureFrames = AtomicInteger(0)
            val captureErrs = AtomicInteger(0)
            val stopping = java.util.concurrent.atomic.AtomicBoolean(false)
            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession, r: CaptureRequest,
                    result: android.hardware.camera2.TotalCaptureResult
                ) {
                    captureFrames.incrementAndGet()
                }

                override fun onCaptureFailed(
                    s: CameraCaptureSession, r: CaptureRequest,
                    failure: android.hardware.camera2.CaptureFailure
                ) {
                    captureErrs.incrementAndGet()
                    // One FAILED seq=0 routinely arrives while tearing down a healthy
                    // session; do not alarm on it after we requested stop.
                    if (stopping.get()) return
                    log("DIRECT-REC capture FAILED seq=${failure.sequenceId} reason=${failure.reason} frame=${failure.frameNumber}")
                }
            }
            if (isHighSpeed) {
                val hs = session as? CameraConstrainedHighSpeedCaptureSession
                    ?: throw IllegalStateException("session is not CameraConstrainedHighSpeedCaptureSession")
                // The HAL validates the AE range when the high-speed burst is built.
                // Try the advertised ranges that contain the target fps, then the exact
                // target, then broader fallbacks instead of failing on the first guess.
                val candidates = mutableListOf<Range<Int>>()
                hsRangesForSize?.firstOrNull { it.lower == wantFps && it.upper == wantFps }
                    ?.let { candidates.add(it) }
                candidates.add(Range(wantFps, wantFps))
                hsRangesForSize
                    ?.filter { it.lower <= wantFps && wantFps <= it.upper }
                    ?.sortedBy { it.upper - it.lower }
                    ?.forEach { candidates.add(it) }
                hsRangesForSize?.filter { it.upper >= wantFps }?.forEach { candidates.add(it) }
                // Common constrained-high-speed ranges on Exynos/Snapdragon S21.
                candidates.add(Range(60, 120))
                candidates.add(Range(30, 120))
                candidates.add(Range(60, 60))
                candidates.add(Range(30, 60))
                val distinctCandidates = candidates.distinct()
                var requestList: List<CaptureRequest>? = null
                var acceptedRange: Range<Int>? = null
                var lastRangeError: Exception? = null
                for (range in distinctCandidates) {
                    req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                    try {
                        requestList = hs.createHighSpeedRequestList(req.build())
                        acceptedRange = range
                        break
                    } catch (e: Exception) {
                        lastRangeError = e
                        log("DIRECT-REC HS range [${range.lower},${range.upper}] rejected: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                val list = requestList
                    ?: throw IllegalStateException("no valid HS AE range (${lastRangeError?.message})")
                log("DIRECT-REC HIGH-SPEED request list size=${list.size} AE=[${acceptedRange?.lower},${acceptedRange?.upper}]")
                // Constrained high-speed sessions only accept a burst list; the
                // single-request setRepeatingRequest() throws UnsupportedOperationException.
                hs.setRepeatingBurst(list, captureCallback, handler)
            } else {
                session?.setRepeatingRequest(req.build(), captureCallback, handler)
            }
            recorder.start()
            recorderStarted = true
            isRecording = true
            log("DIRECT-REC recording started, will stop in ${cfg.durationSec}s")
            val startedAt = System.currentTimeMillis()
            val stopAt = startedAt + cfg.durationSec * 1000L
            while (System.currentTimeMillis() < stopAt) {
                Thread.sleep(200)
                if (directCancelRequested) {
                    log("DIRECT-REC cancel requested, stopping early")
                    break
                }
                if (captureFrames.get() == 0 && System.currentTimeMillis() - startedAt >= 2500) {
                    log("DIRECT-REC STALL: 0 completed frames after 2.5s, aborting early")
                    break
                }
            }
            log("DIRECT-REC frames before stop: captureCompleted=${captureFrames.get()} captureFailed=${captureErrs.get()} previewFrames=${previewFrames.get()}")
            stopping.set(true)
            runCatching { session?.stopRepeating() }
            Thread.sleep(150)
            var stopOk = false
            try {
                recorder.stop()
                stopOk = true
                log("DIRECT-REC recorder stopped")
            } catch (e: Exception) {
                log("DIRECT-REC recorder.stop EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
            }
            recorderStarted = false
            runCatching { galleryPfd?.close() }
            galleryPfd = null
            val finalUri = galleryUri
            if (stopOk && finalUri != null) {
                val finalized = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        context.contentResolver.update(
                            finalUri,
                            ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                            null, null
                        ) > 0
                    } else false
                }.getOrElse {
                    log("DIRECT-REC MediaStore finalize failed: ${it.message}")
                    false
                }
                if (finalized) {
                    galleryPending = false
                    outputSizeBytes = runCatching {
                        context.contentResolver.openFileDescriptor(finalUri, "r")?.use { it.statSize }
                    }.getOrNull() ?: -1L
                    log("DIRECT-REC MediaStore finalized uri=$finalUri size=$outputSizeBytes")
                } else {
                    log("DIRECT-REC MediaStore item not finalized; will delete pending entry")
                }
            } else if (stopOk) {
                outputSizeBytes = if (outFile.exists()) outFile.length() else -1L
            }
            if (stopOk) {
                try {
                    val mmr = MediaMetadataRetriever()
                    if (finalUri != null) mmr.setDataSource(context, finalUri)
                    else mmr.setDataSource(outFile.absolutePath)
                    log(
                        "DIRECT-REC MEDIA ${mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)}x" +
                            "${mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)} " +
                            "captureFps=${mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)} " +
                            "durationMs=${mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)}"
                    )
                    mmr.release()
                } catch (e: Exception) {
                    log("DIRECT-REC media read failed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            log("DIRECT-REC FAIL stage: ${e.javaClass.simpleName}: ${e.message}")
            if (recorderStarted) { try { recorder.stop() } catch (_: Exception) { } }
        } finally {
            isRecording = false
            try { galleryPfd?.close() } catch (_: Exception) { }
            galleryPfd = null
            if (galleryPending) {
                galleryUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                log("DIRECT-REC pending MediaStore item deleted after failure")
                galleryPending = false
                galleryUri = null
            }
            disengageDirectTorch()
            directActiveCameraId = null
            try { session?.close() } catch (_: Exception) { }
            try { device?.close() } catch (_: Exception) { }
            try { previewReader?.close() } catch (_: Exception) { }
            try { recorder.release() } catch (_: Exception) { }
            Thread.sleep(300)
            thread.quitSafely()
            val result = if (galleryUri != null) {
                "uri=$galleryUri size=$outputSizeBytes"
            } else {
                "file=${outFile.absolutePath} exists=${outFile.exists()} size=${if (outFile.exists()) outFile.length() else -1}"
            }
            log("DIRECT-REC result $result")
        }
    }

    private fun pickDefaultQualityFps(desc: CamDesc?) {
        if (desc == null) return
        // Prefer UHD if actually supported, else best available -> maximized by default.
        val pref = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
        quality = pref.firstOrNull { it in desc.qualities } ?: Quality.FHD
        val best60 = desc.fpsRanges.any { it.first == 60 && it.second == 60 }
        fps = if (best60) 60 else 30
    }

    private fun buildDescs(): List<CamDesc> {
        val prov = provider ?: return emptyList()
        return prov.availableCameraInfos.map { info ->
            val c2 = Camera2CameraInfo.from(info)
            val id = c2.cameraId
            val ch = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val focal = ch?.firstOrNull() ?: -1f
            val facing = c2.getCameraCharacteristic(CameraCharacteristics.LENS_FACING) ?: -1
            val flash = c2.getCameraCharacteristic(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            // Samsung logical physical ids vendor key: byte array of ascii ids separated by 0x00.
            var physIds: List<String> = emptyList()
            try {
                val key = CameraCharacteristics.Key<ByteArray>("android.logicalMultiCamera.physicalIds", ByteArray::class.java)
                val raw = c2.getCameraCharacteristic(key)
                if (raw != null) {
                    physIds = String(raw, Charsets.UTF_8).split('\u0000').map { it.trim() }.filter { it.isNotEmpty() }
                }
            } catch (_: Exception) { }
            // 16:9 sizes (SurfaceTexture output) for diagnostics
            var sizes: List<Size> = emptyList()
            try {
                val map = c2.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val all = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty()
                sizes = all.filter { s -> s.height > 0 && kotlin.math.abs(s.width.toDouble() / s.height - 16.0 / 9.0) < 0.02 }
                    .distinctBy { it.width to it.height }
                    .sortedByDescending { it.width * it.height }
                    .take(14)
            } catch (_: Exception) { }
            val videoCaps = runCatching { Recorder.getVideoCapabilities(info) }.getOrNull()
            val previewCaps = runCatching { Preview.getPreviewCapabilities(info) }.getOrNull()
            val qualities = videoCaps?.getSupportedQualities(DynamicRange.SDR)?.toSet().orEmpty()
            // Quality.toString renders like "FHD" etc in recent CameraX; keep stable name mapping.
            val qNames = qualities.map { qualityLabel(it) }
            val fpsRanges = info.supportedFrameRateRanges.map { it.lower to it.upper }
            val stabModes: List<Int> = try {
                val m = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                m?.toList() ?: emptyList()
            } catch (_: Exception) { emptyList() }
            CamDesc(
                id = id,
                facing = facing,
                focalMm = focal,
                flash = flash,
                physicalIds = physIds,
                sixteenNineSizes = sizes,
                qualities = qualities,
                qualityNames = qNames,
                fpsRanges = fpsRanges,
                videoStabSupported = videoCaps?.isStabilizationSupported == true,
                previewStabSupported = previewCaps?.isStabilizationSupported == true,
                videoStabModes = stabModes
            )
        }
    }

    fun qualityLabel(q: Quality): String = when (q) {
        Quality.UHD -> "UHD(4K)"
        Quality.FHD -> "FHD(1080p)"
        Quality.HD -> "HD(720p)"
        Quality.SD -> "SD(480p)"
        else -> q.toString()
    }

    private fun flashCameraId(): String? {
        // Cross-cam LED lives on the primary flash camera (Samsung: usually "0").
        return descs.firstOrNull { it.id == "0" && it.flash }?.id
            ?: descs.firstOrNull { it.facing == CameraCharacteristics.LENS_FACING_BACK && it.flash }?.id
    }

    private fun logicalBackId(): String? =
        descs.firstOrNull { it.facing == CameraCharacteristics.LENS_FACING_BACK && it.isLogical && it.flash }?.id
            ?: descs.firstOrNull { it.facing == CameraCharacteristics.LENS_FACING_BACK && it.flash }?.id

    private fun resolveTarget(): Pair<CameraSelector, Float> {
        fun sel(id: String?) = if (id != null) CameraSelector.Builder().addCameraFilter { infos ->
            infos.filter { runCatching { Camera2CameraInfo.from(it).cameraId == id }.getOrDefault(false) }
        }.build() else CameraSelector.DEFAULT_BACK_CAMERA

        return when (selectorMode) {
            SelectorMode.PHYSICAL -> sel(physicalId) to 1.0f
            SelectorMode.LOGICAL_1X -> sel(logicalBackId()) to 1.0f
            SelectorMode.LOGICAL_UW -> {
                // On this device ID 0 is the physical main camera only (minZoom=1.0);
                // the true ultrawide is the separate physical back camera with the
                // smallest focal length (ID 2, 2.2mm). The Samsung logical devices
                // that bundle UW (HAL ids 20/23) are not visible to normal apps.
                val uwId = descs.filter { it.facing == CameraCharacteristics.LENS_FACING_BACK }
                    .minByOrNull { it.focalMm }?.id
                sel(uwId) to 1.0f
            }
            SelectorMode.LOGICAL_3X -> sel(logicalBackId()) to 3.0f
        }
    }

    private var bindRetryCount = 0

    fun bindCurrent() {
        val prov = provider ?: run { log("bind skipped: provider not ready"); return }
        if (isRecording) { log("bind deferred: recording"); return }
        val useVendor = superSteadyAttempt && !vendorDisabledAfterFailure
        var ok = tryBind(useVendor)
        if (!ok && useVendor) {
            log("Bind with vendor SuperSteady keys FAILED -> retry without vendor keys")
            vendorDisabledAfterFailure = true
            ok = tryBind(false)
        }
        if (ok) {
            bindRetryCount = 0
        } else if (bindRetryCount < 8) {
            bindRetryCount++
            log("bind retry #$bindRetryCount in 500ms (camera may be momentarily unavailable)")
            mainHandler.postDelayed({ bindCurrent() }, 500)
        } else {
            log("bind giving up after $bindRetryCount retries")
            bindRetryCount = 0
        }
    }

    private fun tryBind(useVendor: Boolean): Boolean {
        val prov = provider ?: return false
        val (selector, desiredZoom) = resolveTarget()
        val desc = descs.firstOrNull { it.id == physicalId } // for capability reporting (physical mode)
        val targetDesc = when (selectorMode) {
            SelectorMode.PHYSICAL -> desc
            else -> descs.firstOrNull { it.id == logicalBackId() }
        }
        val videoStabSupported = targetDesc?.videoStabSupported == true
        val previewStabSupported = targetDesc?.previewStabSupported == true
        boundStabVideoApplied = stabilizationEnabled && videoStabSupported
        boundStabPreviewApplied = stabilizationEnabled && previewStabSupported

        try {
            val previewBuilder = Preview.Builder()
            if (boundStabPreviewApplied) previewBuilder.setPreviewStabilizationEnabled(true)
            if (useVendor) applyVendorKeysPreview(previewBuilder)
            val preview = previewBuilder.build().apply { setSurfaceProvider(previewView.surfaceProvider) }

            val ordered = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
            val qList = (listOf(quality) + ordered).distinct()
            val qualitySelector = QualitySelector.fromOrderedList(
                qList,
                FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
            )
            val recorder = Recorder.Builder().setQualitySelector(qualitySelector).build()

            @Suppress("DEPRECATION")
            val analysis = if (logFrameTimestamps) {
                ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .setTargetResolution(android.util.Size(640, 480))
                    .build().apply {
                        setAnalyzer(executor) { image ->
                            if (collectingFrames) {
                                synchronized(frameTimestamps) {
                                    frameTimestamps.add(image.imageInfo.timestamp)
                                    frameRotations.add(image.imageInfo.rotationDegrees)
                                }
                            }
                            image.close()
                        }
                    }
            } else null

            val videoBuilder = VideoCapture.Builder(recorder)
            // FPS: exact range if present else closest (never silently claim an unsupported fps)
            val chosenRange = chooseFpsRange(targetDesc, fps)
            if (chosenRange != null) videoBuilder.setTargetFrameRate(chosenRange)
            if (boundStabVideoApplied) videoBuilder.setVideoStabilizationEnabled(true)
            if (useVendor) applyVendorKeysVideo(videoBuilder)

            val video = videoBuilder.build()

            prov.unbindAll()
            val useCases = listOfNotNull(preview, video, analysis).toTypedArray()
            val cam = prov.bindToLifecycle(lifecycleOwner, selector, *useCases)
            boundCamera = cam
            videoCapture = video
            boundCameraId = runCatching { Camera2CameraInfo.from(cam.cameraInfo).cameraId }.getOrDefault("-")
            // Zoom (logical modes)
            val zs = cam.cameraInfo.zoomState.value
            val minZ = zs?.minZoomRatio ?: 1.0f
            val maxZ = zs?.maxZoomRatio ?: 1.0f
            val z = desiredZoom.coerceIn(minZ, maxZ)
            if (kotlin.math.abs(z - 1.0f) > 0.01f || minZ < 0.99f) {
                runCatching { cam.cameraControl.setZoomRatio(z) }
            }
            log("BOUND id=$boundCameraId mode=$selectorMode phys=${physicalId} zoomReq=$desiredZoom minZ=$minZ maxZ=$maxZ")
            log("  qualityReq=${qualityLabel(quality)} fpsReq=$fps range=${chosenRange} stabReq=$stabilizationEnabled stabAppliedV=$boundStabVideoApplied stabAppliedP=$boundStabPreviewApplied vendorAttempt=$useVendor")
            log("  desc: ${targetDesc?.label() ?: "n/a"}")
            log("  sizes16x9: " + (targetDesc?.sixteenNineSizes?.take(8)?.joinToString(",") { "${it.width}x${it.height}" } ?: "-"))
            if (torchOn) applyTorch(source = "rebind")
            return true
        } catch (e: Exception) {
            log("BIND FAILED (vendor=$useVendor): ${e.javaClass.simpleName}: ${e.message}")
            e.stackTraceToString().lineSequence().take(4).forEach { log("   $it") }
            return false
        }
    }

    private fun chooseFpsRange(desc: CamDesc?, want: Int): Range<Int>? {
        val ranges = desc?.fpsRanges ?: return null
        if (ranges.isEmpty()) return null
        ranges.firstOrNull { it.first == want && it.second == want }?.let { return Range(it.first, it.second) }
        ranges.firstOrNull { it.second == want }?.let { return Range(it.first, it.second) }
        val best = ranges.filter { it.second <= want }.maxByOrNull { it.second }
            ?: ranges.minByOrNull { kotlin.math.abs(it.second - want) }
        return best?.let { Range(it.first, it.second) }
    }

    private fun applyVendorKeysPreview(builder: Preview.Builder) {
        runCatching {
            val ext = Camera2Interop.Extender(builder)
            applyVendorMode(ext)
            log("vendor keys queued on PREVIEW mode=$vendorMode")
        }.onFailure { log("vendor PREVIEW options failed: ${it.message}") }
    }

    private fun applyVendorKeysVideo(builder: VideoCapture.Builder<Recorder>) {
        runCatching {
            val ext = Camera2Interop.Extender(builder)
            applyVendorMode(ext)
            log("vendor keys queued on VIDEO mode=$vendorMode")
        }.onFailure { log("vendor VIDEO options failed: ${it.message}") }
    }

    private fun applyVendorMode(ext: Camera2Interop.Extender<*>) {
        when (vendorMode) {
            VendorMode.OFF -> {}
            VendorMode.SW_VIDEO -> ext.setCaptureRequestOption(KEY_SW_STAB, 1.toByte())
            VendorMode.SUPER -> ext.setCaptureRequestOption(KEY_SW_SUPER_STEADY, true)
            VendorMode.BOTH -> {
                ext.setCaptureRequestOption(KEY_SW_STAB, 1.toByte())
                ext.setCaptureRequestOption(KEY_SW_SUPER_STEADY, true)
            }
            VendorMode.SW_VIDEO_MAXFPS60 -> {
                ext.setCaptureRequestOption(KEY_SW_STAB, 1.toByte())
                ext.setCaptureRequestOption(KEY_REC_MAX_FPS, 60)
                ext.setCaptureRequestOption(KEY_REC_MIN_FPS, 60)
                ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(60, 60))
            }
            VendorMode.REC_FPS60_ONLY -> {
                ext.setCaptureRequestOption(KEY_REC_MAX_FPS, 60)
                ext.setCaptureRequestOption(KEY_REC_MIN_FPS, 60)
                ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(60, 60))
            }
        }
    }

    // ---------- Torch ----------
    fun setTorch(on: Boolean) {
        torchOn = on
        if (directProbing) {
            val cid = directActiveCameraId
            if (on && cid != null) engageDirectTorch(cid) else disengageDirectTorch()
            return
        }
        applyTorch(source = "user")
    }

    private fun isUltrawideBound(): Boolean {
        val desc = descs.firstOrNull { it.id == boundCameraId }
        val logicalUw = selectorMode == SelectorMode.LOGICAL_UW
        val physicalUw = desc != null && desc.facing == CameraCharacteristics.LENS_FACING_BACK && desc.focalMm in 0.1f..3.2f
        return logicalUw || physicalUw
    }

    private fun applyTorch(source: String) {
        val cam = boundCamera ?: return
        if (!torchOn) {
            runCatching { cam.cameraControl.enableTorch(false) }
            flashCameraId()?.let { runCatching { cameraManager.setTorchMode(it, false) } }
            log("TORCH off ($source)")
            return
        }
        if (torchCrossCam && isUltrawideBound()) {
            val flashId = flashCameraId()
            if (flashId != null && flashId != boundCameraId) {
                val ok = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        cameraManager.setTorchMode(flashId, true)
                    } else {
                        cameraManager.setTorchMode(flashId, true)
                    }
                    true
                }.getOrElse { e ->
                    log("TORCH X-CAM FAILED id=$flashId ($source): ${e.javaClass.simpleName}: ${e.message}")
                    false
                }
                if (ok) log("TORCH X-CAM engaged flash ID $flashId while streaming ID $boundCameraId ($source) [T3]")
                return
            }
        }
        runCatching { cam.cameraControl.enableTorch(true) }
            .onSuccess { log("TORCH on via CameraX bound ID $boundCameraId ($source)") }
            .onFailure { log("TORCH failed: ${it.message}") }
    }

    private fun reinforceTorchAfterRecordStart() {
        if (!torchOn) return
        mainHandler.postDelayed({
            if (!isRecording) return@postDelayed
            log("TORCH reinforce after RECORD start (160ms)")
            applyTorch(source = "record-start")
        }, 160)
    }

    // ---------- Recording ----------
    fun startRecording() {
        if (directProbing) { log("record skipped: direct probe active"); return }
        val vc = videoCapture ?: run { log("record skipped: no VideoCapture"); return }
        if (isRecording) return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = "VID_$stamp"
        lastBaseName = base
        synchronized(frameTimestamps) { frameTimestamps.clear(); frameRotations.clear() }
        collectingFrames = true
        gyroLogger.startRecording()
        if (gpsEnabled) gpsTracker.markRecordingStart()

        val outputOptions = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
            .setContentValues(
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "$base.mp4")
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/CameraPRO")
                }
            )
            .build()

        var pending = vc.output.prepareRecording(context, outputOptions)
        val hasAudioPerm = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (hasAudioPerm) pending = pending.withAudioEnabled()
        @Suppress("MissingPermission")
        val holder = arrayOfNulls<Recording>(1)
        val startedRecording = try {
            pending.start(executor) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        isRecording = true
                        log("RECORD START -> Movies/CameraPRO/$base.mp4 (bound=$boundCameraId reqQ=${qualityLabel(quality)} fps=$fps vendor=$superSteadyAttempt)")
                        runCatching {
                            Camera2CameraControl.from(boundCamera!!.cameraControl)
                        }
                        reinforceTorchAfterRecordStart()
                    }
                    is VideoRecordEvent.Finalize -> {
                        isRecording = false
                        val uri = event.outputResults.outputUri
                        if (event.hasError()) {
                            log("RECORD FINALIZE ERROR=${event.error}")
                        } else {
                            log("RECORD SAVED uri=$uri")
                            logActualMedia(uri.toString())
                        }
                        collectingFrames = false
                        gyroLogger.stopRecording()
                        gyroLogger.writeCsvFiles(base)
                        writeFramesCsv(base)
                        if (gpsEnabled) {
                            val samples = gpsTracker.finishRecording()
                            gpsTracker.writeGpx(base, samples)
                        }
                        // Finalize is the only safe point to release the Recording;
                        // close() before this can abort the MP4 finalization.
                        val finished = holder[0]
                        runCatching { finished?.close() }
                        if (recording === finished) recording = null
                    }
                    is VideoRecordEvent.Status -> {
                        // no-op (progress logging would flood UI)
                    }
                    else -> {}
                }
            }
        } catch (e: Exception) {
            isRecording = false
            collectingFrames = false
            gyroLogger.stopRecording()
            log("RECORD start failed: ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        holder[0] = startedRecording
        recording = startedRecording
        log("record requested...")
    }

    private fun writeFramesCsv(base: String) {
        val (ts, rots) = synchronized(frameTimestamps) {
            frameTimestamps.toList() to frameRotations.toList()
        }
        if (ts.isEmpty()) {
            log("FRAMES csv skipped: no timestamps collected")
            return
        }
        try {
            val sb = StringBuilder()
            sb.append("# CameraPRO frame sensor timestamps\n")
            sb.append("frame_index,sensor_timestamp_ns,rotation_degrees\n")
            for (i in ts.indices) {
                sb.append(i).append(',').append(ts[i]).append(',').append(rots.getOrElse(i) { 0 }).append('\n')
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${base}_frames.csv")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/CameraPRO")
            }
            val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
            if (uri == null) { log("FRAMES csv insert null uri"); return }
            context.contentResolver.openOutputStream(uri)?.use { it.write(sb.toString().toByteArray(Charsets.UTF_8)) }
            val dts = ts.zipWithNext { a, b -> (b - a) / 1e6 }
            val avgMs = if (dts.isNotEmpty()) dts.average() else 0.0
            log("FRAMES saved: ${base}_frames.csv (${ts.size} frames, avg ${(1000.0 / avgMs).toInt()} fps)")
        } catch (e: Exception) {
            log("FRAMES csv failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun logActualMedia(uriString: String) {
        try {
            val retriever = MediaMetadataRetriever()
            val uri = android.net.Uri.parse(uriString)
            retriever.setDataSource(context, uri)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            val fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            log("ACTUAL MEDIA: ${w}x${h} rot=$rot captureFps=$fps durationMs=$dur")
            retriever.release()
        } catch (e: Exception) {
            log("actual media read failed: ${e.message}")
        }
    }

    fun stopRecording() {
        if (directProbing) {
            log("DIRECT-REC stop requested")
            directCancelRequested = true
            return
        }
        val rec = recording ?: return
        log("RECORD stop requested")
        runCatching { rec.stop() }.onFailure {
            log("RECORD stop failed: ${it.javaClass.simpleName}: ${it.message}")
            runCatching { rec.close() }
            recording = null
            isRecording = false
        }
        // Do not close() or null the recording here: CameraX still has to deliver
        // VideoRecordEvent.Finalize, and closing early can truncate the MP4.
    }

    fun shutdown() {
        directCancelRequested = true
        runCatching { cameraManager.unregisterTorchCallback(torchCallback) }
        stopRecording()
    }

    // ---------- Lens probe: pure Camera2 opening of logical ID 0 ----------
    // Reads CaptureResult focal length + Samsung runningPhysicalId vendor result
    // at zoom 1.0 and 3.0 to prove which physical sensor is active.
    @SuppressLint("MissingPermission")
    fun runLensProbe() {
        if (isRecording) { log("LENS PROBE skipped: recording"); return }
        provider?.unbindAll()
        boundCamera = null
        log("LENS PROBE start (Camera2 direct open of logical id 0, unbound CameraX)")
        val thread = android.os.HandlerThread("LensProbe").apply { start() }
        val handler = android.os.Handler(thread.looper)
        val logic = object {
            var step = 0
            var logged = false
            val ids = listOf("20", "21", "52", "50", "23", "56", "58")
            fun openForId(camId: String) {
                logged = false
                try {
                    cameraManager.openCamera(camId, object : android.hardware.camera2.CameraDevice.StateCallback() {
                        override fun onOpened(device: android.hardware.camera2.CameraDevice) {
                            val tex = android.graphics.SurfaceTexture(0).apply { setDefaultBufferSize(640, 480) }
                            val surface = android.view.Surface(tex)
                            val cb = object : android.hardware.camera2.CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: android.hardware.camera2.CameraCaptureSession) {
                                    val req = device.createCaptureRequest(android.hardware.camera2.CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(surface)
                                    }.build()
                                    session.setRepeatingRequest(req, object : android.hardware.camera2.CameraCaptureSession.CaptureCallback() {
                                        override fun onCaptureCompleted(
                                            s: android.hardware.camera2.CameraCaptureSession,
                                            r: android.hardware.camera2.CaptureRequest,
                                            result: android.hardware.camera2.TotalCaptureResult
                                        ) {
                                            if (logged) return
                                            logged = true
                                            val focal = result.get(android.hardware.camera2.CaptureResult.LENS_FOCAL_LENGTH)
                                            val runKey = android.hardware.camera2.CaptureResult.Key<String>(
                                                "samsung.android.control.runningPhysicalId", String::class.java
                                            )
                                            val running = runCatching { result.get(runKey) }.getOrNull()
                                            val zoomRes = runCatching { result.get(android.hardware.camera2.CaptureResult.CONTROL_ZOOM_RATIO) }.getOrNull()
                                            mainHandler.post {
                                                log("LENS PROBE id=$camId focalResult=$focal runningPhysicalId=$running zoomResult=$zoomRes")
                                            }
                                        }
                                    }, handler)
                                    handler.postDelayed({
                                        runCatching { session.stopRepeating() }
                                        runCatching { session.close() }
                                        runCatching { device.close() }
                                        runCatching { surface.release() }
                                        step++
                                        if (step < ids.size) {
                                            mainHandler.post { log("LENS PROBE next: id ${ids[step]}") }
                                            openForId(ids[step])
                                        } else {
                                            thread.quitSafely()
                                            mainHandler.post {
                                                log("LENS PROBE done, rebinding CameraX")
                                                bindCurrent()
                                            }
                                        }
                                    }, 1800)
                                }
                                override fun onConfigureFailed(session: android.hardware.camera2.CameraCaptureSession) {
                                    mainHandler.post { log("LENS PROBE session configure FAILED id=$camId") }
                                    runCatching { device.close() }
                                    step++
                                    if (step < ids.size) openForId(ids[step]) else { thread.quitSafely(); mainHandler.post { bindCurrent() } }
                                }
                            }
                            val config = android.hardware.camera2.params.SessionConfiguration(
                                android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                                listOf(android.hardware.camera2.params.OutputConfiguration(surface)),
                                { r -> handler.post(r) },
                                cb
                            )
                            device.createCaptureSession(config)
                        }
                        override fun onDisconnected(device: android.hardware.camera2.CameraDevice) {
                            device.close()
                            mainHandler.post { log("LENS PROBE disconnected id=$camId") }
                        }
                        override fun onError(device: android.hardware.camera2.CameraDevice, error: Int) {
                            device.close()
                            mainHandler.post { log("LENS PROBE error=$error id=$camId") }
                            step++
                            if (step < ids.size) openForId(ids[step]) else { thread.quitSafely(); mainHandler.post { bindCurrent() } }
                        }
                    }, handler)
                } catch (e: Exception) {
                    mainHandler.post { log("LENS PROBE open id=$camId failed: ${e.javaClass.simpleName}: ${e.message}") }
                    step++
                    if (step < ids.size) openForId(ids[step]) else { thread.quitSafely(); mainHandler.post { bindCurrent() } }
                }
            }
        }
        handler.postDelayed({ logic.openForId(logic.ids[0]) }, 800)
    }
}
