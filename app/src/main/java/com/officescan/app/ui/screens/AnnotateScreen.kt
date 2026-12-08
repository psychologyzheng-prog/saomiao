package com.officescan.app.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Undo
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.officescan.app.model.MarkupStroke
import com.officescan.app.model.MarkupType
import com.officescan.app.model.NormalizedPoint
import com.officescan.app.processing.MarkupRenderer
import com.officescan.app.ui.theme.PrimaryBlue
import kotlin.math.min

private val AnnotateDarkBg = Color(0xFF12151C)
private val AnnotateBarBg = Color(0xFF1B202B)

private val PenColorOptions = listOf(
    "红笔" to 0xFFE53935.toInt(),
    "黑笔" to 0xFF1D2129.toInt(),
    "蓝笔" to 0xFF165DFF.toInt()
)

private val PenWidthOptions = listOf(
    "细" to 0.0045f,
    "中" to 0.0085f,
    "粗" to 0.015f
)

private val MosaicWidthOptions = listOf(
    "细" to 0.028f,
    "中" to 0.048f,
    "粗" to 0.075f
)

/**
 * 手写批注 & 真实像素马赛克画布界面。
 */
@Composable
fun AnnotateScreen(
    baseBitmap: Bitmap,
    initialMarkups: List<MarkupStroke>,
    onDraftChange: (List<MarkupStroke>) -> Unit = {},
    onConfirm: (List<MarkupStroke>) -> Unit,
    onCancel: () -> Unit
) {
    val imageBitmap = remember(baseBitmap) { baseBitmap.asImageBitmap() }
    val mosaicBitmap = remember(baseBitmap) { MarkupRenderer.createMosaicBitmap(baseBitmap) }

    DisposableEffect(mosaicBitmap) {
        onDispose {
            if (!mosaicBitmap.isRecycled) {
                mosaicBitmap.recycle()
            }
        }
    }

    var strokes by remember { mutableStateOf(initialMarkups) }
    var activeStroke by remember { mutableStateOf<MarkupStroke?>(null) }

    var toolType by remember { mutableStateOf(MarkupType.PEN) }
    var selectedColorArgb by remember { mutableIntStateOf(PenColorOptions.first().second) }
    var penWidth by remember { mutableFloatStateOf(PenWidthOptions[1].second) }
    var mosaicWidth by remember { mutableFloatStateOf(MosaicWidthOptions[1].second) }

    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val imageRect = remember(containerSize, baseBitmap.width, baseBitmap.height) {
        computeAnnotateFittedRect(
            containerW = containerSize.width.toFloat(),
            containerH = containerSize.height.toFloat(),
            imageW = baseBitmap.width.toFloat(),
            imageH = baseBitmap.height.toFloat()
        )
    }

    val latestTool by rememberUpdatedState(toolType)
    val latestColor by rememberUpdatedState(selectedColorArgb)
    val latestPenWidth by rememberUpdatedState(penWidth)
    val latestMosaicWidth by rememberUpdatedState(mosaicWidth)
    val latestOnDraftChange by rememberUpdatedState(onDraftChange)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AnnotateDarkBg)
    ) {
        // 顶部栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AnnotateBarBg)
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onCancel) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "取消",
                    tint = Color.White
                )
            }
            Text(
                text = "批注与马赛克",
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = {
                    if (strokes.isNotEmpty()) {
                        val next = strokes.dropLast(1)
                        strokes = next
                        onDraftChange(next)
                    }
                },
                enabled = strokes.isNotEmpty()
            ) {
                Icon(
                    imageVector = Icons.Rounded.Undo,
                    contentDescription = "撤销",
                    tint = if (strokes.isNotEmpty()) Color.White else Color.White.copy(alpha = 0.3f)
                )
            }
            IconButton(
                onClick = {
                    strokes = emptyList()
                    onDraftChange(emptyList())
                },
                enabled = strokes.isNotEmpty()
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "清空",
                    tint = if (strokes.isNotEmpty()) Color.White else Color.White.copy(alpha = 0.3f)
                )
            }
            Spacer(Modifier.width(4.dp))
            Button(
                onClick = { onConfirm(strokes) },
                colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("完成", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // 中间实时绘制画布
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 14.dp)
                .onSizeChanged { containerSize = it },
            contentAlignment = Alignment.Center
        ) {
            Image(
                bitmap = imageBitmap,
                contentDescription = "待标注文档",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(imageRect) {
                        // 使用底层指针事件零延迟落笔，彻底消除系统 touchSlop 导致的中文签字起笔漏划问题
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (imageRect.width <= 0f || imageRect.height <= 0f) return@awaitEachGesture
                            if (!imageRect.contains(down.position)) return@awaitEachGesture
                            down.consume()

                            fun toNorm(pos: androidx.compose.ui.geometry.Offset) = NormalizedPoint(
                                x = ((pos.x - imageRect.left) / imageRect.width).coerceIn(0f, 1f),
                                y = ((pos.y - imageRect.top) / imageRect.height).coerceIn(0f, 1f)
                            )

                            val tool = latestTool
                            var currentStroke = MarkupStroke(
                                type = tool,
                                colorArgb = latestColor,
                                widthFraction = if (tool == MarkupType.PEN) latestPenWidth else latestMosaicWidth,
                                points = listOf(toNorm(down.position))
                            )
                            activeStroke = currentStroke

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                change.consume()
                                val nextPt = toNorm(change.position)
                                val lastPt = currentStroke.points.last()
                                if (kotlin.math.hypot(nextPt.x - lastPt.x, nextPt.y - lastPt.y) > 0.002f) {
                                    currentStroke = currentStroke.copy(points = currentStroke.points + nextPt)
                                    activeStroke = currentStroke
                                }
                            }

                            val updatedStrokes = strokes + currentStroke
                            strokes = updatedStrokes
                            activeStroke = null
                            latestOnDraftChange(updatedStrokes)
                        }
                    }
            ) {
                if (imageRect.width <= 0f || imageRect.height <= 0f) return@Canvas
                val allStrokes = if (activeStroke != null) strokes + activeStroke!! else strokes
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    native.save()
                    native.clipRect(imageRect.left, imageRect.top, imageRect.right, imageRect.bottom)
                    MarkupRenderer.drawMarkupsOnCanvas(
                        canvas = native,
                        rectLeft = imageRect.left,
                        rectTop = imageRect.top,
                        rectWidth = imageRect.width,
                        rectHeight = imageRect.height,
                        strokes = allStrokes,
                        mosaicBitmap = mosaicBitmap
                    )
                    native.restore()
                }
            }
        }

        // 底部工具栏：模式切换 + 颜色/粗细调节
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(AnnotateBarBg)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 模式切换：手写批注 | 马赛克打码
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ToolModeChip(
                    selected = toolType == MarkupType.PEN,
                    icon = Icons.Rounded.Brush,
                    label = "手写批注",
                    onClick = { toolType = MarkupType.PEN },
                    modifier = Modifier.weight(1f)
                )
                ToolModeChip(
                    selected = toolType == MarkupType.MOSAIC,
                    icon = Icons.Rounded.BlurOn,
                    label = "马赛克打码",
                    onClick = { toolType = MarkupType.MOSAIC },
                    modifier = Modifier.weight(1f)
                )
            }

            if (toolType == MarkupType.PEN) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // 三种办公墨水颜色
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PenColorOptions.forEach { (_, argb) ->
                            val isSel = selectedColorArgb == argb
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .border(
                                        width = if (isSel) 2.5.dp else 1.dp,
                                        color = if (isSel) Color.White else Color.White.copy(alpha = 0.25f),
                                        shape = CircleShape
                                    )
                                    .clickable { selectedColorArgb = argb }
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(Color(argb))
                                )
                            }
                        }
                    }

                    // 三档笔迹粗细
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PenWidthOptions.forEach { (label, widthVal) ->
                            val isSel = penWidth == widthVal
                            WidthPill(
                                label = label,
                                selected = isSel,
                                onClick = { penWidth = widthVal }
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "涂抹即可像素打码隐藏敏感信息",
                        color = Color.White.copy(alpha = 0.72f),
                        fontSize = 12.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MosaicWidthOptions.forEach { (label, widthVal) ->
                            val isSel = mosaicWidth == widthVal
                            WidthPill(
                                label = label,
                                selected = isSel,
                                onClick = { mosaicWidth = widthVal }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolModeChip(
    selected: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) PrimaryBlue else Color.White.copy(alpha = 0.08f))
            .border(
                width = 1.dp,
                color = if (selected) PrimaryBlue else Color.White.copy(alpha = 0.16f),
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp)
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun WidthPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) PrimaryBlue else Color.White.copy(alpha = 0.10f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

private fun computeAnnotateFittedRect(
    containerW: Float,
    containerH: Float,
    imageW: Float,
    imageH: Float
): Rect {
    if (containerW <= 0f || containerH <= 0f || imageW <= 0f || imageH <= 0f) {
        return Rect.Zero
    }
    val scale = min(containerW / imageW, containerH / imageH)
    val fittedW = imageW * scale
    val fittedH = imageH * scale
    val left = (containerW - fittedW) / 2f
    val top = (containerH - fittedH) / 2f
    return Rect(left, top, left + fittedW, top + fittedH)
}
