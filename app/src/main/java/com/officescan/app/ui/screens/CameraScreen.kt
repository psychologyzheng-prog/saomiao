package com.officescan.app.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.MotionEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.LiveDetectionHint
import com.officescan.app.model.NormalizedPoint
import com.officescan.app.processing.BitmapUtils
import com.officescan.app.processing.DocumentProcessor
import com.officescan.app.ui.theme.PrimaryBlue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.min

private enum class LightMode(val label: String) {
    OFF("关灯"),
    TORCH("常亮补光"),
    FLASH("闪光灯")
}

private data class LiveDetectionFrame(
    val corners: DocumentCorners,
    val sourceWidth: Int,
    val sourceHeight: Int
)

private val TrackingFrameColor = Color(0xFFFFCA28)

@Composable
fun CameraScreen(
    scannedCount: Int,
    pendingBurstCount: Int = 0,
    onBack: () -> Unit,
    onPickFromGallery: () -> Unit,
    onPhotoCaptured: (File, LiveDetectionHint?) -> Unit,
    onPhotoCapturedBatch: (File, LiveDetectionHint?) -> Unit,
    onError: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var permissionRequested by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        permissionRequested = true
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    if (!hasCameraPermission) {
        CameraPermissionPlaceholder(
            showSettingsHint = permissionRequested,
            onRequestAgain = { permissionLauncher.launch(Manifest.permission.CAMERA) },
            onOpenSettings = {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null)
                )
                context.startActivity(intent)
            },
            onBack = onBack
        )
        return
    }

    var lightMode by remember { mutableStateOf(LightMode.OFF) }
    var batchMode by remember { mutableStateOf(false) }
    var showShutterFlash by remember { mutableStateOf(false) }
    var isCapturing by remember { mutableStateOf(false) }
    var focusRingPoint by remember { mutableStateOf<Offset?>(null) }
    var liveDetection by remember { mutableStateOf<LiveDetectionFrame?>(null) }

    // 8 个角点坐标动画器：首次锁定瞬时吸附，后续以屏幕最高刷新率（120Hz）丝滑平滑跟随
    val animCoords = remember { List(8) { Animatable(0f) } }
    var hasSnappedLock by remember { mutableStateOf(false) }

    LaunchedEffect(liveDetection) {
        val frame = liveDetection
        if (frame == null) {
            hasSnappedLock = false
            return@LaunchedEffect
        }
        val targets = floatArrayOf(
            frame.corners.topLeft.x, frame.corners.topLeft.y,
            frame.corners.topRight.x, frame.corners.topRight.y,
            frame.corners.bottomRight.x, frame.corners.bottomRight.y,
            frame.corners.bottomLeft.x, frame.corners.bottomLeft.y
        )
        if (!hasSnappedLock) {
            for (i in 0 until 8) {
                animCoords[i].snapTo(targets[i])
            }
            hasSnappedLock = true
        } else {
            val spec = tween<Float>(durationMillis = 85, easing = LinearOutSlowInEasing)
            for (i in 0 until 8) {
                launch { animCoords[i].animateTo(targets[i], spec) }
            }
        }
    }

    var cameraRef by remember { mutableStateOf<Camera?>(null) }
    var imageCaptureRef by remember { mutableStateOf<ImageCapture?>(null) }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    LaunchedEffect(focusRingPoint) {
        if (focusRingPoint != null) {
            delay(900)
            focusRingPoint = null
        }
    }

    LaunchedEffect(showShutterFlash) {
        if (showShutterFlash) {
            delay(130)
            showShutterFlash = false
        }
    }

    LaunchedEffect(lightMode, cameraRef, imageCaptureRef) {
        val cam = cameraRef ?: return@LaunchedEffect
        val capture = imageCaptureRef ?: return@LaunchedEffect
        when (lightMode) {
            LightMode.OFF -> {
                cam.cameraControl.enableTorch(false)
                capture.flashMode = ImageCapture.FLASH_MODE_OFF
            }
            LightMode.TORCH -> {
                capture.flashMode = ImageCapture.FLASH_MODE_OFF
                cam.cameraControl.enableTorch(true)
            }
            LightMode.FLASH -> {
                cam.cameraControl.enableTorch(false)
                capture.flashMode = ImageCapture.FLASH_MODE_ON
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        var boundProvider: ProcessCameraProvider? = null
        var lastAnalyzedMs = 0L
        var missCount = 0
        var pendingJumpCorners: DocumentCorners? = null

        val ratio43Selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()

        // 分析流使用 480x640 低分辨率（4:3 同视野），单帧转换仅需 ~2ms，实现 15fps 极速实时识别
        val fastAnalysisSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    android.util.Size(480, 640),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        cameraProviderFuture.addListener({
            try {
                val provider = cameraProviderFuture.get()
                boundProvider = provider

                val preview = Preview.Builder()
                    .setResolutionSelector(ratio43Selector)
                    .build()
                    .also { it.surfaceProvider = previewView.surfaceProvider }

                val imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(ratio43Selector)
                    .build()

                val imageAnalysis = ImageAnalysis.Builder()
                    .setResolutionSelector(fastAnalysisSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    try {
                        val now = System.currentTimeMillis()
                        if (now - lastAnalyzedMs < 65L) return@setAnalyzer
                        lastAnalyzedMs = now

                        val rawBmp = imageProxy.toBitmap()
                        val rotation = imageProxy.imageInfo.rotationDegrees
                        val upright = if (rotation != 0) {
                            BitmapUtils.rotateBitmap(rawBmp, rotation).also {
                                if (it !== rawBmp) rawBmp.recycle()
                            }
                        } else {
                            rawBmp
                        }

                        val w = upright.width
                        val h = upright.height
                        val detected = try {
                            DocumentProcessor.detectDocumentCornersOrNull(upright, fastMode = true)
                        } finally {
                            upright.recycle()
                        }

                        mainExecutor.execute {
                            if (detected != null) {
                                missCount = 0
                                val prev = liveDetection?.corners
                                if (prev == null) {
                                    pendingJumpCorners = null
                                    liveDetection = LiveDetectionFrame(detected, w, h)
                                } else {
                                    val delta = averageCornerDelta(prev, detected)
                                    when {
                                        delta > 0.14f -> {
                                            // 大跨度跳变需连续 2 帧位置高度一致才切换，杜绝单帧运动模糊误跳
                                            val pending = pendingJumpCorners
                                            if (pending != null && averageCornerDelta(pending, detected) < 0.06f) {
                                                pendingJumpCorners = null
                                                liveDetection = LiveDetectionFrame(lerpCorners(pending, detected, 0.5f), w, h)
                                            } else {
                                                pendingJumpCorners = detected
                                            }
                                        }
                                        delta < 0.010f -> {
                                            // 手持静止微抖死区：低权重 EMA 滤除像素量化微颤，使黄框稳如钉死
                                            pendingJumpCorners = null
                                            liveDetection = LiveDetectionFrame(lerpCorners(prev, detected, 0.25f), w, h)
                                        }
                                        else -> {
                                            // 正常运镜追踪：高响应度融合配合 120Hz 插值动画紧贴纸边
                                            pendingJumpCorners = null
                                            liveDetection = LiveDetectionFrame(lerpCorners(prev, detected, 0.80f), w, h)
                                        }
                                    }
                                }
                            } else {
                                pendingJumpCorners = null
                                missCount++
                                if (missCount >= 5) {
                                    liveDetection = null
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        // 忽略单帧异常
                    } finally {
                        imageProxy.close()
                    }
                }

                provider.unbindAll()
                val camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture,
                    imageAnalysis
                )
                cameraRef = camera
                imageCaptureRef = imageCapture
            } catch (t: Throwable) {
                onError("相机启动失败：${t.message ?: "请检查权限"}")
            }
        }, mainExecutor)

        onDispose {
            cameraRef?.cameraControl?.enableTorch(false)
            boundProvider?.unbindAll()
            analysisExecutor.shutdown()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // 顶部控制条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.14f))
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "返回", tint = Color.White)
            }

            val locked = liveDetection != null
            Surface(
                color = if (locked) Color(0xFF00A859) else Color.White.copy(alpha = 0.14f),
                shape = RoundedCornerShape(20.dp)
            ) {
                Text(
                    text = if (locked) "已锁定纸张边缘，点击拍照" else "请将文件完整放入画面",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = if (locked) FontWeight.Medium else FontWeight.Normal,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }

            Surface(
                onClick = {
                    lightMode = when (lightMode) {
                        LightMode.OFF -> LightMode.TORCH
                        LightMode.TORCH -> LightMode.FLASH
                        LightMode.FLASH -> LightMode.OFF
                    }
                },
                color = if (lightMode == LightMode.OFF) Color.White.copy(alpha = 0.14f) else PrimaryBlue,
                shape = RoundedCornerShape(20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = when (lightMode) {
                            LightMode.OFF -> Icons.Rounded.FlashOff
                            LightMode.TORCH -> Icons.Rounded.FlashlightOn
                            LightMode.FLASH -> Icons.Rounded.FlashOn
                        },
                        contentDescription = lightMode.label,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(lightMode.label, color = Color.White, fontSize = 12.sp)
                }
            }
        }

        // 中间完整 4:3 所见即所得取景框
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            AndroidView(
                factory = {
                    previewView.apply {
                        setOnTouchListener { v, event ->
                            if (event.action == MotionEvent.ACTION_UP) {
                                val point = meteringPointFactory.createPoint(event.x, event.y)
                                val action = FocusMeteringAction.Builder(point)
                                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                    .build()
                                cameraRef?.cameraControl?.startFocusAndMetering(action)
                                focusRingPoint = Offset(event.x, event.y)
                                v.performClick()
                            }
                            true
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            Canvas(modifier = Modifier.fillMaxSize()) {
                val frame = liveDetection
                if (frame != null && hasSnappedLock && frame.sourceWidth > 0 && frame.sourceHeight > 0) {
                    val scale = min(size.width / frame.sourceWidth, size.height / frame.sourceHeight)
                    val scaledW = frame.sourceWidth * scale
                    val scaledH = frame.sourceHeight * scale
                    val offsetX = (size.width - scaledW) / 2f
                    val offsetY = (size.height - scaledH) / 2f

                    val pts = listOf(
                        Offset(offsetX + animCoords[0].value * scaledW, offsetY + animCoords[1].value * scaledH),
                        Offset(offsetX + animCoords[2].value * scaledW, offsetY + animCoords[3].value * scaledH),
                        Offset(offsetX + animCoords[4].value * scaledW, offsetY + animCoords[5].value * scaledH),
                        Offset(offsetX + animCoords[6].value * scaledW, offsetY + animCoords[7].value * scaledH)
                    )
                    val quadPath = Path().apply {
                        moveTo(pts[0].x, pts[0].y)
                        lineTo(pts[1].x, pts[1].y)
                        lineTo(pts[2].x, pts[2].y)
                        lineTo(pts[3].x, pts[3].y)
                        close()
                    }
                    // 对标小米相机文档模式的清爽细金边（不遮挡纸面文字、视觉极其利落）
                    drawPath(path = quadPath, color = TrackingFrameColor.copy(alpha = 0.04f))
                    drawPath(
                        path = quadPath,
                        color = TrackingFrameColor,
                        style = Stroke(width = 2.2.dp.toPx())
                    )
                } else {
                    val padX = size.width * 0.10f
                    val padY = size.height * 0.10f
                    val cornerLen = 26.dp.toPx()
                    val stroke = 2.dp.toPx()
                    val guideColor = Color.White.copy(alpha = 0.45f)

                    drawLine(guideColor, Offset(padX, padY), Offset(padX + cornerLen, padY), stroke, StrokeCap.Round)
                    drawLine(guideColor, Offset(padX, padY), Offset(padX, padY + cornerLen), stroke, StrokeCap.Round)
                    drawLine(guideColor, Offset(size.width - padX, padY), Offset(size.width - padX - cornerLen, padY), stroke, StrokeCap.Round)
                    drawLine(guideColor, Offset(size.width - padX, padY), Offset(size.width - padX, padY + cornerLen), stroke, StrokeCap.Round)
                    drawLine(guideColor, Offset(padX, size.height - padY), Offset(padX + cornerLen, size.height - padY), stroke, StrokeCap.Round)
                    drawLine(guideColor, Offset(padX, size.height - padY), Offset(padX, size.height - padY - cornerLen), stroke, StrokeCap.Round)
                    drawLine(guideColor, Offset(size.width - padX, size.height - padY), Offset(size.width - padX - cornerLen, size.height - padY), stroke, StrokeCap.Round)
                    drawLine(guideColor, Offset(size.width - padX, size.height - padY), Offset(size.width - padX, size.height - padY - cornerLen), stroke, StrokeCap.Round)
                }

                focusRingPoint?.let { pt ->
                    drawCircle(
                        color = Color(0xFFFFD60A),
                        radius = 30.dp.toPx(),
                        center = pt,
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }

            if (showShutterFlash) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.White.copy(alpha = 0.35f))
                )
            }
        }

        // 拍摄模式切换条（单页预览 / 极速连拍）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .padding(top = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = Color.White.copy(alpha = 0.12f),
                shape = RoundedCornerShape(18.dp)
            ) {
                Row(modifier = Modifier.padding(3.dp)) {
                    listOf(false to "单页预览", true to "极速连拍").forEach { (isBatch, label) ->
                        val selected = batchMode == isBatch
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(15.dp))
                                .background(if (selected) PrimaryBlue else Color.Transparent)
                                .clickable { batchMode = isBatch }
                                .padding(horizontal = 14.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = label,
                                color = if (selected) Color.White else Color.White.copy(alpha = 0.72f),
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        }

        // 底部拍摄控制栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onPickFromGallery() }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.PhotoLibrary,
                    contentDescription = "相册导入",
                    tint = Color.White,
                    modifier = Modifier.size(26.dp)
                )
                Spacer(Modifier.height(4.dp))
                Text("相册", color = Color.White, fontSize = 12.sp)
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(74.dp)
                    .clip(CircleShape)
                    .border(4.dp, Color.White, CircleShape)
                    .clickable(enabled = !isCapturing) {
                        val capture = imageCaptureRef ?: return@clickable
                        val snappedHint = liveDetection?.let { frame ->
                            if (frame.sourceWidth > 0 && frame.sourceHeight > 0) {
                                LiveDetectionHint(
                                    corners = frame.corners,
                                    frameAspectRatio = frame.sourceWidth.toFloat() / frame.sourceHeight.toFloat()
                                )
                            } else null
                        }
                        isCapturing = true
                        val outFile = File(
                            BitmapUtils.getCapturesDir(context),
                            "cap_${System.currentTimeMillis()}.jpg"
                        )
                        val options = ImageCapture.OutputFileOptions.Builder(outFile).build()
                        capture.takePicture(
                            options,
                            ContextCompat.getMainExecutor(context),
                            object : ImageCapture.OnImageSavedCallback {
                                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                                    isCapturing = false
                                    if (batchMode) {
                                        showShutterFlash = true
                                        onPhotoCapturedBatch(outFile, snappedHint)
                                    } else {
                                        onPhotoCaptured(outFile, snappedHint)
                                    }
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    isCapturing = false
                                    onError("拍照失败：${exception.message ?: "请重试"}")
                                }
                            }
                        )
                    }
            ) {
                if (isCapturing) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(30.dp)
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                    )
                }
            }

            if (scannedCount > 0 || pendingBurstCount > 0) {
                val badgeText = when {
                    scannedCount > 0 && pendingBurstCount > 0 -> "已扫 $scannedCount 页 (+$pendingBurstCount)"
                    scannedCount > 0 -> "已扫 $scannedCount 页"
                    else -> "处理中 $pendingBurstCount 页"
                }
                Surface(
                    onClick = { if (scannedCount > 0) onBack() },
                    color = PrimaryBlue,
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Text(
                        text = badgeText,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            } else {
                Spacer(Modifier.width(72.dp))
            }
        }
    }
}

private fun averageCornerDelta(a: DocumentCorners, b: DocumentCorners): Float {
    val la = a.toList()
    val lb = b.toList()
    var sum = 0f
    for (i in 0 until 4) {
        sum += hypot(la[i].x - lb[i].x, la[i].y - lb[i].y)
    }
    return sum / 4f
}

private fun lerpCorners(from: DocumentCorners, to: DocumentCorners, alpha: Float): DocumentCorners {
    val t = alpha.coerceIn(0f, 1f)
    fun lerpPt(a: NormalizedPoint, b: NormalizedPoint) = NormalizedPoint(
        x = (a.x + (b.x - a.x) * t).coerceIn(0f, 1f),
        y = (a.y + (b.y - a.y) * t).coerceIn(0f, 1f)
    )
    return DocumentCorners(
        topLeft = lerpPt(from.topLeft, to.topLeft),
        topRight = lerpPt(from.topRight, to.topRight),
        bottomRight = lerpPt(from.bottomRight, to.bottomRight),
        bottomLeft = lerpPt(from.bottomLeft, to.bottomLeft)
    )
}

@Composable
private fun CameraPermissionPlaceholder(
    showSettingsHint: Boolean,
    onRequestAgain: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF12151C))
            .statusBarsPadding()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "需要相机权限才能拍摄文档",
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = "本应用完全离线运行，仅在本地处理扫描画面，不会上传任何照片。",
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 14.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = if (showSettingsHint) onOpenSettings else onRequestAgain,
            colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(if (showSettingsHint) "前往系统设置开启权限" else "授予相机权限")
        }
        Spacer(Modifier.height(12.dp))
        Surface(
            onClick = onBack,
            color = Color.Transparent
        ) {
            Text("返回首页", color = Color.White.copy(alpha = 0.8f), modifier = Modifier.padding(12.dp))
        }
    }
}
