package com.example.engine.voicejournal.queue

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.KothaPadApp
import com.example.MainActivity
import com.example.R
import com.example.engine.pipeline.PipelineContext
import com.example.engine.pipeline.SpacingPipelineStep
import com.example.engine.pipeline.TextPipeline
import com.example.engine.voicejournal.TranscriptionInput
import com.example.engine.voicejournal.VoiceJournalForegroundService
import com.example.engine.voicejournal.gemini.GeminiApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * WorkManager worker retrying queued offline/rate-limited voice journal transcriptions.
 *
 * Mirrors [com.example.data.backup.AutoBackupWorker] conventions and ALWAYS bypasses
 * `SpokenCommandsPipelineStep` when appending recovered transcripts to a note.
 */
class PendingTranscriptionWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as? KothaPadApp ?: return@withContext Result.success()
        val queue = app.pendingTranscriptionQueue
        val registry = app.voiceJournalEngineRegistry
        val noteRepository = app.noteRepository
        val preferencesManager = app.preferencesManager

        queue.resetProcessingToPending()
        val pendingJobs = queue.getPendingJobs()
        if (pendingJobs.isEmpty()) {
            return@withContext Result.success()
        }

        val deleteAudioAfterSuccess = runCatching {
            preferencesManager.vjDeleteAudioAfterSuccess.first()
        }.getOrDefault(true)

        var shouldRetry = false
        var completedCount = 0

        for (job in pendingJobs) {
            val audioFile = File(job.audioFilePath)
            if (!audioFile.exists() || audioFile.length() == 0L) {
                queue.markFailedAttempt(
                    jobId = job.id,
                    errorMessage = "Queued audio file is missing.",
                    permanent = true
                )
                continue
            }

            queue.markProcessing(job.id)
            val engine = registry.getEngine(job.engineType)
            val result = engine.transcribe(
                input = TranscriptionInput(
                    audioFile = audioFile,
                    durationMs = job.durationMs,
                    languageHint = "bn",
                    engineType = job.engineType
                ),
                onProgress = { _, _ -> }
            )

            result.onSuccess { transcription ->
                val rawText = transcription.rawText.trim()
                if (rawText.isEmpty()) {
                    queue.removeJob(job.id, deleteAudioFile = deleteAudioAfterSuccess)
                    return@onSuccess
                }

                val targetNote = if (job.targetNoteId > 0L) {
                    noteRepository.getNoteOnce(job.targetNoteId)
                } else {
                    null
                } ?: noteRepository.getLatestActiveNote()

                if (targetNote == null) {
                    queue.markFailedAttempt(
                        jobId = job.id,
                        errorMessage = "Target note could not be found.",
                        permanent = true
                    )
                    return@onSuccess
                }

                // Batch voice journal invariant: bypass SpokenCommandsPipelineStep
                val spacingPipeline = TextPipeline(listOf(SpacingPipelineStep(isEnabled = true)))
                val formatted = spacingPipeline.execute(
                    rawText = rawText,
                    context = PipelineContext(
                        languageCode = targetNote.languageCode ?: "bn-BD",
                        precedingText = targetNote.content,
                        activeCommands = emptyList()
                    )
                ).trim()

                val separator = when {
                    targetNote.content.isEmpty() -> ""
                    targetNote.content.endsWith("\n") -> ""
                    else -> "\n\n"
                }
                val newContent = targetNote.content + separator + formatted
                val newWordCount = countWords(newContent)
                val updatedNote = targetNote.copy(
                    content = newContent,
                    wordCount = newWordCount,
                    charCount = newContent.length,
                    statsStale = false,
                    updatedAt = System.currentTimeMillis()
                )
                noteRepository.update(updatedNote)

                app.voiceJournalCoordinator.notifyBackgroundNoteUpdated(updatedNote)
                queue.removeJob(job.id, deleteAudioFile = deleteAudioAfterSuccess)
                completedCount++
            }.onFailure { err ->
                val retryable = when (err) {
                    is GeminiApiException -> err.isRetryable
                    is IOException -> true
                    else -> false
                }
                val message = err.message ?: "Transcription retry failed."
                Log.w(TAG, "Queued job ${job.id} failed (retryable=$retryable): $message")
                queue.markFailedAttempt(
                    jobId = job.id,
                    errorMessage = message,
                    permanent = !retryable
                )
                if (retryable) {
                    shouldRetry = true
                }
            }
        }

        if (completedCount > 0) {
            postCompletionNotification(applicationContext, completedCount)
        }

        if (shouldRetry) Result.retry() else Result.success()
    }

    private fun countWords(text: String): Int {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 0
        return trimmed.split(Regex("\\s+")).count { it.isNotEmpty() }
    }

    private fun postCompletionNotification(context: Context, count: Int) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    VoiceJournalForegroundService.CHANNEL_ID,
                    "Voice Journal",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Active voice journal recording and transcription progress"
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }

            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val label = if (count == 1) {
                "1 queued voice journal was transcribed and saved."
            } else {
                "$count queued voice journals were transcribed and saved."
            }

            val notification = NotificationCompat.Builder(context, VoiceJournalForegroundService.CHANNEL_ID)
                .setContentTitle("KothaPad Voice Journal")
                .setContentText(label)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()

            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to post queue completion notification", e)
        }
    }

    companion object {
        private const val TAG = "PendingTranscribeWorker"
        private const val NOTIFICATION_ID = 2003
    }
}
