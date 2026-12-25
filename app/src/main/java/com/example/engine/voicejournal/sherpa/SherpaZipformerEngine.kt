package com.example.engine.voicejournal.sherpa

import android.content.res.AssetManager
import android.util.Log
import com.example.engine.voicejournal.EngineReadinessStatus
import com.example.engine.voicejournal.ModelAssetManager
import com.example.engine.voicejournal.SherpaModelFiles
import com.example.engine.voicejournal.TranscriptionEngine
import com.example.engine.voicejournal.TranscriptionInput
import com.example.engine.voicejournal.TranscriptionResult
import com.example.engine.voicejournal.VoiceJournalEngineType
import com.example.engine.voicejournal.audio.SilenceTrimmer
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
    fun acceptWaveform(samples: FloatArray, sampleRate: Int)
    fun inputFinished()
    fun decodeReadyFrames()
    fun currentText(): String
    fun release()
}

/**
 * Runtime abstraction isolating `sherpa-onnx` native JNI bindings so the project always compiles
 * cleanly even before prebuilt `sherpa-onnx` binaries are added.
 */
interface SherpaRuntimeBridge {
    fun ensureLoaded(): Result<Unit>
    fun isRuntimeAvailable(): Boolean
    fun lastDiagnosticMessage(): String?
    fun isLoaded(): Boolean
    suspend fun initialize(modelFiles: SherpaModelFiles, numThreads: Int): Result<Unit>
    fun createStream(): Result<SherpaStreamHandle>
    fun release()
}

/**
 * Reflection-safe bridge over the official `com.k2fsa.sherpa.onnx` streaming API:
 * `OnlineRecognizer`, `OnlineRecognizerConfig`, `OnlineTransducerModelConfig`,
 * `OnlineModelConfig`, `FeatureConfig`, and `OnlineStream`.
 *
 * Supports both official Android packaging styles:
 * - Style A: Standalone `sherpa-onnx-*.aar` in `app/libs/` (bundles `.so` files inside the AAR).
 * - Style B: `libonnxruntime.so` + `libsherpa-onnx-jni.so` in `app/src/main/jniLibs/arm64-v8a/`
 *            paired with `sherpa-onnx-*.jar` in `app/libs/`.
 */
class SherpaOnnxBridge : SherpaRuntimeBridge {

    private var recognizerInstance: Any? = null
    private var createStreamMethod: Method? = null
    private var isReadyMethod: Method? = null
    private var decodeMethod: Method? = null
    private var getResultMethod: Method? = null
    private var releaseMethod: Method? = null

    private val loadLock = Any()

    @Volatile
    private var loadResult: Result<Unit>? = null

    @Volatile
    private var lastDiagnostic: String? = null

    override fun ensureLoaded(): Result<Unit> {
        loadResult?.let { return it }
        synchronized(loadLock) {
            loadResult?.let { return it }
            val result = performRuntimeLoad()
            loadResult = result
            lastDiagnostic = result.exceptionOrNull()?.message
            return result
        }
    }

