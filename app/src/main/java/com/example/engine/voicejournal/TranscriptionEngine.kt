package com.example.engine.voicejournal

/**
 * Unified contract implemented by all batch voice-journaling transcription engines
 * (on-device Sherpa Zipformer, on-device Qwen3-ASR, and cloud Gemini API).
 */
interface TranscriptionEngine {
    val engineType: VoiceJournalEngineType

    /**
     * Checks whether the engine runtime, model files, API credentials, and memory
     * budget are sufficient to run transcription.
     */
    suspend fun checkReadiness(): EngineReadinessStatus

    /**
     * Performs batch transcription of the given audio file.
     *
     * @param input Prepared audio file and metadata.
     * @param onProgress Optional callback reporting fractional progress (0f..1f or null if indeterminate)
     *                   and a user-facing status message.
     */
    suspend fun transcribe(
        input: TranscriptionInput,
        onProgress: (Float?, String) -> Unit
    ): Result<TranscriptionResult>

    /**
     * Requests cooperative cancellation of any in-flight transcription task.
     */
    fun cancel()

    /**
     * Releases any native handles, cached models, or network resources owned by the engine.
     */
    fun release()
}
