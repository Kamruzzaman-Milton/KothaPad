package com.example.engine.voicejournal

import android.content.Context
import android.util.Log
import com.example.data.model.Note
import com.example.data.preferences.PreferencesManager
import com.example.engine.pipeline.PipelineContext
import com.example.engine.pipeline.SpacingPipelineStep
import com.example.engine.pipeline.TextPipeline
import com.example.engine.voicejournal.audio.SilenceTrimConfig
import com.example.engine.voicejournal.audio.SilenceTrimmer
import com.example.engine.voicejournal.audio.TrimFailure
import com.example.engine.voicejournal.audio.VoiceJournalFileManager
import com.example.engine.voicejournal.audio.VoiceJournalRecorder
import com.example.engine.voicejournal.gemini.GeminiApiException
import com.example.engine.voicejournal.queue.PendingTranscriptionQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Result payload emitted when a batch voice journal session finishes transcription
 * and needs to be inserted into its originating note.
 */
data class VoiceJournalTranscriptEvent(
    val targetNoteId: Long,
    val savedCursorOffset: Int,
    val formattedText: String,
    val engineType: VoiceJournalEngineType,
    val sessionId: String,
    val deleteAudioAfterSave: Boolean
)

/**
 * Orchestrates the complete standalone batch voice-journaling lifecycle:
 * `Idle -> Recording -> (Paused) -> Trimming -> Transcribing -> Idle / QueuedOffline / Error`.
 *
 * Invariants:
 * - Never touches [com.example.engine.dictation.SpeechSupervisor].
 * - Always bypasses `SpokenCommandsPipelineStep` when normalizing batch transcripts
 *   (runs only [SpacingPipelineStep] + clean whitespace normalization).
 * - Protects recording, trimming, and transcription under [VoiceJournalForegroundService].
 */
