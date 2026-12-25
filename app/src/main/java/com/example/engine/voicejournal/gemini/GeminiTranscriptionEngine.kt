package com.example.engine.voicejournal.gemini

import android.util.Base64
import android.util.Log
import com.example.data.preferences.PreferencesManager
import com.example.engine.voicejournal.EngineReadinessStatus
import com.example.engine.voicejournal.SecureKeyStore
import com.example.engine.voicejournal.TranscriptionEngine
import com.example.engine.voicejournal.TranscriptionInput
import com.example.engine.voicejournal.TranscriptionResult
import com.example.engine.voicejournal.VoiceJournalEngineType
import com.example.engine.voicejournal.audio.AudioCompressor
import com.example.engine.voicejournal.audio.VoiceJournalFileManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Typed exception for Gemini REST API failures indicating whether automatic offline/backoff
 * retry via WorkManager is appropriate.
 *
 * Security invariant: messages must NEVER contain the user's API key or full request URL.
 */
class GeminiApiException(
    message: String,
    val httpCode: Int? = null,
    val isRetryable: Boolean = false,
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * Cloud transcription engine backed by the Gemini Developer REST API (`generateContent`).
 *
 * Highlights:
 * - Zero heavy SDK dependency — uses standard [HttpURLConnection] and `org.json.JSONObject`.
 * - Reads credentials exclusively from [SecureKeyStore] and model ID from [PreferencesManager].
 * - Compresses trimmed `.wav` audio to compact AAC-LC `.m4a` via [AudioCompressor] before upload,
 *   falling back transparently to `.wav` if encoding fails.
 * - Never logs or embeds the API key in exceptions or error messages.
 */
class GeminiTranscriptionEngine(
    private val secureKeyStore: SecureKeyStore,
    private val preferencesManager: PreferencesManager,
    private val fileManager: VoiceJournalFileManager
) : TranscriptionEngine {

    override val engineType: VoiceJournalEngineType = VoiceJournalEngineType.GEMINI_API

    private val cancelledFlag = AtomicBoolean(false)

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    override suspend fun checkReadiness(): EngineReadinessStatus {
        val key = secureKeyStore.getGeminiApiKey()
        return if (key.isNullOrBlank()) {
            EngineReadinessStatus.MissingApiKey
        } else {
            EngineReadinessStatus.Ready
        }
    }

    override suspend fun transcribe(
        input: TranscriptionInput,
        onProgress: (Float?, String) -> Unit
    ): Result<TranscriptionResult> = withContext(Dispatchers.IO) {
        cancelledFlag.set(false)
        val startedAt = System.currentTimeMillis()
        var tempCompressedFile: File? = null

        try {
            val apiKey = secureKeyStore.getGeminiApiKey()
            if (apiKey.isNullOrBlank()) {
                return@withContext Result.failure(
                    GeminiApiException(
                        message = "Gemini API key is not configured. Add it in Settings.",
                        isRetryable = false
                    )
                )
            }

            if (!input.audioFile.exists() || input.audioFile.length() == 0L) {
                return@withContext Result.failure(
                    GeminiApiException(
                        message = "Recorded audio file is missing or empty.",
                        isRetryable = false
                    )
                )
            }

            coroutineContext.ensureActive()
            val modelId = resolveModelId()

            // Compress trimmed WAV to lightweight M4A before upload for speed & mobile data savings
            val (uploadFile, mimeType) = if (input.audioFile.extension.equals("m4a", ignoreCase = true)) {
                input.audioFile to MIME_AUDIO_MP4
            } else {
                onProgress(0.15f, "Compressing audio for upload…")
                val m4aTarget = fileManager.createUploadM4aFile("g_${System.currentTimeMillis()}")
                val compressed = AudioCompressor.compressWavToM4a(input.audioFile, m4aTarget)
                    .getOrDefault(input.audioFile)
                if (compressed != input.audioFile && compressed.exists() && compressed.length() > 0L) {
                    tempCompressedFile = compressed
                    compressed to MIME_AUDIO_MP4
                } else {
                    input.audioFile to MIME_AUDIO_WAV
                }
            }

            if (cancelledFlag.get()) throw CancellationException("Gemini transcription cancelled.")
            coroutineContext.ensureActive()

            val fileBytesLength = uploadFile.length()
            if (fileBytesLength > MAX_INLINE_AUDIO_BYTES) {
                val mb = String.format("%.1f", fileBytesLength / (1024.0 * 1024.0))
                return@withContext Result.failure(
                    GeminiApiException(
                        message = "Audio payload ($mb MB) exceeds the 14 MB upload limit. Record a shorter clip or enable silence trimming.",
                        isRetryable = false
                    )
                )
            }

            onProgress(0.35f, "Encoding audio payload…")
            val audioBytes = uploadFile.readBytes()
            val base64Audio = Base64.encodeToString(audioBytes, Base64.NO_WRAP)

            val requestBody = buildTranscribeRequestJson(
                base64Audio = base64Audio,
                mimeType = mimeType
            )

            if (cancelledFlag.get()) throw CancellationException("Gemini transcription cancelled.")
            coroutineContext.ensureActive()

            onProgress(0.55f, "Transcribing with Gemini…")
            val responseJson = GeminiRestClient.executeGenerateContent(
                modelId = modelId,
                apiKey = apiKey,
                requestBody = requestBody,
                connectTimeoutMs = TRANSCRIBE_CONNECT_TIMEOUT_MS,
                readTimeoutMs = TRANSCRIBE_READ_TIMEOUT_MS,
                onConnectionChanged = { activeConnection = it }
            )

            onProgress(0.90f, "Formatting transcript…")
            val rawText = GeminiRestClient.extractTextContent(responseJson).trim()
            val elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)

            Result.success(
                TranscriptionResult(
                    rawText = rawText,
                    engineType = VoiceJournalEngineType.GEMINI_API,
                    processingDurationMs = elapsedMs,
                    detectedLanguage = "auto-bn-en"
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: GeminiApiException) {
            Result.failure(e)
        } catch (e: UnknownHostException) {
            Result.failure(
                GeminiApiException(
                    message = "No internet connection. Unable to reach Gemini API.",
                    isRetryable = true,
                    cause = e
                )
            )
        } catch (e: SocketTimeoutException) {
            Result.failure(
                GeminiApiException(
                    message = "Gemini API request timed out.",
                    isRetryable = true,
                    cause = e
                )
            )
        } catch (e: ConnectException) {
            Result.failure(
                GeminiApiException(
                    message = "Could not connect to Gemini API.",
                    isRetryable = true,
                    cause = e
                )
            )
        } catch (e: IOException) {
            if (cancelledFlag.get()) {
                Result.failure(CancellationException("Gemini transcription cancelled."))
            } else {
                Result.failure(
                    GeminiApiException(
                        message = "Network error communicating with Gemini API.",
                        isRetryable = true,
                        cause = e
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unexpected Gemini transcription failure: ${e.javaClass.simpleName}")
            Result.failure(
                GeminiApiException(
                    message = "Transcription failed: ${e.message ?: e.javaClass.simpleName}",
                    isRetryable = false,
                    cause = e
                )
            )
        } finally {
            activeConnection = null
            tempCompressedFile?.let { file ->
                runCatching { file.delete() }
            }
        }
    }

    /**
     * Performs a lightweight text-only ping to verify the saved API key and model ID.
     */
    suspend fun testConnection(overrideModelId: String? = null): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = secureKeyStore.getGeminiApiKey()
        if (apiKey.isNullOrBlank()) {
            return@withContext Result.failure(
                GeminiApiException("No Gemini API key saved yet.", isRetryable = false)
            )
        }

        val modelId = overrideModelId?.trim()?.takeIf { it.isNotEmpty() } ?: resolveModelId()
        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", "Reply with OK only."))
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.0)
                    .put("maxOutputTokens", 8)
            )
        }.toString()

        try {
            val responseJson = GeminiRestClient.executeGenerateContent(
                modelId = modelId,
                apiKey = apiKey,
                requestBody = payload,
                connectTimeoutMs = PING_CONNECT_TIMEOUT_MS,
                readTimeoutMs = PING_READ_TIMEOUT_MS,
                onConnectionChanged = { activeConnection = it }
            )
            val reply = GeminiRestClient.extractTextContent(responseJson).trim().ifEmpty { "OK" }
            Result.success("Connected to $modelId ($reply)")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: GeminiApiException) {
            Result.failure(e)
        } catch (e: UnknownHostException) {
            Result.failure(GeminiApiException("No internet connection.", isRetryable = true, cause = e))
        } catch (e: SocketTimeoutException) {
            Result.failure(GeminiApiException("Connection timed out.", isRetryable = true, cause = e))
        } catch (e: Exception) {
            Result.failure(
                GeminiApiException(
                    message = "Connection test failed: ${e.message ?: e.javaClass.simpleName}",
                    isRetryable = false,
                    cause = e
                )
            )
        } finally {
            activeConnection = null
        }
    }

    override fun cancel() {
        cancelledFlag.set(true)
        val conn = activeConnection
        if (conn != null) {
            runCatching { conn.disconnect() }
        }
    }

    override fun release() {
        cancel()
    }

    private suspend fun resolveModelId(): String {
        val raw = runCatching { preferencesManager.vjGeminiModel.first() }.getOrNull()
        val cleaned = raw?.trim().orEmpty()
        return if (cleaned.isNotEmpty()) cleaned else DEFAULT_MODEL_ID
    }

    private fun buildTranscribeRequestJson(base64Audio: String, mimeType: String): String {
        val textPart = JSONObject().put("text", STRICT_TRANSCRIPTION_PROMPT)
        val audioPart = JSONObject().put(
            "inline_data",
            JSONObject()
                .put("mime_type", mimeType)
                .put("data", base64Audio)
        )
        val parts = JSONArray()
            .put(textPart)
            .put(audioPart)
        val content = JSONObject().put("parts", parts)
        val generationConfig = JSONObject().put("temperature", 0.0)

        return JSONObject()
            .put("contents", JSONArray().put(content))
            .put("generationConfig", generationConfig)
            .toString()
    }

    companion object {
        private const val TAG = "GeminiTranscribeEngine"
        const val DEFAULT_MODEL_ID = "gemini-2.5-flash"

        private const val MIME_AUDIO_MP4 = "audio/mp4"
        private const val MIME_AUDIO_WAV = "audio/wav"

        private const val TRANSCRIBE_CONNECT_TIMEOUT_MS = 20_000
        private const val TRANSCRIBE_READ_TIMEOUT_MS = 120_000
        private const val PING_CONNECT_TIMEOUT_MS = 10_000
        private const val PING_READ_TIMEOUT_MS = 20_000

        // Leave headroom for Base64 expansion (~33%) & JSON envelope under REST 20 MB limit
        private const val MAX_INLINE_AUDIO_BYTES = 14L * 1024L * 1024L

        const val STRICT_TRANSCRIPTION_PROMPT =
            "Transcribe the following audio recording verbatim in the exact language(s) spoken. Preserve Bengali words in Bengali script and English words in English script (do NOT translate between Bengali and English, and handle code-switching naturally). Add accurate Bengali punctuation (। , ? !) and English punctuation where appropriate, and insert clean paragraph breaks for natural topic shifts. Do NOT summarize, explain, answer questions, add greetings, or include any commentary. Output ONLY the transcribed text."
    }
}

/**
 * Shared lightweight REST client helpers for Gemini `generateContent` calls,
 * used by both [GeminiTranscriptionEngine] and [NoteRefinementEngine].
 *
 * Security invariant: API keys and request URLs are never logged or embedded in error messages.
 */
internal object GeminiRestClient {

    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"

    fun executeGenerateContent(
        modelId: String,
        apiKey: String,
        requestBody: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        onConnectionChanged: (HttpURLConnection?) -> Unit
    ): JSONObject {
        val encodedModel = URLEncoder.encode(modelId, "UTF-8")
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val endpoint = "$BASE_URL/$encodedModel:generateContent?key=$encodedKey"

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Accept", "application/json")
        }
        onConnectionChanged(connection)

        try {
            BufferedWriter(OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8)).use { writer ->
                writer.write(requestBody)
                writer.flush()
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val bodyText = stream?.let { input ->
                BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { it.readText() }
            }.orEmpty()

            if (code in 200..299) {
                return JSONObject(bodyText)
            }

            val apiErrorMessage = extractApiErrorMessage(bodyText)
            val safeErrorMessage = sanitizeErrorMessage(apiErrorMessage, apiKey)
            throw mapHttpError(code, safeErrorMessage)
        } finally {
            runCatching { connection.disconnect() }
            onConnectionChanged(null)
        }
    }

    fun mapHttpError(code: Int, detail: String?): GeminiApiException {
        val suffix = if (!detail.isNullOrBlank()) " ($detail)" else ""
        return when (code) {
            401, 403 -> GeminiApiException(
                message = "Invalid or unauthorized Gemini API key. Check Settings$suffix",
                httpCode = code,
                isRetryable = false
            )
            404 -> GeminiApiException(
                message = "Gemini model not found. Verify the Model ID in Settings$suffix",
                httpCode = code,
                isRetryable = false
            )
            429 -> GeminiApiException(
                message = "Gemini rate limit reached. Please try again shortly$suffix",
                httpCode = code,
                isRetryable = true
            )
            in 500..504 -> GeminiApiException(
                message = "Gemini service temporarily unavailable (HTTP $code)$suffix",
                httpCode = code,
                isRetryable = true
            )
            400 -> GeminiApiException(
                message = "Gemini rejected the request$suffix",
                httpCode = code,
                isRetryable = false
            )
            else -> GeminiApiException(
                message = "Gemini API error (HTTP $code)$suffix",
                httpCode = code,
                isRetryable = code >= 500
            )
        }
    }

    fun extractApiErrorMessage(bodyText: String): String? {
        if (bodyText.isBlank()) return null
        return runCatching {
            val json = JSONObject(bodyText)
            json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun sanitizeErrorMessage(raw: String?, apiKey: String): String? {
        if (raw.isNullOrBlank()) return null
        var cleaned = raw.replace(apiKey, "[REDACTED]")
        cleaned = cleaned.replace(Regex("key=[^&\\s]+", RegexOption.IGNORE_CASE), "key=[REDACTED]")
        return cleaned.take(180)
    }

    fun extractTextContent(response: JSONObject): String {
        val errorObj = response.optJSONObject("error")
        if (errorObj != null) {
            val msg = errorObj.optString("message", "Unknown Gemini API error")
            val code = errorObj.optInt("code", 0).takeIf { it > 0 }
            throw GeminiApiException(
                message = msg.take(180),
                httpCode = code,
                isRetryable = code == 429 || (code != null && code in 500..504)
            )
        }

        val promptFeedback = response.optJSONObject("promptFeedback")
        val blockReason = promptFeedback?.optString("blockReason").orEmpty()
        if (blockReason.isNotBlank() && blockReason != "BLOCK_REASON_UNSPECIFIED") {
            throw GeminiApiException(
                message = "Request was blocked by Gemini safety policy ($blockReason).",
                isRetryable = false
            )
        }

        val candidates = response.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            throw GeminiApiException(
                message = "Gemini returned no response candidates.",
                isRetryable = false
            )
        }

        val firstCandidate = candidates.getJSONObject(0)
        val finishReason = firstCandidate.optString("finishReason").orEmpty()
        val content = firstCandidate.optJSONObject("content")
        val parts = content?.optJSONArray("parts")

        val textBuilder = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val partText = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (partText.isNotEmpty()) {
                    if (textBuilder.isNotEmpty()) textBuilder.append("\n")
                    textBuilder.append(partText)
                }
            }
        }

        val resultText = textBuilder.toString().trim()
        if (resultText.isEmpty() && finishReason.isNotBlank() && finishReason != "STOP") {
            throw GeminiApiException(
                message = "Gemini stopped without output ($finishReason).",
                isRetryable = false
            )
        }

        return resultText
    }
}
