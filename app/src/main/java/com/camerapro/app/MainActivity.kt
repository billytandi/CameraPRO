package com.camerapro.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.video.Quality
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import android.view.WindowManager

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { CameraProApp() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CameraProApp() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // adb automation extras: auto_direct, direct_id, direct_vendor, direct_placement,
    // direct_full, direct_fps (<0 = unset), direct_optical (<0 = unset)
    val launchIntent = (context as? android.app.Activity)?.intent
    fun parsedVendor(): VendorMode = runCatching {
        VendorMode.valueOf(launchIntent?.getStringExtra("direct_vendor") ?: "")
    }.getOrDefault(VendorMode.OFF)
    fun parsedPlacement(): DirectPlacement = runCatching {
        DirectPlacement.valueOf(launchIntent?.getStringExtra("direct_placement") ?: "")
    }.getOrDefault(DirectPlacement.SESSION_ONLY) // proven 2026-12-12: repeating vendor keys stall HAL (0 frames)
    fun parsedIntExtra(name: String): Int? {
        val v = launchIntent?.getIntExtra(name, -1) ?: -1
        return if (v < 0) null else v
    }

    val logs = remember { mutableStateListOf<String>() }
    fun addLog(s: String) {
        android.util.Log.i("CameraPRO", s)
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        logs.add("[$t] $s")
        if (logs.size > 400) logs.removeAt(0)
    }

    var telemetryState by remember { mutableStateOf(TelemetryUiState()) }
    val gpsTracker = remember {
        GpsTelemetryTracker(context, onUpdate = { telemetryState = it }, log = { addLog(it) })
    }

    val previewView = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }

    var descs by remember { mutableStateOf<List<CamDesc>>(emptyList()) }
    var selectorMode by remember { mutableStateOf(SelectorMode.PHYSICAL) }
    var physicalId by remember { mutableStateOf<String?>(null) }
    var quality by remember { mutableStateOf(Quality.FHD) }
    var targetFps by remember { mutableStateOf(30) }
    var stabEnabled by remember { mutableStateOf(true) }
    var vendorMode by remember { mutableStateOf(parsedVendor()) }
    var directId by remember { mutableStateOf(launchIntent?.getStringExtra("direct_id") ?: "52") }
    var directPlacement by remember { mutableStateOf(parsedPlacement()) }
    var directFullSession by remember {
        // Proven 2026-12-12: session stab keys REQUIRE the full Samsung session set.
        mutableStateOf(launchIntent?.getBooleanExtra("direct_full", true) ?: true)
    }
    var torchOn by remember { mutableStateOf(false) }
    var crossCam by remember { mutableStateOf(true) }
    var gpsOn by remember { mutableStateOf(false) }
    var logFrames by remember { mutableStateOf(false) }
    var permissionsGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }

    val controller = remember {
        CameraProController(
            context = context,
            lifecycleOwner = lifecycleOwner,
            previewView = previewView,
            log = { addLog(it) },
            onCamerasReady = { list ->
                descs = list
                if (physicalId == null) {
                    val defId = expectedDefaultPhysical(list)
                    physicalId = defId
                    val def = list.firstOrNull { it.id == defId }
                    if (def != null) {
                        val ordered = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
                        quality = ordered.firstOrNull { it in def.qualities } ?: quality
                        targetFps = if (def.fpsRanges.any { it.first == 60 && it.second == 60 }) 60 else 30
                    }
                }
            },
            gpsTracker = gpsTracker
        ).apply {
            directCameraId = directId
            directPlacement = directPlacement
            directFullSession = directFullSession
            directFpsOverride = parsedIntExtra("direct_fps")
            directOpticalMode = parsedIntExtra("direct_optical")
            if (launchIntent?.getBooleanExtra("direct_torch", false) == true) {
                this.torchOn = true
            }
            if (launchIntent?.getBooleanExtra("auto_direct", false) == true) {
                autoDirectRequest = DirectProbeConfig(
                    cameraId = directId,
                    vendorMode = parsedVendor(),
                    placement = directPlacement,
                    fullSamsungSession = directFullSession,
                    fps = parsedIntExtra("direct_fps"),
                    opticalMode = parsedIntExtra("direct_optical"),
                    forceAe60 = launchIntent?.getBooleanExtra("direct_ae60", false) ?: false,
                    usePreviewStream = launchIntent?.getBooleanExtra("direct_preview", false) ?: false,
                    maxRecordWidth = parsedIntExtra("direct_maxw"),
                    streamUseCaseRecord = launchIntent?.getBooleanExtra("direct_usecase", false) ?: false,
                    forceHevc = launchIntent?.getBooleanExtra("direct_hevc", false) ?: false,
                    durationSec = parsedIntExtra("direct_duration") ?: 6,
                    fullMask = launchIntent?.getIntExtra("direct_full_mask", -1)?.takeIf { it >= 0 },
                    sessionType = launchIntent?.getIntExtra("direct_session_type", 0) ?: 0,
                    clientHint = parsedIntExtra("direct_client_hint"),
                    operationVerification = parsedIntExtra("direct_opverify"),
                    videoMode = parsedIntExtra("direct_videomode"),
                    videoVdisMode = parsedIntExtra("direct_videovdis"),
                    saveToGallery = launchIntent?.getBooleanExtra("direct_gallery", true) ?: true
                )
            }
        }
    }

    fun syncSettings(bind: Boolean = true) {
        controller.selectorMode = selectorMode
        controller.physicalId = physicalId
        controller.quality = quality
        controller.fps = targetFps
        controller.stabilizationEnabled = stabEnabled
        controller.vendorMode = vendorMode
        controller.torchCrossCam = crossCam
        controller.gpsEnabled = gpsOn
        controller.logFrameTimestamps = logFrames
        controller.directCameraId = directId
        controller.directPlacement = directPlacement
        controller.directFullSession = directFullSession
        controller.directFpsOverride = parsedIntExtra("direct_fps")
        controller.directOpticalMode = parsedIntExtra("direct_optical")
        if (bind && permissionsGranted) controller.bindCurrent()
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        permissionsGranted = result[Manifest.permission.CAMERA] == true
        addLog("permissions result: $result")
        if (permissionsGranted) {
            controller.init()
            if (gpsOn) { gpsTracker.start() }
        }
    }

    LaunchedEffect(Unit) {
        addLog("CameraPRO prototype init")
        if (permissionsGranted) {
            controller.init()
        } else {
            permLauncher.launch(
                arrayOf(
                    Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    DisposableEffect(Unit) {
        onDispose { controller.shutdown() }
    }

    val selectedDesc = remember(descs, physicalId, selectorMode) {
        when (selectorMode) {
            SelectorMode.PHYSICAL -> descs.firstOrNull { it.id == physicalId }
            else -> descs.firstOrNull { it.isLogical && it.facing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK }
                ?: descs.firstOrNull { it.id == physicalId }
        }
    }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
            Column(modifier = Modifier.fillMaxSize().padding(8.dp)) {
                Text(
                    "CameraPRO — max capability prototype",
                    color = Color.White, fontSize = 15.sp
                )

                // Preview + HUD
                Box(modifier = Modifier.fillMaxWidth().height(300.dp)) {
                    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                    Column(
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                    ) {
                        Text(
                            "ID ${controller.boundCameraId} · ${qualityLabelShort(quality)} · ${targetFps}fps · VENDOR=${vendorMode.name}",
                            color = Color.White, fontSize = 11.sp
                        )
                        Text(
                            "STAB req=$stabEnabled appliedV=${controller.boundStabVideoApplied} appliedP=${controller.boundStabPreviewApplied}",
                            color = Color.White, fontSize = 11.sp
                        )
                        if (gpsOn) {
                            Text(telemetryState.recordingHud(), color = Color(0xFF9BE15D), fontSize = 11.sp)
                            if (telemetryState.hasFix) {
                                Text(
                                    "%.5f, %.5f · pts=${telemetryState.sampleCount}".format(
                                        telemetryState.lat, telemetryState.lng, telemetryState.sampleCount
                                    ),
                                    color = Color(0xFF9BE15D), fontSize = 10.sp
                                )
                            }
                        }
                        if (torchOn) Text("TORCH ON", color = Color.Yellow, fontSize = 11.sp)
                    }
                }

                // Record row
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            syncSettings(bind = false)
                            if (controller.isRecording) {
                                controller.stopRecording()
                                addLog("stop requested")
                            } else {
                                if (!permissionsGranted) {
                                    permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
                                    return@Button
                                }
                                controller.startRecording()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = if (controller.isRecording) Color.Gray else Color.Red)
                    ) {
                        Text(if (controller.isRecording) "STOP" else "REC", color = Color.White)
                    }
                    FilterChip(
                        selected = torchOn,
                        onClick = {
                            torchOn = !torchOn
                            controller.torchCrossCam = crossCam
                            controller.setTorch(torchOn)
                        },
                        label = { Text("Torch") }
                    )
                    FilterChip(
                        selected = gpsOn,
                        onClick = {
                            gpsOn = !gpsOn
                            controller.gpsEnabled = gpsOn
                            if (gpsOn) {
                                val granted = ContextCompat.checkSelfPermission(
                                    context, Manifest.permission.ACCESS_FINE_LOCATION
                                ) == PackageManager.PERMISSION_GRANTED
                                if (granted) gpsTracker.start() else {
                                    permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                                }
                            } else {
                                gpsTracker.stop()
                            }
                        },
                        label = { Text("GPS") }
                    )
                }

                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())
                ) {
                    Button(
                        onClick = { controller.runLensProbe() },
                        modifier = Modifier.padding(vertical = 4.dp)
                    ) { Text("Lens probe: telephoto check (Camera2 zoom 1x vs 3x)", fontSize = 11.sp) }

                    Text("Direct REC C2 decomposition test (6s)", color = Color.White, fontSize = 12.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("52", "56", "58", "2", "20", "50").forEach { id ->
                            LensChip("Direct ID $id", directId == id) {
                                directId = id; syncSettings(bind = false)
                            }
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DirectPlacement.values().forEach { p ->
                            LensChip(
                                label = when (p) {
                                    DirectPlacement.NONE -> "NONE"
                                    DirectPlacement.REPEATING_ONLY -> "REPEAT_ONLY"
                                    DirectPlacement.SESSION_ONLY -> "SESSION_ONLY"
                                    DirectPlacement.BOTH -> "BOTH"
                                },
                                selected = directPlacement == p
                            ) {
                                directPlacement = p; syncSettings(bind = false)
                            }
                        }
                    }
                    SwitchRow(
                        "Full Samsung VIDEO session params",
                        directFullSession,
                        "shootingMode=3 cameraClient=0 recMax60/min30 optical=1 ..."
                    ) { v ->
                        directFullSession = v; syncSettings(bind = false)
                    }
                    Button(
                        onClick = {
                            syncSettings(bind = false)
                            controller.runDirectRecordProbe()
                        },
                        modifier = Modifier.padding(vertical = 4.dp)
                    ) {
                        Text(
                            "Direct REC ID$directId ${directPlacement.name} full=$directFullSession (vendor=${vendorMode.name})",
                            fontSize = 11.sp
                        )
                    }

                    SectionTitle("Lens / Camera ID")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        // Logical shortcuts
                        LensChip("UW 0.5x (fisik)", selectorMode == SelectorMode.LOGICAL_UW) {
                            selectorMode = SelectorMode.LOGICAL_UW; syncSettings()
                        }
                        LensChip("Main 1x (ID0)", selectorMode == SelectorMode.LOGICAL_1X) {
                            selectorMode = SelectorMode.LOGICAL_1X; syncSettings()
                        }
                        LensChip("Zoom 3x crop (ID0)", selectorMode == SelectorMode.LOGICAL_3X) {
                            selectorMode = SelectorMode.LOGICAL_3X; syncSettings()
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        descs.filter { it.facing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK }
                            .forEach { d ->
                                LensChip(
                                    label = "ID ${d.id} ${d.focalMm}mm${if (d.flash) " ⚡" else ""}${if (d.isLogical) " L" else ""}",
                                    selected = selectorMode == SelectorMode.PHYSICAL && physicalId == d.id
                                ) {
                                    selectorMode = SelectorMode.PHYSICAL
                                    physicalId = d.id
                                    // adopt best quality/fps of this camera as defaults if current unsupported
                                    val ordered = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
                                    quality = ordered.firstOrNull { it in d.qualities } ?: quality
                                    if (d.fpsRanges.none { it.first == targetFps && it.second == targetFps }) {
                                        targetFps = if (d.fpsRanges.any { it.first == 60 && it.second == 60 }) 60 else 30
                                    }
                                    syncSettings()
                                }
                            }
                    }

                    selectedDesc?.let { d ->
                        Text(
                            "Selected: ${d.label()}",
                            color = Color(0xFFCCCCCC), fontSize = 10.sp, fontFamily = FontFamily.Monospace
                        )
                        Text(
                            "16:9 sizes: " + d.sixteenNineSizes.take(10).joinToString(", ") { "${it.width}x${it.height}" },
                            color = Color(0xFF999999), fontSize = 10.sp, fontFamily = FontFamily.Monospace
                        )
                    }

                    SectionTitle("Resolution (Quality)")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val available = selectedDesc?.qualities?.toList()
                            ?: listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
                        available.sortedByDescending { qualityOrder(it) }.forEach { q ->
                            LensChip(qualityLabelShort(q), quality == q) {
                                quality = q; syncSettings()
                            }
                        }
                    }

                    SectionTitle("FPS (exact range if supported)")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val fpsOptions = fpsOptionsFor(selectedDesc)
                        fpsOptions.forEach { f ->
                            LensChip("$f", targetFps == f) {
                                targetFps = f; syncSettings()
                            }
                        }
                    }

                    SectionTitle("Stabilization / Features")
                    SwitchRow("Stabilization (CameraX EIS/OIS)", stabEnabled, selectedDesc?.let { "videoSup=${it.videoStabSupported} previewSup=${it.previewStabSupported} modes=${it.videoStabModes}" }) { v ->
                        stabEnabled = v; syncSettings()
                    }
                    Text("Vendor stabilization attempt (HAL may reject from non-system app)", color = Color(0xFF999999), fontSize = 10.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        VendorMode.values().forEach { mode ->
                            LensChip(
                                label = when (mode) {
                                    VendorMode.OFF -> "OFF"
                                    VendorMode.SW_VIDEO -> "SW_VIDEO"
                                    VendorMode.SUPER -> "SUPER"
                                    VendorMode.BOTH -> "BOTH"
                                    VendorMode.SW_VIDEO_MAXFPS60 -> "SW+FPS60"
                                    VendorMode.REC_FPS60_ONLY -> "FPS60KEY"
                                },
                                selected = vendorMode == mode
                            ) {
                                vendorMode = mode; syncSettings()
                            }
                        }
                    }
                    SwitchRow("Log frame timestamps (test)", logFrames, "for gyro sync tests; may lower recording resolution") { v ->
                        logFrames = v; syncSettings()
                    }
                    SwitchRow("Cross-cam torch T3 for ultrawide", crossCam, "setTorchMode(flash ID) while UW streams") { v ->
                        crossCam = v
                        controller.torchCrossCam = v
                        if (torchOn) controller.setTorch(true)
                    }

                    SectionTitle("Log (diagnostics)")
                    val logScroll = rememberScrollState()
                    LaunchedEffect(logs.size) {
                        logScroll.scrollTo(logScroll.maxValue)
                    }
                    Box(modifier = Modifier.fillMaxWidth().height(220.dp)) {
                        Column(modifier = Modifier.verticalScroll(logScroll)) {
                            logs.forEach { line ->
                                Text(line, color = Color(0xFFBFE3B4), fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, color = Color.White, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
}

@Composable
private fun LensChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label, fontSize = 11.sp) })
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, subtitle: String?, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 12.sp)
            if (subtitle != null) Text(subtitle, color = Color(0xFF999999), fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun expectedDefaultPhysical(list: List<CamDesc>): String? =
    list.filter { it.facing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK }
        .minByOrNull { it.focalMm }?.id ?: list.firstOrNull()?.id

private fun qualityLabelShort(q: Quality): String = when (q) {
    Quality.UHD -> "UHD 4K"
    Quality.FHD -> "FHD"
    Quality.HD -> "HD"
    Quality.SD -> "SD"
    else -> q.toString()
}

private fun qualityOrder(q: Quality): Int = when (q) {
    Quality.UHD -> 4; Quality.FHD -> 3; Quality.HD -> 2; Quality.SD -> 1; else -> 0
}

private fun fpsOptionsFor(desc: CamDesc?): List<Int> {
    if (desc == null) return listOf(24, 25, 30, 50, 60, 120)
    val exact = desc.fpsRanges.filter { it.first == it.second }.map { it.first }
    val upper = desc.fpsRanges.map { it.second }
    val preferred = listOf(120, 60, 50, 30, 25, 24)
    val present = preferred.filter { it in exact || it in upper }
    val rest = (exact + upper).distinct().filter { it !in present }.sortedDescending()
    return (present + rest).take(8).ifEmpty { listOf(30) }
}
