package com.officescan.app.model

import java.util.UUID

/**
 * 归一化坐标点，x 和 y 取值均在 [0f, 1f]，与原图分辨率解耦。
 */
data class NormalizedPoint(
    val x: Float,
    val y: Float
)

/**
 * 文档四个角点，固定顺序：左上、右上、右下、左下。
 */
data class DocumentCorners(
    val topLeft: NormalizedPoint = NormalizedPoint(0.08f, 0.08f),
    val topRight: NormalizedPoint = NormalizedPoint(0.92f, 0.08f),
    val bottomRight: NormalizedPoint = NormalizedPoint(0.92f, 0.92f),
    val bottomLeft: NormalizedPoint = NormalizedPoint(0.08f, 0.92f)
) {
    fun toList(): List<NormalizedPoint> = listOf(topLeft, topRight, bottomRight, bottomLeft)

    fun updated(index: Int, point: NormalizedPoint): DocumentCorners {
        val clamped = NormalizedPoint(
            x = point.x.coerceIn(0f, 1f),
            y = point.y.coerceIn(0f, 1f)
        )
        return when (index) {
            0 -> copy(topLeft = clamped)
            1 -> copy(topRight = clamped)
            2 -> copy(bottomRight = clamped)
            3 -> copy(bottomLeft = clamped)
            else -> this
        }
    }

    companion object {
        val FULL_IMAGE = DocumentCorners(
            topLeft = NormalizedPoint(0f, 0f),
            topRight = NormalizedPoint(1f, 0f),
            bottomRight = NormalizedPoint(1f, 1f),
            bottomLeft = NormalizedPoint(0f, 1f)
        )

        val DEFAULT_INSET = DocumentCorners()
    }
}

/**
 * 办公文档画面强化模式。
 */
enum class FilterMode(val label: String, val description: String) {
    COLOR_ENHANCED("彩色增强", "去阴影、提白底，保留红公章与蓝字"),
    BW_SHARP("高清黑白", "打印级清晰度，适合纯文字合同"),
    GRAYSCALE("文档灰度", "去阴影柔和灰度，适合表格与票据"),
    ORIGINAL("原图", "仅切边拉直，不做色彩增强")
}

/**
 * PDF 导出清晰度档位。
 */
enum class PdfQuality(
    val label: String,
    val maxLongEdgePx: Int,
    val jpegQuality: Int
) {
    HIGH("高清（推荐打印）", maxLongEdgePx = 2200, jpegQuality = 90),
    STANDARD("标准（适合微信传输）", maxLongEdgePx = 1500, jpegQuality = 80)
}

/**
 * 扫描队列中的单页数据。
 */
data class ScanPage(
    val id: String = UUID.randomUUID().toString(),
    val originalPath: String,
    val processedPath: String,
    val corners: DocumentCorners = DocumentCorners.DEFAULT_INSET,
    val filterMode: FilterMode = FilterMode.COLOR_ENHANCED,
    val rotationDegrees: Int = 0,
    val version: Long = System.currentTimeMillis()
)