class VoiceJournalCoordinator(
    context: Context,
    private val recorder: VoiceJournalRecorder,
    private val engineRegistry: VoiceJournalEngineRegistry,
    private val fileManager: VoiceJournalFileManager,
    private val preferencesManager: PreferencesManager,
    private val pendingQueue: PendingTranscriptionQueue,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext

    private val _state = MutableStateFlow<VoiceJournalState>(VoiceJournalState.Idle)
    val state: StateFlow<VoiceJournalState> = _state.asStateFlow()

    val audioLevelRms: StateFlow<Float> = recorder.audioLevelRms
    val elapsedMs: StateFlow<Long> = recorder.elapsedRecordingMs

    private val _transcriptEvents = MutableSharedFlow<VoiceJournalTranscriptEvent>(extraBufferCapacity = 4)
    val transcriptEvents: SharedFlow<VoiceJournalTranscriptEvent> = _transcriptEvents.asSharedFlow()

    private val _backgroundNoteUpdated = MutableSharedFlow<Note>(extraBufferCapacity = 4)
    val backgroundNoteUpdated: SharedFlow<Note> = _backgroundNoteUpdated.asSharedFlow()

    private val _statusToastEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val statusToastEvents: SharedFlow<String> = _statusToastEvents.asSharedFlow()

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeEngineType: VoiceJournalEngineType = VoiceJournalEngineType.SHERPA_ZIPFORMER_BN

    @Volatile
    private var activeTargetNoteId: Long = -1L

    @Volatile
    private var activeCursorOffset: Int = 0

    @Volatile
    private var lastElapsedMs: Long = 0L

    private var elapsedCollectorJob: Job? = null
    private var processingJob: Job? = null

    init {
        scope.launch(Dispatchers.IO) {
            pendingQueue.ensureLoaded()
        }
    }

    val isActive: Boolean
        get() = when (_state.value) {
            is VoiceJournalState.Recording,
            is VoiceJournalState.Paused,
            is VoiceJournalState.Trimming,
            is VoiceJournalState.Transcribing -> true
            else -> false
        }

    val isRecordingOrPaused: Boolean
        get() = _state.value is VoiceJournalState.Recording || _state.value is VoiceJournalState.Paused

    /**
     * Starts a new batch recording session targeting [targetNoteId] at [cursorOffset].
     */
    fun startRecording(
        targetNoteId: Long,
        cursorOffset: Int,
        isLiveDictationActive: Boolean
    ): Result<Unit> {
        if (isLiveDictationActive) {
            val msg = "Stop live dictation first"
            _statusToastEvents.tryEmit(msg)
            return Result.failure(IllegalStateException(msg))
        }

        if (isActive) {
            return Result.failure(IllegalStateException("Voice journal session is already active."))
        }

        val engineType = engineRegistry.selectedEngineType.value
        val sessionId = fileManager.generateSessionId()
        val startResult = recorder.start(sessionId)
        if (startResult.isFailure) {
            val message = startResult.exceptionOrNull()?.message ?: "Could not start voice journal recording."
            _state.value = VoiceJournalState.Error(
                message = message,
                recoverable = true,
                cachedAudioPath = null
            )
            return Result.failure(startResult.exceptionOrNull() ?: IllegalStateException(message))
        }

        activeSessionId = sessionId
        activeEngineType = engineType
        activeTargetNoteId = targetNoteId
        activeCursorOffset = cursorOffset.coerceAtLeast(0)
        lastElapsedMs = 0L

        _state.value = VoiceJournalState.Recording(elapsedMs = 0L, engineType = engineType)
        attachCancelCallback()
        VoiceJournalForegroundService.startRecording(appContext, engineType)

        elapsedCollectorJob?.cancel()
        elapsedCollectorJob = scope.launch {
            recorder.elapsedRecordingMs.collect { ms ->
                lastElapsedMs = ms
                when (val cur = _state.value) {
                    is VoiceJournalState.Recording -> _state.value = cur.copy(elapsedMs = ms)
                    is VoiceJournalState.Paused -> _state.value = cur.copy(elapsedMs = ms)
                    else -> {}
                }
            }
        }

        return Result.success(Unit)
    }

    fun pauseRecording() {
        val current = _state.value
        if (current !is VoiceJournalState.Recording) return
        recorder.pause()
        _state.value = VoiceJournalState.Paused(
            elapsedMs = lastElapsedMs,
            engineType = activeEngineType
        )
        VoiceJournalForegroundService.updatePhase(
            appContext,
            VoiceJournalForegroundService.PHASE_PAUSED,
            activeEngineType,
            "Voice journal paused"
        )
    }

    fun resumeRecording() {
        val current = _state.value
        if (current !is VoiceJournalState.Paused) return
        recorder.resume()
        _state.value = VoiceJournalState.Recording(
            elapsedMs = lastElapsedMs,
            engineType = activeEngineType
        )
        VoiceJournalForegroundService.updatePhase(
            appContext,
            VoiceJournalForegroundService.PHASE_RECORDING,
            activeEngineType,
            "Recording voice journal…"
        )
    }

    /**
     * Stops active capture, runs streaming silence trimming, and transcribes with the active engine.
     */
    fun stopAndTranscribe() {
        val current = _state.value
        if (current !is VoiceJournalState.Recording && current !is VoiceJournalState.Paused) {
            return
        }

        val sessionId = activeSessionId ?: fileManager.generateSessionId()
        val engineType = activeEngineType
        val targetNoteId = activeTargetNoteId
        val cursorOffset = activeCursorOffset
        val recordedElapsed = lastElapsedMs

        elapsedCollectorJob?.cancel()
        elapsedCollectorJob = null

        processingJob?.cancel()
        processingJob = scope.launch {
            try {
                _state.value = VoiceJournalState.Trimming(originalDurationMs = recordedElapsed)
                VoiceJournalForegroundService.startTrimming(appContext, engineType)

                val recordedWav = recorder.stop()
                if (recordedWav == null || !recordedWav.exists() || recordedWav.length() == 0L) {
                    finishWithError(
                        message = "No audio was captured. Try recording again.",
                        recoverable = true,
                        cachedAudioPath = null
                    )
                    return@launch
                }

                // Step 1: Streaming silence trim (or zero-cut wrap when disabled)
                val trimEnabled = preferencesManager.vjSilenceTrimEnabled.first()
                val minSilenceMs = preferencesManager.vjMinSilenceMs.first()
                val keepPaddingMs = preferencesManager.vjKeepPaddingMs.first()
                val rmsThreshold = preferencesManager.vjRmsThreshold.first()
                val trimmedFile = fileManager.createTrimmedWavFile(sessionId)

                val trimResult = SilenceTrimmer.trim(
                    inputFile = recordedWav,
                    outputWavFile = trimmedFile,
                    config = SilenceTrimConfig(
                        enabled = trimEnabled,
                        minSilenceMs = minSilenceMs,
                        keepPaddingMs = keepPaddingMs,
                        rmsThreshold = rmsThreshold,
                        sampleRateHz = recorder.lastSampleRateHz
                    )
                )

                val trimmedInfo = trimResult.getOrElse { err ->
                    when (err) {
                        is TrimFailure.NoSpeechDetected -> {
                            fileManager.cleanupSessionFiles(sessionId)
                            finishWithError(
                                message = "No speech detected in recording.",
                                recoverable = true,
                                cachedAudioPath = null
                            )
                        }
                        else -> {
                            finishWithError(
                                message = err.message ?: "Failed to prepare audio for transcription.",
                                recoverable = true,
                                cachedAudioPath = recordedWav.absolutePath
                            )
                        }
                    }
                    return@launch
                }

                // Step 2: Check engine readiness before invoking transcribe
                val engine = engineRegistry.getEngine(engineType)
                val readiness = engine.checkReadiness()
                val readinessError = when (readiness) {
                    is EngineReadinessStatus.Ready -> null
                    is EngineReadinessStatus.MissingApiKey ->
                        "Gemini API key not configured. Add it in Settings."
                    is EngineReadinessStatus.MissingModel -> readiness.reason
                    is EngineReadinessStatus.MissingRuntime -> readiness.reason
                    is EngineReadinessStatus.LowMemoryWarning -> null // Allow attempt with notice
                }
                if (readinessError != null) {
                    finishWithError(
                        message = readinessError,
                        recoverable = true,
                        cachedAudioPath = trimmedInfo.outputWavFile.absolutePath
                    )
                    return@launch
                }

                val startMessage = when (readiness) {
                    is EngineReadinessStatus.LowMemoryWarning ->
                        "Low memory (${readiness.availableMb} MB free). Transcribing carefully…"
                    else -> "Transcribing with ${engineType.displayName}…"
                }

                _state.value = VoiceJournalState.Transcribing(
                    engineType = engineType,
                    progressFraction = null,
                    statusMessage = startMessage
                )
                VoiceJournalForegroundService.startTranscribing(appContext, engineType, startMessage)

                engineRegistry.markTranscriptionActive(engine)
                val transcribeResult = try {
                    engine.transcribe(
                        input = TranscriptionInput(
                            audioFile = trimmedInfo.outputWavFile,
                            durationMs = trimmedInfo.trimmedDurationMs,
                            languageHint = "bn",
                            engineType = engineType
                        ),
                        onProgress = { progress, message ->
                            _state.value = VoiceJournalState.Transcribing(
                                engineType = engineType,
                                progressFraction = progress,
                                statusMessage = message
                            )
                        }
                    )
                } finally {
                    engineRegistry.markTranscriptionActive(null)
                }

                val deleteAfterSuccess = preferencesManager.vjDeleteAudioAfterSuccess.first()
                val autoRetryOffline = preferencesManager.vjAutoRetryOffline.first()

                transcribeResult.onSuccess { result ->
                    val cleanedText = normalizeBatchTranscript(result.rawText)
                    if (cleanedText.isBlank()) {
                        if (deleteAfterSuccess) {
                            fileManager.cleanupSessionFiles(sessionId)
                        }
                        finishToIdle("No speech text was returned by ${engineType.displayName}.")
                    } else {
                        _transcriptEvents.emit(
                            VoiceJournalTranscriptEvent(
                                targetNoteId = targetNoteId,
                                savedCursorOffset = cursorOffset,
                                formattedText = cleanedText,
                                engineType = engineType,
                                sessionId = sessionId,
                                deleteAudioAfterSave = deleteAfterSuccess
                            )
                        )
                        finishToIdle()
                    }
                }.onFailure { err ->
                    val retryableGeminiFailure = engineType == VoiceJournalEngineType.GEMINI_API &&
                        autoRetryOffline &&
                        ((err is GeminiApiException && err.isRetryable) || err is IOException)

                    if (retryableGeminiFailure) {
                        val moved = fileManager.moveToOfflineQueue(trimmedInfo.outputWavFile, sessionId)
                        moved.onSuccess { queuedFile ->
                            pendingQueue.enqueue(
                                targetNoteId = targetNoteId,
                                audioFile = queuedFile,
                                engineType = engineType,
                                durationMs = trimmedInfo.trimmedDurationMs,
                                lastError = err.message
                            )
                            fileManager.cleanupSessionFiles(sessionId)
                            pendingQueue.scheduleWorker(appContext)
                            val count = pendingQueue.pendingCountFlow.value
                            clearForegroundService()
                            _state.value = VoiceJournalState.QueuedOffline(
                                pendingCount = count,
                                lastError = err.message
                            )
                            _statusToastEvents.tryEmit(
                                "Offline/rate-limited — saved to queue and will auto-retry."
                            )
                        }.onFailure { moveErr ->
                            finishWithError(
                                message = err.message ?: moveErr.message ?: "Transcription failed.",
                                recoverable = true,
                                cachedAudioPath = trimmedInfo.outputWavFile.absolutePath
                            )
                        }
                    } else {
                        finishWithError(
                            message = err.message ?: "Transcription failed.",
                            recoverable = true,
                            cachedAudioPath = trimmedInfo.outputWavFile.absolutePath
                        )
                    }
                }
            } catch (_: CancellationException) {
                finishToIdle("Voice journal cancelled.")
            } catch (e: Exception) {
                Log.w(TAG, "Unexpected error in voice journal flow", e)
                finishWithError(
                    message = e.message ?: "Unexpected error during voice journaling.",
                    recoverable = true,
                    cachedAudioPath = null
                )
            }
        }
    }

    /**
     * Cancels any active recording, trimming, or transcription session and cleans transient cache.
     */
    fun cancelActive() {
        elapsedCollectorJob?.cancel()
        elapsedCollectorJob = null
        processingJob?.cancel()
        processingJob = null

        engineRegistry.cancelActive()
        recorder.cancel()

        val sid = activeSessionId
        if (!sid.isNullOrBlank()) {
            scope.launch(Dispatchers.IO) {
                fileManager.cleanupSessionFiles(sid)
            }
        }
        activeSessionId = null
        clearForegroundService()
        _state.value = VoiceJournalState.Idle
    }

    /**
     * Retries transcribing a cached audio file from an earlier recoverable [VoiceJournalState.Error].
     */
    fun retryCachedAudio(cachedAudioPath: String, targetNoteId: Long, cursorOffset: Int) {
        if (isActive) return
        val file = File(cachedAudioPath)
        if (!file.exists() || file.length() == 0L) {
            _statusToastEvents.tryEmit("Cached audio file is no longer available.")
            _state.value = VoiceJournalState.Idle
            return
        }

        val engineType = engineRegistry.selectedEngineType.value
        val sessionId = fileManager.generateSessionId()
        activeSessionId = sessionId
        activeEngineType = engineType
        activeTargetNoteId = targetNoteId
        activeCursorOffset = cursorOffset.coerceAtLeast(0)

        attachCancelCallback()
        processingJob = scope.launch {
            try {
                val engine = engineRegistry.getEngine(engineType)
                val readiness = engine.checkReadiness()
                when (readiness) {
                    is EngineReadinessStatus.MissingApiKey -> {
                        finishWithError("Gemini API key not configured.", true, cachedAudioPath)
                        return@launch
                    }
                    is EngineReadinessStatus.MissingModel -> {
                        finishWithError(readiness.reason, true, cachedAudioPath)
                        return@launch
                    }
                    is EngineReadinessStatus.MissingRuntime -> {
                        finishWithError(readiness.reason, true, cachedAudioPath)
                        return@launch
                    }
                    else -> {}
                }

                _state.value = VoiceJournalState.Transcribing(
                    engineType = engineType,
                    progressFraction = null,
                    statusMessage = "Retrying with ${engineType.displayName}…"
                )
                VoiceJournalForegroundService.startTranscribing(appContext, engineType)

                engineRegistry.markTranscriptionActive(engine)
                val result = try {
                    engine.transcribe(
                        input = TranscriptionInput(
                            audioFile = file,
                            durationMs = 0L,
                            languageHint = "bn",
                            engineType = engineType
                        ),
                        onProgress = { progress, message ->
                            _state.value = VoiceJournalState.Transcribing(engineType, progress, message)
                        }
                    )
                } finally {
                    engineRegistry.markTranscriptionActive(null)
                }

                val deleteAfterSuccess = preferencesManager.vjDeleteAudioAfterSuccess.first()
                result.onSuccess { res ->
                    val cleaned = normalizeBatchTranscript(res.rawText)
                    if (cleaned.isNotBlank()) {
                        _transcriptEvents.emit(
                            VoiceJournalTranscriptEvent(
                                targetNoteId = targetNoteId,
                                savedCursorOffset = cursorOffset,
                                formattedText = cleaned,
                                engineType = engineType,
                                sessionId = sessionId,
                                deleteAudioAfterSave = deleteAfterSuccess
                            )
                        )
                    }
                    if (deleteAfterSuccess) {
                        runCatching { file.delete() }
                    }
                    finishToIdle()
                }.onFailure { err ->
                    finishWithError(err.message ?: "Retry failed.", true, cachedAudioPath)
                }
            } catch (_: CancellationException) {
                finishToIdle("Retry cancelled.")
            }
        }
    }

    /**
     * Called after the ViewModel confirms database persistence of a transcript.
     */
    fun confirmTranscriptSaved(sessionId: String, deleteAudioAfterSuccess: Boolean) {
        if (!deleteAudioAfterSuccess) return
        scope.launch(Dispatchers.IO) {
            fileManager.cleanupSessionFiles(sessionId)
        }
    }

    fun dismissNonActiveState() {
        val cur = _state.value
        if (cur is VoiceJournalState.Error || cur is VoiceJournalState.QueuedOffline) {
            _state.value = VoiceJournalState.Idle
        }
    }

    fun notifyBackgroundNoteUpdated(note: Note) {
        _backgroundNoteUpdated.tryEmit(note)
    }

    /**
     * Safe cleanup invoked under memory pressure — never interrupts active recording or transcription.
     */
    fun release() {
        if (!isActive) {
            elapsedCollectorJob?.cancel()
            elapsedCollectorJob = null
            VoiceJournalForegroundService.cancelCallback = null
        }
    }

    /**
     * Runs ONLY [SpacingPipelineStep] + clean whitespace normalization.
     * Explicitly bypasses `SpokenCommandsPipelineStep` so dictated phrases like
     * "delete last word" or "stop dictation" are preserved literally in journal entries.
     */
    suspend fun normalizeBatchTranscript(rawText: String, languageCode: String = "bn-BD"): String =
        withContext(Dispatchers.Default) {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return@withContext ""
            val spacingOnly = TextPipeline(listOf(SpacingPipelineStep(isEnabled = true)))
            val spaced = spacingOnly.execute(
                rawText = trimmed,
                context = PipelineContext(
                    languageCode = languageCode,
                    precedingText = "",
                    activeCommands = emptyList()
                )
            )
            spaced
                .replace(Regex("[ \\t]+\\n"), "\n")
                .replace(Regex("\\n{3,}"), "\n\n")
                .trim()
        }

    private fun attachCancelCallback() {
        VoiceJournalForegroundService.cancelCallback = {
            cancelActive()
        }
    }

    private fun clearForegroundService() {
        VoiceJournalForegroundService.cancelCallback = null
        VoiceJournalForegroundService.stop(appContext)
    }

    private fun finishToIdle(toastMessage: String? = null) {
        activeSessionId = null
        clearForegroundService()
        _state.value = VoiceJournalState.Idle
        if (!toastMessage.isNullOrBlank()) {
            _statusToastEvents.tryEmit(toastMessage)
        }
    }

    private fun finishWithError(
        message: String,
        recoverable: Boolean,
        cachedAudioPath: String?
    ) {
        clearForegroundService()
        _state.value = VoiceJournalState.Error(
            message = message,
            recoverable = recoverable,
            cachedAudioPath = cachedAudioPath
        )
    }

    companion object {
        private const val TAG = "VoiceJournalCoordinator"

        fun formatElapsed(ms: Long): String {
            val totalSec = (ms.coerceAtLeast(0L) / 1000L)
            val min = totalSec / 60L
            val sec = totalSec % 60L
            return String.format("%02d:%02d", min, sec)
        }
    }
}
