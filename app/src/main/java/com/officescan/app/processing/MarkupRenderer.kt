package com.officescan.app.processing

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.FilterMode
import com.officescan.app.model.MarkupStroke
import com.officescan.app.model.MarkupType
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 负责手写批注、真实像素马赛克渲染，以及身份证正反面标准 A4 排版合成。
 */
object MarkupRenderer {

    // 标准 A4 画布（250 DPI：210mm x 297mm，兼顾高清打印细节与低内存占用）
    private const val A4_WIDTH_PX = 2067
    private const val A4_HEIGHT_PX = 2923

    // 中国二代身份证标准宽高比：85.6mm / 54.0mm ≈ 1.585
    private const val ID_CARD_ASPECT = 85.6f / 54.0f

    /**
     * 生成像素化马赛克底图（先大幅缩小再关闭双线性插值放大，产生清晰马赛克方块）。
     */
    fun createMosaicBitmap(source: Bitmap, blockDivisor: Int = 34): Bitmap {
        val minDim = min(source.width, source.height).coerceAtLeast(1)
        val blockSize = (minDim / blockDivisor).coerceAtLeast(8)
        val tinyW = (source.width / blockSize).coerceAtLeast(2)
        val tinyH = (source.height / blockSize).coerceAtLeast(2)
        val tiny = Bitmap.createScaledBitmap(source, tinyW, tinyH, false)
        return try {
            Bitmap.createScaledBitmap(tiny, source.width, source.height, false)
        } finally {
            if (tiny !== source) tiny.recycle()
        }
    }

    /**
     * 将所有手写批注和马赛克笔画烘焙到一张全新的高清 Bitmap 上。
     */
    fun renderMarkups(base: Bitmap, strokes: List<MarkupStroke>): Bitmap {
        if (strokes.isEmpty()) return base
        val out = base.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val hasMosaic = strokes.any { it.type == MarkupType.MOSAIC }
        val mosaicBmp = if (hasMosaic) createMosaicBitmap(base) else null
        try {
            drawMarkupsOnCanvas(
                canvas = canvas,
                rectLeft = 0f,
                rectTop = 0f,
                rectWidth = out.width.toFloat(),
                rectHeight = out.height.toFloat(),
                strokes = strokes,
                mosaicBitmap = mosaicBmp
            )
        } finally {
            mosaicBmp?.recycle()
        }
        return out
    }

    /**
     * 在指定矩形区域内绘制矢量手写笔迹与马赛克画笔（同时供实时预览与高清落盘复用）。
     */
    fun drawMarkupsOnCanvas(
        canvas: Canvas,
        rectLeft: Float,
        rectTop: Float,
        rectWidth: Float,
        rectHeight: Float,
        strokes: List<MarkupStroke>,
        mosaicBitmap: Bitmap?
    ) {
        if (strokes.isEmpty() || rectWidth <= 0f || rectHeight <= 0f) return
        val minDim = min(rectWidth, rectHeight)

        val mosaicShader = mosaicBitmap?.takeIf { !it.isRecycled }?.let { bmp ->
            BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                val matrix = Matrix()
                matrix.setScale(rectWidth / bmp.width.toFloat(), rectHeight / bmp.height.toFloat())
                matrix.postTranslate(rectLeft, rectTop)
                setLocalMatrix(matrix)
            }
        }

