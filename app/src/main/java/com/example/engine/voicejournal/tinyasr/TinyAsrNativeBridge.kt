package com.example.engine.voicejournal.tinyasr

import android.os.Build
import android.util.Log
import org.json.JSONArray

/**
 * Callback invoked from native TinyASR worker threads with decoded progress in `[0f, 1f]`.
 */
interface TinyAsrProgressCallback {
    fun onProgress(progressFraction: Float, statusMessage: String)
}

/**
 * Diagnostic result of attempting to load `libtinyasr-jni.so`.
 */
sealed class RuntimeLoadResult {
    data class Loaded(val apiVersion: Int) : RuntimeLoadResult()
    data class Unavailable(val reason: String, val detail: String? = null) : RuntimeLoadResult()
}

/**
 * Crash-proof Kotlin wrapper around KothaPad's JNI bridge (`native/tinyasr/tinyasr_jni.cpp`)
 * for upstream `dkaraush/tinyasr` (C API v10).
 *
 * Safety invariants:
 * - NEVER calls `System.loadLibrary` inside a static `init {}` block.
 * - All library loading is guarded inside `@Synchronized ensureLoaded()` so missing `.so`,
 *   ABI mismatches, or Android 15+/16 16 KB page-size errors degrade gracefully to
 *   [RuntimeLoadResult.Unavailable] without crashing startup or Settings.
 */
object TinyAsrNativeBridge {

    private const val TAG = "TinyAsrNativeBridge"
    const val LIBRARY_NAME = "tinyasr-jni"
    const val EXPECTED_API_VERSION = 10

    @Volatile
    private var cachedLoadResult: RuntimeLoadResult? = null

    /**
     * Attempts to load `libtinyasr-jni.so` once and caches the diagnostic outcome.
     */
    @Synchronized
    fun ensureLoaded(): RuntimeLoadResult {
        cachedLoadResult?.let { return it }

        val supportedAbis = Build.SUPPORTED_ABIS?.joinToString(", ") ?: "unknown"
        val result = try {
            System.loadLibrary(LIBRARY_NAME)
            val version = try {
                nativeGetApiVersion()
            } catch (t: Throwable) {
                Log.w(TAG, "lib$LIBRARY_NAME.so loaded but version probe failed", t)
                EXPECTED_API_VERSION
            }
            RuntimeLoadResult.Loaded(apiVersion = version)
        } catch (e: UnsatisfiedLinkError) {
            val raw = e.message.orEmpty()
            val friendly = when {
                raw.contains("not found", ignoreCase = true) ||
                    raw.contains("dlopen failed: library", ignoreCase = true) ->
                    "TinyASR native runtime (lib$LIBRARY_NAME.so) is not bundled in this build."
                raw.contains("page size", ignoreCase = true) ||
                    raw.contains("16 KB", ignoreCase = true) ||
                    raw.contains("LOAD segment", ignoreCase = true) ->
                    "TinyASR native library is not 16 KB page-aligned for this Android device."
                raw.contains("ABI", ignoreCase = true) ||
                    raw.contains("wrong ELF class", ignoreCase = true) ||
                    raw.contains("emachine", ignoreCase = true) ->
                    "TinyASR native library ABI mismatch (device ABIs: $supportedAbis; expected arm64-v8a)."
                else ->
                    "TinyASR native runtime failed to load on this device ($supportedAbis)."
            }
            RuntimeLoadResult.Unavailable(reason = friendly, detail = raw.takeIf { it.isNotBlank() })
        } catch (e: SecurityException) {
            RuntimeLoadResult.Unavailable(
                reason = "System security policy blocked loading lib$LIBRARY_NAME.so.",
                detail = e.message
            )
        } catch (t: Throwable) {
            RuntimeLoadResult.Unavailable(
                reason = "Unexpected error loading TinyASR native runtime.",
                detail = t.message
            )
        }

        cachedLoadResult = result
        return result
    }

    fun isLoaded(): Boolean = cachedLoadResult is RuntimeLoadResult.Loaded

    /**
     * Clears the cached load result (primarily useful for tests or after dynamic diagnostics).
     */
    @Synchronized
    internal fun resetCacheForRetry() {
        cachedLoadResult = null
    }

    fun getNativeApiVersion(): Int {
        val loaded = ensureLoaded()
        if (loaded !is RuntimeLoadResult.Loaded) return -1
        return nativeGetApiVersion()
    }

