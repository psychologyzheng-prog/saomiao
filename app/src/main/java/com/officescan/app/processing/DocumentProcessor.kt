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
import org.opencv.core.MatOfDouble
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
import kotlin.math.atan2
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
    private const val WARP_MAX_EDGE = 3200.0

    internal const val TOUCH_TOP = 1
    internal const val TOUCH_BOTTOM = 2
    internal const val TOUCH_LEFT = 4
    internal const val TOUCH_RIGHT = 8

    private data class QuadCandidate(
        val points: Array<Point>,
        val score: Double
    )

    internal data class Line2D(
        val vx: Double,
        val vy: Double,
        val x0: Double,
        val y0: Double
    )

    private data class FittedEdge(
        val line: Line2D,
        val hitRatio: Double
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

            // 策略 1B（专治装订页翻折连体）：用折缝暗影强边缘把白纸前景掩码切开，分离翻起页与当前主页面
            collectFromEdgeSlicedPaperMask(paperScore, lChannel, imgW, imgH, fastMode, candidates)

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
            // 正式裁切向内微收 0.6%（约 1mm），优先切净纸张外沿漏出的桌面细边
            return if (fastMode) rawCorners else insetCornersSlightly(rawCorners, 0.006f)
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

    /**
     * 装订页分离策略：在白纸 Otsu 前景掩码中扣掉强折缝边缘，使翻折起来的上一页与当前主页面分离成独立轮廓。
     */
    private fun collectFromEdgeSlicedPaperMask(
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

        val roi = Mat(paperScore, Rect(marginX, marginY, roiW, roiH))
        val roiTmp = Mat()
        val paperMask = Mat()
        val blurredL = Mat()
        val creaseEdges = Mat()
        val invEdges = Mat()
        val sliced = Mat()
        val edgeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        val openKernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_RECT,
            Size(if (fastMode) 5.0 else 7.0, if (fastMode) 5.0 else 7.0)
        )

        try {
            val thresh = Imgproc.threshold(
                roi,
                roiTmp,
                0.0,
                255.0,
                Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU
            )
            Imgproc.threshold(paperScore, paperMask, thresh, 255.0, Imgproc.THRESH_BINARY)

            Imgproc.GaussianBlur(lChannel, blurredL, Size(3.0, 3.0), 0.0)
            Imgproc.Canny(blurredL, creaseEdges, 28.0, 88.0)
            Imgproc.dilate(creaseEdges, creaseEdges, edgeKernel)
            Core.bitwise_not(creaseEdges, invEdges)

            Core.bitwise_and(paperMask, invEdges, sliced)
            Imgproc.morphologyEx(sliced, sliced, Imgproc.MORPH_OPEN, openKernel)
            extractCandidatesFromContours(sliced, paperScore, lChannel, imgW, imgH, out)
        } finally {
            roi.release()
            roiTmp.release()
            paperMask.release()
            blurredL.release()
            creaseEdges.release()
            invEdges.release()
            sliced.release()
            edgeKernel.release()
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
            val fittedEdges = ArrayList<FittedEdge>(4)

            for (edgeIdx in 0 until 4) {
                val pStart = initial[edgeIdx]
                val pEnd = initial[(edgeIdx + 1) % 4]
                val edge = fitSingleEdgeLine(pStart, pEnd, gradMag, imgW, imgH, searchHalfPx, sampleCount)
                    ?: return null
                fittedEdges.add(edge)
            }

            // 依次求相邻两条拟合直线的交点：
            // Top(0) ∩ Left(3) = TL, Top(0) ∩ Right(1) = TR, Right(1) ∩ Bottom(2) = BR, Bottom(2) ∩ Left(3) = BL
            val tl = intersectLines(fittedEdges[3].line, fittedEdges[0].line) ?: return null
            val tr = intersectLines(fittedEdges[0].line, fittedEdges[1].line) ?: return null
            val br = intersectLines(fittedEdges[1].line, fittedEdges[2].line) ?: return null
            val bl = intersectLines(fittedEdges[2].line, fittedEdges[3].line) ?: return null

            val quad = arrayOf(tl, tr, br, bl)
            val hitRatios = DoubleArray(4) { i -> fittedEdges[i].hitRatio }
            // 三点定第四点：若 3 个角清晰规整，仅 1 个角被翻折页/手指破坏，则由其余 3 点自动推算精修第 4 点
            return repairOccludedCornerFromThreeGood(quad, hitRatios, imgW, imgH)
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
    ): FittedEdge? {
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

        val hitRatio = peakPoints.size.toDouble() / sampleCount.coerceAtLeast(1)
        // 哪怕某条边有一半被装订页盖住，只要剩余 >= 1/3（且至少 6 点）清晰可见，就能用可见段拟合出真实纸边直线
        if (peakPoints.size < max(6, sampleCount / 3)) {
            return FittedEdge(Line2D(dx / len, dy / len, p1.x, p1.y), hitRatio)
        }

        val ptsMat = MatOfPoint2f(*peakPoints.toTypedArray())
        val lineMat = Mat()
        return try {
            Imgproc.fitLine(ptsMat, lineMat, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
            val arr = FloatArray(4)
            lineMat.get(0, 0, arr)
            FittedEdge(
                line = Line2D(arr[0].toDouble(), arr[1].toDouble(), arr[2].toDouble(), arr[3].toDouble()),
                hitRatio = hitRatio
            )
        } finally {
            ptsMat.release()
            lineMat.release()
        }
    }

    /**
     * 三点定第四点修复：
     * 检查 4 个角点的邻边置信度与角度规整度。若恰好 1 个角点（如左上装订翻折角）异常，
     * 而其余 3 个角点及两条对边清晰可靠，则用这 3 个点推算定位第 4 个点。
     */
    internal fun repairOccludedCornerFromThreeGood(
        quad: Array<Point>,
        edgeHits: DoubleArray,
        imgW: Int,
        imgH: Int
    ): Array<Point> {
        val angles = DoubleArray(4) { i ->
            cornerAngleDegrees(quad[(i + 3) % 4], quad[i], quad[(i + 1) % 4])
        }
        // 边索引：0=Top(0-1), 1=Right(1-2), 2=Bottom(2-3), 3=Left(3-0)
        // 角 i 的两条邻边为 edge[(i + 3) % 4] 和 edge[i]；对角 (i + 2) % 4 的两条邻边为清晰主边
        var worstIdx = -1
        var worstScore = Double.MAX_VALUE

        for (i in 0 until 4) {
            val adjEdgeA = edgeHits[(i + 3) % 4]
            val adjEdgeB = edgeHits[i]
            val oppEdgeA = edgeHits[(i + 1) % 4]
            val oppEdgeB = edgeHits[(i + 2) % 4]
            val angleErr = abs(angles[i] - 90.0)
            val oppAngleErr = abs(angles[(i + 2) % 4] - 90.0)

            val otherTwoStable = oppEdgeA >= 0.55 && oppEdgeB >= 0.55 && oppAngleErr <= 16.0
            val thisCornerCorrupted = (adjEdgeA < 0.48 && adjEdgeB < 0.48) ||
                (angleErr > 22.0 && min(adjEdgeA, adjEdgeB) < 0.58)

            if (otherTwoStable && thisCornerCorrupted) {
                val cornerConfidence = (adjEdgeA + adjEdgeB) - angleErr * 0.03
                if (cornerConfidence < worstScore) {
                    worstScore = cornerConfidence
                    worstIdx = i
                }
            }
        }

        if (worstIdx == -1) return quad

        val pNext = quad[(worstIdx + 1) % 4]
        val pOpp = quad[(worstIdx + 2) % 4]
        val pPrev = quad[(worstIdx + 3) % 4]
        val predicted = Point(
            pNext.x + pPrev.x - pOpp.x,
            pNext.y + pPrev.y - pOpp.y
        )

        if (predicted.x !in (-imgW * 0.04)..(imgW * 1.04) ||
            predicted.y !in (-imgH * 0.04)..(imgH * 1.04)
        ) {
            return quad
        }

        val repaired = quad.copyOf()
        repaired[worstIdx] = predicted
        // 仅在推算后的 4 角整体更接近矩形时采纳，避免误改正常透视
        val oldErr = (0 until 4).sumOf { abs(angles[it] - 90.0) }
        val newErr = (0 until 4).sumOf {
            abs(cornerAngleDegrees(repaired[(it + 3) % 4], repaired[it], repaired[(it + 1) % 4]) - 90.0)
        }
        return if (newErr < oldErr - 4.0) repaired else quad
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
        val normalDrift = max(imgW, imgH) * 0.08
        val repairedCornerMaxDrift = max(imgW, imgH) * 0.24
        var largeDriftCount = 0
        for (i in 0 until 4) {
            val p = refined[i]
            if (p.x < -imgW * 0.04 || p.x > imgW * 1.04 || p.y < -imgH * 0.04 || p.y > imgH * 1.04) {
                return false
            }
            val drift = hypot(p.x - initial[i].x, p.y - initial[i].y)
            if (drift > repairedCornerMaxDrift) return false
            if (drift > normalDrift) largeDriftCount++
        }
        // 允许最多 1 个被遮挡/翻折的角点做较大幅度回正（三点定第四点），其余 3 点保持稳定
        if (largeDriftCount > 1) return false
        for (i in 0 until 4) {
            val angle = cornerAngleDegrees(refined[(i + 3) % 4], refined[i], refined[(i + 1) % 4])
            if (angle < 44.0 || angle > 136.0) return false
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

                val candidateQuads = fitQuadsFromContour(contour, area, imgW, imgH)
                for (quad in candidateQuads) {
                    val ordered = orderPoints(quad)
                    val score = evaluateCandidate(ordered, paperScore, lChannel, imgW, imgH)
                    if (score > 0.0) {
                        out.add(QuadCandidate(ordered, score))
                    }
                }
            }
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
        }
    }

    /**
     * 同时支持标准 4 角纸张与「装订页翻折/缺一角的 5 边形纸张」：
     * 当凸包简化为 5 边形（4 条真纸边 + 1 条斜折边）时，自动跳过斜折边、延长其余 4 条真纸边求交点还原被遮挡的第 4 角！
     */
    private fun fitQuadsFromContour(
        contour: MatOfPoint,
        contourArea: Double,
        imgW: Int,
        imgH: Int
    ): List<Array<Point>> {
        val results = ArrayList<Array<Point>>(3)
        val hullIndices = MatOfInt()
        try {
            Imgproc.convexHull(contour, hullIndices)
            val srcPts = contour.toArray()
            val idxArr = hullIndices.toArray()
            if (idxArr.size < 4) return results

            val hullPts = Array(idxArr.size) { i -> srcPts[idxArr[i]] }
            val hull2f = MatOfPoint2f(*hullPts)
            val approx = MatOfPoint2f()
            try {
                val peri = Imgproc.arcLength(hull2f, true)

                // 1) 标准 4 顶点逼近
                var eps = 0.015
                var foundQuad = false
                while (eps <= 0.09) {
                    Imgproc.approxPolyDP(hull2f, approx, eps * peri, true)
                    val pts = approx.toArray()
                    if (pts.size == 4) {
                        results.add(pts)
                        foundQuad = true
                        break
                    }
                    eps += 0.008
                }

                // 2) 缺角 5 边形补全（专门针对左上角装订页翻折把一角斜切掉的情况）
                for (pentEps in listOf(0.018, 0.028, 0.04)) {
                    Imgproc.approxPolyDP(hull2f, approx, pentEps * peri, true)
                    val pts = approx.toArray()
                    if (pts.size == 5) {
                        completePentagonToQuads(pts, imgW, imgH, results)
                        break
                    }
                }

                // 3) 兜底：轮廓高度接近矩形时取最小外接矩形
                if (!foundQuad && results.isEmpty()) {
                    val rotatedRect = Imgproc.minAreaRect(hull2f)
                    val rectArea = rotatedRect.size.width * rotatedRect.size.height
                    if (rectArea > 0.0 && (contourArea / rectArea) > 0.84) {
                        val boxPts = Array(4) { Point() }
                        rotatedRect.points(boxPts)
                        results.add(boxPts)
                    }
                }
                return results
            } finally {
                hull2f.release()
                approx.release()
            }
        } finally {
            hullIndices.release()
        }
    }

    internal fun completePentagonToQuads(
        pent: Array<Point>,
        imgW: Int,
        imgH: Int,
        out: MutableList<Array<Point>>
    ) {
        val edgeLines = Array(5) { i ->
            val p1 = pent[i]
            val p2 = pent[(i + 1) % 5]
            val dx = p2.x - p1.x
            val dy = p2.y - p1.y
            val len = hypot(dx, dy).coerceAtLeast(1e-5)
            Line2D(dx / len, dy / len, p1.x, p1.y)
        }

        // 轮流跳过 5 条边中的 1 条（假定它是装订翻折形成的斜切边），用其余 4 条边按顺序求交点
        for (skip in 0 until 5) {
            val kept = Array(4) { k -> edgeLines[(skip + 1 + k) % 5] }
            val c0 = intersectLines(kept[3], kept[0]) ?: continue
            val c1 = intersectLines(kept[0], kept[1]) ?: continue
            val c2 = intersectLines(kept[1], kept[2]) ?: continue
            val c3 = intersectLines(kept[2], kept[3]) ?: continue
            val quad = arrayOf(c0, c1, c2, c3)
            val allInRange = quad.all { p ->
                p.x in (-imgW * 0.08)..(imgW * 1.08) && p.y in (-imgH * 0.08)..(imgH * 1.08)
            }
            if (allInRange) {
                out.add(quad)
            }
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
            // 放宽内角范围至 44°~136°，支持坐姿大角度斜拍形成的明显梯形纸张
            if (angle < 44.0 || angle > 136.0) return -1.0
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
        if (aspect > 2.6) return -1.0

        // 放宽对边透视比至 2.25 倍，大斜角俯拍也能稳定识别
        val wRatio = max(topW, botW) / min(topW, botW).coerceAtLeast(1.0)
        val hRatio = max(leftH, rightH) / min(leftH, rightH).coerceAtLeast(1.0)
        if (wRatio > 2.25 || hRatio > 2.25) return -1.0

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
     * 执行 3D 透视比例拉直、画面强化、文字行自动水平摆正、旋转，并按需烘焙手写批注与马赛克。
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

        // 视觉文字行自动摆正（已合成好的全图原图如身份证 A4 跳过，其余文档均自动校准 ±10° 内的倾斜）
        val skipDeskew = (corners == DocumentCorners.FULL_IMAGE && filterMode == FilterMode.ORIGINAL)
        val deskewed = if (skipDeskew) {
            enhanced
        } else {
            autoDeskewTextLines(enhanced, fillWhite = filterMode != FilterMode.ORIGINAL).also {
                if (it !== enhanced) enhanced.recycle()
            }
        }

        // 边缘背景自动洁净：清除紧贴四边的桌面漏底细条与折角黑三角（原图模式保留原貌）
        val cleaned = if (filterMode != FilterMode.ORIGINAL && corners != DocumentCorners.FULL_IMAGE) {
            cleanBorderArtifacts(deskewed).also {
                if (it !== deskewed) deskewed.recycle()
            }
        } else {
            deskewed
        }

        val normalizedRot = ((rotationDegrees % 360) + 360) % 360
        val oriented = if (normalizedRot == 0) {
            cleaned
        } else {
            val rotated = BitmapUtils.rotateBitmap(cleaned, normalizedRot)
            if (rotated !== cleaned) cleaned.recycle()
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

        val rawPts = arrayOf(
            Point(corners.topLeft.x * w, corners.topLeft.y * h),
            Point(corners.topRight.x * w, corners.topRight.y * h),
            Point(corners.bottomRight.x * w, corners.bottomRight.y * h),
            Point(corners.bottomLeft.x * w, corners.bottomLeft.y * h)
        )
        // 若传入四角本身已是顺时针凸四边形（如用户手动微调大倾角票据），保留其明确角点顺序，仅在自交/乱序时重排
        val ordered = if (isConvexClockwiseQuad(rawPts)) rawPts else orderPoints(rawPts)

        val widthTop = hypot(ordered[1].x - ordered[0].x, ordered[1].y - ordered[0].y)
        val widthBottom = hypot(ordered[2].x - ordered[3].x, ordered[2].y - ordered[3].y)
        val heightLeft = hypot(ordered[3].x - ordered[0].x, ordered[3].y - ordered[0].y)
        val heightRight = hypot(ordered[2].x - ordered[1].x, ordered[2].y - ordered[1].y)

        val rawW = max(widthTop, widthBottom).coerceAtLeast(100.0)
        val rawH = max(heightLeft, heightRight).coerceAtLeast(100.0)
        val wRatio = max(widthTop, widthBottom) / min(widthTop, widthBottom).coerceAtLeast(1.0)
        val hRatio = max(heightLeft, heightRight) / min(heightLeft, heightRight).coerceAtLeast(1.0)

        // 仅在存在明显斜拍梯形透视（对边长度差 > 8%）时启用 3D 长宽比恢复，正俯拍直接保持原始精准比例
        val trueAspect = if (max(wRatio, hRatio) > 1.08) {
            estimateTrueRectAspectRatio(ordered, w, h)
        } else null
        var targetW = rawW
        var targetH = rawH
        if (trueAspect != null) {
            if (trueAspect >= 1.0) {
                targetW = max(rawW, rawH * trueAspect)
                targetH = targetW / trueAspect
            } else {
                targetH = max(rawH, rawW / trueAspect)
                targetW = targetH * trueAspect
            }
        }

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
     * 基于单目相机中心投影几何（Zhang & He），从四个梯形角点反推出纸张真实的 3D 物理宽高比（W/H）。
     */
    internal fun estimateTrueRectAspectRatio(
        ordered: Array<Point>,
        imgW: Double,
        imgH: Double
    ): Double? {
        val u0 = imgW * 0.5
        val v0 = imgH * 0.5
        // m1=TL, m2=TR, m3=BL, m4=BR（注意顺序对应矩形邻边）
        val m1x = ordered[0].x - u0
        val m1y = ordered[0].y - v0
        val m2x = ordered[1].x - u0
        val m2y = ordered[1].y - v0
        val m3x = ordered[3].x - u0
        val m3y = ordered[3].y - v0
        val m4x = ordered[2].x - u0
        val m4y = ordered[2].y - v0

        fun det3(ax: Double, ay: Double, bx: Double, by: Double, cx: Double, cy: Double): Double {
            return ax * (by - cy) - ay * (bx - cx) + (bx * cy - by * cx)
        }

        val denom = det3(m2x, m2y, m3x, m3y, m4x, m4y)
        if (abs(denom) < 1e-4) return null

        val k2 = det3(m1x, m1y, m3x, m3y, m4x, m4y) / denom
        val k3 = det3(m2x, m2y, m1x, m1y, m4x, m4y) / denom
        if (k2 <= 0.1 || k3 <= 0.1) return null

        val maxDim = max(imgW, imgH)
        // 现代手机主摄等效约 23~24mm（4:3 传感器焦距约为长边的 0.68 倍），确保单灭点正坐俯拍时物理比例精准
        val defaultF = maxDim * 0.68
        val minF2 = (maxDim * 0.45).pow(2)
        val maxF2 = (maxDim * 2.4).pow(2)

        val f2 = if (abs(k2 - 1.0) > 0.03 && abs(k3 - 1.0) > 0.03) {
            val num = -((k2 * m2x - m1x) * (k3 * m3x - m1x) + (k2 * m2y - m1y) * (k3 * m3y - m1y))
            val den = (k2 - 1.0) * (k3 - 1.0)
            val solved = num / den
            if (solved in minF2..maxF2) solved else defaultF * defaultF
        } else {
            defaultF * defaultF
        }

        val lenW = kotlin.math.sqrt(
            (k2 * m2x - m1x).pow(2) + (k2 * m2y - m1y).pow(2) + (k2 - 1.0).pow(2) * f2
        )
        val lenH = kotlin.math.sqrt(
            (k3 * m3x - m1x).pow(2) + (k3 * m3y - m1y).pow(2) + (k3 - 1.0).pow(2) * f2
        )
        if (lenW < 1e-3 || lenH < 1e-3) return null

        val ratio = lenW / lenH
        if (ratio !in 0.42..2.35) return null
        return ratio
    }

    /**
     * 视觉文字行自动摆正（无偏相邻行跳变能量最大化，精度 ±0.2°）：
     * - 仅取中心 60%×60% 纯正文区域，完全避开左上角折页黑线与四周边缘
     * - 评分仅统计旋转后无角部裁剪干扰的中间行相邻差平方和 sum((r[y+1]-r[y])^2)，彻底杜绝大角度偏差误转
     */
    private fun autoDeskewTextLines(source: Bitmap, fillWhite: Boolean): Bitmap {
        val rgba = Mat()
        val gray = Mat()
        val roiGray = Mat()
        val small = Mat()
        val invBinary = Mat()
        val connected = Mat()
        val hKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 1.0))

        try {
            Utils.bitmapToMat(source, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)

            // 取中心 60%×60% 纯正文区域，彻底避开左上角折页黑线与页边
            val mx = (gray.cols() * 0.20).roundToInt().coerceAtLeast(1)
            val my = (gray.rows() * 0.20).roundToInt().coerceAtLeast(1)
            val rw = (gray.cols() - mx * 2).coerceAtLeast(32)
            val rh = (gray.rows() - my * 2).coerceAtLeast(32)
            val sub = Mat(gray, Rect(mx, my, rw, rh))
            try {
                sub.copyTo(roiGray)
            } finally {
                sub.release()
            }

            val scale = minOf(1.0, 260.0 / max(roiGray.cols(), roiGray.rows()))
            Imgproc.resize(
                roiGray,
                small,
                Size(
                    (roiGray.cols() * scale).roundToInt().coerceAtLeast(32).toDouble(),
                    (roiGray.rows() * scale).roundToInt().coerceAtLeast(32).toDouble()
                ),
                0.0,
                0.0,
                Imgproc.INTER_AREA
            )

            Imgproc.threshold(small, invBinary, 0.0, 255.0, Imgproc.THRESH_BINARY_INV + Imgproc.THRESH_OTSU)
            val inkRatio = Core.countNonZero(invBinary).toDouble() / (invBinary.cols() * invBinary.rows())
            if (inkRatio < 0.02 || inkRatio > 0.40) return source

            Imgproc.dilate(invBinary, connected, hKernel)

            val zeroScore = computeRowTransitionEnergy(connected, 0.0)
            if (zeroScore <= 1e-6) return source
            var bestAngle = 0.0
            var bestScore = zeroScore

            // 粗搜：-8° ~ +8°，步长 1°
            var angle = -8.0
            while (angle <= 8.01) {
                val s = computeRowTransitionEnergy(connected, angle)
                if (s > bestScore) {
                    bestScore = s
                    bestAngle = angle
                }
                angle += 1.0
            }

            // 精搜：最佳角度附近 ±1°，步长 0.2°
            val coarseBest = bestAngle
            angle = coarseBest - 1.0
            while (angle <= coarseBest + 1.01) {
                val s = computeRowTransitionEnergy(connected, angle)
                if (s > bestScore) {
                    bestScore = s
                    bestAngle = angle
                }
                angle += 0.2
            }

            // 严格门槛：倾角 >= 0.7° 且水平对齐清晰度显著优于 0°（提升 >= 15%）才执行摆正，原本就正的页面绝不误转
            if (abs(bestAngle) < 0.7 || bestScore <= zeroScore * 1.15) {
                return source
            }

            val fullCenter = Point(rgba.cols() / 2.0, rgba.rows() / 2.0)
            val rotMat = Imgproc.getRotationMatrix2D(fullCenter, bestAngle, 1.0)
            val rotatedFull = Mat()
            return try {
                val borderMode = if (fillWhite) Core.BORDER_CONSTANT else Core.BORDER_REPLICATE
                val borderVal = Scalar(255.0, 255.0, 255.0, 255.0)
                Imgproc.warpAffine(
                    rgba,
                    rotatedFull,
                    rotMat,
                    rgba.size(),
                    Imgproc.INTER_CUBIC,
                    borderMode,
                    borderVal
                )
                Bitmap.createBitmap(rotatedFull.cols(), rotatedFull.rows(), Bitmap.Config.ARGB_8888).also { outBmp ->
                    Utils.matToBitmap(rotatedFull, outBmp)
                }
            } finally {
                rotMat.release()
                rotatedFull.release()
            }
        } catch (_: Throwable) {
            return source
        } finally {
            rgba.release()
            gray.release()
            roiGray.release()
            small.release()
            invBinary.release()
            connected.release()
            hKernel.release()
        }
    }

    /**
     * 边缘背景与黑角自动洁净（专杀四边漏出的木桌细条、边缘暗影条与角落黑色三角）：
     * 仅清理与最外沿 3px 相连、且局限在边缘 14% 宽度或高度内的非白连通块，
     * 绝不误伤正文文字、手写批注、红章或整页大边框。
     */
    private fun cleanBorderArtifacts(source: Bitmap): Bitmap {
        val rgba = Mat()
        val smallRgba = Mat()
        val bgr = Mat()
        val hsv = Mat()
        val gray = Mat()
        val hsvChannels = ArrayList<Mat>(3)
        val darkMask = Mat()
        val coloredMask = Mat()
        val nonWhite = Mat()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        val wipeSmall = Mat()
        val wipeFull = Mat()
        val bridgeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        val haloKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0))

        try {
            Utils.bitmapToMat(source, rgba)
            val fullW = rgba.cols()
            val fullH = rgba.rows()
            val scale = minOf(1.0, 640.0 / max(fullW, fullH))
            val sw = (fullW * scale).roundToInt().coerceAtLeast(32)
            val sh = (fullH * scale).roundToInt().coerceAtLeast(32)

            Imgproc.resize(rgba, smallRgba, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.cvtColor(smallRgba, bgr, Imgproc.COLOR_RGBA2BGR)
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)
            Imgproc.cvtColor(bgr, hsv, Imgproc.COLOR_BGR2HSV)
            Core.split(hsv, hsvChannels)

            // 检测非纯白像素：偏暗（黑角/暗影）或带明显颜色（棕/黄木桌边缘）
            Imgproc.threshold(gray, darkMask, 236.0, 255.0, Imgproc.THRESH_BINARY_INV)
            Imgproc.threshold(hsvChannels[1], coloredMask, 28.0, 255.0, Imgproc.THRESH_BINARY)
            Core.bitwise_or(darkMask, coloredMask, nonWhite)
            Imgproc.dilate(nonWhite, nonWhite, bridgeKernel)

            val numLabels = Imgproc.connectedComponentsWithStats(nonWhite, labels, stats, centroids)
            if (numLabels <= 1) return source

            val labelsArr = IntArray(sw * sh)
            labels.get(0, 0, labelsArr)
            val statsArr = IntArray(numLabels * 5)
            stats.get(0, 0, statsArr)

            // 按边分别记录接触图像最外沿 3 像素的连通块掩码（区分上下左右贴边）
            val touchMask = IntArray(numLabels)
            val borderThickness = 3
            for (y in 0 until sh) {
                val rowOff = y * sw
                if (y < borderThickness) {
                    for (x in 0 until sw) {
                        val lbl = labelsArr[rowOff + x]
                        if (lbl > 0) touchMask[lbl] = touchMask[lbl] or TOUCH_TOP
                    }
                }
                if (y >= sh - borderThickness) {
                    for (x in 0 until sw) {
                        val lbl = labelsArr[rowOff + x]
                        if (lbl > 0) touchMask[lbl] = touchMask[lbl] or TOUCH_BOTTOM
                    }
                }
                for (x in 0 until borderThickness) {
                    val l1 = labelsArr[rowOff + x]
                    if (l1 > 0) touchMask[l1] = touchMask[l1] or TOUCH_LEFT
                    val l2 = labelsArr[rowOff + (sw - 1 - x)]
                    if (l2 > 0) touchMask[l2] = touchMask[l2] or TOUCH_RIGHT
                }
            }

            // 按接触边方向校验向页内侵入深度，仅擦除紧贴边缘的细条或角落小三角，绝不误擦延伸进页面的正文横线或贴边文字
            val shouldWipe = BooleanArray(numLabels)
            var hasAnythingToWipe = false
            for (lbl in 1 until numLabels) {
                val mask = touchMask[lbl]
                if (mask == 0) continue
                val base = lbl * 5
                val compLeft = statsArr[base + Imgproc.CC_STAT_LEFT]
                val compTop = statsArr[base + Imgproc.CC_STAT_TOP]
                val compW = statsArr[base + Imgproc.CC_STAT_WIDTH]
                val compH = statsArr[base + Imgproc.CC_STAT_HEIGHT]
                if (shouldWipeBorderComponent(mask, compLeft, compTop, compW, compH, sw, sh)) {
                    shouldWipe[lbl] = true
                    hasAnythingToWipe = true
                }
            }

            if (hasAnythingToWipe) {
                val maskBytes = ByteArray(sw * sh)
                for (i in labelsArr.indices) {
                    val lbl = labelsArr[i]
                    if (lbl > 0 && shouldWipe[lbl]) {
                        maskBytes[i] = 255.toByte()
                    }
                }
                wipeSmall.create(sh, sw, CvType.CV_8U)
                wipeSmall.put(0, 0, maskBytes)
                // 略微外扩几个像素，把黑角/木桌边缘的锯齿羽化一起洗净
                Imgproc.dilate(wipeSmall, wipeSmall, haloKernel)
                Imgproc.resize(wipeSmall, wipeFull, rgba.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
                Imgproc.threshold(wipeFull, wipeFull, 30.0, 255.0, Imgproc.THRESH_BINARY)
                rgba.setTo(Scalar(255.0, 255.0, 255.0, 255.0), wipeFull)
            }

            // 对最外沿 2~3 像素做齐边纯白修饰，彻底杜绝纸张边沿残余黑细线
            val rim = (min(fullW, fullH) * 0.003).roundToInt().coerceIn(2, 6)
            val white = Scalar(255.0, 255.0, 255.0, 255.0)
            Imgproc.rectangle(rgba, Point(0.0, 0.0), Point(fullW.toDouble(), rim.toDouble()), white, -1)
            Imgproc.rectangle(rgba, Point(0.0, (fullH - rim).toDouble()), Point(fullW.toDouble(), fullH.toDouble()), white, -1)
            Imgproc.rectangle(rgba, Point(0.0, 0.0), Point(rim.toDouble(), fullH.toDouble()), white, -1)
            Imgproc.rectangle(rgba, Point((fullW - rim).toDouble(), 0.0), Point(fullW.toDouble(), fullH.toDouble()), white, -1)

            return Bitmap.createBitmap(fullW, fullH, Bitmap.Config.ARGB_8888).also { outBmp ->
                Utils.matToBitmap(rgba, outBmp)
            }
        } catch (_: Throwable) {
            return source
        } finally {
            rgba.release()
            smallRgba.release()
            bgr.release()
            hsv.release()
            gray.release()
            hsvChannels.forEach { it.release() }
            darkMask.release()
            coloredMask.release()
            nonWhite.release()
            labels.release()
            stats.release()
            centroids.release()
            wipeSmall.release()
            wipeFull.release()
            bridgeKernel.release()
            haloKernel.release()
        }
    }

    /**
     * 无偏文字行水平对齐评分：
     * 只截取旋转后完全无角部空白裁切的中间 70% 区域，计算相邻行投影差的平方和 sum((r[y+1]-r[y])^2)。
     * 文字行越水平，行与行之间的黑白交替跳变越剧烈，得分达到尖锐最大值；空白区贡献为 0，零大角度偏置。
     */
    private fun computeRowTransitionEnergy(binaryText: Mat, angleDeg: Double): Double {
        val center = Point(binaryText.cols() / 2.0, binaryText.rows() / 2.0)
        val rotMat = Imgproc.getRotationMatrix2D(center, angleDeg, 1.0)
        val rotated = Mat()
        val rowSums = Mat()
        return try {
            Imgproc.warpAffine(
                binaryText,
                rotated,
                rotMat,
                binaryText.size(),
                Imgproc.INTER_NEAREST,
                Core.BORDER_CONSTANT,
                Scalar(0.0)
            )
            val ix = (rotated.cols() * 0.15).roundToInt().coerceAtLeast(1)
            val iy = (rotated.rows() * 0.15).roundToInt().coerceAtLeast(1)
            val iw = (rotated.cols() - ix * 2).coerceAtLeast(16)
            val ih = (rotated.rows() - iy * 2).coerceAtLeast(16)
            val inner = Mat(rotated, Rect(ix, iy, iw, ih))
            try {
                Core.reduce(inner, rowSums, 1, Core.REDUCE_SUM, CvType.CV_32F)
            } finally {
                inner.release()
            }
            val n = rowSums.rows()
            if (n < 4) return 0.0
            val vals = FloatArray(n)
            rowSums.get(0, 0, vals)
            var energy = 0.0
            for (i in 0 until n - 1) {
                val diff = (vals[i + 1] - vals[i]).toDouble()
                energy += diff * diff
            }
            energy
        } finally {
            rotMat.release()
            rotated.release()
            rowSums.release()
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

    /**
     * 判断贴边非白连通块是否属于边缘漏底细条或角落折角黑三角：
     * - 单边细条：必须整体局限在对应边界 4.5% 厚度带内；
     * - 双邻边角落块：必须同时接触相邻两条边，且整体局限在 13%×13% 角落区域内。
     */
    internal fun shouldWipeBorderComponent(
        touchMask: Int,
        compLeft: Int,
        compTop: Int,
        compW: Int,
        compH: Int,
        sw: Int,
        sh: Int
    ): Boolean {
        if (touchMask == 0 || sw <= 0 || sh <= 0) return false
        val maxStripW = (sw * 0.045).roundToInt().coerceAtLeast(4)
        val maxStripH = (sh * 0.045).roundToInt().coerceAtLeast(4)
        val maxCornerW = (sw * 0.13).roundToInt().coerceAtLeast(8)
        val maxCornerH = (sh * 0.13).roundToInt().coerceAtLeast(8)

        val touchesTop = (touchMask and TOUCH_TOP) != 0
        val touchesBottom = (touchMask and TOUCH_BOTTOM) != 0
        val touchesLeft = (touchMask and TOUCH_LEFT) != 0
        val touchesRight = (touchMask and TOUCH_RIGHT) != 0

        if (touchesTop && (compTop + compH) <= maxStripH) return true
        if (touchesBottom && compTop >= sh - maxStripH) return true
        if (touchesLeft && (compLeft + compW) <= maxStripW) return true
        if (touchesRight && compLeft >= sw - maxStripW) return true

        if (touchesTop && touchesLeft && (compLeft + compW) <= maxCornerW && (compTop + compH) <= maxCornerH) return true
        if (touchesTop && touchesRight && compLeft >= sw - maxCornerW && (compTop + compH) <= maxCornerH) return true
        if (touchesBottom && touchesLeft && (compLeft + compW) <= maxCornerW && compTop >= sh - maxCornerH) return true
        if (touchesBottom && touchesRight && compLeft >= sw - maxCornerW && compTop >= sh - maxCornerH) return true

        return false
    }

    /**
     * 校验 4 个顶点在屏幕坐标系（x 向右、y 向下）中是否已构成严格顺时针凸四边形（无自交领结）。
     */
    internal fun isConvexClockwiseQuad(points: Array<Point>): Boolean {
        if (points.size != 4) return false
        for (i in 0 until 4) {
            val p0 = points[i]
            val p1 = points[(i + 1) % 4]
            val p2 = points[(i + 2) % 4]
            val e1x = p1.x - p0.x
            val e1y = p1.y - p0.y
            val e2x = p2.x - p1.x
            val e2y = p2.y - p1.y
            val cross = e1x * e2y - e1y * e2x
            if (cross <= 1e-3) return false
        }
        return true
    }

    /**
     * 基于质心极角顺时针排序 + 外接包围盒四角距离最小化匹配（左上、右上、右下、左下）：
     * - 从几何上彻底杜绝 x+y / y-x 启发式在大倾角或窄长票据下产生自交领结四边形；
     * - 对任意宽高比在 (-45°, +45°) 倾斜范围内均能无歧义还原四个角位。
     */
    internal fun orderPoints(points: Array<Point>): Array<Point> {
        require(points.size == 4) { "orderPoints requires exactly 4 points" }
        val cx = points.sumOf { it.x } * 0.25
        val cy = points.sumOf { it.y } * 0.25
        val cw = points.sortedBy { atan2(it.y - cy, it.x - cx) }

        val minX = cw.minOf { it.x }
        val maxX = cw.maxOf { it.x }
        val minY = cw.minOf { it.y }
        val maxY = cw.maxOf { it.y }
        val aabbCorners = arrayOf(
            Point(minX, minY),
            Point(maxX, minY),
            Point(maxX, maxY),
            Point(minX, maxY)
        )

        var bestShift = 0
        var bestCost = Double.MAX_VALUE
        for (shift in 0 until 4) {
            var cost = 0.0
            for (i in 0 until 4) {
                val p = cw[(shift + i) % 4]
                val target = aabbCorners[i]
                val dx = p.x - target.x
                val dy = p.y - target.y
                cost += dx * dx + dy * dy
            }
            if (cost < bestCost) {
                bestCost = cost
                bestShift = shift
            }
        }

        return Array(4) { i -> cw[(bestShift + i) % 4] }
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
