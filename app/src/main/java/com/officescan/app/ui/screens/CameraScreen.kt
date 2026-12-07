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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.officescan.app.processing.BitmapUtils
import com.officescan.app.ui.theme.PrimaryBlue
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.TimeUnit

private enum class LightMode(val label: String) {
    OFF("关灯"),
    TORCH("常亮补光"),
    FLASH("闪光灯")
}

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

    var cameraRef by remember { mutableStateOf<Camera?>(null) }
    var imageCaptureRef by remember { mutableStateOf<ImageCapture?>(null) }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    // 清理聚焦光圈动画
    LaunchedEffect(focusRingPoint) {
        if (focusRingPoint != null) {
            delay(900)
            focusRingPoint = null
        }
    }

    // 同步补光灯/闪光灯状态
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
        val executor = ContextCompat.getMainExecutor(context)
        var boundProvider: ProcessCameraProvider? = null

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

                provider.unbindAll()
                val camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture
                )
                cameraRef = camera
                imageCaptureRef = imageCapture
            } catch (t: Throwable) {
                onError("相机启动失败：${t.message ?: "请检查权限"}")
            }
        }, executor)

        onDispose {
            cameraRef?.cameraControl?.enableTorch(false)
            boundProvider?.unbindAll()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // 相机预览 + 点击对焦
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

        // 柔和的文档对齐参考角标 + 点击对焦环
        Canvas(modifier = Modifier.fillMaxSize()) {
            val padX = size.width * 0.09f
            val padY = size.height * 0.16f
            val cornerLen = 28.dp.toPx()
            val stroke = 2.dp.toPx()
            val guideColor = Color.White.copy(alpha = 0.55f)

            // 左上
            drawLine(guideColor, Offset(padX, padY), Offset(padX + cornerLen, padY), stroke, StrokeCap.Round)
            drawLine(guideColor, Offset(padX, padY), Offset(padX, padY + cornerLen), stroke, StrokeCap.Round)
            // 右上
            drawLine(guideColor, Offset(size.width - padX, padY), Offset(size.width - padX - cornerLen, padY), stroke, StrokeCap.Round)
            drawLine(guideColor, Offset(size.width - padX, padY), Offset(size.width - padX, padY + cornerLen), stroke, StrokeCap.Round)
            // 左下
            drawLine(guideColor, Offset(padX, size.height - padY), Offset(padX + cornerLen, size.height - padY), stroke, StrokeCap.Round)
            drawLine(guideColor, Offset(padX, size.height - padY), Offset(padX, size.height - padY - cornerLen), stroke, StrokeCap.Round)
            // 右下
            drawLine(guideColor, Offset(size.width - padX, size.height - padY), Offset(size.width - padX - cornerLen, size.height - padY), stroke, StrokeCap.Round)
            drawLine(guideColor, Offset(size.width - padX, size.height - padY), Offset(size.width - padX, size.height - padY - cornerLen), stroke, StrokeCap.Round)

            focusRingPoint?.let { pt ->
                drawCircle(
                    color = Color(0xFFFFD60A),
                    radius = 32.dp.toPx(),
                    center = pt,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx())
                )
            }
        }

        // 顶部栏：返回 + 提示 + 补光切换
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

            Surface(
                color = Color.Black.copy(alpha = 0.48f),
                shape = RoundedCornerShape(20.dp)
            ) {
                Text(
                    text = "请将文件完整放入画面，点击屏幕可对焦",
                    color = Color.White,
                    fontSize = 12.sp,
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
                // 相册导入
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

                // 拍照快门按钮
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

                // 已拍页数入口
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
