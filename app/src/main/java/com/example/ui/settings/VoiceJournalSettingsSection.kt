package com.example.ui.settings

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.engine.voicejournal.EngineReadinessStatus
import com.example.engine.voicejournal.InstalledModelInfo
import com.example.engine.voicejournal.VoiceJournalEngineType
import com.example.engine.voicejournal.queue.PendingJobStatus
import com.example.engine.voicejournal.queue.PendingTranscriptionJob
import com.example.engine.voicejournal.tinyasr.ComponentDownloadState
import com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent
import com.example.engine.voicejournal.tinyasr.TinyAsrAssetStatus
import kotlinx.coroutines.launch

@Composable
fun VoiceJournalSettingsSection(
    selectedEngine: VoiceJournalEngineType,
    readinessMap: Map<VoiceJournalEngineType, EngineReadinessStatus>,
    hasGeminiKey: Boolean,
    geminiModelId: String,
    silenceTrimEnabled: Boolean,
    minSilenceMs: Int,
    keepPaddingMs: Int,
    rmsThreshold: Float,
    deleteAudioAfterSuccess: Boolean,
    autoRetryOffline: Boolean,
    pendingJobs: List<PendingTranscriptionJob>,
    sherpaModelInfo: InstalledModelInfo?,
    tinyAsrAssetStatus: TinyAsrAssetStatus?,
    tinyAsrDownloadStates: Map<TinyAsrAssetComponent, ComponentDownloadState>,
    tinyAsrBeamSize: Int,
    tinyAsrPunctuation: Boolean,
    tinyAsrAutoParagraph: Boolean,
    tinyAsrUseInternalVad: Boolean,
    tinyAsrThreads: Int,
    modelImportProgress: Map<VoiceJournalEngineType, Pair<Float, String>>,
    onSelectEngine: (VoiceJournalEngineType) -> Unit,
    onSaveGeminiKey: (String) -> Unit,
    onClearGeminiKey: () -> Unit,
    onGeminiModelIdChange: (String) -> Unit,
    onTestGeminiConnection: (String, (Result<String>) -> Unit) -> Unit,
    onSilenceTrimEnabledChange: (Boolean) -> Unit,
    onMinSilenceMsChange: (Int) -> Unit,
    onKeepPaddingMsChange: (Int) -> Unit,
    onRmsThresholdChange: (Float) -> Unit,
    onDeleteAudioAfterSuccessChange: (Boolean) -> Unit,
    onAutoRetryOfflineChange: (Boolean) -> Unit,
    onImportModelZip: (VoiceJournalEngineType, Uri) -> Unit,
    onImportModelTree: (VoiceJournalEngineType, Uri) -> Unit,
    onDeleteModel: (VoiceJournalEngineType) -> Unit,
    onDownloadTinyAsrComponent: (TinyAsrAssetComponent) -> Unit,
    onCancelTinyAsrDownload: (TinyAsrAssetComponent) -> Unit,
    onImportTinyAsrComponent: (TinyAsrAssetComponent, Uri) -> Unit,
    onDeleteTinyAsrComponent: (TinyAsrAssetComponent) -> Unit,
    onDeleteAllTinyAsrModels: () -> Unit,
    onTinyAsrBeamSizeChange: (Int) -> Unit,
    onTinyAsrPunctuationChange: (Boolean) -> Unit,
    onTinyAsrAutoParagraphChange: (Boolean) -> Unit,
    onTinyAsrUseInternalVadChange: (Boolean) -> Unit,
    onTinyAsrThreadsChange: (Int) -> Unit,
    onRetryAllPendingJobs: () -> Unit,
    onClearFailedJobs: () -> Unit,
    onRefreshModels: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        onRefreshModels()
    }

    var apiKeyDraft by rememberSaveable { mutableStateOf("") }
    var showApiKey by rememberSaveable { mutableStateOf(false) }
    var modelIdDraft by rememberSaveable { mutableStateOf(geminiModelId) }
    var isModelDirty by rememberSaveable { mutableStateOf(false) }
    var isTestingGemini by remember { mutableStateOf(false) }
    var testResultText by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    LaunchedEffect(geminiModelId) {
        if (!isModelDirty) {
            modelIdDraft = geminiModelId
        }
    }

    var modelToDelete by remember { mutableStateOf<VoiceJournalEngineType?>(null) }

    // SAF Pickers for Zipformer BN
    val sherpaZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onImportModelZip(VoiceJournalEngineType.SHERPA_ZIPFORMER_BN, uri)
        }
    }
    val sherpaTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            onImportModelTree(VoiceJournalEngineType.SHERPA_ZIPFORMER_BN, uri)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Default Engine Selector
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Default Voice Journal Engine",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VoiceJournalEngineType.entries.forEach { engineType ->
                        val icon = when (engineType) {
                            VoiceJournalEngineType.SHERPA_ZIPFORMER_BN -> Icons.Default.Bolt
                            VoiceJournalEngineType.TINY_ASR_BN -> Icons.Default.GraphicEq
                            VoiceJournalEngineType.GEMINI_API -> Icons.Default.Cloud
                        }
                        FilterChip(
                            selected = selectedEngine == engineType,
                            onClick = { onSelectEngine(engineType) },
                            label = { Text(engineType.displayName) },
                            leadingIcon = {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            modifier = Modifier.testTag("vj_default_engine_${engineType.name.lowercase()}")
                        )
                    }
                }
            }
        }

        // 2. Gemini API Card
        val geminiStatus = readinessMap[VoiceJournalEngineType.GEMINI_API]
            ?: if (hasGeminiKey) EngineReadinessStatus.Ready else EngineReadinessStatus.MissingApiKey

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("vj_gemini_card")
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Gemini API (Cloud • Mixed BN/EN)",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    ReadinessDotBadge(status = geminiStatus)
                }

                OutlinedTextField(
                    value = apiKeyDraft,
                    onValueChange = {
                        apiKeyDraft = it
                        testResultText = null
                    },
                    label = { Text("Gemini API Key") },
                    placeholder = {
                        Text(if (hasGeminiKey) "•••••••• (saved securely)" else "Paste AIza… key")
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showApiKey = !showApiKey }) {
                            Icon(
                                imageVector = if (showApiKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (showApiKey) "Hide API key" else "Show API key"
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("vj_gemini_key_input")
                )

                OutlinedTextField(
                    value = modelIdDraft,
                    onValueChange = {
                        modelIdDraft = it
                        isModelDirty = true
                        testResultText = null
                    },
                    label = { Text("Model ID") },
                    placeholder = { Text("gemini-2.5-flash") },
                    supportingText = if (isModelDirty) {
                        { Text("Unsaved change — press Done or tap Save") }
                    } else null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            val trimmedModel = modelIdDraft.trim().ifEmpty { "gemini-2.5-flash" }
                            modelIdDraft = trimmedModel
                            isModelDirty = false
                            onGeminiModelIdChange(trimmedModel)
                            keyboardController?.hide()
                            focusManager.clearFocus()
                            testResultText = true to "Model ID saved."
                        }
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("vj_gemini_model_input")
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (apiKeyDraft.isNotBlank()) {
                                onSaveGeminiKey(apiKeyDraft.trim())
                                apiKeyDraft = ""
                            }
                            val trimmedModel = modelIdDraft.trim().ifEmpty { "gemini-2.5-flash" }
                            modelIdDraft = trimmedModel
                            isModelDirty = false
                            onGeminiModelIdChange(trimmedModel)
                            keyboardController?.hide()
                            focusManager.clearFocus()
                            testResultText = true to "Saved securely in Android Keystore."
                        },
                        enabled = apiKeyDraft.isNotBlank() || isModelDirty || modelIdDraft.trim() != geminiModelId,
                        modifier = Modifier.testTag("vj_gemini_save_button")
                    ) {
                        Text("Save")
                    }

                    OutlinedButton(
                        onClick = {
                            onClearGeminiKey()
                            apiKeyDraft = ""
                            testResultText = null
                        },
                        enabled = hasGeminiKey,
                        modifier = Modifier.testTag("vj_gemini_clear_button")
                    ) {
                        Text("Clear Key")
                    }

                    OutlinedButton(
                        onClick = {
                            val trimmedModel = modelIdDraft.trim().ifEmpty { "gemini-2.5-flash" }
                            modelIdDraft = trimmedModel
                            isModelDirty = false
                            onGeminiModelIdChange(trimmedModel)
                            if (apiKeyDraft.isNotBlank()) {
                                onSaveGeminiKey(apiKeyDraft.trim())
                                apiKeyDraft = ""
                            }
                            isTestingGemini = true
                            testResultText = null
                            onTestGeminiConnection(trimmedModel) { res ->
                                scope.launch {
                                    isTestingGemini = false
                                    testResultText = res.fold(
                                        onSuccess = { msg -> true to msg },
                                        onFailure = { err -> false to (err.message ?: "Connection failed") }
                                    )
                                }
                            }
                        },
                        enabled = !isTestingGemini && (hasGeminiKey || apiKeyDraft.isNotBlank()),
                        modifier = Modifier.testTag("vj_gemini_test_button")
                    ) {
                        if (isTestingGemini) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text("Test Connection")
                    }
                }

                testResultText?.let { (ok, msg) ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ok) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error
                    )
                }

                Text(
                    text = "Audio is uploaded to Google Gemini only when Gemini API is selected.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 3. Offline Engine: Sherpa-ONNX Zipformer BN
        OfflineModelCard(
            title = "Sherpa-ONNX Zipformer BN",
            subtitle = "Offline • Fast Bengali streaming transducer model",
            status = readinessMap[VoiceJournalEngineType.SHERPA_ZIPFORMER_BN]
                ?: EngineReadinessStatus.MissingModel("Not installed"),
            modelInfo = sherpaModelInfo,
            importProgress = modelImportProgress[VoiceJournalEngineType.SHERPA_ZIPFORMER_BN],
            context = context,
            testTagPrefix = "vj_sherpa",
            onImportZip = {
                sherpaZipLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
            },
            onImportFolder = { sherpaTreeLauncher.launch(null) },
            onDeleteClick = { modelToDelete = VoiceJournalEngineType.SHERPA_ZIPFORMER_BN }
        )

        // 4. Offline Engine: Telegram TinyASR BN (Dedicated multi-component card)
        TinyAsrSettingsCard(
            status = readinessMap[VoiceJournalEngineType.TINY_ASR_BN]
                ?: EngineReadinessStatus.MissingRuntime("TinyASR native runtime is not bundled yet."),
            assetStatus = tinyAsrAssetStatus,
            downloadStates = tinyAsrDownloadStates,
            folderImportProgress = modelImportProgress[VoiceJournalEngineType.TINY_ASR_BN],
            beamSize = tinyAsrBeamSize,
            punctuationEnabled = tinyAsrPunctuation,
            autoParagraphEnabled = tinyAsrAutoParagraph,
            useInternalVad = tinyAsrUseInternalVad,
            threads = tinyAsrThreads,
            context = context,
            onDownloadComponent = onDownloadTinyAsrComponent,
            onCancelDownload = onCancelTinyAsrDownload,
            onImportComponentUri = onImportTinyAsrComponent,
            onImportFolder = { uri -> onImportModelTree(VoiceJournalEngineType.TINY_ASR_BN, uri) },
            onDeleteComponent = onDeleteTinyAsrComponent,
            onDeleteAll = onDeleteAllTinyAsrModels,
            onBeamSizeChange = onTinyAsrBeamSizeChange,
            onPunctuationChange = onTinyAsrPunctuationChange,
            onAutoParagraphChange = onTinyAsrAutoParagraphChange,
            onUseInternalVadChange = onTinyAsrUseInternalVadChange,
            onThreadsChange = onTinyAsrThreadsChange
        )

        // 5. Audio Cleanup & Offline Retry Controls (Silence Trimmer removed from UI & disabled globally)
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Audio & Offline Retry",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )

                Text(
                    text = "Silence trimming is disabled globally to preserve every word. TinyASR uses its built-in VAD automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                ToggleRow(
                    title = "Delete audio after saving transcript",
                    subtitle = "Frees cache space once text is safely persisted",
                    checked = deleteAudioAfterSuccess,
                    onCheckedChange = onDeleteAudioAfterSuccessChange
                )

                ToggleRow(
                    title = "Auto-retry Gemini when offline",
                    subtitle = "Queues recordings and retries when network returns",
                    checked = autoRetryOffline,
                    onCheckedChange = onAutoRetryOfflineChange
                )
            }
        }

        // 6. Pending Offline Queue Card
        val pendingCount = pendingJobs.count {
            it.status == PendingJobStatus.PENDING || it.status == PendingJobStatus.PROCESSING
        }
        val failedCount = pendingJobs.count { it.status == PendingJobStatus.FAILED_PERMANENT }
        val lastQueueError = pendingJobs.firstOrNull { !it.lastError.isNullOrBlank() }?.lastError

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("vj_queue_card")
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Pending Offline Queue",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "$pendingCount pending • $failedCount failed",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                lastQueueError?.let { err ->
                    Text(
                        text = "Last error: $err",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onRetryAllPendingJobs,
                        enabled = pendingJobs.isNotEmpty(),
                        modifier = Modifier.testTag("vj_queue_retry_all")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Retry All Now")
                    }
                    OutlinedButton(
                        onClick = onClearFailedJobs,
                        enabled = failedCount > 0,
                        modifier = Modifier.testTag("vj_queue_clear_failed")
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Clear Failed")
                    }
                }
            }
        }
    }

    modelToDelete?.let { engineType ->
        AlertDialog(
            onDismissRequest = { modelToDelete = null },
            title = { Text("Delete ${engineType.displayName} Model?") },
            text = {
                Text("This will remove the downloaded offline model files from KothaPad storage. You can re-import them anytime.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteModel(engineType)
                        modelToDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { modelToDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun OfflineModelCard(
    title: String,
    subtitle: String,
    status: EngineReadinessStatus,
    modelInfo: InstalledModelInfo?,
    importProgress: Pair<Float, String>?,
    context: Context,
    testTagPrefix: String,
    onImportZip: () -> Unit,
    onImportFolder: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val sizeText = remember(modelInfo?.totalSizeBytes) {
        val bytes = modelInfo?.totalSizeBytes ?: 0L
        if (bytes > 0L) Formatter.formatShortFileSize(context, bytes) else "0 B"
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("${testTagPrefix}_card")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                ReadinessDotBadge(status = status)
            }

            if (modelInfo != null) {
                val installedSuffix = if (status is EngineReadinessStatus.MissingRuntime && modelInfo.isValid) {
                    " (ready once runtime is added)"
                } else {
                    ""
                }
                Text(
                    text = "Installed: $sizeText • ${modelInfo.filesSummary.ifBlank { "No files detected" }}$installedSuffix",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (status !is EngineReadinessStatus.MissingRuntime) {
                    modelInfo.validationError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            if (status is EngineReadinessStatus.MissingRuntime) {
                Text(
                    text = status.reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (importProgress != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        progress = { importProgress.first.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = importProgress.second,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onImportZip,
                    enabled = importProgress == null,
                    modifier = Modifier.testTag("${testTagPrefix}_import_zip")
                ) {
                    Text("Import ZIP")
                }
                OutlinedButton(
                    onClick = onImportFolder,
                    enabled = importProgress == null,
                    modifier = Modifier.testTag("${testTagPrefix}_import_folder")
                ) {
                    Icon(
                        imageVector = Icons.Default.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Import Folder")
                }
                if ((modelInfo?.totalSizeBytes ?: 0L) > 0L) {
                    OutlinedButton(
                        onClick = onDeleteClick,
                        enabled = importProgress == null,
                        modifier = Modifier.testTag("${testTagPrefix}_delete_model")
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadinessDotBadge(status: EngineReadinessStatus) {
    val (label, color) = when (status) {
        is EngineReadinessStatus.Ready -> "Ready" to Color(0xFF2E7D32)
        is EngineReadinessStatus.LowMemoryWarning -> "Low Memory" to Color(0xFFF9A825)
        is EngineReadinessStatus.MissingApiKey -> "No Key" to Color(0xFFD32F2F)
        is EngineReadinessStatus.MissingModel -> "Model Missing" to Color(0xFFF57C00)
        is EngineReadinessStatus.MissingRuntime -> "No Runtime" to Color(0xFFD32F2F)
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = color.copy(alpha = 0.14f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(color)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = color
            )
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}
