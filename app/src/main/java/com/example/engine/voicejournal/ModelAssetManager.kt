package com.example.engine.voicejournal

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent
import com.example.engine.voicejournal.tinyasr.TinyAsrAssetStatus
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

/**
 * Validated file paths for a `sherpa-onnx` streaming Zipformer2 transducer model.
 */
data class SherpaModelFiles(
    val encoder: File,
    val decoder: File,
    val joiner: File,
    val tokens: File,
    val bpeModel: File? = null
)

/**
 * Inspection summary for an installed on-device ASR model.
 */
data class InstalledModelInfo(
    val engineType: VoiceJournalEngineType,
    val rootDir: File,
    val totalSizeBytes: Long,
    val filesSummary: String,
    val isValid: Boolean,
    val validationError: String? = null,
    val detectedFormat: String? = null
)

/**
 * Shared SAF-based manager for importing, validating, measuring, and safely removing
 * large offline speech-recognition models under `context.filesDir/voice_models/`.
 *
 * Security & atomicity invariants:
 * - ZIP extraction checks canonical destination paths against the staging directory (Zip Slip guard).
 * - Imports always extract/copy into `<modelDir>.tmp` and validate BEFORE replacing `<modelDir>`,
 *   so cancelled or corrupted imports never damage an existing working model.
 */
class ModelAssetManager(context: Context) {

    private val appContext = context.applicationContext
    private val importMutex = Mutex()
    private val releaseHooksLock = Any()
    private val releaseHooks = mutableMapOf<VoiceJournalEngineType, suspend () -> Unit>()

    val modelsRootDir: File by lazy {
        File(appContext.filesDir, MODELS_ROOT_DIR_NAME).apply { mkdirs() }
    }

    fun getModelDir(engineType: VoiceJournalEngineType): File {
        val folderName = when (engineType) {
            VoiceJournalEngineType.SHERPA_ZIPFORMER_BN -> SHERPA_DIR_NAME
            VoiceJournalEngineType.TINY_ASR_BN -> TINY_ASR_DIR_NAME
            VoiceJournalEngineType.GEMINI_API -> GEMINI_DIR_NAME
        }
        return File(modelsRootDir, folderName)
    }

    fun getTinyAsrDir(): File = getModelDir(VoiceJournalEngineType.TINY_ASR_BN)

    fun getTinyAsrTempDir(): File = File(getTinyAsrDir(), TINY_ASR_TMP_DIR_NAME)

    /**
     * Safely removes any leftover directories from retired offline engines (such as legacy
     * `qwen3_asr_bn/` and its `.tmp`/`.bak` staging folders) without throwing.
     */
    fun cleanupLegacyModelDirs() {
        for (legacyName in LEGACY_MODEL_DIR_NAMES) {
            cleanDirQuietly(File(modelsRootDir, legacyName))
            cleanDirQuietly(File(modelsRootDir, "$legacyName.tmp"))
            cleanDirQuietly(File(modelsRootDir, "$legacyName.bak"))
        }
    }

    /**
     * Registers a cleanup callback invoked automatically before deleting or replacing
     * an engine's installed model files so native handles release safely first.
     */
    fun registerReleaseHook(engineType: VoiceJournalEngineType, hook: suspend () -> Unit) {
        synchronized(releaseHooksLock) {
            releaseHooks[engineType] = hook
        }
    }

