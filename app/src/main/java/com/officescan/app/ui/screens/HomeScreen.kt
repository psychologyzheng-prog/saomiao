package com.officescan.app.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.RotateRight
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.officescan.app.model.ExportFormat
import com.officescan.app.model.FilterMode
import com.officescan.app.model.PdfQuality
import com.officescan.app.model.ScanDocument
import com.officescan.app.model.ScanPage
import com.officescan.app.model.WatermarkConfig
import com.officescan.app.model.WatermarkStyle
import com.officescan.app.processing.BitmapUtils
import com.officescan.app.processing.ImageExportResult
import com.officescan.app.processing.PdfExportResult
import com.officescan.app.ui.theme.CardWhite
import com.officescan.app.ui.theme.DangerRed
import com.officescan.app.ui.theme.DividerLight
import com.officescan.app.ui.theme.PrimaryBlue
import com.officescan.app.ui.theme.SurfaceBg
import com.officescan.app.ui.theme.TextPrimary
import com.officescan.app.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * 单个文档项目详情页：管理该项目的全部扫描页，并支持独立导出（无水印或带日期水印）PDF。
 */
@Composable
fun DocumentDetailScreen(
    document: ScanDocument,
    defaultWatermarkDate: String,
    exportResult: PdfExportResult?,
    imageExportResult: ImageExportResult?,
    onBackToProjects: () -> Unit,
    onRenameDocument: (String) -> Unit,
    onAddByCamera: () -> Unit,
    onAddByGallery: () -> Unit,
    onEditPage: (ScanPage) -> Unit,
    onRotatePage: (String) -> Unit,
    onMovePage: (Int, Int) -> Unit,
    onDeletePage: (String) -> Unit,
    onApplyFilterToAll: (FilterMode) -> Unit,
    onExport: (ExportFormat, String, PdfQuality, WatermarkConfig) -> Unit,
    onDismissExportResult: () -> Unit
) {
    val context = LocalContext.current
    var showExportDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showBatchFilterDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SurfaceBg)
    ) {
        // 顶部栏：返回项目列表 + 可点击重命名的项目名
        Surface(
            color = CardWhite,
            shadowElevation = 1.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBackToProjects) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回项目列表",
                        tint = TextPrimary
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { showRenameDialog = true }
                        .padding(horizontal = 4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = document.title,
                            color = TextPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            Icons.Rounded.Edit,
                            contentDescription = "修改项目名",
                            tint = TextSecondary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    Text(
                        text = "共 ${document.pages.size} 页 · 点击页面可批注/打码/调边",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }

                if (document.pages.size >= 2) {
                    TextButton(onClick = { showBatchFilterDialog = true }) {
                        Icon(
                            Icons.Rounded.AutoFixHigh,
                            contentDescription = "统一滤镜",
                            tint = PrimaryBlue,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text("统一滤镜", color = PrimaryBlue, fontSize = 13.sp)
                    }
                }
            }
        }

        // 页面网格
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            itemsIndexed(document.pages, key = { _, page -> page.id }) { index, page ->
                ScanPageCard(
                    page = page,
                    index = index,
                    total = document.pages.size,
                    onClick = { onEditPage(page) },
                    onMoveLeft = { onMovePage(index, -1) },
                    onMoveRight = { onMovePage(index, 1) },
                    onRotate = { onRotatePage(page.id) },
                    onDelete = { onDeletePage(page.id) }
                )
            }
        }

        // 底部固定操作栏
        Surface(
            color = CardWhite,
            shadowElevation = 8.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onAddByCamera,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(48.dp)
                ) {
                    Icon(Icons.Rounded.CameraAlt, contentDescription = "加拍", modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("加拍", fontSize = 14.sp)
                }

                OutlinedButton(
                    onClick = onAddByGallery,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(48.dp)
                ) {
                    Icon(Icons.Rounded.PhotoLibrary, contentDescription = "相册", modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("相册", fontSize = 14.sp)
                }

                Button(
                    onClick = { showExportDialog = true },
                    colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    Icon(Icons.Rounded.PictureAsPdf, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("导出 PDF/图片", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    if (showRenameDialog) {
        RenameDocumentDialog(
            initialTitle = document.title,
            onDismiss = { showRenameDialog = false },
            onConfirm = { newTitle ->
                showRenameDialog = false
                onRenameDocument(newTitle)
            }
        )
    }

    if (showBatchFilterDialog) {
        AlertDialog(
            onDismissRequest = { showBatchFilterDialog = false },
            title = { Text("全部页面统一应用滤镜", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "将对当前项目的全部 ${document.pages.size} 页生效（保留手写批注与马赛克）。",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    FilterMode.entries.forEach { mode ->
                        Surface(
                            onClick = {
                                showBatchFilterDialog = false
                                onApplyFilterToAll(mode)
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = SurfaceBg,
                            border = BorderStroke(1.dp, DividerLight),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                                Text(mode.label, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text(mode.description, color = TextSecondary, fontSize = 11.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBatchFilterDialog = false }) {
                    Text("取消")
                }
            }
        )
    }

    if (showExportDialog) {
        ExportDocumentDialog(
            initialName = document.title,
            defaultWatermarkDate = defaultWatermarkDate,
            pageCount = document.pages.size,
            onDismiss = { showExportDialog = false },
            onConfirm = { format, name, quality, watermark ->
                showExportDialog = false
                onExport(format, name, quality, watermark)
            }
        )
    }

    if (exportResult != null) {
        ExportSuccessDialog(
            result = exportResult,
            onDismiss = onDismissExportResult,
            onShare = {
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, exportResult.shareUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(shareIntent, "分享 PDF"))
            },
            onOpen = {
                val openIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(exportResult.shareUri, "application/pdf")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching {
                    context.startActivity(Intent.createChooser(openIntent, "打开 PDF"))
                }
            }
        )
    }

    if (imageExportResult != null) {
        ImageExportSuccessDialog(
            result = imageExportResult,
            onDismiss = onDismissExportResult,
            onShare = {
                val uris = imageExportResult.shareUris
                if (uris.size == 1) {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/jpeg"
                        putExtra(Intent.EXTRA_STREAM, uris.first())
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "分享图片"))
                } else if (uris.size > 1) {
                    val shareIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "image/jpeg"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "分享全部图片"))
                }
            }
        )
    }
}

@Composable
private fun ScanPageCard(
    page: ScanPage,
    index: Int,
    total: Int,
    onClick: () -> Unit,
    onMoveLeft: () -> Unit,
    onMoveRight: () -> Unit,
    onRotate: () -> Unit,
    onDelete: () -> Unit
) {
    val thumbBitmap by produceState<Bitmap?>(initialValue = null, page.processedPath, page.version) {
        value = withContext(Dispatchers.IO) {
            BitmapUtils.decodeSampledBitmap(page.processedPath, maxDimension = 640)
        }
    }

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = CardWhite),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.72f)
                    .background(Color(0xFFECEFF4))
                    .clickable(onClick = onClick)
            ) {
                val bmp = thumbBitmap
                if (bmp != null && !bmp.isRecycled) {
                    val img = remember(bmp) { bmp.asImageBitmap() }
                    Image(
                        bitmap = img,
                        contentDescription = "第 ${index + 1} 页",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(6.dp)
                    )
                }

                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                ) {
                    Text(
                        text = "第 ${index + 1} 页",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }

                Surface(
                    color = CardWhite.copy(alpha = 0.9f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                ) {
                    Text(
                        text = page.filterMode.label,
                        color = TextSecondary,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            HorizontalDivider(color = DividerLight, thickness = 0.5.dp)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (total > 1) {
                    IconButton(
                        onClick = onMoveLeft,
                        enabled = index > 0,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            Icons.Rounded.ChevronLeft,
                            contentDescription = "前移",
                            tint = if (index > 0) TextSecondary else DividerLight,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(
                        onClick = onMoveRight,
                        enabled = index < total - 1,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = "后移",
                            tint = if (index < total - 1) TextSecondary else DividerLight,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                IconButton(onClick = onRotate, modifier = Modifier.size(34.dp)) {
                    Icon(
                        Icons.Rounded.RotateRight,
                        contentDescription = "旋转",
                        tint = TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = "删除",
                        tint = DangerRed.copy(alpha = 0.85f),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ExportDocumentDialog(
    initialName: String,
    defaultWatermarkDate: String,
    pageCount: Int,
    onDismiss: () -> Unit,
    onConfirm: (ExportFormat, String, PdfQuality, WatermarkConfig) -> Unit
) {
    var selectedFormat by remember { mutableStateOf(ExportFormat.PDF) }
    var fileName by remember { mutableStateOf(initialName) }
    var selectedQuality by remember { mutableStateOf(PdfQuality.HIGH) }
    var enableWatermark by remember { mutableStateOf(false) }
    var watermarkText by remember { mutableStateOf(defaultWatermarkDate) }
    var watermarkStyle by remember { mutableStateOf(WatermarkStyle.BOTTOM_RIGHT) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "导出文档（共 $pageCount 页）",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                // 导出格式选择：PDF 或 图片
                Text("导出格式", color = TextSecondary, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ExportFormat.entries.forEach { format ->
                        val selected = selectedFormat == format
                        Surface(
                            onClick = { selectedFormat = format },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) PrimaryBlue else SurfaceBg,
                            border = BorderStroke(1.dp, if (selected) PrimaryBlue else DividerLight),
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                                modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp)
                            ) {
                                Icon(
                                    imageVector = if (format == ExportFormat.PDF) {
                                        Icons.Rounded.PictureAsPdf
                                    } else {
                                        Icons.Rounded.Image
                                    },
                                    contentDescription = null,
                                    tint = if (selected) Color.White else TextPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = format.label,
                                    color = if (selected) Color.White else TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    label = { Text("文件名") },
                    suffix = { Text(if (selectedFormat == ExportFormat.PDF) ".pdf" else ".jpg") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(14.dp))
                Text("清晰度档位", color = TextSecondary, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))

                PdfQuality.entries.forEach { quality ->
                    val selected = selectedQuality == quality
                    Surface(
                        onClick = { selectedQuality = quality },
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) PrimaryBlue.copy(alpha = 0.08f) else SurfaceBg,
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (selected) PrimaryBlue else DividerLight
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                    ) {
                        Text(
                            text = quality.label,
                            color = if (selected) PrimaryBlue else TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = DividerLight)
                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "添加日期/用途水印",
                            color = TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (enableWatermark) "已开启，将打印到每一页" else "关闭即导出纯净无水印版",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Switch(
                        checked = enableWatermark,
                        onCheckedChange = { enableWatermark = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = PrimaryBlue)
                    )
                }

                if (enableWatermark) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = watermarkText,
                        onValueChange = { watermarkText = it },
                        label = { Text("水印内容（可自由编辑）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    // 常用办公水印快捷一键填入
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            "仅日期" to defaultWatermarkDate,
                            "内部归档" to "$defaultWatermarkDate 仅限内部归档",
                            "办理业务" to "$defaultWatermarkDate 仅限办理业务使用"
                        ).forEach { (chipLabel, presetText) ->
                            Surface(
                                onClick = { watermarkText = presetText },
                                shape = RoundedCornerShape(8.dp),
                                color = PrimaryBlue.copy(alpha = 0.08f),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = chipLabel,
                                    color = PrimaryBlue,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        WatermarkStyle.entries.forEach { style ->
                            val selected = watermarkStyle == style
                            Surface(
                                onClick = { watermarkStyle = style },
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) PrimaryBlue.copy(alpha = 0.08f) else SurfaceBg,
                                border = BorderStroke(
                                    width = 1.dp,
                                    color = if (selected) PrimaryBlue else DividerLight
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = style.label,
                                    color = if (selected) PrimaryBlue else TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(
                        selectedFormat,
                        fileName,
                        selectedQuality,
                        WatermarkConfig(
                            enabled = enableWatermark,
                            text = watermarkText,
                            style = watermarkStyle
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(if (selectedFormat == ExportFormat.PDF) "生成 PDF" else "保存图片")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

@Composable
private fun ImageExportSuccessDialog(
    result: ImageExportResult,
    onDismiss: () -> Unit,
    onShare: () -> Unit
) {
    val sizeText = remember(result.totalSizeBytes) { formatFileSize(result.totalSizeBytes) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (result.hasWatermark) "图片已保存（含水印）" else "图片已保存（无水印）",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("导出数量：共 ${result.pageCount} 张 JPG 图片", fontSize = 14.sp, color = TextPrimary)
                Text("总大小：$sizeText", fontSize = 14.sp, color = TextSecondary)
                Text("保存位置：${result.displayLocation}", fontSize = 13.sp, color = TextSecondary)
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = onShare,
                    colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("分享图片（微信/钉钉等）", fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("完成")
            }
        }
    )
}

@Composable
private fun ExportSuccessDialog(
    result: PdfExportResult,
    onDismiss: () -> Unit,
    onShare: () -> Unit,
    onOpen: () -> Unit
) {
    val sizeText = remember(result.fileSizeBytes) { formatFileSize(result.fileSizeBytes) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (result.hasWatermark) "PDF 已生成（含日期水印）" else "PDF 已生成（无水印）",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("文件名：${result.fileName}", fontSize = 14.sp, color = TextPrimary)
                Text("文件大小：$sizeText", fontSize = 14.sp, color = TextSecondary)
                Text("保存位置：${result.displayLocation}", fontSize = 13.sp, color = TextSecondary)
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onOpen,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("预览", fontSize = 13.sp)
                    }
                    Button(
                        onClick = onShare,
                        colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("分享发送", fontSize = 13.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("完成")
            }
        }
    )
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.getDefault(), "%.2f MB", bytes / (1024.0 * 1024.0))
    }
}
