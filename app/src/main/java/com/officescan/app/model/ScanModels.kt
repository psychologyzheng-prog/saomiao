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
 * 相机实时取景器锁定的边缘提示（附带分析帧宽高比，用于拍照后跨流比例一致性校验）。
 */
data class LiveDetectionHint(
    val corners: DocumentCorners,
    val frameAspectRatio: Float
)

/**
 * 办公文档画面强化模式。
 */
enum class FilterMode(val label: String, val description: String) {
    COLOR_ENHANCED("彩色增强", "强力去阴影提纯白，保留红章与手写批注"),
    BW_SHARP("高清黑白", "打印级清晰度，适合纯文字合同"),
    GRAYSCALE("文档灰度", "去阴影柔和灰度，适合表格与票据"),
    ORIGINAL("原图", "仅切边拉直，不做色彩增强")
}

/**
 * 导出文件格式：PDF 或 图片（JPG 存相册）。
 */
enum class ExportFormat(val label: String) {
    PDF("PDF 文档"),
    IMAGE("图片（存相册）")
}

/**
 * 导出清晰度档位。
 */
enum class PdfQuality(
    val label: String,
    val maxLongEdgePx: Int,
    val jpegQuality: Int
) {
    HIGH("高清（推荐打印）", maxLongEdgePx = 3000, jpegQuality = 90),
    STANDARD("标准（适合微信传输）", maxLongEdgePx = 1650, jpegQuality = 80)
}

/**
 * 日期水印样式。
 */
enum class WatermarkStyle(val label: String) {
    BOTTOM_RIGHT("右下角日期"),
    TILED("全页斜向平铺")
}

/**
 * 导出水印配置（默认关闭，导出纯净无水印版）。
 */
data class WatermarkConfig(
    val enabled: Boolean = false,
    val text: String = "",
    val style: WatermarkStyle = WatermarkStyle.BOTTOM_RIGHT
)

/**
 * 标注笔画类型：手写批注 或 马赛克打码。
 */
enum class MarkupType {
    PEN,
    MOSAIC
}

/**
 * 单条矢量标注/马赛克轨迹（坐标归一化到 [0f, 1f]，分辨率无关）。
 */
data class MarkupStroke(
    val type: MarkupType,
    val colorArgb: Int,
    val widthFraction: Float,
    val points: List<NormalizedPoint>
)

/**
 * 扫描项目中的单页数据。
 */
data class ScanPage(
    val id: String = UUID.randomUUID().toString(),
    val originalPath: String,
    val processedPath: String,
    val corners: DocumentCorners = DocumentCorners.DEFAULT_INSET,
    val filterMode: FilterMode = FilterMode.COLOR_ENHANCED,
    val rotationDegrees: Int = 0,
    val markups: List<MarkupStroke> = emptyList(),
    val version: Long = System.currentTimeMillis()
)

/**
 * 独立的扫描文档项目，包含名称、时间与多页列表。
 */
data class ScanDocument(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val pages: List<ScanPage> = emptyList()
)