        val penPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        strokes.forEach { stroke ->
            if (stroke.points.isEmpty()) return@forEach
            val strokePx = (stroke.widthFraction * minDim).coerceAtLeast(3f)

            val activePaint = if (stroke.type == MarkupType.MOSAIC && mosaicShader != null) {
                penPaint.apply {
                    shader = mosaicShader
                    color = Color.WHITE
                    strokeWidth = strokePx
                }
            } else {
                penPaint.apply {
                    shader = null
                    color = if (stroke.type == MarkupType.MOSAIC) Color.LTGRAY else stroke.colorArgb
                    strokeWidth = strokePx
                }
            }

            if (stroke.points.size == 1) {
                val p = stroke.points.first()
                val sx = rectLeft + p.x * rectWidth
                val sy = rectTop + p.y * rectHeight
                dotPaint.shader = activePaint.shader
                dotPaint.color = activePaint.color
                canvas.drawCircle(sx, sy, strokePx / 2f, dotPaint)
            } else {
                val path = Path()
                val first = stroke.points.first()
                var prevX = rectLeft + first.x * rectWidth
                var prevY = rectTop + first.y * rectHeight
                path.moveTo(prevX, prevY)

                for (i in 1 until stroke.points.size) {
                    val pt = stroke.points[i]
                    val currX = rectLeft + pt.x * rectWidth
                    val currY = rectTop + pt.y * rectHeight
                    val midX = (prevX + currX) * 0.5f
                    val midY = (prevY + currY) * 0.5f
                    path.quadTo(prevX, prevY, midX, midY)
                    prevX = currX
                    prevY = currY
                }
                path.lineTo(prevX, prevY)
                canvas.drawPath(path, activePaint)
            }
        }
    }

    /**
     * 透视拉直单面身份证并统一为横向标准比例。
     */
    fun warpIdCardSide(source: Bitmap, corners: DocumentCorners): Bitmap {
        val warped = DocumentProcessor.warpPerspective(source, corners)
        val horizontal = if (warped.height > warped.width) {
            BitmapUtils.rotateBitmap(warped, 90).also {
                if (it !== warped) warped.recycle()
            }
        } else {
            warped
        }
        // 统一规整为标准身份证横向比例（1260 x 795，适配 250 DPI A4 印刷级清晰度）
        val targetW = 1260
        val targetH = (targetW / ID_CARD_ASPECT).roundToInt()
        val normalized = Bitmap.createScaledBitmap(horizontal, targetW, targetH, true)
        if (normalized !== horizontal) horizontal.recycle()
        return normalized
    }

    /**
     * 将身份证正面和反面合成到同一张标准 A4 白色画布（支持 1:1 真实打印尺寸 或 放大排版）。
     */
    fun composeIdCardA4(
        frontRaw: Bitmap,
        backRaw: Bitmap,
        filterMode: FilterMode,
        realPhysicalScale: Boolean
    ): Bitmap {
        val frontEnhanced = DocumentProcessor.applyFilter(frontRaw, filterMode)
        val backEnhanced = DocumentProcessor.applyFilter(backRaw, filterMode)

        val a4 = Bitmap.createBitmap(A4_WIDTH_PX, A4_HEIGHT_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(a4)
        canvas.drawColor(Color.WHITE)

        val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(90, 180, 188, 200)
            strokeWidth = 2f
        }

        // 真实 1:1 尺寸：85.6 / 210 ≈ 40.76% A4 宽度；放大排版：62% A4 宽度
        val widthFraction = if (realPhysicalScale) 85.6f / 210f else 0.62f
        val cardW = A4_WIDTH_PX * widthFraction
        val cardH = cardW / ID_CARD_ASPECT
        val left = (A4_WIDTH_PX - cardW) / 2f

        val topFront = A4_HEIGHT_PX * (if (realPhysicalScale) 0.20f else 0.14f)
        val gap = A4_HEIGHT_PX * (if (realPhysicalScale) 0.08f else 0.07f)
        val topBack = topFront + cardH + gap

        val frontRect = RectF(left, topFront, left + cardW, topFront + cardH)
        val backRect = RectF(left, topBack, left + cardW, topBack + cardH)

        try {
            canvas.drawBitmap(frontEnhanced, null, frontRect, drawPaint)
            canvas.drawRect(frontRect, borderPaint)

            canvas.drawBitmap(backEnhanced, null, backRect, drawPaint)
            canvas.drawRect(backRect, borderPaint)
        } finally {
            if (frontEnhanced !== frontRaw) frontEnhanced.recycle()
            if (backEnhanced !== backRaw) backEnhanced.recycle()
        }

        return a4
    }
}
