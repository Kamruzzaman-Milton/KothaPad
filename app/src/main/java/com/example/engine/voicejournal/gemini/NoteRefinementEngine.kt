package com.example.engine.voicejournal.gemini

import android.util.Log
import com.example.data.preferences.PreferencesManager
import com.example.engine.voicejournal.SecureKeyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Typed error categories for AI Note Refinement.
 */
enum class RefinementErrorCode {
    MissingApiKey,
    EmptyNote,
    NetworkError,
    RateLimited429,
    InvalidKey,
    ServerError,
    EmptyResponse,
    Cancelled
}

/**
 * Unidirectional UI state for standalone AI Note Refinement.
 */
sealed class RefinementState {
    data object Idle : RefinementState()
    data class Refining(val statusMessage: String = "Refining note with Gemini…") : RefinementState()
    data class Success(
        val originalCharCount: Int,
        val refinedCharCount: Int,
        val modelUsed: String
    ) : RefinementState()
    data class Error(
        val message: String,
        val code: RefinementErrorCode
    ) : RefinementState()
}

/**
 * Output payload returned by [NoteRefinementEngine.refine].
 */
data class RefinementResult(
    val refinedText: String,
    val modelUsed: String,
    val originalCharCount: Int,
    val refinedCharCount: Int
)

/**
 * Typed exception for note refinement failures carrying a structured [RefinementErrorCode].
 * Security invariant: messages never include API keys, request URLs, or private note text.
 */
