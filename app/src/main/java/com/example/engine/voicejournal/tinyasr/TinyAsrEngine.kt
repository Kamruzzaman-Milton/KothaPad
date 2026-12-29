package com.example.engine.voicejournal.tinyasr

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.example.data.preferences.PreferencesManager
import com.example.engine.voicejournal.EngineReadinessStatus
import com.example.engine.voicejournal.ModelAssetManager
import com.example.engine.voicejournal.TranscriptionEngine
import com.example.engine.voicejournal.TranscriptionInput
import com.example.engine.voicejournal.TranscriptionResult
import com.example.engine.voicejournal.VoiceJournalEngineType
import com.example.engine.voicejournal.audio.SilenceTrimmer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlin.math.min

/**
 * Offline Batch Engine: **Telegram TinyASR Bengali (`TINY_ASR_BN`)**.
 *
 * Uses KothaPad's crash-proof [TinyAsrNativeBridge] (wrapping upstream `dkaraush/tinyasr` C API v10)
 * with:
 * - Standalone Bengali INT4 `.tzf` model + separate `silero_vad.onnx` (required by API v10)
 * - Optional `tinypar.tpar` automatic paragraph-splitting model
 * - Full-context second-pass decoding (`beamSize = 4` by default for maximum Bengali accuracy)
 * - Lazy cached native handle invalidated automatically on file or setting changes
 * - Cooperative cancellation and safe mutex-guarded memory release
 */
