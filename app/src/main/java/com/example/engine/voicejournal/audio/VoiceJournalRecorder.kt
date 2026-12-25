package com.example.engine.voicejournal.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.data.model.AudioSourceType
import com.example.engine.dictation.AudioSourceDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Structured errors emitted by [VoiceJournalRecorder].
 */
sealed class RecorderError(open val message: String) {
    data class PermissionDenied(
        override val message: String = "Microphone permission is required to record."
    ) : RecorderError(message)

    data class MicUnavailable(
        override val message: String = "Microphone is unavailable or currently in use by another app."
    ) : RecorderError(message)

    data class StorageFull(
        override val message: String = "Insufficient storage space to record audio."
    ) : RecorderError(message)

    data class AlreadyRecording(
        override val message: String = "A voice journal recording is already in progress."
    ) : RecorderError(message)

    data class IoFailure(
        override val message: String
    ) : RecorderError(message)
}

/**
 * Standalone `AudioRecord`-based PCM capture engine dedicated to batch voice journaling.
 *
 * Key characteristics:
 * - Never touches `SpeechRecognizer` or existing [com.example.engine.dictation.SpeechSupervisor].
 * - Reuses the existing [AudioSourceDetector] singleton for wired headset and Bluetooth SCO routing.
 * - Captures 16 kHz mono 16-bit PCM using `VOICE_RECOGNITION` (falling back to `MIC`).
 * - Supports seamless [pause] / [resume] without tearing down the session or losing prior audio.
 * - Emits normalized RMS levels (`0f..1f`) and monotonic elapsed duration excluding pauses.
 * - Produces a valid RIFF/WAVE `.wav` file on [stop] with a 15-minute safety duration cap.
 */