    /**
     * Loads the uncompressed `.tzf` ASR model and required `silero_vad.onnx` model from disk.
     * Optionally attaches `tinypar.tpar` when [tinyParPath] is non-blank.
     *
     * Throws [IllegalStateException] if the runtime is unavailable or native loading fails.
     */
    fun createHandle(
        modelPath: String,
        tinyParPath: String?,
        vadPath: String?,
        languageCode: String = "bn",
        numThreads: Int = 0
    ): Long {
        val loaded = ensureLoaded()
        if (loaded is RuntimeLoadResult.Unavailable) {
            throw IllegalStateException(loaded.reason)
        }
        return nativeCreateHandle(
            modelPath = modelPath,
            tinyParPath = tinyParPath?.takeIf { it.isNotBlank() },
            vadPath = vadPath?.takeIf { it.isNotBlank() },
            languageCode = languageCode.ifBlank { "bn" },
            numThreads = numThreads.coerceAtLeast(0)
        )
    }

    /**
     * Attaches or detaches (`null`/blank) the optional `tinypar.tpar` paragraph-splitting model.
     */
    fun setParagraphModel(handle: Long, tinyParPath: String?): Boolean {
        if (handle == 0L || !isLoaded()) return false
        return nativeSetParagraphModel(handle, tinyParPath?.takeIf { it.isNotBlank() })
    }

    /**
     * Feeds 16 kHz mono float PCM (`[-1f, 1f]`) through TinyASR's bounded full-context file API
     * and returns formatted transcript text (preserving `tinypar` paragraph breaks when enabled).
     */
    fun transcribePcm(
        handle: Long,
        pcmSamples: FloatArray,
        sampleRate: Int = 16_000,
        beamSize: Int = 4,
        enablePunctuation: Boolean = true,
        enableParagraphSplit: Boolean = true,
        enableVad: Boolean = true,
        progressCallback: TinyAsrProgressCallback? = null
    ): String {
        val loaded = ensureLoaded()
        if (loaded is RuntimeLoadResult.Unavailable) {
            throw IllegalStateException(loaded.reason)
        }
        if (handle == 0L) {
            throw IllegalStateException("TinyASR handle is not initialized.")
        }
        val rawJsonl = nativeTranscribePcm(
            handle = handle,
            pcmSamples = pcmSamples,
            sampleRate = sampleRate,
            beamSize = beamSize.coerceIn(1, 8),
            enablePunctuation = enablePunctuation,
            enableParagraphSplit = enableParagraphSplit,
            enableVad = enableVad,
            progressCallback = progressCallback
        )
        return joinJsonLinesToText(rawJsonl)
    }

    /**
     * Cooperatively cancels an in-flight [transcribePcm] call on [handle].
     */
    fun cancel(handle: Long) {
        if (handle == 0L || !isLoaded()) return
        nativeCancel(handle)
    }

    /**
     * Idempotently frees native resources associated with [handle].
     */
    fun destroyHandle(handle: Long) {
        if (handle == 0L || !isLoaded()) return
        nativeDestroyHandle(handle)
    }

    /**
     * Parses JSONL arrays emitted by `tinyasr_file_next()` (`[{"text":"...","start":...,"end":...,"join":true}]`)
     * into readable UTF-8 text while respecting `tinypar` newline tokens (`"\n"`, `"\n\n"`).
     */
    fun joinJsonLinesToText(rawJsonl: String): String {
        if (rawJsonl.isBlank()) return ""
        val sb = StringBuilder()
        var suppressNextSpace = true

        rawJsonl.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val arr = try {
                JSONArray(trimmed)
            } catch (_: Exception) {
                return@forEach
            }
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optString("text", "")
                if (text.isEmpty()) continue
                val join = obj.optBoolean("join", false)
                if (text == "\n" || text == "\n\n") {
                    while (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
                        sb.deleteCharAt(sb.length - 1)
                    }
                    sb.append(text)
                    suppressNextSpace = true
                } else {
                    if (!suppressNextSpace && !join && sb.isNotEmpty()) {
                        sb.append(' ')
                    }
                    sb.append(text)
                    suppressNextSpace = false
                }
            }
        }
        return sb.toString().trim()
    }

    private external fun nativeGetApiVersion(): Int

    private external fun nativeCreateHandle(
        modelPath: String,
        tinyParPath: String?,
        vadPath: String?,
        languageCode: String,
        numThreads: Int
    ): Long

    private external fun nativeSetParagraphModel(
        handle: Long,
        tinyParPath: String?
    ): Boolean

    private external fun nativeTranscribePcm(
        handle: Long,
        pcmSamples: FloatArray,
        sampleRate: Int,
        beamSize: Int,
        enablePunctuation: Boolean,
        enableParagraphSplit: Boolean,
        enableVad: Boolean,
        progressCallback: TinyAsrProgressCallback?
    ): String

    private external fun nativeCancel(handle: Long)

    private external fun nativeDestroyHandle(handle: Long)
}
