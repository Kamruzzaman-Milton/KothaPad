package com.example.engine.voicejournal

import java.io.File

/**
 * Supported transcription engines for the standalone batch voice-journaling subsystem.
 */
enum class VoiceJournalEngineType(
    val displayName: String,
    val badge: String,
    val shortPillLabel: String,
    val supportsAutoEnglishBengaliSwitch: Boolean,
    val description: String
) {
    SHERPA_ZIPFORMER_BN(
        displayName = "Zipformer BN",
        badge = "Offline • Fast",
        shortPillLabel = "Zipformer",
        supportsAutoEnglishBengaliSwitch = false,
        description = "Bengali-focused offline neural model optimized for fast transcription."
    ),
    TINY_ASR_BN(
        displayName = "TinyASR BN",
        badge = "Offline • Accurate",
        shortPillLabel = "TinyASR",
        supportsAutoEnglishBengaliSwitch = false,
        description = "Bengali (Auto-Punctuation & Paragraphs)"
    ),
    GEMINI_API(
        displayName = "Gemini API",
        badge = "Cloud • Mixed BN/EN",
        shortPillLabel = "Gemini",
        supportsAutoEnglishBengaliSwitch = true,
        description = "Cloud transcription supporting Bengali and English code-switching."
    );

    companion object {
        fun fromName(name: String?): VoiceJournalEngineType {
            if (name.isNullOrBlank()) return SHERPA_ZIPFORMER_BN
            val normalized = name.trim().uppercase()
            if (normalized == "QWEN3_ASR_BN") return SHERPA_ZIPFORMER_BN
            if (normalized == "TINY-ASR-BN" || normalized == "TINY_ASR_BN") return TINY_ASR_BN
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) }
                ?: SHERPA_ZIPFORMER_BN
        }
    }
}

/**
 * Readiness status reported by an individual [TranscriptionEngine].
 */
sealed class EngineReadinessStatus {
    data object Ready : EngineReadinessStatus()
    data class MissingModel(val reason: String) : EngineReadinessStatus()
    data object MissingApiKey : EngineReadinessStatus()
    data class MissingRuntime(val reason: String) : EngineReadinessStatus()
    data class LowMemoryWarning(val availableMb: Long, val requiredMb: Long) : EngineReadinessStatus()
}

/**
 * Unidirectional state model for the batch voice-journaling workflow.
 */
sealed class VoiceJournalState {
    data object Idle : VoiceJournalState()
    data class Recording(
        val elapsedMs: Long,
        val engineType: VoiceJournalEngineType
    ) : VoiceJournalState()

    data class Paused(
        val elapsedMs: Long,
        val engineType: VoiceJournalEngineType
    ) : VoiceJournalState()

    data class Trimming(
        val originalDurationMs: Long
    ) : VoiceJournalState()

    data class Transcribing(
        val engineType: VoiceJournalEngineType,
        val progressFraction: Float?,
        val statusMessage: String
    ) : VoiceJournalState()

    data class QueuedOffline(
        val pendingCount: Int,
        val lastError: String?
    ) : VoiceJournalState()

    data class Error(
        val message: String,
        val recoverable: Boolean,
        val cachedAudioPath: String?
    ) : VoiceJournalState()
}

/**
 * Input payload passed to a [TranscriptionEngine] for batch transcription.
 */
data class TranscriptionInput(
    val audioFile: File,
    val durationMs: Long,
    val languageHint: String = "bn",
    val engineType: VoiceJournalEngineType
)

/**
 * Normalized output produced by a [TranscriptionEngine].
 */
data class TranscriptionResult(
    val rawText: String,
    val engineType: VoiceJournalEngineType,
    val processingDurationMs: Long,
    val detectedLanguage: String? = null,
    val warnings: List<String> = emptyList()
)
