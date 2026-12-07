package com.officescan.app.processing

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.officescan.app.model.PdfQuality
import com.officescan.app.model.ScanPage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.min

data class PdfExportResult(
    val fileName: String,
    val shareUri: Uri,
    val displayLocation: String,
    val fileSizeBytes: Long
)

/**
 * 基于 Android 原生 PdfDocument 导出标准 A4 无水印 PDF：
 * - 零水印、零页眉页脚、零第三方付费库
 * - 自动匹配竖版/横版 A4 纸张方向
 * - 自动保存到系统「下载/简扫PDF」目录（适配澎湃 OS / Android 10+ 无需存储权限）并生成可分享 Uri
 */
object PdfExporter {

    // 标准 A4 尺寸（PDF 点单位：72 DPI）
    private const val A4_SHORT_PT = 595
    private const val A4_LONG_PT = 842
    private const val PAGE_MARGIN_PT = 12f

    fun exportToPdf(
        context: Context,
        pages: List<ScanPage>,
        rawFileName: String,
        quality: PdfQuality
    ): PdfExportResult {
        require(pages.isNotEmpty()) { "至少需要一页扫描文档才能导出 PDF" }

        val safeName = sanitizeFileName(rawFileName).let {
            if (it.endsWith(".pdf", ignoreCase = true)) it else "$it.pdf"
        }

        val cacheFile = File(BitmapUtils.getExportsDir(context), safeName)
        val pdfDocument = PdfDocument()
        val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        try {
            pages.forEachIndexed { index, scanPage ->
                val decoded = BitmapUtils.decodeSampledBitmap(
                    scanPage.processedPath,
                    maxDimension = quality.maxLongEdgePx
                ) ?: return@forEachIndexed

                val prepared = prepareForPdf(decoded, quality)
                if (prepared !== decoded) decoded.recycle()

                try {
                    val isLandscape = prepared.width > prepared.height
                    val pageW = if (isLandscape) A4_LONG_PT else A4_SHORT_PT
                    val pageH = if (isLandscape) A4_SHORT_PT else A4_LONG_PT

                    val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, index + 1).create()
                    val page = pdfDocument.startPage(pageInfo)
                    val canvas = page.canvas
                    canvas.drawColor(Color.WHITE)

                    val availW = pageW - PAGE_MARGIN_PT * 2f
                    val availH = pageH - PAGE_MARGIN_PT * 2f
                    val scale = min(availW / prepared.width.toFloat(), availH / prepared.height.toFloat())
                    val drawW = prepared.width * scale
                    val drawH = prepared.height * scale
                    val left = (pageW - drawW) / 2f
                    val top = (pageH - drawH) / 2f

                    canvas.drawBitmap(
                        prepared,
                        null,
                        RectF(left, top, left + drawW, top + drawH),
                        drawPaint
                    )
                    pdfDocument.finishPage(page)
                } finally {
                    prepared.recycle()
                }
            }

            FileOutputStream(cacheFile).use { out ->
                pdfDocument.writeTo(out)
            }
        } finally {
            pdfDocument.close()
        }

        val savedLocation = saveCopyToDownloads(context, cacheFile, safeName)
        val shareUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            cacheFile
        )

        return PdfExportResult(
            fileName = safeName,
            shareUri = shareUri,
            displayLocation = savedLocation,
            fileSizeBytes = cacheFile.length()
        )
    }

    /**
     * 按档位缩放并控制压缩率，避免生成的 PDF 体积过大。
     */
    private fun prepareForPdf(source: Bitmap, quality: PdfQuality): Bitmap {
        val scaled = BitmapUtils.scaleDownIfNeeded(source, quality.maxLongEdgePx)
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality.jpegQuality, baos)
        val bytes = baos.toByteArray()
        val redecoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (scaled !== source && redecoded != null) {
            scaled.recycle()
        }
        return redecoded ?: scaled
    }

    private fun saveCopyToDownloads(context: Context, sourcePdf: File, fileName: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/简扫PDF")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(sourcePdf).use { input ->
                            input.copyTo(out)
                        }
                    }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    return "Download/简扫PDF/$fileName"
                } catch (_: Throwable) {
                    resolver.delete(uri, null, null)
                }
            }
        }
        return "应用缓存（请点击分享保存）"
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
        return cleaned.ifBlank { "扫描文档" }
    }
}
