package com.officescan.app.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.NormalizedPoint
import com.officescan.app.ui.theme.PrimaryBlue
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 交互式文档四角微调视图：
 * - 精准对齐原图显示区域
 * - 半透明压暗外部区域，突出纸张边界
 * - 拖拽任意角点时在顶部对侧自动弹出「高精度局部放大镜 + 十字准星」，完全不挡手指
 */
@Composable
fun InteractiveCropCanvas(
    bitmap: Bitmap,
    corners: DocumentCorners,
    onCornersChange: (DocumentCorners) -> Unit,
    modifier: Modifier = Modifier
) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var activeCornerIndex by remember { mutableIntStateOf(-1) }

    val latestCorners by rememberUpdatedState(corners)
    val latestOnChange by rememberUpdatedState(onCornersChange)

    val imageRect = remember(containerSize, bitmap.width, bitmap.height) {
        computeFittedRect(
            containerW = containerSize.width.toFloat(),
            containerH = containerSize.height.toFloat(),
            imageW = bitmap.width.toFloat(),
            imageH = bitmap.height.toFloat()
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
    ) {
        Image(
            bitmap = imageBitmap,
            contentDescription = "原图",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize()
        )

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(imageRect) {
                    detectDragGestures(
                        onDragStart = { startOffset ->
                            if (imageRect.width <= 0f || imageRect.height <= 0f) return@detectDragGestures
                            val screenPts = latestCorners.toList().map { normToScreen(it, imageRect) }
                            val touchRadiusPx = 44.dp.toPx()
                            var nearestIdx = -1
                            var nearestDist = Float.MAX_VALUE
                            screenPts.forEachIndexed { idx, pt ->
                                val dist = hypot(pt.x - startOffset.x, pt.y - startOffset.y)
                                if (dist < nearestDist && dist <= touchRadiusPx) {
                                    nearestDist = dist
                                    nearestIdx = idx
                                }
                            }
                            activeCornerIndex = nearestIdx
                        },
                        onDrag = { change, dragAmount ->
                            val idx = activeCornerIndex
                            if (idx == -1 || imageRect.width <= 0f || imageRect.height <= 0f) return@detectDragGestures
                            change.consume()
                            val currentNorm = latestCorners.toList()[idx]
                            val currentScreen = normToScreen(currentNorm, imageRect)
                            val nextScreen = Offset(
                                x = (currentScreen.x + dragAmount.x).coerceIn(imageRect.left, imageRect.right),
                                y = (currentScreen.y + dragAmount.y).coerceIn(imageRect.top, imageRect.bottom)
                            )
                            val nextNorm = NormalizedPoint(
                                x = (nextScreen.x - imageRect.left) / imageRect.width,
                                y = (nextScreen.y - imageRect.top) / imageRect.height
                            )
                            latestOnChange(latestCorners.updated(idx, nextNorm))
                        },
                        onDragEnd = { activeCornerIndex = -1 },
                        onDragCancel = { activeCornerIndex = -1 }
                    )
                }
        ) {
            if (imageRect.width <= 0f || imageRect.height <= 0f) return@Canvas

            val pts = corners.toList().map { normToScreen(it, imageRect) }
            val quadPath = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                lineTo(pts[1].x, pts[1].y)
                lineTo(pts[2].x, pts[2].y)
                lineTo(pts[3].x, pts[3].y)
                close()
            }

            // 裁切框外部压暗
            clipPath(quadPath, clipOp = ClipOp.Difference) {
                drawRect(
                    color = Color.Black.copy(alpha = 0.52f),
                    topLeft = Offset(imageRect.left, imageRect.top),
                    size = imageRect.size
                )
            }

            // 边界线
            drawPath(
                path = quadPath,
                color = PrimaryBlue,
                style = Stroke(width = 2.5.dp.toPx())
            )

            // 4 个拖拽手柄
            pts.forEachIndexed { idx, center ->
                val isSelected = idx == activeCornerIndex
                val outerRadius = if (isSelected) 16.dp.toPx() else 13.dp.toPx()
                val innerRadius = if (isSelected) 7.dp.toPx() else 5.5.dp.toPx()

                drawCircle(
                    color = Color.White,
                    radius = outerRadius,
                    center = center
                )
                drawCircle(
                    color = PrimaryBlue,
                    radius = outerRadius,
                    center = center,
                    style = Stroke(width = 2.5.dp.toPx())
                )
                drawCircle(
                    color = PrimaryBlue,
                    radius = innerRadius,
                    center = center
                )
            }

            // 拖拽时显示高精度局部放大镜
            if (activeCornerIndex in 0..3) {
                val activeNorm = corners.toList()[activeCornerIndex]
                val activeScreen = pts[activeCornerIndex]
                val loupeRadius = 56.dp.toPx()
                val margin = 18.dp.toPx()
                // 若手指在左半屏，放大镜放右上角；反之放左上角
                val loupeCenterX = if (activeScreen.x < size.width / 2f) {
                    size.width - loupeRadius - margin
                } else {
                    loupeRadius + margin
                }
                val loupeCenterY = loupeRadius + margin
                val loupeCenter = Offset(loupeCenterX, loupeCenterY)

                val loupeClip = Path().apply {
                    addOval(
                        Rect(
                            left = loupeCenter.x - loupeRadius,
                            top = loupeCenter.y - loupeRadius,
                            right = loupeCenter.x + loupeRadius,
                            bottom = loupeCenter.y + loupeRadius
                        )
                    )
                }

                val sampleHalfPx = (min(bitmap.width, bitmap.height) * 0.08f).roundToInt().coerceAtLeast(36)
                val srcCenterX = (activeNorm.x * bitmap.width).roundToInt()
                val srcCenterY = (activeNorm.y * bitmap.height).roundToInt()
                val srcLeft = (srcCenterX - sampleHalfPx).coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
                val srcTop = (srcCenterY - sampleHalfPx).coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
                val srcRight = (srcCenterX + sampleHalfPx).coerceIn(srcLeft + 1, bitmap.width)
                val srcBottom = (srcCenterY + sampleHalfPx).coerceIn(srcTop + 1, bitmap.height)

                clipPath(loupeClip) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(loupeCenter.x - loupeRadius, loupeCenter.y - loupeRadius),
                        size = androidx.compose.ui.geometry.Size(loupeRadius * 2, loupeRadius * 2)
                    )
                    drawImage(
                        image = imageBitmap,
                        srcOffset = IntOffset(srcLeft, srcTop),
                        srcSize = IntSize(srcRight - srcLeft, srcBottom - srcTop),
                        dstOffset = IntOffset(
                            (loupeCenter.x - loupeRadius).roundToInt(),
                            (loupeCenter.y - loupeRadius).roundToInt()
                        ),
                        dstSize = IntSize((loupeRadius * 2).roundToInt(), (loupeRadius * 2).roundToInt())
                    )
                    // 放大镜中心十字准星
                    val cross = 12.dp.toPx()
                    drawLine(
                        color = PrimaryBlue,
                        start = Offset(loupeCenter.x - cross, loupeCenter.y),
                        end = Offset(loupeCenter.x + cross, loupeCenter.y),
                        strokeWidth = 2.dp.toPx()
                    )
                    drawLine(
                        color = PrimaryBlue,
                        start = Offset(loupeCenter.x, loupeCenter.y - cross),
                        end = Offset(loupeCenter.x, loupeCenter.y + cross),
                        strokeWidth = 2.dp.toPx()
                    )
                }
                drawCircle(
                    color = Color.White,
                    radius = loupeRadius,
                    center = loupeCenter,
                    style = Stroke(width = 3.dp.toPx())
                )
            }
        }
    }
}

private fun normToScreen(pt: NormalizedPoint, rect: Rect): Offset {
    return Offset(
        x = rect.left + pt.x * rect.width,
        y = rect.top + pt.y * rect.height
    )
}

private fun computeFittedRect(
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
