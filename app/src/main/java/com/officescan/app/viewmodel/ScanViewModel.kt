package com.officescan.app.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.ExportFormat
import com.officescan.app.model.FilterMode
import com.officescan.app.model.MarkupStroke
import com.officescan.app.model.PdfQuality
import com.officescan.app.model.ScanDocument
import com.officescan.app.model.ScanPage
import com.officescan.app.model.WatermarkConfig
import com.officescan.app.processing.BitmapUtils
import com.officescan.app.processing.DocumentProcessor
import com.officescan.app.processing.ImageExportResult
import com.officescan.app.processing.ImageExporter
import com.officescan.app.processing.MarkupRenderer
import com.officescan.app.processing.PdfExportResult
import com.officescan.app.processing.PdfExporter
import com.officescan.app.storage.DocumentRepository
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
    PROJECTS,
    DETAIL,
    CAMERA,
    EDITOR,
    ANNOTATE,
    ID_CARD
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
    val markups: List<MarkupStroke> = emptyList(),
    val step: EditorStep = EditorStep.CROP,
    val isProcessing: Boolean = false,
    val basePreviewBitmap: Bitmap? = null,
    val previewBitmap: Bitmap? = null,
    val originalBitmap: Bitmap? = null
)

data class ScanUiState(
    val screen: AppScreen = AppScreen.PROJECTS,
    val documents: List<ScanDocument> = emptyList(),
    val activeDocumentId: String? = null,
    val editor: EditorState = EditorState(),
    val isBusy: Boolean = false,
    val busyMessage: String = "",
    val exportResult: PdfExportResult? = null,
    val imageExportResult: ImageExportResult? = null,
    val errorMessage: String? = null
) {
    val activeDocument: ScanDocument?
        get() = documents.find { it.id == activeDocumentId }
}

private data class PreparedEdit(
    val originalPath: String,
    val originalBitmap: Bitmap,
    val basePreviewBitmap: Bitmap?,
    val corners: DocumentCorners,
    val startStep: EditorStep
)

class ScanViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(ScanUiState())
    val uiState: StateFlow<ScanUiState> = _uiState.asStateFlow()

    init {
        loadSavedDocuments()
    }

    private fun loadSavedDocuments() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                DocumentRepository.loadDocuments(getApplication())
            }
            _uiState.update { it.copy(documents = loaded) }
        }
    }

    private fun persistDocuments(docs: List<ScanDocument>) {
        viewModelScope.launch(Dispatchers.IO) {
            DocumentRepository.saveDocuments(getApplication(), docs)
        }
    }

    fun startNewCameraProject() {
        _uiState.update {
            it.copy(
                activeDocumentId = null,
                screen = AppScreen.CAMERA,
                errorMessage = null
            )
        }
    }

    fun openIdCardStitcher() {
        _uiState.update {
            it.copy(
                screen = AppScreen.ID_CARD,
                errorMessage = null
            )
        }
    }

    fun openCameraForActiveProject() {
        _uiState.update { it.copy(screen = AppScreen.CAMERA, errorMessage = null) }
    }

    fun openDocument(documentId: String) {
        _uiState.update {
            it.copy(
                activeDocumentId = documentId,
                screen = AppScreen.DETAIL,
                errorMessage = null
            )
        }
    }

    fun goToProjectsList() {
        releaseEditorBitmaps()
        _uiState.update {
            it.copy(
                screen = AppScreen.PROJECTS,
                activeDocumentId = null,
                editor = EditorState(),
                errorMessage = null
            )
        }
    }

    fun exitCamera() {
        val hasActive = _uiState.value.activeDocument != null
        _uiState.update {
            it.copy(
                screen = if (hasActive) AppScreen.DETAIL else AppScreen.PROJECTS,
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
        _uiState.update { it.copy(exportResult = null, imageExportResult = null) }
    }

    fun renameDocument(documentId: String, newTitle: String) {
        val cleaned = newTitle.trim()
        if (cleaned.isEmpty()) return
        val updated = _uiState.value.documents.map { doc ->
            if (doc.id == documentId) {
                doc.copy(title = cleaned, updatedAt = System.currentTimeMillis())
            } else doc
        }.sortedByDescending { it.updatedAt }
        _uiState.update { it.copy(documents = updated) }
        persistDocuments(updated)
    }

    fun deleteDocument(documentId: String) {
        val target = _uiState.value.documents.find { it.id == documentId } ?: return
        target.pages.forEach { page ->
            File(page.originalPath).delete()
            File(page.processedPath).delete()
        }
        val updated = _uiState.value.documents.filterNot { it.id == documentId }
        val wasActive = _uiState.value.activeDocumentId == documentId
        _uiState.update { state ->
            state.copy(
                documents = updated,
                activeDocumentId = if (wasActive) null else state.activeDocumentId,
                screen = if (wasActive && state.screen == AppScreen.DETAIL) AppScreen.PROJECTS else state.screen
            )
        }
        persistDocuments(updated)
    }

    /**
     * 将身份证正反面拼合好的标准 A4 页面保存为一个全新独立项目，方便继续加用途水印/马赛克或导出。
     */
    fun saveIdCardA4Document(a4Bitmap: Bitmap) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在保存身份证 A4 项目...") }
            try {
                val context = getApplication<Application>()
                val scansDir = BitmapUtils.getScansDir(context)
                val pageId = UUID.randomUUID().toString()
                val origFile = File(scansDir, "${pageId}_orig.jpg")
                val procFile = File(scansDir, "${pageId}_proc.jpg")

                withContext(Dispatchers.IO) {
                    BitmapUtils.saveJpeg(a4Bitmap, origFile, 95)
                    BitmapUtils.saveJpeg(a4Bitmap, procFile, 94)
                }

                val now = System.currentTimeMillis()
                val page = ScanPage(
                    id = pageId,
                    originalPath = origFile.absolutePath,
                    processedPath = procFile.absolutePath,
                    corners = DocumentCorners.FULL_IMAGE,
                    filterMode = FilterMode.ORIGINAL,
                    rotationDegrees = 0,
                    markups = emptyList(),
                    version = now
                )
                val title = "身份证A4_${SimpleDateFormat("MMdd_HHmm", Locale.getDefault()).format(Date(now))}"
                val newDoc = ScanDocument(
                    id = UUID.randomUUID().toString(),
                    title = title,
                    createdAt = now,
                    updatedAt = now,
                    pages = listOf(page)
                )
                val updatedDocs = listOf(newDoc) + _uiState.value.documents
                _uiState.update {
                    it.copy(
                        documents = updatedDocs,
                        activeDocumentId = newDoc.id,
                        screen = AppScreen.DETAIL,
                        isBusy = false,
                        busyMessage = ""
                    )
                }
                persistDocuments(updatedDocs)
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "保存失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    fun onPhotoCaptured(capturedFile: File) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在自动切边并强力去阴影...") }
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
                    val basePreview = if (detected != null) {
                        DocumentProcessor.processPage(
                            source = origBmp,
                            corners = corners,
                            filterMode = FilterMode.COLOR_ENHANCED,
                            rotationDegrees = 0
                        )
                    } else null
                    PreparedEdit(
                        originalPath = normalized.absolutePath,
                        originalBitmap = origBmp,
                        basePreviewBitmap = basePreview,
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
                            basePreviewBitmap = prepared.basePreviewBitmap,
                            previewBitmap = prepared.basePreviewBitmap,
                            corners = prepared.corners,
                            filterMode = FilterMode.COLOR_ENHANCED,
                            rotationDegrees = 0,
                            markups = emptyList(),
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

    fun onGalleryImagesSelected(uris: List<Uri>, createNewProject: Boolean = false) {
        if (uris.isEmpty()) return
        if (createNewProject) {
            _uiState.update { it.copy(activeDocumentId = null) }
        }
        if (uris.size == 1) {
            importSingleImageForEdit(uris.first())
        } else {
            importMultipleImagesBatch(uris)
        }
    }

    private fun importSingleImageForEdit(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在导入并自动切边去阴影...") }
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
                    val basePreview = if (detected != null) {
                        DocumentProcessor.processPage(
                            source = origBmp,
                            corners = corners,
                            filterMode = FilterMode.COLOR_ENHANCED,
                            rotationDegrees = 0
                        )
                    } else null
                    PreparedEdit(
                        originalPath = saved.absolutePath,
                        originalBitmap = origBmp,
                        basePreviewBitmap = basePreview,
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
                            basePreviewBitmap = prepared.basePreviewBitmap,
                            previewBitmap = prepared.basePreviewBitmap,
                            corners = prepared.corners,
                            filterMode = FilterMode.COLOR_ENHANCED,
                            rotationDegrees = 0,
                            markups = emptyList(),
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
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在批量导入与强化（0/${uris.size}）...") }
            try {
                val context = getApplication<Application>()
                val scansDir = BitmapUtils.getScansDir(context)
                val newPages = mutableListOf<ScanPage>()

                uris.forEachIndexed { index, uri ->
                    _uiState.update {
                        it.copy(busyMessage = "正在自动切边与去阴影（${index + 1}/${uris.size}）...")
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

                if (newPages.isEmpty()) {
                    _uiState.update {
                        it.copy(isBusy = false, busyMessage = "", errorMessage = "所选图片均无法解析")
                    }
                    return@launch
                }

                val (updatedDocs, targetDocId) = appendPagesToActiveOrNew(_uiState.value, newPages)
                _uiState.update {
                    it.copy(
                        documents = updatedDocs,
                        activeDocumentId = targetDocId,
                        screen = AppScreen.DETAIL,
                        isBusy = false,
                        busyMessage = ""
                    )
                }
                persistDocuments(updatedDocs)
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

    fun editExistingPage(page: ScanPage) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在加载页面...") }
            try {
                val (origBmp, baseBmp, finalPreviewBmp) = withContext(Dispatchers.Default) {
                    val orig = BitmapUtils.decodeSampledBitmap(page.originalPath, 1800)
                        ?: error("找不到原图文件")
                    val base = DocumentProcessor.processPage(
                        source = orig,
                        corners = page.corners,
                        filterMode = page.filterMode,
                        rotationDegrees = page.rotationDegrees,
                        markups = emptyList()
                    )
                    val preview = if (page.markups.isEmpty()) {
                        base
                    } else {
                        MarkupRenderer.renderMarkups(base, page.markups)
                    }
                    Triple(orig, base, preview)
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
                            markups = page.markups,
                            step = EditorStep.ENHANCE,
                            originalBitmap = origBmp,
                            basePreviewBitmap = baseBmp,
                            previewBitmap = finalPreviewBmp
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

    fun openAnnotateFromEditor() {
        val base = _uiState.value.editor.basePreviewBitmap ?: _uiState.value.editor.previewBitmap ?: return
        _uiState.update {
            it.copy(
                screen = AppScreen.ANNOTATE,
                editor = it.editor.copy(basePreviewBitmap = base)
            )
        }
    }

    fun applyMarkupsFromAnnotate(strokes: List<MarkupStroke>) {
        val base = _uiState.value.editor.basePreviewBitmap ?: run {
            _uiState.update { it.copy(screen = AppScreen.EDITOR) }
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    screen = AppScreen.EDITOR,
                    editor = it.editor.copy(markups = strokes, isProcessing = true)
                )
            }
            val rendered = withContext(Dispatchers.Default) {
                if (strokes.isEmpty()) base else MarkupRenderer.renderMarkups(base, strokes)
            }
            _uiState.update {
                it.copy(
                    editor = it.editor.copy(
                        previewBitmap = rendered,
                        isProcessing = false
                    )
                )
            }
        }
    }

    fun exitAnnotateWithoutSave() {
        _uiState.update { it.copy(screen = AppScreen.EDITOR) }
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
            it.copy(
                editor = it.editor.copy(
                    rotationDegrees = next,
                    markups = rotateMarkupsClockwise90(it.editor.markups)
                )
            )
        }
        refreshEditorPreview()
    }

    private fun refreshEditorPreview() {
        val currentEditor = _uiState.value.editor
        val orig = currentEditor.originalBitmap ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(editor = it.editor.copy(isProcessing = true)) }
            val (base, finalPreview) = withContext(Dispatchers.Default) {
                val cleanBase = DocumentProcessor.processPage(
                    source = orig,
                    corners = currentEditor.corners,
                    filterMode = currentEditor.filterMode,
                    rotationDegrees = currentEditor.rotationDegrees,
                    markups = emptyList()
                )
                val marked = if (currentEditor.markups.isEmpty()) {
                    cleanBase
                } else {
                    MarkupRenderer.renderMarkups(cleanBase, currentEditor.markups)
                }
                cleanBase to marked
            }
            _uiState.update {
                it.copy(
                    editor = it.editor.copy(
                        basePreviewBitmap = base,
                        previewBitmap = finalPreview,
                        isProcessing = false
                    )
                )
            }
        }
    }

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
                            rotationDegrees = editor.rotationDegrees,
                            markups = editor.markups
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
                    markups = editor.markups,
                    version = System.currentTimeMillis()
                )

                val currentState = _uiState.value
                val (updatedDocs, targetDocId) = if (editor.existingPageId != null && currentState.activeDocumentId != null) {
                    val docs = currentState.documents.map { doc ->
                        if (doc.id == currentState.activeDocumentId) {
                            doc.copy(
                                pages = doc.pages.map { if (it.id == pageId) savedPage else it },
                                updatedAt = System.currentTimeMillis()
                            )
                        } else doc
                    }.sortedByDescending { it.updatedAt }
                    docs to currentState.activeDocumentId
                } else {
                    appendPagesToActiveOrNew(currentState, listOf(savedPage))
                }

                releaseEditorBitmaps()
                _uiState.update {
                    it.copy(
                        documents = updatedDocs,
                        activeDocumentId = targetDocId,
                        screen = if (continueShooting) AppScreen.CAMERA else AppScreen.DETAIL,
                        editor = EditorState(),
                        isBusy = false,
                        busyMessage = ""
                    )
                }
                persistDocuments(updatedDocs)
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
        val state = _uiState.value
        val editor = state.editor
        if (editor.existingPageId == null && editor.originalPath.isNotBlank()) {
            File(editor.originalPath).delete()
        }
        val goBackToCamera = editor.fromCamera
        val hasActive = state.activeDocument != null
        releaseEditorBitmaps()
        _uiState.update {
            it.copy(
                screen = when {
                    goBackToCamera -> AppScreen.CAMERA
                    hasActive -> AppScreen.DETAIL
                    else -> AppScreen.PROJECTS
                },
                editor = EditorState()
            )
        }
    }

    fun rotatePageInActiveDocument(pageId: String) {
        val doc = _uiState.value.activeDocument ?: return
        val target = doc.pages.find { it.id == pageId } ?: return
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
                val updatedDocs = _uiState.value.documents.map { d ->
                    if (d.id == doc.id) {
                        d.copy(
                            updatedAt = System.currentTimeMillis(),
                            pages = d.pages.map { p ->
                                if (p.id == pageId) {
                                    p.copy(
                                        rotationDegrees = nextRotation,
                                        markups = rotateMarkupsClockwise90(p.markups),
                                        version = System.currentTimeMillis()
                                    )
                                } else p
                            }
                        )
                    } else d
                }
                _uiState.update { it.copy(documents = updatedDocs, isBusy = false, busyMessage = "") }
                persistDocuments(updatedDocs)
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

    fun movePageInActiveDocument(index: Int, delta: Int) {
        val doc = _uiState.value.activeDocument ?: return
        val targetIndex = index + delta
        if (index !in doc.pages.indices || targetIndex !in doc.pages.indices) return
        val mutable = doc.pages.toMutableList()
        val item = mutable.removeAt(index)
        mutable.add(targetIndex, item)
        val updatedDocs = _uiState.value.documents.map { d ->
            if (d.id == doc.id) d.copy(pages = mutable, updatedAt = System.currentTimeMillis()) else d
        }
        _uiState.update { it.copy(documents = updatedDocs) }
        persistDocuments(updatedDocs)
    }

    fun deletePageInActiveDocument(pageId: String) {
        val doc = _uiState.value.activeDocument ?: return
        val target = doc.pages.find { it.id == pageId } ?: return
        File(target.originalPath).delete()
        File(target.processedPath).delete()

        val remainingPages = doc.pages.filterNot { it.id == pageId }
        val updatedDocs = if (remainingPages.isEmpty()) {
            _uiState.value.documents.filterNot { it.id == doc.id }
        } else {
            _uiState.value.documents.map { d ->
                if (d.id == doc.id) d.copy(pages = remainingPages, updatedAt = System.currentTimeMillis()) else d
            }
        }
        _uiState.update { state ->
            state.copy(
                documents = updatedDocs,
                activeDocumentId = if (remainingPages.isEmpty()) null else state.activeDocumentId,
                screen = if (remainingPages.isEmpty()) AppScreen.PROJECTS else state.screen
            )
        }
        persistDocuments(updatedDocs)
    }

    fun defaultTodayDateText(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
    }

    fun exportActiveDocument(
        format: ExportFormat,
        fileName: String,
        quality: PdfQuality,
        watermark: WatermarkConfig
    ) {
        val doc = _uiState.value.activeDocument ?: return
        if (doc.pages.isEmpty()) return

        viewModelScope.launch {
            val hint = when (format) {
                ExportFormat.PDF -> if (watermark.enabled) "正在生成含日期水印 PDF..." else "正在生成无水印 PDF..."
                ExportFormat.IMAGE -> "正在保存高清图片到相册..."
            }
            _uiState.update { it.copy(isBusy = true, busyMessage = hint) }
            try {
                when (format) {
                    ExportFormat.PDF -> {
                        val result = withContext(Dispatchers.IO) {
                            PdfExporter.exportToPdf(
                                context = getApplication(),
                                pages = doc.pages,
                                rawFileName = fileName,
                                quality = quality,
                                watermark = watermark
                            )
                        }
                        _uiState.update {
                            it.copy(
                                isBusy = false,
                                busyMessage = "",
                                exportResult = result,
                                imageExportResult = null
                            )
                        }
                    }

                    ExportFormat.IMAGE -> {
                        val result = withContext(Dispatchers.IO) {
                            ImageExporter.exportToImages(
                                context = getApplication(),
                                pages = doc.pages,
                                rawBaseName = fileName,
                                quality = quality,
                                watermark = watermark
                            )
                        }
                        _uiState.update {
                            it.copy(
                                isBusy = false,
                                busyMessage = "",
                                exportResult = null,
                                imageExportResult = result
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "导出失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    /**
     * 极速连拍模式：不离开相机页面，后台自动切边去阴影并直接追加到当前项目（或自动创建新项目）。
     */
    fun onPhotoCapturedBatch(capturedFile: File) {
        viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val scansDir = BitmapUtils.getScansDir(context)
                val pageId = UUID.randomUUID().toString()
                val origFile = File(scansDir, "${pageId}_orig.jpg")
                val procFile = File(scansDir, "${pageId}_proc.jpg")

                val savedPage = withContext(Dispatchers.Default) {
                    val normalized = BitmapUtils.normalizeImageFile(capturedFile, origFile)
                        ?: error("无法读取拍摄的图片")
                    capturedFile.delete()
                    val source = BitmapUtils.decodeSampledBitmap(normalized.absolutePath)
                        ?: error("图片解码失败")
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

                val (updatedDocs, targetDocId) = appendPagesToActiveOrNew(_uiState.value, listOf(savedPage))
                _uiState.update {
                    it.copy(
                        documents = updatedDocs,
                        activeDocumentId = targetDocId
                    )
                }
                persistDocuments(updatedDocs)
            } catch (t: Throwable) {
                capturedFile.delete()
                _uiState.update {
                    it.copy(errorMessage = "连拍页处理失败：${t.message ?: "请重试"}")
                }
            }
        }
    }

    /**
     * 对当前项目内的全部页面一键统一应用指定滤镜（同时保留每页已有的手写批注与马赛克）。
     */
    fun applyFilterToAllPagesInActiveDocument(mode: FilterMode) {
        val doc = _uiState.value.activeDocument ?: return
        if (doc.pages.isEmpty()) return

        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在统一应用「${mode.label}」...") }
            try {
                val updatedPages = ArrayList<ScanPage>(doc.pages.size)
                doc.pages.forEachIndexed { index, page ->
                    _uiState.update {
                        it.copy(busyMessage = "正在应用「${mode.label}」（${index + 1}/${doc.pages.size}）...")
                    }
                    val updatedPage = withContext(Dispatchers.Default) {
                        val fullOrig = BitmapUtils.decodeSampledBitmap(page.originalPath)
                            ?: return@withContext page
                        try {
                            val processed = DocumentProcessor.processPage(
                                source = fullOrig,
                                corners = page.corners,
                                filterMode = mode,
                                rotationDegrees = page.rotationDegrees,
                                markups = page.markups
                            )
                            try {
                                BitmapUtils.saveJpeg(processed, File(page.processedPath), 93)
                            } finally {
                                processed.recycle()
                            }
                            page.copy(filterMode = mode, version = System.currentTimeMillis())
                        } finally {
                            fullOrig.recycle()
                        }
                    }
                    updatedPages.add(updatedPage)
                }

                val updatedDocs = _uiState.value.documents.map { d ->
                    if (d.id == doc.id) {
                        d.copy(pages = updatedPages, updatedAt = System.currentTimeMillis())
                    } else d
                }
                _uiState.update {
                    it.copy(
                        documents = updatedDocs,
                        isBusy = false,
                        busyMessage = ""
                    )
                }
                persistDocuments(updatedDocs)
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        errorMessage = "批量切换滤镜失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    private fun rotateMarkupsClockwise90(markups: List<MarkupStroke>): List<MarkupStroke> {
        if (markups.isEmpty()) return markups
        return markups.map { stroke ->
            stroke.copy(
                points = stroke.points.map { p ->
                    com.officescan.app.model.NormalizedPoint(
                        x = (1f - p.y).coerceIn(0f, 1f),
                        y = p.x.coerceIn(0f, 1f)
                    )
                }
            )
        }
    }

    private fun appendPagesToActiveOrNew(
        state: ScanUiState,
        newPages: List<ScanPage>
    ): Pair<List<ScanDocument>, String> {
        val now = System.currentTimeMillis()
        val existingId = state.activeDocumentId
        val existingDoc = state.documents.find { it.id == existingId }
        return if (existingDoc != null) {
            val updated = state.documents.map { doc ->
                if (doc.id == existingDoc.id) {
                    doc.copy(pages = doc.pages + newPages, updatedAt = now)
                } else doc
            }.sortedByDescending { it.updatedAt }
            updated to existingDoc.id
        } else {
            val title = "扫描文档_${SimpleDateFormat("MMdd_HHmm", Locale.getDefault()).format(Date(now))}"
            val newDoc = ScanDocument(
                id = UUID.randomUUID().toString(),
                title = title,
                createdAt = now,
                updatedAt = now,
                pages = newPages
            )
            (listOf(newDoc) + state.documents) to newDoc.id
        }
    }

    private fun releaseEditorBitmaps() {
        _uiState.update {
            it.copy(
                editor = it.editor.copy(
                    basePreviewBitmap = null,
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