    /**
     * Imports a model from a SAF ZIP archive URI into the target engine's directory atomically.
     */
    suspend fun importFromZipUri(
        engineType: VoiceJournalEngineType,
        zipUri: Uri,
        onBeforeReplace: (suspend () -> Unit)? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): Result<InstalledModelInfo> = withContext(Dispatchers.IO) {
        if (engineType == VoiceJournalEngineType.GEMINI_API) {
            return@withContext Result.failure(
                IllegalArgumentException("Gemini API does not use local model files.")
            )
        }
        if (engineType == VoiceJournalEngineType.TINY_ASR_BN) {
            return@withContext importTinyAsrZipBundle(zipUri, onProgress).map {
                inspectModel(VoiceJournalEngineType.TINY_ASR_BN)
            }
        }

        importMutex.withLock {
            val targetDir = getModelDir(engineType)
            val stagingDir = File(modelsRootDir, "${targetDir.name}.tmp")
            val backupDir = File(modelsRootDir, "${targetDir.name}.bak")

            try {
                cleanDirQuietly(stagingDir)
                stagingDir.mkdirs()

                val expectedSize = queryContentSizeBytes(zipUri)
                var totalBytesExtracted = 0L
                var entryCount = 0

                onProgress(0.02f, "Opening model archive…")

                val rawStream = appContext.contentResolver.openInputStream(zipUri)
                    ?: return@withContext Result.failure(
                        IOException("Unable to open the selected ZIP archive.")
                    )

                rawStream.use { input ->
                    ZipInputStream(BufferedInputStream(input, STREAM_BUFFER_SIZE)).use { zis ->
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        val stagingCanonicalPrefix = stagingDir.canonicalPath + File.separator

                        var entry = zis.nextEntry
                        while (entry != null) {
                            coroutineContext.ensureActive()

                            if (!entry.isDirectory) {
                                val normalizedName = entry.name.replace('\\', '/')
                                if (normalizedName.contains("__MACOSX/") ||
                                    normalizedName.contains("/test_wavs/", ignoreCase = true) ||
                                    normalizedName.startsWith("test_wavs/", ignoreCase = true) ||
                                    normalizedName.substringAfterLast('/').startsWith("._") ||
                                    normalizedName.substringAfterLast('/').equals("README.md", ignoreCase = true)
                                ) {
                                    zis.closeEntry()
                                    entry = zis.nextEntry
                                    continue
                                }

                                val outFile = File(stagingDir, normalizedName)
                                // Zip Slip protection: canonical path must stay strictly inside stagingDir
                                if (!outFile.canonicalPath.startsWith(stagingCanonicalPrefix)) {
                                    throw SecurityException(
                                        "Archive entry escapes target directory: ${entry.name}"
                                    )
                                }

                                outFile.parentFile?.mkdirs()
                                BufferedOutputStream(FileOutputStream(outFile), STREAM_BUFFER_SIZE).use { bos ->
                                    var read: Int
                                    while (zis.read(buffer).also { read = it } != -1) {
                                        coroutineContext.ensureActive()
                                        bos.write(buffer, 0, read)
                                        totalBytesExtracted += read
                                    }
                                    bos.flush()
                                }
                                entryCount++

                                val progress = if (expectedSize > 0L) {
                                    // Uncompressed output often exceeds ZIP size; cap smoothly at 0.92
                                    (totalBytesExtracted.toFloat() / expectedSize.toFloat())
                                        .coerceIn(0.05f, 0.92f)
                                } else {
                                    (0.1f + (entryCount * 0.1f)).coerceAtMost(0.9f)
                                }
                                onProgress(progress, "Extracting ${outFile.name}…")
                            }

                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }

                if (entryCount == 0) {
                    cleanDirQuietly(stagingDir)
                    return@withContext Result.failure(
                        IllegalArgumentException("The selected ZIP archive contains no model files.")
                    )
                }

                onProgress(0.95f, "Validating model files…")
                val stagedInfo = inspectDirectory(engineType, stagingDir)
                if (!stagedInfo.isValid) {
                    cleanDirQuietly(stagingDir)
                    return@withContext Result.failure(
                        IllegalArgumentException(
                            stagedInfo.validationError ?: "Imported archive is missing required model files."
                        )
                    )
                }

                swapDirectoryAtomically(engineType, stagingDir, targetDir, backupDir, onBeforeReplace)
                val finalInfo = inspectModel(engineType)
                onProgress(1f, "${engineType.displayName} model ready.")
                Result.success(finalInfo)
            } catch (e: kotlinx.coroutines.CancellationException) {
                cleanDirQuietly(stagingDir)
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "ZIP model import failed for $engineType", e)
                cleanDirQuietly(stagingDir)
                Result.failure(e)
            }
        }
    }

    /**
     * Imports a model from a SAF folder tree URI (`ACTION_OPEN_DOCUMENT_TREE`) atomically.
     */
    suspend fun importFromTreeUri(
        engineType: VoiceJournalEngineType,
        treeUri: Uri,
        onBeforeReplace: (suspend () -> Unit)? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): Result<InstalledModelInfo> = withContext(Dispatchers.IO) {
        if (engineType == VoiceJournalEngineType.GEMINI_API) {
            return@withContext Result.failure(
                IllegalArgumentException("Gemini API does not use local model files.")
            )
        }

        importMutex.withLock {
            val targetDir = getModelDir(engineType)
            val stagingDir = File(modelsRootDir, "${targetDir.name}.tmp")
            val backupDir = File(modelsRootDir, "${targetDir.name}.bak")

            try {
                val rootDoc = DocumentFile.fromTreeUri(appContext, treeUri)
                    ?: return@withContext Result.failure(
                        IOException("Unable to access the selected model folder.")
                    )

                val filesToCopy = mutableListOf<Pair<DocumentFile, String>>()
                collectDocumentFiles(rootDoc, "", filesToCopy, depth = 0, maxDepth = MAX_SCAN_DEPTH)

                if (filesToCopy.isEmpty()) {
                    return@withContext Result.failure(
                        IllegalArgumentException("The selected folder does not contain any files.")
                    )
                }

                cleanDirQuietly(stagingDir)
                stagingDir.mkdirs()

                val totalBytes = filesToCopy.sumOf { (doc, _) -> doc.length().coerceAtLeast(0L) }
                var copiedBytes = 0L
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                val stagingCanonicalPrefix = stagingDir.canonicalPath + File.separator

                filesToCopy.forEachIndexed { index, (docFile, relPath) ->
                    coroutineContext.ensureActive()

                    val destFile = File(stagingDir, relPath)
                    if (!destFile.canonicalPath.startsWith(stagingCanonicalPrefix)) {
                        throw SecurityException("Folder entry escapes target directory: $relPath")
                    }

                    destFile.parentFile?.mkdirs()
                    val input = appContext.contentResolver.openInputStream(docFile.uri)
                        ?: throw IOException("Failed to open '${docFile.name}' for reading.")

                    input.use { ins ->
                        BufferedOutputStream(FileOutputStream(destFile), STREAM_BUFFER_SIZE).use { bos ->
                            var read: Int
                            while (ins.read(buffer).also { read = it } != -1) {
                                coroutineContext.ensureActive()
                                bos.write(buffer, 0, read)
                                copiedBytes += read
                            }
                            bos.flush()
                        }
                    }

                    val progress = if (totalBytes > 0L) {
                        (copiedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0.05f, 0.94f)
                    } else {
                        ((index + 1).toFloat() / filesToCopy.size.toFloat()).coerceIn(0.05f, 0.94f)
                    }
                    onProgress(progress, "Copying ${destFile.name}…")
                }

                onProgress(0.96f, "Validating model files…")
                if (engineType == VoiceJournalEngineType.TINY_ASR_BN) {
                    decompressTinyAsrFilesInStaging(stagingDir)
                }
                val stagedInfo = inspectDirectory(engineType, stagingDir)
                if (!stagedInfo.isValid) {
                    cleanDirQuietly(stagingDir)
                    return@withContext Result.failure(
                        IllegalArgumentException(
                            stagedInfo.validationError ?: "Selected folder is missing required model files."
                        )
                    )
                }

                swapDirectoryAtomically(engineType, stagingDir, targetDir, backupDir, onBeforeReplace)
                val finalInfo = inspectModel(engineType)
                onProgress(1f, "${engineType.displayName} model ready.")
                Result.success(finalInfo)
            } catch (e: kotlinx.coroutines.CancellationException) {
                cleanDirQuietly(stagingDir)
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Folder tree model import failed for $engineType", e)
                cleanDirQuietly(stagingDir)
                Result.failure(e)
            }
        }
    }

    /**
     * Inspects and validates the currently installed model directory for [engineType].
     */
    fun inspectModel(engineType: VoiceJournalEngineType): InstalledModelInfo {
        return inspectDirectory(engineType, getModelDir(engineType))
    }

    /**
     * Discovers and validates required `sherpa-onnx` Zipformer transducer files inside [rootDir].
     * Prefers `*int8*.onnx` encoder/decoder/joiner variants when both quantized and fp32 exist.
     */
    fun resolveSherpaModelFiles(
        rootDir: File = getModelDir(VoiceJournalEngineType.SHERPA_ZIPFORMER_BN)
    ): Result<SherpaModelFiles> {
        if (!rootDir.exists() || !rootDir.isDirectory) {
            return Result.failure(
                IllegalStateException("Zipformer BN model folder is not installed.")
            )
        }

        val candidates = listFilesUpToDepth(rootDir, MAX_SCAN_DEPTH)
        val nonEmptyOnnx = candidates.filter {
            it.isFile && it.length() > 0L && it.extension.equals("onnx", ignoreCase = true)
        }
        val emptyOnnx = candidates.filter {
            it.isFile && it.length() == 0L && it.extension.equals("onnx", ignoreCase = true)
        }

        val encoder = pickBestOnnxFile(nonEmptyOnnx, "encoder")
        val decoder = pickBestOnnxFile(nonEmptyOnnx, "decoder")
        val joiner = pickBestOnnxFile(nonEmptyOnnx, "joiner")
        val tokens = candidates.firstOrNull {
            it.isFile && it.length() > 0L && it.name.equals("tokens.txt", ignoreCase = true)
        }
        val bpeModel = candidates.firstOrNull {
            it.isFile && it.length() > 0L && it.name.equals("bpe.model", ignoreCase = true)
        }

        val missing = mutableListOf<String>()
        if (encoder == null) missing.add("encoder (*encoder*.onnx)")
        if (decoder == null) missing.add("decoder (*decoder*.onnx)")
        if (joiner == null) missing.add("joiner (*joiner*.onnx)")
        if (tokens == null) missing.add("tokens.txt")

        if (missing.isNotEmpty()) {
            val zeroByteNote = if (emptyOnnx.isNotEmpty()) {
                " Found empty/corrupt file(s): ${emptyOnnx.joinToString { it.name }}."
            } else {
                ""
            }
            return Result.failure(
                IllegalStateException(
                    "Missing required Zipformer BN file(s): ${missing.joinToString(", ")}.$zeroByteNote"
                )
            )
        }

        return Result.success(
            SherpaModelFiles(
                encoder = encoder!!,
                decoder = decoder!!,
                joiner = joiner!!,
                tokens = tokens!!,
                bpeModel = bpeModel
            )
        )
    }

    /**
     * Safely deletes the installed model for [engineType], invoking any registered release hook
     * first so loaded native recognizers never hold open file descriptors.
     * Also cleans up any leftover legacy retired-engine directories quietly.
     */
    suspend fun deleteModel(
        engineType: VoiceJournalEngineType,
        onBeforeDelete: (suspend () -> Unit)? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        importMutex.withLock {
            runCatching {
                onBeforeDelete?.invoke()
                val registeredHook = synchronized(releaseHooksLock) { releaseHooks[engineType] }
                registeredHook?.invoke()

                val targetDir = getModelDir(engineType)
                val stagingDir = File(modelsRootDir, "${targetDir.name}.tmp")
                val backupDir = File(modelsRootDir, "${targetDir.name}.bak")
                cleanDirQuietly(targetDir)
                cleanDirQuietly(stagingDir)
                cleanDirQuietly(backupDir)
                cleanupLegacyModelDirs()
                Unit
            }
        }
    }

    /**
     * Returns total disk space occupied by all installed models under `filesDir/voice_models/`.
     */
    fun getStorageSummary(): Long {
        if (!modelsRootDir.exists()) return 0L
        return computeDirectorySize(modelsRootDir)
    }

    fun getModelStorageBytes(engineType: VoiceJournalEngineType): Long {
        val dir = getModelDir(engineType)
        return if (dir.exists()) computeDirectorySize(dir) else 0L
    }

    private fun inspectDirectory(
        engineType: VoiceJournalEngineType,
        dir: File
    ): InstalledModelInfo {
        val sizeBytes = if (dir.exists()) computeDirectorySize(dir) else 0L
        return when (engineType) {
            VoiceJournalEngineType.SHERPA_ZIPFORMER_BN -> {
                val res = resolveSherpaModelFiles(dir)
                res.fold(
                    onSuccess = { files ->
                        val summaryParts = mutableListOf(
                            files.encoder.name,
                            files.decoder.name,
                            files.joiner.name,
                            files.tokens.name
                        )
                        files.bpeModel?.let { summaryParts.add(it.name) }
                        InstalledModelInfo(
                            engineType = engineType,
                            rootDir = dir,
                            totalSizeBytes = sizeBytes,
                            filesSummary = summaryParts.joinToString(", "),
                            isValid = true,
                            detectedFormat = "ONNX"
                        )
                    },
                    onFailure = { err ->
                        InstalledModelInfo(
                            engineType = engineType,
                            rootDir = dir,
                            totalSizeBytes = sizeBytes,
                            filesSummary = "",
                            isValid = false,
                            validationError = err.message
                        )
                    }
                )
            }
            VoiceJournalEngineType.TINY_ASR_BN -> {
                val status = getTinyAsrAssetStatus(dir)
                val presentNames = buildList {
                    status.bengaliModelFile?.let { add(it.name) }
                    status.vadFile?.let { add(it.name) }
                    status.tinyParFile?.let { add(it.name) }
                }
                val missing = status.missingRequiredLabels()
                InstalledModelInfo(
                    engineType = engineType,
                    rootDir = dir,
                    totalSizeBytes = status.totalBytes,
                    filesSummary = presentNames.joinToString(", "),
                    isValid = status.areRequiredModelsPresent,
                    validationError = if (missing.isEmpty()) {
                        null
                    } else {
                        "Missing required TinyASR file(s): ${missing.joinToString(", ")}."
                    },
                    detectedFormat = "TZF INT4"
                )
            }
            VoiceJournalEngineType.GEMINI_API -> {
                InstalledModelInfo(
                    engineType = engineType,
                    rootDir = dir,
                    totalSizeBytes = 0L,
                    filesSummary = "Cloud model (no local weights)",
                    isValid = true,
                    detectedFormat = "Cloud"
                )
            }
        }
    }

    /**
     * Returns detailed presence and size metadata for each TinyASR component in [rootDir].
     */
    fun getTinyAsrAssetStatus(
        rootDir: File = getTinyAsrDir()
    ): TinyAsrAssetStatus {
        val bnFile = resolveTinyAsrComponentFile(rootDir, TinyAsrAssetComponent.BENGALI_MODEL)
        val vadFile = resolveTinyAsrComponentFile(rootDir, TinyAsrAssetComponent.SILERO_VAD)
        val paraFile = resolveTinyAsrComponentFile(rootDir, TinyAsrAssetComponent.TINY_PAR)

        val bnBytes = bnFile?.length() ?: 0L
        val vadBytes = vadFile?.length() ?: 0L
        val paraBytes = paraFile?.length() ?: 0L

        return TinyAsrAssetStatus(
            isBengaliModelPresent = bnFile != null,
            bengaliModelFile = bnFile,
            bengaliModelBytes = bnBytes,
            isTinyParPresent = paraFile != null,
            tinyParFile = paraFile,
            tinyParBytes = paraBytes,
            isVadPresent = vadFile != null,
            vadFile = vadFile,
            vadBytes = vadBytes,
            totalBytes = bnBytes + vadBytes + paraBytes
        )
    }

    /**
     * Imports a single TinyASR component from a SAF document URI (`.tzf.gz`, `.tzf`, `.onnx.gz`,
     * `.onnx`, `.tpar.gz`, `.tpar`, or a `.zip` bundle containing the component).
     * Transparently decompresses gzipped inputs by inspecting magic bytes (`0x1F 0x8B`).
     */
    suspend fun importTinyAsrComponentFromUri(
        component: TinyAsrAssetComponent,
        uri: Uri,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        importMutex.withLock {
            val tmpDir = getTinyAsrTempDir().apply { mkdirs() }
            val stagingSource = File(tmpDir, "${component.remoteFileName}.import")
            try {
                onProgress(0.05f, "Reading ${component.displayName}…")
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: return@withContext Result.failure(
                        IOException("Unable to open selected file for ${component.displayName}.")
                    )

                val displayName = queryContentDisplayName(uri).orEmpty().lowercase(Locale.ROOT)
                val looksLikeZip = displayName.endsWith(".zip")

                input.use { ins ->
                    BufferedOutputStream(FileOutputStream(stagingSource), STREAM_BUFFER_SIZE).use { bos ->
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        var read: Int
                        while (ins.read(buffer).also { read = it } != -1) {
                            coroutineContext.ensureActive()
                            bos.write(buffer, 0, read)
                        }
                        bos.flush()
                    }
                }

                if (looksLikeZip || isZipMagic(stagingSource)) {
                    onProgress(0.45f, "Extracting ${component.installedFileName} from ZIP…")
                    val extracted = extractTinyAsrZipToStaging(stagingSource, tmpDir, onlyComponent = component)
                    runCatching { stagingSource.delete() }
                    val target = extracted[component]
                        ?: return@withContext Result.failure(
                            IllegalArgumentException(
                                "ZIP archive does not contain ${component.installedFileName} (or ${component.remoteFileName})."
                            )
                        )
                    onProgress(0.85f, "Validating ${component.installedFileName}…")
                    val installed = finalizeTinyAsrComponentInstall(component, target, isAlreadyStaging = true)
                    onProgress(1f, "${component.displayName} installed.")
                    return@withContext Result.success(installed)
                }

                onProgress(0.75f, "Verifying ${component.installedFileName}…")
                val installed = finalizeTinyAsrComponentInstall(component, stagingSource, isAlreadyStaging = false)
                onProgress(1f, "${component.displayName} installed.")
                Result.success(installed)
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { stagingSource.delete() }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed importing TinyASR component ${component.name}", e)
                runCatching { stagingSource.delete() }
                Result.failure(e)
            }
        }
    }

    /**
     * Imports one or more TinyASR components from a SAF `.zip` bundle into `tiny_asr_bn/`.
     * Performs strict Zip Slip canonical-path checks and atomic per-component `.bak` swaps.
     */
    suspend fun importTinyAsrZipBundle(
        zipUri: Uri,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): Result<TinyAsrAssetStatus> = withContext(Dispatchers.IO) {
        importMutex.withLock {
            val tmpDir = getTinyAsrTempDir().apply { mkdirs() }
            val stagingZip = File(tmpDir, "bundle.zip.tmp")
            try {
                onProgress(0.05f, "Opening TinyASR archive…")
                val input = appContext.contentResolver.openInputStream(zipUri)
                    ?: return@withContext Result.failure(IOException("Unable to open the selected ZIP archive."))
                input.use { ins ->
                    BufferedOutputStream(FileOutputStream(stagingZip), STREAM_BUFFER_SIZE).use { bos ->
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        var read: Int
                        while (ins.read(buffer).also { read = it } != -1) {
                            coroutineContext.ensureActive()
                            bos.write(buffer, 0, read)
                        }
                        bos.flush()
                    }
                }

                onProgress(0.45f, "Extracting TinyASR files…")
                val extracted = extractTinyAsrZipToStaging(stagingZip, tmpDir, onlyComponent = null)
                runCatching { stagingZip.delete() }
                if (extracted.isEmpty()) {
                    return@withContext Result.failure(
                        IllegalArgumentException(
                            "No TinyASR files (bn.tzf, silero_vad.onnx, tinypar.tpar) found in archive."
                        )
                    )
                }

                onProgress(0.85f, "Installing TinyASR files…")
                extracted.forEach { (component, stagedFile) ->
                    finalizeTinyAsrComponentInstall(component, stagedFile, isAlreadyStaging = true)
                }
                val status = getTinyAsrAssetStatus()
                onProgress(1f, "TinyASR files imported.")
                Result.success(status)
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { stagingZip.delete() }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "TinyASR ZIP bundle import failed", e)
                runCatching { stagingZip.delete() }
                Result.failure(e)
            }
        }
    }

