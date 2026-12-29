package com.example.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.engine.voicejournal.EngineReadinessStatus
import com.example.engine.voicejournal.tinyasr.ComponentDownloadState
import com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent
import com.example.engine.voicejournal.tinyasr.TinyAsrAssetStatus
import kotlin.math.roundToInt

private const val TINYASR_HF_URL = "https://huggingface.co/TelegramMessenger/TinyASR"
private const val TINYASR_GITHUB_URL = "https://github.com/dkaraush/tinyasr"

@Composable
fun TinyAsrSettingsCard(
    status: EngineReadinessStatus,
    assetStatus: TinyAsrAssetStatus?,
    downloadStates: Map<TinyAsrAssetComponent, ComponentDownloadState>,
    folderImportProgress: Pair<Float, String>?,
    beamSize: Int,
    punctuationEnabled: Boolean,
    autoParagraphEnabled: Boolean,
    useInternalVad: Boolean,
    threads: Int,
    context: Context,
    onDownloadComponent: (TinyAsrAssetComponent) -> Unit,
    onCancelDownload: (TinyAsrAssetComponent) -> Unit,
    onImportComponentUri: (TinyAsrAssetComponent, Uri) -> Unit,
    onImportFolder: (Uri) -> Unit,
    onDeleteComponent: (TinyAsrAssetComponent) -> Unit,
    onDeleteAll: () -> Unit,
    onBeamSizeChange: (Int) -> Unit,
    onPunctuationChange: (Boolean) -> Unit,
    onAutoParagraphChange: (Boolean) -> Unit,
    onUseInternalVadChange: (Boolean) -> Unit,
    onThreadsChange: (Int) -> Unit
) {
    var pendingComponentImport by remember { mutableStateOf<TinyAsrAssetComponent?>(null) }
    var componentToDelete by remember { mutableStateOf<TinyAsrAssetComponent?>(null) }
    var confirmDeleteAll by remember { mutableStateOf(false) }
    var showManualGuide by rememberSaveable { mutableStateOf(false) }

    val componentFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val comp = pendingComponentImport
        pendingComponentImport = null
        if (uri != null && comp != null) {
            onImportComponentUri(comp, uri)
        }
    }

    val folderTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            onImportFolder(uri)
        }
    }

    val totalBytes = assetStatus?.totalBytes ?: 0L
    val totalSizeText = remember(totalBytes) {
        if (totalBytes > 0L) Formatter.formatShortFileSize(context, totalBytes) else "0 B"
    }
    val anyDownloadActive = downloadStates.values.any {
        it is ComponentDownloadState.Connecting ||
            it is ComponentDownloadState.Downloading ||
            it is ComponentDownloadState.Verifying
    }
    val isBusy = anyDownloadActive || folderImportProgress != null

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("vj_tinyasr_card")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header + unified status badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "TinyASR BN (Offline • Accurate)",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Bengali INT4 • Auto-Punctuation & Paragraphs",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TinyAsrReadinessBadge(status = status)
            }

            // Missing runtime setup note (1 concise sentence)
            if (status is EngineReadinessStatus.MissingRuntime) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Runtime missing: run native/tinyasr/build_android_arm64.sh locally to build libtinyasr-jni.so into app/src/main/jniLibs/arm64-v8a/ and rebuild.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }

            // Combined storage usage
            val readySuffix = if (status is EngineReadinessStatus.MissingRuntime &&
                assetStatus?.areRequiredModelsPresent == true
            ) {
                " • Models ready once runtime is added"
            } else {
                ""
            }
            Text(
                text = "Storage used: $totalSizeText$readySuffix",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Folder import progress bar
            if (folderImportProgress != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        progress = { folderImportProgress.first.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = folderImportProgress.second,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Per-component independent sub-cards
            TinyAsrAssetComponent.entries.forEach { component ->
                val isInstalled = when (component) {
                    TinyAsrAssetComponent.BENGALI_MODEL -> assetStatus?.isBengaliModelPresent == true
                    TinyAsrAssetComponent.SILERO_VAD -> assetStatus?.isVadPresent == true
                    TinyAsrAssetComponent.TINY_PAR -> assetStatus?.isTinyParPresent == true
                }
                val installedBytes = when (component) {
                    TinyAsrAssetComponent.BENGALI_MODEL -> assetStatus?.bengaliModelBytes ?: 0L
                    TinyAsrAssetComponent.SILERO_VAD -> assetStatus?.vadBytes ?: 0L
                    TinyAsrAssetComponent.TINY_PAR -> assetStatus?.tinyParBytes ?: 0L
                }
                val dlState = downloadStates[component] ?: ComponentDownloadState.Idle

                TinyAsrComponentSubCard(
                    component = component,
                    isInstalled = isInstalled,
                    installedBytes = installedBytes,
                    downloadState = dlState,
                    context = context,
                    onDownloadClick = { onDownloadComponent(component) },
                    onCancelClick = { onCancelDownload(component) },
                    onImportClick = {
                        pendingComponentImport = component
                        componentFileLauncher.launch(arrayOf("*/*"))
                    },
                    onDeleteClick = { componentToDelete = component }
                )
            }

            // Folder import + Delete All row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { folderTreeLauncher.launch(null) },
                    enabled = !isBusy,
                    modifier = Modifier.testTag("vj_tinyasr_import_folder")
                ) {
                    Icon(
                        imageVector = Icons.Default.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Import Folder")
                }

                if (totalBytes > 0L) {
                    OutlinedButton(
                        onClick = { confirmDeleteAll = true },
                        enabled = !isBusy,
                        modifier = Modifier.testTag("vj_tinyasr_delete_all")
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Delete All", color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            // Collapsible "How to download manually" guide
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { showManualGuide = !showManualGuide }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("vj_tinyasr_manual_guide_toggle"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "How to download manually",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary
                        )
                        Icon(
                            imageVector = if (showManualGuide) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (showManualGuide) "Collapse manual guide" else "Expand manual guide",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }

                    AnimatedVisibility(visible = showManualGuide) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "1. Open the Telegram TinyASR model repository on Hugging Face.\n" +
                                    "2. Download models/bn.tzf.gz (required, ~34.2 MiB) and models/silero_vad.onnx.gz (required, ~1.9 MiB).\n" +
                                    "3. Optionally download models/tinypar.tpar.gz (~715 KB) for automatic paragraph splitting.\n" +
                                    "4. Tap Import File / ZIP on each row above (or put all files in one folder and tap Import Folder). Gzipped (.gz) files unpack automatically.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            ManualLinkRow(
                                label = "Hugging Face Models",
                                url = TINYASR_HF_URL,
                                context = context,
                                testTagPrefix = "vj_tinyasr_hf_link"
                            )

                            ManualLinkRow(
                                label = "GitHub (dkaraush/tinyasr)",
                                url = TINYASR_GITHUB_URL,
                                context = context,
                                testTagPrefix = "vj_tinyasr_gh_link"
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            // Decoding & Accuracy Options
            Text(
                text = "Decoding & Accuracy Options",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )

            TinyAsrToggleRow(
                title = "Automatic punctuation",
                subtitle = "Preserves built-in Bengali (। , ? !) punctuation decoding",
                checked = punctuationEnabled,
                onCheckedChange = onPunctuationChange,
                testTag = "vj_tinyasr_punctuation_switch"
            )

            val tinyParInstalled = assetStatus?.isTinyParPresent == true
            TinyAsrToggleRow(
                title = "Auto paragraph splitting (tinypar)",
                subtitle = if (tinyParInstalled) {
                    "Inserts natural paragraph breaks in long recordings"
                } else {
                    "Download optional tinypar.tpar (~715 KB) above to enable"
                },
                checked = autoParagraphEnabled,
                onCheckedChange = onAutoParagraphChange,
                testTag = "vj_tinyasr_autoparagraph_switch"
            )

            TinyAsrToggleRow(
                title = "Use built-in Silero VAD",
                subtitle = "Automatically detects speech segments without clipping words",
                checked = useInternalVad,
                onCheckedChange = onUseInternalVadChange,
                testTag = "vj_tinyasr_vad_switch"
            )

            // Beam size slider (1..8, default 4)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Second-pass beam size",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (beamSize == 4) "4 (Recommended)" else "$beamSize",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = beamSize.coerceIn(1, 8).toFloat(),
                    onValueChange = { onBeamSizeChange(it.roundToInt().coerceIn(1, 8)) },
                    valueRange = 1f..8f,
                    steps = 6,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("vj_tinyasr_beam_slider")
                )
                Text(
                    text = "4 = Highest recommended accuracy • 1 = Fastest greedy decoding",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // CPU Threads chips (Auto 1–4, 1, 2, 3, 4)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "CPU threads",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0 to "Auto (1–4)", 1 to "1", 2 to "2", 3 to "3", 4 to "4").forEach { (valInt, label) ->
                        FilterChip(
                            selected = threads == valInt,
                            onClick = { onThreadsChange(valInt) },
                            label = { Text(label) },
                            modifier = Modifier.testTag("vj_tinyasr_threads_$valInt")
                        )
                    }
                }
            }
        }
    }

    componentToDelete?.let { comp ->
        AlertDialog(
            onDismissRequest = { componentToDelete = null },
            title = { Text("Delete ${comp.installedFileName}?") },
            text = {
                Text("This removes ${comp.displayName} from KothaPad storage. You can download or import it again anytime.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteComponent(comp)
                        componentToDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { componentToDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (confirmDeleteAll) {
        AlertDialog(
            onDismissRequest = { confirmDeleteAll = false },
            title = { Text("Delete all TinyASR BN files?") },
            text = {
                Text("This removes all downloaded TinyASR model, VAD, and paragrapher files from KothaPad storage.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteAll()
                        confirmDeleteAll = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete All")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteAll = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun TinyAsrComponentSubCard(
    component: TinyAsrAssetComponent,
    isInstalled: Boolean,
    installedBytes: Long,
    downloadState: ComponentDownloadState,
    context: Context,
    onDownloadClick: () -> Unit,
    onCancelClick: () -> Unit,
    onImportClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val isDownloading = downloadState is ComponentDownloadState.Connecting ||
        downloadState is ComponentDownloadState.Downloading ||
        downloadState is ComponentDownloadState.Verifying

    val badgeLabel = if (component.isRequired) "Required" else "Optional • Recommended"
    val badgeColor = if (component.isRequired) Color(0xFFF57C00) else MaterialTheme.colorScheme.primary
    val installedSizeText = remember(installedBytes) {
        if (installedBytes > 0L) Formatter.formatShortFileSize(context, installedBytes) else ""
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("vj_tinyasr_comp_${component.name.lowercase()}")
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                    Text(
                        text = component.displayName,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = component.description,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = badgeColor.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = badgeColor,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                    )
                }
            }

            // Installed status pill
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                if (isInstalled) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = "Installed",
                        tint = Color(0xFF2E7D32),
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Installed • $installedSizeText",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = Color(0xFF2E7D32)
                    )
                } else {
                    Text(
                        text = "Not installed",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Live download progress
            when (downloadState) {
                is ComponentDownloadState.Connecting -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = "Connecting to Hugging Face…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is ComponentDownloadState.Downloading -> {
                    val dlText = Formatter.formatShortFileSize(context, downloadState.bytesDownloaded)
                    val totText = Formatter.formatShortFileSize(context, downloadState.totalBytes)
                    LinearProgressIndicator(
                        progress = { (downloadState.percent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "Downloading: $dlText / $totText (${downloadState.percent}%)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is ComponentDownloadState.Verifying -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = "Verifying & unpacking ${component.installedFileName}…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is ComponentDownloadState.Error -> {
                    Text(
                        text = downloadState.message,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                else -> Unit
            }

            // Action row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isDownloading) {
                    OutlinedButton(
                        onClick = onCancelClick,
                        modifier = Modifier.testTag("vj_tinyasr_cancel_${component.name.lowercase()}")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Cancel,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Cancel")
                    }
                } else {
                    val isError = downloadState is ComponentDownloadState.Error
                    OutlinedButton(
                        onClick = onDownloadClick,
                        modifier = Modifier.testTag("vj_tinyasr_download_${component.name.lowercase()}")
                    ) {
                        Icon(
                            imageVector = if (isError) Icons.Default.Refresh else Icons.Default.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            when {
                                isError -> "Retry"
                                isInstalled -> "Re-download"
                                else -> "Download"
                            }
                        )
                    }

                    OutlinedButton(
                        onClick = onImportClick,
                        modifier = Modifier.testTag("vj_tinyasr_import_${component.name.lowercase()}")
                    ) {
                        Icon(
                            imageVector = Icons.Default.UploadFile,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Import File / ZIP")
                    }

                    if (isInstalled) {
                        IconButton(
                            onClick = onDeleteClick,
                            modifier = Modifier.testTag("vj_tinyasr_delete_${component.name.lowercase()}")
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = "Delete ${component.installedFileName}",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ManualLinkRow(
    label: String,
    url: String,
    context: Context,
    testTagPrefix: String
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = url,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
            IconButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText(label, url))
                    Toast.makeText(context, "Copied URL", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.testTag("${testTagPrefix}_copy")
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = "Copy $label URL",
                    modifier = Modifier.size(18.dp)
                )
            }
            IconButton(
                onClick = {
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    }.onFailure {
                        Toast.makeText(context, "No browser app found.", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.testTag("${testTagPrefix}_open")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = "Open $label in browser",
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun TinyAsrReadinessBadge(status: EngineReadinessStatus) {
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
private fun TinyAsrToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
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
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
