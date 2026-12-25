package com.example.engine.voicejournal.qwen

import android.util.Log
import java.io.File

/**
 * Configuration parameters passed to a [Qwen3RuntimeBackend].
 */
data class Qwen3InferenceConfig(
    val numThreads: Int = 4,
    val maxNewTokens: Int = 512,
    val languageHint: String = "bn",
    val chunkDurationSec: Int = 25,
    val overlapSec: Int = 2
)

/**
 * Pluggable native backend contract for running `Qwen3-ASR 0.6B Bangla` inference on Android
 * (e.g., via ONNX Runtime, GGML/llama.cpp, or LiteRT community mobile builds).
 *
 * No synthetic or stubbed transcription output is ever returned when a backend is absent.
 */
interface Qwen3RuntimeBackend {
    fun isRuntimeAvailable(): Boolean
    fun runtimeName(): String
    suspend fun loadModel(modelDir: File, config: Qwen3InferenceConfig): Result<Unit>
    suspend fun transcribeChunk(
        pcmFloatSamples: FloatArray,
        sampleRate: Int,
        languageHint: String
    ): Result<String>

    fun cancelCurrentChunk()
    fun unloadModel()
}

/**
 * Discovers an explicitly registered or reflectively bundled [Qwen3RuntimeBackend].
 * Returns `null` when no native Qwen3-ASR mobile runtime library is linked in the APK.
 */
object Qwen3BackendResolver {

    private const val TAG = "Qwen3BackendResolver"

    private val KNOWN_BACKEND_CLASSES = listOf(
        "com.example.engine.voicejournal.qwen.OnnxQwen3RuntimeBackend",
        "com.example.engine.voicejournal.qwen.GgmlQwen3RuntimeBackend",
        "com.example.engine.voicejournal.qwen.LiteRtQwen3RuntimeBackend"
    )

    @Volatile
    private var registeredBackend: Qwen3RuntimeBackend? = null

    fun registerBackend(backend: Qwen3RuntimeBackend?) {
        registeredBackend = backend
    }

    fun resolve(): Qwen3RuntimeBackend? {
        registeredBackend?.let { return it }

        for (className in KNOWN_BACKEND_CLASSES) {
            try {
                val clazz = Class.forName(className)
                val ctor = clazz.getDeclaredConstructor()
                val instance = ctor.newInstance() as? Qwen3RuntimeBackend
                if (instance != null) {
                    registeredBackend = instance
                    return instance
                }
            } catch (_: ClassNotFoundException) {
                // Optional backend not linked in this build
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to instantiate optional backend $className: ${t.message}")
            }
        }
        return null
    }
}
