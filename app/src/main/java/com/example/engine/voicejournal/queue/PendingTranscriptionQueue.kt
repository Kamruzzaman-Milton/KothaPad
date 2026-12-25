package com.example.engine.voicejournal.queue

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.example.engine.voicejournal.VoiceJournalEngineType
import com.example.engine.voicejournal.audio.VoiceJournalFileManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class PendingJobStatus {
    PENDING,
    PROCESSING,
    FAILED_PERMANENT;

    companion object {
        fun fromName(name: String?): PendingJobStatus =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: PENDING
    }
}

data class PendingTranscriptionJob(
    val id: String,
    val targetNoteId: Long,
    val audioFilePath: String,
    val engineType: VoiceJournalEngineType,
    val createdAt: Long,
    val durationMs: Long,
    val retryCount: Int = 0,
    val lastError: String? = null,
    val status: PendingJobStatus = PendingJobStatus.PENDING
)

/**
 * Thread-safe persistent offline retry queue backed by `filesDir/voice_journal_queue/queue.json`.
 *
 * Uses atomic temp-file writes under a [Mutex] so crashes or process kills never corrupt
 * queued voice journal audio metadata.
 */
class PendingTranscriptionQueue(
    context: Context,
    private val fileManager: VoiceJournalFileManager
) {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private val manifestFile: File
        get() = File(fileManager.queueRootDir, MANIFEST_FILE_NAME)

    private val _jobsFlow = MutableStateFlow<List<PendingTranscriptionJob>>(emptyList())
    val jobsFlow: StateFlow<List<PendingTranscriptionJob>> = _jobsFlow.asStateFlow()

    private val _pendingCountFlow = MutableStateFlow(0)
    val pendingCountFlow: StateFlow<Int> = _pendingCountFlow.asStateFlow()

    @Volatile
    private var loaded = false

    suspend fun ensureLoaded(): List<PendingTranscriptionJob> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!loaded) {
                val parsed = readManifestLocked()
                updateFlowsLocked(parsed)
                loaded = true
            }
            _jobsFlow.value
        }
    }

    suspend fun enqueue(
        targetNoteId: Long,
        audioFile: File,
        engineType: VoiceJournalEngineType,
        durationMs: Long,
        lastError: String? = null
    ): PendingTranscriptionJob = withContext(Dispatchers.IO) {
        val job = PendingTranscriptionJob(
            id = UUID.randomUUID().toString(),
            targetNoteId = targetNoteId,
            audioFilePath = audioFile.absolutePath,
            engineType = engineType,
            createdAt = System.currentTimeMillis(),
            durationMs = durationMs.coerceAtLeast(0L),
            retryCount = 0,
            lastError = lastError?.take(240),
            status = PendingJobStatus.PENDING
        )
        mutex.withLock {
            ensureLoadedLocked()
            val updated = _jobsFlow.value + job
            writeManifestLocked(updated)
            updateFlowsLocked(updated)
        }
        job
    }

    suspend fun getPendingJobs(): List<PendingTranscriptionJob> = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            _jobsFlow.value.filter { it.status == PendingJobStatus.PENDING }
                .sortedBy { it.createdAt }
        }
    }

    suspend fun resetProcessingToPending() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            var changed = false
            val updated = _jobsFlow.value.map { job ->
                if (job.status == PendingJobStatus.PROCESSING) {
                    changed = true
                    job.copy(status = PendingJobStatus.PENDING)
                } else {
                    job
                }
            }
            if (changed) {
                writeManifestLocked(updated)
                updateFlowsLocked(updated)
            }
        }
    }

    suspend fun markProcessing(jobId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            val updated = _jobsFlow.value.map { job ->
                if (job.id == jobId) job.copy(status = PendingJobStatus.PROCESSING) else job
            }
            writeManifestLocked(updated)
            updateFlowsLocked(updated)
        }
    }

    suspend fun markFailedAttempt(
        jobId: String,
        errorMessage: String,
        permanent: Boolean
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            val updated = _jobsFlow.value.map { job ->
                if (job.id == jobId) {
                    val nextRetries = job.retryCount + 1
                    val nextStatus = if (permanent || nextRetries >= MAX_AUTO_RETRIES) {
                        PendingJobStatus.FAILED_PERMANENT
                    } else {
                        PendingJobStatus.PENDING
                    }
                    job.copy(
                        retryCount = nextRetries,
                        lastError = errorMessage.take(240),
                        status = nextStatus
                    )
                } else {
                    job
                }
            }
            writeManifestLocked(updated)
            updateFlowsLocked(updated)
        }
    }

    suspend fun removeJob(jobId: String, deleteAudioFile: Boolean) = withContext(Dispatchers.IO) {
        var fileToDelete: File? = null
        mutex.withLock {
            ensureLoadedLocked()
            val target = _jobsFlow.value.firstOrNull { it.id == jobId }
            if (target != null && deleteAudioFile) {
                fileToDelete = File(target.audioFilePath)
            }
            val updated = _jobsFlow.value.filterNot { it.id == jobId }
            writeManifestLocked(updated)
            updateFlowsLocked(updated)
        }
        fileToDelete?.let { file ->
            fileManager.deleteQueuedFile(file)
        }
    }

    suspend fun clearFailed(): Int = withContext(Dispatchers.IO) {
        val filesToDelete = mutableListOf<File>()
        var removedCount = 0
        mutex.withLock {
            ensureLoadedLocked()
            val remaining = mutableListOf<PendingTranscriptionJob>()
            for (job in _jobsFlow.value) {
                if (job.status == PendingJobStatus.FAILED_PERMANENT) {
                    removedCount++
                    filesToDelete.add(File(job.audioFilePath))
                } else {
                    remaining.add(job)
                }
            }
            if (removedCount > 0) {
                writeManifestLocked(remaining)
                updateFlowsLocked(remaining)
            }
        }
        filesToDelete.forEach { file ->
            fileManager.deleteQueuedFile(file)
        }
        removedCount
    }

    suspend fun retryAllNow(context: Context = appContext) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked()
            val updated = _jobsFlow.value.map { job ->
                if (job.status != PendingJobStatus.PROCESSING) {
                    job.copy(
                        status = PendingJobStatus.PENDING,
                        retryCount = 0
                    )
                } else {
                    job
                }
            }
            writeManifestLocked(updated)
            updateFlowsLocked(updated)
        }
        scheduleWorker(context, replaceExisting = true)
    }

    fun scheduleWorker(
        context: Context = appContext,
        replaceExisting: Boolean = false
    ) {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<PendingTranscriptionWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    BACKOFF_INITIAL_SECONDS,
                    TimeUnit.SECONDS
                )
                .addTag(WORK_TAG)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request
            )
        } catch (e: Exception) {
            Log.w(TAG, "Unable to schedule PendingTranscriptionWorker", e)
        }
    }

    private fun ensureLoadedLocked() {
        if (!loaded) {
            val parsed = readManifestLocked()
            updateFlowsLocked(parsed)
            loaded = true
        }
    }

    private fun updateFlowsLocked(list: List<PendingTranscriptionJob>) {
        _jobsFlow.value = list
        _pendingCountFlow.value = list.count {
            it.status == PendingJobStatus.PENDING || it.status == PendingJobStatus.PROCESSING
        }
    }

    private fun readManifestLocked(): List<PendingTranscriptionJob> {
        val file = manifestFile
        if (!file.exists() || file.length() == 0L) return emptyList()

        return try {
            val text = file.readText(Charsets.UTF_8)
            val array = JSONArray(text)
            val list = ArrayList<PendingTranscriptionJob>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val path = obj.optString("audioFilePath").takeIf { it.isNotBlank() } ?: continue
                list.add(
                    PendingTranscriptionJob(
                        id = id,
                        targetNoteId = obj.optLong("targetNoteId", -1L),
                        audioFilePath = path,
                        engineType = VoiceJournalEngineType.fromName(obj.optString("engineType")),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                        durationMs = obj.optLong("durationMs", 0L),
                        retryCount = obj.optInt("retryCount", 0),
                        lastError = obj.optString("lastError").takeIf { it.isNotBlank() },
                        status = PendingJobStatus.fromName(obj.optString("status"))
                    )
                )
            }
            list
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse voice journal queue manifest; resetting empty list", e)
            emptyList()
        }
    }

    private fun writeManifestLocked(jobs: List<PendingTranscriptionJob>) {
        try {
            fileManager.queueRootDir.mkdirs()
            val array = JSONArray()
            for (job in jobs) {
                array.put(
                    JSONObject().apply {
                        put("id", job.id)
                        put("targetNoteId", job.targetNoteId)
                        put("audioFilePath", job.audioFilePath)
                        put("engineType", job.engineType.name)
                        put("createdAt", job.createdAt)
                        put("durationMs", job.durationMs)
                        put("retryCount", job.retryCount)
                        put("lastError", job.lastError ?: "")
                        put("status", job.status.name)
                    }
                )
            }
            val tmpFile = File(fileManager.queueRootDir, "$MANIFEST_FILE_NAME.tmp")
            tmpFile.writeText(array.toString(), Charsets.UTF_8)
            if (manifestFile.exists() && !manifestFile.delete()) {
                Log.w(TAG, "Could not remove old queue manifest before rename")
            }
            if (!tmpFile.renameTo(manifestFile)) {
                tmpFile.copyTo(manifestFile, overwrite = true)
                tmpFile.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist voice journal queue manifest", e)
        }
    }

    companion object {
        private const val TAG = "PendingTranscribeQueue"
        private const val MANIFEST_FILE_NAME = "queue.json"
        const val UNIQUE_WORK_NAME = "voice_journal_pending_queue"
        const val WORK_TAG = "voice_journal_queue"
        const val MAX_AUTO_RETRIES = 5
        private const val BACKOFF_INITIAL_SECONDS = 30L
    }
}
