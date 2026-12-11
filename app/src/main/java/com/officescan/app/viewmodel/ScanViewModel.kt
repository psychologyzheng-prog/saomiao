package com.officescan.app.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.ExportFormat
import com.officescan.app.model.FilterMode
import com.officescan.app.model.LiveDetectionHint
import com.officescan.app.model.MarkupStroke
import com.officescan.app.model.NormalizedPoint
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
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
import kotlin.math.abs
import kotlin.math.hypot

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

enum class IdSide(val title: String) {
    FRONT("人像面（正面）"),
    BACK("国徽面（反面）")
}

data class IdSideData(
    val sourceBitmap: Bitmap,
    val corners: DocumentCorners,
    val cardBitmap: Bitmap
)

data class IdCardState(
    val frontSide: IdSideData? = null,
    val backSide: IdSideData? = null,
    val filterMode: FilterMode = FilterMode.COLOR_ENHANCED,
    val realPhysicalScale: Boolean = true,
    val a4Preview: Bitmap? = null,
    val isWorking: Boolean = false,
    val capturingSide: IdSide? = null,
    val croppingSide: IdSide? = null
)

data class EditorState(
    val existingPageId: String? = null,
    val fromCamera: Boolean = false,
    val originalPath: String = "",
    val corners: DocumentCorners = DocumentCorners.DEFAULT_INSET,
    val cornersBeforeCropEdit: DocumentCorners? = null,
    val filterMode: FilterMode = FilterMode.COLOR_ENHANCED,
    val rotationDegrees: Int = 0,
    val markups: List<MarkupStroke> = emptyList(),
    val draftAnnotateStrokes: List<MarkupStroke>? = null,
    val hasUnsavedChanges: Boolean = false,
    val showDiscardConfirm: Boolean = false,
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
    val pendingBurstCount: Int = 0,
    val editor: EditorState = EditorState(),
    val idCard: IdCardState = IdCardState(),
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

private data class BurstCaptureTask(
    val capturedFile: File,
    val liveHint: LiveDetectionHint?,
    val targetDocumentId: String
)

class ScanViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(ScanUiState())
    val uiState: StateFlow<ScanUiState> = _uiState.asStateFlow()

    private val persistChannel = Channel<List<ScanDocument>>(Channel.CONFLATED)
    private val burstChannel = Channel<BurstCaptureTask>(Channel.UNLIMITED)

    private var previewJob: Job? = null
    private var idCardComposeJob: Job? = null
    private var reservedBurstDocumentId: String? = null

    init {
        startPersistenceWorker()
        startBurstWorker()
        loadSavedDocuments()
        cleanExpiredCacheAsync()
    }

    private fun startPersistenceWorker() {
        viewModelScope.launch(Dispatchers.IO) {
            for (docsSnapshot in persistChannel) {
                DocumentRepository.saveDocuments(getApplication(), docsSnapshot)
            }
        }
    }

    private fun startBurstWorker() {
        viewModelScope.launch {
            for (task in burstChannel) {
                processSingleBurstTask(task)
            }
        }
    }

    private fun cleanExpiredCacheAsync() {
        viewModelScope.launch(Dispatchers.IO) {
            BitmapUtils.cleanStaleCacheFiles(getApplication())
        }
    }

    private fun loadSavedDocuments() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                DocumentRepository.loadDocuments(getApplication())
            }
            _uiState.update { state ->
                // 若加载完成前已有新增项目，按 id 合并避免覆盖
                if (state.documents.isEmpty()) {
                    state.copy(documents = loaded)
                } else {
                    val existingIds = state.documents.mapTo(HashSet()) { it.id }
                    val merged = (state.documents + loaded.filterNot { it.id in existingIds })
                        .sortedByDescending { it.updatedAt }
                    state.copy(documents = merged)
                }
            }
        }
    }

    private fun persistDocuments(docs: List<ScanDocument>) {
        persistChannel.trySend(docs)
    }

    fun startNewCameraProject() {
        reservedBurstDocumentId = null
        _uiState.update {
            it.copy(
                activeDocumentId = null,
                screen = AppScreen.CAMERA,
                errorMessage = null
            )
        }
    }

    fun openIdCardStitcher() {
        idCardComposeJob?.cancel()
        _uiState.update {
            it.copy(
                screen = AppScreen.ID_CARD,
                idCard = IdCardState(),
                errorMessage = null
            )
        }
    }

    fun onIdCardBackPressed() {
        val idState = _uiState.value.idCard
        when {
            idState.capturingSide != null -> closeIdCardCamera()
            idState.croppingSide != null -> closeIdCardCrop()
            else -> exitIdCardStitcher()
        }
    }

    fun exitIdCardStitcher() {
        idCardComposeJob?.cancel()
        _uiState.update {
            it.copy(
                screen = AppScreen.PROJECTS,
                idCard = IdCardState(),
                errorMessage = null
            )
        }
    }

    fun startIdCardCamera(side: IdSide) {
        _uiState.update { it.copy(idCard = it.idCard.copy(capturingSide = side)) }
    }

    fun closeIdCardCamera() {
        _uiState.update { it.copy(idCard = it.idCard.copy(capturingSide = null)) }
    }

    fun startIdCardCrop(side: IdSide) {
        _uiState.update { it.copy(idCard = it.idCard.copy(croppingSide = side)) }
    }

    fun closeIdCardCrop() {
        _uiState.update { it.copy(idCard = it.idCard.copy(croppingSide = null)) }
    }

    fun selectIdCardFilter(mode: FilterMode) {
        if (_uiState.value.idCard.filterMode == mode) return
        _uiState.update { it.copy(idCard = it.idCard.copy(filterMode = mode)) }
        refreshIdCardA4Preview()
    }

    fun selectIdCardScale(realPhysicalScale: Boolean) {
        if (_uiState.value.idCard.realPhysicalScale == realPhysicalScale) return
        _uiState.update { it.copy(idCard = it.idCard.copy(realPhysicalScale = realPhysicalScale)) }
        refreshIdCardA4Preview()
    }

    fun onIdCardPhotoCaptured(side: IdSide, file: File) {
        _uiState.update {
            it.copy(idCard = it.idCard.copy(capturingSide = null, isWorking = true))
        }
        viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val sideData = withContext(Dispatchers.Default) {
                    val outFile = File(BitmapUtils.getCapturesDir(context), "id_norm_${System.currentTimeMillis()}.jpg")
                    val saved = BitmapUtils.normalizeImageFile(file, outFile) ?: error("照片读取失败")
                    file.delete()
                    val decoded = try {
                        BitmapUtils.decodeSampledBitmap(saved.absolutePath, 2000) ?: error("解码失败")
                    } finally {
                        saved.delete()
                    }
                    val detected = DocumentProcessor.detectDocumentCornersOrNull(decoded, fastMode = false)
                        ?: defaultIdCardCorners(decoded.width, decoded.height)
                    val warped = MarkupRenderer.warpIdCardSide(decoded, detected)
                    IdSideData(decoded, detected, warped)
                }
                _uiState.update { state ->
                    val nextIdCard = if (side == IdSide.FRONT) {
                        state.idCard.copy(frontSide = sideData, isWorking = false)
                    } else {
                        state.idCard.copy(backSide = sideData, isWorking = false)
                    }
                    state.copy(idCard = nextIdCard)
                }
                refreshIdCardA4Preview()
            } catch (t: Throwable) {
                file.delete()
                _uiState.update {
                    it.copy(
                        idCard = it.idCard.copy(isWorking = false),
                        errorMessage = "拍照处理失败：${t.message ?: "请重试"}"
                    )
                }
            }
        }
    }

    fun onIdCardGallerySelected(side: IdSide, uri: Uri) {
        _uiState.update { it.copy(idCard = it.idCard.copy(isWorking = true)) }
        viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val sideData = withContext(Dispatchers.Default) {
                    val tmpFile = File(BitmapUtils.getCapturesDir(context), "id_${System.currentTimeMillis()}.jpg")
                    val saved = BitmapUtils.copyAndNormalizeUri(context, uri, tmpFile) ?: error("图片读取失败")
                    val decoded = try {
                        BitmapUtils.decodeSampledBitmap(saved.absolutePath, 2000) ?: error("图片解码失败")
                    } finally {
                        saved.delete()
                    }
                    val detected = DocumentProcessor.detectDocumentCornersOrNull(decoded, fastMode = false)
                        ?: defaultIdCardCorners(decoded.width, decoded.height)
                    val warped = MarkupRenderer.warpIdCardSide(decoded, detected)
                    IdSideData(decoded, detected, warped)
                }
                _uiState.update { state ->
                    val nextIdCard = if (side == IdSide.FRONT) {
                        state.idCard.copy(frontSide = sideData, isWorking = false)
                    } else {
                        state.idCard.copy(backSide = sideData, isWorking = false)
                    }
                    state.copy(idCard = nextIdCard)
                }
                refreshIdCardA4Preview()
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        idCard = it.idCard.copy(isWorking = false),
                        errorMessage = "导入失败：${t.message ?: "请重试"}"
                    )
                }
            }
        }
    }

    fun applyIdCardCrop(side: IdSide, corners: DocumentCorners) {
        val idState = _uiState.value.idCard
        val sideData = if (side == IdSide.FRONT) idState.frontSide else idState.backSide
        if (sideData == null) {
            closeIdCardCrop()
            return
        }
        _uiState.update {
            it.copy(idCard = it.idCard.copy(croppingSide = null, isWorking = true))
        }
        viewModelScope.launch {
            try {
                val warped = withContext(Dispatchers.Default) {
                    MarkupRenderer.warpIdCardSide(sideData.sourceBitmap, corners)
                }
                val updatedSide = sideData.copy(corners = corners, cardBitmap = warped)
                _uiState.update { state ->
                    val nextIdCard = if (side == IdSide.FRONT) {
                        state.idCard.copy(frontSide = updatedSide, isWorking = false)
                    } else {
                        state.idCard.copy(backSide = updatedSide, isWorking = false)
                    }
                    state.copy(idCard = nextIdCard)
                }
                refreshIdCardA4Preview()
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        idCard = it.idCard.copy(isWorking = false),
                        errorMessage = "裁切失败：${t.message ?: "请重试"}"
                    )
                }
            }
        }
    }

    private fun refreshIdCardA4Preview() {
        idCardComposeJob?.cancel()
        val idState = _uiState.value.idCard
        val front = idState.frontSide
        val back = idState.backSide
        if (front == null || back == null) {
            _uiState.update { it.copy(idCard = it.idCard.copy(a4Preview = null, isWorking = false)) }
            return
        }
        val mode = idState.filterMode
        val realScale = idState.realPhysicalScale

        idCardComposeJob = viewModelScope.launch {
            _uiState.update { it.copy(idCard = it.idCard.copy(isWorking = true)) }
            try {
                val composed = withContext(Dispatchers.Default) {
                    MarkupRenderer.composeIdCardA4(
                        frontRaw = front.cardBitmap,
                        backRaw = back.cardBitmap,
                        filterMode = mode,
                        realPhysicalScale = realScale
                    )
                }
                ensureActive()
                _uiState.update {
                    it.copy(idCard = it.idCard.copy(a4Preview = composed, isWorking = false))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        idCard = it.idCard.copy(isWorking = false),
                        errorMessage = "A4 拼版失败：${t.message ?: "请重试"}"
                    )
                }
            }
        }
    }

    fun openCameraForActiveProject() {
        reservedBurstDocumentId = _uiState.value.activeDocumentId
        _uiState.update { it.copy(screen = AppScreen.CAMERA, errorMessage = null) }
    }

    fun openDocument(documentId: String) {
        reservedBurstDocumentId = documentId
        _uiState.update {
            it.copy(
                activeDocumentId = documentId,
                screen = AppScreen.DETAIL,
                errorMessage = null
            )
        }
    }

    fun goToProjectsList() {
        previewJob?.cancel()
        idCardComposeJob?.cancel()
        reservedBurstDocumentId = null
        _uiState.update {
            it.copy(
                screen = AppScreen.PROJECTS,
                activeDocumentId = null,
                editor = EditorState(),
                idCard = IdCardState(),
                errorMessage = null
            )
        }
    }

    fun exitCamera() {
        _uiState.update { state ->
            val targetId = state.activeDocumentId ?: reservedBurstDocumentId
            val hasDoc = targetId != null && state.documents.any { it.id == targetId }
            state.copy(
                activeDocumentId = if (hasDoc) targetId else state.activeDocumentId,
                screen = if (hasDoc) AppScreen.DETAIL else AppScreen.PROJECTS,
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
        var persisted: List<ScanDocument>? = null
        _uiState.update { state ->
            val now = System.currentTimeMillis()
            val updated = state.documents.map { doc ->
                if (doc.id == documentId) {
                    doc.copy(title = cleaned, updatedAt = now)
                } else doc
            }.sortedByDescending { it.updatedAt }
            persisted = updated
            state.copy(documents = updated)
        }
        persisted?.let(::persistDocuments)
    }

    fun deleteDocument(documentId: String) {
        val target = _uiState.value.documents.find { it.id == documentId } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            target.pages.forEach { page ->
                File(page.originalPath).delete()
                File(page.processedPath).delete()
            }
        }
        var persisted: List<ScanDocument>? = null
        _uiState.update { state ->
            val updated = state.documents.filterNot { it.id == documentId }
            val wasActive = state.activeDocumentId == documentId
            persisted = updated
            state.copy(
                documents = updated,
                activeDocumentId = if (wasActive) null else state.activeDocumentId,
                screen = if (wasActive && state.screen == AppScreen.DETAIL) AppScreen.PROJECTS else state.screen
            )
        }
        persisted?.let(::persistDocuments)
    }

    /**
     * 将身份证正反面拼合好的标准 A4 页面保存为一个全新独立项目，方便继续加用途水印/马赛克或导出。
     */
    fun saveIdCardA4Document() {
        val a4Bitmap = _uiState.value.idCard.a4Preview ?: return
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
                idCardComposeJob?.cancel()
                var persisted: List<ScanDocument>? = null
                _uiState.update { state ->
                    val updatedDocs = listOf(newDoc) + state.documents
                    persisted = updatedDocs
                    state.copy(
                        documents = updatedDocs,
                        activeDocumentId = newDoc.id,
                        screen = AppScreen.DETAIL,
                        idCard = IdCardState(),
                        isBusy = false,
                        busyMessage = ""
                    )
                }
                persisted?.let(::persistDocuments)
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

    fun onPhotoCaptured(capturedFile: File, liveHint: LiveDetectionHint? = null) {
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
                        ?: run {
                            normalized.delete()
                            error("图片解码失败")
                        }
                    val detected = resolveCaptureCorners(origBmp, liveHint)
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

                previewJob?.cancel()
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
                            hasUnsavedChanges = true,
                            step = prepared.startStep
                        )
                    )
                }
            } catch (t: Throwable) {
                capturedFile.delete()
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
            reservedBurstDocumentId = null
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
                        ?: run {
                            saved.delete()
                            error("图片解码失败")
                        }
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

                previewJob?.cancel()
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
                            hasUnsavedChanges = true,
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
                            ?: run {
                                saved.delete()
                                return@withContext null
                            }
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
                        } catch (t: Throwable) {
                            origFile.delete()
                            procFile.delete()
                            throw t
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

                var persisted: List<ScanDocument>? = null
                _uiState.update { state ->
                    val (updatedDocs, targetDocId) = appendPagesToDocumentOrNew(
                        documents = state.documents,
                        preferredDocumentId = state.activeDocumentId,
                        newPages = newPages
                    )
                    persisted = updatedDocs
                    state.copy(
                        documents = updatedDocs,
                        activeDocumentId = targetDocId,
                        screen = AppScreen.DETAIL,
                        isBusy = false,
                        busyMessage = ""
                    )
                }
                persisted?.let(::persistDocuments)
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
                previewJob?.cancel()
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
                            hasUnsavedChanges = false,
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
        val editor = _uiState.value.editor
        val base = editor.basePreviewBitmap ?: editor.previewBitmap ?: return
        _uiState.update {
            it.copy(
                screen = AppScreen.ANNOTATE,
                editor = it.editor.copy(
                    basePreviewBitmap = base,
                    draftAnnotateStrokes = it.editor.markups
                )
            )
        }
    }

    fun updateDraftAnnotateStrokes(strokes: List<MarkupStroke>) {
        _uiState.update {
            it.copy(editor = it.editor.copy(draftAnnotateStrokes = strokes))
        }
    }

    fun applyMarkupsFromAnnotate(strokes: List<MarkupStroke>) {
        val base = _uiState.value.editor.basePreviewBitmap ?: run {
            _uiState.update {
                it.copy(
                    screen = AppScreen.EDITOR,
                    editor = it.editor.copy(draftAnnotateStrokes = null)
                )
            }
            return
        }
        previewJob?.cancel()
        val changed = strokes != _uiState.value.editor.markups
        previewJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    screen = AppScreen.EDITOR,
                    editor = it.editor.copy(
                        markups = strokes,
                        draftAnnotateStrokes = null,
                        hasUnsavedChanges = it.editor.hasUnsavedChanges || changed,
                        isProcessing = true
                    )
                )
            }
            try {
                val rendered = withContext(Dispatchers.Default) {
                    if (strokes.isEmpty()) base else MarkupRenderer.renderMarkups(base, strokes)
                }
                ensureActive()
                _uiState.update {
                    it.copy(
                        editor = it.editor.copy(
                            previewBitmap = rendered,
                            isProcessing = false
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun exitAnnotateWithoutSave() {
        _uiState.update {
            it.copy(
                screen = AppScreen.EDITOR,
                editor = it.editor.copy(draftAnnotateStrokes = null)
            )
        }
    }

    fun updateEditorCorners(corners: DocumentCorners) {
        _uiState.update {
            it.copy(
                editor = it.editor.copy(
                    corners = corners,
                    hasUnsavedChanges = true
                )
            )
        }
    }

    fun resetCornersFullImage() {
        _uiState.update {
            it.copy(
                editor = it.editor.copy(
                    corners = DocumentCorners.FULL_IMAGE,
                    hasUnsavedChanges = true
                )
            )
        }
    }

    fun reDetectCorners() {
        val orig = _uiState.value.editor.originalBitmap ?: return
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            _uiState.update { it.copy(editor = it.editor.copy(isProcessing = true)) }
            try {
                val detected = withContext(Dispatchers.Default) {
                    DocumentProcessor.detectDocumentCorners(orig)
                }
                ensureActive()
                _uiState.update {
                    it.copy(
                        editor = it.editor.copy(
                            corners = detected,
                            hasUnsavedChanges = true,
                            isProcessing = false
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun goToCropStep() {
        _uiState.update {
            it.copy(
                editor = it.editor.copy(
                    step = EditorStep.CROP,
                    cornersBeforeCropEdit = it.editor.corners
                )
            )
        }
    }

    /**
     * 统一处理编辑页左上角返回按钮与系统返回手势：
     * 1. 若是从强化页点「调边」进入 CROP，按返回应撤销本次未确认的边角拖拽并回到强化预览；
     * 2. 若页面存在未保存修改（含新拍/新导入页），弹出放弃确认框，防止误触手势直接丢页或丢失手写批注；
     * 3. 若打开已有页且未做任何改动，直接无感返回详情页。
     */
    fun onEditorBackPressed() {
        val editor = _uiState.value.editor
        if (editor.step == EditorStep.CROP && editor.previewBitmap != null) {
            val restoredCorners = editor.cornersBeforeCropEdit ?: editor.corners
            _uiState.update {
                it.copy(
                    editor = it.editor.copy(
                        corners = restoredCorners,
                        cornersBeforeCropEdit = null,
                        step = EditorStep.ENHANCE
                    )
                )
            }
            return
        }

        if (editor.existingPageId == null || editor.hasUnsavedChanges) {
            _uiState.update {
                it.copy(editor = it.editor.copy(showDiscardConfirm = true))
            }
        } else {
            discardEditorAndBack()
        }
    }

    fun dismissDiscardConfirm() {
        _uiState.update {
            it.copy(editor = it.editor.copy(showDiscardConfirm = false))
        }
    }

    fun proceedToEnhanceStep() {
        _uiState.update {
            val cornersChanged = it.editor.cornersBeforeCropEdit != null &&
                it.editor.cornersBeforeCropEdit != it.editor.corners
            it.copy(
                editor = it.editor.copy(
                    step = EditorStep.ENHANCE,
                    cornersBeforeCropEdit = null,
                    hasUnsavedChanges = it.editor.hasUnsavedChanges || cornersChanged || it.editor.previewBitmap == null
                )
            )
        }
        refreshEditorPreview()
    }

    fun selectFilter(mode: FilterMode) {
        if (_uiState.value.editor.filterMode == mode) return
        _uiState.update {
            it.copy(
                editor = it.editor.copy(
                    filterMode = mode,
                    hasUnsavedChanges = true
                )
            )
        }
        refreshEditorPreview()
    }

    fun rotateEditorPreview() {
        _uiState.update {
            val next = (it.editor.rotationDegrees + 90) % 360
            it.copy(
                editor = it.editor.copy(
                    rotationDegrees = next,
                    markups = rotateMarkupsClockwise90(it.editor.markups),
                    hasUnsavedChanges = true
                )
            )
        }
        refreshEditorPreview()
    }

    private fun refreshEditorPreview() {
        previewJob?.cancel()
        val snapshot = _uiState.value.editor
        val orig = snapshot.originalBitmap ?: return
        val targetCorners = snapshot.corners
        val targetFilter = snapshot.filterMode
        val targetRotation = snapshot.rotationDegrees
        val targetMarkups = snapshot.markups

        previewJob = viewModelScope.launch {
            _uiState.update { it.copy(editor = it.editor.copy(isProcessing = true)) }
            try {
                val (base, finalPreview) = withContext(Dispatchers.Default) {
                    val cleanBase = DocumentProcessor.processPage(
                        source = orig,
                        corners = targetCorners,
                        filterMode = targetFilter,
                        rotationDegrees = targetRotation,
                        markups = emptyList()
                    )
                    val marked = if (targetMarkups.isEmpty()) {
                        cleanBase
                    } else {
                        MarkupRenderer.renderMarkups(cleanBase, targetMarkups)
                    }
                    cleanBase to marked
                }
                ensureActive()
                _uiState.update {
                    it.copy(
                        editor = it.editor.copy(
                            basePreviewBitmap = base,
                            previewBitmap = finalPreview,
                            isProcessing = false
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        editor = it.editor.copy(isProcessing = false),
                        errorMessage = "预览生成失败：${t.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    fun saveEditorPage(continueShooting: Boolean) {
        val editor = _uiState.value.editor
        if (editor.originalPath.isBlank()) return

        previewJob?.cancel()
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

                val now = System.currentTimeMillis()
                val savedPage = ScanPage(
                    id = pageId,
                    originalPath = editor.originalPath,
                    processedPath = procFile.absolutePath,
                    corners = editor.corners,
                    filterMode = editor.filterMode,
                    rotationDegrees = editor.rotationDegrees,
                    markups = editor.markups,
                    version = now
                )

                var persisted: List<ScanDocument>? = null
                _uiState.update { currentState ->
                    val (updatedDocs, targetDocId) = if (editor.existingPageId != null && currentState.activeDocumentId != null) {
                        val docs = currentState.documents.map { doc ->
                            if (doc.id == currentState.activeDocumentId) {
                                doc.copy(
                                    pages = doc.pages.map { if (it.id == pageId) savedPage else it },
                                    updatedAt = now
                                )
                            } else doc
                        }.sortedByDescending { it.updatedAt }
                        docs to currentState.activeDocumentId
                    } else {
                        appendPagesToDocumentOrNew(
                            documents = currentState.documents,
                            preferredDocumentId = currentState.activeDocumentId ?: reservedBurstDocumentId,
                            newPages = listOf(savedPage)
                        )
                    }
                    reservedBurstDocumentId = targetDocId
                    persisted = updatedDocs
                    currentState.copy(
                        documents = updatedDocs,
                        activeDocumentId = targetDocId,
                        screen = if (continueShooting) AppScreen.CAMERA else AppScreen.DETAIL,
                        editor = EditorState(),
                        isBusy = false,
                        busyMessage = ""
                    )
                }
                persisted?.let(::persistDocuments)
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
        previewJob?.cancel()
        val state = _uiState.value
        val editor = state.editor
        if (editor.existingPageId == null && editor.originalPath.isNotBlank()) {
            val orphanPath = editor.originalPath
            viewModelScope.launch(Dispatchers.IO) {
                File(orphanPath).delete()
            }
        }
        val goBackToCamera = editor.fromCamera
        val hasActive = state.activeDocument != null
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

    /**
     * 无损旋转：优先从保存的原始底图（originalPath）以新旋转角度完整重渲染，
     * 避免对已落盘 JPEG（processedPath）反复解码重编码导致的累代画质劣化。
     */
    fun rotatePageInActiveDocument(pageId: String) {
        val doc = _uiState.value.activeDocument ?: return
        val target = doc.pages.find { it.id == pageId } ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "正在旋转页面...") }
            try {
                val nextRotation = (target.rotationDegrees + 90) % 360
                val rotatedMarkups = rotateMarkupsClockwise90(target.markups)

                withContext(Dispatchers.Default) {
                    val origFile = File(target.originalPath)
                    val fullOrig = if (origFile.exists()) {
                        BitmapUtils.decodeSampledBitmap(origFile.absolutePath)
                    } else null

                    if (fullOrig != null) {
                        try {
                            val reprocessed = DocumentProcessor.processPage(
                                source = fullOrig,
                                corners = target.corners,
                                filterMode = target.filterMode,
                                rotationDegrees = nextRotation,
                                markups = rotatedMarkups
                            )
                            try {
                                BitmapUtils.saveJpeg(reprocessed, File(target.processedPath), 93)
                            } finally {
                                reprocessed.recycle()
                            }
                        } finally {
                            fullOrig.recycle()
                        }
                    } else {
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
                }

                val now = System.currentTimeMillis()
                var persisted: List<ScanDocument>? = null
                _uiState.update { state ->
                    val updatedDocs = state.documents.map { d ->
                        if (d.id == doc.id) {
                            d.copy(
                                updatedAt = now,
                                pages = d.pages.map { p ->
                                    if (p.id == pageId) {
                                        p.copy(
                                            rotationDegrees = nextRotation,
                                            markups = rotatedMarkups,
                                            version = now
                                        )
                                    } else p
                                }
                            )
                        } else d
                    }
                    persisted = updatedDocs
                    state.copy(documents = updatedDocs, isBusy = false, busyMessage = "")
                }
                persisted?.let(::persistDocuments)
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
        var persisted: List<ScanDocument>? = null
        _uiState.update { state ->
            val doc = state.activeDocument ?: return@update state
            val targetIndex = index + delta
            if (index !in doc.pages.indices || targetIndex !in doc.pages.indices) return@update state
            val mutable = doc.pages.toMutableList()
            val item = mutable.removeAt(index)
            mutable.add(targetIndex, item)
            val now = System.currentTimeMillis()
            val updatedDocs = state.documents.map { d ->
                if (d.id == doc.id) d.copy(pages = mutable, updatedAt = now) else d
            }
            persisted = updatedDocs
            state.copy(documents = updatedDocs)
        }
        persisted?.let(::persistDocuments)
    }

    fun deletePageInActiveDocument(pageId: String) {
        val doc = _uiState.value.activeDocument ?: return
        val target = doc.pages.find { it.id == pageId } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            File(target.originalPath).delete()
            File(target.processedPath).delete()
        }

        var persisted: List<ScanDocument>? = null
        _uiState.update { state ->
            val currentDoc = state.documents.find { it.id == doc.id } ?: return@update state
            val remainingPages = currentDoc.pages.filterNot { it.id == pageId }
            val updatedDocs = if (remainingPages.isEmpty()) {
                state.documents.filterNot { it.id == doc.id }
            } else {
                val now = System.currentTimeMillis()
                state.documents.map { d ->
                    if (d.id == doc.id) d.copy(pages = remainingPages, updatedAt = now) else d
                }
            }
            persisted = updatedDocs
            val lostActive = remainingPages.isEmpty() && state.activeDocumentId == doc.id
            state.copy(
                documents = updatedDocs,
                activeDocumentId = if (lostActive) null else state.activeDocumentId,
                screen = if (lostActive) AppScreen.PROJECTS else state.screen
            )
        }
        persisted?.let(::persistDocuments)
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
     * 极速连拍模式：推入单消费者 FIFO 队列按快门顺序后台切边去阴影，绝不乱序、绝不拆成重复项目。
     */
    fun onPhotoCapturedBatch(capturedFile: File, liveHint: LiveDetectionHint? = null) {
        val targetDocId = _uiState.value.activeDocumentId
            ?: reservedBurstDocumentId
            ?: UUID.randomUUID().toString().also { reservedBurstDocumentId = it }

        _uiState.update { it.copy(pendingBurstCount = it.pendingBurstCount + 1) }
        burstChannel.trySend(
            BurstCaptureTask(
                capturedFile = capturedFile,
                liveHint = liveHint,
                targetDocumentId = targetDocId
            )
        )
    }

    private suspend fun processSingleBurstTask(task: BurstCaptureTask) {
        try {
            val context = getApplication<Application>()
            val scansDir = BitmapUtils.getScansDir(context)
            val pageId = UUID.randomUUID().toString()
            val origFile = File(scansDir, "${pageId}_orig.jpg")
            val procFile = File(scansDir, "${pageId}_proc.jpg")

            val savedPage = withContext(Dispatchers.Default) {
                val normalized = BitmapUtils.normalizeImageFile(task.capturedFile, origFile)
                    ?: error("无法读取拍摄的图片")
                task.capturedFile.delete()
                val source = BitmapUtils.decodeSampledBitmap(normalized.absolutePath)
                    ?: run {
                        origFile.delete()
                        error("图片解码失败")
                    }
                try {
                    val corners = resolveCaptureCorners(source, task.liveHint) ?: DocumentCorners.DEFAULT_INSET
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
                } catch (t: Throwable) {
                    origFile.delete()
                    procFile.delete()
                    throw t
                } finally {
                    source.recycle()
                }
            }

            var persisted: List<ScanDocument>? = null
            _uiState.update { state ->
                val (updatedDocs, resolvedId) = appendPagesToDocumentOrNew(
                    documents = state.documents,
                    preferredDocumentId = task.targetDocumentId,
                    newPages = listOf(savedPage),
                    explicitNewDocumentId = task.targetDocumentId
                )
                persisted = updatedDocs
                val nextActiveId = if (state.activeDocumentId == null || state.activeDocumentId == resolvedId) {
                    resolvedId
                } else {
                    state.activeDocumentId
                }
                state.copy(
                    documents = updatedDocs,
                    activeDocumentId = nextActiveId,
                    pendingBurstCount = (state.pendingBurstCount - 1).coerceAtLeast(0)
                )
            }
            persisted?.let(::persistDocuments)
        } catch (t: Throwable) {
            task.capturedFile.delete()
            _uiState.update {
                it.copy(
                    pendingBurstCount = (it.pendingBurstCount - 1).coerceAtLeast(0),
                    errorMessage = "连拍页处理失败：${t.message ?: "请重试"}"
                )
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

                var persisted: List<ScanDocument>? = null
                _uiState.update { state ->
                    val now = System.currentTimeMillis()
                    val updatedDocs = state.documents.map { d ->
                        if (d.id == doc.id) {
                            d.copy(pages = updatedPages, updatedAt = now)
                        } else d
                    }
                    persisted = updatedDocs
                    state.copy(
                        documents = updatedDocs,
                        isBusy = false,
                        busyMessage = ""
                    )
                }
                persisted?.let(::persistDocuments)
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

    /**
     * 联动取景框已锁定的金框与实拍高清重检结果：
     * - 实拍图无预览流 EMA 延迟且分辨率更高，只要高清重检成功且面积未异常坍缩，始终优先采用高清重检精修角点；
     * - 仅当高清重检未检出（如闪光灯瞬态反光）或异常塌缩为局部小碎片时，才用同比例取景金框平滑兜底。
     */
    private fun resolveCaptureCorners(
        source: Bitmap,
        liveHint: LiveDetectionHint?
    ): DocumentCorners? {
        val fullDetected = DocumentProcessor.detectDocumentCornersOrNull(source, fastMode = false)
        if (liveHint == null) return fullDetected

        val sourceAspect = source.width.toFloat() / source.height.toFloat().coerceAtLeast(1f)
        val hintAspect = liveHint.frameAspectRatio
        if (hintAspect <= 0f || abs(sourceAspect - hintAspect) / hintAspect > 0.05f) {
            return fullDetected
        }

        if (fullDetected == null) return liveHint.corners
        val hintArea = normalizedQuadArea(liveHint.corners)
        val fullArea = normalizedQuadArea(fullDetected)
        val la = liveHint.corners.toList()
        val lb = fullDetected.toList()
        var avgDiff = 0f
        for (i in 0 until 4) {
            avgDiff += hypot(la[i].x - lb[i].x, la[i].y - lb[i].y)
        }
        avgDiff /= 4f
        return if (hintArea > 0.08f && fullArea < hintArea * 0.52f && avgDiff > 0.14f) {
            liveHint.corners
        } else {
            fullDetected
        }
    }

    private fun normalizedQuadArea(corners: DocumentCorners): Float {
        val pts = corners.toList()
        var sum = 0f
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            sum += a.x * b.y - b.x * a.y
        }
        return abs(sum) * 0.5f
    }

    override fun onCleared() {
        super.onCleared()
        previewJob?.cancel()
        idCardComposeJob?.cancel()
        persistChannel.close()
        burstChannel.close()
    }

    companion object {
        internal fun rotateMarkupsClockwise90(markups: List<MarkupStroke>): List<MarkupStroke> {
            if (markups.isEmpty()) return markups
            return markups.map { stroke ->
                stroke.copy(
                    points = stroke.points.map { p ->
                        NormalizedPoint(
                            x = (1f - p.y).coerceIn(0f, 1f),
                            y = p.x.coerceIn(0f, 1f)
                        )
                    }
                )
            }
        }

        internal fun defaultIdCardCorners(width: Int, height: Int): DocumentCorners {
            val boxW = 0.84f
            val aspect = width.toFloat() / height.toFloat().coerceAtLeast(1f)
            val boxH = (boxW * aspect / 1.585f).coerceIn(0.25f, 0.82f)
            val left = (1f - boxW) / 2f
            val top = (1f - boxH) / 2f
            return DocumentCorners(
                topLeft = NormalizedPoint(left, top),
                topRight = NormalizedPoint(left + boxW, top),
                bottomRight = NormalizedPoint(left + boxW, top + boxH),
                bottomLeft = NormalizedPoint(left, top + boxH)
            )
        }

        internal fun appendPagesToDocumentOrNew(
            documents: List<ScanDocument>,
            preferredDocumentId: String?,
            newPages: List<ScanPage>,
            explicitNewDocumentId: String? = null,
            nowMs: Long = System.currentTimeMillis()
        ): Pair<List<ScanDocument>, String> {
            val existingDoc = preferredDocumentId?.let { targetId ->
                documents.find { it.id == targetId }
            }
            return if (existingDoc != null) {
                val updated = documents.map { doc ->
                    if (doc.id == existingDoc.id) {
                        doc.copy(pages = doc.pages + newPages, updatedAt = nowMs)
                    } else doc
                }.sortedByDescending { it.updatedAt }
                updated to existingDoc.id
            } else {
                val newId = explicitNewDocumentId ?: UUID.randomUUID().toString()
                val title = "扫描文档_${SimpleDateFormat("MMdd_HHmm", Locale.getDefault()).format(Date(nowMs))}"
                val newDoc = ScanDocument(
                    id = newId,
                    title = title,
                    createdAt = nowMs,
                    updatedAt = nowMs,
                    pages = newPages
                )
                (listOf(newDoc) + documents) to newDoc.id
            }
        }
    }
}
