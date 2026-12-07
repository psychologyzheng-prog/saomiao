package com.officescan.app.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.FilterMode
import com.officescan.app.model.PdfQuality
import com.officescan.app.model.ScanPage
import com.officescan.app.processing.BitmapUtils
import com.officescan.app.processing.DocumentProcessor
import com.officescan.app.processing.PdfExportResult
import com.officescan.app.processing.PdfExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class AppScreen {
    HOME,
    CAMERA,
    EDITOR
}

enum class EditorStep {
    CROP,
    ENHANCE
}

data class EditorState(
    val existingPageId: String? = null,
    val fromCamera: Boolean = false,
    val originalPath: String = "",
    val corners: DocumentCorners = DocumentCorners.DEFAULT_INSET,
    val filterMode: FilterMode = FilterMode.COLOR_ENHANCED,
    val rotationDegrees: Int = 0,
    val step: EditorStep = EditorStep.CROP,
    val isProcessing: Boolean = false,
    val previewBitmap: Bitmap? = null,
    val originalBitmap: Bitmap? = null
)

data class ScanUiState(
    val screen: AppScreen = AppScreen.HOME,
    val pages: List<ScanPage> = emptyList(),
    val editor: EditorState = EditorState(),
    val isBusy: Boolean = false,
    val busyMessage: String = "",
    val exportResult: PdfExportResult? = null,
    val errorMessage: String? = null
)

private data class PreparedEdit(
    val originalPath: String,
    val originalBitmap: Bitmap,
    val previewBitmap: Bitmap?,
    val corners: DocumentCorners,
    val startStep: EditorStep
)

class ScanViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(ScanUiState())
    val uiState: StateFlow<ScanUiState> = _uiState.asStateFlow()

    fun openCamera() {
        _uiState.update { it.copy(screen = AppScreen.CAMERA, errorMessage = null) }
    }

    fun goHome() {
        releaseEditorBitmaps()
        _uiState.update {
            it.copy(
                screen = AppScreen.HOME,
                editor = EditorState(),
                errorMessage = null
            )
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun reportError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    fun dismissExportResult() {
        _uiState.update { it.copy(exportResult = null) }
    }

    /**
     * 相机拍摄完成后调用：校正 EXIF -> 自动识别文档四角 -> 识别成功直接拉直并强化预览（免去手动拖角）。
     */
    fun onPhotoCaptured(capturedFile: File) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在自动切边并强化画面...") }
            try {
                val context = getApplication<Application>()
                val pageId = UUID.randomUUID().toString()
                val originalFile = File(BitmapUtils.getScansDir(context), "${pageId}_orig.jpg")

                val prepared = withContext(Dispatchers.Default) {
                    val normalized = BitmapUtils.normalizeImageFile(capturedFile, originalFile)
                        ?: error("无法读取拍摄的图片")
                    capturedFile.delete()
                    val origBmp = BitmapUtils.decodeSampledBitmap(normalized.absolutePath, 1800)
                        ?: error("图片解码失败")
                    val detected = DocumentProcessor.detectDocumentCornersOrNull(origBmp, fastMode = false)
                    val corners = detected ?: DocumentCorners.DEFAULT_INSET
                    val previewBmp = if (detected != null) {
                        DocumentProcessor.processPage(
                            source = origBmp,
                            corners = corners,
                            filterMode = FilterMode.COLOR_ENHANCED,
                            rotationDegrees = 0
                        )
                    } else {
                        null
                    }
                    PreparedEdit(
                        originalPath = normalized.absolutePath,
                        originalBitmap = origBmp,
                        previewBitmap = previewBmp,
                        corners = corners,
                        startStep = if (detected != null) EditorStep.ENHANCE else EditorStep.CROP
                    )
                }

                releaseEditorBitmaps()
                _uiState.update {
                    it.copy(
                        screen = AppScreen.EDITOR,
                        isBusy = false,
                        busyMessage = "",
                        editor = EditorState(
                            existingPageId = null,
                            fromCamera = true,
                            originalPath = prepared.originalPath,
                            originalBitmap = prepared.originalBitmap,
                            previewBitmap = prepared.previewBitmap,
                            corners = prepared.corners,
                            filterMode = FilterMode.COLOR_ENHANCED,
                            rotationDegrees = 0,
                            step = prepared.startStep
                        )
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "照片处理失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    /**
     * 从相册导入图片：
     * - 选 1 张：直接进入切边与强化页，方便精调
     * - 选多张：自动找边 + 彩色增强批量加入页面列表（后续点任意页都能重调）
     */
    fun onGalleryImagesSelected(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (uris.size == 1) {
            importSingleImageForEdit(uris.first())
        } else {
            importMultipleImagesBatch(uris)
        }
    }

    private fun importSingleImageForEdit(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在导入并自动切边强化...") }
            try {
                val context = getApplication<Application>()
                val pageId = UUID.randomUUID().toString()
                val originalFile = File(BitmapUtils.getScansDir(context), "${pageId}_orig.jpg")

                val prepared = withContext(Dispatchers.Default) {
                    val saved = BitmapUtils.copyAndNormalizeUri(context, uri, originalFile)
                        ?: error("无法读取所选图片")
                    val origBmp = BitmapUtils.decodeSampledBitmap(saved.absolutePath, 1800)
                        ?: error("图片解码失败")
                    val detected = DocumentProcessor.detectDocumentCornersOrNull(origBmp, fastMode = false)
                    val corners = detected ?: DocumentCorners.DEFAULT_INSET
                    val previewBmp = if (detected != null) {
                        DocumentProcessor.processPage(
                            source = origBmp,
                            corners = corners,
                            filterMode = FilterMode.COLOR_ENHANCED,
                            rotationDegrees = 0
                        )
                    } else {
                        null
                    }
                    PreparedEdit(
                        originalPath = saved.absolutePath,
                        originalBitmap = origBmp,
                        previewBitmap = previewBmp,
                        corners = corners,
                        startStep = if (detected != null) EditorStep.ENHANCE else EditorStep.CROP
                    )
                }

                releaseEditorBitmaps()
                _uiState.update {
                    it.copy(
                        screen = AppScreen.EDITOR,
                        isBusy = false,
                        busyMessage = "",
                        editor = EditorState(
                            existingPageId = null,
                            fromCamera = false,
                            originalPath = prepared.originalPath,
                            originalBitmap = prepared.originalBitmap,
                            previewBitmap = prepared.previewBitmap,
                            corners = prepared.corners,
                            filterMode = FilterMode.COLOR_ENHANCED,
                            rotationDegrees = 0,
                            step = prepared.startStep
                        )
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "导入失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    private fun importMultipleImagesBatch(uris: List<Uri>) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在批量导入与增强（0/${uris.size}）...") }
            try {
                val context = getApplication<Application>()
                val scansDir = BitmapUtils.getScansDir(context)
                val newPages = mutableListOf<ScanPage>()

                uris.forEachIndexed { index, uri ->
                    _uiState.update {
                        it.copy(busyMessage = "正在自动切边与强化（${index + 1}/${uris.size}）...")
                    }
                    val page = withContext(Dispatchers.Default) {
                        val pageId = UUID.randomUUID().toString()
                        val origFile = File(scansDir, "${pageId}_orig.jpg")
                        val procFile = File(scansDir, "${pageId}_proc.jpg")

                        val saved = BitmapUtils.copyAndNormalizeUri(context, uri, origFile)
                            ?: return@withContext null
                        val source = BitmapUtils.decodeSampledBitmap(saved.absolutePath)
                            ?: return@withContext null
                        try {
                            val corners = DocumentProcessor.detectDocumentCorners(source)
                            val processed = DocumentProcessor.processPage(
                                source = source,
                                corners = corners,
                                filterMode = FilterMode.COLOR_ENHANCED,
                                rotationDegrees = 0
                            )
                            try {
                                BitmapUtils.saveJpeg(processed, procFile, 92)
                            } finally {
                                processed.recycle()
                            }
                            ScanPage(
                                id = pageId,
                                originalPath = origFile.absolutePath,
                                processedPath = procFile.absolutePath,
                                corners = corners,
                                filterMode = FilterMode.COLOR_ENHANCED,
                                rotationDegrees = 0
                            )
                        } finally {
                            source.recycle()
                        }
                    }
                    if (page != null) newPages.add(page)
                }

                _uiState.update {
                    it.copy(
                        screen = AppScreen.HOME,
                        pages = it.pages + newPages,
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = if (newPages.isEmpty()) "所选图片均无法解析" else null
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "批量导入失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    /**
     * 点击首页已有页面进行二次编辑（可直接切换滤镜或重新调整切边）。
     */
    fun editExistingPage(page: ScanPage) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在加载页面...") }
            try {
                val (origBmp, previewBmp) = withContext(Dispatchers.Default) {
                    val orig = BitmapUtils.decodeSampledBitmap(page.originalPath, 1800)
                        ?: error("找不到原图文件")
                    val prev = BitmapUtils.decodeSampledBitmap(page.processedPath, 1600)
                        ?: DocumentProcessor.processPage(orig, page.corners, page.filterMode, page.rotationDegrees)
                    orig to prev
                }
                releaseEditorBitmaps()
                _uiState.update {
                    it.copy(
                        screen = AppScreen.EDITOR,
                        isBusy = false,
                        busyMessage = "",
                        editor = EditorState(
                            existingPageId = page.id,
                            fromCamera = false,
                            originalPath = page.originalPath,
                            corners = page.corners,
                            filterMode = page.filterMode,
                            rotationDegrees = page.rotationDegrees,
                            step = EditorStep.ENHANCE,
                            originalBitmap = origBmp,
                            previewBitmap = previewBmp
                        )
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "打开页面失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    fun updateEditorCorners(corners: DocumentCorners) {
        _uiState.update { it.copy(editor = it.editor.copy(corners = corners)) }
    }

    fun resetCornersFullImage() {
        _uiState.update { it.copy(editor = it.editor.copy(corners = DocumentCorners.FULL_IMAGE)) }
    }

    fun reDetectCorners() {
        val orig = _uiState.value.editor.originalBitmap ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(editor = it.editor.copy(isProcessing = true)) }
            val detected = withContext(Dispatchers.Default) {
                DocumentProcessor.detectDocumentCorners(orig)
            }
            _uiState.update {
                it.copy(editor = it.editor.copy(corners = detected, isProcessing = false))
            }
        }
    }

    fun goToCropStep() {
        _uiState.update { it.copy(editor = it.editor.copy(step = EditorStep.CROP)) }
    }

    fun proceedToEnhanceStep() {
        _uiState.update { it.copy(editor = it.editor.copy(step = EditorStep.ENHANCE)) }
        refreshEditorPreview()
    }

    fun selectFilter(mode: FilterMode) {
        if (_uiState.value.editor.filterMode == mode) return
        _uiState.update { it.copy(editor = it.editor.copy(filterMode = mode)) }
        refreshEditorPreview()
    }

    fun rotateEditorPreview() {
        _uiState.update {
            val next = (it.editor.rotationDegrees + 90) % 360
            it.copy(editor = it.editor.copy(rotationDegrees = next))
        }
        refreshEditorPreview()
    }

    private fun refreshEditorPreview() {
        val currentEditor = _uiState.value.editor
        val orig = currentEditor.originalBitmap ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(editor = it.editor.copy(isProcessing = true)) }
            val processed = withContext(Dispatchers.Default) {
                DocumentProcessor.processPage(
                    source = orig,
                    corners = currentEditor.corners,
                    filterMode = currentEditor.filterMode,
                    rotationDegrees = currentEditor.rotationDegrees
                )
            }
            _uiState.update {
                it.copy(
                    editor = it.editor.copy(
                        previewBitmap = processed,
                        isProcessing = false
                    )
                )
            }
        }
    }

    /**
     * 按高分辨率保存当前编辑页，并选择返回首页或继续拍照。
     */
    fun saveEditorPage(continueShooting: Boolean) {
        val editor = _uiState.value.editor
        if (editor.originalPath.isBlank()) return

        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在生成高清页面...") }
            try {
                val context = getApplication<Application>()
                val scansDir = BitmapUtils.getScansDir(context)
                val pageId = editor.existingPageId ?: UUID.randomUUID().toString()
                val procFile = File(scansDir, "${pageId}_proc.jpg")

                withContext(Dispatchers.Default) {
                    val fullOrig = BitmapUtils.decodeSampledBitmap(editor.originalPath)
                        ?: error("无法读取原图")
                    try {
                        val fullProcessed = DocumentProcessor.processPage(
                            source = fullOrig,
                            corners = editor.corners,
                            filterMode = editor.filterMode,
                            rotationDegrees = editor.rotationDegrees
                        )
                        try {
                            BitmapUtils.saveJpeg(fullProcessed, procFile, 93)
                        } finally {
                            fullProcessed.recycle()
                        }
                    } finally {
                        fullOrig.recycle()
                    }
                }

                val savedPage = ScanPage(
                    id = pageId,
                    originalPath = editor.originalPath,
                    processedPath = procFile.absolutePath,
                    corners = editor.corners,
                    filterMode = editor.filterMode,
                    rotationDegrees = editor.rotationDegrees,
                    version = System.currentTimeMillis()
                )

                releaseEditorBitmaps()
                _uiState.update { state ->
                    val updatedList = if (editor.existingPageId != null) {
                        state.pages.map { if (it.id == pageId) savedPage else it }
                    } else {
                        state.pages + savedPage
                    }
                    state.copy(
                        pages = updatedList,
                        screen = if (continueShooting) AppScreen.CAMERA else AppScreen.HOME,
                        editor = EditorState(),
                        isBusy = false,
                        busyMessage = ""
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "保存页面失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    fun discardEditorAndBack() {
        val editor = _uiState.value.editor
        if (editor.existingPageId == null && editor.originalPath.isNotBlank()) {
            File(editor.originalPath).delete()
        }
        val goBackToCamera = editor.fromCamera
        releaseEditorBitmaps()
        _uiState.update {
            it.copy(
                screen = if (goBackToCamera) AppScreen.CAMERA else AppScreen.HOME,
                editor = EditorState()
            )
        }
    }

    fun rotatePageOnHome(pageId: String) {
        val target = _uiState.value.pages.find { it.id == pageId } ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在旋转页面...") }
            try {
                val nextRotation = (target.rotationDegrees + 90) % 360
                withContext(Dispatchers.Default) {
                    val bmp = BitmapUtils.decodeSampledBitmap(target.processedPath)
                        ?: error("页面读取失败")
                    val rotated = BitmapUtils.rotateBitmap(bmp, 90)
                    try {
                        BitmapUtils.saveJpeg(rotated, File(target.processedPath), 93)
                    } finally {
                        if (rotated !== bmp) rotated.recycle()
                        bmp.recycle()
                    }
                }
                _uiState.update { state ->
                    state.copy(
                        isBusy = false,
                        busyMessage = "",
                        pages = state.pages.map {
                            if (it.id == pageId) {
                                it.copy(
                                    rotationDegrees = nextRotation,
                                    version = System.currentTimeMillis()
                                )
                            } else it
                        }
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "旋转失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    fun movePage(index: Int, delta: Int) {
        _uiState.update { state ->
            val targetIndex = index + delta
            if (index !in state.pages.indices || targetIndex !in state.pages.indices) return@update state
            val mutable = state.pages.toMutableList()
            val item = mutable.removeAt(index)
            mutable.add(targetIndex, item)
            state.copy(pages = mutable)
        }
    }

    fun deletePage(pageId: String) {
        val target = _uiState.value.pages.find { it.id == pageId } ?: return
        File(target.originalPath).delete()
        File(target.processedPath).delete()
        _uiState.update { state ->
            state.copy(pages = state.pages.filterNot { it.id == pageId })
        }
    }

    fun clearAllPages() {
        _uiState.value.pages.forEach { page ->
            File(page.originalPath).delete()
            File(page.processedPath).delete()
        }
        _uiState.update { it.copy(pages = emptyList()) }
    }

    fun defaultPdfFileName(): String {
        val formatter = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault())
        return "扫描文档_${formatter.format(Date())}"
    }

    fun exportPdf(fileName: String, quality: PdfQuality) {
        val pages = _uiState.value.pages
        if (pages.isEmpty()) return

        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在生成无水印 PDF...") }
            try {
                val result = withContext(Dispatchers.IO) {
                    PdfExporter.exportToPdf(
                        context = getApplication(),
                        pages = pages,
                        rawFileName = fileName,
                        quality = quality
                    )
                }
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        exportResult = result
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "PDF 导出失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    private fun releaseEditorBitmaps() {
        // 由 Compose 引用的状态 Bitmap 交给 GC 安全回收，避免界面重组期间触发 recycled bitmap 异常
        _uiState.update {
            it.copy(
                editor = it.editor.copy(
                    previewBitmap = null,
                    originalBitmap = null
                )
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        releaseEditorBitmaps()
    }
}