    /**
     * Atomically installs a downloaded `.part` file into `tiny_asr_bn/<installedFileName>`.
     * Transparently decompresses gzipped files by checking gzip magic bytes (`0x1F 0x8B`).
     */
    suspend fun installDownloadedTinyAsrFile(
        component: TinyAsrAssetComponent,
        downloadedPartFile: File
    ): Result<File> = withContext(Dispatchers.IO) {
        importMutex.withLock {
            runCatching {
                require(downloadedPartFile.exists() && downloadedPartFile.length() > 0L) {
                    "Downloaded temporary file for ${component.displayName} is missing or empty."
                }
                finalizeTinyAsrComponentInstall(component, downloadedPartFile, isAlreadyStaging = false)
            }
        }
    }

    /**
     * Deletes a single TinyASR component after invoking any registered engine release hook.
     */
    suspend fun deleteTinyAsrComponent(
        component: TinyAsrAssetComponent,
        onBeforeDelete: (suspend () -> Unit)? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        importMutex.withLock {
            runCatching {
                onBeforeDelete?.invoke()
                val registeredHook = synchronized(releaseHooksLock) {
                    releaseHooks[VoiceJournalEngineType.TINY_ASR_BN]
                }
                registeredHook?.invoke()

                val target = File(getTinyAsrDir(), component.installedFileName)
                val backup = File(getTinyAsrTempDir(), "${component.installedFileName}.bak")
                runCatching { if (target.exists()) target.delete() }
                runCatching { if (backup.exists()) backup.delete() }
                Unit
            }
        }
    }

