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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.officescan.app.model.PdfQuality
import com.officescan.app.model.ScanPage
import com.officescan.app.processing.BitmapUtils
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

@Composable
fun HomeScreen(
    pages: List<ScanPage>,
    defaultFileName: () -> String,
    exportResult: PdfExportResult?,
    onStartCamera: () -> Unit,
    onPickFromGallery: () -> Unit,
    onEditPage: (ScanPage) -> Unit,
    onRotatePage: (String) -> Unit,
    onMovePage: (Int, Int) -> Unit,
    onDeletePage: (String) -> Unit,
    onClearAll: () -> Unit,
    onExportPdf: (String, PdfQuality) -> Unit,
    onDismissExportResult: () -> Unit
) {
    val context = LocalContext.current
    var showExportDialog by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SurfaceBg)
    ) {
        // 顶部栏
        Surface(
            color = CardWhite,
            shadowElevation = 1.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "简扫PDF",
                    color = TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                if (pages.isNotEmpty()) {
                    Spacer(Modifier.width(10.dp))
                    Surface(
                        color = PrimaryBlue.copy(alpha = 0.1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = "共 ${pages.size} 页",
                            color = PrimaryBlue,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                if (pages.isNotEmpty()) {
                    TextButton(onClick = { showClearConfirm = true }) {
                        Text("清空", color = TextSecondary, fontSize = 14.sp)
                    }
                }
            }
        }

        // 主体区域
        if (pages.isEmpty()) {
            EmptyHomeContent(
                onStartCamera = onStartCamera,
                onPickFromGallery = onPickFromGallery,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                itemsIndexed(pages, key = { _, page -> page.id }) { index, page ->
                    ScanPageCard(
                        page = page,
                        index = index,
                        total = pages.size,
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
                        onClick = onStartCamera,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.height(48.dp)
                    ) {
                        Icon(Icons.Rounded.CameraAlt, contentDescription = "加拍", modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("加拍", fontSize = 14.sp)
                    }

                    OutlinedButton(
                        onClick = onPickFromGallery,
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
                        Text("导出 PDF", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空当前文档？") },
            text = { Text("将移除当前列表中的 ${pages.size} 页扫描记录，不会影响已导出的 PDF 文件。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearAll()
                    }
                ) {
                    Text("确认清空", color = DangerRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }

    if (showExportDialog) {
        ExportPdfDialog(
            initialName = remember(showExportDialog) { defaultFileName() },
            pageCount = pages.size,
            onDismiss = { showExportDialog = false },
            onConfirm = { name, quality ->
                showExportDialog = false
                onExportPdf(name, quality)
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
                context.startActivity(Intent.createChooser(shareIntent, "分享无水印 PDF"))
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
}

@Composable
private fun EmptyHomeContent(
    onStartCamera: () -> Unit,
    onPickFromGallery: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(84.dp)
                .clip(CircleShape)
                .background(PrimaryBlue.copy(alpha = 0.1f))
        ) {
            Icon(
                imageVector = Icons.Rounded.PictureAsPdf,
                contentDescription = null,
                tint = PrimaryBlue,
                modifier = Modifier.size(42.dp)
            )
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = "开始扫描办公文件",
            color = TextPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "纯离线处理 · 自动切边去阴影 · 保留红公章\n一键导出无水印标准 A4 PDF",
            color = TextSecondary,
            fontSize = 14.sp,
            lineHeight = 21.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(34.dp))

        Button(
            onClick = onStartCamera,
            colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
        ) {
            Icon(Icons.Rounded.CameraAlt, contentDescription = null, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(8.dp))
            Text("拍照扫描", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }

        Spacer(Modifier.height(14.dp))

        OutlinedButton(
            onClick = onPickFromGallery,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, DividerLight),
            colors = ButtonDefaults.outlinedButtonColors(containerColor = CardWhite),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
        ) {
            Icon(
                Icons.Rounded.PhotoLibrary,
                contentDescription = null,
                tint = TextPrimary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("从相册导入（支持多选）", color = TextPrimary, fontSize = 15.sp)
        }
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

                // 页码标签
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

                // 滤镜标识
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
private fun ExportPdfDialog(
    initialName: String,
    pageCount: Int,
    onDismiss: () -> Unit,
    onConfirm: (String, PdfQuality) -> Unit
) {
    var fileName by remember { mutableStateOf(initialName) }
    var selectedQuality by remember { mutableStateOf(PdfQuality.HIGH) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "导出无水印 PDF（共 $pageCount 页）",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column {
                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    label = { Text("文件名") },
                    suffix = { Text(".pdf") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(14.dp))
                Text("清晰度档位", color = TextSecondary, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))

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
                            .padding(vertical = 4.dp)
                    ) {
                        Text(
                            text = quality.label,
                            color = if (selected) PrimaryBlue else TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(fileName, selectedQuality) },
                colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("立即生成")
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
            Text("PDF 已生成（无水印）", fontWeight = FontWeight.Bold)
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
