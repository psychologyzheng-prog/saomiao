package com.officescan.app.ui.screens

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.RotateRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.FilterMode
import com.officescan.app.ui.components.InteractiveCropCanvas
import com.officescan.app.ui.theme.DangerRed
import com.officescan.app.ui.theme.PrimaryBlue
import com.officescan.app.viewmodel.EditorState
import com.officescan.app.viewmodel.EditorStep

private val EditorDarkBg = Color(0xFF12151C)
private val EditorBarBg = Color(0xFF1B202B)

@Composable
fun EditorScreen(
    editor: EditorState,
    onUpdateCorners: (DocumentCorners) -> Unit,
    onAutoDetectCorners: () -> Unit,
    onFullImageCorners: () -> Unit,
    onProceedToEnhance: () -> Unit,
    onBackToCrop: () -> Unit,
    onSelectFilter: (FilterMode) -> Unit,
    onRotate: () -> Unit,
    onOpenAnnotate: () -> Unit,
    onSave: (continueShooting: Boolean) -> Unit,
    onBack: () -> Unit,
    onDismissDiscard: () -> Unit,
    onConfirmDiscard: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EditorDarkBg)
    ) {
        // 顶部工具栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(EditorBarBg)
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = Color.White
                )
            }

            Text(
                text = if (editor.step == EditorStep.CROP) "拖动四角对齐" else "强化预览",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )

            if (editor.step == EditorStep.CROP) {
                TopSmallAction(
                    icon = Icons.Rounded.AutoFixHigh,
                    label = "自动",
                    onClick = onAutoDetectCorners
                )
                Spacer(Modifier.width(4.dp))
                TopSmallAction(
                    icon = Icons.Rounded.Fullscreen,
                    label = "全图",
                    onClick = onFullImageCorners
                )
            } else {
                TopSmallAction(
                    icon = Icons.Rounded.Brush,
                    label = if (editor.markups.isNotEmpty()) "标注(${editor.markups.size})" else "批注/打码",
                    onClick = onOpenAnnotate
                )
                TopSmallAction(
                    icon = Icons.Rounded.Crop,
                    label = "调边",
                    onClick = onBackToCrop
                )
                TopSmallAction(
                    icon = Icons.Rounded.RotateRight,
                    label = "旋转",
                    onClick = onRotate
                )
            }
        }

        // 中间画布区域
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            if (editor.step == EditorStep.CROP) {
                val orig = editor.originalBitmap
                if (orig != null && !orig.isRecycled) {
                    InteractiveCropCanvas(
                        bitmap = orig,
                        corners = editor.corners,
                        onCornersChange = onUpdateCorners,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                val preview = editor.previewBitmap
                if (preview != null && !preview.isRecycled) {
                    val img = remember(preview) { preview.asImageBitmap() }
                    Image(
                        bitmap = img,
                        contentDescription = "强化预览",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            if (editor.isProcessing) {
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("正在优化画面...", color = Color.White, fontSize = 13.sp)
                    }
                }
            }
        }

        // 底部操作栏
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(EditorBarBg)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            if (editor.step == EditorStep.CROP) {
                Text(
                    text = "提示：按住任意蓝点拖动时，顶部会自动显示局部放大镜",
                    color = Color.White.copy(alpha = 0.68f),
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = onProceedToEnhance,
                    colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Text("拉直并强化画面", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            } else {
                // 四档办公画面强化滤镜选择
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterMode.entries.forEach { mode ->
                        val selected = editor.filterMode == mode
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (selected) PrimaryBlue else Color.White.copy(alpha = 0.08f)
                                )
                                .border(
                                    width = 1.dp,
                                    color = if (selected) PrimaryBlue else Color.White.copy(alpha = 0.16f),
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable { onSelectFilter(mode) }
                                .padding(vertical = 10.dp)
                        ) {
                            Text(
                                text = mode.label,
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    text = editor.filterMode.description,
                    color = Color.White.copy(alpha = 0.68f),
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(14.dp))

                if (editor.fromCamera && editor.existingPageId == null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onSave(true) },
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                SolidColor(Color.White.copy(alpha = 0.4f))
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Icon(
                                Icons.Rounded.CameraAlt,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("保存并拍下一页", color = Color.White, fontSize = 14.sp)
                        }
                        Button(
                            onClick = { onSave(false) },
                            colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("保存完成", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                } else {
                    Button(
                        onClick = { onSave(false) },
                        colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Check,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("保存到文档", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    if (editor.showDiscardConfirm) {
        val isNewPage = editor.existingPageId == null
        AlertDialog(
            onDismissRequest = onDismissDiscard,
            title = {
                Text(if (isNewPage) "放弃当前扫描页？" else "放弃本次修改？")
            },
            text = {
                Text(
                    if (isNewPage) {
                        "当前扫描页尚未保存，退出后将丢弃本次照片与批注。"
                    } else {
                        "当前页面的裁切、滤镜或批注修改尚未保存，确定放弃吗？"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmDiscard) {
                    Text("放弃退出", color = DangerRed)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDiscard) {
                    Text("继续编辑")
                }
            }
        )
    }
}

@Composable
private fun TopSmallAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 8.dp)
    ) {
        Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, color = Color.White, fontSize = 13.sp)
    }
}
