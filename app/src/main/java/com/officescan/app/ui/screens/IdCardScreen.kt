package com.officescan.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.FilterMode
import com.officescan.app.model.NormalizedPoint
import com.officescan.app.processing.BitmapUtils
import com.officescan.app.processing.DocumentProcessor
import com.officescan.app.processing.MarkupRenderer
import com.officescan.app.ui.components.InteractiveCropCanvas
import com.officescan.app.ui.theme.CardWhite
import com.officescan.app.ui.theme.DividerLight
import com.officescan.app.ui.theme.PrimaryBlue
import com.officescan.app.ui.theme.SurfaceBg
import com.officescan.app.ui.theme.TextPrimary
import com.officescan.app.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class IdSide(val title: String) {
    FRONT("人像面（正面）"),
    BACK("国徽面（反面）")
}

private data class IdSideData(
    val sourceBitmap: Bitmap,
    val corners: DocumentCorners,
    val cardBitmap: Bitmap
)

/**
 * 身份证正反面拼到同一页标准 A4 界面：
 * 支持分别拍照或相册导入正反两面 -> 自动切边拉直（可随时微调四角）-> 一键合成 A4 保存为项目。
 */
@Composable
fun IdCardScreen(
    onBack: () -> Unit,
    onConfirmA4: (Bitmap) -> Unit,
    onError: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var frontSide by remember { mutableStateOf<IdSideData?>(null) }
    var backSide by remember { mutableStateOf<IdSideData?>(null) }
    var filterMode by remember { mutableStateOf(FilterMode.COLOR_ENHANCED) }
    var realPhysicalScale by remember { mutableStateOf(true) }
    var a4Preview by remember { mutableStateOf<Bitmap?>(null) }
    var isWorking by remember { mutableStateOf(false) }

    var capturingSide by remember { mutableStateOf<IdSide?>(null) }
    var croppingSide by remember { mutableStateOf<IdSide?>(null) }
    var pendingGallerySide by remember { mutableStateOf(IdSide.FRONT) }

    fun processRawBitmapForSide(side: IdSide, sourceBmp: Bitmap) {
        scope.launch {
            isWorking = true
            try {
                val sideData = withContext(Dispatchers.Default) {
                    val detected = DocumentProcessor.detectDocumentCornersOrNull(sourceBmp, fastMode = false)
                        ?: defaultIdCardCorners(sourceBmp.width, sourceBmp.height)
                    val warped = MarkupRenderer.warpIdCardSide(sourceBmp, detected)
                    IdSideData(sourceBmp, detected, warped)
                }
                if (side == IdSide.FRONT) frontSide = sideData else backSide = sideData
            } catch (t: Throwable) {
                onError("处理身份证图片失败：${t.message ?: "请重试"}")
            } finally {
                isWorking = false
            }
        }
    }

    val singleGalleryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isWorking = true
            try {
                val bmp = withContext(Dispatchers.Default) {
                    val tmpFile = File(BitmapUtils.getCapturesDir(context), "id_${System.currentTimeMillis()}.jpg")
                    val saved = BitmapUtils.copyAndNormalizeUri(context, uri, tmpFile) ?: error("图片读取失败")
                    val decoded = BitmapUtils.decodeSampledBitmap(saved.absolutePath, 1800) ?: error("图片解码失败")
                    saved.delete()
                    decoded
                }
                processRawBitmapForSide(pendingGallerySide, bmp)
            } catch (t: Throwable) {
                isWorking = false
                onError("导入失败：${t.message ?: "请重试"}")
            }
        }
    }

    // 当正反两面都就绪或风格/尺寸切换时，自动合成 A4 预览
    LaunchedEffect(frontSide, backSide, filterMode, realPhysicalScale) {
        val f = frontSide ?: run { a4Preview = null; return@LaunchedEffect }
        val b = backSide ?: run { a4Preview = null; return@LaunchedEffect }
        isWorking = true
        try {
            a4Preview = withContext(Dispatchers.Default) {
                MarkupRenderer.composeIdCardA4(
                    frontRaw = f.cardBitmap,
                    backRaw = b.cardBitmap,
                    filterMode = filterMode,
                    realPhysicalScale = realPhysicalScale
                )
            }
        } finally {
            isWorking = false
        }
    }

    // 子界面 1：身份证专用引导框拍照
    val activeCapture = capturingSide
    if (activeCapture != null) {
        IdCardCameraOverlay(
            side = activeCapture,
            onClose = { capturingSide = null },
            onCaptured = { file ->
                capturingSide = null
                scope.launch {
                    isWorking = true
                    try {
                        val bmp = withContext(Dispatchers.Default) {
                            val outFile = File(BitmapUtils.getCapturesDir(context), "id_norm_${System.currentTimeMillis()}.jpg")
                            val saved = BitmapUtils.normalizeImageFile(file, outFile) ?: error("照片读取失败")
                            file.delete()
                            val decoded = BitmapUtils.decodeSampledBitmap(saved.absolutePath, 1800) ?: error("解码失败")
                            saved.delete()
                            decoded
                        }
                        processRawBitmapForSide(activeCapture, bmp)
                    } catch (t: Throwable) {
                        isWorking = false
                        onError("拍照处理失败：${t.message ?: "请重试"}")
                    }
                }
            },
            onError = { msg ->
                capturingSide = null
                onError(msg)
            }
        )
        return
    }

    // 子界面 2：手动微调单面四角
    val activeCrop = croppingSide
    val activeCropData = if (activeCrop == IdSide.FRONT) frontSide else if (activeCrop == IdSide.BACK) backSide else null
    if (activeCrop != null && activeCropData != null) {
        var editingCorners by remember(activeCropData) { mutableStateOf(activeCropData.corners) }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF12151C))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1B202B))
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { croppingSide = null }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = Color.White)
                }
                Text(
                    text = "微调${activeCrop.title}边角",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(12.dp)
            ) {
                InteractiveCropCanvas(
                    bitmap = activeCropData.sourceBitmap,
                    corners = editingCorners,
                    onCornersChange = { editingCorners = it },
                    modifier = Modifier.fillMaxSize()
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1B202B))
                    .navigationBarsPadding()
                    .padding(16.dp)
            ) {
                Button(
                    onClick = {
                        val cornersToApply = editingCorners
                        croppingSide = null
                        scope.launch {
                            isWorking = true
                            val warped = withContext(Dispatchers.Default) {
                                MarkupRenderer.warpIdCardSide(activeCropData.sourceBitmap, cornersToApply)
                            }
                            val updated = activeCropData.copy(corners = cornersToApply, cardBitmap = warped)
                            if (activeCrop == IdSide.FRONT) frontSide = updated else backSide = updated
                            isWorking = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Text("确认裁切", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        return
    }

    // 主界面：身份证正反面录入 + A4 合成预览
    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(SurfaceBg)
        ) {
            Surface(color = CardWhite, shadowElevation = 1.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回",
                            tint = TextPrimary
                        )
                    }
                    Text(
                        text = "身份证正反面拼 A4",
                        color = TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 正反面双卡槽
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    IdSlotCard(
                        side = IdSide.FRONT,
                        data = frontSide,
                        onCapture = { capturingSide = IdSide.FRONT },
                        onPickGallery = {
                            pendingGallerySide = IdSide.FRONT
                            singleGalleryPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onAdjustCrop = { croppingSide = IdSide.FRONT },
                        modifier = Modifier.weight(1f)
                    )
                    IdSlotCard(
                        side = IdSide.BACK,
                        data = backSide,
                        onCapture = { capturingSide = IdSide.BACK },
                        onPickGallery = {
                            pendingGallerySide = IdSide.BACK
                            singleGalleryPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onAdjustCrop = { croppingSide = IdSide.BACK },
                        modifier = Modifier.weight(1f)
                    )
                }

                // 合成后的 A4 效果实时预览
                val preview = a4Preview
                if (preview != null && !preview.isRecycled) {
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = CardWhite),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "A4 拼图实时预览",
                                color = TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )

                            val img = remember(preview) { preview.asImageBitmap() }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFFE8ECF2))
                                    .padding(12.dp)
                            ) {
                                Image(
                                    bitmap = img,
                                    contentDescription = "身份证 A4 合成预览",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxWidth(0.76f)
                                        .aspectRatio(210f / 297f)
                                )
                            }

                            // 风格选项
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf(
                                    FilterMode.COLOR_ENHANCED to "彩色去阴影",
                                    FilterMode.BW_SHARP to "黑白复印风",
                                    FilterMode.ORIGINAL to "原图"
                                ).forEach { (mode, label) ->
                                    val selected = filterMode == mode
                                    Surface(
                                        onClick = { filterMode = mode },
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (selected) PrimaryBlue else SurfaceBg,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (selected) Color.White else TextPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(vertical = 8.dp)
                                        )
                                    }
                                }
                            }

                            // 尺寸比例选项
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf(
                                    true to "1:1 真实打印尺寸",
                                    false to "放大排版更清晰"
                                ).forEach { (isReal, label) ->
                                    val selected = realPhysicalScale == isReal
                                    Surface(
                                        onClick = { realPhysicalScale = isReal },
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (selected) PrimaryBlue.copy(alpha = 0.12f) else SurfaceBg,
                                        border = BorderStroke(
                                            1.dp,
                                            if (selected) PrimaryBlue else DividerLight
                                        ),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (selected) PrimaryBlue else TextPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(vertical = 8.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = CardWhite),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "请分别拍摄或从相册选择身份证的「人像面」和「国徽面」，两面就绪后自动拼合成标准 A4 页面。\n保存后还支持添加“仅限办理XX使用”日期水印、马赛克或导出为 PDF/图片。",
                            color = TextSecondary,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            }

            // 底部保存按钮
            Surface(color = CardWhite, shadowElevation = 8.dp) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Button(
                        onClick = { a4Preview?.let(onConfirmA4) },
                        enabled = a4Preview != null && !isWorking,
                        colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (a4Preview != null) "生成 A4 项目（可加水印/导出）" else "请先录入身份证正反两面",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        if (isWorking) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.4f))
            ) {
                Surface(color = Color.White, shape = RoundedCornerShape(14.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            color = PrimaryBlue,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("正在处理证件画面...", color = TextPrimary, fontSize = 14.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun IdSlotCard(
    side: IdSide,
    data: IdSideData?,
    onCapture: () -> Unit,
    onPickGallery: () -> Unit,
    onAdjustCrop: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = CardWhite),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = side.title,
                    color = TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (data != null) {
                    Icon(
                        imageVector = Icons.Rounded.Crop,
                        contentDescription = "微调边角",
                        tint = PrimaryBlue,
                        modifier = Modifier
                            .size(20.dp)
                            .clickable(onClick = onAdjustCrop)
                    )
                }
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1.585f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFFEEF1F6))
                    .clickable(onClick = onCapture)
            ) {
                if (data != null && !data.cardBitmap.isRecycled) {
                    val img = remember(data.cardBitmap) { data.cardBitmap.asImageBitmap() }
                    Image(
                        bitmap = img,
                        contentDescription = side.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Rounded.CameraAlt,
                            contentDescription = null,
                            tint = PrimaryBlue,
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(Modifier.height(4.dp))
                        Text("点击拍摄", color = TextSecondary, fontSize = 11.sp)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    onClick = onCapture,
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                ) {
                    Text(if (data == null) "拍照" else "重拍", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = onPickGallery,
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                ) {
                    Text("相册", fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun IdCardCameraOverlay(
    side: IdSide,
    onClose: () -> Unit,
    onCaptured: (File) -> Unit,
    onError: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { hasPerm = it }

    LaunchedEffect(Unit) {
        if (!hasPerm) permLauncher.launch(Manifest.permission.CAMERA)
    }

    if (!hasPerm) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF12151C))
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text("需要相机权限以拍摄身份证", color = Color.White, fontSize = 16.sp)
            Spacer(Modifier.height(16.dp))
            Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                Text("授予权限")
            }
            Spacer(Modifier.height(8.dp))
            Surface(onClick = onClose, color = Color.Transparent) {
                Text("返回", color = Color.White.copy(alpha = 0.7f), modifier = Modifier.padding(10.dp))
            }
        }
        return
    }

    var torchOn by remember { mutableStateOf(false) }
    var isCapturing by remember { mutableStateOf(false) }
    var cameraRef by remember { mutableStateOf<Camera?>(null) }
    var imageCaptureRef by remember { mutableStateOf<ImageCapture?>(null) }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    LaunchedEffect(torchOn, cameraRef) {
        cameraRef?.cameraControl?.enableTorch(torchOn)
    }

    DisposableEffect(lifecycleOwner) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val executor = ContextCompat.getMainExecutor(context)
        var boundProvider: ProcessCameraProvider? = null

        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()

        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                boundProvider = provider
                val preview = Preview.Builder().setResolutionSelector(selector).build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setResolutionSelector(selector)
                    .build()
                provider.unbindAll()
                cameraRef = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture
                )
                imageCaptureRef = capture
            } catch (t: Throwable) {
                onError("相机启动失败：${t.message ?: "请检查权限"}")
            }
        }, executor)

        onDispose {
            cameraRef?.cameraControl?.enableTorch(false)
            boundProvider?.unbindAll()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(
                onClick = onClose,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.14f))
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = Color.White)
            }
            Surface(color = PrimaryBlue, shape = RoundedCornerShape(18.dp)) {
                Text(
                    text = "请对准身份证：${side.title}",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
            IconButton(
                onClick = { torchOn = !torchOn },
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (torchOn) PrimaryBlue else Color.White.copy(alpha = 0.14f))
            ) {
                Icon(
                    imageVector = if (torchOn) Icons.Rounded.FlashlightOn else Icons.Rounded.FlashOff,
                    contentDescription = "补光灯",
                    tint = Color.White
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            Canvas(modifier = Modifier.fillMaxSize()) {
                val frameW = size.width * 0.84f
                val frameH = frameW / 1.585f
                val left = (size.width - frameW) / 2f
                val top = (size.height - frameH) / 2f
                drawRoundRect(
                    color = Color(0xFF00E676),
                    topLeft = Offset(left, top),
                    size = Size(frameW, frameH),
                    cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx()),
                    style = Stroke(width = 2.5.dp.toPx())
                )
            }
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(vertical = 22.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(74.dp)
                    .clip(CircleShape)
                    .border(4.dp, Color.White, CircleShape)
                    .clickable(enabled = !isCapturing) {
                        val capture = imageCaptureRef ?: return@clickable
                        isCapturing = true
                        val file = File(BitmapUtils.getCapturesDir(context), "id_cap_${System.currentTimeMillis()}.jpg")
                        capture.takePicture(
                            ImageCapture.OutputFileOptions.Builder(file).build(),
                            ContextCompat.getMainExecutor(context),
                            object : ImageCapture.OnImageSavedCallback {
                                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                                    isCapturing = false
                                    onCaptured(file)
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
                    CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp, modifier = Modifier.size(28.dp))
                } else {
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                    )
                }
            }
        }
    }
}

private fun defaultIdCardCorners(width: Int, height: Int): DocumentCorners {
    // 默认居中 1.585:1 身份证框，方便即便在白桌上也一步裁切到位
    val boxW = 0.84f
    val aspect = width.toFloat() / height.toFloat().coerceAtLeast(1f)
    val boxH = (boxW * aspect / 1.585f).coerceIn(0.25f, 0.82f)
    val left = (1f - boxW) / 2f
    val top = (1f - boxH) / 2f
    return DocumentCorners(
        topLeft = NormalizedPoint(left, top),
        topRight = NormalizedPoint(left + boxW, top),
        bottomRight = NormalizedPoint(left + boxW, top + boxH),
        bottomLeft = NormalizedPoint(left, top + boxH)
    )
}
