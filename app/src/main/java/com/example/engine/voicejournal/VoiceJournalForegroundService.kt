package com.example.engine.voicejournal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.KothaPadApp
import com.example.MainActivity
import com.example.R

/**
 * Foreground execution service protecting batch voice-journaling capture, silence trimming,
 * and transcription from aggressive OEM background process killing (e.g., MIUI / HyperOS).
 *
 * Foreground service types (targetSdk 36 compliant):
 * - `microphone` during active audio recording
 * - `dataSync` during silence trimming and transcription
 *
 * A bounded partial [PowerManager.WakeLock] is held ONLY during active trimming/transcription
 * and always released upon phase transition, cancellation, or destruction.
 */
class VoiceJournalForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var currentPhase: String = PHASE_RECORDING
    private var currentEngineName: String = VoiceJournalEngineType.SHERPA_ZIPFORMER_BN.displayName
    private var currentStatusText: String = "Recording voice journal…"

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_RECORDING

        when (action) {
            ACTION_CANCEL -> {
                handleCancelAction()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                releaseWakeLock()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_RECORDING -> {
                currentPhase = PHASE_RECORDING
                currentEngineName = intent?.getStringExtra(EXTRA_ENGINE_NAME) ?: currentEngineName
                currentStatusText = intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: "Recording voice journal…"
                releaseWakeLock()
                promoteToForeground(
                    notification = buildNotification(currentStatusText, showCancel = true),
                    serviceType = resolveForegroundType(PHASE_RECORDING)
                )
            }
            ACTION_UPDATE_PHASE -> {
                val newPhase = intent?.getStringExtra(EXTRA_PHASE) ?: currentPhase
                currentPhase = newPhase
                currentEngineName = intent?.getStringExtra(EXTRA_ENGINE_NAME) ?: currentEngineName
                currentStatusText = intent?.getStringExtra(EXTRA_STATUS_TEXT)
                    ?: defaultStatusForPhase(newPhase, currentEngineName)

                if (newPhase == PHASE_TRIMMING || newPhase == PHASE_TRANSCRIBING) {
                    acquireBoundedWakeLock()
                } else {
                    releaseWakeLock()
                }

                promoteToForeground(
                    notification = buildNotification(currentStatusText, showCancel = true),
                    serviceType = resolveForegroundType(newPhase)
                )
            }
            ACTION_START_TRANSCRIBING -> {
                currentPhase = PHASE_TRANSCRIBING
                currentEngineName = intent?.getStringExtra(EXTRA_ENGINE_NAME) ?: currentEngineName
                currentStatusText = intent?.getStringExtra(EXTRA_STATUS_TEXT)
                    ?: "Transcribing with $currentEngineName…"
                acquireBoundedWakeLock()
                promoteToForeground(
                    notification = buildNotification(currentStatusText, showCancel = true),
                    serviceType = resolveForegroundType(PHASE_TRANSCRIBING)
                )
            }
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun handleCancelAction() {
        try {
            cancelCallback?.invoke()
            val app = application as? KothaPadApp
            app?.voiceJournalEngineRegistry?.cancelActive()
            app?.voiceJournalRecorder?.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "Error during voice journal cancel callback", e)
        } finally {
            releaseWakeLock()
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun resolveForegroundType(phase: String): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return when (phase) {
            PHASE_RECORDING, PHASE_PAUSED -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
            }
            PHASE_TRIMMING, PHASE_TRANSCRIBING -> {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
    }

    private fun promoteToForeground(notification: Notification, serviceType: Int) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && serviceType != 0) {
                startForeground(NOTIFICATION_ID, notification, serviceType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // Fallback: update notification if re-promotion with a new FGS type is blocked by OS
            Log.w(TAG, "startForeground failed for type=$serviceType; falling back to notify", e)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    serviceType != ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                ) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    val manager = getSystemService(NotificationManager::class.java)
                    manager?.notify(NOTIFICATION_ID, notification)
                }
            } catch (fallbackEx: Exception) {
                Log.e(TAG, "Fallback foreground promotion failed", fallbackEx)
            }
        }
    }

    private fun stopForegroundCompat() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping foreground state", e)
        }
    }

    private fun acquireBoundedWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.let { wl ->
                if (!wl.isHeld) {
                    wl.acquire(MAX_WAKELOCK_TIMEOUT_MS)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire partial WakeLock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { wl ->
                if (wl.isHeld) {
                    wl.release()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release partial WakeLock", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Voice Journal",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active voice journal recording and transcription progress"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String, showCancel: Boolean): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("KothaPad Voice Journal")
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openAppPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)

        if (showCancel) {
            val cancelIntent = Intent(this, VoiceJournalForegroundService::class.java).apply {
                action = ACTION_CANCEL
            }
            val cancelPendingIntent = PendingIntent.getService(
                this,
                1,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "Cancel", cancelPendingIntent)
        }

        return builder.build()
    }

    companion object {
        private const val TAG = "VoiceJournalFgService"
        const val CHANNEL_ID = "voice_journal_channel"
        const val NOTIFICATION_ID = 2002

        const val ACTION_START_RECORDING = "com.example.engine.voicejournal.ACTION_START_RECORDING"
        const val ACTION_UPDATE_PHASE = "com.example.engine.voicejournal.ACTION_UPDATE_PHASE"
        const val ACTION_START_TRANSCRIBING = "com.example.engine.voicejournal.ACTION_START_TRANSCRIBING"
        const val ACTION_CANCEL = "com.example.engine.voicejournal.ACTION_CANCEL"
        const val ACTION_STOP = "com.example.engine.voicejournal.ACTION_STOP"

        const val EXTRA_PHASE = "extra_phase"
        const val EXTRA_ENGINE_NAME = "extra_engine_name"
        const val EXTRA_STATUS_TEXT = "extra_status_text"

        const val PHASE_RECORDING = "RECORDING"
        const val PHASE_PAUSED = "PAUSED"
        const val PHASE_TRIMMING = "TRIMMING"
        const val PHASE_TRANSCRIBING = "TRANSCRIBING"

        private const val WAKELOCK_TAG = "KothaPad:VoiceJournalProcessing"
        private const val MAX_WAKELOCK_TIMEOUT_MS = 10L * 60L * 1000L // 10 minutes max safety bound

        @Volatile
        var cancelCallback: (() -> Unit)? = null

        private fun defaultStatusForPhase(phase: String, engineName: String): String = when (phase) {
            PHASE_RECORDING -> "Recording voice journal…"
            PHASE_PAUSED -> "Voice journal paused"
            PHASE_TRIMMING -> "Trimming pauses…"
            PHASE_TRANSCRIBING -> "Transcribing with $engineName…"
            else -> "Processing voice journal…"
        }

        fun startRecording(context: Context, engineType: VoiceJournalEngineType) {
            val intent = Intent(context, VoiceJournalForegroundService::class.java).apply {
                action = ACTION_START_RECORDING
                putExtra(EXTRA_ENGINE_NAME, engineType.displayName)
                putExtra(EXTRA_STATUS_TEXT, "Recording voice journal…")
            }
            dispatchStart(context, intent)
        }

        fun updatePhase(
            context: Context,
            phase: String,
            engineType: VoiceJournalEngineType,
            statusText: String? = null
        ) {
            val intent = Intent(context, VoiceJournalForegroundService::class.java).apply {
                action = ACTION_UPDATE_PHASE
                putExtra(EXTRA_PHASE, phase)
                putExtra(EXTRA_ENGINE_NAME, engineType.displayName)
                putExtra(EXTRA_STATUS_TEXT, statusText ?: defaultStatusForPhase(phase, engineType.displayName))
            }
            dispatchStart(context, intent)
        }

        fun startTrimming(context: Context, engineType: VoiceJournalEngineType) {
            updatePhase(context, PHASE_TRIMMING, engineType, "Trimming pauses…")
        }

        fun startTranscribing(
            context: Context,
            engineType: VoiceJournalEngineType,
            statusText: String? = null
        ) {
            val intent = Intent(context, VoiceJournalForegroundService::class.java).apply {
                action = ACTION_START_TRANSCRIBING
                putExtra(EXTRA_ENGINE_NAME, engineType.displayName)
                putExtra(EXTRA_STATUS_TEXT, statusText ?: "Transcribing with ${engineType.displayName}…")
            }
            dispatchStart(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, VoiceJournalForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                // Service may not be running or app may be background-restricted
            }
        }

        private fun dispatchStart(context: Context, intent: Intent) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to start VoiceJournalForegroundService", e)
            }
        }
    }
}