    private fun performRuntimeLoad(): Result<Unit> {
        // 1. Verify Kotlin/Java API classes exist WITHOUT triggering static initializers yet
        val requiredClasses = listOf(
            ONLINE_RECOGNIZER_CLASS,
            ONLINE_RECOGNIZER_CONFIG_CLASS,
            ONLINE_TRANSDUCER_CONFIG_CLASS,
            ONLINE_MODEL_CONFIG_CLASS,
            FEATURE_CONFIG_CLASS,
            ONLINE_STREAM_CLASS
        )
        val missingClasses = requiredClasses.filterNot { hasClass(it) }
        if (missingClasses.isNotEmpty()) {
            val shortNames = missingClasses.joinToString(", ") { it.substringAfterLast('.') }
            val msg = "$MISSING_RUNTIME_SHORT_INSTRUCTION (Missing API classes: $shortNames)"
            Log.w(TAG, msg)
            return Result.failure(UnsatisfiedLinkError(msg))
        }

        // 2. Load libonnxruntime.so first; ignore if bundled inside sherpa-onnx-jni or already loaded by AAR
        try {
            System.loadLibrary("onnxruntime")
        } catch (err: UnsatisfiedLinkError) {
            Log.i(TAG, "libonnxruntime.so not loaded separately (may be bundled by AAR): ${err.message}")
        } catch (err: SecurityException) {
            Log.w(TAG, "SecurityException loading onnxruntime: ${err.message}")
        }

        // 3. Load libsherpa-onnx-jni.so (required for JNI bindings)
        return try {
            System.loadLibrary("sherpa-onnx-jni")
            Result.success(Unit)
        } catch (err: UnsatisfiedLinkError) {
            val msg = "$MISSING_RUNTIME_SHORT_INSTRUCTION (${err.message ?: "libsherpa-onnx-jni.so not found"})"
            Log.w(TAG, msg)
            Result.failure(UnsatisfiedLinkError(msg))
        } catch (err: SecurityException) {
            val msg = "Blocked loading sherpa-onnx native library: ${err.message ?: "security policy"}."
            Log.w(TAG, msg)
            Result.failure(err)
        } catch (t: Throwable) {
            val msg = "Failed to initialize sherpa-onnx runtime: ${t.message ?: t.javaClass.simpleName}."
            Log.w(TAG, msg)
            Result.failure(t)
        }
    }

    override fun isRuntimeAvailable(): Boolean = ensureLoaded().isSuccess

    override fun lastDiagnosticMessage(): String? = lastDiagnostic

    override fun isLoaded(): Boolean = recognizerInstance != null

    override suspend fun initialize(
        modelFiles: SherpaModelFiles,
        numThreads: Int
    ): Result<Unit> = withContext(Dispatchers.Default) {
        val loaded = ensureLoaded()
        if (loaded.isFailure) {
            return@withContext Result.failure(
                loaded.exceptionOrNull() ?: UnsatisfiedLinkError(MISSING_RUNTIME_SHORT_INSTRUCTION)
            )
        }

        release()

        val clampedThreads = numThreads.coerceIn(1, MAX_THREADS)
        runCatching {
            initializeOnlineRecognizer(modelFiles, clampedThreads)
            Unit
        }.onFailure { err ->
            Log.e(TAG, "Failed to initialize sherpa-onnx OnlineRecognizer", err)
            release()
        }
    }

    override fun createStream(): Result<SherpaStreamHandle> {
        val recognizer = recognizerInstance
            ?: return Result.failure(IllegalStateException("sherpa-onnx recognizer is not initialized."))
        val streamMethod = createStreamMethod
            ?: return Result.failure(IllegalStateException("sherpa-onnx createStream() method missing."))

        return runCatching {
            val stream = if (streamMethod.parameterTypes.size == 1) {
                streamMethod.invoke(recognizer, "")
            } else {
                streamMethod.invoke(recognizer)
            } ?: throw IllegalStateException("sherpa-onnx returned null OnlineStream.")
            ReflectiveOnlineStreamHandle(
                stream = stream,
                recognizer = recognizer,
                isReadyMethod = isReadyMethod,
                decodeMethod = decodeMethod,
                getResultMethod = getResultMethod
            )
        }
    }

    override fun release() {
        val rec = recognizerInstance
        recognizerInstance = null
        createStreamMethod = null
        isReadyMethod = null
        decodeMethod = null
        getResultMethod = null
        if (rec != null) {
            runCatching { releaseMethod?.invoke(rec) }
        }
        releaseMethod = null
    }

