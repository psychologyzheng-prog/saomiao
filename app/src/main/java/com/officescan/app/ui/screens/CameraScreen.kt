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
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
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
import com.officescan.app.model.NormalizedPoint
import com.officescan.app.processing.BitmapUtils
import com.officescan.app.processing.DocumentProcessor
import com.officescan.app.ui.theme.PrimaryBlue
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max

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

@Composable
fun CameraScreen(
    scannedCount: Int,
    onBack: () -> Unit,
    onPickFromGallery: () -> Unit,
    onPhotoCaptured: (File) -> Unit,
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
    var isCapturing by remember { mutableStateOf(false) }
    var focusRingPoint by remember { mutableStateOf<Offset?>(null) }
    var liveDetection by remember { mutableStateOf<LiveDetectionFrame?>(null) }

    var cameraRef by remember { mutableStateOf<Camera?>(null) }
    var imageCaptureRef by remember { mutableStateOf<ImageCapture?>(null) }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    LaunchedEffect(focusRingPoint) {
        if (focusRingPoint != null) {
            delay(900)
            focusRingPoint = null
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

        cameraProviderFuture.addListener({
            try {
                val provider = cameraProviderFuture.get()
                boundProvider = provider
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .build()

                // 实时文档边缘追踪（节流至约 4~5 fps，省电流畅）
                val imageAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    try {
                        val now = System.currentTimeMillis()
                        if (now - lastAnalyzedMs < 220L) return@setAnalyzer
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
                                val smoothed = if (prev != null) smoothCorners(prev, detected, 0.45f) else detected
                                liveDetection = LiveDetectionFrame(smoothed, w, h)
                            } else {
                                missCount++
                                if (missCount >= 3) {
                                    liveDetection = null
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        // 单帧异常忽略，不影响正常取景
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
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

        // 实时文档追踪框 + 辅助角标 + 点击对焦环
        Canvas(modifier = Modifier.fillMaxSize()) {
            val frame = liveDetection
            if (frame != null && frame.sourceWidth > 0 && frame.sourceHeight > 0) {
                // 按 PreviewView.ScaleType.FILL_CENTER 精确映射坐标
                val scale = max(size.width / frame.sourceWidth, size.height / frame.sourceHeight)
                val scaledW = frame.sourceWidth * scale
                val scaledH = frame.sourceHeight * scale
                val offsetX = (size.width - scaledW) / 2f
                val offsetY = (size.height - scaledH) / 2f

                val pts = frame.corners.toList().map { pt ->
                    Offset(
                        x = offsetX + pt.x * scaledW,
                        y = offsetY + pt.y * scaledH
                    )
                }
                val quadPath = Path().apply {
                    moveTo(pts[0].x, pts[0].y)
                    lineTo(pts[1].x, pts[1].y)
                    lineTo(pts[2].x, pts[2].y)
                    lineTo(pts[3].x, pts[3].y)
                    close()
                }
                drawPath(path = quadPath, color = Color(0xFF00C46B).copy(alpha = 0.16f))
                drawPath(
                    path = quadPath,
                    color = Color(0xFF00E676),
                    style = Stroke(width = 2.8.dp.toPx())
                )
                pts.forEach { corner ->
                    drawCircle(color = Color.White, radius = 6.dp.toPx(), center = corner)
                    drawCircle(color = Color(0xFF00C46B), radius = 3.5.dp.toPx(), center = corner)
                }
            } else {
                // 未锁定纸张时显示柔和的居中对齐角标
                val padX = size.width * 0.09f
                val padY = size.height * 0.16f
                val cornerLen = 28.dp.toPx()
                val stroke = 2.dp.toPx()
                val guideColor = Color.White.copy(alpha = 0.48f)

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
                    radius = 32.dp.toPx(),
                    center = pt,
                    style = Stroke(width = 2.dp.toPx())
                )
            }
        }

        // 顶部栏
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
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f))
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "返回", tint = Color.White)
            }

            val locked = liveDetection != null
            Surface(
                color = if (locked) Color(0xFF00A859).copy(alpha = 0.85f) else Color.Black.copy(alpha = 0.5f),
                shape = RoundedCornerShape(20.dp)
            ) {
                Text(
                    text = if (locked) "已自动锁定纸张，点击拍照即可" else "请将文件完整放入画面",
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
                color = if (lightMode == LightMode.OFF) Color.Black.copy(alpha = 0.45f) else PrimaryBlue,
                shape = RoundedCornerShape(20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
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

        // 底部拍摄控制栏
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.62f))
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 22.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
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
                        .size(76.dp)
                        .clip(CircleShape)
                        .border(4.dp, Color.White, CircleShape)
                        .clickable(enabled = !isCapturing) {
                            val capture = imageCaptureRef ?: return@clickable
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
                                        onPhotoCaptured(outFile)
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
                            modifier = Modifier.size(32.dp)
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(60.dp)
                                .clip(CircleShape)
                                .background(Color.White)
                        )
                    }
                }

                if (scannedCount > 0) {
                    Surface(
                        onClick = onBack,
                        color = PrimaryBlue,
                        shape = RoundedCornerShape(22.dp)
                    ) {
                        Text(
                            text = "已扫 $scannedCount 页",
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
}

private fun smoothCorners(
    prev: DocumentCorners,
    next: DocumentCorners,
    alpha: Float
): DocumentCorners {
    fun lerp(a: NormalizedPoint, b: NormalizedPoint) = NormalizedPoint(
        x = a.x + (b.x - a.x) * alpha,
        y = a.y + (b.y - a.y) * alpha
    )
    return DocumentCorners(
        topLeft = lerp(prev.topLeft, next.topLeft),
        topRight = lerp(prev.topRight, next.topRight),
        bottomRight = lerp(prev.bottomRight, next.bottomRight),
        bottomLeft = lerp(prev.bottomLeft, next.bottomLeft)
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
