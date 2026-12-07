package com.officescan.app.processing

import android.graphics.Bitmap
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.FilterMode
import com.officescan.app.model.NormalizedPoint
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 纯离线文档处理引擎（基于 OpenCV）：
 * 1. 自动识别文档四角
 * 2. 透视变换拉直裁切
 * 3. 四档办公画面强化（重点优化去阴影与保留红公章）
 */
object DocumentProcessor {

    private const val DETECTION_MAX_EDGE = 720.0
    private const val WARP_MAX_EDGE = 2400.0

    /**
     * 自动识别文档四个角点（返回归一化坐标）。若未能稳定检测到矩形，返回默认安全内缩框。
     */
    fun detectDocumentCorners(source: Bitmap): DocumentCorners {
        val rgba = Mat()
        val resized = Mat()
        val bgr = Mat()
        val gray = Mat()
        val blurred = Mat()
        val edged = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))

        try {
            Utils.bitmapToMat(source, rgba)
            val scale = minOf(1.0, DETECTION_MAX_EDGE / max(rgba.cols(), rgba.rows()))
            if (scale < 1.0) {
                Imgproc.resize(
                    rgba,
                    resized,
                    Size((rgba.cols() * scale).roundToInt().toDouble(), (rgba.rows() * scale).roundToInt().toDouble()),
                    0.0,
                    0.0,
                    Imgproc.INTER_AREA
                )
            } else {
                rgba.copyTo(resized)
            }

            Imgproc.cvtColor(resized, bgr, Imgproc.COLOR_RGBA2BGR)
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)

            val imageArea = resized.cols().toDouble() * resized.rows().toDouble()

            // 策略 1：标准高斯模糊 + 闭运算压平文字细节 + Canny 边缘检测
            val morph = Mat()
            try {
                val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0))
                try {
                    Imgproc.morphologyEx(gray, morph, Imgproc.MORPH_CLOSE, closeKernel)
                } finally {
                    closeKernel.release()
                }
                Imgproc.GaussianBlur(morph, blurred, Size(5.0, 5.0), 0.0)
                Imgproc.Canny(blurred, edged, 40.0, 130.0)
                Imgproc.dilate(edged, edged, kernel)

                findBestQuad(edged, imageArea)?.let { quad ->
                    return toNormalizedCorners(quad, resized.cols().toFloat(), resized.rows().toFloat())
                }
            } finally {
                morph.release()
            }

            // 策略 2：使用低阈值 Canny 作为低对比度桌面兜底
            Imgproc.GaussianBlur(gray, blurred, Size(7.0, 7.0), 0.0)
            Imgproc.Canny(blurred, edged, 20.0, 75.0)
            Imgproc.dilate(edged, edged, kernel)

            findBestQuad(edged, imageArea)?.let { quad ->
                return toNormalizedCorners(quad, resized.cols().toFloat(), resized.rows().toFloat())
            }

            return DocumentCorners.DEFAULT_INSET
        } catch (_: Throwable) {
            return DocumentCorners.DEFAULT_INSET
        } finally {
            rgba.release()
            resized.release()
            bgr.release()
            gray.release()
            blurred.release()
            edged.release()
            kernel.release()
        }
    }

    /**
     * 执行透视拉直、旋转并应用画面强化滤镜，返回全新 Bitmap。
     */
    fun processPage(
        source: Bitmap,
        corners: DocumentCorners,
        filterMode: FilterMode,
        rotationDegrees: Int
    ): Bitmap {
        val warped = warpPerspective(source, corners)
        val enhanced = try {
            applyFilter(warped, filterMode)
        } finally {
            if (filterMode != FilterMode.ORIGINAL) {
                warped.recycle()
            }
        }

        val normalizedRot = ((rotationDegrees % 360) + 360) % 360
        if (normalizedRot == 0) return enhanced

        val rotated = BitmapUtils.rotateBitmap(enhanced, normalizedRot)
        if (rotated !== enhanced) enhanced.recycle()
        return rotated
    }

    /**
     * 透视变换：把任意四边形拉直为方正矩形文档。
     */
    fun warpPerspective(source: Bitmap, corners: DocumentCorners): Bitmap {
        val w = source.width.toDouble()
        val h = source.height.toDouble()

        val ordered = orderPoints(
            arrayOf(
                Point(corners.topLeft.x * w, corners.topLeft.y * h),
                Point(corners.topRight.x * w, corners.topRight.y * h),
                Point(corners.bottomRight.x * w, corners.bottomRight.y * h),
                Point(corners.bottomLeft.x * w, corners.bottomLeft.y * h)
            )
        )

        val widthTop = hypot(ordered[1].x - ordered[0].x, ordered[1].y - ordered[0].y)
        val widthBottom = hypot(ordered[2].x - ordered[3].x, ordered[2].y - ordered[3].y)
        val heightLeft = hypot(ordered[3].x - ordered[0].x, ordered[3].y - ordered[0].y)
        val heightRight = hypot(ordered[2].x - ordered[1].x, ordered[2].y - ordered[1].y)

        var targetW = max(widthTop, widthBottom).coerceAtLeast(100.0)
        var targetH = max(heightLeft, heightRight).coerceAtLeast(100.0)

        val longEdge = max(targetW, targetH)
        if (longEdge > WARP_MAX_EDGE) {
            val scale = WARP_MAX_EDGE / longEdge
            targetW *= scale
            targetH *= scale
        }

        val outW = targetW.roundToInt().coerceAtLeast(100)
        val outH = targetH.roundToInt().coerceAtLeast(100)

        val srcMat = Mat()
        val dstMat = Mat()
        val srcPts = MatOfPoint2f(*ordered)
        val dstPts = MatOfPoint2f(
            Point(0.0, 0.0),
            Point((outW - 1).toDouble(), 0.0),
            Point((outW - 1).toDouble(), (outH - 1).toDouble()),
            Point(0.0, (outH - 1).toDouble())
        )
        val transform = Imgproc.getPerspectiveTransform(srcPts, dstPts)

        return try {
            Utils.bitmapToMat(source, srcMat)
            Imgproc.warpPerspective(
                srcMat,
                dstMat,
                transform,
                Size(outW.toDouble(), outH.toDouble()),
                Imgproc.INTER_CUBIC,
                Core.BORDER_REPLICATE
            )
            Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).also { outBmp ->
                Utils.matToBitmap(dstMat, outBmp)
            }
        } finally {
            srcMat.release()
            dstMat.release()
            srcPts.release()
            dstPts.release()
            transform.release()
        }
    }

    /**
     * 画面强化滤镜入口。
     */
    fun applyFilter(source: Bitmap, mode: FilterMode): Bitmap {
        if (mode == FilterMode.ORIGINAL) return source

        val rgba = Mat()
        val bgr = Mat()
        val outRgba = Mat()

        try {
            Utils.bitmapToMat(source, rgba)
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)

            when (mode) {
                FilterMode.COLOR_ENHANCED -> enhanceColorDocument(bgr, outRgba)
                FilterMode.BW_SHARP -> enhanceBlackWhiteDocument(bgr, outRgba)
                FilterMode.GRAYSCALE -> enhanceGrayscaleDocument(bgr, outRgba)
                FilterMode.ORIGINAL -> rgba.copyTo(outRgba)
            }

            return Bitmap.createBitmap(outRgba.cols(), outRgba.rows(), Bitmap.Config.ARGB_8888).also { bmp ->
                Utils.matToBitmap(outRgba, bmp)
            }
        } finally {
            rgba.release()
            bgr.release()
            outRgba.release()
        }
    }

    /**
     * 彩色增强（办公王牌滤镜）：
     * 对 B/G/R 三通道分别估算纸张光照背景图并做除法归一化，
     * 能彻底去除手机阴影和发黄灯光，同时完整保留红公章与蓝色签字，最后做温和对比度拉伸和文字锐化。
     */
    private fun enhanceColorDocument(bgr: Mat, outRgba: Mat) {
        val channels = ArrayList<Mat>(3)
        val normalizedChannels = ArrayList<Mat>(3)
        val merged = Mat()
        val lut = buildToneCurveLut(blackPoint = 24.0, whitePoint = 232.0, gamma = 0.92)
        val curved = Mat()
        val sharpened = Mat()

        try {
            Core.split(bgr, channels)
            for (ch in channels) {
                normalizedChannels.add(removeShadowSingleChannel(ch))
            }
            Core.merge(normalizedChannels, merged)
            Core.LUT(merged, lut, curved)
            applyUnsharpMask(curved, sharpened, amount = 0.45, sigma = 1.2)
            Imgproc.cvtColor(sharpened, outRgba, Imgproc.COLOR_BGR2RGBA)
        } finally {
            channels.forEach { it.release() }
            normalizedChannels.forEach { it.release() }
            merged.release()
            lut.release()
            curved.release()
            sharpened.release()
        }
    }

    /**
     * 高清黑白（打印级清晰）：
     * 先做光照归一化彻底去阴影，再通过平滑高对比度曲线让纸底纯白、黑字锐黑且保留抗锯齿边缘。
     */
    private fun enhanceBlackWhiteDocument(bgr: Mat, outRgba: Mat) {
        val gray = Mat()
        val shadowFree = Mat()
        val denoised = Mat()
        val sharpened = Mat()
        val lut = buildToneCurveLut(blackPoint = 115.0, whitePoint = 212.0, gamma = 1.15)
        val finalGray = Mat()

        try {
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)
            val norm = removeShadowSingleChannel(gray)
            try {
                norm.copyTo(shadowFree)
            } finally {
                norm.release()
            }
            // 轻微降噪，消除纸张纹理杂点
            Imgproc.GaussianBlur(shadowFree, denoised, Size(3.0, 3.0), 0.6)
            applyUnsharpMask(denoised, sharpened, amount = 0.65, sigma = 1.0)
            Core.LUT(sharpened, lut, finalGray)
            Imgproc.cvtColor(finalGray, outRgba, Imgproc.COLOR_GRAY2RGBA)
        } finally {
            gray.release()
            shadowFree.release()
            denoised.release()
            sharpened.release()
            lut.release()
            finalGray.release()
        }
    }

    /**
     * 文档灰度：去阴影 + 适度对比度拉伸 + 轻锐化，保留浅色底纹与表格层次。
     */
    private fun enhanceGrayscaleDocument(bgr: Mat, outRgba: Mat) {
        val gray = Mat()
        val sharpened = Mat()
        val lut = buildToneCurveLut(blackPoint = 30.0, whitePoint = 235.0, gamma = 0.96)
        val curved = Mat()

        try {
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)
            val norm = removeShadowSingleChannel(gray)
            try {
                Core.LUT(norm, lut, curved)
                applyUnsharpMask(curved, sharpened, amount = 0.38, sigma = 1.1)
                Imgproc.cvtColor(sharpened, outRgba, Imgproc.COLOR_GRAY2RGBA)
            } finally {
                norm.release()
            }
        } finally {
            gray.release()
            sharpened.release()
            lut.release()
            curved.release()
        }
    }

    /**
     * 单通道光照归一化：
     * 缩小到 1/4 尺寸 -> 大核膨胀抹掉文字与印章 -> 高斯平滑获得柔和光照背景图 -> 还原原尺寸 -> 原图/背景*255。
     */
    private fun removeShadowSingleChannel(channel: Mat): Mat {
        val smallW = (channel.cols() / 4).coerceAtLeast(32)
        val smallH = (channel.rows() / 4).coerceAtLeast(32)

        val small = Mat()
        val dilated = Mat()
        val bgSmall = Mat()
        val bgFull = Mat()
        val chFloat = Mat()
        val bgFloat = Mat()
        val divided = Mat()
        val result = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(15.0, 15.0))

        try {
            Imgproc.resize(channel, small, Size(smallW.toDouble(), smallH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.dilate(small, dilated, kernel)
            Imgproc.GaussianBlur(dilated, bgSmall, Size(21.0, 21.0), 0.0)
            Imgproc.resize(bgSmall, bgFull, channel.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)

            channel.convertTo(chFloat, CvType.CV_32F)
            bgFull.convertTo(bgFloat, CvType.CV_32F)
            Core.add(bgFloat, Scalar(1.0), bgFloat) // 防止除零
            Core.divide(chFloat, bgFloat, divided, 255.0)
            divided.convertTo(result, CvType.CV_8U)
            return result
        } finally {
            small.release()
            dilated.release()
            bgSmall.release()
            bgFull.release()
            chFloat.release()
            bgFloat.release()
            divided.release()
            kernel.release()
        }
    }

    /**
     * 生成 256 级色调映射表：低于 blackPoint 压黑，高于 whitePoint 提纯白，中间按 gamma 曲线平滑过渡。
     */
    private fun buildToneCurveLut(blackPoint: Double, whitePoint: Double, gamma: Double): Mat {
        val lut = Mat(1, 256, CvType.CV_8U)
        val table = ByteArray(256)
        val range = (whitePoint - blackPoint).coerceAtLeast(1.0)
        for (i in 0..255) {
            val v = when {
                i <= blackPoint -> 0
                i >= whitePoint -> 255
                else -> {
                    val norm = (i - blackPoint) / range
                    (norm.pow(gamma) * 255.0).roundToInt().coerceIn(0, 255)
                }
            }
            table[i] = v.toByte()
        }
        lut.put(0, 0, table)
        return lut
    }

    private fun applyUnsharpMask(src: Mat, dst: Mat, amount: Double, sigma: Double) {
        val blurred = Mat()
        try {
            Imgproc.GaussianBlur(src, blurred, Size(0.0, 0.0), sigma)
            Core.addWeighted(src, 1.0 + amount, blurred, -amount, 0.0, dst)
        } finally {
            blurred.release()
        }
    }

    private fun findBestQuad(edged: Mat, imageArea: Double): Array<Point>? {
        val contours = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        try {
            Imgproc.findContours(edged, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
            val sorted = contours.sortedByDescending { Imgproc.contourArea(it) }.take(12)

            for (contour in sorted) {
                val area = Imgproc.contourArea(contour)
                if (area < imageArea * 0.12 || area > imageArea * 0.98) continue

                val contour2f = MatOfPoint2f(*contour.toArray())
                val approx = MatOfPoint2f()
                try {
                    val peri = Imgproc.arcLength(contour2f, true)
                    Imgproc.approxPolyDP(contour2f, approx, 0.02 * peri, true)
                    val pts = approx.toArray()
                    if (pts.size == 4) {
                        val approxInt = MatOfPoint(*pts)
                        val isConvex = try {
                            Imgproc.isContourConvex(approxInt)
                        } finally {
                            approxInt.release()
                        }
                        if (isConvex) {
                            return orderPoints(pts)
                        }
                    }
                } finally {
                    contour2f.release()
                    approx.release()
                }
            }
            return null
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
        }
    }

    /**
     * 将 4 个角点按 [左上, 右上, 右下, 左下] 稳定排序。
     */
    private fun orderPoints(points: Array<Point>): Array<Point> {
        val sortedBySum = points.sortedBy { it.x + it.y }
        val topLeft = sortedBySum.first()
        val bottomRight = sortedBySum.last()

        val remaining = points.filter { it !== topLeft && it !== bottomRight }
        val sortedByDiff = remaining.sortedBy { it.y - it.x }
        val topRight = sortedByDiff.first()
        val bottomLeft = sortedByDiff.last()

        return arrayOf(topLeft, topRight, bottomRight, bottomLeft)
    }

    private fun toNormalizedCorners(ordered: Array<Point>, width: Float, height: Float): DocumentCorners {
        fun norm(p: Point) = NormalizedPoint(
            x = (p.x.toFloat() / width).coerceIn(0f, 1f),
            y = (p.y.toFloat() / height).coerceIn(0f, 1f)
        )
        return DocumentCorners(
            topLeft = norm(ordered[0]),
            topRight = norm(ordered[1]),
            bottomRight = norm(ordered[2]),
            bottomLeft = norm(ordered[3])
        )
    }
}