class VoiceJournalRecorder(
    context: Context,
    private val audioSourceDetector: AudioSourceDetector,
    private val fileManager: VoiceJournalFileManager,
    private val scope: CoroutineScope,
    private val onMaxDurationReached: ((File?) -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val controlMutex = Mutex()

    private val _audioLevelRms = MutableStateFlow(0f)
    val audioLevelRms: StateFlow<Float> = _audioLevelRms.asStateFlow()

    private val _elapsedRecordingMs = MutableStateFlow(0L)
    val elapsedRecordingMs: StateFlow<Long> = _elapsedRecordingMs.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _lastError = MutableStateFlow<RecorderError?>(null)
    val lastError: StateFlow<RecorderError?> = _lastError.asStateFlow()

    val activeAudioSource: StateFlow<AudioSourceType> = audioSourceDetector.currentSource

    @Volatile
    var lastSessionId: String? = null
        private set

    @Volatile
    var lastRawPcmFile: File? = null
        private set

    @Volatile
    var lastSampleRateHz: Int = PREFERRED_SAMPLE_RATE_HZ
        private set

    private val recordingFlag = AtomicBoolean(false)
    private val pausedFlag = AtomicBoolean(false)
    private val cancelledFlag = AtomicBoolean(false)

    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null
    private var currentPcmFile: File? = null
    private var currentSessionId: String? = null
    private var currentSampleRateHz: Int = PREFERRED_SAMPLE_RATE_HZ

    // Monotonic elapsed tracking excluding paused spans
    private var accumulatedActiveMs: Long = 0L
    private var activeSegmentStartRealtimeMs: Long = 0L
    private var startedBluetoothSco: Boolean = false
    private var appliedCommunicationDevice: Boolean = false

    /**
     * Starts a new batch recording session.
     *
     * @return [Result.success] containing the generated session ID, or [Result.failure] with a
     *         descriptive exception if permission, storage, or microphone hardware is unavailable.
     */
    @SuppressLint("MissingPermission")
    fun start(sessionId: String = fileManager.generateSessionId()): Result<String> {
        if (recordingFlag.get()) {
            val err = RecorderError.AlreadyRecording()
            _lastError.value = err
            return Result.failure(IllegalStateException(err.message))
        }

        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val err = RecorderError.PermissionDenied()
            _lastError.value = err
            return Result.failure(SecurityException(err.message))
        }

        if (!fileManager.hasSufficientStorage()) {
            val err = RecorderError.StorageFull()
            _lastError.value = err
            return Result.failure(IOException(err.message))
        }

        _lastError.value = null
        cancelledFlag.set(false)
        pausedFlag.set(false)

        audioSourceDetector.detectCurrentAudioSource()
        configurePreferredAudioRouting()

        val created = tryCreateAudioRecord()
        if (created == null) {
            restoreAudioRouting()
            val err = RecorderError.MicUnavailable()
            _lastError.value = err
            return Result.failure(IllegalStateException(err.message))
        }

        val (record, sampleRateHz, minBufferBytes) = created
        val pcmFile = fileManager.createRawPcmFile(sessionId)

        return try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                record.release()
                restoreAudioRouting()
                val err = RecorderError.MicUnavailable("Failed to start microphone capture.")
                _lastError.value = err
                return Result.failure(IllegalStateException(err.message))
            }

            audioRecord = record
            currentPcmFile = pcmFile
            currentSessionId = sessionId
            currentSampleRateHz = sampleRateHz
            lastSessionId = sessionId
            lastRawPcmFile = pcmFile
            lastSampleRateHz = sampleRateHz

            accumulatedActiveMs = 0L
            activeSegmentStartRealtimeMs = SystemClock.elapsedRealtime()
            _elapsedRecordingMs.value = 0L
            _audioLevelRms.value = 0f
            _isPaused.value = false
            _isRecording.value = true
            recordingFlag.set(true)

            captureJob = scope.launch(Dispatchers.IO) {
                runCaptureLoop(record, pcmFile, sampleRateHz, minBufferBytes)
            }

            Result.success(sessionId)
        } catch (se: SecurityException) {
            runCatching { record.release() }
            restoreAudioRouting()
            val err = RecorderError.PermissionDenied(se.message ?: "Microphone permission denied.")
            _lastError.value = err
            Result.failure(se)
        } catch (e: Exception) {
            runCatching { record.release() }
            restoreAudioRouting()
            val err = RecorderError.MicUnavailable(e.message ?: "Unable to initialize AudioRecord.")
            _lastError.value = err
            Result.failure(e)
        }
    }

    /**
     * Pauses writing PCM frames to disk without tearing down the session or discarding earlier audio.
     */
    fun pause() {
        if (!recordingFlag.get() || pausedFlag.get()) return
        pausedFlag.set(true)
        accumulatedActiveMs += (SystemClock.elapsedRealtime() - activeSegmentStartRealtimeMs).coerceAtLeast(0L)
        _elapsedRecordingMs.value = accumulatedActiveMs
        _audioLevelRms.value = 0f
        _isPaused.value = true
    }

    /**
     * Resumes appending PCM frames to the active session buffer.
     */
    fun resume() {
        if (!recordingFlag.get() || !pausedFlag.get()) return
        activeSegmentStartRealtimeMs = SystemClock.elapsedRealtime()
        pausedFlag.set(false)
        _isPaused.value = false
    }

    /**
     * Stops the active recording, finalizes disk buffers, writes a standard 44-byte RIFF/WAVE
     * header into a `.wav` file, and returns that file (or `null` if cancelled/empty/failed).
     */
    suspend fun stop(): File? = stopInternal(fromCaptureLoop = false)

    private suspend fun stopInternal(fromCaptureLoop: Boolean): File? = controlMutex.withLock {
        if (!recordingFlag.get() && captureJob == null) {
            return@withLock null
        }

        val sessionId = currentSessionId
        val pcmFile = currentPcmFile
        val sampleRateHz = currentSampleRateHz

        if (!pausedFlag.get() && recordingFlag.get()) {
            accumulatedActiveMs += (SystemClock.elapsedRealtime() - activeSegmentStartRealtimeMs).coerceAtLeast(0L)
        }
        _elapsedRecordingMs.value = accumulatedActiveMs

        recordingFlag.set(false)
        pausedFlag.set(false)
        _isRecording.value = false
        _isPaused.value = false
        _audioLevelRms.value = 0f

        val job = captureJob
        captureJob = null
        if (!fromCaptureLoop) {
            runCatching { job?.join() }
        }

        releaseAudioRecordSafely()
        restoreAudioRouting()

        currentPcmFile = null
        currentSessionId = null

        if (cancelledFlag.get() || sessionId == null || pcmFile == null || !pcmFile.exists() || pcmFile.length() == 0L) {
            if (sessionId != null) {
                fileManager.cleanupSessionFiles(sessionId)
            }
            return@withLock null
        }

        val wavFile = fileManager.createRecordedWavFile(sessionId)
        val wrapResult = SilenceTrimmer.wrapPcmToWav(
            pcmFile = pcmFile,
            outputWavFile = wavFile,
            sampleRateHz = sampleRateHz
        )
        wrapResult.getOrElse { error ->
            Log.e(TAG, "Failed to finalize WAV header", error)
            _lastError.value = RecorderError.IoFailure(error.message ?: "Failed to finalize WAV file.")
            null
        }
    }

    /**
     * Immediately aborts the active recording and removes transient cache files for the session.
     */
    fun cancel() {
        val sessionIdToClean = currentSessionId
        cancelledFlag.set(true)
        recordingFlag.set(false)
        pausedFlag.set(false)
        _isRecording.value = false
        _isPaused.value = false
        _audioLevelRms.value = 0f
        _elapsedRecordingMs.value = 0L

        val job = captureJob
        captureJob = null
        job?.cancel()

        releaseAudioRecordSafely()
        restoreAudioRouting()

        currentPcmFile = null
        currentSessionId = null

        if (sessionIdToClean != null) {
            scope.launch(Dispatchers.IO) {
                fileManager.cleanupSessionFiles(sessionIdToClean)
            }
        }
    }

    private suspend fun runCaptureLoop(
        record: AudioRecord,
        pcmFile: File,
        sampleRateHz: Int,
        minBufferBytes: Int
    ) = withContext(Dispatchers.IO) {
        val readChunkSize = minBufferBytes.coerceIn(1024, 8192)
        val readBuffer = ByteArray(readChunkSize)
        var maxDurationHit = false
        var outputStream: BufferedOutputStream? = null

        try {
            pcmFile.parentFile?.mkdirs()
            outputStream = BufferedOutputStream(FileOutputStream(pcmFile), 32 * 1024)

            while (isActive && recordingFlag.get() && !cancelledFlag.get()) {
                val readBytes = record.read(readBuffer, 0, readBuffer.size)
                when {
                    readBytes > 0 -> {
                        if (pausedFlag.get()) {
                            // Discard frames cleanly while paused without losing previous audio
                            _audioLevelRms.value = 0f
                            continue
                        }

                        outputStream.write(readBuffer, 0, readBytes)

                        val rms = SilenceTrimmer.computeNormalizedRms(readBuffer, readBytes)
                        // Gentle gain curve for responsive 5-bar waveform animation
                        _audioLevelRms.value = (rms * 3.5f).coerceIn(0f, 1f)

                        val totalElapsed = accumulatedActiveMs +
                            (SystemClock.elapsedRealtime() - activeSegmentStartRealtimeMs).coerceAtLeast(0L)
                        _elapsedRecordingMs.value = totalElapsed

                        if (totalElapsed >= MAX_RECORDING_DURATION_MS) {
                            Log.w(TAG, "Max recording duration cap (${MAX_RECORDING_DURATION_MS}ms) reached")
                            maxDurationHit = true
                            break
                        }
                    }
                    readBytes == AudioRecord.ERROR_INVALID_OPERATION ||
                        readBytes == AudioRecord.ERROR_BAD_VALUE ||
                        readBytes == AudioRecord.ERROR_DEAD_OBJECT -> {
                        Log.e(TAG, "AudioRecord read error code: $readBytes")
                        _lastError.value = RecorderError.MicUnavailable("Microphone stream interrupted.")
                        break
                    }
                }
            }
            outputStream.flush()
        } catch (ioe: IOException) {
            Log.e(TAG, "I/O failure while recording voice journal PCM", ioe)
            _lastError.value = if (ioe.message?.contains("ENOSPC", ignoreCase = true) == true ||
                ioe.message?.contains("No space", ignoreCase = true) == true
            ) {
                RecorderError.StorageFull()
            } else {
                RecorderError.IoFailure(ioe.message ?: "Failed to write audio data.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected capture loop error", e)
            _lastError.value = RecorderError.IoFailure(e.message ?: "Recording failed unexpectedly.")
        } finally {
            runCatching { outputStream?.close() }
        }

        if (maxDurationHit && !cancelledFlag.get()) {
            val finalized = stopInternal(fromCaptureLoop = true)
            onMaxDurationReached?.invoke(finalized)
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryCreateAudioRecord(): Triple<AudioRecord, Int, Int>? {
        val sampleRates = intArrayOf(PREFERRED_SAMPLE_RATE_HZ, 44_100, 48_000)
        val audioSources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )

        for (source in audioSources) {
            for (rate in sampleRates) {
                val minBuf = AudioRecord.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) continue
                val bufferSize = (minBuf * 2).coerceAtLeast(rate / 5 * 2)
                var candidate: AudioRecord? = null
                try {
                    candidate = AudioRecord(
                        source,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize
                    )
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                        return Triple(candidate, rate, minBuf)
                    }
                    candidate.release()
                } catch (e: Exception) {
                    Log.w(TAG, "AudioRecord init failed (source=$source, rate=$rate): ${e.message}")
                    runCatching { candidate?.release() }
                }
            }
        }
        return null
    }

    private fun configurePreferredAudioRouting() {
        val source = audioSourceDetector.currentSource.value
        if (source != AudioSourceType.BLUETOOTH_SCO) return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btDevice = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btDevice != null) {
                    appliedCommunicationDevice = audioManager.setCommunicationDevice(btDevice)
                }
            } else {
                @Suppress("DEPRECATION")
                if (!audioManager.isBluetoothScoOn) {
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    startedBluetoothSco = true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to enable Bluetooth SCO routing; continuing with default mic", e)
        }
    }

    private fun restoreAudioRouting() {
        try {
            if (appliedCommunicationDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
                appliedCommunicationDevice = false
            }
            if (startedBluetoothSco) {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                startedBluetoothSco = false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore audio routing", e)
        }
    }

    private fun releaseAudioRecordSafely() {
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }
            runCatching { record.release() }
        }
    }

    companion object {
        private const val TAG = "VoiceJournalRecorder"
        const val PREFERRED_SAMPLE_RATE_HZ = 16_000
        const val MAX_RECORDING_DURATION_MS = 15L * 60L * 1000L // 15 minutes safety cap
    }
}