    /**
     * Deletes all installed TinyASR files under `filesDir/voice_models/tiny_asr_bn/`.
     */
    suspend fun deleteAllTinyAsrModels(
        onBeforeDelete: (suspend () -> Unit)? = null
    ): Result<Unit> = deleteModel(VoiceJournalEngineType.TINY_ASR_BN, onBeforeDelete)

    private suspend fun finalizeTinyAsrComponentInstall(
        component: TinyAsrAssetComponent,
        sourceFile: File,
        isAlreadyStaging: Boolean
    ): File {
        val targetDir = getTinyAsrDir().apply { mkdirs() }
        val tmpDir = getTinyAsrTempDir().apply { mkdirs() }
        val stagedUncompressed = if (isAlreadyStaging && !isGzipMagic(sourceFile)) {
            sourceFile
        } else {
            File(tmpDir, "${component.installedFileName}.staged")
        }

        if (stagedUncompressed !== sourceFile) {
            if (stagedUncompressed.exists()) runCatching { stagedUncompressed.delete() }
            if (isGzipMagic(sourceFile)) {
                GZIPInputStream(BufferedInputStream(FileInputStream(sourceFile), STREAM_BUFFER_SIZE)).use { gis ->
                    BufferedOutputStream(FileOutputStream(stagedUncompressed), STREAM_BUFFER_SIZE).use { bos ->
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        var read: Int
                        while (gis.read(buffer).also { read = it } != -1) {
                            coroutineContext.ensureActive()
                            bos.write(buffer, 0, read)
                        }
                        bos.flush()
                    }
                }
            } else {
                sourceFile.copyTo(stagedUncompressed, overwrite = true)
            }
            runCatching { sourceFile.delete() }
        }

        if (!stagedUncompressed.exists() || stagedUncompressed.length() < component.minInstalledBytes) {
            val foundBytes = stagedUncompressed.length()
            runCatching { stagedUncompressed.delete() }
            throw IOException(
                "${component.installedFileName} failed size verification ($foundBytes bytes)."
            )
        }

        // Release active native handles before swapping file on disk
        val registeredHook = synchronized(releaseHooksLock) {
            releaseHooks[VoiceJournalEngineType.TINY_ASR_BN]
        }
        registeredHook?.invoke()

        val finalFile = File(targetDir, component.installedFileName)
        val backupFile = File(tmpDir, "${component.installedFileName}.bak")
        if (backupFile.exists()) runCatching { backupFile.delete() }

        val hadExisting = finalFile.exists()
        if (hadExisting && !finalFile.renameTo(backupFile)) {
            runCatching { stagedUncompressed.delete() }
            throw IOException("Failed to prepare existing ${component.installedFileName} for atomic swap.")
        }

        if (!stagedUncompressed.renameTo(finalFile)) {
            if (hadExisting && backupFile.exists()) {
                backupFile.renameTo(finalFile)
            }
            runCatching { stagedUncompressed.delete() }
            throw IOException("Failed to install ${component.installedFileName} into active directory.")
        }

        if (backupFile.exists()) runCatching { backupFile.delete() }
        return finalFile
    }

