package com.example.engine.voicejournal.qwen

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.example.engine.voicejournal.EngineReadinessStatus
import com.example.engine.voicejournal.ModelAssetManager
import com.example.engine.voicejournal.TranscriptionEngine
import com.example.engine.voicejournal.TranscriptionInput
import com.example.engine.voicejournal.TranscriptionResult
import com.example.engine.voicejournal.VoiceJournalEngineType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext

/**
 * Offline Engine #2: **Qwen3-ASR 0.6B Bangla** (~811 MB quantized/weights).
 *
 * Tuned for mid-range 8 GB RAM ARM64 devices running CPU inference:
 * - Pre-flight free RAM safety check (>= 1400 MB) to avoid LMK kills / OOM crashes.
 * - Dynamic CPU thread selection (caps safely at 4 threads on octa-core ARM64 chips).
 * - Dedicated single-threaded inference executor for native thread affinity.
 * - Overlapping-window streaming chunking (25 s chunks with 2 s overlap) merged via
 *   [Qwen3AudioHelpers.mergeOverlappingTranscripts].
 * - Honest readiness reporting when no native Qwen3 runtime backend is linked yet.
 */
class Qwen3AsrBanglaEngine(
    context: Context,
    private val modelAssetManager: ModelAssetManager,
    private val backendProvider: () -> Qwen3RuntimeBackend? = { Qwen3BackendResolver.resolve() }
) : TranscriptionEngine {

    override val engineType: VoiceJournalEngineType = VoiceJournalEngineType.QWEN3_ASR_BN

    private val appContext = context.applicationContext
    private val engineMutex = Mutex()
    private val inferenceExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "KothaPad-Qwen3-ASR").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val inferenceDispatcher = inferenceExecutor.asCoroutineDispatcher()

    @Volatile
    private var isCancelled: Boolean = false

    @Volatile
    private var loadedBackend: Qwen3RuntimeBackend? = null

    @Volatile
    private var loadedModelDirPath: String? = null

    init {
        modelAssetManager.registerReleaseHook(engineType) {
            releaseInternal()
        }
    }

    override suspend fun checkReadiness(): EngineReadinessStatus {
        val backend = backendProvider()
        if (backend == null || !backend.isRuntimeAvailable()) {
            return EngineReadinessStatus.MissingRuntime(
                "No native Qwen3-ASR runtime backend is linked in this build yet. " +
                    "Add an ONNX Runtime, GGML, or LiteRT wrapper implementing Qwen3RuntimeBackend " +
                    "and register it via Qwen3BackendResolver."
            )
        }

        val modelInfo = modelAssetManager.inspectModel(engineType)
        if (!modelInfo.isValid) {
            return EngineReadinessStatus.MissingModel(
                modelInfo.validationError
                    ?: "Import Qwen3-ASR 0.6B Bangla model files into voice_models/qwen3_asr_bn/."
            )
        }

        val availableMb = queryAvailableRamMb()
        if (availableMb in 1L until MIN_REQUIRED_RAM_MB) {
            return EngineReadinessStatus.LowMemoryWarning(
                availableMb = availableMb,
                requiredMb = MIN_REQUIRED_RAM_MB
            )
        }

        return EngineReadinessStatus.Ready
    }

    override suspend fun transcribe(
        input: TranscriptionInput,
        onProgress: (Float?, String) -> Unit
    ): Result<TranscriptionResult> {
        isCancelled = false
        val startTimeMs = System.currentTimeMillis()

        val readiness = checkReadiness()
        if (readiness is EngineReadinessStatus.MissingRuntime) {
            return Result.failure(IllegalStateException(readiness.reason))
        }
        if (readiness is EngineReadinessStatus.MissingModel) {
            return Result.failure(IllegalStateException(readiness.reason))
        }

        val warnings = mutableListOf<String>()
        if (readiness is EngineReadinessStatus.LowMemoryWarning) {
            warnings.add(
                "Low available memory (${readiness.availableMb} MB free, " +
                    "${readiness.requiredMb} MB recommended)."
            )
            return Result.failure(
                IllegalStateException(
                    "Not enough free RAM to safely load Qwen3-ASR BN " +
                        "(${readiness.availableMb} MB available, ${readiness.requiredMb} MB required). " +
                        "Close background apps or switch to Zipformer BN."
                )
            )
        }

        val backend = backendProvider()
            ?: return Result.failure(IllegalStateException("Qwen3-ASR runtime backend is unavailable."))

        val modelDir = modelAssetManager.getModelDir(engineType)
        val numThreads = selectOptimalThreadCount()
        val config = Qwen3InferenceConfig(
            numThreads = numThreads,
            maxNewTokens = DEFAULT_MAX_NEW_TOKENS,
            languageHint = input.languageHint.ifBlank { "bn" },
            chunkDurationSec = DEFAULT_CHUNK_DURATION_SEC,
            overlapSec = DEFAULT_OVERLAP_SEC
        )

        return engineMutex.withLock {
            try {
                onProgress(0.02f, "Loading Qwen3-ASR BN model…")

                val loadResult = ensureModelLoaded(backend, modelDir, config)
                if (loadResult.isFailure) {
                    return@withLock Result.failure(
                        loadResult.exceptionOrNull()
                            ?: IllegalStateException("Failed to load Qwen3-ASR BN model.")
                    )
                }

                var mergedTranscript = ""
                var completedChunks = 0

                val readResult = WavChunkReader.readOverlappingChunks(
                    audioFile = input.audioFile,
                    chunkDurationSec = config.chunkDurationSec,
                    overlapSec = config.overlapSec
                ) { chunkIndex, totalChunks, samples, sampleRateHz ->
                    coroutineContext.ensureActive()
                    if (isCancelled) throw CancellationException("Qwen3-ASR transcription cancelled.")

                    val segmentNumber = chunkIndex + 1
                    onProgress(
                        (chunkIndex.toFloat() / totalChunks.toFloat()).coerceIn(0.05f, 0.98f),
                        "Transcribing segment $segmentNumber of $totalChunks…"
                    )

                    val chunkResult = withContext(inferenceDispatcher) {
                        backend.transcribeChunk(samples, sampleRateHz, config.languageHint)
                    }

                    val chunkText = chunkResult.getOrElse { err ->
                        throw IllegalStateException(
                            "Failed transcribing segment $segmentNumber of $totalChunks: ${err.message}",
                            err
                        )
                    }

                    mergedTranscript = Qwen3AudioHelpers.mergeOverlappingTranscripts(
                        previous = mergedTranscript,
                        next = chunkText
                    )
                    completedChunks++

                    onProgress(
                        (completedChunks.toFloat() / totalChunks.toFloat()).coerceIn(0.05f, 0.99f),
                        "Transcribing segment $segmentNumber of $totalChunks…"
                    )
                }

                readResult.getOrElse { err ->
                    return@withLock Result.failure(err)
                }

                val cleaned = Qwen3AudioHelpers.cleanBengaliTranscript(mergedTranscript)
                val elapsedMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
                onProgress(1f, "Transcription complete.")

                Result.success(
                    TranscriptionResult(
                        rawText = cleaned,
                        engineType = engineType,
                        processingDurationMs = elapsedMs,
                        detectedLanguage = "bn",
                        warnings = warnings
                    )
                )
            } catch (ce: CancellationException) {
                Result.failure(ce)
            } catch (oom: OutOfMemoryError) {
                Log.e(TAG, "OutOfMemoryError during Qwen3-ASR inference", oom)
                unloadSafely()
                Result.failure(
                    OutOfMemoryError(
                        "Device ran out of memory while running Qwen3-ASR BN. " +
                            "Try closing other apps or switching to Zipformer BN."
                    )
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Qwen3-ASR transcription failed", t)
                Result.failure(
                    IllegalStateException(
                        t.message ?: "Qwen3-ASR BN transcription failed unexpectedly.",
                        t
                    )
                )
            }
        }
    }

    override fun cancel() {
        isCancelled = true
        runCatching { loadedBackend?.cancelCurrentChunk() }
    }

    override fun release() {
        isCancelled = true
        unloadSafely()
    }

    private suspend fun ensureModelLoaded(
        backend: Qwen3RuntimeBackend,
        modelDir: File,
        config: Qwen3InferenceConfig
    ): Result<Unit> {
        if (loadedBackend === backend && loadedModelDirPath == modelDir.canonicalPath) {
            return Result.success(Unit)
        }
        unloadSafely()
        return try {
            val result = withContext(inferenceDispatcher) {
                backend.loadModel(modelDir, config)
            }
            if (result.isSuccess) {
                loadedBackend = backend
                loadedModelDirPath = modelDir.canonicalPath
            }
            result
        } catch (oom: OutOfMemoryError) {
            unloadSafely()
            Result.failure(
                OutOfMemoryError(
                    "Insufficient RAM to load Qwen3-ASR BN weights (~0.8–1.2 GB required)."
                )
            )
        } catch (t: Throwable) {
            unloadSafely()
            Result.failure(t)
        }
    }

    private suspend fun releaseInternal() {
        engineMutex.withLock {
            unloadSafely()
        }
    }

    private fun unloadSafely() {
        val backend = loadedBackend
        loadedBackend = null
        loadedModelDirPath = null
        if (backend != null) {
            runCatching { backend.cancelCurrentChunk() }
            runCatching { backend.unloadModel() }
        }
    }

    private fun queryAvailableRamMb(): Long {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return Long.MAX_VALUE
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            memInfo.availMem / (1024L * 1024L)
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }

    companion object {
        private const val TAG = "Qwen3AsrBanglaEngine"
        const val MIN_REQUIRED_RAM_MB = 1400L
        const val DEFAULT_CHUNK_DURATION_SEC = 25
        const val DEFAULT_OVERLAP_SEC = 2
        const val DEFAULT_MAX_NEW_TOKENS = 512

        /**
         * Caps CPU inference threads conservatively so ARM64 performance cores run fast
         * without starving UI rendering or triggering aggressive thermal throttling.
         */
        fun selectOptimalThreadCount(
            availableProcessors: Int = Runtime.getRuntime().availableProcessors()
        ): Int {
            return when {
                availableProcessors >= 8 -> 4
                availableProcessors >= 6 -> 3
                availableProcessors >= 4 -> 2
                else -> 1
            }
        }
    }
}
