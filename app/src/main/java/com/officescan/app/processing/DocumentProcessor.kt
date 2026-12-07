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
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 纯离线文档处理引擎（基于 OpenCV）：
 * 1. 多策略融合自动识别文档四角（专克浅木桌、深色桌、彩色桌及轻微卷角）
 * 2. 透视变换拉直裁切
 * 3. 四档办公画面强化（重点优化去阴影与保留红公章）
 */
object DocumentProcessor {

    private const val DETECTION_MAX_EDGE = 640.0
    private const val FAST_DETECTION_MAX_EDGE = 420.0
    private const val WARP_MAX_EDGE = 2400.0

    private data class QuadCandidate(
        val points: Array<Point>,
        val score: Double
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
            // 中值滤波能有效抹平木桌纹理与文档小字，同时保留锐利的纸张直边
            val blurKernel = if (fastMode) 7 else 9
            Imgproc.medianBlur(bgr, smoothBgr, blurKernel)

            Imgproc.cvtColor(smoothBgr, hsv, Imgproc.COLOR_BGR2HSV)
            Imgproc.cvtColor(smoothBgr, lab, Imgproc.COLOR_BGR2Lab)
            Core.split(hsv, hsvChannels)
            Core.split(lab, labChannels)

            val sChannel = hsvChannels[1]
            val lChannel = labChannels[0]
            val aChannel = labChannels[1]
            val bChannel = labChannels[2]

            // 白纸显著性图：提高饱和度惩罚权重（L - 2.2*S），让暖黄木桌接近 0、纯白纸接近 180+，彻底杜绝把木桌当成白纸
            Core.addWeighted(lChannel, 1.0, sChannel, -2.2, 0.0, paperScore)

            val imgW = resized.cols()
            val imgH = resized.rows()
            val candidates = ArrayList<QuadCandidate>()

            // 策略 1：基于「白纸显著性图 (L - 1.8*S)」做 Otsu 阈值分割（浅木桌、办公桌主力）
            collectFromBinaryMask(
                sourceChannel = paperScore,
                invert = false,
                paperScore = paperScore,
                imgW = imgW,
                imgH = imgH,
                out = candidates
            )

            // 策略 2：基于低饱和度(S)反向分割（强力区分中性白纸与暖色木纹桌）
            collectFromBinaryMask(
                sourceChannel = sChannel,
                invert = true,
                paperScore = paperScore,
                imgW = imgW,
                imgH = imgH,
                out = candidates
            )

            // 策略 3：基于纯亮度(L) Otsu 分割（深色桌面、黑色桌垫主力）
            collectFromBinaryMask(
                sourceChannel = lChannel,
                invert = false,
                paperScore = paperScore,
                imgW = imgW,
                imgH = imgH,
                out = candidates
            )

            // 策略 4：非极速模式下补充 LAB 色度中性分割 + 多通道融合 Canny 边缘（兜底白桌/低对比度场景）
            if (!fastMode) {
                val diffA = Mat()
                val diffB = Mat()
                val chroma = Mat()
                try {
                    Core.absdiff(aChannel, Scalar(128.0), diffA)
                    Core.absdiff(bChannel, Scalar(128.0), diffB)
                    Core.add(diffA, diffB, chroma)
                    collectFromBinaryMask(
                        sourceChannel = chroma,
                        invert = true,
                        paperScore = paperScore,
                        imgW = imgW,
                        imgH = imgH,
                        out = candidates
                    )
                } finally {
                    diffA.release()
                    diffB.release()
                    chroma.release()
                }

                collectFromMultiChannelCanny(
                    channels = listOf(lChannel, aChannel, bChannel),
                    paperScore = paperScore,
                    imgW = imgW,
                    imgH = imgH,
                    out = candidates
                )
            } else if (candidates.isEmpty()) {
                // 极速模式下若分割未找到，再用轻量边缘检测兜底
                collectFromMultiChannelCanny(
                    channels = listOf(lChannel, bChannel),
                    paperScore = paperScore,
                    imgW = imgW,
                    imgH = imgH,
                    out = candidates
                )
            }

            val best = candidates.maxByOrNull { it.score } ?: return null
            val rawCorners = toNormalizedCorners(best.points, imgW.toFloat(), imgH.toFloat())
            // 正式裁切时向内微收 0.6%，干净切掉纸张边缘 2~3 像素的暗影边线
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

    private fun collectFromBinaryMask(
        sourceChannel: Mat,
        invert: Boolean,
        paperScore: Mat,
        imgW: Int,
        imgH: Int,
        out: MutableList<QuadCandidate>
    ) {
        val mask = Mat()
        val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(11.0, 11.0))
        val openKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(7.0, 7.0))
        try {
            val threshType = (if (invert) Imgproc.THRESH_BINARY_INV else Imgproc.THRESH_BINARY) +
                Imgproc.THRESH_OTSU
            Imgproc.threshold(sourceChannel, mask, 0.0, 255.0, threshType)
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, closeKernel)
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, openKernel)
            extractCandidatesFromContours(mask, paperScore, imgW, imgH, out)
        } finally {
            mask.release()
            closeKernel.release()
            openKernel.release()
        }
    }

    private fun collectFromMultiChannelCanny(
        channels: List<Mat>,
        paperScore: Mat,
        imgW: Int,
        imgH: Int,
        out: MutableList<QuadCandidate>
    ) {
        val combined = Mat.zeros(imgH, imgW, CvType.CV_8U)
        val blurred = Mat()
        val edged = Mat()
        val dilateKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
        val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0))
        try {
            for (ch in channels) {
                Imgproc.GaussianBlur(ch, blurred, Size(5.0, 5.0), 0.0)
                Imgproc.Canny(blurred, edged, 25.0, 85.0)
                Core.bitwise_or(combined, edged, combined)
            }
            Imgproc.dilate(combined, combined, dilateKernel)
            Imgproc.morphologyEx(combined, combined, Imgproc.MORPH_CLOSE, closeKernel)
            extractCandidatesFromContours(combined, paperScore, imgW, imgH, out)
        } finally {
            combined.release()
            blurred.release()
            edged.release()
            dilateKernel.release()
            closeKernel.release()
        }
    }

    private fun extractCandidatesFromContours(
        binaryOrEdge: Mat,
        paperScore: Mat,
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
                if (area < imageArea * 0.08 || area > imageArea * 0.96) continue

                val quad = fitQuadToContour(contour, area) ?: continue
                val ordered = orderPoints(quad)
                val score = evaluateCandidate(ordered, paperScore, imgW, imgH)
                if (score > 0.0) {
                    out.add(QuadCandidate(ordered, score))
                }
            }
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
        }
    }

    /**
     * 通过凸包 + 自适应多边形逼近拟合 4 个角点，解决轻微卷角或手指遮挡导致顶点多于 4 个的问题。
     */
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

                // 若轮廓非常接近矩形（矩形度 > 0.85），使用最小外接矩形四个顶点兜底
                val rotatedRect = Imgproc.minAreaRect(hull2f)
                val rectArea = rotatedRect.size.width * rotatedRect.size.height
                if (rectArea > 0.0 && (contourArea / rectArea) > 0.85) {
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

    /**
     * 对候选四边形进行几何校验与白纸对比度打分，分数 <= 0 表示剔除。
     */
    private fun evaluateCandidate(
        ordered: Array<Point>,
        paperScore: Mat,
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

        // 严格剔除贴着画面边缘的整张桌面假框（3 个以上角点紧贴画幅边缘时直接淘汰）
        val edgeMarginX = imgW * 0.02
        val edgeMarginY = imgH * 0.02
        val borderCornerCount = ordered.count { pt ->
            pt.x <= edgeMarginX || pt.x >= imgW - edgeMarginX ||
                pt.y <= edgeMarginY || pt.y >= imgH - edgeMarginY
        }
        if (borderCornerCount >= 3 && areaRatio > 0.72) return -1.0

        // 检查四个内角都在合理透视范围内（58° ~ 122°）
        var anglePenalty = 0.0
        for (i in 0 until 4) {
            val prev = ordered[(i + 3) % 4]
            val curr = ordered[i]
            val next = ordered[(i + 1) % 4]
            val angle = cornerAngleDegrees(prev, curr, next)
            if (angle < 58.0 || angle > 122.0) return -1.0
            anglePenalty += kotlin.math.abs(angle - 90.0)
        }

        // 检查宽高比在常见文档范围内
        val topW = hypot(ordered[1].x - ordered[0].x, ordered[1].y - ordered[0].y)
        val botW = hypot(ordered[2].x - ordered[3].x, ordered[2].y - ordered[3].y)
        val leftH = hypot(ordered[3].x - ordered[0].x, ordered[3].y - ordered[0].y)
        val rightH = hypot(ordered[2].x - ordered[1].x, ordered[2].y - ordered[1].y)
        val avgW = (topW + botW) * 0.5
        val avgH = (leftH + rightH) * 0.5
        if (min(avgW, avgH) < 40.0) return -1.0
        val aspect = max(avgW, avgH) / min(avgW, avgH)
        if (aspect > 2.5) return -1.0

        // 对边长度比例校验（透视变形通常不会超过 1.65 倍）
        val wRatio = max(topW, botW) / min(topW, botW).coerceAtLeast(1.0)
        val hRatio = max(leftH, rightH) / min(leftH, rightH).coerceAtLeast(1.0)
        if (wRatio > 1.65 || hRatio > 1.65) return -1.0

        // 采样纸张内部白度 & 内外白度差：大幅拉高白纸权重，让真正的纸张远超木桌背景
        val (insideMean, contrastScore) = samplePaperStats(ordered, paperScore, imgW, imgH)
        if (contrastScore < 6.0 && insideMean < 70.0) return -1.0

        val centerX = ordered.map { it.x }.average()
        val centerY = ordered.map { it.y }.average()
        val centerDist = hypot((centerX - imgW * 0.5) / imgW, (centerY - imgH * 0.5) / imgH)
        val centerBonus = (1.0 - centerDist).coerceIn(0.0, 1.0) * 20.0
        val angleScore = (1.0 - (anglePenalty / 128.0)).coerceIn(0.0, 1.0) * 32.0
        val areaScore = (areaRatio.coerceAtMost(0.75) / 0.75) * 30.0
        val whitenessBonus = insideMean.coerceIn(0.0, 220.0) * 0.45
        val contrastBonus = contrastScore.coerceIn(-30.0, 180.0) * 1.65
        val borderPenalty = borderCornerCount * 18.0

        return areaScore + angleScore + centerBonus + whitenessBonus + contrastBonus - borderPenalty
    }

    /**
     * 采样四边形内部 9 个点与四边外侧 8 个点的「白纸显著性」均值，返回 (内部均值, 内外差值)。
     */
    private fun samplePaperStats(
        ordered: Array<Point>,
        paperScore: Mat,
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
            return paperScore.get(y, x)?.firstOrNull()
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
        return kotlin.math.abs(sum) * 0.5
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
     * 彩色增强（办公王牌滤镜）：强力去硬边阴影、纸底漂白至纯白，同时保留红公章与浅铅笔批注。
     */
    private fun enhanceColorDocument(bgr: Mat, outRgba: Mat) {
        val channels = ArrayList<Mat>(3)
        val normalizedChannels = ArrayList<Mat>(3)
        val merged = Mat()
        // whitePoint=218 将去阴影后残余的极淡灰底统一漂成纯白 #FFFFFF，gamma=1.05 略微加深浅铅笔手写字迹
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

    /**
     * 高清黑白（打印级清晰）。
     */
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

    /**
     * 文档灰度：强力去阴影 + 适度对比度拉伸 + 轻锐化。
     */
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

    /**
     * 商业级局部去阴影算法（专克硬边手机阴影与纸面折痕暗带）：
     * 1. 缩放至 1/2 尺寸保持阴影边界精度
     * 2. 使用 MORPH_CLOSE（先膨胀抹掉文字笔画，再腐蚀把阴影边界缩回原位，彻底避免亮区渗进阴影产生灰晕）
     * 3. 保边中值滤波 + 轻高斯平滑，紧贴硬边阴影轮廓
     * 4. 原图 / 背景光照图 * 255，将整片暗影还原为均匀白底
     */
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