class NoteRefinementException(
    message: String,
    val code: RefinementErrorCode,
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * Standalone AI Note Refinement engine powered by the Gemini Developer REST API (`generateContent`).
 *
 * Reuses [SecureKeyStore] for credentials and [GeminiRestClient] for HTTP execution,
 * error mapping, and API-key redaction. Never logs private journal text or API keys.
 */
class NoteRefinementEngine(
    private val secureKeyStore: SecureKeyStore,
    private val preferencesManager: PreferencesManager
) {
    private val cancelledFlag = AtomicBoolean(false)

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    suspend fun refine(rawNoteText: String): Result<RefinementResult> = withContext(Dispatchers.IO) {
        cancelledFlag.set(false)

        try {
            val apiKey = secureKeyStore.getGeminiApiKey()
            if (apiKey.isNullOrBlank()) {
                return@withContext Result.failure(
                    NoteRefinementException(
                        message = "Add Gemini API key in Settings to refine notes.",
                        code = RefinementErrorCode.MissingApiKey
                    )
                )
            }

            if (rawNoteText.isBlank()) {
                return@withContext Result.failure(
                    NoteRefinementException(
                        message = "Note is empty. Record or write text before refining.",
                        code = RefinementErrorCode.EmptyNote
                    )
                )
            }

            coroutineContext.ensureActive()

            val modelId = runCatching { preferencesManager.refineGeminiModel.first() }
                .getOrNull()?.trim().orEmpty()
                .ifEmpty { PreferencesManager.DEFAULT_REFINE_GEMINI_MODEL }

            val basePrompt = runCatching { preferencesManager.refineCustomPrompt.first() }
                .getOrNull()?.trim().orEmpty()
                .ifEmpty { PreferencesManager.DEFAULT_REFINE_PROMPT }

            val preserveMarkdown = runCatching { preferencesManager.refinePreserveMarkdown.first() }
                .getOrDefault(true)

            val systemPrompt = if (preserveMarkdown) {
                "$basePrompt\n$MARKDOWN_PRESERVATION_GUARD"
            } else {
                basePrompt
            }

            val requestBody = buildRefineRequestJson(
                systemPrompt = systemPrompt,
                rawNoteText = rawNoteText
            )

            if (cancelledFlag.get()) {
                throw CancellationException("Note refinement cancelled.")
            }
            coroutineContext.ensureActive()

            val responseJson = GeminiRestClient.executeGenerateContent(
                modelId = modelId,
                apiKey = apiKey,
                requestBody = requestBody,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                onConnectionChanged = { activeConnection = it }
            )

            if (cancelledFlag.get()) {
                throw CancellationException("Note refinement cancelled.")
            }
            coroutineContext.ensureActive()

            val refinedText = GeminiRestClient.extractTextContent(responseJson)
            val originalLen = rawNoteText.length

            // Guard against blank or suspiciously truncated model outputs so notes are never wiped
            if (refinedText.isBlank()) {
                return@withContext Result.failure(
                    NoteRefinementException(
                        message = "Gemini returned an empty response. Your original note was kept unchanged.",
                        code = RefinementErrorCode.EmptyResponse
                    )
                )
            }
            if (originalLen > TRUNCATION_CHECK_MIN_CHARS &&
                refinedText.length < (originalLen * MIN_RETENTION_RATIO).toInt()
            ) {
                return@withContext Result.failure(
                    NoteRefinementException(
                        message = "Gemini returned a shortened response. Your original note was kept unchanged.",
                        code = RefinementErrorCode.EmptyResponse
                    )
                )
            }

            Result.success(
                RefinementResult(
                    refinedText = refinedText,
                    modelUsed = modelId,
                    originalCharCount = originalLen,
                    refinedCharCount = refinedText.length
                )
            )
        } catch (ce: CancellationException) {
            Result.failure(
                NoteRefinementException(
                    message = "Refinement cancelled.",
                    code = RefinementErrorCode.Cancelled,
                    cause = ce
                )
            )
        } catch (e: NoteRefinementException) {
            Result.failure(e)
        } catch (e: GeminiApiException) {
            val mappedCode = when (e.httpCode) {
                401, 403 -> RefinementErrorCode.InvalidKey
                429 -> RefinementErrorCode.RateLimited429
                in 500..504 -> RefinementErrorCode.ServerError
                else -> RefinementErrorCode.ServerError
            }
            Result.failure(
                NoteRefinementException(
                    message = e.message ?: "Gemini API request failed.",
                    code = mappedCode,
                    cause = e
                )
            )
        } catch (e: UnknownHostException) {
            Result.failure(
                NoteRefinementException(
                    message = "No internet connection. Unable to reach Gemini API.",
                    code = RefinementErrorCode.NetworkError,
                    cause = e
                )
            )
        } catch (e: SocketTimeoutException) {
            Result.failure(
                NoteRefinementException(
                    message = "Gemini API request timed out. Please try again.",
                    code = RefinementErrorCode.NetworkError,
                    cause = e
                )
            )
        } catch (e: ConnectException) {
            Result.failure(
                NoteRefinementException(
                    message = "Could not connect to Gemini API.",
                    code = RefinementErrorCode.NetworkError,
                    cause = e
                )
            )
        } catch (e: IOException) {
            if (cancelledFlag.get()) {
                Result.failure(
                    NoteRefinementException(
                        message = "Refinement cancelled.",
                        code = RefinementErrorCode.Cancelled,
                        cause = e
                    )
                )
            } else {
                Result.failure(
                    NoteRefinementException(
                        message = "Network error communicating with Gemini API.",
                        code = RefinementErrorCode.NetworkError,
                        cause = e
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unexpected note refinement failure: ${e.javaClass.simpleName}")
            Result.failure(
                NoteRefinementException(
                    message = "Refinement failed: ${e.javaClass.simpleName}",
                    code = RefinementErrorCode.ServerError,
                    cause = e
                )
            )
        } finally {
            activeConnection = null
        }
    }

    fun cancel() {
        cancelledFlag.set(true)
        val conn = activeConnection
        if (conn != null) {
            runCatching { conn.disconnect() }
        }
    }

    private fun buildRefineRequestJson(
        systemPrompt: String,
        rawNoteText: String
    ): String {
        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(JSONObject().put("text", systemPrompt))
        )
        val userContent = JSONObject().put(
            "parts",
            JSONArray().put(JSONObject().put("text", rawNoteText))
        )
        val generationConfig = JSONObject()
            .put("temperature", REFINEMENT_TEMPERATURE)

        return JSONObject()
            .put("systemInstruction", systemInstruction)
            .put("contents", JSONArray().put(userContent))
            .put("generationConfig", generationConfig)
            .toString()
    }

    companion object {
        private const val TAG = "NoteRefinementEngine"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 90_000
        private const val REFINEMENT_TEMPERATURE = 0.15
        private const val TRUNCATION_CHECK_MIN_CHARS = 200
        private const val MIN_RETENTION_RATIO = 0.15f

        private const val MARKDOWN_PRESERVATION_GUARD =
            "Important: Keep all existing Markdown syntax (#, ##, - [ ], - [x], ==, **, *, `, ``` code blocks, > quotes, and list markers) completely intact."
    }
}
