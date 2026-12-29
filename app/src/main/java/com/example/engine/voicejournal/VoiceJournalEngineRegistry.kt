package com.example.engine.voicejournal

import android.content.ComponentCallbacks2
import android.content.Context
import com.example.data.preferences.PreferencesManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Registry holding lazy [TranscriptionEngine] instances for all [VoiceJournalEngineType]s.
 *
 * Allows switching the preferred engine safely without destroying active recording buffers
 * or releasing unrelated engine instances.
 */
class VoiceJournalEngineRegistry(
    private val context: Context,
    private val preferencesManager: PreferencesManager,
    private val secureKeyStore: SecureKeyStore,
    private val scope: CoroutineScope,
    private val engineFactories: Map<VoiceJournalEngineType, () -> TranscriptionEngine> = defaultFactories(secureKeyStore)
) {
    private val instancesLock = Any()
    private val initializedEngines = mutableMapOf<VoiceJournalEngineType, TranscriptionEngine>()

    private val _selectedEngineType = MutableStateFlow(VoiceJournalEngineType.SHERPA_ZIPFORMER_BN)
    val selectedEngineType: StateFlow<VoiceJournalEngineType> = _selectedEngineType.asStateFlow()

    private val _readinessMap = MutableStateFlow<Map<VoiceJournalEngineType, EngineReadinessStatus>>(
        VoiceJournalEngineType.entries.associateWith { type ->
            when (type) {
                VoiceJournalEngineType.GEMINI_API -> {
                    if (secureKeyStore.hasGeminiApiKey()) {
                        EngineReadinessStatus.MissingRuntime("Gemini API engine not attached yet.")
                    } else {
                        EngineReadinessStatus.MissingApiKey
                    }
                }
                VoiceJournalEngineType.SHERPA_ZIPFORMER_BN ->
                    EngineReadinessStatus.MissingModel("Zipformer BN offline model not installed yet.")
                VoiceJournalEngineType.TINY_ASR_BN ->
                    EngineReadinessStatus.MissingRuntime("TinyASR native runtime (libtinyasr-jni.so) is not bundled yet.")
            }
        }
    )
    val readinessMap: StateFlow<Map<VoiceJournalEngineType, EngineReadinessStatus>> =
        _readinessMap.asStateFlow()

    @Volatile
    private var activeTranscriptionEngine: TranscriptionEngine? = null

    init {
        scope.launch(Dispatchers.IO) {
            val savedName = runCatching {
                preferencesManager.vjSelectedEngine.first()
            }.getOrNull()
            val resolved = VoiceJournalEngineType.fromName(savedName)
            if (savedName != null && savedName != resolved.name) {
                runCatching { preferencesManager.setVjSelectedEngine(resolved.name) }
            }
            _selectedEngineType.value = resolved
            refreshReadiness()
        }
    }

    /**
     * Returns the lazy engine instance for [type], creating it on first access.
     */
    fun getEngine(type: VoiceJournalEngineType): TranscriptionEngine {
        synchronized(instancesLock) {
            return initializedEngines.getOrPut(type) {
                val factory = engineFactories[type]
                    ?: { DefaultUnavailableEngine(type, secureKeyStore) }
                factory.invoke()
            }
        }
    }

    fun getActiveEngine(): TranscriptionEngine = getEngine(_selectedEngineType.value)

    /**
     * Resolves the engine type to run for a session.
     * If [preferred] is `TINY_ASR_BN` but its runtime or model is missing on this device,
     * falls back to `SHERPA_ZIPFORMER_BN` when ready — WITHOUT overwriting the saved preference.
     */
    fun resolveRunnableEngineType(
        preferred: VoiceJournalEngineType = _selectedEngineType.value
    ): VoiceJournalEngineType {
        val statuses = _readinessMap.value
        val prefStatus = statuses[preferred]
        val isPrefRunnable = prefStatus is EngineReadinessStatus.Ready ||
            prefStatus is EngineReadinessStatus.LowMemoryWarning
        if (isPrefRunnable) return preferred

        if (preferred == VoiceJournalEngineType.TINY_ASR_BN) {
            val sherpaStatus = statuses[VoiceJournalEngineType.SHERPA_ZIPFORMER_BN]
            if (sherpaStatus is EngineReadinessStatus.Ready ||
                sherpaStatus is EngineReadinessStatus.LowMemoryWarning
            ) {
                return VoiceJournalEngineType.SHERPA_ZIPFORMER_BN
            }
        }
        return preferred
    }

    /**
     * Switches the selected engine safely without tearing down any active recording buffer.
     * Optionally persists the selection in [PreferencesManager].
     */
    fun selectEngine(
        engineType: VoiceJournalEngineType,
        persist: Boolean = true
    ) {
        val previous = _selectedEngineType.value
        _selectedEngineType.value = engineType
        if (previous != engineType) {
            releaseInactiveEngines(except = engineType)
        }
        if (persist) {
            scope.launch(Dispatchers.IO) {
                preferencesManager.setVjSelectedEngine(engineType.name)
            }
        }
        scope.launch(Dispatchers.IO) {
            refreshReadiness(engineType)
        }
    }

    /**
     * Releases initialized engines other than [except] to reclaim RAM when switching engines
     * (never touches active recording buffers owned by VoiceJournalRecorder).
     */
    fun releaseInactiveEngines(except: VoiceJournalEngineType) {
        synchronized(instancesLock) {
            val active = activeTranscriptionEngine
            initializedEngines.forEach { (type, engine) ->
                if (type != except && engine !== active) {
                    runCatching { engine.release() }
                }
            }
        }
    }

    /**
     * Responds to system memory pressure by unloading heavy on-device ASR weights when safe.
     */
    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        val shouldUnloadAll = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        if (!shouldUnloadAll) return

        synchronized(instancesLock) {
            val active = activeTranscriptionEngine
            initializedEngines.values.forEach { engine ->
                if (engine !== active) {
                    runCatching { engine.release() }
                }
            }
        }
    }

    /**
     * Marks an engine as currently transcribing so [cancelActive] can cooperatively abort it.
     */
    fun markTranscriptionActive(engine: TranscriptionEngine?) {
        activeTranscriptionEngine = engine
    }

    /**
     * Refreshes readiness status for a specific engine or all registered engines.
     */
    suspend fun refreshReadiness(
        targetType: VoiceJournalEngineType? = null
    ): Map<VoiceJournalEngineType, EngineReadinessStatus> = withContext(Dispatchers.IO) {
        val typesToCheck = if (targetType != null) listOf(targetType) else VoiceJournalEngineType.entries
        val updated = _readinessMap.value.toMutableMap()
        for (type in typesToCheck) {
            val status = try {
                getEngine(type).checkReadiness()
            } catch (e: Exception) {
                EngineReadinessStatus.MissingRuntime(
                    e.message ?: "Failed to verify ${type.displayName} readiness."
                )
            }
            updated[type] = status
        }
        _readinessMap.value = updated
        updated
    }

    /**
     * Cancels any active transcription without destroying initialized engine state or audio files.
     */
    fun cancelActive() {
        activeTranscriptionEngine?.cancel()
    }

    /**
     * Releases all initialized engines and clears cached instances.
     */
    fun releaseAll() {
        synchronized(instancesLock) {
            activeTranscriptionEngine = null
            initializedEngines.values.forEach { engine ->
                runCatching { engine.release() }
            }
            initializedEngines.clear()
        }
    }

    /**
     * Default foundation engine implementation reporting accurate readiness status
     * until concrete Sherpa Zipformer and Gemini API engines are registered.
     */
    private class DefaultUnavailableEngine(
        override val engineType: VoiceJournalEngineType,
        private val secureKeyStore: SecureKeyStore
    ) : TranscriptionEngine {

        @Volatile
        private var cancelled = false

        override suspend fun checkReadiness(): EngineReadinessStatus {
            return when (engineType) {
                VoiceJournalEngineType.GEMINI_API -> {
                    if (!secureKeyStore.hasGeminiApiKey()) {
                        EngineReadinessStatus.MissingApiKey
                    } else {
                        EngineReadinessStatus.MissingRuntime(
                            "Gemini API transcription engine is not wired in this build yet."
                        )
                    }
                }
                VoiceJournalEngineType.SHERPA_ZIPFORMER_BN -> {
                    EngineReadinessStatus.MissingModel(
                        "Zipformer BN offline model files are not installed yet."
                    )
                }
                VoiceJournalEngineType.TINY_ASR_BN -> {
                    when (val load = com.example.engine.voicejournal.tinyasr.TinyAsrNativeBridge.ensureLoaded()) {
                        is com.example.engine.voicejournal.tinyasr.RuntimeLoadResult.Unavailable ->
                            EngineReadinessStatus.MissingRuntime(load.reason)
                        is com.example.engine.voicejournal.tinyasr.RuntimeLoadResult.Loaded ->
                            EngineReadinessStatus.MissingModel(
                                "TinyASR BN model files are not installed yet."
                            )
                    }
                }
            }
        }

        override suspend fun transcribe(
            input: TranscriptionInput,
            onProgress: (Float?, String) -> Unit
        ): Result<TranscriptionResult> {
            cancelled = false
            val status = checkReadiness()
            val message = when (status) {
                is EngineReadinessStatus.MissingApiKey ->
                    "Gemini API key is not configured."
                is EngineReadinessStatus.MissingModel ->
                    status.reason
                is EngineReadinessStatus.MissingRuntime ->
                    status.reason
                is EngineReadinessStatus.LowMemoryWarning ->
                    "Insufficient memory (${status.availableMb} MB free, ${status.requiredMb} MB needed)."
                is EngineReadinessStatus.Ready ->
                    "${engineType.displayName} is not configured."
            }
            return Result.failure(IllegalStateException(message))
        }

        override fun cancel() {
            cancelled = true
        }

        override fun release() {
            cancelled = true
        }
    }

    companion object {
        private fun defaultFactories(
            secureKeyStore: SecureKeyStore
        ): Map<VoiceJournalEngineType, () -> TranscriptionEngine> = mapOf(
            VoiceJournalEngineType.SHERPA_ZIPFORMER_BN to {
                DefaultUnavailableEngine(VoiceJournalEngineType.SHERPA_ZIPFORMER_BN, secureKeyStore)
            },
            VoiceJournalEngineType.TINY_ASR_BN to {
                DefaultUnavailableEngine(VoiceJournalEngineType.TINY_ASR_BN, secureKeyStore)
            },
            VoiceJournalEngineType.GEMINI_API to {
                DefaultUnavailableEngine(VoiceJournalEngineType.GEMINI_API, secureKeyStore)
            }
        )
    }
}
