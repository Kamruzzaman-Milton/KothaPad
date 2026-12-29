package com.example.engine.voicejournal.tinyasr

import java.io.File

/**
 * Separately managed asset components for Telegram's TinyASR (Bengali, API v10).
 *
 * Verified directly from `https://huggingface.co/TelegramMessenger/TinyASR` and
 * `https://github.com/dkaraush/tinyasr/blob/main/include/tinyasr.h`:
 * - `BENGALI_MODEL` (`bn.tzf.gz` -> `bn.tzf`): **Required**. Standalone Bengali INT4 model pack.
 * - `SILERO_VAD` (`silero_vad.onnx.gz` -> `silero_vad.onnx`): **Required** by `tinyasr_load_file`.
 * - `TINY_PAR` (`tinypar.tpar.gz` -> `tinypar.tpar`): **Optional** paragraph/line-break model loaded
 *   via `tinyasr_set_para_file`.
 *
 * Upstream distributes all three files gzipped, while `tinyasr_load_file` and
 * `tinyasr_set_para_file` require **uncompressed** bytes on disk. Both the in-app downloader
 * and SAF importer check gzip magic bytes (`0x1F 0x8B`) so `.gz` files are cleanly decompressed
 * once and already-uncompressed imports are never corrupted.
 */
enum class TinyAsrAssetComponent(
    val displayName: String,
    val description: String,
    val remoteFileName: String,
    val installedFileName: String,
    val downloadUrl: String,
    val expectedCompressedBytes: Long,
    val minInstalledBytes: Long,
    val isRequired: Boolean,
    val languageCode: String? = null
) {
    BENGALI_MODEL(
        displayName = "Bengali INT4 Model (bn.tzf)",
        description = "Core offline speech recognition pack (~35.8 MB download, language code \"bn\").",
        remoteFileName = "bn.tzf.gz",
        installedFileName = "bn.tzf",
        downloadUrl = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/bn.tzf.gz",
        expectedCompressedBytes = 35_834_382L,
        minInstalledBytes = 10L * 1024L * 1024L,
        isRequired = true,
        languageCode = "bn"
    ),
    SILERO_VAD(
        displayName = "Silero VAD (silero_vad.onnx)",
        description = "Separate voice-activity model required by TinyASR (~1.9 MB download).",
        remoteFileName = "silero_vad.onnx.gz",
        installedFileName = "silero_vad.onnx",
        downloadUrl = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz",
        expectedCompressedBytes = 1_936_861L,
        minInstalledBytes = 200L * 1024L,
        isRequired = true
    ),
    TINY_PAR(
        displayName = "TinyPar Paragrapher (tinypar.tpar)",
        description = "Optional automatic paragraph splitting for long notes (~715 KB download).",
        remoteFileName = "tinypar.tpar.gz",
        installedFileName = "tinypar.tpar",
        downloadUrl = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/tinypar.tpar.gz",
        expectedCompressedBytes = 714_826L,
        minInstalledBytes = 100L * 1024L,
        isRequired = false
    );

    companion object {
        /**
         * Matches an imported filename (from ZIP, folder tree, or SAF document picker)
         * to its corresponding [TinyAsrAssetComponent], ignoring case and `.gz` suffix.
         */
        fun matchFileName(rawName: String): TinyAsrAssetComponent? {
            val base = rawName.substringAfterLast('/').substringAfterLast('\\').lowercase()
            if (base.isBlank() || base.startsWith("._") || base.startsWith(".")) return null
            val stripped = if (base.endsWith(".gz")) base.removeSuffix(".gz") else base
            return when {
                stripped == "bn.tzf" ||
                    stripped == "gu-bn-pa-si-or-as.tzf" ||
                    (stripped.endsWith(".tzf") && (stripped.startsWith("bn") || stripped.contains("-bn"))) ->
                    BENGALI_MODEL
                stripped == "silero_vad.onnx" ||
                    (stripped.contains("silero") && stripped.contains("vad") && stripped.endsWith(".onnx")) ->
                    SILERO_VAD
                stripped == "tinypar.tpar" ||
                    (stripped.contains("tinypar") && stripped.endsWith(".tpar")) ->
                    TINY_PAR
                else -> null
            }
        }
    }
}

/**
 * Snapshot of installed TinyASR components under `filesDir/voice_models/tiny_asr_bn/`.
 */
data class TinyAsrAssetStatus(
    val isBengaliModelPresent: Boolean,
    val bengaliModelFile: File?,
    val bengaliModelBytes: Long,
    val isTinyParPresent: Boolean,
    val tinyParFile: File?,
    val tinyParBytes: Long,
    val isVadPresent: Boolean,
    val vadFile: File?,
    val vadBytes: Long,
    val totalBytes: Long
) {
    /** Both the core Bengali `.tzf` model and separate `silero_vad.onnx` are required by API v10. */
    val areRequiredModelsPresent: Boolean
        get() = isBengaliModelPresent && isVadPresent

    fun missingRequiredLabels(): List<String> {
        val missing = mutableListOf<String>()
        if (!isBengaliModelPresent) missing.add("bn.tzf")
        if (!isVadPresent) missing.add("silero_vad.onnx")
        return missing
    }
}

/**
 * Progress states emitted per component by [TinyAsrModelDownloader].
 */
sealed class ComponentDownloadState {
    data object Idle : ComponentDownloadState()
    data object Connecting : ComponentDownloadState()
    data class Downloading(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val percent: Int
    ) : ComponentDownloadState()

    data object Verifying : ComponentDownloadState()
    data object Completed : ComponentDownloadState()
    data class Error(val message: String) : ComponentDownloadState()
}

/**
 * Terminal outcome returned by [TinyAsrModelDownloader.downloadComponent].
 */
sealed class DownloadResult {
    data class Success(val component: TinyAsrAssetComponent, val installedFile: File) : DownloadResult()
    data object Cancelled : DownloadResult()
    data class Failed(val userMessage: String, val isRetryable: Boolean) : DownloadResult()
}
