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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 纯离线文档处理引擎（基于 OpenCV）：
 * 1. 阴影不变色度中性特征图 + 形态学抹字 + 有向纸边直线对交点重构 + 非凸轮廓主导边恢复（专治装订翻折页、手部遮挡、手机投影干扰）
 * 2. 单向内法线梯度峰值 + IRLS Huber 抗噪直线拟合精修
 * 3. 3D 透视比例拉直裁切 + 正文行自动摆正 + 商业级强力去阴影与 4 档办公强化
 */
object DocumentProcessor {

    private const val DETECTION_MAX_EDGE = 560.0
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

    private data class DirectedBoundaryLine(
        val nx: Double,
        val ny: Double,
        val tx: Double,
        val ty: Double,
        val x0: Double,
        val y0: Double,
        val span: Double,
        val score: Double
    ) {
        fun toLine2D(): Line2D = Line2D(tx, ty, x0, y0)
    }

    private data class FittedEdge(
        val line: Line2D,
        val hitRatio: Double
    )

    internal class DetectionFeatureMaps(
        val width: Int,
        val height: Int,
        val unitScale: Double,
        val isChromaticBg: Boolean,
        val surf: FloatArray,
        val lum: FloatArray,
        val chroma: FloatArray,
        val gx: FloatArray,
        val gy: FloatArray,
        val lGx: FloatArray,
        val lGy: FloatArray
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
        val lMat = Mat()
        val aMat = Mat()
        val bMat = Mat()
        val lClosed = Mat()
        val lTemp = Mat()
        val aSmooth = Mat()
        val bSmooth = Mat()
        val surfMat = Mat()
        val gxMat = Mat()
        val gyMat = Mat()
        val lGxMat = Mat()
        val lGyMat = Mat()
        var textCloseKernel: Mat? = null

        try {
            Utils.bitmapToMat(source, rgba)
            val maxEdge = if (fastMode) FAST_DETECTION_MAX_EDGE else DETECTION_MAX_EDGE
            val scale = minOf(1.0, maxEdge / max(rgba.cols(), rgba.rows()))
            if (scale < 1.0) {
                Imgproc.resize(
                    rgba,
                    resized,
                    Size(
                        (rgba.cols() * scale).roundToInt().coerceAtLeast(32).toDouble(),
                        (rgba.rows() * scale).roundToInt().coerceAtLeast(32).toDouble()
                    ),
                    0.0,
                    0.0,
                    Imgproc.INTER_AREA
                )
            } else {
                rgba.copyTo(resized)
            }

            Imgproc.cvtColor(resized, bgr, Imgproc.COLOR_RGBA2BGR)
            val imgW = bgr.cols()
            val imgH = bgr.rows()
            val pixelCount = imgW * imgH
            val unitScale = max(imgW, imgH).toDouble() / 320.0

            // 1. 一次性批量构建光照归一化拮抗色度通道与亮度通道，消除手机/手部投在白纸上的阴影干扰
            val bgrBytes = ByteArray(pixelCount * 3)
            bgr.get(0, 0, bgrBytes)
            val lBytes = ByteArray(pixelCount)
            val aBytes = ByteArray(pixelCount)
            val bBytes = ByteArray(pixelCount)

            var bgrIdx = 0
            for (i in 0 until pixelCount) {
                val b = bgrBytes[bgrIdx].toInt() and 0xFF
                val g = bgrBytes[bgrIdx + 1].toInt() and 0xFF
                val r = bgrBytes[bgrIdx + 2].toInt() and 0xFF
                bgrIdx += 3

                val lv = (77 * r + 150 * g + 29 * b) shr 8
                val denom = max(45, lv)
                val ca = (128 + (95 * (r - g)) / denom).coerceIn(0, 255)
                val cb = (128 + (95 * (((r + g) shr 1) - b)) / denom).coerceIn(0, 255)
                lBytes[i] = lv.toByte()
                aBytes[i] = ca.toByte()
                bBytes[i] = cb.toByte()
            }

            lMat.create(imgH, imgW, CvType.CV_8U)
            lMat.put(0, 0, lBytes)
            aMat.create(imgH, imgW, CvType.CV_8U)
            aMat.put(0, 0, aBytes)
            bMat.create(imgH, imgW, CvType.CV_8U)
            bMat.put(0, 0, bBytes)

            // 2. 形态学闭运算彻底抹除纸面内部印刷文字行与表格横线，同时严丝合缝保留纸张外边界阶跃
            val closeDim = ((9.0 * unitScale).roundToInt() or 1).coerceAtLeast(7).toDouble()
            val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(closeDim, closeDim))
            textCloseKernel = closeK
            Imgproc.morphologyEx(lMat, lTemp, Imgproc.MORPH_CLOSE, closeK)
            Imgproc.GaussianBlur(lTemp, lClosed, Size(3.0, 3.0), 1.0)

            val medianK = if (fastMode) 5 else 7
            Imgproc.medianBlur(aMat, aSmooth, medianK)
            Imgproc.GaussianBlur(aSmooth, aSmooth, Size(3.0, 3.0), 1.0)
            Imgproc.medianBlur(bMat, bSmooth, medianK)
            Imgproc.GaussianBlur(bSmooth, bSmooth, Size(3.0, 3.0), 1.0)

            val lcBytes = ByteArray(pixelCount)
            val acBytes = ByteArray(pixelCount)
            val bcBytes = ByteArray(pixelCount)
            lClosed.get(0, 0, lcBytes)
            aSmooth.get(0, 0, acBytes)
            bSmooth.get(0, 0, bcBytes)

            val surfArr = FloatArray(pixelCount)
            val lumArr = FloatArray(pixelCount)
            val chromaArr = FloatArray(pixelCount)
            val surfBytes = ByteArray(pixelCount)

            for (i in 0 until pixelCount) {
                val lv = (lcBytes[i].toInt() and 0xFF).toFloat()
                val ac = (acBytes[i].toInt() and 0xFF).toFloat()
                val bc = (bcBytes[i].toInt() and 0xFF).toFloat()
                val ch = abs(ac - 128f) + abs(bc - 128f)
                val neutrality = (255f - 3.2f * ch).coerceAtLeast(0f)
                val brightGate = (lv * 1.95f).coerceAtMost(255f)
                val sv = 0.74f * min(brightGate, neutrality) + 0.26f * lv
                surfArr[i] = sv
                lumArr[i] = lv
                chromaArr[i] = ch
                surfBytes[i] = sv.roundToInt().coerceIn(0, 255).toByte()
            }

            surfMat.create(imgH, imgW, CvType.CV_8U)
            surfMat.put(0, 0, surfBytes)

            // 3. 计算阴影不变纸面场与亮度场的双组有向 Sobel 梯度
            Imgproc.Sobel(surfMat, gxMat, CvType.CV_32F, 1, 0, 3)
            Imgproc.Sobel(surfMat, gyMat, CvType.CV_32F, 0, 1, 3)
            Imgproc.Sobel(lClosed, lGxMat, CvType.CV_32F, 1, 0, 3)
            Imgproc.Sobel(lClosed, lGyMat, CvType.CV_32F, 0, 1, 3)

            val gxArr = FloatArray(pixelCount)
            val gyArr = FloatArray(pixelCount)
            val lGxArr = FloatArray(pixelCount)
            val lGyArr = FloatArray(pixelCount)
            gxMat.get(0, 0, gxArr)
            gyMat.get(0, 0, gyArr)
            lGxMat.get(0, 0, lGxArr)
            lGyMat.get(0, 0, lGyArr)

            val isChromaticBg = detectChromaticBackground(chromaArr, imgW, imgH)
            val maps = DetectionFeatureMaps(
                width = imgW,
                height = imgH,
                unitScale = unitScale,
                isChromaticBg = isChromaticBg,
                surf = surfArr,
                lum = lumArr,
                chroma = chromaArr,
                gx = gxArr,
                gy = gyArr,
                lGx = lGxArr,
                lGy = lGyArr
            )

            // 4. 轮廓辅助候选池（包含非凸轮廓主导直边重构、中心 ROI Otsu 与多通道 Canny）
            val contourQuads = ArrayList<Array<Point>>(16)
            collectContourQuadsFromCenterRoiOtsu(surfMat, invert = false, imgW, imgH, fastMode, contourQuads)
            collectContourQuadsFromCenterRoiOtsu(lClosed, invert = false, imgW, imgH, fastMode, contourQuads)
            collectContourQuadsFromEdgeSlicedMask(surfMat, lClosed, imgW, imgH, fastMode, contourQuads)
            collectContourQuadsFromMultiChannelCanny(listOf(surfMat, lClosed, bSmooth), imgW, imgH, fastMode, contourQuads)

            val finalPts = detectQuadFromFeatureMaps(maps, contourQuads) ?: return null

            val rawCorners = toNormalizedCorners(finalPts, imgW.toFloat(), imgH.toFloat())
            // 正式裁切向内微收 0.5%（约 1mm），切净纸张外沿漏出的桌面细边
            return if (fastMode) rawCorners else insetCornersSlightly(rawCorners, 0.005f)
        } catch (_: Throwable) {
            return null
        } finally {
            textCloseKernel?.release()
            rgba.release()
            resized.release()
            bgr.release()
            lMat.release()
            aMat.release()
            bMat.release()
            lTemp.release()
            lClosed.release()
            aSmooth.release()
            bSmooth.release()
            surfMat.release()
            gxMat.release()
            gyMat.release()
            lGxMat.release()
            lGyMat.release()
        }
    }

    internal fun detectChromaticBackground(chroma: FloatArray, imgW: Int, imgH: Int): Boolean {
        val bxBand = (imgW * 0.08).roundToInt().coerceAtLeast(4)
        val byBand = (imgH * 0.08).roundToInt().coerceAtLeast(4)
        val samples = ArrayList<Float>(256)
        var y = 0
        while (y < imgH) {
            val rowOff = y * imgW
            val inYBorder = y < byBand || y >= imgH - byBand
            var x = 0
            while (x < imgW) {
                if (inYBorder || x < bxBand || x >= imgW - bxBand) {
                    samples.add(chroma[rowOff + x])
                }
                x += 3
            }
            y += 3
        }
        if (samples.isEmpty()) return false
        samples.sort()
        val p70 = samples[(samples.size * 0.70).toInt().coerceIn(0, samples.size - 1)]
        return p70 >= 14f
    }

    /**
     * 纯算法核心（零 JNI 依赖，可直接在 JVM 单元测试中针对装订折页、遮挡与阴影场景做端到端回归测试）：
     * 1. 从有向梯度场提取纸张外边界直线簇，配对正交对向直线求交还原完整矩形（无惧翻折白页连体遮挡）；
     * 2. 与轮廓候选池统一按「阴影不变边缘支持度 + 内部纯度 + 外部纸面延续惩罚 + 3D 透视矩形度」评分；
     * 3. 用单向内法线梯度峰值 + IRLS Huber 拟合精修四条物理直边。
     */
    internal fun detectQuadFromFeatureMaps(
        maps: DetectionFeatureMaps,
        extraCandidates: List<Array<Point>> = emptyList()
    ): Array<Point>? {
        val candidates = ArrayList<QuadCandidate>(32)

        // 主引擎：有向边界直线对交点重构（解决装订翻折页、缺角、拇指按边、局部投影的核心引擎）
        val directedLines = detectDirectedBoundaryLines(maps)
        collectQuadsFromDirectedLines(directedLines, maps, candidates)

        // 辅引擎：来自非凸轮廓主导边重构与多通道分割的候选四边形
        for (rawQuad in extraCandidates) {
            if (rawQuad.size != 4) continue
            val ordered = orderPoints(rawQuad)
            val score = evaluateCandidate(ordered, maps, relaxed = false)
            if (score > 0.0) {
                candidates.add(QuadCandidate(ordered, score))
            }
        }

        // 白桌浅色名片/低对比票据柔化兜底
        if (candidates.isEmpty() && !maps.isChromaticBg && extraCandidates.isNotEmpty()) {
            for (rawQuad in extraCandidates) {
                if (rawQuad.size != 4) continue
                val ordered = orderPoints(rawQuad)
                val score = evaluateCandidate(ordered, maps, relaxed = true)
                if (score > 0.0) {
                    candidates.add(QuadCandidate(ordered, score))
                }
            }
        }

        val best = candidates.maxByOrNull { it.score } ?: return null
        val refined = refineQuadDirectionalHuber(best.points, maps)
        return if (refined != null && isValidRefinedQuad(refined, best.points, maps.width, maps.height)) {
            orderPoints(refined)
        } else {
            best.points
        }
    }

    private fun detectDirectedBoundaryLines(maps: DetectionFeatureMaps): List<DirectedBoundaryLine> {
        val w = maps.width
        val h = maps.height
        val scale = maps.unitScale
        val isChrom = maps.isChromaticBg

        val marginX = (w * 0.02).roundToInt().coerceAtLeast(3)
        val marginY = (h * 0.02).roundToInt().coerceAtLeast(3)
        val angleBins = 180
        val rhoStep = max(2.2, max(w, h) * 0.010)
        val maxRho = hypot(w.toDouble(), h.toDouble())
        val rhoStride = ((2.0 * maxRho) / rhoStep).toInt() + 8

        val minGradMag = (if (isChrom) 50.0 else 34.0) / scale.pow(0.30)
        val minStep = if (isChrom) 13.0 else 8.5
        val stepDist = 4.5 * scale
        val farDist = 9.0 * scale

        class VotePoint(val x: Float, val y: Float, val nx: Float, val ny: Float, val weight: Float)

        val binWeights = HashMap<Int, Double>(512)
        val binPoints = HashMap<Int, ArrayList<VotePoint>>(512)

        val surf = maps.surf
        val lum = maps.lum
        val chroma = maps.chroma
        val gx = maps.gx
        val gy = maps.gy
        val lGx = maps.lGx
        val lGy = maps.lGy

        for (y in marginY until (h - marginY)) {
            val rowOff = y * w
            for (x in marginX until (w - marginX)) {
                val idx = rowOff + x
                val vx = if (isChrom) gx[idx].toDouble() else (0.5 * gx[idx] + 0.8 * lGx[idx])
                val vy = if (isChrom) gy[idx].toDouble() else (0.5 * gy[idx] + 0.8 * lGy[idx])
                val mag = hypot(vx, vy)
                if (mag < minGradMag) continue

                val nx = vx / mag
                val ny = vy / mag

                val ix = (x + nx * stepDist).roundToInt()
                val iy = (y + ny * stepDist).roundToInt()
                val ox = (x - nx * stepDist).roundToInt()
                val oy = (y - ny * stepDist).roundToInt()
                if (ix !in 0 until w || iy !in 0 until h || ox !in 0 until w || oy !in 0 until h) continue

                val inIdx = iy * w + ix
                val outIdx = oy * w + ox
                var outS = surf[outIdx].toDouble()
                var outL = lum[outIdx].toDouble()

                val ox2 = (x - nx * farDist).roundToInt()
                val oy2 = (y - ny * farDist).roundToInt()
                val hasFar = ox2 in 0 until w && oy2 in 0 until h
                val farIdx = if (hasFar) oy2 * w + ox2 else -1
                if (hasFar) {
                    outS = min(outS, 0.5 * (outS + surf[farIdx]))
                    outL = min(outL, 0.5 * (outL + lum[farIdx]))
                }

                val stepS = surf[inIdx] - outS
                val stepL = lum[inIdx] - outL
                val bothNeutralPaper = isChrom && chroma[inIdx] < 13f && chroma[outIdx] < 13f && surf[outIdx] > 175f
                val step = if (bothNeutralPaper) {
                    stepS
                } else {
                    max(stepS, stepL * (if (isChrom) 0.75 else 1.0))
                }
                if (step < minStep) continue

                val farPaper = isChrom && hasFar && surf[farIdx] > 180f && surf[inIdx] > 180f
                val weight = step * (if (farPaper) 0.12 else 1.0)
                if (weight < minStep) continue

                val phi = atan2(ny, nx)
                val aBin = ((((phi + Math.PI) / (2.0 * Math.PI)) * angleBins).toInt() % angleBins + angleBins) % angleBins
                val rBin = ((x * nx + y * ny + maxRho) / rhoStep).toInt()
                val key = aBin * rhoStride + rBin

                binWeights[key] = (binWeights[key] ?: 0.0) + weight
                binPoints.getOrPut(key) { ArrayList(24) }.add(
                    VotePoint(x.toFloat(), y.toFloat(), nx.toFloat(), ny.toFloat(), weight.toFloat())
                )
            }
        }

        if (binWeights.isEmpty()) return emptyList()

        val sortedKeys = binWeights.entries.sortedByDescending { it.value }.map { it.key }
        val usedKeys = HashSet<Int>(sortedKeys.size)
        val mergedLines = ArrayList<DirectedBoundaryLine>(18)
        val minPts = max(14, (min(w, h) * 0.10).roundToInt())
        val minSpan = min(w, h) * 0.15

        for (seedKey in sortedKeys) {
            if (!usedKeys.add(seedKey)) continue
            val ab0 = seedKey / rhoStride
            val rb0 = seedKey % rhoStride

            val cluster = ArrayList<VotePoint>(128)
            binPoints[seedKey]?.let { cluster.addAll(it) }

            for (da in -2..2) {
                val ab = ((ab0 + da) % angleBins + angleBins) % angleBins
                for (dr in -2..2) {
                    val rb = rb0 + dr
                    if (rb < 0 || rb >= rhoStride) continue
                    val nk = ab * rhoStride + rb
                    if (nk != seedKey && binPoints.containsKey(nk) && usedKeys.add(nk)) {
                        binPoints[nk]?.let { cluster.addAll(it) }
                    }
                }
            }

            if (cluster.size < minPts) continue

            var wSum = 0.0
            var nxSum = 0.0
            var nySum = 0.0
            var x0Sum = 0.0
            var y0Sum = 0.0
            for (pt in cluster) {
                val wt = pt.weight.toDouble()
                wSum += wt
                nxSum += pt.nx * wt
                nySum += pt.ny * wt
                x0Sum += pt.x * wt
                y0Sum += pt.y * wt
            }
            if (wSum <= 1e-4) continue
            val nLen = hypot(nxSum, nySum)
            if (nLen <= 1e-4) continue

            val nxAvg = nxSum / nLen
            val nyAvg = nySum / nLen
            val x0 = x0Sum / wSum
            val y0 = y0Sum / wSum
            val tx = -nyAvg
            val ty = nxAvg

            var tMin = Double.POSITIVE_INFINITY
            var tMax = Double.NEGATIVE_INFINITY
            for (pt in cluster) {
                val t = pt.x * tx + pt.y * ty
                if (t < tMin) tMin = t
                if (t > tMax) tMax = t
            }
            val span = tMax - tMin
            if (span < minSpan) continue

            mergedLines.add(
                DirectedBoundaryLine(
                    nx = nxAvg,
                    ny = nyAvg,
                    tx = tx,
                    ty = ty,
                    x0 = x0,
                    y0 = y0,
                    span = span,
                    score = wSum
                )
            )
            if (mergedLines.size >= 18) break
        }

        return mergedLines
    }

    private fun collectQuadsFromDirectedLines(
        lines: List<DirectedBoundaryLine>,
        maps: DetectionFeatureMaps,
        out: MutableList<QuadCandidate>
    ) {
        if (lines.size < 4) return
        val minSep = min(maps.width, maps.height) * 0.18
        val oppositePairs = ArrayList<Pair<DirectedBoundaryLine, DirectedBoundaryLine>>(24)

        for (i in 0 until lines.size) {
            val l1 = lines[i]
            for (j in i + 1 until lines.size) {
                val l2 = lines[j]
                val dot = l1.nx * l2.nx + l1.ny * l2.ny
                if (dot > -0.88) continue
                val d12 = (l2.x0 - l1.x0) * l1.nx + (l2.y0 - l1.y0) * l1.ny
                val d21 = (l1.x0 - l2.x0) * l2.nx + (l1.y0 - l2.y0) * l2.ny
                if (d12 < minSep || d21 < minSep) continue
                oppositePairs.add(l1 to l2)
            }
        }

        for (i in 0 until oppositePairs.size) {
            val (a1, a2) = oppositePairs[i]
            val lineA1 = a1.toLine2D()
            val lineA2 = a2.toLine2D()
            for (j in i + 1 until oppositePairs.size) {
                val (b1, b2) = oppositePairs[j]
                val ortho = abs(a1.nx * b1.nx + a1.ny * b1.ny)
                if (ortho > 0.48) continue
                val lineB1 = b1.toLine2D()
                val lineB2 = b2.toLine2D()

                val c0 = intersectLines(lineA1, lineB1) ?: continue
                val c1 = intersectLines(lineB1, lineA2) ?: continue
                val c2 = intersectLines(lineA2, lineB2) ?: continue
                val c3 = intersectLines(lineB2, lineA1) ?: continue

                val ordered = orderPoints(arrayOf(c0, c1, c2, c3))
                val score = evaluateCandidate(ordered, maps, relaxed = false)
                if (score > 0.0) {
                    out.add(QuadCandidate(ordered, score))
                }
            }
        }
    }

    private fun collectContourQuadsFromCenterRoiOtsu(
        sourceChannel: Mat,
        invert: Boolean,
        imgW: Int,
        imgH: Int,
        fastMode: Boolean,
        out: MutableList<Array<Point>>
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
            extractRawQuadsFromContours(mask, imgW, imgH, out)
        } finally {
            roi.release()
            roiTmp.release()
            mask.release()
            closeKernel.release()
            openKernel.release()
        }
    }

    private fun collectContourQuadsFromEdgeSlicedMask(
        surfMat: Mat,
        lChannel: Mat,
        imgW: Int,
        imgH: Int,
        fastMode: Boolean,
        out: MutableList<Array<Point>>
    ) {
        val marginX = (imgW * 0.13).roundToInt().coerceAtLeast(1)
        val marginY = (imgH * 0.13).roundToInt().coerceAtLeast(1)
        val roiW = (imgW - marginX * 2).coerceAtLeast(16)
        val roiH = (imgH - marginY * 2).coerceAtLeast(16)

        val roi = Mat(surfMat, Rect(marginX, marginY, roiW, roiH))
        val roiTmp = Mat()
        val paperMask = Mat()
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
            Imgproc.threshold(surfMat, paperMask, thresh, 255.0, Imgproc.THRESH_BINARY)
            Imgproc.Canny(lChannel, creaseEdges, 26.0, 82.0)
            Imgproc.dilate(creaseEdges, creaseEdges, edgeKernel)
            Core.bitwise_not(creaseEdges, invEdges)
            Core.bitwise_and(paperMask, invEdges, sliced)
            Imgproc.morphologyEx(sliced, sliced, Imgproc.MORPH_OPEN, openKernel)
            extractRawQuadsFromContours(sliced, imgW, imgH, out)
        } finally {
            roi.release()
            roiTmp.release()
            paperMask.release()
            creaseEdges.release()
            invEdges.release()
            sliced.release()
            edgeKernel.release()
            openKernel.release()
        }
    }

    private fun collectContourQuadsFromMultiChannelCanny(
        channels: List<Mat>,
        imgW: Int,
        imgH: Int,
        fastMode: Boolean,
        out: MutableList<Array<Point>>
    ) {
        val combined = Mat.zeros(imgH, imgW, CvType.CV_8U)
        val edged = Mat()
        val dilateSize = if (fastMode) 3.0 else 5.0
        val closeSize = if (fastMode) 7.0 else 9.0
        val dilateKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(dilateSize, dilateSize))
        val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(closeSize, closeSize))
        try {
            for (ch in channels) {
                Imgproc.Canny(ch, edged, 20.0, 68.0)
                Core.bitwise_or(combined, edged, combined)
            }
            Imgproc.dilate(combined, combined, dilateKernel)
            Imgproc.morphologyEx(combined, combined, Imgproc.MORPH_CLOSE, closeKernel)
            extractRawQuadsFromContours(combined, imgW, imgH, out)
        } finally {
            combined.release()
            edged.release()
            dilateKernel.release()
            closeKernel.release()
        }
    }

    private fun extractRawQuadsFromContours(
        binaryOrEdge: Mat,
        imgW: Int,
        imgH: Int,
        out: MutableList<Array<Point>>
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
            val topContours = contours.sortedByDescending { Imgproc.contourArea(it) }.take(6)
            for (contour in topContours) {
                val area = Imgproc.contourArea(contour)
                if (area < imageArea * 0.08 || area > imageArea * 0.95) continue
                out.addAll(fitQuadsFromContour(contour, area, imgW, imgH))
            }
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
        }
    }

    /**
     * 同时支持：
     * 1) 非凸连体多边形（如装订翻折页与主页合并成的 L 形多边形）主导直边提取与交点重构；
     * 2) 缺一角 5 边形直线延拓补全；
     * 3) 标准 4 顶点凸包逼近与最小外接矩形兜底。
     */
    private fun fitQuadsFromContour(
        contour: MatOfPoint,
        contourArea: Double,
        imgW: Int,
        imgH: Int
    ): List<Array<Point>> {
        val results = ArrayList<Array<Point>>(6)
        val srcPts = contour.toArray()
        if (srcPts.size < 4) return results

        // A) 非凸原始轮廓主导直边交点重构（保留凹折点，不被 convexHull 橡皮筋包裹翻折页）
        val raw2f = MatOfPoint2f(*srcPts)
        val nonConvexApprox = MatOfPoint2f()
        try {
            val rawPeri = Imgproc.arcLength(raw2f, true)
            for (ncEps in listOf(0.012, 0.020)) {
                Imgproc.approxPolyDP(raw2f, nonConvexApprox, ncEps * rawPeri, true)
                val poly = nonConvexApprox.toArray()
                if (poly.size in 5..12) {
                    reconstructQuadsFromPolygonEdges(poly, imgW, imgH, results)
                }
            }
        } finally {
            raw2f.release()
            nonConvexApprox.release()
        }

        // B) 凸包 4 边形逼近与 5 边形缺角补全
        val hullIndices = MatOfInt()
        try {
            Imgproc.convexHull(contour, hullIndices)
            val idxArr = hullIndices.toArray()
            if (idxArr.size < 4) return results

            val hullPts = Array(idxArr.size) { i -> srcPts[idxArr[i]] }
            val hull2f = MatOfPoint2f(*hullPts)
            val approx = MatOfPoint2f()
            try {
                val peri = Imgproc.arcLength(hull2f, true)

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

                for (pentEps in listOf(0.018, 0.028, 0.04)) {
                    Imgproc.approxPolyDP(hull2f, approx, pentEps * peri, true)
                    val pts = approx.toArray()
                    if (pts.size == 5) {
                        completePentagonToQuads(pts, imgW, imgH, results)
                        break
                    }
                }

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

    /**
     * 从非凸多边形（如 L 形装订翻折连体轮廓或手指按压凹陷轮廓）中提取长直边并按有向内法线配对求交点。
     */
    internal fun reconstructQuadsFromPolygonEdges(
        poly: Array<Point>,
        imgW: Int,
        imgH: Int,
        out: MutableList<Array<Point>>
    ) {
        val n = poly.size
        if (n < 5) return
        var signedArea2 = 0.0
        for (i in 0 until n) {
            val a = poly[i]
            val b = poly[(i + 1) % n]
            signedArea2 += a.x * b.y - b.x * a.y
        }
        val orient = if (signedArea2 >= 0.0) 1.0 else -1.0
        val minEdgeLen = min(imgW, imgH) * 0.11
        val segs = ArrayList<DirectedBoundaryLine>(n)

        for (i in 0 until n) {
            val p1 = poly[i]
            val p2 = poly[(i + 1) % n]
            val dx = p2.x - p1.x
            val dy = p2.y - p1.y
            val len = hypot(dx, dy)
            if (len < minEdgeLen) continue
            val tx = dx / len
            val ty = dy / len
            // 屏幕坐标系下顺时针多边形 signedArea2 > 0，其内法线为 (-ty, tx) * orient
            val nx = -ty * orient
            val ny = tx * orient
            segs.add(
                DirectedBoundaryLine(
                    nx = nx,
                    ny = ny,
                    tx = tx,
                    ty = ty,
                    x0 = (p1.x + p2.x) * 0.5,
                    y0 = (p1.y + p2.y) * 0.5,
                    span = len,
                    score = len
                )
            )
        }

        if (segs.size < 4) return
        val topSegs = segs.sortedByDescending { it.span }.take(10)
        val minSep = min(imgW, imgH) * 0.18
        val pairs = ArrayList<Pair<DirectedBoundaryLine, DirectedBoundaryLine>>(16)

        for (i in 0 until topSegs.size) {
            val l1 = topSegs[i]
            for (j in i + 1 until topSegs.size) {
                val l2 = topSegs[j]
                if (l1.nx * l2.nx + l1.ny * l2.ny > -0.86) continue
                val d12 = (l2.x0 - l1.x0) * l1.nx + (l2.y0 - l1.y0) * l1.ny
                val d21 = (l1.x0 - l2.x0) * l2.nx + (l1.y0 - l2.y0) * l2.ny
                if (d12 < minSep || d21 < minSep) continue
                pairs.add(l1 to l2)
            }
        }

        for (i in 0 until pairs.size) {
            val (a1, a2) = pairs[i]
            val la1 = a1.toLine2D()
            val la2 = a2.toLine2D()
            for (j in i + 1 until pairs.size) {
                val (b1, b2) = pairs[j]
                if (abs(a1.nx * b1.nx + a1.ny * b1.ny) > 0.48) continue
                val lb1 = b1.toLine2D()
                val lb2 = b2.toLine2D()
                val c0 = intersectLines(la1, lb1) ?: continue
                val c1 = intersectLines(lb1, la2) ?: continue
                val c2 = intersectLines(la2, lb2) ?: continue
                val c3 = intersectLines(lb2, la1) ?: continue
                val quad = arrayOf(c0, c1, c2, c3)
                if (quad.all { p -> p.x in (-imgW * 0.06)..(imgW * 1.06) && p.y in (-imgH * 0.06)..(imgH * 1.06) }) {
                    out.add(quad)
                }
            }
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

    /**
     * 阴影不变周界支持度 + 内部边缘纯度 + 外部纸面延续惩罚 + 3D 透视矩形对称度综合评分：
     * - 精准淘汰把翻折页连同桌面空隙一并包进来的外扩凸包；
     * - 精准淘汰沿折痕斜切或停在手机阴影边界的截断梯形/子矩形。
     */
    private fun evaluateCandidate(
        ordered: Array<Point>,
        maps: DetectionFeatureMaps,
        relaxed: Boolean
    ): Double {
        if (!isConvexClockwiseQuad(ordered)) return -1.0

        val w = maps.width
        val h = maps.height
        if (ordered.any { p -> p.x < -w * 0.06 || p.x > w * 1.06 || p.y < -h * 0.06 || p.y > h * 1.06 }) {
            return -1.0
        }

        val quadArea = computeQuadArea(ordered)
        val areaRatio = quadArea / (w.toDouble() * h.toDouble())
        if (areaRatio < 0.08 || areaRatio > 0.92) return -1.0

        val edgeMarginX = w * 0.015
        val edgeMarginY = h * 0.015
        val borderCornerCount = ordered.count { pt ->
            pt.x <= edgeMarginX || pt.x >= w - edgeMarginX ||
                pt.y <= edgeMarginY || pt.y >= h - edgeMarginY
        }
        if (borderCornerCount >= 3 && areaRatio > 0.78) return -1.0

        val angles = DoubleArray(4) { i ->
            cornerAngleDegrees(ordered[(i + 3) % 4], ordered[i], ordered[(i + 1) % 4])
        }
        if (angles.any { it < 46.0 || it > 134.0 }) return -1.0

        val topW = hypot(ordered[1].x - ordered[0].x, ordered[1].y - ordered[0].y)
        val botW = hypot(ordered[2].x - ordered[3].x, ordered[2].y - ordered[3].y)
        val leftH = hypot(ordered[3].x - ordered[0].x, ordered[3].y - ordered[0].y)
        val rightH = hypot(ordered[2].x - ordered[1].x, ordered[2].y - ordered[1].y)
        val avgW = (topW + botW) * 0.5
        val avgH = (leftH + rightH) * 0.5
        if (min(avgW, avgH) < 28.0) return -1.0
        if (max(avgW, avgH) / min(avgW, avgH) > 2.6) return -1.0

        val wRatio = max(topW, botW) / min(topW, botW).coerceAtLeast(1.0)
        val hRatio = max(leftH, rightH) / min(leftH, rightH).coerceAtLeast(1.0)
        if (wRatio > 2.25 || hRatio > 2.25) return -1.0

        val field = if (maps.isChromaticBg) maps.surf else maps.lum

        fun bilinear(u: Double, v: Double): Point {
            val tx = ordered[0].x * (1.0 - u) + ordered[1].x * u
            val ty = ordered[0].y * (1.0 - u) + ordered[1].y * u
            val bx = ordered[3].x * (1.0 - u) + ordered[2].x * u
            val by = ordered[3].y * (1.0 - u) + ordered[2].y * u
            return Point(tx * (1.0 - v) + bx * v, ty * (1.0 - v) + by * v)
        }

        fun sampleField(px: Double, py: Double): Double? {
            val ix = px.roundToInt()
            val iy = py.roundToInt()
            if (ix !in 0 until w || iy !in 0 until h) return null
            return field[iy * w + ix].toDouble()
        }

        val centerVals = ArrayList<Double>(9)
        for (u in doubleArrayOf(0.25, 0.5, 0.75)) {
            for (v in doubleArrayOf(0.25, 0.5, 0.75)) {
                val p = bilinear(u, v)
                sampleField(p.x, p.y)?.let { centerVals.add(it) }
            }
        }
        if (centerVals.size < 5) return -1.0
        centerVals.sort()
        val paperBase = centerVals[(centerVals.size * 0.65).toInt().coerceIn(0, centerVals.size - 1)]
        if (paperBase < (if (relaxed) 75.0 else 95.0)) return -1.0

        // 1. 内侧边缘纯度检验：若候选框把桌面空白三角包进框内（如连体翻折页凸包），立即重罚或淘汰
        val marginSteps = doubleArrayOf(0.12, 0.25, 0.38, 0.50, 0.62, 0.75, 0.88)
        var marginTotal = 0
        var marginNonPaper = 0
        val purityTol = if (maps.isChromaticBg) 42.0 else 125.0
        for (t in marginSteps) {
            val pts4 = arrayOf(
                bilinear(t, 0.05),
                bilinear(t, 0.95),
                bilinear(0.05, t),
                bilinear(0.95, t)
            )
            for (mp in pts4) {
                val sv = sampleField(mp.x, mp.y) ?: continue
                marginTotal++
                if (sv < paperBase - purityTol) {
                    marginNonPaper++
                }
            }
        }
        if (marginTotal == 0) return -1.0
        val nonPaperRatio = marginNonPaper.toDouble() / marginTotal.toDouble()
        if (nonPaperRatio > 0.24) return -1.0

        // 2. 四边有向阶跃支持率 + 远端纸面延续检验（拒绝停在纸面半腰投影或折痕处的内缩假边）
        val cx = (ordered[0].x + ordered[1].x + ordered[2].x + ordered[3].x) * 0.25
        val cy = (ordered[0].y + ordered[1].y + ordered[2].y + ordered[3].y) * 0.25
        val scale = maps.unitScale
        val stepDist = 4.0 * scale
        val farOutDist = 12.0 * scale
        val minStep = when {
            relaxed -> 5.0
            maps.isChromaticBg -> 13.5
            else -> 8.5
        }
        val extTol = if (maps.isChromaticBg) 26.0 else 18.0

        val edgeHitRatios = DoubleArray(4)
        val edgeExtPaperRatios = DoubleArray(4)
        var edgeContrastSum = 0.0

        for (ei in 0 until 4) {
            val p1 = ordered[ei]
            val p2 = ordered[(ei + 1) % 4]
            val dx = p2.x - p1.x
            val dy = p2.y - p1.y
            val elen = hypot(dx, dy).coerceAtLeast(1e-4)
            var nx = -dy / elen
            var ny = dx / elen
            val mx = (p1.x + p2.x) * 0.5
            val my = (p1.y + p2.y) * 0.5
            if ((cx - mx) * nx + (cy - my) * ny < 0.0) {
                nx = -nx
                ny = -ny
            }

            var hits = 0
            var extPaper = 0
            var valid = 0
            for (si in 0 until 16) {
                val t = 0.06 + 0.88 * (si / 15.0)
                val bx = p1.x + dx * t
                val by = p1.y + dy * t
                var bestStep = -999.0
                for (offBase in intArrayOf(-2, 0, 2)) {
                    val off = offBase * scale
                    val inVal = sampleField(bx + nx * (off + stepDist), by + ny * (off + stepDist))
                    val outVal = sampleField(bx + nx * (off - stepDist), by + ny * (off - stepDist))
                    if (inVal != null && outVal != null) {
                        val s = inVal - outVal
                        if (s > bestStep) bestStep = s
                    }
                }
                val farOut = sampleField(bx - nx * farOutDist, by - ny * farOutDist)
                if (bestStep > -900.0) {
                    valid++
                    if (bestStep >= minStep) {
                        hits++
                        edgeContrastSum += min(160.0, bestStep)
                    } else if (farOut != null && farOut >= paperBase - extTol) {
                        extPaper++
                    }
                }
            }
            edgeHitRatios[ei] = hits.toDouble() / valid.coerceAtLeast(1)
            edgeExtPaperRatios[ei] = extPaper.toDouble() / valid.coerceAtLeast(1)
        }

        if ((edgeExtPaperRatios.maxOrNull() ?: 0.0) > 0.65) return -1.0
        val strongEdges = edgeHitRatios.count { it >= (if (relaxed) 0.25 else 0.32) }
        val minHit = edgeHitRatios.minOrNull() ?: 0.0
        if (strongEdges < 3 || minHit < (if (relaxed) 0.12 else 0.16)) return -1.0

        val anglePenalty = angles.sumOf { abs(it - 90.0) }
        val diagAsym = abs((angles[0] + angles[2]) - 180.0) + abs((angles[1] + angles[3]) - 180.0)

        val rectScore = (1.0 - anglePenalty / 90.0).coerceAtLeast(0.0) * 95.0 - diagAsym * 1.5
        val edgeScore = (edgeHitRatios.average()) * 150.0 + (edgeContrastSum / 64.0) * 0.45
        val areaScore = (areaRatio.coerceAtMost(0.78) / 0.78) * 48.0
        val extPaperPenalty = edgeExtPaperRatios.sum() * 32.0
        val purityPenalty = nonPaperRatio * 240.0
        val borderPenalty = borderCornerCount * 10.0

        return rectScore + edgeScore + areaScore - purityPenalty - extPaperPenalty - borderPenalty
    }

    /**
     * 单向内法线梯度峰值 + IRLS Huber 直线拟合精修：
     * 仅接纳法向朝纸内跃迁且法向分量显著大于切向分量的物理纸边点，彻底免疫翻折页内部文字行与斜折痕干扰。
     */
    private fun refineQuadDirectionalHuber(
        initial: Array<Point>,
        maps: DetectionFeatureMaps
    ): Array<Point>? {
        val w = maps.width
        val h = maps.height
        val scale = maps.unitScale
        val field = if (maps.isChromaticBg) maps.surf else maps.lum
        val gx = if (maps.isChromaticBg) maps.gx else maps.lGx
        val gy = if (maps.isChromaticBg) maps.gy else maps.lGy

        val cx = (initial[0].x + initial[1].x + initial[2].x + initial[3].x) * 0.25
        val cy = (initial[0].y + initial[1].y + initial[2].y + initial[3].y) * 0.25
        val searchHalfPx = (12.0 * scale).roundToInt().coerceAtLeast(10)
        val stepDist = 3.5 * scale
        val sampleCount = 24
        val minGradIn = 18.0 / scale.pow(0.25)
        val minStep = if (maps.isChromaticBg) 8.0 else 5.5

        val fittedEdges = ArrayList<FittedEdge>(4)

        for (ei in 0 until 4) {
            val p1 = initial[ei]
            val p2 = initial[(ei + 1) % 4]
            val dx = p2.x - p1.x
            val dy = p2.y - p1.y
            val elen = hypot(dx, dy)
            if (elen < 20.0) return null

            val tx = dx / elen
            val ty = dy / elen
            var nx = -ty
            var ny = tx
            val mx = (p1.x + p2.x) * 0.5
            val my = (p1.y + p2.y) * 0.5
            if ((cx - mx) * nx + (cy - my) * ny < 0.0) {
                nx = -nx
                ny = -ny
            }

            val peaks = ArrayList<Point>(sampleCount)
            for (si in 0 until sampleCount) {
                val t = 0.08 + 0.84 * (si.toDouble() / (sampleCount - 1))
                val bx = p1.x + dx * t
                val by = p1.y + dy * t
                var bestScore = 0.0
                var bestPt: Point? = null

                for (off in -searchHalfPx..searchHalfPx) {
                    val sx = (bx + nx * off).roundToInt()
                    val sy = (by + ny * off).roundToInt()
                    val ix = (sx + nx * stepDist).roundToInt()
                    val iy = (sy + ny * stepDist).roundToInt()
                    val ox = (sx - nx * stepDist).roundToInt()
                    val oy = (sy - ny * stepDist).roundToInt()
                    if (sx !in 1 until (w - 1) || sy !in 1 until (h - 1) ||
                        ix !in 0 until w || iy !in 0 until h ||
                        ox !in 0 until w || oy !in 0 until h
                    ) {
                        continue
                    }
                    val gIdx = sy * w + sx
                    val gIn = gx[gIdx] * nx + gy[gIdx] * ny
                    val gTan = abs(gx[gIdx] * tx + gy[gIdx] * ty)
                    val step = field[iy * w + ix] - field[oy * w + ox]
                    if (gIn > minGradIn && gIn > 1.2 * gTan && step > minStep) {
                        val weighted = gIn * (1.0 - abs(off).toDouble() / (searchHalfPx * 2.8))
                        if (weighted > bestScore) {
                            bestScore = weighted
                            bestPt = Point(sx.toDouble(), sy.toDouble())
                        }
                    }
                }
                if (bestPt != null) {
                    peaks.add(bestPt)
                }
            }

            val hitRatio = peaks.size.toDouble() / sampleCount.toDouble()
            val line = if (peaks.size < 6) {
                Line2D(tx, ty, p1.x, p1.y)
            } else {
                fitHuberLine(peaks, tx, ty, mx, my)
            }
            fittedEdges.add(FittedEdge(line, hitRatio))
        }

        val tl = intersectLines(fittedEdges[3].line, fittedEdges[0].line) ?: return null
        val tr = intersectLines(fittedEdges[0].line, fittedEdges[1].line) ?: return null
        val br = intersectLines(fittedEdges[1].line, fittedEdges[2].line) ?: return null
        val bl = intersectLines(fittedEdges[2].line, fittedEdges[3].line) ?: return null

        val quad = arrayOf(tl, tr, br, bl)
        val hitRatios = DoubleArray(4) { i -> fittedEdges[i].hitRatio }
        return repairOccludedCornerFromThreeGood(quad, hitRatios, w, h)
    }

    private fun fitHuberLine(
        peaks: List<Point>,
        initVx: Double,
        initVy: Double,
        initX0: Double,
        initY0: Double
    ): Line2D {
        val n = peaks.size
        val weights = DoubleArray(n) { 1.0 }
        var vx = initVx
        var vy = initVy
        var x0 = initX0
        var y0 = initY0
        val huberDelta = 1.35

        repeat(5) {
            var wSum = 0.0
            var xSum = 0.0
            var ySum = 0.0
            for (i in 0 until n) {
                val wt = weights[i]
                wSum += wt
                xSum += peaks[i].x * wt
                ySum += peaks[i].y * wt
            }
            if (wSum <= 1e-6) return Line2D(vx, vy, x0, y0)
            x0 = xSum / wSum
            y0 = ySum / wSum

            var sxx = 0.0
            var syy = 0.0
            var sxy = 0.0
            for (i in 0 until n) {
                val wt = weights[i]
                val dx = peaks[i].x - x0
                val dy = peaks[i].y - y0
                sxx += wt * dx * dx
                syy += wt * dy * dy
                sxy += wt * dx * dy
            }
            val theta = 0.5 * atan2(2.0 * sxy, sxx - syy)
            vx = cos(theta)
            vy = sin(theta)

            for (i in 0 until n) {
                val dist = abs(-(peaks[i].x - x0) * vy + (peaks[i].y - y0) * vx)
                weights[i] = if (dist <= huberDelta) 1.0 else (huberDelta / dist)
            }
        }
        return Line2D(vx, vy, x0, y0)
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
        var worstIdx = -1
        var worstScore = Double.MAX_VALUE

        for (i in 0 until 4) {
            val adjEdgeA = edgeHits[(i + 3) % 4]
            val adjEdgeB = edgeHits[i]
            val oppEdgeA = edgeHits[(i + 1) % 4]
            val oppEdgeB = edgeHits[(i + 2) % 4]
            val angleErr = abs(angles[i] - 90.0)
            val oppAngleErr = abs(angles[(i + 2) % 4] - 90.0)
            val diagSumErr = abs((angles[i] + angles[(i + 2) % 4]) - 180.0)

            val otherTwoStable = oppEdgeA >= 0.55 && oppEdgeB >= 0.55 && oppAngleErr <= 16.0
            val thisCornerCorrupted = diagSumErr > 14.0 && (
                (adjEdgeA < 0.48 && adjEdgeB < 0.48) ||
                    (angleErr > 20.0 && min(adjEdgeA, adjEdgeB) < 0.58)
                )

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
        val normalDrift = max(imgW, imgH) * 0.09
        val repairedCornerMaxDrift = max(imgW, imgH) * 0.25
        var largeDriftCount = 0
        for (i in 0 until 4) {
            val p = refined[i]
            if (p.x < -imgW * 0.05 || p.x > imgW * 1.05 || p.y < -imgH * 0.05 || p.y > imgH * 1.05) {
                return false
            }
            val drift = hypot(p.x - initial[i].x, p.y - initial[i].y)
            if (drift > repairedCornerMaxDrift) return false
            if (drift > normalDrift) largeDriftCount++
        }
        if (largeDriftCount > 1) return false
        for (i in 0 until 4) {
            val angle = cornerAngleDegrees(refined[(i + 3) % 4], refined[i], refined[(i + 1) % 4])
            if (angle < 46.0 || angle > 134.0) return false
        }
        return true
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
