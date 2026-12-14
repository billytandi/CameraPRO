package com.camerapro.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay

class DirectActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { DirectScreen() }
    }
}

private data class LensOption(
    val label: String,
    val cameraId: String,
    val recipes: List<DirectRecipe>
)

private fun lensOptions(): List<LensOption> {
    fun standard(id: String, label: String, include4k: Boolean): List<DirectRecipe> =
        buildList {
            if (include4k) add(DirectRecipe("4K30", id, 3840, 2160, 30))
            add(DirectRecipe("1080p30", id, 1920, 1080, 30))
            add(
                DirectRecipe(
                    "1080p30 STEADY", id, 1920, 1080, 30,
                    vendorMode = VendorMode.BOTH,
                    fullSamsungSession = true
                )
            )
        }
    return listOf(
        LensOption("0.5x UW", "2", standard("2", "UW", include4k = false)),
        LensOption(
            "1x MAIN", "56",
            standard("56", "MAIN", include4k = true) + listOf(
                DirectRecipe(
                    "4K60 EXP", "56", 3840, 2160, 60,
                    vendorMode = VendorMode.REC_FPS60_ONLY,
                    fullSamsungSession = true,
                    forceHevc = true,
                    forceAe60 = true,
                    suspendPreview = true
                ),
                DirectRecipe(
                    "120fps", "56", 1920, 1080, 120,
                    forceHevc = true,
                    highSpeed = true
                )
            )
        ),
        LensOption("TELE 5.9", "52", standard("52", "TELE", include4k = true))
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DirectScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val lenses = remember { lensOptions() }
    var lensIndex by remember { mutableIntStateOf(1) }
    var recipeIndex by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf(DirectStatus(DirectState.CLOSED, "init")) }
    var torchOn by remember { mutableStateOf(false) }
    var resumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    val logs = remember { mutableStateListOf<String>() }

    fun addLog(line: String) {
        android.util.Log.i("CameraPRO", line)
        mainHandler.post {
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            logs.add("[$t] $line")
            if (logs.size > 400) logs.removeAt(0)
        }
    }

    fun permissionOk(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    var cameraGranted by remember { mutableStateOf(permissionOk(Manifest.permission.CAMERA)) }
    val audioGranted = remember { mutableStateOf(permissionOk(Manifest.permission.RECORD_AUDIO)) }
    var permissionsAsked by remember { mutableStateOf(false) }

    val recorder = remember {
        DirectRecorder(
            context = context.applicationContext,
            log = { addLog(it) },
            onStatus = { status = it }
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        cameraGranted = result[Manifest.permission.CAMERA] == true || permissionOk(Manifest.permission.CAMERA)
        audioGranted.value = result[Manifest.permission.RECORD_AUDIO] == true ||
            permissionOk(Manifest.permission.RECORD_AUDIO)
        addLog("permissions: $result")
    }

    LaunchedEffect(Unit) {
        if (!cameraGranted || !audioGranted.value) {
            permissionsAsked = true
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> resumed = true
                Lifecycle.Event.ON_STOP -> resumed = false
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val lens = lenses[lensIndex]
    val recipe = lens.recipes[recipeIndex.coerceIn(0, lens.recipes.lastIndex)]

    LaunchedEffect(resumed, cameraGranted, lens.cameraId, recipeIndex) {
        if (resumed && cameraGranted) {
            addLog("ACTIVITY open $recipe")
            recorder.open(recipe)
        } else if (!resumed) {
            recorder.close()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            recorder.setPreviewSurface(null)
            recorder.shutdown()
        }
    }

    val textureView = remember {
        CameraTextureView(context).apply {
            previewBufferWidth = 1920
            previewBufferHeight = 1080
            surfaceOrientation = 90
        }
    }
    DisposableEffect(textureView) {
        textureView.onSurfaceChanged = { surface ->
            addLog(if (surface == null) "PREVIEW texture destroyed" else "PREVIEW texture available")
            recorder.setPreviewSurface(surface)
        }
        onDispose {
            textureView.onSurfaceChanged = null
            recorder.setPreviewSurface(null)
        }
    }

    var elapsedMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(status.state, status.startedAtMs) {
        if (status.state == DirectState.RECORDING) {
            while (true) {
                elapsedMs = System.currentTimeMillis() - status.startedAtMs
                delay(200)
            }
        } else {
            elapsedMs = 0L
        }
    }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(Color.Black)
                ) {
                    AndroidView(
                        factory = { textureView },
                        modifier = Modifier.fillMaxSize(),
                        update = { view ->
                            view.surfaceOrientation = 90
                            view.updatePreviewTransform()
                        }
                    )
                    Column(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(12.dp)
                    ) {
                        Text(
                            "CameraPRO direct · ${lens.label} · ${recipe.label}",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            statusText(status),
                            color = when (status.state) {
                                DirectState.ERROR -> Color(0xFFFF6B6B)
                                DirectState.RECORDING -> Color(0xFFFF5252)
                                else -> Color(0xFFB0BEC5)
                            },
                            fontSize = 12.sp
                        )
                    }
                    Row(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = {
                                torchOn = !torchOn
                                recorder.setTorch(torchOn)
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(if (torchOn) "TORCH ON" else "TORCH", fontSize = 11.sp)
                        }
                    }
                    if (status.state == DirectState.RECORDING) {
                        Text(
                            formatElapsed(elapsedMs),
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(16.dp)
                        )
                    }
                }

                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF101418))
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        lenses.forEachIndexed { index, option ->
                            FilterChip(
                                selected = index == lensIndex,
                                onClick = {
                                    if (status.state == DirectState.RECORDING) {
                                        addLog("Lens change ignored while recording")
                                    } else {
                                        lensIndex = index
                                        recipeIndex = 0
                                    }
                                },
                                label = { Text(option.label, fontSize = 11.sp) }
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        lens.recipes.forEachIndexed { index, r ->
                            FilterChip(
                                selected = index == recipeIndex,
                                onClick = {
                                    if (status.state == DirectState.RECORDING) {
                                        addLog("Mode change ignored while recording")
                                    } else {
                                        recipeIndex = index
                                    }
                                },
                                label = { Text(r.label, fontSize = 11.sp) }
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.weight(1f)) {
                            Column {
                                Text(
                                    "RECORD",
                                    color = Color(0xFF90A4AE),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    "${recipe.width}x${recipe.height} @ ${recipe.fps}fps",
                                    color = Color.White,
                                    fontSize = 12.sp
                                )
                                Text(
                                    when {
                                        recipe.highSpeed -> "high-speed session"
                                        recipe.suspendPreview -> "vendor 60fps · preview pauses"
                                        recipe.vendorMode != VendorMode.OFF -> "vendor VDIS session keys"
                                        else -> "standard Camera2"
                                    },
                                    color = Color(0xFF78909C),
                                    fontSize = 10.sp
                                )
                            }
                        }
                        status.uri?.let { uri ->
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW).apply {
                                                setDataAndType(uri, "video/mp4")
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                        )
                                    }.onFailure { addLog("open gallery failed: ${it.message}") }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp)
                            ) { Text("BUKA", fontSize = 11.sp) }
                            Spacer(Modifier.width(8.dp))
                        }
                        FilledIconButton(
                            onClick = {
                                when (status.state) {
                                    DirectState.RECORDING -> recorder.stopRecording()
                                    DirectState.PREVIEW -> {
                                        textureView.applyBufferSize()
                                        recorder.startRecording()
                                    }
                                    else -> addLog("REC ignored in state ${status.state}")
                                }
                            },
                            enabled = status.state == DirectState.PREVIEW || status.state == DirectState.RECORDING,
                            modifier = Modifier.size(76.dp),
                            shape = CircleShape,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (status.state == DirectState.RECORDING) {
                                    Color(0xFFB71C1C)
                                } else {
                                    Color(0xFFD32F2F)
                                }
                            )
                        ) {
                            Text(
                                if (status.state == DirectState.RECORDING) "STOP" else "REC",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        logs.takeLast(3).joinToString("\n").ifBlank { "no log yet" },
                        color = Color(0xFF607D8B),
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 3
                    )
                }
            }
        }
    }
}