    private fun initializeOnlineRecognizer(modelFiles: SherpaModelFiles, numThreads: Int) {
        val transducerCls = Class.forName(ONLINE_TRANSDUCER_CONFIG_CLASS)
        val transducerCfg = instantiateConfig(transducerCls).apply {
            setProperty(this, "encoder", modelFiles.encoder.absolutePath, required = true)
            setProperty(this, "decoder", modelFiles.decoder.absolutePath, required = true)
            setProperty(this, "joiner", modelFiles.joiner.absolutePath, required = true)
        }

        val modelCls = Class.forName(ONLINE_MODEL_CONFIG_CLASS)
        val modelCfg = instantiateConfig(modelCls).apply {
            setProperty(this, "transducer", transducerCfg, required = true)
            setProperty(this, "tokens", modelFiles.tokens.absolutePath, required = true)
            setProperty(this, "numThreads", numThreads, required = true)
            setProperty(this, "provider", "cpu", required = true)
            setProperty(this, "debug", false, required = false)
            // Zipformer2 Bengali streaming model configuration (safe fallback if omitted in older API builds)
            setProperty(this, "modelType", MODEL_TYPE_ZIPFORMER2, required = false)
        }

        if (modelFiles.bpeModel != null) {
            Log.i(TAG, "Detected optional bpe.model at ${modelFiles.bpeModel.name}")
        }

        val featCls = Class.forName(FEATURE_CONFIG_CLASS)
        val featCfg = instantiateConfig(featCls).apply {
            setProperty(this, "sampleRate", SAMPLE_RATE_HZ, required = true)
            setProperty(this, "featureDim", FEATURE_DIM, required = true)
        }

        val configCls = Class.forName(ONLINE_RECOGNIZER_CONFIG_CLASS)
        val config = instantiateConfig(configCls).apply {
            setProperty(this, "featConfig", featCfg, required = true)
            setProperty(this, "modelConfig", modelCfg, required = true)
            setProperty(this, "decodingMethod", DECODING_METHOD_GREEDY, required = true)
            // Keep endpointing disabled during batch WAV decoding so the entire recording decodes as one utterance
            setProperty(this, "enableEndpoint", false, required = false)
        }

        val recCls = Class.forName(ONLINE_RECOGNIZER_CLASS)
        val recognizer = try {
            recCls.getConstructor(AssetManager::class.java, configCls).newInstance(null, config)
        } catch (_: NoSuchMethodException) {
            recCls.getConstructor(configCls).newInstance(config)
        }

        recognizerInstance = recognizer
        val streamCls = Class.forName(ONLINE_STREAM_CLASS)
        createStreamMethod =
            findMethod(recCls, "createStream") { it.parameterTypes.isEmpty() }
                ?: findMethod(recCls, "createStream") {
                    it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java
                }
                ?: throw IllegalStateException(
                    "OnlineRecognizer.createStream() method missing. Found: ${describeMethods(recCls, "createStream")}"
                )
        isReadyMethod = findSingleStreamArgMethod(recCls, "isReady", streamCls)
            ?: throw IllegalStateException(
                "OnlineRecognizer.isReady(stream) method missing. Found: ${describeMethods(recCls, "isReady")}"
            )
        decodeMethod = findSingleStreamArgMethod(recCls, "decode", streamCls)
            ?: throw IllegalStateException(
                "OnlineRecognizer.decode(stream) method missing. Found: ${describeMethods(recCls, "decode")}"
            )
        getResultMethod = findSingleStreamArgMethod(recCls, "getResult", streamCls)
            ?: throw IllegalStateException(
                "OnlineRecognizer.getResult(stream) method missing. Found: ${describeMethods(recCls, "getResult")}"
            )
        releaseMethod = findMethod(recCls, "release") { it.parameterTypes.isEmpty() }
    }

    private fun instantiateConfig(cls: Class<*>): Any {
        return cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    }

    private fun findSingleStreamArgMethod(
        cls: Class<*>,
        name: String,
        streamCls: Class<*>
    ): Method? {
        return findMethod(cls, name) {
            it.parameterTypes.size == 1 && it.parameterTypes[0].isAssignableFrom(streamCls)
        } ?: findMethod(cls, name) {
            it.parameterTypes.size == 1 && !it.parameterTypes[0].isPrimitive
        }
    }