class TinyAsrEngine(
    context: Context,
    private val modelAssetManager: ModelAssetManager,
    private val preferencesManager: PreferencesManager
) : TranscriptionEngine {

    private val appContext = context.applicationContext

    override val engineType: VoiceJournalEngineType = VoiceJournalEngineType.TINY_ASR_BN

    private val engineMutex = Mutex()
    private val isCancelled = AtomicBoolean(false)
    private val pendingRelease = AtomicBoolean(false)

    @Volatile
    private var nativeHandle: Long = 0L

    @Volatile
    private var loadedConfigFingerprint: String? = null

    init {
        modelAssetManager.registerReleaseHook(engineType) {
            releaseInternal()
        }
    }

    override suspend fun checkReadiness(): EngineReadinessStatus {
        // 1. Native runtime check (never throws, never crashes)
        when (val loadResult = TinyAsrNativeBridge.ensureLoaded()) {
            is RuntimeLoadResult.Unavailable -> {
                return EngineReadinessStatus.MissingRuntime(loadResult.reason)
            }
            is RuntimeLoadResult.Loaded -> Unit
        }

        // 2. Required model files check (bn.tzf + silero_vad.onnx)
        val status = modelAssetManager.getTinyAsrAssetStatus()
        if (!status.areRequiredModelsPresent) {
            val missing = status.missingRequiredLabels().joinToString(" and ")
            return EngineReadinessStatus.MissingModel(
                "Missing required TinyASR file(s): $missing."
            )
        }

        // 3. Available device memory check (INT4 weights ~40-46 MB, ~120 MB runtime peak)
        val availableMb = getAvailableMemoryMb()
        if (availableMb in 1L until LOW_MEMORY_THRESHOLD_MB) {
            return EngineReadinessStatus.LowMemoryWarning(
                availableMb = availableMb,
                requiredMb = LOW_MEMORY_THRESHOLD_MB
            )
        }

        return EngineReadinessStatus.Ready
    }

    override suspend fun transcribe(
        input: TranscriptionInput,
        onProgress: (Float?, String) -> Unit
    ): Result<TranscriptionResult> = withContext(Dispatchers.IO) {
        isCancelled.set(false)
        val startTimeMs = System.currentTimeMillis()

        when (val readiness = checkReadiness()) {
            is EngineReadinessStatus.MissingRuntime ->
                return@withContext Result.failure(IllegalStateException(readiness.reason))
            is EngineReadinessStatus.MissingModel ->
                return@withContext Result.failure(IllegalStateException(readiness.reason))
            is EngineReadinessStatus.MissingApiKey ->
                return@withContext Result.failure(IllegalStateException("Missing API key."))
            is EngineReadinessStatus.LowMemoryWarning -> {
                // Still usable with caution per TinyASR spec
                Log.w(
                    TAG,
                    "Low memory warning before TinyASR decode: ${readiness.availableMb} MB free"
                )
            }
            is EngineReadinessStatus.Ready -> Unit
        }

        if (!input.audioFile.exists() || input.audioFile.length() == 0L) {
            return@withContext Result.failure(
                IllegalArgumentException("Recorded audio file is missing or empty.")
            )
        }

        // Inspect RIFF/WAVE header safely (skips extra metadata chunks like LIST/INFO)
        val wavInfo = SilenceTrimmer.inspectAudioFile(input.audioFile, TARGET_SAMPLE_RATE_HZ)
        if (wavInfo.sampleRateHz != TARGET_SAMPLE_RATE_HZ) {
            return@withContext Result.failure(
                IllegalArgumentException(
                    "TinyASR requires 16,000 Hz audio (got ${wavInfo.sampleRateHz} Hz)."
                )
            )
        }
        if (wavInfo.channels != SilenceTrimmer.CHANNELS_MONO) {
            return@withContext Result.failure(
                IllegalArgumentException(
                    "TinyASR requires mono audio (got ${wavInfo.channels} channels)."
                )
            )
        }
        if (wavInfo.bitsPerSample != SilenceTrimmer.BITS_PER_SAMPLE_16 || wavInfo.dataSizeBytes <= 0L) {
            return@withContext Result.failure(
                IllegalArgumentException("Audio must be a non-empty 16-bit PCM WAV file.")
            )
        }

        val assetStatus = modelAssetManager.getTinyAsrAssetStatus()
        val bnFile = assetStatus.bengaliModelFile
        val vadFile = assetStatus.vadFile
        if (bnFile == null || vadFile == null) {
            val missing = assetStatus.missingRequiredLabels().joinToString(" and ")
            return@withContext Result.failure(
                IllegalStateException("Missing required TinyASR file(s): $missing.")
            )
        }

        val beamSize = preferencesManager.vjTinyAsrBeamSize.first()
        val enablePunctuation = preferencesManager.vjTinyAsrPunctuation.first()
        val autoParagraphPref = preferencesManager.vjTinyAsrAutoParagraph.first()
        val useInternalVad = preferencesManager.vjTinyAsrUseInternalVad.first()
        val threadsPref = preferencesManager.vjTinyAsrThreads.first()
        val resolvedThreads = if (threadsPref <= 0) {
            Runtime.getRuntime().availableProcessors().coerceIn(1, DEFAULT_MAX_AUTO_THREADS)
        } else {
            threadsPref.coerceIn(1, MAX_THREADS)
        }

        val effectiveTinyParFile = if (autoParagraphPref && assetStatus.isTinyParPresent) {
            assetStatus.tinyParFile
        } else {
            null
        }

        val configFingerprint = buildConfigFingerprint(
            bnFile = bnFile,
            vadFile = vadFile,
            tinyParFile = effectiveTinyParFile,
            useInternalVad = useInternalVad,
            threads = resolvedThreads
        )

        engineMutex.withLock {
            var pcmBuffer: FloatArray? = null
            try {
                coroutineContext.ensureActive()
                if (isCancelled.get()) {
                    throw CancellationException("TinyASR BN transcription cancelled.")
                }

                // Lazily initialize or rebuild cached handle if model files or settings changed
                if (nativeHandle == 0L || loadedConfigFingerprint != configFingerprint) {
                    onProgress(0.03f, "Loading TinyASR BN…")
                    destroyHandleLocked()
                    val createdHandle = TinyAsrNativeBridge.createHandle(
                        modelPath = bnFile.absolutePath,
                        tinyParPath = effectiveTinyParFile?.absolutePath,
                        vadPath = vadFile.absolutePath,
                        languageCode = BENGALI_LANGUAGE_CODE,
                        numThreads = resolvedThreads
                    )
                    if (createdHandle == 0L) {
                        return@withLock Result.failure(
                            IllegalStateException("Failed to initialize TinyASR BN native handle.")
                        )
                    }
                    nativeHandle = createdHandle
                    loadedConfigFingerprint = configFingerprint
                }

                coroutineContext.ensureActive()
                if (isCancelled.get()) {
                    throw CancellationException("TinyASR BN transcription cancelled.")
                }

                onProgress(0.08f, "Preparing audio for TinyASR BN…")
                pcmBuffer = readWavToNormalizedFloatArray(
                    file = input.audioFile,
                    dataOffsetBytes = wavInfo.dataOffsetBytes,
                    dataSizeBytes = wavInfo.dataSizeBytes
                )

                coroutineContext.ensureActive()
                if (isCancelled.get()) {
                    throw CancellationException("TinyASR BN transcription cancelled.")
                }

                val decodeStatusMessage = "Decoding with TinyASR (2nd pass, beam $beamSize)…"
                onProgress(0.12f, decodeStatusMessage)

                val activeHandle = nativeHandle
                val rawTranscript = TinyAsrNativeBridge.transcribePcm(
                    handle = activeHandle,
                    pcmSamples = pcmBuffer,
                    sampleRate = TARGET_SAMPLE_RATE_HZ,
                    beamSize = beamSize,
                    enablePunctuation = enablePunctuation,
                    enableParagraphSplit = effectiveTinyParFile != null,
                    enableVad = useInternalVad,
                    progressCallback = object : TinyAsrProgressCallback {
                        override fun onProgress(progressFraction: Float, statusMessage: String) {
                            val clamped = progressFraction.coerceIn(0f, 1f)
                            val mapped = (0.12f + clamped * 0.80f).coerceIn(0.12f, 0.92f)
                            val label = if (statusMessage.isNotBlank()) {
                                statusMessage
                            } else {
                                decodeStatusMessage
                            }
                            onProgress(mapped, label)
                        }
                    }
                )

                coroutineContext.ensureActive()
                if (isCancelled.get()) {
                    throw CancellationException("TinyASR BN transcription cancelled.")
                }

                if (effectiveTinyParFile != null && rawTranscript.isNotBlank()) {
                    onProgress(0.95f, "Formatting paragraphs…")
                }

                val cleaned = cleanTinyAsrTranscript(rawTranscript)
                val elapsedMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
                onProgress(1f, "Transcription complete.")

                Result.success(
                    TranscriptionResult(
                        rawText = cleaned,
                        engineType = engineType,
                        processingDurationMs = elapsedMs,
                        detectedLanguage = BENGALI_LANGUAGE_CODE
                    )
                )
            } catch (ce: CancellationException) {
                Result.failure(ce)
            } catch (oom: OutOfMemoryError) {
                Log.e(TAG, "Out of memory during TinyASR BN transcription", oom)
                destroyHandleLocked()
                Result.failure(
                    IllegalStateException(
                        "Not enough memory to decode this recording with TinyASR BN. Try a shorter note or Zipformer BN.",
                        oom
                    )
                )
            } catch (t: Throwable) {
                Log.e(TAG, "TinyASR BN transcription failed", t)
                Result.failure(
                    IllegalStateException(
                        t.message ?: "TinyASR BN transcription failed unexpectedly.",
                        t
                    )
                )
            } finally {
                pcmBuffer = null
                if (pendingRelease.getAndSet(false)) {
                    destroyHandleLocked()
                }
            }
        }
    }

    override fun cancel() {
        isCancelled.set(true)
        val handle = nativeHandle
        if (handle != 0L) {
            runCatching { TinyAsrNativeBridge.cancel(handle) }
        }
    }

    override fun release() {
        isCancelled.set(true)
        val handle = nativeHandle
        if (handle != 0L) {
            runCatching { TinyAsrNativeBridge.cancel(handle) }
        }
        if (engineMutex.tryLock()) {
            try {
                destroyHandleLocked()
            } finally {
                engineMutex.unlock()
            }
        } else {
            // Defer native destroy until in-flight decode releases the mutex to avoid deadlock/UAF
            pendingRelease.set(true)
        }
    }

    private suspend fun releaseInternal() {
        isCancelled.set(true)
        val handle = nativeHandle
        if (handle != 0L) {
            runCatching { TinyAsrNativeBridge.cancel(handle) }
        }
        engineMutex.withLock {
            pendingRelease.set(false)
            destroyHandleLocked()
        }
    }

    private fun destroyHandleLocked() {
        val handle = nativeHandle
        nativeHandle = 0L
        loadedConfigFingerprint = null
        if (handle != 0L) {
            runCatching { TinyAsrNativeBridge.destroyHandle(handle) }
        }
    }

    private fun buildConfigFingerprint(
        bnFile: File,
        vadFile: File,
        tinyParFile: File?,
        useInternalVad: Boolean,
        threads: Int
    ): String {
        val paraPart = tinyParFile?.let {
            "${it.absolutePath}:${it.length()}:${it.lastModified()}"
        } ?: "none"
        return "${bnFile.absolutePath}:${bnFile.length()}:${bnFile.lastModified()}|" +
            "${vadFile.absolutePath}:${vadFile.length()}:${vadFile.lastModified()}|" +
            "para=$paraPart|vad=$useInternalVad|t=$threads"
    }

    /**
     * Streams 16-bit little-endian mono PCM frames from disk using a bounded 32 KB byte buffer
     * directly into a normalized `[-1f, 1f]` float array so we never duplicate the raw WAV bytes.
     */
    private suspend fun readWavToNormalizedFloatArray(
        file: File,
        dataOffsetBytes: Long,
        dataSizeBytes: Long
    ): FloatArray {
        val totalSamplesLong = dataSizeBytes / 2L
        if (totalSamplesLong <= 0L) {
            throw IllegalArgumentException("Recording contains no PCM audio frames.")
        }
        if (totalSamplesLong > MAX_SUPPORTED_SAMPLES) {
            throw IllegalArgumentException(
                "Recording exceeds TinyASR's maximum supported duration (15 minutes)."
            )
        }
        val totalSamples = totalSamplesLong.toInt()
        val out = FloatArray(totalSamples)
        val readBuf = ByteArray(STREAM_READ_BUFFER_BYTES)

        BufferedInputStream(FileInputStream(file), STREAM_READ_BUFFER_BYTES).use { bis ->
            skipFully(bis, dataOffsetBytes)
            var outIdx = 0
            var remainingBytes = dataSizeBytes
            while (remainingBytes > 1L && outIdx < totalSamples) {
                coroutineContext.ensureActive()
                if (isCancelled.get()) {
                    throw CancellationException("TinyASR BN transcription cancelled.")
                }
                val toRead = min(readBuf.size.toLong(), remainingBytes).toInt()
                val read = readFully(bis, readBuf, toRead)
                val aligned = read - (read % 2)
                if (aligned <= 0) break

                var b = 0
                while (b < aligned && outIdx < totalSamples) {
                    val lo = readBuf[b].toInt() and 0xFF
                    val hi = readBuf[b + 1].toInt()
                    val sample = ((hi shl 8) or lo).toShort()
                    out[outIdx++] = sample / 32768.0f
                    b += 2
                }
                remainingBytes -= read
            }
            return if (outIdx == totalSamples) out else out.copyOf(outIdx)
        }
    }

    private fun cleanTinyAsrTranscript(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .joinToString("\n") { line ->
                line.replace(HORIZONTAL_MULTI_SPACE_REGEX, " ").trim()
            }
            .replace(EXCESSIVE_NEWLINES_REGEX, "\n\n")
            .trim()
    }

    private fun getAvailableMemoryMb(): Long {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return Long.MAX_VALUE
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.availMem / (1024L * 1024L)
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }

    private fun skipFully(stream: BufferedInputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped <= 0L) {
                if (stream.read() == -1) break
                remaining -= 1L
            } else {
                remaining -= skipped
            }
        }
    }

    private fun readFully(stream: BufferedInputStream, buffer: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            val read = stream.read(buffer, total, length - total)
            if (read == -1) break
            total += read
        }
        return total
    }

    companion object {
        private const val TAG = "TinyAsrEngine"
        private const val BENGALI_LANGUAGE_CODE = "bn"
        private const val TARGET_SAMPLE_RATE_HZ = 16_000
        private const val LOW_MEMORY_THRESHOLD_MB = 200L
        private const val DEFAULT_MAX_AUTO_THREADS = 4
        private const val MAX_THREADS = 8
        private const val STREAM_READ_BUFFER_BYTES = 32 * 1024
        // 15 minutes @ 16 kHz mono (+ 5s safety margin for container rounding)
        private const val MAX_SUPPORTED_SAMPLES = 16_000L * (15L * 60L + 5L)
        private val HORIZONTAL_MULTI_SPACE_REGEX = Regex("[ \\t]{2,}")
        private val EXCESSIVE_NEWLINES_REGEX = Regex("\\n{3,}")
    }
}
