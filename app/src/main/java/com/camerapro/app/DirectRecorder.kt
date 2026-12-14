package com.camerapro.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class DirectState { CLOSED, OPENING, PREVIEW, RECORDING, FINALIZING, ERROR }

data class DirectStatus(
    val state: DirectState,
    val message: String = "",
    val uri: Uri? = null,
    val startedAtMs: Long = 0L
)

/** One record setup. Sizes are targets; actual size is picked from the HAL map. */
data class DirectRecipe(
    val label: String,
    val cameraId: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val vendorMode: VendorMode = VendorMode.OFF,
    val fullSamsungSession: Boolean = false,
    val forceHevc: Boolean = false,
    val forceAe60: Boolean = false,
    val highSpeed: Boolean = false,
    val withAudio: Boolean = true,
    /** 4K60 HAL mode drops to 30fps when a preview stream shares the session. */
    val suspendPreview: Boolean = false
) {
    override fun toString(): String =
        "recipe=$label cam=$cameraId ${width}x${height}@$fps vendor=$vendorMode full=$fullSamsungSession hs=$highSpeed hevc=$forceHevc ae60=$forceAe60"
}

/**
 * Long-lived direct Camera2 recorder with a real preview surface.
 *
 * The probe in CameraProController is intentionally one-shot; this class keeps
 * the camera open, shows preview, and configures the recording session only for
 * the duration of a clip. Samsung's own video pipeline always runs preview next
 * to recording, and the vendor VDIS path is suspected to need it.
 */
