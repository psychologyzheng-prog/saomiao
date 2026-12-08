package com.officescan.app.processing

import android.graphics.Bitmap
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.FilterMode
import com.officescan.app.model.MarkupStroke
import com.officescan.app.model.NormalizedPoint
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 纯离线文档处理引擎（基于 OpenCV）：
 * 1. 中心 ROI 抗干扰分割 + 高速多通道边缘 + 四边 Sobel 梯度 Huber 直线拟合精修（快、准、稳）
 * 2. 透视变换拉直裁切
 * 3. 商业级强力去阴影（形态学闭运算 + 保边中值滤波）与 4 档办公强化
 */
object DocumentProcessor {

    private const val DETECTION_MAX_EDGE = 640.0
    private const val FAST_DETECTION_MAX_EDGE = 320.0
    private const val WARP_MAX_EDGE = 2400.0

    private data class QuadCandidate(
        val points: Array<Point>,
        val score: Double
    )

    private data class Line2D(
        val vx: Double,
        val vy: Double,
        val x0: Double,
        val y0: Double
    )

    /**
     * 自动识别文档四个角点（返回归一化坐标）。若未能检测到纸张，返回默认安全内缩框。
     */
    fun detectDocumentCorners(source: Bitmap): DocumentCorners {
        return detectDocumentCornersOrNull(source, fastMode = false) ?: DocumentCorners.DEFAULT_INSET
    }

    /**
     * 自动识别文档四个角点；若画面中没有明显文档，返回 null（供实时取景框判断锁定状态）。
     */
    fun detectDocumentCornersOrNull(source: Bitmap, fastMode: Boolean = false): DocumentCorners? {
        val rgba = Mat()
        val resized = Mat()
        val bgr = Mat()
        val smoothBgr = Mat()
        val hsv = Mat()
        val lab = Mat()
        val hsvChannels = ArrayList<Mat>(3)
        val labChannels = ArrayList<Mat>(3)
        val paperScore = Mat()

        try {
            Utils.bitmapToMat(source, rgba)
            val maxEdge = if (fastMode) FAST_DETECTION_MAX_EDGE else DETECTION_MAX_EDGE
            val scale = minOf(1.0, maxEdge / max(rgba.cols(), rgba.rows()))
            if (scale < 1.0) {
                Imgproc.resize(
                    rgba,
                    resized,
                    Size(
                        (rgba.cols() * scale).roundToInt().toDouble(),
                        (rgba.rows() * scale).roundToInt().toDouble()
                    ),
                    0.0,
                    0.0,
                    Imgproc.INTER_AREA
                )
            } else {
                rgba.copyTo(resized)
            }

            Imgproc.cvtColor(resized, bgr, Imgproc.COLOR_RGBA2BGR)
            // 极速模式使用更轻的中值滤波，既抹平文字与木纹又保证 <15ms 延迟
            val blurKernel = if (fastMode) 5 else 7
            Imgproc.medianBlur(bgr, smoothBgr, blurKernel)

            Imgproc.cvtColor(smoothBgr, hsv, Imgproc.COLOR_BGR2HSV)
            Imgproc.cvtColor(smoothBgr, lab, Imgproc.COLOR_BGR2Lab)
            Core.split(hsv, hsvChannels)
            Core.split(lab, labChannels)

            val sChannel = hsvChannels[1]
            val lChannel = labChannels[0]
            val aChannel = labChannels[1]
            val bChannel = labChannels[2]

            // 白纸显著性图：对浅木桌、彩桌、灰桌都提供清晰对比
            Core.addWeighted(lChannel, 1.0, sChannel, -2.0, 0.0, paperScore)

            val imgW = resized.cols()
            val imgH = resized.rows()
            val candidates = ArrayList<QuadCandidate>()

            // 策略 1（核心升级）：中心 74% ROI 计算 Otsu 阈值再应用全图
            // 彻底解决画面底边/顶边出现黑桌缝或深色杂物把全局 Otsu 带偏的问题
            collectFromCenterRoiOtsu(paperScore, invert = false, paperScore, lChannel, imgW, imgH, fastMode, candidates)
            collectFromCenterRoiOtsu(lChannel, invert = false, paperScore, lChannel, imgW, imgH, fastMode, candidates)
            collectFromCenterRoiOtsu(sChannel, invert = true, paperScore, lChannel, imgW, imgH, fastMode, candidates)

            // 策略 2：实时与拍照模式均运行高速多通道 Canny 边缘（对灰桌/白桌/阴影不均场景极准）
            val edgeChannels = if (fastMode) listOf(lChannel, bChannel) else listOf(lChannel, aChannel, bChannel)
            collectFromMultiChannelCanny(edgeChannels, paperScore, lChannel, imgW, imgH, fastMode, candidates)

            // 策略 3：正式拍照额外补充 LAB 中性色度分割兜底
            if (!fastMode) {
                val diffA = Mat()
                val diffB = Mat()
                val chroma = Mat()
                try {
                    Core.absdiff(aChannel, Scalar(128.0), diffA)
                    Core.absdiff(bChannel, Scalar(128.0), diffB)
                    Core.add(diffA, diffB, chroma)
                    collectFromCenterRoiOtsu(chroma, invert = true, paperScore, lChannel, imgW, imgH, false, candidates)
                } finally {
                    diffA.release()
                    diffB.release()
                    chroma.release()
                }
            }

            val best = candidates.maxByOrNull { it.score } ?: return null

            // 核心精修：用 Sobel 梯度峰值 + Huber 直线拟合，把四条边精准吸附到纸张真实物理直边
            val refined = refineQuadWithEdgeLines(best.points, lChannel, bChannel, imgW, imgH, fastMode)
            val finalPts = if (refined != null && isValidRefinedQuad(refined, best.points, imgW, imgH)) {
                refined
            } else {
                best.points
            }

            val rawCorners = toNormalizedCorners(finalPts, imgW.toFloat(), imgH.toFloat())
            // 正式裁切向内微收 0.4%，干净切掉纸张边缘 1~2 像素暗影线
            return if (fastMode) rawCorners else insetCornersSlightly(rawCorners, 0.004f)
        } catch (_: Throwable) {
            return null
        } finally {
            rgba.release()
            resized.release()
            bgr.release()
            smoothBgr.release()
            hsv.release()
            lab.release()
            hsvChannels.forEach { it.release() }
            labChannels.forEach { it.release() }
            paperScore.release()
        }
    }

