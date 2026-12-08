package com.officescan.app.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

/**
 * 安全的图片解码、EXIF 方向校正与落盘工具，防止高像素机型（如小米 14 Pro 50MP）解码 OOM。
 */
object BitmapUtils {

    const val MAX_WORKING_DIMENSION = 3200
    private const val EXPORT_CACHE_TTL_MS = 24L * 60 * 60 * 1000
    private const val CAPTURE_CACHE_TTL_MS = 2L * 60 * 60 * 1000

    fun getScansDir(context: Context): File {
        return File(context.filesDir, "scans").apply { mkdirs() }
    }

    fun getCapturesDir(context: Context): File {
        return File(context.cacheDir, "captures").apply { mkdirs() }
    }

    fun getExportsDir(context: Context): File {
        return File(context.cacheDir, "exports").apply { mkdirs() }
    }

    /**
     * 清理过期的拍摄临时文件与导出分享缓存，避免长期使用无限占用存储空间，同时保留近期导出供微信/钉钉异步读取。
     */
    fun cleanStaleCacheFiles(context: Context, nowMs: Long = System.currentTimeMillis()) {
        runCatching {
            File(context.cacheDir, "captures").listFiles()?.forEach { file ->
                if (file.isFile && nowMs - file.lastModified() > CAPTURE_CACHE_TTL_MS) {
                    file.delete()
                }
            }
            File(context.cacheDir, "exports").listFiles()?.forEach { file ->
                if (file.isFile && nowMs - file.lastModified() > EXPORT_CACHE_TTL_MS) {
                    file.delete()
                }
            }
        }
    }

    /**
     * 将相册 Uri 解码、修正 EXIF 旋转并缩放至合理分辨率，保存到应用私有目录。
     */
    fun copyAndNormalizeUri(context: Context, uri: Uri, destFile: File): File? {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_WORKING_DIMENSION)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val rawBitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        } ?: return null

        val oriented = applyExifOrientation(rawBitmap, orientation)
        val scaled = scaleDownIfNeeded(oriented, MAX_WORKING_DIMENSION)
        if (oriented !== rawBitmap) rawBitmap.recycle()
        if (scaled !== oriented) oriented.recycle()

        saveJpeg(scaled, destFile, 95)
        scaled.recycle()
        return destFile
    }

    /**
     * 对相机拍出的本地文件执行 EXIF 校正并限制最大边长，原地或输出到目标文件。
     */
    fun normalizeImageFile(sourceFile: File, destFile: File): File? {
        if (!sourceFile.exists()) return null
        val orientation = runCatching {
            ExifInterface(sourceFile.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourceFile.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_WORKING_DIMENSION)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val rawBitmap = BitmapFactory.decodeFile(sourceFile.absolutePath, decodeOptions) ?: return null
        val oriented = applyExifOrientation(rawBitmap, orientation)
        val scaled = scaleDownIfNeeded(oriented, MAX_WORKING_DIMENSION)
        if (oriented !== rawBitmap) rawBitmap.recycle()
        if (scaled !== oriented) oriented.recycle()

        saveJpeg(scaled, destFile, 95)
        scaled.recycle()
        return destFile
    }

    fun decodeSampledBitmap(path: String, maxDimension: Int = MAX_WORKING_DIMENSION): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(path, options)
    }

    fun rotateBitmap(source: Bitmap, degrees: Int): Bitmap {
        val normalized = ((degrees % 360) + 360) % 360
        if (normalized == 0) return source
        val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    fun scaleDownIfNeeded(source: Bitmap, maxLongEdge: Int): Bitmap {
        val longEdge = max(source.width, source.height)
        if (longEdge <= maxLongEdge) return source
        val ratio = maxLongEdge.toFloat() / longEdge.toFloat()
        val newW = (source.width * ratio).toInt().coerceAtLeast(1)
        val newH = (source.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, newW, newH, true)
    }

    fun saveJpeg(bitmap: Bitmap, destFile: File, quality: Int = 92) {
        destFile.parentFile?.mkdirs()
        FileOutputStream(destFile).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqMax: Int): Int {
        var inSampleSize = 1
        var longest = max(width, height)
        while (longest / (inSampleSize * 2) >= reqMax) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
