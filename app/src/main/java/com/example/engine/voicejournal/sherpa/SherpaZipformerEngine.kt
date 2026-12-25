package com.example.engine.voicejournal.sherpa

import android.util.Log
import com.example.engine.voicejournal.EngineReadinessStatus
import com.example.engine.voicejournal.ModelAssetManager
import com.example.engine.voicejournal.SherpaModelFiles
import com.example.engine.voicejournal.TranscriptionEngine
import com.example.engine.voicejournal.TranscriptionInput
import com.example.engine.voicejournal.TranscriptionResult
import com.example.engine.voicejournal.VoiceJournalEngineType
import com.example.engine.voicejournal.audio.SilenceTrimmer
import com.example.engine.voicejournal.qwen.Qwen3AudioHelpers
import com.example.engine.voicejournal.qwen.WavChunkReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.lang.reflect.Method
import kotlin.coroutines.coroutineContext
import kotlin.math.min

/**
 * Streaming handle returned by [SherpaRuntimeBridge.createStream].
 */
interface SherpaStreamHandle {
    val isOnline: Boolean get() = false
    fun acceptWaveform(samples: FloatArray, sampleRate: Int)
    fun inputFinished()
    fun decodeStep()
    fun currentText(): String
    fun release()
}

/**
 * Runtime abstraction isolating `sherpa-onnx` native JNI bindings so the project always compiles
 * cleanly even before prebuilt `sherpa-onnx` binaries are added.
 */
interface SherpaRuntimeBridge {
    fun isRuntimeAvailable(): Boolean
    fun isLoaded(): Boolean
    suspend fun initialize(modelFiles: SherpaModelFiles, numThreads: Int = 4): Result<Unit>
    fun createStream(): Result<SherpaStreamHandle>
    fun release()
}

/**
 * Reflection-safe bridge over the official `com.k2fsa.sherpa.onnx` Android APIs
 * (`OfflineRecognizer` / `OfflineRecognizerConfig` / `OfflineModelConfig` /
 * `OfflineTransducerModelConfig` / `FeatureConfig` / `OfflineStream`).
 *
 * Official placement instructions to enable offline Zipformer BN inference:
 * 1. Download the prebuilt Android `arm64-v8a` libraries from the official `k2-fsa/sherpa-onnx` releases.
 * 2. Place native libraries in:
 *    - `app/src/main/jniLibs/arm64-v8a/libonnxruntime.so`
 *    - `app/src/main/jniLibs/arm64-v8a/libsherpa-onnx-jni.so`
 * 3. Place the matching `sherpa-onnx-*.aar` or `sherpa-onnx-*.jar` (containing `com.k2fsa.sherpa.onnx.*`)
 *    in `app/libs/` and ensure Gradle includes `implementation(fileTree("libs") { include("*.jar", "*.aar") })`.
 */
class SherpaOnnxBridge : SherpaRuntimeBridge {

    private var recognizerInstance: Any? = null
    private var createStreamMethod: Method? = null
    private var decodeMethod: Method? = null
    private var getResultMethod: Method? = null
    private var releaseMethod: Method? = null

    @Volatile
    private var cachedAvailability: Boolean? = null

    @Volatile
    private var isOnlineMode: Boolean = false