    private suspend fun decompressTinyAsrFilesInStaging(stagingDir: File) {
        val files = listFilesUpToDepth(stagingDir, MAX_SCAN_DEPTH)
        for (file in files) {
            val component = TinyAsrAssetComponent.matchFileName(file.name) ?: continue
            val dest = File(stagingDir, component.installedFileName)
            if (isGzipMagic(file)) {
                val tmpOut = File(stagingDir, "${component.installedFileName}.gunzip.tmp")
                GZIPInputStream(BufferedInputStream(FileInputStream(file), STREAM_BUFFER_SIZE)).use { gis ->
                    BufferedOutputStream(FileOutputStream(tmpOut), STREAM_BUFFER_SIZE).use { bos ->
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        var read: Int
                        while (gis.read(buffer).also { read = it } != -1) {
                            coroutineContext.ensureActive()
                            bos.write(buffer, 0, read)
                        }
                        bos.flush()
                    }
                }
                if (dest.exists()) runCatching { dest.delete() }
                if (!tmpOut.renameTo(dest)) {
                    runCatching { tmpOut.delete() }
                    throw IOException("Failed to unpack ${file.name} in staging directory.")
                }
                if (file.canonicalPath != dest.canonicalPath) {
                    runCatching { file.delete() }
                }
            } else if (file.canonicalPath != dest.canonicalPath) {
                if (!dest.exists()) {
                    file.copyTo(dest, overwrite = true)
                }
            }
        }
    }