    private fun findMethod(
        cls: Class<*>,
        name: String,
        predicate: (Method) -> Boolean
    ): Method? {
        val publicMatch = cls.methods.firstOrNull { it.name == name && predicate(it) }
        if (publicMatch != null) return publicMatch
        val declaredMatch = cls.declaredMethods.firstOrNull { it.name == name && predicate(it) }
        return declaredMatch?.apply { isAccessible = true }
    }

    private fun describeMethods(cls: Class<*>, name: String): String {
        val all = (cls.methods.asSequence() + cls.declaredMethods.asSequence())
            .filter { it.name == name }
            .distinctBy { it.name + "(" + it.parameterTypes.joinToString(",") { p -> p.name } + ")" }
            .map { m -> "${m.name}(${m.parameterTypes.joinToString(", ") { it.simpleName }})" }
            .toList()
        return if (all.isEmpty()) "none" else all.joinToString("; ")
    }

    private fun hasClass(name: String): Boolean {
        return try {
            Class.forName(name, false, SherpaOnnxBridge::class.java.classLoader)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun setProperty(target: Any, name: String, value: Any, required: Boolean) {
        val setterName = "set" + name.replaceFirstChar { it.uppercaseChar() }
        val setter = target.javaClass.methods.firstOrNull {
            it.name == setterName && it.parameterTypes.size == 1
        }
        if (setter != null) {
            setter.invoke(target, value)
            return
        }
        try {
            val field = target.javaClass.getDeclaredField(name)
            field.isAccessible = true
            field.set(target, value)
        } catch (e: NoSuchFieldException) {
            if (required) {
                throw IllegalStateException(
                    "Required sherpa-onnx field '$name' missing on ${target.javaClass.simpleName}.",
                    e
                )
            } else {
                Log.d(TAG, "Optional sherpa-onnx property '$name' not present on ${target.javaClass.simpleName}")
            }
        }
    }

    private sealed class AcceptWaveformBinding(val method: Method) {
        class SamplesAndRate(method: Method) : AcceptWaveformBinding(method)
        class RateAndSamples(method: Method) : AcceptWaveformBinding(method)
        class SamplesOnly(method: Method) : AcceptWaveformBinding(method)
    }

    private class ReflectiveOnlineStreamHandle(
        private val stream: Any,
        private val recognizer: Any,
        private val isReadyMethod: Method?,
        private val decodeMethod: Method?,
        private val getResultMethod: Method?
    ) : SherpaStreamHandle {

        private val acceptWaveformBinding: AcceptWaveformBinding? =
            resolveAcceptWaveformBinding(stream.javaClass)

        private val inputFinishedMethod: Method? =
            findStreamMethod(stream.javaClass, "inputFinished") { it.parameterTypes.isEmpty() }

        private val releaseMethod: Method? =
            findStreamMethod(stream.javaClass, "release") { it.parameterTypes.isEmpty() }

        override fun acceptWaveform(samples: FloatArray, sampleRate: Int) {
            val binding = acceptWaveformBinding
                ?: throw IllegalStateException(
                    "OnlineStream.acceptWaveform() method missing. Found: ${describeStreamMethods(stream.javaClass, "acceptWaveform")}"
                )
            // IMPORTANT: acceptWaveform returns void, so Method.invoke() returns null on success.
            // Never chain Elvis `?: throw` on the return value of Method.invoke().
            when (binding) {
                is AcceptWaveformBinding.SamplesAndRate ->
                    binding.method.invoke(stream, samples, sampleRate)
                is AcceptWaveformBinding.RateAndSamples ->
                    binding.method.invoke(stream, sampleRate, samples)
                is AcceptWaveformBinding.SamplesOnly ->
                    binding.method.invoke(stream, samples)
            }
        }

        override fun inputFinished() {
            val method = inputFinishedMethod
                ?: throw IllegalStateException(
                    "OnlineStream.inputFinished() method missing. Found: ${describeStreamMethods(stream.javaClass, "inputFinished")}"
                )
            // IMPORTANT: inputFinished returns void, so Method.invoke() returns null on success.
            method.invoke(stream)
        }

        override fun decodeReadyFrames() {
            val ready = isReadyMethod
                ?: throw IllegalStateException("OnlineRecognizer.isReady(stream) method missing.")
            val decode = decodeMethod
                ?: throw IllegalStateException("OnlineRecognizer.decode(stream) method missing.")
            while (ready.invoke(recognizer, stream) == true) {
                decode.invoke(recognizer, stream)
            }
        }

        override fun currentText(): String {
            val resultMethod = getResultMethod
                ?: throw IllegalStateException("OnlineRecognizer.getResult(stream) method missing.")
            val resultObj = resultMethod.invoke(recognizer, stream) ?: return ""
            val textGetter = findStreamMethod(resultObj.javaClass, "getText") {
                it.parameterTypes.isEmpty()
            }
            if (textGetter != null) {
                return (textGetter.invoke(resultObj) as? String).orEmpty()
            }
            return try {
                val field = resultObj.javaClass.getField("text")
                (field.get(resultObj) as? String).orEmpty()
            } catch (_: NoSuchFieldException) {
                try {
                    val field = resultObj.javaClass.getDeclaredField("text")
                    field.isAccessible = true
                    (field.get(resultObj) as? String).orEmpty()
                } catch (_: Exception) {
                    ""
                }
            }
        }

        override fun release() {
            val method = releaseMethod ?: return
            runCatching { method.invoke(stream) }
        }

        private companion object {
            fun isIntType(cls: Class<*>): Boolean =
                cls == Int::class.javaPrimitiveType || cls == Integer::class.java

            fun resolveAcceptWaveformBinding(streamCls: Class<*>): AcceptWaveformBinding? {
                val candidates = (streamCls.methods.asSequence() + streamCls.declaredMethods.asSequence())
                    .filter { it.name == "acceptWaveform" }
                    .distinct()
                    .toList()

                candidates.firstOrNull { m ->
                    val p = m.parameterTypes
                    p.size == 2 && p[0] == FloatArray::class.java && isIntType(p[1])
                }?.let { return AcceptWaveformBinding.SamplesAndRate(it.apply { isAccessible = true }) }

                candidates.firstOrNull { m ->
                    val p = m.parameterTypes
                    p.size == 2 && isIntType(p[0]) && p[1] == FloatArray::class.java
                }?.let { return AcceptWaveformBinding.RateAndSamples(it.apply { isAccessible = true }) }

                candidates.firstOrNull { m ->
                    val p = m.parameterTypes
                    p.size == 1 && p[0] == FloatArray::class.java
                }?.let { return AcceptWaveformBinding.SamplesOnly(it.apply { isAccessible = true }) }

                return null
            }

            fun findStreamMethod(
                cls: Class<*>,
                name: String,
                predicate: (Method) -> Boolean
            ): Method? {
                val publicMatch = cls.methods.firstOrNull { it.name == name && predicate(it) }
                if (publicMatch != null) return publicMatch
                val declaredMatch = cls.declaredMethods.firstOrNull { it.name == name && predicate(it) }
                return declaredMatch?.apply { isAccessible = true }
            }

            fun describeStreamMethods(cls: Class<*>, name: String): String {
                val all = (cls.methods.asSequence() + cls.declaredMethods.asSequence())
                    .filter { it.name == name }
                    .distinctBy { it.name + "(" + it.parameterTypes.joinToString(",") { p -> p.name } + ")" }
                    .map { m -> "${m.name}(${m.parameterTypes.joinToString(", ") { it.simpleName }})" }
                    .toList()
                return if (all.isEmpty()) "none" else all.joinToString("; ")
            }
        }
    }

    companion object {
        private const val TAG = "SherpaOnnxBridge"
        const val SAMPLE_RATE_HZ = 16_000
        const val FEATURE_DIM = 80
        const val MAX_THREADS = 4
        const val MODEL_TYPE_ZIPFORMER2 = "zipformer2"
        const val DECODING_METHOD_GREEDY = "greedy_search"

        private const val FEATURE_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.FeatureConfig"
        private const val ONLINE_RECOGNIZER_CLASS = "com.k2fsa.sherpa.onnx.OnlineRecognizer"
        private const val ONLINE_RECOGNIZER_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.OnlineRecognizerConfig"
        private const val ONLINE_MODEL_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.OnlineModelConfig"
        private const val ONLINE_TRANSDUCER_CONFIG_CLASS = "com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig"
        private const val ONLINE_STREAM_CLASS = "com.k2fsa.sherpa.onnx.OnlineStream"

        const val MISSING_RUNTIME_SHORT_INSTRUCTION =
            "Add the sherpa-onnx AAR to app/libs/ (or JAR + arm64-v8a .so libs to app/src/main/jniLibs/arm64-v8a/) and rebuild."
    }
}

/**
 * Offline Batch Engine: **sherpa-onnx Streaming Zipformer2 Bengali** (fast, lightweight, 100% offline).
 *
 * Streams trimmed 16 kHz mono 16-bit PCM WAV audio sequentially in 0.5 s (8,000-sample) chunks,
 * drains ready frames incrementally via `OnlineRecognizer.isReady()` + `decode()`, appends 0.8 s
 * (12,800 samples) of trailing silence before `inputFinished()` so final Bengali words are never
 * clipped, and keeps the heavy `OnlineRecognizer` cached across recordings until `release()` or
 * engine switch.
 */
class SherpaZipformerEngine(
    private val modelAssetManager: ModelAssetManager,
    private val bridge: SherpaRuntimeBridge = SherpaOnnxBridge(),
    private val numThreads: Int = defaultThreadCount()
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
        val loadResult = bridge.ensureLoaded()
        if (loadResult.isFailure) {
            return EngineReadinessStatus.MissingRuntime(
                bridge.lastDiagnosticMessage()
                    ?: loadResult.exceptionOrNull()?.message
                    ?: SherpaOnnxBridge.MISSING_RUNTIME_SHORT_INSTRUCTION
            )
        }

        val info = modelAssetManager.inspectModel(engineType)
        if (!info.isValid) {
            return EngineReadinessStatus.MissingModel(
                info.validationError
                    ?: "Import Zipformer BN model ZIP (*encoder*.onnx, *decoder*.onnx, *joiner*.onnx, tokens.txt)."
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

        when (val readiness = checkReadiness()) {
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

        // Dynamically parses RIFF/WAVE header (skips extra metadata chunks like LIST/INFO cleanly)
        val wavInfo = SilenceTrimmer.inspectAudioFile(input.audioFile)
        if (wavInfo.channels != SilenceTrimmer.CHANNELS_MONO ||
            wavInfo.bitsPerSample != SilenceTrimmer.BITS_PER_SAMPLE_16 ||
            wavInfo.dataSizeBytes <= 0L
        ) {
            return@withContext Result.failure(
                IllegalArgumentException("Audio must be a non-empty mono 16-bit PCM WAV file.")
            )
        }

        val clampedThreads = numThreads.coerceIn(1, SherpaOnnxBridge.MAX_THREADS)

        engineMutex.withLock {
            var streamHandle: SherpaStreamHandle? = null
            try {
                val fingerprint = buildFingerprint(modelFiles, clampedThreads)
                if (!bridge.isLoaded() || loadedModelFingerprint != fingerprint) {
                    onProgress(0.02f, "Loading Zipformer BN model…")
                    bridge.initialize(modelFiles, clampedThreads).getOrElse { err ->
                        return@withLock Result.failure(err)
                    }
                    loadedModelFingerprint = fingerprint
                }

                streamHandle = bridge.createStream().getOrElse { err ->
                    return@withLock Result.failure(err)
                }

                // 0.5 s chunking at 16 kHz = 8,000 samples (16,000 bytes)
                val chunkSamples = ((wavInfo.sampleRateHz * CHUNK_DURATION_MS) / 1000L).toInt()
                    .coerceIn(MIN_CHUNK_SAMPLES, MAX_CHUNK_SAMPLES)
                val chunkBytes = chunkSamples * 2
                val byteBuffer = ByteArray(chunkBytes)

                val totalBytes = wavInfo.dataSizeBytes
                var bytesReadTotal = 0L

                onProgress(0.05f, DECODING_STATUS_MESSAGE)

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

                        val floatChunk = pcm16LeToFloatArray(byteBuffer, alignedRead)
                        streamHandle.acceptWaveform(floatChunk, wavInfo.sampleRateHz)
                        streamHandle.decodeReadyFrames()
                        bytesReadTotal += read

                        val progress = (0.05f + (bytesReadTotal.toFloat() / totalBytes.toFloat()) * 0.85f)
                            .coerceIn(0.05f, 0.90f)
                        onProgress(progress, DECODING_STATUS_MESSAGE)
                    }
                }

                coroutineContext.ensureActive()
                if (isCancelled) {
                    throw CancellationException("Zipformer BN transcription cancelled.")
                }

                // Tail flush: append 0.8 s zero-padding (12,800 samples at 16 kHz) so final words never clip
                val tailSilenceSamples = FloatArray((wavInfo.sampleRateHz * TRAILING_SILENCE_SEC).toInt())
                streamHandle.acceptWaveform(tailSilenceSamples, wavInfo.sampleRateHz)
                streamHandle.inputFinished()

                onProgress(0.94f, DECODING_STATUS_MESSAGE)
                streamHandle.decodeReadyFrames()

                val rawText = cleanBengaliTranscript(streamHandle.currentText())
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

    private fun buildFingerprint(files: SherpaModelFiles, threads: Int): String {
        val bpePart = files.bpeModel?.let { "${it.absolutePath}:${it.length()}" }.orEmpty()
        return "${files.encoder.absolutePath}:${files.encoder.length()}|" +
            "${files.decoder.absolutePath}:${files.decoder.length()}|" +
            "${files.joiner.absolutePath}:${files.joiner.length()}|" +
            "${files.tokens.absolutePath}:${files.tokens.length()}|" +
            "$bpePart|t=$threads"
    }

    private fun pcm16LeToFloatArray(bytes: ByteArray, length: Int): FloatArray {
        val sampleCount = length / 2
        val out = FloatArray(sampleCount)
        var i = 0
        var byteIdx = 0
        while (i < sampleCount) {
            val lo = bytes[byteIdx].toInt() and 0xFF
            val hi = bytes[byteIdx + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort()
            out[i] = sample / 32768.0f
            i++
            byteIdx += 2
        }
        return out
    }

    private fun cleanBengaliTranscript(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.lines()
            .map { line -> line.replace(MULTI_SPACE_REGEX, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .trim()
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
        private const val DECODING_STATUS_MESSAGE = "Decoding with Zipformer BN…"
        private const val CHUNK_DURATION_MS = 500L
        private const val MIN_CHUNK_SAMPLES = 4_000
        private const val MAX_CHUNK_SAMPLES = 16_000
        private const val TRAILING_SILENCE_SEC = 0.8f
        private val MULTI_SPACE_REGEX = Regex("[ \\t\\x0B\\f\\r]+")

        fun defaultThreadCount(): Int {
            return Runtime.getRuntime().availableProcessors().coerceIn(1, SherpaOnnxBridge.MAX_THREADS)
        }
    }
}
