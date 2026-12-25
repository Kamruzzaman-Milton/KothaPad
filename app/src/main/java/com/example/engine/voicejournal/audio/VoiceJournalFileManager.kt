package com.example.engine.voicejournal.audio

import android.content.Context
import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Manages transient cache storage and offline retry queue storage for the batch
 * voice-journaling subsystem.
 *
 * Directory layout:
 * - `context.cacheDir/voice_journal/` -> transient `raw_*.pcm`, `trimmed_*.wav`, `upload_*.m4a`
 * - `context.filesDir/voice_journal_queue/` -> durable audio files awaiting offline retry
 *
 * Neither directory is included in [com.example.data.backup.BackupManager] ZIP exports.
 */
class VoiceJournalFileManager(context: Context) {

    private val appContext = context.applicationContext

    val cacheRootDir: File by lazy {
        File(appContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
    }

    val queueRootDir: File by lazy {
        File(appContext.filesDir, QUEUE_DIR_NAME).apply { mkdirs() }
    }

    fun generateSessionId(): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val suffix = UUID.randomUUID().toString().take(6)
        return "${stamp}_$suffix"
    }

    fun createRawPcmFile(sessionId: String): File {
        ensureDir(cacheRootDir)
        return File(cacheRootDir, "raw_${sanitizeId(sessionId)}.pcm")
    }

    fun createRecordedWavFile(sessionId: String): File {
        ensureDir(cacheRootDir)
        return File(cacheRootDir, "recorded_${sanitizeId(sessionId)}.wav")
    }

    fun createTrimmedWavFile(sessionId: String): File {
        ensureDir(cacheRootDir)
        return File(cacheRootDir, "trimmed_${sanitizeId(sessionId)}.wav")
    }

    fun createUploadM4aFile(sessionId: String): File {
        ensureDir(cacheRootDir)
        return File(cacheRootDir, "upload_${sanitizeId(sessionId)}.m4a")
    }

    /**
     * Copies (or moves) an audio file from transient cache into the durable offline retry queue.
     * Never deletes the source until the destination copy has been verified non-empty.
     */
    suspend fun moveToOfflineQueue(
        sourceFile: File,
        sessionId: String
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(sourceFile.exists() && sourceFile.length() > 0L) {
                "Source audio file is missing or empty."
            }
            ensureDir(queueRootDir)
            val ext = sourceFile.extension.ifBlank { "wav" }
            val destFile = File(queueRootDir, "queued_${sanitizeId(sessionId)}.$ext")
            if (sourceFile.absolutePath == destFile.absolutePath) {
                return@runCatching destFile
            }
            sourceFile.copyTo(destFile, overwrite = true)
            check(destFile.exists() && destFile.length() == sourceFile.length()) {
                "Failed to verify queued audio copy."
            }
            if (isInsideCacheDir(sourceFile)) {
                sourceFile.delete()
            }
            destFile
        }
    }

    fun listQueuedFiles(): List<File> {
        if (!queueRootDir.exists()) return emptyList()
        return queueRootDir.listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()
    }

    fun deleteQueuedFile(file: File): Boolean {
        return try {
            if (file.canonicalPath.startsWith(queueRootDir.canonicalPath) && file.exists()) {
                file.delete()
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete queued file ${file.name}", e)
            false
        }
    }

    /**
     * Deletes all transient cache artifacts matching [sessionId] inside `cacheDir/voice_journal/`.
     * Never deletes files stored in `filesDir/voice_journal_queue/`.
     */
    fun cleanupSessionFiles(sessionId: String): Int {
        val safeId = sanitizeId(sessionId)
        if (safeId.isBlank() || !cacheRootDir.exists()) return 0
        var deletedCount = 0
        cacheRootDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.contains(safeId)) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    deletedCount++
                }
            }
        }
        return deletedCount
    }

    /**
     * Sweeps stale transient cache files older than [maxAgeHours].
     * Never touches queued files awaiting offline retry.
     */
    suspend fun cleanupStaleCacheFiles(maxAgeHours: Int = DEFAULT_MAX_AGE_HOURS): Int =
        withContext(Dispatchers.IO) {
            if (!cacheRootDir.exists()) return@withContext 0
            val cutoffMs = System.currentTimeMillis() - (maxAgeHours.coerceAtLeast(1) * 3_600_000L)
            var deletedCount = 0
            cacheRootDir.listFiles()?.forEach { file ->
                if (file.isFile && file.lastModified() < cutoffMs) {
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        deletedCount++
                    }
                }
            }
            if (deletedCount > 0) {
                Log.d(TAG, "Cleaned up $deletedCount stale voice journal cache file(s)")
            }
            deletedCount
        }

    fun hasSufficientStorage(minBytes: Long = MIN_FREE_STORAGE_BYTES): Boolean {
        return try {
            ensureDir(cacheRootDir)
            val stat = StatFs(cacheRootDir.absolutePath)
            stat.availableBytes >= minBytes
        } catch (_: Exception) {
            true
        }
    }

    private fun isInsideCacheDir(file: File): Boolean {
        return try {
            file.canonicalPath.startsWith(cacheRootDir.canonicalPath)
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureDir(dir: File) {
        if (!dir.exists()) {
            dir.mkdirs()
        }
    }

    private fun sanitizeId(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(64)
    }

    companion object {
        private const val TAG = "VoiceJournalFileManager"
        const val CACHE_DIR_NAME = "voice_journal"
        const val QUEUE_DIR_NAME = "voice_journal_queue"
        const val DEFAULT_MAX_AGE_HOURS = 24
        const val MIN_FREE_STORAGE_BYTES = 10L * 1024L * 1024L // 10 MB
    }
}
