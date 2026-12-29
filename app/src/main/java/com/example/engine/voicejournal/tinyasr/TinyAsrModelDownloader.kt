package com.example.engine.voicejournal.tinyasr

import android.util.Log
import com.example.engine.voicejournal.ModelAssetManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Lightweight, resumable-safe direct HTTP downloader for TinyASR model components using
 * standard [HttpURLConnection] (zero extra dependencies, matching `GeminiTranscriptionEngine`).
 *
 * Key guarantees:
 * - Follows HTTP 301/302/303/307/308 redirects explicitly (up to 5 hops) for signed Hugging Face CDN URLs.
 * - Writes exclusively to `.part` temporary files inside `filesDir/voice_models/tiny_asr_bn/.tmp/`.
 * - Validates content type (rejects HTML error pages) and minimum byte size before atomic install.
 * - Transparently decompresses gzipped upstream files inside [ModelAssetManager.installDownloadedTinyAsrFile].
 * - Supports independent per-component cancellation and cleans incomplete `.part` files.
 */
class TinyAsrModelDownloader(
    private val modelAssetManager: ModelAssetManager,
    private val onAssetInstalled: suspend () -> Unit = {}
) {
    private val _downloadStates = MutableStateFlow<Map<TinyAsrAssetComponent, ComponentDownloadState>>(
        TinyAsrAssetComponent.entries.associateWith { ComponentDownloadState.Idle }
    )
    val downloadStates: StateFlow<Map<TinyAsrAssetComponent, ComponentDownloadState>> =
        _downloadStates.asStateFlow()

    private val cancelFlags = ConcurrentHashMap<TinyAsrAssetComponent, AtomicBoolean>()
    private val activeConnections = ConcurrentHashMap<TinyAsrAssetComponent, HttpURLConnection>()

    /**
     * Downloads a single [TinyAsrAssetComponent], validates integrity, decompresses if gzipped,
     * swaps atomically into `filesDir/voice_models/tiny_asr_bn/`, and notifies [onAssetInstalled].
     */
    suspend fun downloadComponent(
        component: TinyAsrAssetComponent,
        onProgress: (ComponentDownloadState) -> Unit = {}
    ): DownloadResult = withContext(Dispatchers.IO) {
        val flag = cancelFlags.getOrPut(component) { AtomicBoolean(false) }
        flag.set(false)

        val tmpDir = modelAssetManager.getTinyAsrTempDir().apply { mkdirs() }
        val partFile = File(tmpDir, "${component.remoteFileName}.part")
        if (partFile.exists()) {
            runCatching { partFile.delete() }
        }

        fun emitState(state: ComponentDownloadState) {
            _downloadStates.value = _downloadStates.value.toMutableMap().apply {
                put(component, state)
            }
            onProgress(state)
        }

        emitState(ComponentDownloadState.Connecting)

        var conn: HttpURLConnection? = null
        try {
            val openResult = openConnectionFollowingRedirects(component.downloadUrl, flag)
            conn = openResult.first
            activeConnections[component] = conn

            val contentType = conn.contentType.orEmpty().lowercase()
            if (contentType.contains("text/html") || contentType.contains("application/json")) {
                throw IOException("Server returned unexpected response instead of model file.")
            }

            val remoteContentLength = conn.contentLengthLong
            val expectedTotalBytes = if (remoteContentLength > 0L) {
                remoteContentLength
            } else {
                component.expectedCompressedBytes
            }

            var bytesDownloaded = 0L
            var lastEmitTimeMs = 0L
            var lastEmitPercent = -1
            val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)

            BufferedInputStream(conn.inputStream, DOWNLOAD_BUFFER_SIZE).use { input ->
                BufferedOutputStream(FileOutputStream(partFile), DOWNLOAD_BUFFER_SIZE).use { output ->
                    while (true) {
                        coroutineContext.ensureActive()
                        if (flag.get()) {
                            throw CancellationException("Download cancelled by user.")
                        }

                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        bytesDownloaded += read

                        val now = System.currentTimeMillis()
                        val percent = if (expectedTotalBytes > 0L) {
                            ((bytesDownloaded * 100L) / expectedTotalBytes).toInt().coerceIn(0, 99)
                        } else {
                            0
                        }
                        if (percent != lastEmitPercent || now - lastEmitTimeMs >= PROGRESS_THROTTLE_MS) {
                            lastEmitTimeMs = now
                            lastEmitPercent = percent
                            emitState(
                                ComponentDownloadState.Downloading(
                                    bytesDownloaded = bytesDownloaded,
                                    totalBytes = expectedTotalBytes,
                                    percent = percent
                                )
                            )
                        }
                    }
                    output.flush()
                }
            }

            coroutineContext.ensureActive()
            if (flag.get()) {
                throw CancellationException("Download cancelled by user.")
            }

            // Sanity verification: reject truncated files or tiny error payloads
            val minCompressedThreshold = (component.expectedCompressedBytes * 0.25)
                .toLong()
                .coerceAtLeast(MIN_DOWNLOAD_SANITY_BYTES)
            if (bytesDownloaded < minCompressedThreshold || partFile.length() < minCompressedThreshold) {
                throw IOException(
                    "Downloaded file looks incomplete (${bytesDownloaded} bytes received). Please retry."
                )
            }

            emitState(ComponentDownloadState.Verifying)

            val installResult = modelAssetManager.installDownloadedTinyAsrFile(
                component = component,
                downloadedPartFile = partFile
            )
            val installedFile = installResult.getOrElse { err ->
                throw IOException(err.message ?: "Failed to verify and install ${component.installedFileName}.")
            }

            onAssetInstalled()
            emitState(ComponentDownloadState.Completed)
            DownloadResult.Success(component = component, installedFile = installedFile)
        } catch (_: CancellationException) {
            runCatching { partFile.delete() }
            emitState(ComponentDownloadState.Idle)
            DownloadResult.Cancelled
        } catch (e: UnknownHostException) {
            runCatching { partFile.delete() }
            val msg = "No internet connection. Check your network and try again."
            emitState(ComponentDownloadState.Error(msg))
            DownloadResult.Failed(userMessage = msg, isRetryable = true)
        } catch (e: SocketTimeoutException) {
            runCatching { partFile.delete() }
            val msg = "Download timed out. Please retry on a stable connection."
            emitState(ComponentDownloadState.Error(msg))
            DownloadResult.Failed(userMessage = msg, isRetryable = true)
        } catch (e: IOException) {
            runCatching { partFile.delete() }
            val msg = if (flag.get()) {
                emitState(ComponentDownloadState.Idle)
                return@withContext DownloadResult.Cancelled
            } else {
                e.message?.takeIf { it.isNotBlank() } ?: "Download failed due to a network or storage error."
            }
            Log.w(TAG, "Download failed for ${component.name}: ${e.javaClass.simpleName}")
            emitState(ComponentDownloadState.Error(msg))
            DownloadResult.Failed(userMessage = msg, isRetryable = true)
        } catch (e: Exception) {
            runCatching { partFile.delete() }
            val msg = e.message?.takeIf { it.isNotBlank() } ?: "Unexpected error downloading model."
            Log.w(TAG, "Unexpected download failure for ${component.name}: ${e.javaClass.simpleName}")
            emitState(ComponentDownloadState.Error(msg))
            DownloadResult.Failed(userMessage = msg, isRetryable = false)
        } finally {
            activeConnections.remove(component)
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * Cooperatively cancels an active download for [component] and removes any partial file.
     */
    fun cancelDownload(component: TinyAsrAssetComponent) {
        cancelFlags.getOrPut(component) { AtomicBoolean(false) }.set(true)
        activeConnections.remove(component)?.let { active ->
            runCatching { active.disconnect() }
        }
        val partFile = File(modelAssetManager.getTinyAsrTempDir(), "${component.remoteFileName}.part")
        runCatching {
            if (partFile.exists()) partFile.delete()
        }
        _downloadStates.value = _downloadStates.value.toMutableMap().apply {
            put(component, ComponentDownloadState.Idle)
        }
    }

    fun resetErrorState(component: TinyAsrAssetComponent) {
        val current = _downloadStates.value[component]
        if (current is ComponentDownloadState.Error || current is ComponentDownloadState.Completed) {
            _downloadStates.value = _downloadStates.value.toMutableMap().apply {
                put(component, ComponentDownloadState.Idle)
            }
        }
    }

    private fun openConnectionFollowingRedirects(
        startUrl: String,
        cancelFlag: AtomicBoolean
    ): Pair<HttpURLConnection, String> {
        var currentUrl = startUrl
        for (hop in 0..MAX_REDIRECT_HOPS) {
            if (cancelFlag.get()) {
                throw CancellationException("Download cancelled.")
            }
            val parsed = URL(currentUrl)
            if (parsed.protocol != "https" && parsed.protocol != "http") {
                throw IOException("Unsupported download protocol.")
            }
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false // Handle cross-host/protocol redirects manually
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", "KothaPad-Android")
                setRequestProperty("Accept-Encoding", "identity")
            }
            conn.connect()
            val code = conn.responseCode
            if (code in REDIRECT_CODES) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Server redirect missing target location.")
                }
                currentUrl = URL(parsed, location).toString()
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IOException("Download server returned HTTP $code.")
            }
            return conn to currentUrl
        }
        throw IOException("Too many redirects while resolving model download URL.")
    }

    companion object {
        private const val TAG = "TinyAsrModelDownloader"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val MAX_REDIRECT_HOPS = 5
        private const val DOWNLOAD_BUFFER_SIZE = 64 * 1024
        private const val PROGRESS_THROTTLE_MS = 120L
        private const val MIN_DOWNLOAD_SANITY_BYTES = 16L * 1024L
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
