package com.officescan.app

import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.FilterMode
import com.officescan.app.model.MarkupStroke
import com.officescan.app.model.MarkupType
import com.officescan.app.model.NormalizedPoint
import com.officescan.app.model.ScanDocument
import com.officescan.app.model.ScanPage
import com.officescan.app.processing.DocumentProcessor
import com.officescan.app.processing.PdfExporter
import com.officescan.app.storage.DocumentRepository
import com.officescan.app.viewmodel.ScanViewModel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.opencv.core.Point
import java.io.ByteArrayOutputStream
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class OfficeScannerCoreTest {

    @Test
    fun orderPoints_handlesSteepTiltsAndNarrowReceiptsWithoutBowtie() {
        val cx = 320.0
        val cy = 450.0
        val halfW = 70.0   // 窄长票据宽高比约 1 : 2.7
        val halfH = 190.0

        val baseCorners = arrayOf(
            Point(-halfW, -halfH), // TL
            Point(halfW, -halfH),  // TR
            Point(halfW, halfH),   // BR
            Point(-halfW, halfH)   // BL
        )

        val testAnglesDeg = listOf(-43.0, -32.0, -15.0, 0.0, 18.0, 35.0, 43.0)
        val permutations = listOf(
            intArrayOf(0, 1, 2, 3),
            intArrayOf(2, 0, 3, 1),
            intArrayOf(3, 2, 1, 0),
            intArrayOf(1, 3, 0, 2),
            intArrayOf(0, 2, 1, 3) // 自交领结输入顺序
        )

        for (deg in testAnglesDeg) {
            val rad = Math.toRadians(deg)
            val c = cos(rad)
            val s = sin(rad)
            val expected = Array(4) { i ->
                val p = baseCorners[i]
                Point(
                    cx + p.x * c - p.y * s,
                    cy + p.x * s + p.y * c
                )
            }

            for (perm in permutations) {
                val scrambled = Array(4) { i -> expected[perm[i]] }
                val ordered = DocumentProcessor.orderPoints(scrambled)
                assertTrue(
                    "Ordered quad must be strictly convex & clockwise at angle=$deg",
                    DocumentProcessor.isConvexClockwiseQuad(ordered)
                )
                for (i in 0 until 4) {
                    val dist = hypot(ordered[i].x - expected[i].x, ordered[i].y - expected[i].y)
                    assertTrue(
                        "Corner $i mismatch at angle=$deg (dist=$dist)",
                        dist < 1e-4
                    )
                }
            }
        }

        // 验证自交领结能够被 isConvexClockwiseQuad 准确拦截
        val bowtie = arrayOf(
            Point(100.0, 100.0),
            Point(300.0, 300.0),
            Point(300.0, 100.0),
            Point(100.0, 300.0)
        )
        assertFalse(DocumentProcessor.isConvexClockwiseQuad(bowtie))
        assertTrue(DocumentProcessor.isConvexClockwiseQuad(DocumentProcessor.orderPoints(bowtie)))
    }

    @Test
    fun shouldWipeBorderComponent_wipesEdgeSliversAndCornersButPreservesMarginTextLines() {
        val sw = 640
        val sh = 900

        // 1. 右侧整条漏出的木桌细边（宽 14px <= 4.5%，高 900px）-> 应擦除
        assertTrue(
            DocumentProcessor.shouldWipeBorderComponent(
                touchMask = DocumentProcessor.TOUCH_RIGHT or DocumentProcessor.TOUCH_TOP or DocumentProcessor.TOUCH_BOTTOM,
                compLeft = 626,
                compTop = 0,
                compW = 14,
                compH = 900,
                sw = sw,
                sh = sh
            )
        )

        // 2. 左上角装订折角黑三角（宽 60px，高 75px，同时贴顶边与左边）-> 应擦除
        assertTrue(
            DocumentProcessor.shouldWipeBorderComponent(
                touchMask = DocumentProcessor.TOUCH_TOP or DocumentProcessor.TOUCH_LEFT,
                compLeft = 0,
                compTop = 0,
                compW = 60,
                compH = 75,
                sw = sw,
                sh = sh
            )
        )

        // 3. 关键回归测试：贴到左边界的表头横线或正文行（宽 420px 深入页面，高仅 16px）-> 绝不能误擦！
        assertFalse(
            DocumentProcessor.shouldWipeBorderComponent(
                touchMask = DocumentProcessor.TOUCH_LEFT,
                compLeft = 0,
                compTop = 300,
                compW = 420,
                compH = 16,
                sw = sw,
                sh = sh
            )
        )

        // 4. 关键回归测试：贴到顶边界的表格竖线（宽仅 12px，高 620px 深入页面）-> 绝不能误擦！
        assertFalse(
            DocumentProcessor.shouldWipeBorderComponent(
                touchMask = DocumentProcessor.TOUCH_TOP,
                compLeft = 220,
                compTop = 0,
                compW = 12,
                compH = 620,
                sw = sw,
                sh = sh
            )
        )

        // 5. 贴近右边缘的大尺寸红色公章（宽 130px ≈ 20%，高 130px）-> 绝不能误擦！
        assertFalse(
            DocumentProcessor.shouldWipeBorderComponent(
                touchMask = DocumentProcessor.TOUCH_RIGHT,
                compLeft = 510,
                compTop = 580,
                compW = 130,
                compH = 130,
                sw = sw,
                sh = sh
            )
        )
    }

    @Test
    fun pentagonCompletionAndThreeCornerRepair_recoverClippedStapledCorner() {
        // 左上角 (100, 80) 被装订翻折斜切为 (100, 175) -> (185, 80) 的五边形
        val pentagon = arrayOf(
            Point(185.0, 80.0),
            Point(500.0, 80.0),
            Point(500.0, 680.0),
            Point(100.0, 680.0),
            Point(100.0, 175.0)
        )
        val candidates = ArrayList<Array<Point>>()
        DocumentProcessor.completePentagonToQuads(pentagon, 640, 800, candidates)
        assertTrue(candidates.isNotEmpty())

        val recovered = candidates
            .map { DocumentProcessor.orderPoints(it) }
            .minByOrNull { hypot(it[0].x - 100.0, it[0].y - 80.0) }
        assertNotNull(recovered)
        assertEquals(100.0, recovered!![0].x, 1e-3)
        assertEquals(80.0, recovered[0].y, 1e-3)

        // 三点定第四点修复：左上角异常内缩至 (170, 160)，其余三角与对边置信度高
        val corruptedQuad = arrayOf(
            Point(170.0, 160.0),
            Point(500.0, 80.0),
            Point(500.0, 680.0),
            Point(100.0, 680.0)
        )
        val edgeHits = doubleArrayOf(0.32, 0.92, 0.90, 0.35)
        val repaired = DocumentProcessor.repairOccludedCornerFromThreeGood(corruptedQuad, edgeHits, 640, 800)
        assertEquals(100.0, repaired[0].x, 1e-3)
        assertEquals(80.0, repaired[0].y, 1e-3)
    }

    @Test
    fun estimateTrueRectAspectRatio_recoversA4ProportionUnder3DPerspective() {
        val imgW = 1200.0
        val imgH = 1600.0
        val u0 = imgW * 0.5
        val v0 = imgH * 0.5
        val wPhys = 210.0
        val hPhys = 297.0
        val trueRatio = wPhys / hPhys

        // 场景 1：单灭点正坐前倾俯拍（绕 X 轴倾斜 34°，等效 23mm 手机主摄 f=1050）
        val f1 = 1050.0
        val tiltX = Math.toRadians(34.0)
        val zCenter = 520.0
        fun projectPitchOnly(px: Double, py: Double): Point {
            val y3d = py * cos(tiltX)
            val z3d = zCenter - py * sin(tiltX)
            return Point(u0 + f1 * (px / z3d), v0 + f1 * (y3d / z3d))
        }
        val pitchQuad = arrayOf(
            projectPitchOnly(-wPhys / 2, -hPhys / 2),
            projectPitchOnly(wPhys / 2, -hPhys / 2),
            projectPitchOnly(wPhys / 2, hPhys / 2),
            projectPitchOnly(-wPhys / 2, hPhys / 2)
        )
        val pitchEstimated = DocumentProcessor.estimateTrueRectAspectRatio(pitchQuad, imgW, imgH)
        assertNotNull(pitchEstimated)
        assertEquals(trueRatio, pitchEstimated!!, 0.025)

        // 场景 2：双灭点任意斜侧角俯拍（同时绕 X/Y 轴旋转，闭式反解真实焦距 f^2 精确还原比例）
        val rx = Math.toRadians(26.0)
        val ry = Math.toRadians(18.0)
        val f2 = 1180.0
        fun projectOblique(px: Double, py: Double): Point {
            val x1 = px * cos(ry)
            val z1 = -px * sin(ry)
            val y2 = py * cos(rx) - z1 * sin(rx)
            val z2 = 560.0 + py * sin(rx) + z1 * cos(rx)
            return Point(u0 + f2 * (x1 / z2), v0 + f2 * (y2 / z2))
        }
        val obliqueQuad = arrayOf(
            projectOblique(-wPhys / 2, -hPhys / 2),
            projectOblique(wPhys / 2, -hPhys / 2),
            projectOblique(wPhys / 2, hPhys / 2),
            projectOblique(-wPhys / 2, hPhys / 2)
        )
        val obliqueEstimated = DocumentProcessor.estimateTrueRectAspectRatio(obliqueQuad, imgW, imgH)
        assertNotNull(obliqueEstimated)
        assertEquals(trueRatio, obliqueEstimated!!, 0.01)
    }

    @Test
    fun rotateMarkupsAndBurstAppend_preserveCoordinatesAndOrder() {
        val stroke = MarkupStroke(
            type = MarkupType.PEN,
            colorArgb = 0xFFE53935.toInt(),
            widthFraction = 0.01f,
            points = listOf(NormalizedPoint(0.2f, 0.1f), NormalizedPoint(0.75f, 0.4f))
        )
        val rot90 = ScanViewModel.rotateMarkupsClockwise90(listOf(stroke))
        assertEquals(0.9f, rot90.first().points[0].x, 1e-5f)
        assertEquals(0.2f, rot90.first().points[0].y, 1e-5f)

        var current = listOf(stroke)
        repeat(4) { current = ScanViewModel.rotateMarkupsClockwise90(current) }
        assertEquals(stroke.points[0].x, current.first().points[0].x, 1e-5f)
        assertEquals(stroke.points[0].y, current.first().points[0].y, 1e-5f)

        // 连拍预分配项目 ID 顺序追加测试
        val reservedId = "burst-doc-001"
        val p1 = ScanPage(id = "p1", originalPath = "/a/1_o.jpg", processedPath = "/a/1_p.jpg")
        val p2 = ScanPage(id = "p2", originalPath = "/a/2_o.jpg", processedPath = "/a/2_p.jpg")
        val (docs1, id1) = ScanViewModel.appendPagesToDocumentOrNew(
            documents = emptyList(),
            preferredDocumentId = reservedId,
            newPages = listOf(p1),
            explicitNewDocumentId = reservedId,
            nowMs = 1000L
        )
        val (docs2, id2) = ScanViewModel.appendPagesToDocumentOrNew(
            documents = docs1,
            preferredDocumentId = reservedId,
            newPages = listOf(p2),
            explicitNewDocumentId = reservedId,
            nowMs = 2000L
        )
        assertEquals(reservedId, id1)
        assertEquals(reservedId, id2)
        assertEquals(1, docs2.size)
        assertEquals(listOf("p1", "p2"), docs2.first().pages.map { it.id })
    }

    @Test
    fun streamingJpegPdfWriter_producesValidPdf14XrefAndEmbedsRawJpeg() {
        val fakeJpegPortrait = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4, 0xFF.toByte(), 0xD9.toByte())
        val fakeJpegLandscape = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9, 8, 7, 0xFF.toByte(), 0xD9.toByte())

        val baos = ByteArrayOutputStream()
        val writer = PdfExporter.StreamingJpegPdfWriter(baos, maxExpectedPages = 2)
        writer.beginDocument()
        writer.writeJpegPage(fakeJpegPortrait, imageWidth = 1500, imageHeight = 2120)
        writer.writeJpegPage(fakeJpegLandscape, imageWidth = 2200, imageHeight = 1400)
        writer.finishDocument()

        val pdfBytes = baos.toByteArray()
        val ascii = String(pdfBytes, Charsets.ISO_8859_1)

        assertTrue(ascii.startsWith("%PDF-1.4\n"))
        assertTrue(ascii.endsWith("%%EOF\n"))
        assertTrue(ascii.contains("/Count 2"))
        assertTrue(ascii.contains("/MediaBox [0 0 595 842]"))
        assertTrue(ascii.contains("/MediaBox [0 0 842 595]"))
        assertTrue(ascii.contains("/Filter /DCTDecode"))

        // 校验 startxref 指向精确的 xref 字节偏移，且每条 xref 记录严格为 20 字节并指向对应对象的真实偏移
        val startXrefMatch = Regex("startxref\\n(\\d+)\\n%%EOF").find(ascii)
        assertNotNull(startXrefMatch)
        val xrefPos = startXrefMatch!!.groupValues[1].toInt()
        assertEquals("xref\n", ascii.substring(xrefPos, xrefPos + 5))

        val lines = ascii.substring(xrefPos).lines()
        assertEquals("0 9", lines[1]) // 1(free) + 2(Catalog,Pages) + 2*3(pages) = 9 entries
        for (objId in 1..8) {
            val entryLine = lines[2 + objId] + "\n"
            assertEquals("Each xref entry must be strictly 20 bytes", 20, entryLine.toByteArray(Charsets.US_ASCII).size)
            val objOffset = entryLine.substring(0, 10).toInt()
            val expectedHeader = "$objId 0 obj\n"
            assertEquals(expectedHeader, ascii.substring(objOffset, objOffset + expectedHeader.length))
        }

        // 校验原始 JPEG 字节流零篡改直嵌
        val markerIdx = ascii.indexOf("/Length ${fakeJpegPortrait.size} >>\nstream\n")
        assertTrue(markerIdx > 0)
        val streamStart = markerIdx + "/Length ${fakeJpegPortrait.size} >>\nstream\n".length
        val embedded = pdfBytes.copyOfRange(streamStart, streamStart + fakeJpegPortrait.size)
        assertArrayEquals(fakeJpegPortrait, embedded)
    }

    @Test
    fun documentRepository_jsonRoundTripPreservesAllFieldsAndDropsEmptyDocuments() {
        val page = ScanPage(
            id = "page-1",
            originalPath = "/data/files/scans/page-1_orig.jpg",
            processedPath = "/data/files/scans/page-1_proc.jpg",
            corners = DocumentCorners(
                topLeft = NormalizedPoint(0.05f, 0.06f),
                topRight = NormalizedPoint(0.94f, 0.07f),
                bottomRight = NormalizedPoint(0.95f, 0.93f),
                bottomLeft = NormalizedPoint(0.04f, 0.91f)
            ),
            filterMode = FilterMode.BW_SHARP,
            rotationDegrees = 180,
            markups = listOf(
                MarkupStroke(
                    type = MarkupType.MOSAIC,
                    colorArgb = 0xFFFFFFFF.toInt(),
                    widthFraction = 0.048f,
                    points = listOf(NormalizedPoint(0.25f, 0.35f), NormalizedPoint(0.65f, 0.35f))
                )
            ),
            version = 123456L
        )
        val validDoc = ScanDocument(
            id = "doc-valid",
            title = "采购合同_已签章",
            createdAt = 1000L,
            updatedAt = 5000L,
            pages = listOf(page)
        )
        val emptyBrokenDoc = ScanDocument(
            id = "doc-empty",
            title = "损坏空文档",
            createdAt = 2000L,
            updatedAt = 9000L,
            pages = listOf(page.copy(id = "missing-page", processedPath = "/missing/proc.jpg"))
        )

        val json = DocumentRepository.serializeDocumentsToJson(listOf(validDoc, emptyBrokenDoc))
        val restored = DocumentRepository.deserializeDocumentsFromJson(
            jsonText = json,
            pageFileValidator = { _, procPath -> !procPath.contains("/missing/") }
        )

        assertEquals(1, restored.size)
        val doc = restored.first()
        assertEquals("doc-valid", doc.id)
        assertEquals("采购合同_已签章", doc.title)
        assertEquals(1, doc.pages.size)
        val restoredPage = doc.pages.first()
        assertEquals(FilterMode.BW_SHARP, restoredPage.filterMode)
        assertEquals(180, restoredPage.rotationDegrees)
        assertEquals(0.05f, restoredPage.corners.topLeft.x, 1e-5f)
        assertEquals(MarkupType.MOSAIC, restoredPage.markups.first().type)
        assertEquals(2, restoredPage.markups.first().points.size)
    }

    @Test
    fun detectQuadFromFeatureMaps_recoversMainPageUnderStapledFoldedCornerAndPhoneShadow() {
        val w = 240
        val h = 320
        val surf = FloatArray(w * h)
        val lum = FloatArray(w * h)
        val chroma = FloatArray(w * h)

        for (y in 0 until h) {
            for (x in 0 until w) {
                val inMainPage = x in 40..200 && y in 48..272
                // 左上角装订向后翻折出去的连体白纸翼（遮挡主页顶边约 47%、左边约 30%）
                val inFoldedWing = x in 6..115 && y in 8..115 && (x + y <= 155)
                // 手机俯拍投在主页下半部的深色中性阴影（亮度骤降但色度仍接近中性）
                val inPhoneShadow = inMainPage && x in 65..165 && y in 185..272

                val lv = when {
                    inPhoneShadow -> 108f
                    inMainPage || inFoldedWing -> 216f
                    else -> 138f // 暖色木纹桌面亮度
                }
                val ch = if (inMainPage || inFoldedWing) 3f else 44f
                val neutrality = max(0f, 255f - 3.2f * ch)
                val sv = 0.74f * min(min(255f, lv * 1.95f), neutrality) + 0.26f * lv

                val idx = y * w + x
                surf[idx] = sv
                lum[idx] = lv
                chroma[idx] = ch
            }
        }

        val maps = buildSyntheticFeatureMaps(w, h, surf, lum, chroma)
        assertTrue("Wood desk background must be detected as chromatic", maps.isChromaticBg)

        val detected = DocumentProcessor.detectQuadFromFeatureMaps(maps)
        assertNotNull("Must lock onto main rectangular page despite folded wing & shadow", detected)
        val expected = arrayOf(
            Point(40.0, 48.0),
            Point(200.0, 48.0),
            Point(200.0, 272.0),
            Point(40.0, 272.0)
        )
        for (i in 0 until 4) {
            val err = hypot(detected!![i].x - expected[i].x, detected[i].y - expected[i].y)
            assertTrue("Corner $i error too large: $err px (got ${detected[i]})", err <= 3.0)
        }
    }

    @Test
    fun detectQuadFromFeatureMaps_handlesWhitePaperOnNeutralLightGreyDesk() {
        val w = 240
        val h = 320
        val surf = FloatArray(w * h)
        val lum = FloatArray(w * h)
        val chroma = FloatArray(w * h)

        for (y in 0 until h) {
            for (x in 0 until w) {
                val inMainPage = x in 44..196 && y in 52..268
                val lv = if (inMainPage) 228f else 184f
                val ch = 2f
                val neutrality = max(0f, 255f - 3.2f * ch)
                val sv = 0.74f * min(min(255f, lv * 1.95f), neutrality) + 0.26f * lv
                val idx = y * w + x
                surf[idx] = sv
                lum[idx] = lv
                chroma[idx] = ch
            }
        }

        val maps = buildSyntheticFeatureMaps(w, h, surf, lum, chroma)
        assertFalse("Light-grey desk must be detected as neutral background", maps.isChromaticBg)

        val detected = DocumentProcessor.detectQuadFromFeatureMaps(maps)
        assertNotNull("Must detect white paper on low-contrast light-grey desk", detected)
        val expected = arrayOf(
            Point(44.0, 52.0),
            Point(196.0, 52.0),
            Point(196.0, 268.0),
            Point(44.0, 268.0)
        )
        for (i in 0 until 4) {
            val err = hypot(detected!![i].x - expected[i].x, detected[i].y - expected[i].y)
            assertTrue("Grey-desk corner $i error too large: $err px", err <= 3.0)
        }
    }

    @Test
    fun reconstructQuadsFromPolygonEdges_extractsTrueRectangleFromNonConvexLShape() {
        // 主页矩形 (80, 90)..(420, 560) 与左上翻折翼合并成的 8 顶点非凸 L 形轮廓
        val nonConvexLPoly = arrayOf(
            Point(10.0, 12.0),
            Point(180.0, 12.0),
            Point(210.0, 90.0),
            Point(420.0, 90.0),
            Point(420.0, 560.0),
            Point(80.0, 560.0),
            Point(80.0, 220.0),
            Point(10.0, 160.0)
        )

        for (poly in listOf(nonConvexLPoly, nonConvexLPoly.reversedArray())) {
            val out = ArrayList<Array<Point>>()
            DocumentProcessor.reconstructQuadsFromPolygonEdges(poly, 500, 640, out)
            assertTrue("Must reconstruct candidate quads from non-convex L-polygon", out.isNotEmpty())

            val matched = out
                .map { DocumentProcessor.orderPoints(it) }
                .minByOrNull { q ->
                    hypot(q[0].x - 80.0, q[0].y - 90.0) +
                        hypot(q[1].x - 420.0, q[1].y - 90.0) +
                        hypot(q[2].x - 420.0, q[2].y - 560.0) +
                        hypot(q[3].x - 80.0, q[3].y - 560.0)
                }
            assertNotNull(matched)
            assertEquals(80.0, matched!![0].x, 1e-3)
            assertEquals(90.0, matched[0].y, 1e-3)
            assertEquals(420.0, matched[1].x, 1e-3)
            assertEquals(90.0, matched[1].y, 1e-3)
            assertEquals(420.0, matched[2].x, 1e-3)
            assertEquals(560.0, matched[2].y, 1e-3)
            assertEquals(80.0, matched[3].x, 1e-3)
            assertEquals(560.0, matched[3].y, 1e-3)
        }
    }

    private fun buildSyntheticFeatureMaps(
        w: Int,
        h: Int,
        surf: FloatArray,
        lum: FloatArray,
        chroma: FloatArray
    ): DocumentProcessor.DetectionFeatureMaps {
        fun sobel3x3(grid: FloatArray): Pair<FloatArray, FloatArray> {
            val gx = FloatArray(w * h)
            val gy = FloatArray(w * h)
            for (y in 1 until (h - 1)) {
                val up = (y - 1) * w
                val mid = y * w
                val dn = (y + 1) * w
                for (x in 1 until (w - 1)) {
                    gx[mid + x] = (grid[up + x + 1] + 2f * grid[mid + x + 1] + grid[dn + x + 1]) -
                        (grid[up + x - 1] + 2f * grid[mid + x - 1] + grid[dn + x - 1])
                    gy[mid + x] = (grid[dn + x - 1] + 2f * grid[dn + x] + grid[dn + x + 1]) -
                        (grid[up + x - 1] + 2f * grid[up + x] + grid[up + x + 1])
                }
            }
            return gx to gy
        }

        val (gx, gy) = sobel3x3(surf)
        val (lGx, lGy) = sobel3x3(lum)
        return DocumentProcessor.DetectionFeatureMaps(
            width = w,
            height = h,
            unitScale = max(w, h).toDouble() / 320.0,
            isChromaticBg = DocumentProcessor.detectChromaticBackground(chroma, w, h),
            surf = surf,
            lum = lum,
            chroma = chroma,
            gx = gx,
            gy = gy,
            lGx = lGx,
            lGy = lGy
        )
    }
}
