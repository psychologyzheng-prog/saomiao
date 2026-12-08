package com.officescan.app.processing

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.officescan.app.model.PdfQuality
import com.officescan.app.model.ScanPage
import com.officescan.app.model.WatermarkConfig
import java.io.File
import java.io.FileInputStream

data class ImageExportResult(
    val baseName: String,
    val pageCount: Int,
    val shareUris: List<Uri>,
    val displayLocation: String,
    val totalSizeBytes: Long,
    val hasWatermark: Boolean
)

/**
 * 将文档项目中的每一页导出为高清 JPG 图片，直接写入系统相册「Pictures/简扫PDF/」，并支持一键分享。
 */
object ImageExporter {

    fun exportToImages(
        context: Context,
        pages: List<ScanPage>,
        rawBaseName: String,
        quality: PdfQuality,
        watermark: WatermarkConfig = WatermarkConfig()
    ): ImageExportResult {
        require(pages.isNotEmpty()) { "至少需要一页扫描文档才能导出图片" }

        BitmapUtils.cleanStaleCacheFiles(context)

        val safeBase = PdfExporter.sanitizeFileName(rawBaseName)
        val effectiveWatermark = watermark.enabled && watermark.text.isNotBlank()
        val exportDir = BitmapUtils.getExportsDir(context)

        val shareUris = ArrayList<Uri>(pages.size)
        var totalBytes = 0L
        var savedGalleryCount = 0

        pages.forEachIndexed { index, scanPage ->
            val decoded = BitmapUtils.decodeSampledBitmap(
                scanPage.processedPath,
                maxDimension = quality.maxLongEdgePx
            ) ?: return@forEachIndexed

            val scaled = BitmapUtils.scaleDownIfNeeded(decoded, quality.maxLongEdgePx)
            if (scaled !== decoded) decoded.recycle()

            val finalBitmap = if (effectiveWatermark) {
                val mutable = scaled.copy(Bitmap.Config.ARGB_8888, true)
                scaled.recycle()
                PdfExporter.drawWatermarkOnBitmapCanvas(
                    canvas = Canvas(mutable),
                    width = mutable.width.toFloat(),
                    height = mutable.height.toFloat(),
                    text = watermark.text.trim(),
                    style = watermark.style
                )
                mutable
            } else {
                scaled
            }

            try {
                val fileName = if (pages.size == 1) {
                    "$safeBase.jpg"
                } else {
                    "${safeBase}_第${index + 1}页.jpg"
                }
                val cacheFile = File(exportDir, fileName)
                BitmapUtils.saveJpeg(finalBitmap, cacheFile, quality.jpegQuality)
                totalBytes += cacheFile.length()

                if (saveImageToGallery(context, cacheFile, fileName)) {
                    savedGalleryCount++
                }
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    cacheFile
                )
                shareUris.add(uri)
            } finally {
                finalBitmap.recycle()
            }
        }

        if (shareUris.isEmpty()) {
            error("没有可导出的有效扫描页面")
        }

        val location = if (savedGalleryCount > 0) {
            "系统相册 / Pictures/简扫PDF"
        } else {
            "应用缓存（请点击分享保存）"
        }

        return ImageExportResult(
            baseName = safeBase,
            pageCount = shareUris.size,
            shareUris = shareUris,
            displayLocation = location,
            totalSizeBytes = totalBytes,
            hasWatermark = effectiveWatermark
        )
    }

    private fun saveImageToGallery(context: Context, sourceFile: File, fileName: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/简扫PDF")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out)
                    }
                }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } catch (_: Throwable) {
                resolver.delete(uri, null, null)
                false
            }
        }
        return false
    }
}