    private suspend fun extractTinyAsrZipToStaging(
        zipFile: File,
        tmpDir: File,
        onlyComponent: TinyAsrAssetComponent?
    ): Map<TinyAsrAssetComponent, File> {
        val extractDir = File(tmpDir, "zip_extract").apply {
            cleanDirQuietly(this)
            mkdirs()
        }
        val extractCanonicalPrefix = extractDir.canonicalPath + File.separator
        val matched = mutableMapOf<TinyAsrAssetComponent, File>()

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), STREAM_BUFFER_SIZE)).use { zis ->
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            var entry = zis.nextEntry
            while (entry != null) {
                coroutineContext.ensureActive()
                if (!entry.isDirectory) {
                    val normalizedName = entry.name.replace('\\', '/')
                    val baseName = normalizedName.substringAfterLast('/')
                    if (!normalizedName.contains("__MACOSX/") &&
                        !baseName.startsWith("._") &&
                        !baseName.startsWith(".") &&
                        !baseName.equals("README.md", ignoreCase = true)
                    ) {
                        val component = TinyAsrAssetComponent.matchFileName(baseName)
                        if (component != null && (onlyComponent == null || onlyComponent == component)) {
                            val outFile = File(extractDir, baseName)
                            if (!outFile.canonicalPath.startsWith(extractCanonicalPrefix)) {
                                throw SecurityException("Archive entry escapes target directory: ${entry.name}")
                            }
                            BufferedOutputStream(FileOutputStream(outFile), STREAM_BUFFER_SIZE).use { bos ->
                                var read: Int
                                while (zis.read(buffer).also { read = it } != -1) {
                                    coroutineContext.ensureActive()
                                    bos.write(buffer, 0, read)
                                }
                                bos.flush()
                            }
                            matched[component] = outFile
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return matched
    }

    private fun resolveTinyAsrComponentFile(
        rootDir: File,
        component: TinyAsrAssetComponent
    ): File? {
        if (!rootDir.exists() || !rootDir.isDirectory) return null
        val direct = File(rootDir, component.installedFileName)
        if (direct.isFile && direct.length() > 0L) return direct

        // Fallback scan up to depth 2 (for folder-tree imports with nested subdirectories)
        return listFilesUpToDepth(rootDir, MAX_SCAN_DEPTH).firstOrNull { file ->
            file.isFile &&
                file.length() > 0L &&
                !file.parentFile?.name.equals(TINY_ASR_TMP_DIR_NAME, ignoreCase = true) &&
                TinyAsrAssetComponent.matchFileName(file.name) == component &&
                !file.name.endsWith(".gz", ignoreCase = true)
        }
    }

    private fun isGzipMagic(file: File): Boolean {
        if (!file.exists() || file.length() < 2L) return false
        return try {
            FileInputStream(file).use { ins ->
                val b0 = ins.read()
                val b1 = ins.read()
                b0 == 0x1F && b1 == 0x8B
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isZipMagic(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        return try {
            FileInputStream(file).use { ins ->
                val b0 = ins.read()
                val b1 = ins.read()
                b0 == 0x50 && b1 == 0x4B
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun queryContentDisplayName(uri: Uri): String? {
        return try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
                }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun swapDirectoryAtomically(
        engineType: VoiceJournalEngineType,
        stagingDir: File,
        targetDir: File,
        backupDir: File,
        onBeforeReplace: (suspend () -> Unit)?
    ) {
        onBeforeReplace?.invoke()
        val registeredHook = synchronized(releaseHooksLock) { releaseHooks[engineType] }
        registeredHook?.invoke()

        cleanDirQuietly(backupDir)
        val hadExisting = targetDir.exists()
        if (hadExisting && !targetDir.renameTo(backupDir)) {
            throw IOException("Failed to prepare existing model directory for atomic swap.")
        }

        if (!stagingDir.renameTo(targetDir)) {
            // Rollback previous model if swap fails
            if (hadExisting && backupDir.exists()) {
                backupDir.renameTo(targetDir)
            }
            throw IOException("Failed to move staged model into active directory.")
        }

        cleanDirQuietly(backupDir)
    }

    private fun pickBestOnnxFile(onnxFiles: List<File>, roleKeyword: String): File? {
        val matching = onnxFiles.filter { it.name.contains(roleKeyword, ignoreCase = true) }
        if (matching.isEmpty()) return null
        return matching.firstOrNull { it.name.contains("int8", ignoreCase = true) }
            ?: matching.first()
    }

    private fun collectDocumentFiles(
        dir: DocumentFile,
        prefix: String,
        out: MutableList<Pair<DocumentFile, String>>,
        depth: Int,
        maxDepth: Int
    ) {
        if (depth > maxDepth) return
        dir.listFiles().forEach { child ->
            val name = child.name ?: return@forEach
            if (name.startsWith("._") || name == "__MACOSX" ||
                name.equals("test_wavs", ignoreCase = true) ||
                name.equals("README.md", ignoreCase = true)
            ) {
                return@forEach
            }
            val safeName = name.replace("..", "_").replace('/', '_').replace('\\', '_')
            val relPath = if (prefix.isEmpty()) safeName else "$prefix/$safeName"
            if (child.isDirectory) {
                collectDocumentFiles(child, relPath, out, depth + 1, maxDepth)
            } else if (child.isFile) {
                out.add(child to relPath)
            }
        }
    }

    private fun listFilesUpToDepth(root: File, maxDepth: Int): List<File> {
        val results = mutableListOf<File>()
        fun walk(dir: File, depth: Int) {
            if (depth > maxDepth) return
            dir.listFiles()?.forEach { child ->
                if (child.isFile) {
                    if (!child.name.equals("README.md", ignoreCase = true)) {
                        results.add(child)
                    }
                } else if (child.isDirectory) {
                    if (!child.name.equals("test_wavs", ignoreCase = true) && child.name != "__MACOSX") {
                        walk(child, depth + 1)
                    }
                }
            }
        }
        walk(root, 0)
        return results
    }

    private fun computeDirectorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { file ->
            if (file.isFile) {
                total += file.length()
            }
        }
        return total
    }

    private fun queryContentSizeBytes(uri: Uri): Long {
        return try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
                } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun cleanDirQuietly(dir: File) {
        try {
            if (dir.exists()) {
                dir.deleteRecursively()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove directory ${dir.name}", e)
        }
    }

    companion object {
        private const val TAG = "ModelAssetManager"
        const val MODELS_ROOT_DIR_NAME = "voice_models"
        const val SHERPA_DIR_NAME = "sherpa_zipformer_bn"
        const val TINY_ASR_DIR_NAME = "tiny_asr_bn"
        const val TINY_ASR_TMP_DIR_NAME = ".tmp"
        const val GEMINI_DIR_NAME = "gemini_api"
        private val LEGACY_MODEL_DIR_NAMES = listOf("qwen3_asr_bn")
        private const val MAX_SCAN_DEPTH = 2
        private const val STREAM_BUFFER_SIZE = 64 * 1024
    }
}
