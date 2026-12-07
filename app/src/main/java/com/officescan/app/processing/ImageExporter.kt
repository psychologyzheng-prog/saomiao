package com.officescan.app.processing

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.officescan.app.model.PdfQuality
import com.officescan.app.model.ScanPage
import com.officescan.app.model.WatermarkConfig
import com.officescan.app.model.WatermarkStyle
import java.io.File
import java.io.FileInputStream
import kotlin.math.min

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

        val safeBase = rawBaseName.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "扫描文档" }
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
                drawImageWatermark(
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

    private fun drawImageWatermark(
        canvas: Canvas,
        width: Float,
        height: Float,
        text: String,
        style: WatermarkStyle
    ) {
        val scaleRef = min(width, height) / 595f
        when (style) {
            WatermarkStyle.BOTTOM_RIGHT -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(165, 78, 89, 105)
                    textSize = 11.5f * scaleRef
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                    textAlign = Paint.Align.RIGHT
                }
                canvas.drawText(text, width - 22f * scaleRef, height - 16f * scaleRef, paint)
            }

            WatermarkStyle.TILED -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(40, 78, 89, 105)
                    textSize = 18f * scaleRef
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    textAlign = Paint.Align.CENTER
                }
                val textW = paint.measureText(text).coerceAtLeast(90f * scaleRef)
                val stepX = (textW + 85f * scaleRef).coerceAtLeast(180f * scaleRef)
                val stepY = 145f * scaleRef

                canvas.save()
                canvas.rotate(-28f, width / 2f, height / 2f)
                var row = 0
                var y = -height * 0.35f
                while (y < height * 1.35f) {
                    val xOffset = if (row % 2 == 0) 0f else stepX * 0.5f
                    var x = -width * 0.35f + xOffset
                    while (x < width * 1.35f) {
                        canvas.drawText(text, x, y, paint)
                        x += stepX
                    }
                    y += stepY
                    row++
                }
                canvas.restore()
            }
        }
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