    /**
     * 先在画面中心 74% 区域求 Otsu 阈值（避开边角黑桌缝、水杯、书本干扰），再对整图二值化。
     */
    private fun collectFromCenterRoiOtsu(
        sourceChannel: Mat,
        invert: Boolean,
        paperScore: Mat,
        lChannel: Mat,
        imgW: Int,
        imgH: Int,
        fastMode: Boolean,
        out: MutableList<QuadCandidate>
    ) {
        val marginX = (imgW * 0.13).roundToInt().coerceAtLeast(1)
        val marginY = (imgH * 0.13).roundToInt().coerceAtLeast(1)
        val roiW = (imgW - marginX * 2).coerceAtLeast(16)
        val roiH = (imgH - marginY * 2).coerceAtLeast(16)

        val roi = Mat(sourceChannel, Rect(marginX, marginY, roiW, roiH))
        val roiTmp = Mat()
        val mask = Mat()
        val closeSize = if (fastMode) 7.0 else 11.0
        val openSize = if (fastMode) 5.0 else 7.0
        val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(closeSize, closeSize))
        val openKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(openSize, openSize))

        try {
            val otsuThresh = Imgproc.threshold(
                roi,
                roiTmp,
                0.0,
                255.0,
                Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU
            )
            val mode = if (invert) Imgproc.THRESH_BINARY_INV else Imgproc.THRESH_BINARY
            Imgproc.threshold(sourceChannel, mask, otsuThresh, 255.0, mode)
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, closeKernel)
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, openKernel)
            extractCandidatesFromContours(mask, paperScore, lChannel, imgW, imgH, out)
        } finally {
            roi.release()
            roiTmp.release()
            mask.release()
            closeKernel.release()
            openKernel.release()
        }
    }

    private fun collectFromMultiChannelCanny(
        channels: List<Mat>,
        paperScore: Mat,
        lChannel: Mat,
        imgW: Int,
        imgH: Int,
        fastMode: Boolean,
        out: MutableList<QuadCandidate>
    ) {
        val combined = Mat.zeros(imgH, imgW, CvType.CV_8U)
        val blurred = Mat()
        val edged = Mat()
        val dilateSize = if (fastMode) 3.0 else 5.0
        val closeSize = if (fastMode) 7.0 else 9.0
        val dilateKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(dilateSize, dilateSize))
        val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(closeSize, closeSize))
        try {
            for (ch in channels) {
                Imgproc.GaussianBlur(ch, blurred, Size(3.0, 3.0), 0.0)
                Imgproc.Canny(blurred, edged, 22.0, 72.0)
                Core.bitwise_or(combined, edged, combined)
            }
            Imgproc.dilate(combined, combined, dilateKernel)
            Imgproc.morphologyEx(combined, combined, Imgproc.MORPH_CLOSE, closeKernel)
            extractCandidatesFromContours(combined, paperScore, lChannel, imgW, imgH, out)
        } finally {
            combined.release()
            blurred.release()
            edged.release()
            dilateKernel.release()
            closeKernel.release()
        }
    }

    /**
     * 核心精修：沿初始四边形的 4 条边做垂直梯度峰值采样，
     * 用抗噪的 Huber 直线拟合四条真实纸边，再求四条直线交点得到精准笔直的四个角。
     */
    private fun refineQuadWithEdgeLines(
        initial: Array<Point>,
        lChannel: Mat,
        bChannel: Mat,
        imgW: Int,
        imgH: Int,
        fastMode: Boolean
    ): Array<Point>? {
        val gxL = Mat()
        val gyL = Mat()
        val magL = Mat()
        val gxB = Mat()
        val gyB = Mat()
        val magB = Mat()
        val gradMag = Mat()

        try {
            Imgproc.Sobel(lChannel, gxL, CvType.CV_32F, 1, 0, 3)
            Imgproc.Sobel(lChannel, gyL, CvType.CV_32F, 0, 1, 3)
            Core.magnitude(gxL, gyL, magL)

            Imgproc.Sobel(bChannel, gxB, CvType.CV_32F, 1, 0, 3)
            Imgproc.Sobel(bChannel, gyB, CvType.CV_32F, 0, 1, 3)
            Core.magnitude(gxB, gyB, magB)

            // 融合亮度梯度与色相梯度：灰桌靠亮度梯度、浅木桌靠色相梯度，都能精准锁定物理纸边
            Core.addWeighted(magL, 1.0, magB, 1.2, 0.0, gradMag)

            val searchHalfPx = if (fastMode) 12 else 18
            val sampleCount = if (fastMode) 18 else 26
            val fittedLines = ArrayList<Line2D>(4)

            for (edgeIdx in 0 until 4) {
                val pStart = initial[edgeIdx]
                val pEnd = initial[(edgeIdx + 1) % 4]
                val line = fitSingleEdgeLine(pStart, pEnd, gradMag, imgW, imgH, searchHalfPx, sampleCount)
                    ?: return null
                fittedLines.add(line)
            }

            // 依次求相邻两条拟合直线的交点：
            // Top(0) ∩ Left(3) = TL, Top(0) ∩ Right(1) = TR, Right(1) ∩ Bottom(2) = BR, Bottom(2) ∩ Left(3) = BL
            val tl = intersectLines(fittedLines[3], fittedLines[0]) ?: return null
            val tr = intersectLines(fittedLines[0], fittedLines[1]) ?: return null
            val br = intersectLines(fittedLines[1], fittedLines[2]) ?: return null
            val bl = intersectLines(fittedLines[2], fittedLines[3]) ?: return null

            return arrayOf(tl, tr, br, bl)
        } catch (_: Throwable) {
            return null
        } finally {
            gxL.release()
            gyL.release()
            magL.release()
            gxB.release()
            gyB.release()
            magB.release()
            gradMag.release()
        }
    }

    private fun fitSingleEdgeLine(
        p1: Point,
        p2: Point,
        gradMag: Mat,
        imgW: Int,
        imgH: Int,
        searchHalfPx: Int,
        sampleCount: Int
    ): Line2D? {
        val dx = p2.x - p1.x
        val dy = p2.y - p1.y
        val len = hypot(dx, dy)
        if (len < 24.0) return null

        // 垂直于该边的单位法向量
        val nx = -dy / len
        val ny = dx / len

        val peakPoints = ArrayList<Point>(sampleCount)
        val pixelBuf = FloatArray(1)

        // 避开靠近角点 10% 的区域，专采中间 80% 最平直的纸边段
        for (i in 0 until sampleCount) {
            val t = 0.10 + 0.80 * (i.toDouble() / (sampleCount - 1).coerceAtLeast(1))
            val baseX = p1.x + dx * t
            val baseY = p1.y + dy * t

            var bestGrad = 0.0
            var bestX = baseX
            var bestY = baseY

            for (offset in -searchHalfPx..searchHalfPx) {
                val sx = (baseX + nx * offset).roundToInt()
                val sy = (baseY + ny * offset).roundToInt()
                if (sx !in 1 until (imgW - 1) || sy !in 1 until (imgH - 1)) continue
                gradMag.get(sy, sx, pixelBuf)
                val g = pixelBuf[0].toDouble()
                // 略微偏好靠近初始位置的强边缘，避免跳到远处的无关桌面线条
                val weighted = g * (1.0 - abs(offset) / (searchHalfPx * 2.8))
                if (weighted > bestGrad) {
                    bestGrad = weighted
                    bestX = sx.toDouble()
                    bestY = sy.toDouble()
                }
            }

            if (bestGrad > 18.0) {
                peakPoints.add(Point(bestX, bestY))
            }
        }

        // 至少一半采样点命中明显边缘才拟合直线，否则保留原始边
        if (peakPoints.size < sampleCount / 2) {
            return Line2D(dx / len, dy / len, p1.x, p1.y)
        }

        val ptsMat = MatOfPoint2f(*peakPoints.toTypedArray())
        val lineMat = Mat()
        return try {
            Imgproc.fitLine(ptsMat, lineMat, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
            val arr = FloatArray(4)
            lineMat.get(0, 0, arr)
            Line2D(arr[0].toDouble(), arr[1].toDouble(), arr[2].toDouble(), arr[3].toDouble())
        } finally {
            ptsMat.release()
            lineMat.release()
        }
    }

    private fun intersectLines(l1: Line2D, l2: Line2D): Point? {
        val det = l1.vx * l2.vy - l1.vy * l2.vx
        if (abs(det) < 1e-5) return null
        val rx = l2.x0 - l1.x0
        val ry = l2.y0 - l1.y0
        val t = (rx * l2.vy - ry * l2.vx) / det
        return Point(l1.x0 + t * l1.vx, l1.y0 + t * l1.vy)
    }

    private fun isValidRefinedQuad(
        refined: Array<Point>,
        initial: Array<Point>,
        imgW: Int,
        imgH: Int
    ): Boolean {
        val maxDrift = max(imgW, imgH) * 0.08
        for (i in 0 until 4) {
            val p = refined[i]
            if (p.x < -imgW * 0.03 || p.x > imgW * 1.03 || p.y < -imgH * 0.03 || p.y > imgH * 1.03) {
                return false
            }
            if (hypot(p.x - initial[i].x, p.y - initial[i].y) > maxDrift) {
                return false
            }
        }
        for (i in 0 until 4) {
            val angle = cornerAngleDegrees(refined[(i + 3) % 4], refined[i], refined[(i + 1) % 4])
            if (angle < 58.0 || angle > 122.0) return false
        }
        return true
    }

    private fun extractCandidatesFromContours(
        binaryOrEdge: Mat,
        paperScore: Mat,
        lChannel: Mat,
        imgW: Int,
        imgH: Int,
        out: MutableList<QuadCandidate>
    ) {
        val contours = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        val imageArea = imgW.toDouble() * imgH.toDouble()
        try {
            Imgproc.findContours(
                binaryOrEdge,
                contours,
                hierarchy,
                Imgproc.RETR_EXTERNAL,
                Imgproc.CHAIN_APPROX_SIMPLE
            )
            val topContours = contours.sortedByDescending { Imgproc.contourArea(it) }.take(8)
            for (contour in topContours) {
                val area = Imgproc.contourArea(contour)
                if (area < imageArea * 0.08 || area > imageArea * 0.94) continue

                val quad = fitQuadToContour(contour, area) ?: continue
                val ordered = orderPoints(quad)
                val score = evaluateCandidate(ordered, paperScore, lChannel, imgW, imgH)
                if (score > 0.0) {
                    out.add(QuadCandidate(ordered, score))
                }
            }
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
        }
    }

    private fun fitQuadToContour(contour: MatOfPoint, contourArea: Double): Array<Point>? {
        val hullIndices = MatOfInt()
        try {
            Imgproc.convexHull(contour, hullIndices)
            val srcPts = contour.toArray()
            val idxArr = hullIndices.toArray()
            if (idxArr.size < 4) return null

            val hullPts = Array(idxArr.size) { i -> srcPts[idxArr[i]] }
            val hull2f = MatOfPoint2f(*hullPts)
            val approx = MatOfPoint2f()
            try {
                val peri = Imgproc.arcLength(hull2f, true)
                var eps = 0.015
                while (eps <= 0.09) {
                    Imgproc.approxPolyDP(hull2f, approx, eps * peri, true)
                    val pts = approx.toArray()
                    if (pts.size == 4) {
                        return pts
                    }
                    eps += 0.008
                }

                val rotatedRect = Imgproc.minAreaRect(hull2f)
                val rectArea = rotatedRect.size.width * rotatedRect.size.height
                if (rectArea > 0.0 && (contourArea / rectArea) > 0.86) {
                    val boxPts = Array(4) { Point() }
                    rotatedRect.points(boxPts)
                    return boxPts
                }
                return null
            } finally {
                hull2f.release()
                approx.release()
            }
        } finally {
            hullIndices.release()
        }
    }

    private fun evaluateCandidate(
        ordered: Array<Point>,
        paperScore: Mat,
        lChannel: Mat,
        imgW: Int,
        imgH: Int
    ): Double {
        val matOfPt = MatOfPoint(*ordered)
        val isConvex = try {
            Imgproc.isContourConvex(matOfPt)
        } finally {
            matOfPt.release()
        }
        if (!isConvex) return -1.0

        val quadArea = computeQuadArea(ordered)
        val imageArea = imgW.toDouble() * imgH.toDouble()
        val areaRatio = quadArea / imageArea
        if (areaRatio < 0.08 || areaRatio > 0.90) return -1.0

        val edgeMarginX = imgW * 0.02
        val edgeMarginY = imgH * 0.02
        val borderCornerCount = ordered.count { pt ->
            pt.x <= edgeMarginX || pt.x >= imgW - edgeMarginX ||
                pt.y <= edgeMarginY || pt.y >= imgH - edgeMarginY
        }
        if (borderCornerCount >= 3 && areaRatio > 0.72) return -1.0

        var anglePenalty = 0.0
        for (i in 0 until 4) {
            val prev = ordered[(i + 3) % 4]
            val curr = ordered[i]
            val next = ordered[(i + 1) % 4]
            val angle = cornerAngleDegrees(prev, curr, next)
            if (angle < 58.0 || angle > 122.0) return -1.0
            anglePenalty += abs(angle - 90.0)
        }

        val topW = hypot(ordered[1].x - ordered[0].x, ordered[1].y - ordered[0].y)
        val botW = hypot(ordered[2].x - ordered[3].x, ordered[2].y - ordered[3].y)
        val leftH = hypot(ordered[3].x - ordered[0].x, ordered[3].y - ordered[0].y)
        val rightH = hypot(ordered[2].x - ordered[1].x, ordered[2].y - ordered[1].y)
        val avgW = (topW + botW) * 0.5
        val avgH = (leftH + rightH) * 0.5
        if (min(avgW, avgH) < 30.0) return -1.0
        val aspect = max(avgW, avgH) / min(avgW, avgH)
        if (aspect > 2.4) return -1.0

        val wRatio = max(topW, botW) / min(topW, botW).coerceAtLeast(1.0)
        val hRatio = max(leftH, rightH) / min(leftH, rightH).coerceAtLeast(1.0)
        if (wRatio > 1.6 || hRatio > 1.6) return -1.0

        val (insidePaper, paperContrast) = sampleRegionStats(ordered, paperScore, imgW, imgH)
        val (insideL, lumContrast) = sampleRegionStats(ordered, lChannel, imgW, imgH)
        val bestContrast = max(paperContrast, lumContrast)
        if (bestContrast < 5.0 && insideL < 120.0) return -1.0

        val centerX = ordered.map { it.x }.average()
        val centerY = ordered.map { it.y }.average()
        val centerDist = hypot((centerX - imgW * 0.5) / imgW, (centerY - imgH * 0.5) / imgH)
        val centerBonus = (1.0 - centerDist).coerceIn(0.0, 1.0) * 20.0
        val angleScore = (1.0 - (anglePenalty / 128.0)).coerceIn(0.0, 1.0) * 35.0
        val areaScore = (areaRatio.coerceAtMost(0.75) / 0.75) * 30.0
        val whitenessBonus = (insidePaper * 0.35 + insideL * 0.2).coerceIn(0.0, 120.0)
        val contrastBonus = bestContrast.coerceIn(-25.0, 180.0) * 1.7
        val borderPenalty = borderCornerCount * 18.0

        return areaScore + angleScore + centerBonus + whitenessBonus + contrastBonus - borderPenalty
    }

    private fun sampleRegionStats(
        ordered: Array<Point>,
        channel: Mat,
        imgW: Int,
        imgH: Int
    ): Pair<Double, Double> {
        fun bilinear(u: Double, v: Double): Point {
            val topX = ordered[0].x * (1 - u) + ordered[1].x * u
            val topY = ordered[0].y * (1 - u) + ordered[1].y * u
            val botX = ordered[3].x * (1 - u) + ordered[2].x * u
            val botY = ordered[3].y * (1 - u) + ordered[2].y * u
            return Point(topX * (1 - v) + botX * v, topY * (1 - v) + botY * v)
        }

        fun sampleAt(p: Point): Double? {
            val x = p.x.roundToInt()
            val y = p.y.roundToInt()
            if (x !in 0 until imgW || y !in 0 until imgH) return null
            return channel.get(y, x)?.firstOrNull()
        }

        val insideSamples = ArrayList<Double>(9)
        for (u in listOf(0.25, 0.5, 0.75)) {
            for (v in listOf(0.25, 0.5, 0.75)) {
                sampleAt(bilinear(u, v))?.let { insideSamples.add(it) }
            }
        }
        val outsideSamples = ArrayList<Double>(8)
        val outsideCoords = listOf(
            0.3 to -0.06, 0.7 to -0.06,
            0.3 to 1.06, 0.7 to 1.06,
            -0.06 to 0.3, -0.06 to 0.7,
            1.06 to 0.3, 1.06 to 0.7
        )
        for ((u, v) in outsideCoords) {
            sampleAt(bilinear(u, v))?.let { outsideSamples.add(it) }
        }

        if (insideSamples.isEmpty() || outsideSamples.isEmpty()) return 0.0 to 0.0
        val insideMean = insideSamples.average()
        val outsideMean = outsideSamples.average()
        return insideMean to (insideMean - outsideMean)
    }

    private fun insetCornersSlightly(corners: DocumentCorners, fraction: Float): DocumentCorners {
        val pts = corners.toList()
        val cx = pts.map { it.x }.average().toFloat()
        val cy = pts.map { it.y }.average().toFloat()
        fun pullIn(p: NormalizedPoint) = NormalizedPoint(
            x = (p.x + (cx - p.x) * fraction).coerceIn(0f, 1f),
            y = (p.y + (cy - p.y) * fraction).coerceIn(0f, 1f)
        )
        return DocumentCorners(
            topLeft = pullIn(corners.topLeft),
            topRight = pullIn(corners.topRight),
            bottomRight = pullIn(corners.bottomRight),
            bottomLeft = pullIn(corners.bottomLeft)
        )
    }

    private fun computeQuadArea(ordered: Array<Point>): Double {
        var sum = 0.0
        for (i in 0 until 4) {
            val curr = ordered[i]
            val next = ordered[(i + 1) % 4]
            sum += curr.x * next.y - next.x * curr.y
        }
        return abs(sum) * 0.5
    }

    private fun cornerAngleDegrees(p1: Point, vertex: Point, p2: Point): Double {
        val v1x = p1.x - vertex.x
        val v1y = p1.y - vertex.y
        val v2x = p2.x - vertex.x
        val v2y = p2.y - vertex.y
        val mag1 = hypot(v1x, v1y)
        val mag2 = hypot(v2x, v2y)
        if (mag1 < 1e-6 || mag2 < 1e-6) return 0.0
        val cos = ((v1x * v2x + v1y * v2y) / (mag1 * mag2)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cos))
    }

    /**
     * 执行透视拉直、画面强化、旋转，并按需烘焙手写批注与马赛克，返回全新 Bitmap。
     */
    fun processPage(
        source: Bitmap,
        corners: DocumentCorners,
        filterMode: FilterMode,
        rotationDegrees: Int,
        markups: List<MarkupStroke> = emptyList()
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
        val oriented = if (normalizedRot == 0) {
            enhanced
        } else {
            val rotated = BitmapUtils.rotateBitmap(enhanced, normalizedRot)
            if (rotated !== enhanced) enhanced.recycle()
            rotated
        }

        if (markups.isEmpty()) return oriented
        val marked = MarkupRenderer.renderMarkups(oriented, markups)
        if (marked !== oriented) oriented.recycle()
        return marked
    }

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

    private fun enhanceColorDocument(bgr: Mat, outRgba: Mat) {
        val channels = ArrayList<Mat>(3)
        val normalizedChannels = ArrayList<Mat>(3)
        val merged = Mat()
        val lut = buildToneCurveLut(blackPoint = 26.0, whitePoint = 218.0, gamma = 1.05)
        val curved = Mat()
        val sharpened = Mat()

        try {
            Core.split(bgr, channels)
            for (ch in channels) {
                normalizedChannels.add(removeShadowSingleChannel(ch))
            }
            Core.merge(normalizedChannels, merged)
            Core.LUT(merged, lut, curved)
            applyUnsharpMask(curved, sharpened, amount = 0.55, sigma = 1.1)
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

    private fun enhanceBlackWhiteDocument(bgr: Mat, outRgba: Mat) {
        val gray = Mat()
        val shadowFree = Mat()
        val denoised = Mat()
        val sharpened = Mat()
        val lut = buildToneCurveLut(blackPoint = 110.0, whitePoint = 205.0, gamma = 1.2)
        val finalGray = Mat()

        try {
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)
            val norm = removeShadowSingleChannel(gray)
            try {
                norm.copyTo(shadowFree)
            } finally {
                norm.release()
            }
            Imgproc.GaussianBlur(shadowFree, denoised, Size(3.0, 3.0), 0.55)
            applyUnsharpMask(denoised, sharpened, amount = 0.7, sigma = 1.0)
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

    private fun enhanceGrayscaleDocument(bgr: Mat, outRgba: Mat) {
        val gray = Mat()
        val sharpened = Mat()
        val lut = buildToneCurveLut(blackPoint = 28.0, whitePoint = 220.0, gamma = 1.05)
        val curved = Mat()

        try {
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)
            val norm = removeShadowSingleChannel(gray)
            try {
                Core.LUT(norm, lut, curved)
                applyUnsharpMask(curved, sharpened, amount = 0.45, sigma = 1.05)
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

    private fun removeShadowSingleChannel(channel: Mat): Mat {
        val smallW = (channel.cols() / 2).coerceAtLeast(64)
        val smallH = (channel.rows() / 2).coerceAtLeast(64)

        val small = Mat()
        val closed = Mat()
        val medianBg = Mat()
        val bgSmall = Mat()
        val bgFull = Mat()
        val chFloat = Mat()
        val bgFloat = Mat()
        val divided = Mat()
        val result = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(19.0, 19.0))

        try {
            Imgproc.resize(channel, small, Size(smallW.toDouble(), smallH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.morphologyEx(small, closed, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.medianBlur(closed, medianBg, 11)
            Imgproc.GaussianBlur(medianBg, bgSmall, Size(5.0, 5.0), 0.0)
            Imgproc.resize(bgSmall, bgFull, channel.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)

            channel.convertTo(chFloat, CvType.CV_32F)
            bgFull.convertTo(bgFloat, CvType.CV_32F)
            Core.add(bgFloat, Scalar(1.0), bgFloat)
            Core.divide(chFloat, bgFloat, divided, 255.0)
            divided.convertTo(result, CvType.CV_8U)
            return result
        } finally {
            small.release()
            closed.release()
            medianBg.release()
            bgSmall.release()
            bgFull.release()
            chFloat.release()
            bgFloat.release()
            divided.release()
            kernel.release()
        }
    }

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