class DirectRecorder(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onStatus: (DirectStatus) -> Unit
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())
    private val controlThread = HandlerThread("DirectCtl").apply { start() }
    private val control = Handler(controlThread.looper)
    private val callbackThread = HandlerThread("DirectCb").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)
    private val callbackExecutor = Executor { callbackHandler.post(it) }

    private var camera: CameraDevice? = null
    private var previewSession: CameraCaptureSession? = null
    private var recordSession: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    private var previewSurface: Surface? = null
    private var currentRecipe: DirectRecipe? = null
    private var previewSize = Size(1920, 1080)
    private var recording = false
    private var opening = false
    private var shuttingDown = false
    private var generation = 0

    private var pendingUri: Uri? = null
    private var pendingPfd: ParcelFileDescriptor? = null
    private var pendingFilePath: String? = null
    private var pendingFileName: String? = null
    private var outputSizeBytes = -1L

    private var framesOk = AtomicInteger(0)
    private var framesErr = AtomicInteger(0)
    private var torchOn = false

    @Volatile private var previewSensorOrientation = 90

    companion object {
        private val KEY_SW_SUPER_STEADY =
            CaptureRequest.Key<Boolean>("samsung.android.control.swSuperVideoStabilization", Boolean::class.java)
        private val KEY_SW_STAB =
            CaptureRequest.Key<Byte>("samsung.android.control.swVideoStabilization", Byte::class.java)
        private val KEY_REC_MAX_FPS =
            CaptureRequest.Key<Int>("samsung.android.control.recordingMaxFps", Int::class.java)
        private val KEY_REC_MIN_FPS =
            CaptureRequest.Key<Int>("samsung.android.control.recordingMinFps", Int::class.java)
        private val KEY_SHOOTING_MODE =
            CaptureRequest.Key<Int>("samsung.android.control.shootingMode", Int::class.java)
        private val KEY_CAMERA_CLIENT =
            CaptureRequest.Key<Int>("samsung.android.control.cameraClient", Int::class.java)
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
    }

    val isRecording: Boolean get() = recording
    val sensorOrientation: Int get() = previewSensorOrientation

    // ---------------------------------------------------------------- public API

    fun open(recipe: DirectRecipe) {
        control.post { openInternal(recipe) }
    }

    fun setPreviewSurface(surface: Surface?) {
        control.post {
            val previous = previewSurface
            previewSurface = surface
            if (previous !== surface) {
                runCatching { previous?.release() }
            }
            if (surface == null) {
                log("PREVIEW surface lost")
                if (recording) {
                    log("PREVIEW lost while recording -> finalize current clip")
                    stopInternal(userRequested = false)
                }
                closePreviewSession()
            } else {
                log("PREVIEW surface ready")
                if (!recording && !opening) configurePreviewSession()
            }
        }
    }

    fun startRecording() {
        control.post { startInternal() }
    }

    fun stopRecording() {
        control.post { stopInternal(userRequested = true) }
    }

    fun setTorch(on: Boolean) {
        control.post { setTorchInternal(on) }
    }

    /** Close camera/session but keep worker threads for a later open(). */
    fun close() {
        control.post {
            shuttingDown = true
            if (recording) stopInternal(userRequested = false)
            closeSessionAndCamera()
            shuttingDown = false
            currentRecipe = null
            publish(DirectState.CLOSED, "closed")
        }
    }

    /** Release everything for good. */
    fun shutdown() {
        control.post {
            shuttingDown = true
            if (recording) stopInternal(userRequested = false)
            closeSessionAndCamera()
            controlThread.quitSafely()
            callbackThread.quitSafely()
        }
    }

    // ------------------------------------------------------------- open / preview

    private fun openInternal(recipe: DirectRecipe) {
        if (opening) {
            log("OPEN ignored, already opening")
            return
        }
        opening = true
        try {
            if (recording) stopInternal(userRequested = false)
            closeSessionAndCamera()
            currentRecipe = recipe
            publish(DirectState.OPENING, "opening camera ${recipe.cameraId}")
            log("OPEN $recipe")
            val ch = manager.getCameraCharacteristics(recipe.cameraId)
            previewSensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            previewSize = pickPreviewSize(ch)
            log("OPEN sensorOrientation=$previewSensorOrientation preview=${previewSize.width}x${previewSize.height}")

            val device = openCameraWithRetry(recipe.cameraId) ?: run {
                publish(DirectState.ERROR, "cannot open camera ${recipe.cameraId}")
                return
            }
            camera = device
            if (torchOn) setTorchInternal(true)
            if (previewSurface != null) {
                configurePreviewSession()
            } else {
                publish(DirectState.PREVIEW, "camera ready, waiting for preview surface")
            }
        } catch (e: Exception) {
            log("OPEN FAILED ${e.javaClass.simpleName}: ${e.message}")
            publish(DirectState.ERROR, "open failed: ${e.message}")
            closeSessionAndCamera()
        } finally {
            opening = false
        }
    }

    private fun openCameraWithRetry(cameraId: String): CameraDevice? {
        var lastError: String? = null
        for (attempt in 1..12) {
            val latch = CountDownLatch(1)
            var opened: CameraDevice? = null
            var error: String? = null
            try {
                @Suppress("MissingPermission")
                manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        opened = camera
                        latch.countDown()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        error = "disconnected"
                        latch.countDown()
                        this@DirectRecorder.control.post { onCameraLost(camera) }
                    }

                    override fun onError(camera: CameraDevice, e: Int) {
                        camera.close()
                        error = "error=$e"
                        latch.countDown()
                        this@DirectRecorder.control.post { onCameraLost(camera) }
                    }
                }, callbackHandler)
            } catch (e: Exception) {
                lastError = "exception ${e.javaClass.simpleName}: ${e.message}"
                log("OPEN attempt $attempt $lastError")
                Thread.sleep(700)
                continue
            }
            if (!latch.await(5, TimeUnit.SECONDS)) {
                lastError = "timeout"
            } else {
                val dev = opened
                if (dev != null) {
                    log("OPEN camera $cameraId ready (attempt $attempt)")
                    return dev
                }
                lastError = error
            }
            log("OPEN attempt $attempt failed: $lastError")
            Thread.sleep(700)
        }
        log("OPEN giving up: $lastError")
        return null
    }

    private fun onCameraLost(cam: CameraDevice) {
        if (camera !== cam) return
        generation++
        camera = null
        closePreviewSession()
        closeRecordSession()
        runCatching { recorder?.release() }
        recorder = null
        recording = false
        cleanupPending(delete = true)
        log("CAMERA lost id=${cam.id}")
        publish(DirectState.ERROR, "camera lost")
        val recipe = currentRecipe
        if (!shuttingDown && recipe != null && previewSurface != null) {
            control.postDelayed({
                if (!shuttingDown && camera == null && !opening) openInternal(recipe)
            }, 1200)
        }
    }

    private fun pickPreviewSize(ch: CameraCharacteristics): Size {
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty()
        return sizes.filter { it.width <= 1920 && it.height <= 1080 && is16x9(it) }
            .maxByOrNull { it.width * it.height }
            ?: Size(1920, 1080)
    }

    private fun configurePreviewSession(retries: Int = 0) {
        val cam = camera ?: return
        val surface = previewSurface?.takeIf { it.isValid } ?: return
        closePreviewSession()
        val gen = generation
        log("PREVIEW configure ${previewSize.width}x${previewSize.height}" +
            if (retries > 0) " retry=$retries" else "")
        try {
            cam.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    try {
                        if (gen != generation || recording || camera !== cam) {
                            log("PREVIEW stale callback, closing session")
                            runCatching { session.close() }
                            return
                        }
                        previewSession = session
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        req.addTarget(surface)
                        req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, previewFpsRange(cam.id))
                        req.set(
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                        )
                        session.setRepeatingRequest(req.build(), null, callbackHandler)
                        log("PREVIEW session ready")
                        publish(DirectState.PREVIEW, "preview ${cam.id}")
                    } catch (e: Exception) {
                        log("PREVIEW onConfigured failed: ${e.javaClass.simpleName}: ${e.message}")
                        runCatching { session.close() }
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    try {
                        if (gen != generation) return
                        log("PREVIEW configure FAILED id=${cam.id} attempt=${retries + 1}")
                        if (retries < 2 && !recording && previewSurface != null && camera === cam) {
                            control.postDelayed({
                                if (gen == generation && !recording && camera === cam) {
                                    configurePreviewSession(retries + 1)
                                }
                            }, 900)
                        } else {
                            publish(DirectState.ERROR, "preview configure failed")
                        }
                    } catch (_: Exception) { }
                }
            }, callbackHandler)
        } catch (e: Exception) {
            log("PREVIEW configure exception ${e.javaClass.simpleName}: ${e.message}")
            publish(DirectState.ERROR, "preview exception: ${e.message}")
        }
    }

    private fun previewFpsRange(cameraId: String): Range<Int> {
        return runCatching {
            val ch = manager.getCameraCharacteristics(cameraId)
            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
            ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
                ?: ranges.filter { it.upper == 30 }.minByOrNull { it.upper - it.lower }
                ?: ranges.firstOrNull()
                ?: Range(30, 30)
        }.getOrDefault(Range(30, 30))
    }

    private fun closePreviewSession() {
        runCatching { previewSession?.stopRepeating() }
        runCatching { previewSession?.close() }
        previewSession = null
    }

    // ---------------------------------------------------------------- recording

    private fun startInternal() {
        if (recording) {
            log("REC start ignored: already recording")
            return
        }
        val recipe = currentRecipe ?: run {
            publish(DirectState.ERROR, "no recipe")
            return
        }
        var cam = camera ?: run {
            publish(DirectState.ERROR, "camera not open")
            return
        }
        val ch = try {
            manager.getCameraCharacteristics(recipe.cameraId)
        } catch (e: Exception) {
            publish(DirectState.ERROR, "characteristics: ${e.message}")
            return
        }
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val size = chooseRecordSize(map, recipe)
        if (size == null) {
            publish(DirectState.ERROR, "no record size for ${recipe.width}x${recipe.height}")
            return
        }
        val fpsRange = chooseFpsRange(ch, map, size, recipe)
        log("REC start $recipe -> ${size.width}x${size.height} range=${fpsRange.lower}-${fpsRange.upper}")

        framesOk = AtomicInteger(0)
        framesErr = AtomicInteger(0)
        outputSizeBytes = -1L

        // Preview repeating must stop before MediaRecorder claims its surface.
        closePreviewSession()
        if (recipe.suspendPreview) {
            // HAL keeps the 30fps sensor mode chosen for the preview pipeline.
            // Reopen the device so a fresh 60fps recording session can select its
            // own mode (probe path always opens the camera right before recording).
            log("REC reopening camera for fps mode")
            generation++
            runCatching { cam.close() }
            camera = null
            Thread.sleep(350)
            val dev = openCameraWithRetry(recipe.cameraId) ?: run {
                publish(DirectState.ERROR, "reopen failed for fps mode")
                if (previewSurface != null) configurePreviewSession()
                return
            }
            camera = dev
            cam = dev
        }
        val rec = try {
            prepareRecorder(recipe, size, fpsRange)
        } catch (e: Exception) {
            log("REC prepare FAILED ${e.javaClass.simpleName}: ${e.message}")
            cleanupPending(delete = true)
            publish(DirectState.ERROR, "prepare failed: ${e.message}")
            if (previewSurface != null) configurePreviewSession()
            return
        }
        recorder = rec
        val recSurface = rec.surface
        val pvSurface = previewSurface?.takeIf { it.isValid }
        val pvTarget = pvSurface?.takeUnless { recipe.suspendPreview }
        if (pvSurface != null && pvTarget == null) {
            log("REC preview target omitted for ${recipe.label} (fps mode)")
        }

        val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
        val useCases = ch.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)?.toSet().orEmpty()
        val videoRecordUseCase = 3L // CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD
        val canMarkVideoRecord = caps.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE
        ) && useCases.contains(videoRecordUseCase)
        log("REC stream use cases supported=$canMarkVideoRecord available=$useCases")

        val outputs = mutableListOf(android.hardware.camera2.params.OutputConfiguration(recSurface))
        if (pvTarget != null) {
            val pvConfig = android.hardware.camera2.params.OutputConfiguration(pvTarget)
            if (recipe.fps >= 60 && canMarkVideoRecord) {
                pvConfig.setStreamUseCase(videoRecordUseCase)
                log("REC preview stream use case VIDEO_RECORD")
            }
            outputs.add(pvConfig)
        }
        val sessionParams = buildSessionParams(cam, recipe, fpsRange)
        val latch = CountDownLatch(1)
        var configured = false
        var recordSessionRef: CameraCaptureSession? = null
        val sessionType = if (recipe.highSpeed) {
            android.hardware.camera2.params.SessionConfiguration.SESSION_HIGH_SPEED
        } else {
            android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR
        }
        try {
            val config = android.hardware.camera2.params.SessionConfiguration(
                sessionType,
                outputs,
                callbackExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        recordSessionRef = session
                        configured = true
                        latch.countDown()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        log("REC session configure FAILED")
                        latch.countDown()
                    }
                }
            )
            if (sessionParams != null) config.setSessionParameters(sessionParams)
            cam.createCaptureSession(config)
            if (!latch.await(8, TimeUnit.SECONDS) || !configured) {
                throw IllegalStateException("session configure timeout/failed")
            }
            val session = recordSessionRef ?: throw IllegalStateException("no session")
            recordSession = session

            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            req.addTarget(recSurface)
            if (pvTarget != null) req.addTarget(pvTarget)
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            if (recipe.fps >= 60 && !recipe.highSpeed) {
                // Probe path puts recording fps keys in BOTH session and repeating
                // request; session-only leaves the 4K60 HAL mode at 30fps.
                req.set(KEY_REC_MAX_FPS, 60)
                req.set(KEY_REC_MIN_FPS, recipe.fps)
                log("REC repeating fps keys 60-${recipe.fps}")
            }
            if (recipe.vendorMode == VendorMode.OFF) {
                req.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                )
            }
            req.set(KEY_OPTICAL_STAB_OP_MODE, 1)
            if (torchOn) req.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)

            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession,
                    r: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    framesOk.incrementAndGet()
                }

                override fun onCaptureFailed(
                    s: CameraCaptureSession,
                    r: CaptureRequest,
                    failure: android.hardware.camera2.CaptureFailure
                ) {
                    framesErr.incrementAndGet()
                }
            }

            if (recipe.highSpeed) {
                val hs = session as? CameraConstrainedHighSpeedCaptureSession
                    ?: throw IllegalStateException("not a high-speed session")
                val candidates = mutableListOf<Range<Int>>()
                candidates.add(fpsRange)
                candidates.add(Range(recipe.fps, recipe.fps))
                candidates.add(Range(60, recipe.fps))
                candidates.add(Range(30, recipe.fps))
                var list: List<CaptureRequest>? = null
                var accepted: Range<Int>? = null
                for (range in candidates.distinct()) {
                    req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                    try {
                        list = hs.createHighSpeedRequestList(req.build())
                        accepted = range
                        break
                    } catch (e: Exception) {
                        log("REC HS range ${range.lower}-${range.upper} rejected: ${e.message}")
                    }
                }
                val requests = list ?: throw IllegalStateException("no valid HS range")
                log("REC HS burst=${requests.size} range=${accepted?.lower}-${accepted?.upper}")
                hs.setRepeatingBurst(requests, captureCallback, callbackHandler)
            } else {
                session.setRepeatingRequest(req.build(), captureCallback, callbackHandler)
            }

            rec.start()
            recording = true
            val startedMs = System.currentTimeMillis()
            publish(DirectState.RECORDING, "recording ${size.width}x${size.height}@${recipe.fps}", startedAtMs = startedMs)
            log("REC started ${pendingUri ?: pendingFilePath}")
        } catch (e: Exception) {
            log("REC start FAILED ${e.javaClass.simpleName}: ${e.message}")
            runCatching { recSurface.release() }
            runCatching { rec.release() }
            recorder = null
            closeRecordSession()
            cleanupPending(delete = true)
            publish(DirectState.ERROR, "record start failed: ${e.message}")
            if (previewSurface != null) configurePreviewSession()
        }
    }

    private fun prepareRecorder(recipe: DirectRecipe, size: Size, fpsRange: Range<Int>): MediaRecorder {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeLabel = recipe.label.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_')
        val name = "CPRO_${recipe.cameraId}_${safeLabel}_$stamp.mp4"
        pendingFileName = name
        pendingFilePath = null
        pendingUri = null
        pendingPfd = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/CameraPRO")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                val pfd = uri?.let { context.contentResolver.openFileDescriptor(it, "rw") }
                if (uri != null && pfd != null) {
                    pendingUri = uri
                    pendingPfd = pfd
                    log("REC output MediaStore $name uri=$uri")
                } else if (uri != null) {
                    context.contentResolver.delete(uri, null, null)
                }
            }.onFailure { log("REC MediaStore setup failed: ${it.message}") }
        }
        if (pendingUri == null) {
            val dir = File(context.getExternalFilesDir(null), "Movies/CameraPRO_C2").apply { mkdirs() }
            val file = File(dir, name)
            pendingFilePath = file.absolutePath
            log("REC output file ${file.absolutePath}")
        }

        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
        rec.setOnErrorListener { _, what, extra -> log("REC error what=$what extra=$extra") }
        rec.setOnInfoListener { _, what, extra -> log("REC info what=$what extra=$extra") }
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        val audioPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val audio = recipe.withAudio && audioPerm
        if (audio) rec.setAudioSource(MediaRecorder.AudioSource.MIC)
        // setOutputFormat MUST come before any set*Encoder call.
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        val pfd = pendingPfd
        val path = pendingFilePath
        if (pfd != null) rec.setOutputFile(pfd.fileDescriptor) else rec.setOutputFile(path)
        if (audio) {
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioChannels(2)
            rec.setAudioSamplingRate(48_000)
            rec.setAudioEncodingBitRate(192_000)
        }
        val bitrate = when {
            size.width >= 3840 -> 48_000_000
            size.width >= 1920 && recipe.fps >= 120 -> 40_000_000
            size.width >= 1920 && recipe.fps >= 60 -> 30_000_000
            size.width >= 1920 -> 20_000_000
            else -> 8_000_000
        }
        rec.setVideoEncodingBitRate(bitrate)
        rec.setVideoFrameRate(recipe.fps)
        rec.setVideoSize(size.width, size.height)
        val encoder = if (recipe.forceHevc || recipe.highSpeed) {
            MediaRecorder.VideoEncoder.HEVC
        } else {
            MediaRecorder.VideoEncoder.H264
        }
        rec.setVideoEncoder(encoder)
        rec.setOrientationHint(orientationHint(recipe.cameraId))
        try {
            rec.prepare()
        } catch (e: Exception) {
            log("REC prepare encoder=$encoder failed: ${e.message}, retry H264")
            rec.reset()
            rec.setOnErrorListener { _, what, extra -> log("REC error what=$what extra=$extra") }
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            if (audio) rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (pfd != null) rec.setOutputFile(pfd.fileDescriptor) else rec.setOutputFile(path)
            if (audio) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioChannels(2)
                rec.setAudioSamplingRate(48_000)
                rec.setAudioEncodingBitRate(192_000)
            }
            rec.setVideoEncodingBitRate(bitrate)
            rec.setVideoFrameRate(recipe.fps)
            rec.setVideoSize(size.width, size.height)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setOrientationHint(orientationHint(recipe.cameraId))
            rec.prepare()
        }
        log("REC prepared encoder=${if (recipe.forceHevc || recipe.highSpeed) "HEVC" else "H264"} " +
            "size=${size.width}x${size.height} fps=${recipe.fps} bitrate=$bitrate audio=$audio " +
            "orientation=${orientationHint(recipe.cameraId)} range=${fpsRange.lower}-${fpsRange.upper}")
        return rec
    }

    private fun stopInternal(userRequested: Boolean) {
        if (!recording) {
            log("REC stop ignored: not recording")
            return
        }
        log("REC stopping (user=$userRequested) framesOk=${framesOk.get()} framesErr=${framesErr.get()}")
        runCatching { recordSession?.stopRepeating() }
        Thread.sleep(120)
        var stopOk = false
        val rec = recorder
        try {
            rec?.stop()
            stopOk = true
            log("REC recorder stopped")
        } catch (e: Exception) {
            log("REC stop EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
        }
        recording = false
        runCatching { rec?.reset() }
        runCatching { rec?.release() }
        recorder = null
        closeRecordSession()

        if (stopOk) {
            finalizePending()
        } else {
            cleanupPending(delete = true)
            publish(DirectState.ERROR, "recording failed (no frames?)")
        }

        if (previewSurface != null && !shuttingDown) {
            configurePreviewSession()
        } else if (stopOk) {
            publish(DirectState.PREVIEW, "saved")
        }
    }

    private fun closeRecordSession() {
        runCatching { recordSession?.close() }
        recordSession = null
    }

    // --------------------------------------------------------------- session keys

    private fun buildSessionParams(
        cam: CameraDevice,
        recipe: DirectRecipe,
        fpsRange: Range<Int>
    ): CaptureRequest? {
        val useVendor = recipe.vendorMode != VendorMode.OFF
        if (!useVendor && !recipe.fullSamsungSession) return null
        val sp = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        if (useVendor) {
            when (recipe.vendorMode) {
                VendorMode.SW_VIDEO, VendorMode.SW_VIDEO_MAXFPS60 ->
                    sp.set(KEY_SW_STAB, 1.toByte())
                VendorMode.SUPER ->
                    sp.set(KEY_SW_SUPER_STEADY, true)
                VendorMode.BOTH -> {
                    sp.set(KEY_SW_STAB, 1.toByte())
                    sp.set(KEY_SW_SUPER_STEADY, true)
                }
                else -> {}
            }
            if (recipe.vendorMode == VendorMode.REC_FPS60_ONLY) {
                sp.set(KEY_REC_MAX_FPS, 60)
                sp.set(KEY_REC_MIN_FPS, 60)
            }
        }
        if (recipe.fullSamsungSession) {
            sp.set(KEY_SHOOTING_MODE, 3)
            sp.set(KEY_CAMERA_CLIENT, 0)
            sp.set(KEY_RECORDING_DR_MODE, 0)
            sp.set(KEY_SSM_SHOT_MODE, 0)
            sp.set(KEY_RECORDING_EXTRA_MODE, 0)
            sp.set(KEY_FAST_CAPTURE_OPTION, 0)
            sp.set(KEY_SPECIAL_IMAGE_QUALITY_POLICY, 0L)
            if (recipe.fps >= 60) {
                sp.set(KEY_REC_MAX_FPS, 60)
                sp.set(KEY_REC_MIN_FPS, 60)
            } else {
                sp.set(KEY_REC_MAX_FPS, 60)
                sp.set(KEY_REC_MIN_FPS, 30)
            }
        }
        log("REC session params vendor=${recipe.vendorMode} full=${recipe.fullSamsungSession} " +
            "ae=${fpsRange.lower}-${fpsRange.upper}")
        return sp.build()
    }

    // ------------------------------------------------------------------ utilities

    private fun chooseRecordSize(
        map: android.hardware.camera2.params.StreamConfigurationMap?,
        recipe: DirectRecipe
    ): Size? {
        map ?: return null
        val pool = if (recipe.highSpeed) {
            runCatching { map.highSpeedVideoSizes?.toList() }.getOrNull()
        } else {
            map.getOutputSizes(MediaRecorder::class.java)?.toList()
        }.orEmpty()
        if (pool.isEmpty()) return null
        pool.firstOrNull { it.width == recipe.width && it.height == recipe.height }?.let { return it }
        return pool.filter { is16x9(it) && it.width <= recipe.width }
            .maxByOrNull { it.width * it.height }
            ?: pool.filter { it.width <= recipe.width }.maxByOrNull { it.width * it.height }
            ?: pool.maxByOrNull { it.width * it.height }
    }

    private fun chooseFpsRange(
        ch: CameraCharacteristics,
        map: android.hardware.camera2.params.StreamConfigurationMap?,
        size: Size,
        recipe: DirectRecipe
    ): Range<Int> {
        val ranges = if (recipe.highSpeed) {
            runCatching { map?.getHighSpeedVideoFpsRangesFor(size)?.toList() }.getOrNull()
                ?: runCatching { map?.highSpeedVideoFpsRanges?.toList() }.getOrNull().orEmpty()
        } else {
            ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        }
        ranges.firstOrNull { it.lower == recipe.fps && it.upper == recipe.fps }?.let { return it }
        if (recipe.forceAe60 && recipe.fps >= 60) return Range(60, 60)
        ranges.filter { it.lower == recipe.fps || it.upper == recipe.fps }
            .minByOrNull { it.upper - it.lower }
            ?.let { return it }
        ranges.filter { it.upper <= recipe.fps }.maxByOrNull { it.upper }?.let { return it }
        return Range(30, 30)
    }

    private fun is16x9(size: Size): Boolean =
        size.height > 0 && kotlin.math.abs(size.width.toDouble() / size.height - 16.0 / 9.0) < 0.02

    private fun orientationHint(cameraId: String): Int {
        val ch = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
        val sensor = ch?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val facing = ch?.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        val display = displayRotationDegrees()
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensor + display) % 360
        } else {
            (sensor - display + 360) % 360
        }
    }

    private fun displayRotationDegrees(): Int {
        // Application context has no display association; context.display throws.
        val rotation = runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        }.getOrDefault(Surface.ROTATION_0)
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun setTorchInternal(on: Boolean) {
        torchOn = on
        val flashId = flashCameraId()
        if (flashId == null) {
            log("TORCH no flash camera")
            return
        }
        runCatching { manager.setTorchMode(flashId, on) }
            .onSuccess { log("TORCH id=$flashId on=$on") }
            .onFailure { log("TORCH id=$flashId on=$on FAILED: ${it.message}") }
    }

    private fun flashCameraId(): String? {
        return runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull()
    }

    private fun finalizePending() {
        val uri = pendingUri
        val pfd = pendingPfd
        pendingPfd = null
        runCatching { pfd?.close() }
        if (uri != null) {
            val ok = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null,
                        null
                    ) > 0
                } else false
            }.getOrDefault(false)
            if (ok) {
                outputSizeBytes = runCatching {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
                }.getOrNull() ?: -1L
                log("REC saved uri=$uri size=$outputSizeBytes")
                logMediaMetadata(uri, null)
                publish(DirectState.PREVIEW, "saved ${pendingFileName ?: ""}", uri = uri)
            } else {
                log("REC finalize MediaStore failed, deleting pending")
                runCatching { context.contentResolver.delete(uri, null, null) }
                publish(DirectState.ERROR, "finalize failed")
            }
            pendingUri = null
        } else {
            val path = pendingFilePath
            if (path != null) {
                outputSizeBytes = File(path).length()
                log("REC saved file=$path size=$outputSizeBytes")
                logMediaMetadata(null, path)
                publish(DirectState.PREVIEW, "saved ${pendingFileName ?: ""}")
            }
        }
        pendingFilePath = null
        pendingFileName = null
    }

    private fun cleanupPending(delete: Boolean) {
        runCatching { pendingPfd?.close() }
        pendingPfd = null
        val uri = pendingUri
        if (delete && uri != null) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            log("REC pending MediaStore deleted")
        }
        pendingUri = null
        pendingFilePath?.let { path ->
            if (delete) runCatching { File(path).delete() }
        }
        pendingFilePath = null
        pendingFileName = null
    }

    private fun logMediaMetadata(uri: Uri?, path: String?) {
        try {
            val mmr = MediaMetadataRetriever()
            if (uri != null) mmr.setDataSource(context, uri) else mmr.setDataSource(path)
            log(
                "REC MEDIA ${mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)}x" +
                    "${mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)} " +
                    "rot=${mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)} " +
                    "captureFps=${mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)} " +
                    "durationMs=${mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)}"
            )
            mmr.release()
        } catch (e: Exception) {
            log("REC media read failed: ${e.message}")
        }
    }

    private fun closeSessionAndCamera() {
        generation++
        closePreviewSession()
        closeRecordSession()
        runCatching { camera?.close() }
        camera = null
        runCatching { recorder?.release() }
        recorder = null
    }

    private fun publish(state: DirectState, message: String, uri: Uri? = null, startedAtMs: Long = 0L) {
        main.post { onStatus(DirectStatus(state, message, uri, startedAtMs)) }
    }
}