private fun statusText(status: DirectStatus): String = when (status.state) {
    DirectState.CLOSED -> "cameras closed"
    DirectState.OPENING -> "opening camera…"
    DirectState.PREVIEW -> status.message.ifBlank { "preview ready" }
    DirectState.RECORDING -> "REC ${status.message}"
    DirectState.FINALIZING -> "finalizing…"
    DirectState.ERROR -> "ERROR: ${status.message}"
}

private fun formatElapsed(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val m = total / 60
    val s = total % 60
    return "%02d:%02d".format(m, s)
}

/**
 * TextureView that applies the Camera2 preview transform itself. Raw Camera2
 * does not rotate frames for display; TextureView gives us a matrix to rotate
 * and center-crop the sensor buffer to the view.
 */
private class CameraTextureView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {
    var onSurfaceChanged: ((Surface?) -> Unit)? = null
    var surfaceOrientation: Int = 90
    var previewBufferWidth: Int = 1920
    var previewBufferHeight: Int = 1080

    init {
        surfaceTextureListener = this
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        surface.setDefaultBufferSize(previewBufferWidth, previewBufferHeight)
        onSurfaceChanged?.invoke(Surface(surface))
        updatePreviewTransform()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        updatePreviewTransform()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        onSurfaceChanged?.invoke(null)
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // TextureView resets the SurfaceTexture buffer to the view size here.
        // Camera HAL only accepts its advertised stream sizes, so restore ours.
        applyBufferSize()
        updatePreviewTransform()
    }

    fun applyBufferSize() {
        surfaceTexture?.setDefaultBufferSize(previewBufferWidth, previewBufferHeight)
    }

    fun updatePreviewTransform() {
        if (width == 0 || height == 0) return
        val rotation = displayRotationDegrees(context)
        val relative = ((surfaceOrientation - rotation) % 360 + 360) % 360
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        val cx = viewW / 2f
        val cy = viewH / 2f
        val swapped = relative == 90 || relative == 270
        val bufferW = if (swapped) previewBufferHeight.toFloat() else previewBufferWidth.toFloat()
        val bufferH = if (swapped) previewBufferWidth.toFloat() else previewBufferHeight.toFloat()
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewW, viewH)
        val bufferRect = RectF(0f, 0f, bufferW, bufferH)
        bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = kotlin.math.max(viewH / bufferH, viewW / bufferW)
        matrix.postScale(scale, scale, cx, cy)
        matrix.postRotate(relative.toFloat(), cx, cy)
        setTransform(matrix)
    }

    private fun displayRotationDegrees(context: Context): Int {
        val rotation = context.display?.rotation ?: Surface.ROTATION_0
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }
}
