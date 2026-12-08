package com.officescan.app

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.officescan.app.ui.screens.AnnotateScreen
import com.officescan.app.ui.screens.CameraScreen
import com.officescan.app.ui.screens.DocumentDetailScreen
import com.officescan.app.ui.screens.DocumentsScreen
import com.officescan.app.ui.screens.EditorScreen
import com.officescan.app.ui.screens.IdCardScreen
import com.officescan.app.ui.theme.OfficeScannerTheme
import com.officescan.app.ui.theme.PrimaryBlue
import com.officescan.app.viewmodel.AppScreen
import com.officescan.app.viewmodel.EditorStep
import com.officescan.app.viewmodel.ScanViewModel
import org.opencv.android.OpenCVLoader

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!OpenCVLoader.initLocal()) {
            Toast.makeText(this, "图像处理引擎初始化失败", Toast.LENGTH_LONG).show()
        }

        enableEdgeToEdge()

        setContent {
            OfficeScannerTheme {
                OfficeScannerApp()
            }
        }
    }
}

@Composable
private fun OfficeScannerApp(viewModel: ScanViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsState()
    var pendingGalleryNewProject by remember { mutableStateOf(false) }

    val galleryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 30)
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.onGalleryImagesSelected(uris, createNewProject = pendingGalleryNewProject)
        }
    }

    val launchGallery: (Boolean) -> Unit = { asNewProject ->
        pendingGalleryNewProject = asNewProject
        galleryPicker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }

    BackHandler(enabled = state.screen != AppScreen.PROJECTS) {
        when (state.screen) {
            AppScreen.DETAIL -> viewModel.goToProjectsList()
            AppScreen.CAMERA -> viewModel.exitCamera()
            AppScreen.ID_CARD -> viewModel.goToProjectsList()
            AppScreen.ANNOTATE -> viewModel.exitAnnotateWithoutSave()
            AppScreen.EDITOR -> {
                if (state.editor.step == EditorStep.CROP && state.editor.previewBitmap != null) {
                    viewModel.proceedToEnhanceStep()
                } else {
                    viewModel.discardEditorAndBack()
                }
            }
            AppScreen.PROJECTS -> Unit
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        when (state.screen) {
            AppScreen.PROJECTS -> DocumentsScreen(
                documents = state.documents,
                onNewCameraProject = viewModel::startNewCameraProject,
                onNewGalleryProject = { launchGallery(true) },
                onOpenIdCardStitcher = viewModel::openIdCardStitcher,
                onOpenDocument = viewModel::openDocument,
                onRenameDocument = viewModel::renameDocument,
                onDeleteDocument = viewModel::deleteDocument
            )

            AppScreen.DETAIL -> {
                val activeDoc = state.activeDocument
                if (activeDoc != null) {
                    DocumentDetailScreen(
                        document = activeDoc,
                        defaultWatermarkDate = viewModel.defaultTodayDateText(),
                        exportResult = state.exportResult,
                        imageExportResult = state.imageExportResult,
                        onBackToProjects = viewModel::goToProjectsList,
                        onRenameDocument = { newTitle -> viewModel.renameDocument(activeDoc.id, newTitle) },
                        onAddByCamera = viewModel::openCameraForActiveProject,
                        onAddByGallery = { launchGallery(false) },
                        onEditPage = viewModel::editExistingPage,
                        onRotatePage = viewModel::rotatePageInActiveDocument,
                        onMovePage = viewModel::movePageInActiveDocument,
                        onDeletePage = viewModel::deletePageInActiveDocument,
                        onApplyFilterToAll = viewModel::applyFilterToAllPagesInActiveDocument,
                        onExport = viewModel::exportActiveDocument,
                        onDismissExportResult = viewModel::dismissExportResult
                    )
                } else {
                    DocumentsScreen(
                        documents = state.documents,
                        onNewCameraProject = viewModel::startNewCameraProject,
                        onNewGalleryProject = { launchGallery(true) },
                        onOpenIdCardStitcher = viewModel::openIdCardStitcher,
                        onOpenDocument = viewModel::openDocument,
                        onRenameDocument = viewModel::renameDocument,
                        onDeleteDocument = viewModel::deleteDocument
                    )
                }
            }

            AppScreen.CAMERA -> CameraScreen(
                scannedCount = state.activeDocument?.pages?.size ?: 0,
                onBack = viewModel::exitCamera,
                onPickFromGallery = { launchGallery(false) },
                onPhotoCaptured = viewModel::onPhotoCaptured,
                onPhotoCapturedBatch = viewModel::onPhotoCapturedBatch,
                onError = viewModel::reportError
            )

            AppScreen.EDITOR -> EditorScreen(
                editor = state.editor,
                onUpdateCorners = viewModel::updateEditorCorners,
                onAutoDetectCorners = viewModel::reDetectCorners,
                onFullImageCorners = viewModel::resetCornersFullImage,
                onProceedToEnhance = viewModel::proceedToEnhanceStep,
                onBackToCrop = viewModel::goToCropStep,
                onSelectFilter = viewModel::selectFilter,
                onRotate = viewModel::rotateEditorPreview,
                onOpenAnnotate = viewModel::openAnnotateFromEditor,
                onSave = viewModel::saveEditorPage,
                onCancel = viewModel::discardEditorAndBack
            )

            AppScreen.ANNOTATE -> {
                val baseBmp = state.editor.basePreviewBitmap ?: state.editor.previewBitmap
                if (baseBmp != null && !baseBmp.isRecycled) {
                    AnnotateScreen(
                        baseBitmap = baseBmp,
                        initialMarkups = state.editor.markups,
                        onConfirm = viewModel::applyMarkupsFromAnnotate,
                        onCancel = viewModel::exitAnnotateWithoutSave
                    )
                } else {
                    LaunchedEffect(Unit) { viewModel.exitAnnotateWithoutSave() }
                }
            }

            AppScreen.ID_CARD -> IdCardScreen(
                onBack = viewModel::goToProjectsList,
                onConfirmA4 = viewModel::saveIdCardA4Document,
                onError = viewModel::reportError
            )
        }

        if (state.isBusy) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
            ) {
                Surface(
                    color = Color.White,
                    shape = RoundedCornerShape(16.dp),
                    shadowElevation = 6.dp
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(horizontal = 28.dp, vertical = 22.dp)
                    ) {
                        CircularProgressIndicator(
                            color = PrimaryBlue,
                            strokeWidth = 3.dp,
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = state.busyMessage.ifBlank { "处理中..." },
                            fontSize = 14.sp,
                            color = Color(0xFF1D2129)
                        )
                    }
                }
            }
        }

        val err = state.errorMessage
        if (err != null) {
            AlertDialog(
                onDismissRequest = viewModel::clearError,
                title = { Text("提示") },
                text = { Text(err) },
                confirmButton = {
                    TextButton(onClick = viewModel::clearError) {
                        Text("知道了")
                    }
                }
            )
        }
    }
}