    override fun isRuntimeAvailable(): Boolean {
        cachedAvailability?.let { return it }
        val available = try {
            // Verify JNI libraries can load (never throws past catch)
            System.loadLibrary("onnxruntime")
            System.loadLibrary("sherpa-onnx-jni")
            hasClass(OFFLINE_RECOGNIZER_CLASS) || hasClass(ONLINE_RECOGNIZER_CLASS)
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
        cachedAvailability = available
        return available
    }

    override fun isLoaded(): Boolean = recognizerInstance != null

    override suspend fun initialize(
        modelFiles: SherpaModelFiles,
        numThreads: Int
    ): Result<Unit> = withContext(Dispatchers.Default) {
        if (!isRuntimeAvailable()) {
            return@withContext Result.failure(
                UnsatisfiedLinkError(MISSING_RUNTIME_MESSAGE)
            )
        }

        release()

        runCatching {
            if (hasClass(OFFLINE_RECOGNIZER_CLASS)) {
                initializeOfflineRecognizer(modelFiles, numThreads)
            } else {
                initializeOnlineRecognizer(modelFiles, numThreads)
            }
            Unit
        }.onFailure { err ->
            Log.e(TAG, "Failed to initialize sherpa-onnx recognizer", err)
            release()
        }
    }

    override fun createStream(): Result<SherpaStreamHandle> {
        val recognizer = recognizerInstance
            ?: return Result.failure(IllegalStateException("sherpa-onnx recognizer is not initialized."))
        val streamMethod = createStreamMethod
            ?: return Result.failure(IllegalStateException("sherpa-onnx createStream method missing."))

        return runCatching {
            val stream = streamMethod.invoke(recognizer)
                ?: throw IllegalStateException("sherpa-onnx returned null stream.")
            ReflectiveSherpaStreamHandle(
                stream = stream,
                recognizer = recognizer,
                decodeMethod = decodeMethod,
                getResultMethod = getResultMethod,
                isOnline = isOnlineMode
            )
        }
    }

    override fun release() {
        val rec = recognizerInstance
        recognizerInstance = null
        createStreamMethod = null
        decodeMethod = null
        getResultMethod = null
        if (rec != null) {
            runCatching { releaseMethod?.invoke(rec) }
        }
        releaseMethod = null
    }

    private fun initializeOfflineRecognizer(modelFiles: SherpaModelFiles, numThreads: Int) {
        val transducerCls = Class.forName(OFFLINE_TRANSDUCER_CONFIG_CLASS)
        val transducerCfg = transducerCls.getDeclaredConstructor().newInstance().apply {
            setProperty(this, "encoder", modelFiles.encoder.absolutePath)
            setProperty(this, "decoder", modelFiles.decoder.absolutePath)
            setProperty(this, "joiner", modelFiles.joiner.absolutePath)
        }

        val modelCls = Class.forName(OFFLINE_MODEL_CONFIG_CLASS)
        val modelCfg = modelCls.getDeclaredConstructor().newInstance().apply {
            setProperty(this, "transducer", transducerCfg)
            setProperty(this, "tokens", modelFiles.tokens.absolutePath)
            setProperty(this, "numThreads", numThreads)
            setProperty(this, "provider", "cpu")
            setProperty(this, "debug", false)
        }

        val featCls = Class.forName(FEATURE_CONFIG_CLASS)
        val featCfg = featCls.getDeclaredConstructor().newInstance().apply {
            setProperty(this, "sampleRate", SAMPLE_RATE_HZ)
            setProperty(this, "featureDim", FEATURE_DIM)
        }

        val configCls = Class.forName(OFFLINE_RECOGNIZER_CONFIG_CLASS)
        val config = configCls.getDeclaredConstructor().newInstance().apply {
            setProperty(this, "featConfig", featCfg)
            setProperty(this, "modelConfig", modelCfg)
            setProperty(this, "decodingMethod", "greedy_search")
        }

        val recCls = Class.forName(OFFLINE_RECOGNIZER_CLASS)
        val recognizer = recCls.getConstructor(
            android.content.res.AssetManager::class.java,
            configCls
        ).newInstance(null, config)

        recognizerInstance = recognizer
        isOnlineMode = false
        createStreamMethod = recCls.getMethod("createStream")
        decodeMethod = recCls.methods.firstOrNull {
            it.name == "decode" && it.parameterTypes.size == 1
        }
        getResultMethod = recCls.methods.firstOrNull {
            it.name == "getResult" && it.parameterTypes.size == 1
        }
        releaseMethod = recCls.methods.firstOrNull {
            it.name == "release" && it.parameterTypes.isEmpty()
        }
    }

    private fun initializeOnlineRecognizer(modelFiles: SherpaModelFiles, numThreads: Int) {
        val transducerCls = Class.forName(ONLINE_TRANSDUCER_CONFIG_CLASS)
        val transducerCfg = transducerCls.getDeclaredConstructor().newInstance().apply {
            setProperty(this, "encoder", modelFiles.encoder.absolutePath)
            setProperty(this, "decoder", modelFiles.decoder.absolutePath)
            setProperty(this, "joiner", modelFiles.joiner.absolutePath)
        }

        val modelCls = Class.forName(ONLINE_MODEL_CONFIG_CLASS)
        val modelCfg = modelCls.getDeclaredConstructor().newInstance().apply {
            setProperty(this, "transducer", transducerCfg)
            setProperty(this, "tokens", modelFiles.tokens.absolutePath)
            setProperty(this, "numThreads", numThreads)
            setProperty(this, "provider", "cpu")
            setProperty(this, "debug", false)
        }

        val featCls = Class.forName(FEATURE_CONFIG_CLASS)
        val featCfg = featCls.getDeclaredConstructor().newInstance().apply {
            setProperty(this, "sampleRate", SAMPLE_RATE_HZ)
            setProperty(this, "featureDim", FEATURE_DIM)
        }

        val configCls = Class.forName(ONLINE_RECOGNIZER_CONFIG_CLASS)
        val config = configCls.getDeclaredConstructor().newInstance().apply {
            setProperty(this, "featConfig", featCfg)
            setProperty(this, "modelConfig", modelCfg)
            setProperty(this, "decodingMethod", "greedy_search")
        }

        val recCls = Class.forName(ONLINE_RECOGNIZER_CLASS)
        val recognizer = recCls.getConstructor(
            android.content.res.AssetManager::class.java,
            configCls
        ).newInstance(null, config)

        recognizerInstance = recognizer
        isOnlineMode = true
        createStreamMethod = recCls.getMethod("createStream")
        decodeMethod = recCls.methods.firstOrNull {
            it.name == "decode" && it.parameterTypes.size == 1
        }
        getResultMethod = recCls.methods.firstOrNull {
            it.name == "getResult" && it.parameterTypes.size == 1
        }
        releaseMethod = recCls.methods.firstOrNull {
            it.name == "release" && it.parameterTypes.isEmpty()
        }
    }

    private fun hasClass(name: String): Boolean {
        return try {
            Class.forName(name, false, SherpaOnnxBridge::class.java.classLoader)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun setProperty(target: Any, name: String, value: Any) {
        val setterName = "set" + name.replaceFirstChar { it.uppercaseChar() }
        val setter = target.javaClass.methods.firstOrNull {
            it.name == setterName && it.parameterTypes.size == 1
        }
        if (setter != null) {
            setter.invoke(target, value)
            return
        }
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private class ReflectiveSherpaStreamHandle(
        private val stream: Any,
        private val recognizer: Any,
        private val decodeMethod: Method?,
        private val getResultMethod: Method?,
        override val isOnline: Boolean
    ) : SherpaStreamHandle {

        private val acceptWaveformMethod: Method? = stream.javaClass.methods.firstOrNull {
            it.name == "acceptWaveform" && it.parameterTypes.size == 2
        }
        private val inputFinishedMethod: Method? = stream.javaClass.methods.firstOrNull {
            it.name == "inputFinished" && it.parameterTypes.isEmpty()
        }
        private val releaseMethod: Method? = stream.javaClass.methods.firstOrNull {
            it.name == "release" && it.parameterTypes.isEmpty()
        }
        private val isReadyMethod: Method? = recognizer.javaClass.methods.firstOrNull {
            it.name == "isReady" && it.parameterTypes.size == 1
        }

        override fun acceptWaveform(samples: FloatArray, sampleRate: Int) {
            acceptWaveformMethod?.invoke(stream, samples, sampleRate)
        }

        override fun inputFinished() {
            inputFinishedMethod?.invoke(stream)
        }

        override fun decodeStep() {
            if (isOnline && isReadyMethod != null) {
                while (isReadyMethod.invoke(recognizer, stream) == true) {
                    decodeMethod?.invoke(recognizer, stream)
                }
            } else {
                decodeMethod?.invoke(recognizer, stream)
            }
        }

        override fun currentText(): String {
            val resultObj = getResultMethod?.invoke(recognizer, stream) ?: return ""
            val textGetter = resultObj.javaClass.methods.firstOrNull {
                it.name == "getText" && it.parameterTypes.isEmpty()
            }
            if (textGetter != null) {
                return (textGetter.invoke(resultObj) as? String).orEmpty()
            }
            return try {
                val field = resultObj.javaClass.getDeclaredField("text")
                field.isAccessible = true
                (field.get(resultObj) as? String).orEmpty()
            } catch (_: Exception) {
                ""
            }
        }

        override fun release() {
            runCatching { releaseMethod?.invoke(stream) }
        }
    }

    companion object {
        private const val TAG = "SherpaOnnxBridge"
        const val SAMPLE_RATE_HZ = 16_000
        const val FEATURE_DIM = 80

        private const val FEATURE_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.FeatureConfig"
        private const val OFFLINE_RECOGNIZER_CLASS = "com.k2fsa.sherpa.onnx.OfflineRecognizer"
        private const val OFFLINE_RECOGNIZER_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.OfflineRecognizerConfig"
        private const val OFFLINE_MODEL_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.OfflineModelConfig"
        private const val OFFLINE_TRANSDUCER_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig"

        private const val ONLINE_RECOGNIZER_CLASS = "com.k2fsa.sherpa.onnx.OnlineRecognizer"
        private const val ONLINE_RECOGNIZER_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.OnlineRecognizerConfig"
        private const val ONLINE_MODEL_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.OnlineModelConfig"
        private const val ONLINE_TRANSDUCER_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig"

        const val MISSING_RUNTIME_MESSAGE =
            "sherpa-onnx runtime is not installed in this APK. Place libonnxruntime.so and " +
                "libsherpa-onnx-jni.so inside app/src/main/jniLibs/arm64-v8a/ and the matching " +
                "sherpa-onnx JAR/AAR inside app/libs/."
    }
}

/**
 * Offline Engine #1: **sherpa-onnx Bengali Zipformer** (fast, lightweight, 100% offline).
 *
 * Streams trimmed 16 kHz mono 16-bit WAV audio from disk in 0.75 s chunks (12,000 samples),
 * appends 0.8 s of trailing silence padding before `inputFinished()` so final Bengali words
 * are never clipped, and supports responsive cooperative cancellation between chunks.
 */
class SherpaZipformerEngine(
    private val modelAssetManager: ModelAssetManager,
    private val bridge: SherpaRuntimeBridge = SherpaOnnxBridge(),
    private val numThreads: Int = DEFAULT_NUM_THREADS
) : TranscriptionEngine {

    override val engineType: VoiceJournalEngineType = VoiceJournalEngineType.SHERPA_ZIPFORMER_BN

    private val engineMutex = Mutex()

    @Volatile
    private var isCancelled: Boolean = false

    @Volatile
    private var loadedModelFingerprint: String? = null

    init {
        modelAssetManager.registerReleaseHook(engineType) {
            releaseInternal()
        }
    }

    override suspend fun checkReadiness(): EngineReadinessStatus {
        if (!bridge.isRuntimeAvailable()) {
            return EngineReadinessStatus.MissingRuntime(SherpaOnnxBridge.MISSING_RUNTIME_MESSAGE)
        }

        val info = modelAssetManager.inspectModel(engineType)
        if (!info.isValid) {
            return EngineReadinessStatus.MissingModel(
                info.validationError
                    ?: "Import Zipformer BN model files (*encoder*.onnx, *decoder*.onnx, *joiner*.onnx, tokens.txt)."
            )
        }

        return EngineReadinessStatus.Ready
    }

    override suspend fun transcribe(
        input: TranscriptionInput,
        onProgress: (Float?, String) -> Unit
    ): Result<TranscriptionResult> = withContext(Dispatchers.IO) {
        isCancelled = false
        val startTimeMs = System.currentTimeMillis()

        val readiness = checkReadiness()
        when (readiness) {
            is EngineReadinessStatus.MissingRuntime ->
                return@withContext Result.failure(IllegalStateException(readiness.reason))
            is EngineReadinessStatus.MissingModel ->
                return@withContext Result.failure(IllegalStateException(readiness.reason))
            is EngineReadinessStatus.MissingApiKey ->
                return@withContext Result.failure(IllegalStateException("Missing API key."))
            is EngineReadinessStatus.LowMemoryWarning ->
                return@withContext Result.failure(
                    IllegalStateException(
                        "Insufficient memory (${readiness.availableMb} MB free, ${readiness.requiredMb} MB needed)."
                    )
                )
            is EngineReadinessStatus.Ready -> Unit
        }

        val modelFiles = modelAssetManager.resolveSherpaModelFiles()
            .getOrElse { return@withContext Result.failure(it) }

        val wavInfo = SilenceTrimmer.inspectAudioFile(input.audioFile)
        if (wavInfo.channels != SilenceTrimmer.CHANNELS_MONO ||
            wavInfo.bitsPerSample != SilenceTrimmer.BITS_PER_SAMPLE_16 ||
            wavInfo.dataSizeBytes <= 0L
        ) {
            return@withContext Result.failure(
                IllegalArgumentException("Audio must be a non-empty mono 16-bit PCM WAV file.")
            )
        }

        engineMutex.withLock {
            var streamHandle: SherpaStreamHandle? = null
            try {
                val fingerprint = buildFingerprint(modelFiles)
                if (!bridge.isLoaded() || loadedModelFingerprint != fingerprint) {
                    onProgress(0.02f, "Loading Zipformer BN model…")
                    bridge.initialize(modelFiles, numThreads).getOrElse { err ->
                        return@withLock Result.failure(err)
                    }
                    loadedModelFingerprint = fingerprint
                }

                streamHandle = bridge.createStream().getOrElse { err ->
                    return@withLock Result.failure(err)
                }

                // 0.75 s chunking at 16 kHz = 12,000 samples (24,000 bytes)
                val chunkSamples = ((wavInfo.sampleRateHz * CHUNK_DURATION_MS) / 1000L).toInt()
                    .coerceIn(MIN_CHUNK_SAMPLES, MAX_CHUNK_SAMPLES)
                val chunkBytes = chunkSamples * 2
                val byteBuffer = ByteArray(chunkBytes)

                val totalBytes = wavInfo.dataSizeBytes
                var bytesReadTotal = 0L

                onProgress(0.05f, "Transcribing with Zipformer BN…")

                BufferedInputStream(FileInputStream(input.audioFile), 32 * 1024).use { bis ->
                    skipFully(bis, wavInfo.dataOffsetBytes)

                    while (bytesReadTotal < totalBytes) {
                        coroutineContext.ensureActive()
                        if (isCancelled) {
                            throw CancellationException("Zipformer BN transcription cancelled.")
                        }

                        val toRead = min(chunkBytes.toLong(), totalBytes - bytesReadTotal).toInt()
                        val read = readFully(bis, byteBuffer, toRead)
                        val alignedRead = read - (read % 2)
                        if (alignedRead <= 0) break

                        val floatChunk = WavChunkReader.pcm16LeToFloatArray(byteBuffer, alignedRead)
                        streamHandle.acceptWaveform(floatChunk, wavInfo.sampleRateHz)
                        if (streamHandle.isOnline) {
                            streamHandle.decodeStep()
                        }
                        bytesReadTotal += read

                        val progress = (0.05f + (bytesReadTotal.toFloat() / totalBytes.toFloat()) * 0.85f)
                            .coerceIn(0.05f, 0.90f)
                        onProgress(progress, "Transcribing with Zipformer BN…")
                    }
                }

                coroutineContext.ensureActive()
                if (isCancelled) {
                    throw CancellationException("Zipformer BN transcription cancelled.")
                }

                // Trailing silence padding (~0.8 s) prevents clipping final Bengali words
                val tailSilenceSamples = FloatArray((wavInfo.sampleRateHz * TRAILING_SILENCE_SEC).toInt())
                streamHandle.acceptWaveform(tailSilenceSamples, wavInfo.sampleRateHz)
                streamHandle.inputFinished()

                onProgress(0.94f, "Finalizing Bengali transcript…")
                streamHandle.decodeStep()

                val rawText = Qwen3AudioHelpers.cleanBengaliTranscript(streamHandle.currentText())
                val processingDurationMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)

                onProgress(1f, "Transcription complete.")
                Result.success(
                    TranscriptionResult(
                        rawText = rawText,
                        engineType = engineType,
                        processingDurationMs = processingDurationMs,
                        detectedLanguage = "bn"
                    )
                )
            } catch (ce: CancellationException) {
                Result.failure(ce)
            } catch (t: Throwable) {
                Log.e(TAG, "Zipformer BN transcription failed", t)
                Result.failure(
                    IllegalStateException(
                        t.message ?: "Zipformer BN transcription failed unexpectedly.",
                        t
                    )
                )
            } finally {
                runCatching { streamHandle?.release() }
            }
        }
    }

    override fun cancel() {
        isCancelled = true
    }

    override fun release() {
        isCancelled = true
        loadedModelFingerprint = null
        runCatching { bridge.release() }
    }

    private suspend fun releaseInternal() {
        engineMutex.withLock {
            isCancelled = true
            loadedModelFingerprint = null
            runCatching { bridge.release() }
        }
    }

    private fun buildFingerprint(files: SherpaModelFiles): String {
        return "${files.encoder.absolutePath}:${files.encoder.length()}|" +
            "${files.decoder.absolutePath}:${files.decoder.length()}|" +
            "${files.joiner.absolutePath}:${files.joiner.length()}|" +
            "${files.tokens.absolutePath}:${files.tokens.length()}"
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
        private const val TAG = "SherpaZipformerEngine"
        const val DEFAULT_NUM_THREADS = 4
        private const val CHUNK_DURATION_MS = 750L
        private const val MIN_CHUNK_SAMPLES = 8_000
        private const val MAX_CHUNK_SAMPLES = 16_000
        private const val TRAILING_SILENCE_SEC = 0.8f
    }
}
