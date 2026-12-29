package com.example.ui.editor

import android.app.Application
import android.net.Uri
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.KothaPadApp
import com.example.data.backup.AutoBackupExecutionResult
import com.example.data.backup.AutoBackupManager
import com.example.data.backup.BackupFileInfo
import com.example.data.backup.BackupManager
import com.example.data.backup.BackupSummary
import com.example.data.backup.ParsedBackupData
import com.example.data.model.AudioSourceType
import com.example.data.model.DictationMode
import com.example.data.model.DictationState
import com.example.data.model.InsertionMode
import com.example.data.model.KeyActionType
import com.example.data.model.KeyboardKey
import com.example.data.model.KeyboardLayout
import com.example.data.model.LanguageItem
import com.example.data.model.Note
import com.example.data.model.SpokenCommand
import com.example.data.model.Stamp
import com.example.data.preferences.PreferencesManager
import com.example.data.repository.NoteRepository
import com.example.data.repository.SpokenCommandRepository
import com.example.data.repository.StampRepository
import com.example.engine.dictation.SpeechSupervisor
import com.example.engine.pipeline.PipelineContext
import com.example.engine.pipeline.StampProcessor
import com.example.engine.pipeline.TextPipeline
import com.example.service.DictationService
import com.example.ui.keyboard.KeyboardLayouts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class EditorViewModel(
    application: Application,
    private val noteRepository: NoteRepository,
    private val stampRepository: StampRepository,
    private val spokenCommandRepository: SpokenCommandRepository,
    private val preferencesManager: PreferencesManager,
    private val speechSupervisor: SpeechSupervisor
) : AndroidViewModel(application) {

    val showFinishSetupDialog = MutableStateFlow(false)

    // Notes Data
    val allNotes: StateFlow<List<Note>> = noteRepository.allNotes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeNotes: StateFlow<List<Note>> = noteRepository.activeNotes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val archivedNotes: StateFlow<List<Note>> = noteRepository.archivedNotes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val trashedNotes: StateFlow<List<Note>> = noteRepository.trashedNotes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allStamps: StateFlow<List<Stamp>> = stampRepository.allStamps
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val trashAutoEmptyDays: StateFlow<Int> = preferencesManager.trashAutoEmptyDays
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 7)

    val defaultNewNoteFolder: StateFlow<String> = preferencesManager.defaultNewNoteFolder
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "General")

    private val _currentNote = MutableStateFlow<Note?>(null)
    val currentNote: StateFlow<Note?> = _currentNote.asStateFlow()

    // Editor Text State
    private val _textFieldValue = MutableStateFlow(TextFieldValue())
    val textFieldValue: StateFlow<TextFieldValue> = _textFieldValue.asStateFlow()

    // Undo / Redo in-memory stack
    private val undoStack = mutableListOf<TextFieldValue>()
    private val redoStack = mutableListOf<TextFieldValue>()
    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()
    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    // Reading Mode State
    private val _isReadingMode = MutableStateFlow(true)
    val isReadingMode: StateFlow<Boolean> = _isReadingMode.asStateFlow()

    private val _editorFocusTrigger = MutableStateFlow(0L)
    val editorFocusTrigger: StateFlow<Long> = _editorFocusTrigger.asStateFlow()

    fun triggerEditorFocus() {
        _editorFocusTrigger.value = System.currentTimeMillis()
    }

    fun setReadingMode(enabled: Boolean) {
        if (enabled && dictationState.value !is DictationState.Idle) {
            return
        }
        _isReadingMode.value = enabled
    }

    fun toggleReadingMode() {
        setReadingMode(!_isReadingMode.value)
    }

    // Supervisor states
    val dictationState: StateFlow<DictationState> = speechSupervisor.state
    val partialText: StateFlow<String> = speechSupervisor.partialText
    val audioLevelRms: StateFlow<Float> = speechSupervisor.audioLevelRms
    val audioSourceType: StateFlow<AudioSourceType> = speechSupervisor.audioSourceDetector.currentSource
    val isOnDevice: StateFlow<Boolean> = speechSupervisor.isOnDevice

    // Standalone Batch Voice-Journaling subsystem
    private val vjApp: KothaPadApp
        get() = getApplication<Application>() as KothaPadApp

    val voiceJournalState: StateFlow<com.example.engine.voicejournal.VoiceJournalState>
        get() = vjApp.voiceJournalCoordinator.state
    val voiceJournalAudioLevelRms: StateFlow<Float>
        get() = vjApp.voiceJournalCoordinator.audioLevelRms
    val voiceJournalSelectedEngine: StateFlow<com.example.engine.voicejournal.VoiceJournalEngineType>
        get() = vjApp.voiceJournalEngineRegistry.selectedEngineType
    val voiceJournalReadinessMap: StateFlow<Map<com.example.engine.voicejournal.VoiceJournalEngineType, com.example.engine.voicejournal.EngineReadinessStatus>>
        get() = vjApp.voiceJournalEngineRegistry.readinessMap
    val pendingVoiceJournalJobs: StateFlow<List<com.example.engine.voicejournal.queue.PendingTranscriptionJob>>
        get() = vjApp.pendingTranscriptionQueue.jobsFlow

    val showVoiceModelPicker = MutableStateFlow(false)

    private val _hasGeminiApiKey = MutableStateFlow(false)
    val hasGeminiApiKey: StateFlow<Boolean> = _hasGeminiApiKey.asStateFlow()

    private val _sherpaModelInfo = MutableStateFlow<com.example.engine.voicejournal.InstalledModelInfo?>(null)
    val sherpaModelInfo: StateFlow<com.example.engine.voicejournal.InstalledModelInfo?> = _sherpaModelInfo.asStateFlow()

    private val _tinyAsrAssetStatus =
        MutableStateFlow<com.example.engine.voicejournal.tinyasr.TinyAsrAssetStatus?>(null)
    val tinyAsrAssetStatus: StateFlow<com.example.engine.voicejournal.tinyasr.TinyAsrAssetStatus?> =
        _tinyAsrAssetStatus.asStateFlow()

    val tinyAsrDownloadStates: StateFlow<Map<com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent, com.example.engine.voicejournal.tinyasr.ComponentDownloadState>>
        get() = vjApp.tinyAsrModelDownloader.downloadStates

    private val tinyAsrDownloadJobs =
        mutableMapOf<com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent, Job>()

    private val _modelImportProgress = MutableStateFlow<Map<com.example.engine.voicejournal.VoiceJournalEngineType, Pair<Float, String>>>(emptyMap())
    val modelImportProgress: StateFlow<Map<com.example.engine.voicejournal.VoiceJournalEngineType, Pair<Float, String>>> = _modelImportProgress.asStateFlow()

    val vjSilenceTrimEnabledPref: StateFlow<Boolean> = preferencesManager.vjSilenceTrimEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val vjMinSilenceMsPref: StateFlow<Int> = preferencesManager.vjMinSilenceMs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 1200)
    val vjKeepPaddingMsPref: StateFlow<Int> = preferencesManager.vjKeepPaddingMs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 300)
    val vjRmsThresholdPref: StateFlow<Float> = preferencesManager.vjRmsThreshold
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0.025f)
    val vjGeminiModelPref: StateFlow<String> = preferencesManager.vjGeminiModel
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "gemini-2.5-flash")
    val vjDeleteAudioAfterSuccessPref: StateFlow<Boolean> = preferencesManager.vjDeleteAudioAfterSuccess
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val vjAutoRetryOfflinePref: StateFlow<Boolean> = preferencesManager.vjAutoRetryOffline
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    // TinyASR Bengali preferences
    val vjTinyAsrBeamSizePref: StateFlow<Int> = preferencesManager.vjTinyAsrBeamSize
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.VJ_TINYASR_BEAM_SIZE_DEFAULT)
    val vjTinyAsrPunctuationPref: StateFlow<Boolean> = preferencesManager.vjTinyAsrPunctuation
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val vjTinyAsrAutoParagraphPref: StateFlow<Boolean> = preferencesManager.vjTinyAsrAutoParagraph
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val vjTinyAsrUseInternalVadPref: StateFlow<Boolean> = preferencesManager.vjTinyAsrUseInternalVad
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val vjTinyAsrThreadsPref: StateFlow<Int> = preferencesManager.vjTinyAsrThreads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.VJ_TINYASR_THREADS_DEFAULT)

    // AI Note Refinement state & preferences
    data class PreRefineSnapshot(
        val noteId: Long,
        val originalText: String,
        val cursorPosition: Int,
        val timestamp: Long
    )

    sealed class RefinementUiEvent {
        data object MissingApiKey : RefinementUiEvent()
        data class Refined(val modelUsed: String) : RefinementUiEvent()
        data class Failed(val message: String) : RefinementUiEvent()
        data object Cancelled : RefinementUiEvent()
        data class Blocked(val message: String) : RefinementUiEvent()
    }

    private val _refinementState = MutableStateFlow<com.example.engine.voicejournal.gemini.RefinementState>(
        com.example.engine.voicejournal.gemini.RefinementState.Idle
    )
    val refinementState: StateFlow<com.example.engine.voicejournal.gemini.RefinementState> =
        _refinementState.asStateFlow()

    private val _lastPreRefineSnapshot = MutableStateFlow<PreRefineSnapshot?>(null)
    val lastPreRefineSnapshot: StateFlow<PreRefineSnapshot?> = _lastPreRefineSnapshot.asStateFlow()

    private val _refinementEvents = MutableSharedFlow<RefinementUiEvent>(extraBufferCapacity = 4)
    val refinementEvents: SharedFlow<RefinementUiEvent> = _refinementEvents.asSharedFlow()

    private var refinementJob: Job? = null

    val refineEnabledPref: StateFlow<Boolean> = preferencesManager.refineEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val refineGeminiModelPref: StateFlow<String> = preferencesManager.refineGeminiModel
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            PreferencesManager.DEFAULT_REFINE_GEMINI_MODEL
        )
    val refineCustomPromptPref: StateFlow<String> = preferencesManager.refineCustomPrompt
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            PreferencesManager.DEFAULT_REFINE_PROMPT
        )
    val refinePreserveMarkdownPref: StateFlow<Boolean> = preferencesManager.refinePreserveMarkdown
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    // Preferences Flows
    val defaultLanguage: StateFlow<String> = preferencesManager.defaultLanguage
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "bn-BD")
    val favoriteLanguages: StateFlow<Set<String>> = preferencesManager.favoriteLanguages
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), setOf("bn-BD", "bn-IN", "en-US"))
    val appTheme: StateFlow<String> = preferencesManager.appTheme
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "AMOLED")
    val editorFontSize: StateFlow<Float> = preferencesManager.editorFontSize
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 18f)
    val editorLineSpacing: StateFlow<Float> = preferencesManager.editorLineSpacing
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 1.5f)
    val editorFontFamily: StateFlow<String> = preferencesManager.editorFontFamily
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "BENGALI")
    val dictationModePref: StateFlow<String> = preferencesManager.dictationMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "CONTINUOUS")
    val timedMinutesPref: StateFlow<Int> = preferencesManager.timedMinutes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 3)
    val pauseToleranceSecPref: StateFlow<Int> = preferencesManager.pauseToleranceSeconds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 30)
    val idleAutoStopMinPref: StateFlow<Int> = preferencesManager.idleAutoStopMinutes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val muteBeepMethodPref: StateFlow<String> = preferencesManager.muteBeepMethod
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "MEDIA_SYSTEM")
    val insertionModePref: StateFlow<String> = preferencesManager.insertionMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "AT_CURSOR")
    val offlinePreferredPref: StateFlow<Boolean> = preferencesManager.offlinePreferred
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val keepScreenOnPref: StateFlow<Boolean> = preferencesManager.keepScreenOn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val pipelineSpacingPref: StateFlow<Boolean> = preferencesManager.pipelineSpacing
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val pipelineAutoCapPref: StateFlow<Boolean> = preferencesManager.pipelineAutoCap
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val pipelineCommandsPref: StateFlow<Boolean> = preferencesManager.pipelineCommands
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val onboardingCompletedPref: StateFlow<Boolean> = preferencesManager.onboardingCompleted
        .stateIn(viewModelScope, SharingStarted.Eagerly, preferencesManager.isOnboardingCompletedSync())
    val showWordCountPref: StateFlow<Boolean> = preferencesManager.showWordCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val showNoteMetricsInList: StateFlow<Boolean> = preferencesManager.showNoteMetricsInList
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val noteMetricsStyle: StateFlow<String> = preferencesManager.noteMetricsStyle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "COMPACT")
    val noteMetricsOrder: StateFlow<String> = preferencesManager.noteMetricsOrder
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.example.ui.notes.NoteMetricsConfig.DEFAULT_ORDER_STRING)
    val noteMetricsHiddenItems: StateFlow<Set<String>> = preferencesManager.noteMetricsHiddenItems
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())
    val expandedFolders: StateFlow<Set<String>> = preferencesManager.expandedFolders
        .stateIn(viewModelScope, SharingStarted.Eagerly, preferencesManager.getExpandedFoldersSync())
    val customFolders: StateFlow<Set<String>> = preferencesManager.customFolders
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())
    val noteSortOption: StateFlow<String> = preferencesManager.noteSortOption
        .stateIn(viewModelScope, SharingStarted.Eagerly, preferencesManager.getNoteSortOptionSync())

    fun setNoteSortOption(option: String) {
        viewModelScope.launch {
            preferencesManager.setNoteSortOption(option)
        }
    }

    // Custom Theme Colors
    val customPrimaryColor: StateFlow<Int> = preferencesManager.customPrimaryColor
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0xFFFF7043.toInt())
    val customBackgroundColor: StateFlow<Int> = preferencesManager.customBackgroundColor
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0xFF000000.toInt())
    val customSurfaceColor: StateFlow<Int> = preferencesManager.customSurfaceColor
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0xFF121212.toInt())
    val customTextColor: StateFlow<Int> = preferencesManager.customTextColor
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0xFFFFFFFF.toInt())
    val customSecondaryColor: StateFlow<Int> = preferencesManager.customSecondaryColor
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0xFFFF8A65.toInt())

    // Typography Ext Flows
    val customFontPath: StateFlow<String?> = preferencesManager.customFontPath
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val customFontName: StateFlow<String> = preferencesManager.customFontName
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")
    val editorLetterSpacing: StateFlow<Float> = preferencesManager.editorLetterSpacing
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0f)
    val editorParagraphSpacing: StateFlow<Int> = preferencesManager.editorParagraphSpacing
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 8)
    val editorTextAlignment: StateFlow<String> = preferencesManager.editorTextAlignment
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "LEFT")
    val editorMarginDp: StateFlow<Int> = preferencesManager.editorMarginDp
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 16)
    val editorMaxWidthDp: StateFlow<Int> = preferencesManager.editorMaxWidthDp
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    // Toolbar Settings Flows
    val toolbarItemOrder: StateFlow<String> = preferencesManager.toolbarItemOrder
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "DICTATION_STATUS,METRICS,KEYBOARD_MODE,TEXT_SIZE,TEXT_STYLE,AUDIO_SOURCE")
    val toolbarHiddenItems: StateFlow<Set<String>> = preferencesManager.toolbarHiddenItems
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    // Mic Button & Cluster Flows
    val micButtonSize: StateFlow<String> = preferencesManager.micButtonSize
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "MEDIUM")
    val micButtonShape: StateFlow<String> = preferencesManager.micButtonShape
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "CIRCLE")
    val micButtonColor: StateFlow<String> = preferencesManager.micButtonColor
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "DEFAULT")
    val micButtonPosition: StateFlow<String> = preferencesManager.micButtonPosition
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "RIGHT")
    val micButtonOffsetY: StateFlow<Int> = preferencesManager.micButtonOffsetY
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 8)

    // Visual Polish, Animation & Haptics Flows
    val statusChipStyle: StateFlow<String> = preferencesManager.statusChipStyle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "PILL")
    val uiDensity: StateFlow<String> = preferencesManager.uiDensity
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "NORMAL")
    val cornerRadiusDp: StateFlow<Int> = preferencesManager.cornerRadiusDp
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 12)
    val dictationAnimationStyle: StateFlow<String> = preferencesManager.dictationAnimationStyle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "PULSE_RING")
    val hapticsLevel: StateFlow<String> = preferencesManager.hapticsLevel
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "MEDIUM")

    // Keyboard Settings Flows
    val keyboardKeyHeightDp: StateFlow<Int> = preferencesManager.keyboardKeyHeightDp
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 40)
    val keyboardFontSizeSp: StateFlow<Int> = preferencesManager.keyboardFontSizeSp
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 15)
    val keyboardHaptic: StateFlow<Boolean> = preferencesManager.keyboardHaptic
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val keyboardHoldBehavior: StateFlow<String> = preferencesManager.keyboardHoldBehavior
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "CUSTOMIZE")
    val keyboardEditMode: StateFlow<Boolean> = preferencesManager.keyboardEditMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // Markdown Settings Flow
    val markdownSettingsRepository = com.example.markdown.MarkdownSettingsRepository(preferencesManager)
    val markdownSettings: StateFlow<com.example.markdown.MarkdownSettings> = markdownSettingsRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.example.markdown.MarkdownSettings())

    // Floating Controls Layout ("Side Rail") Flow
    val floatingLayoutSettings: StateFlow<com.example.data.model.FloatingLayoutSettings> = preferencesManager.floatingLayoutSettings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.example.data.model.FloatingLayoutSettings())

    // Auto Backup StateFlows
    val autoBackupEnabled: StateFlow<Boolean> = preferencesManager.autoBackupEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val autoBackupSchedule: StateFlow<String> = preferencesManager.autoBackupSchedule
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "OFF")
    val autoBackupCustomValue: StateFlow<Int> = preferencesManager.autoBackupCustomValue
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 1)
    val autoBackupCustomUnit: StateFlow<String> = preferencesManager.autoBackupCustomUnit
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "HOURS")
    val autoBackupOnAppOpen: StateFlow<Boolean> = preferencesManager.autoBackupOnAppOpen
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val autoBackupKeepCount: StateFlow<Int> = preferencesManager.autoBackupKeepCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 5)
    val autoBackupLocationUri: StateFlow<String> = preferencesManager.autoBackupLocationUri
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")
    val autoBackupOnlyCharging: StateFlow<Boolean> = preferencesManager.autoBackupOnlyCharging
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val autoBackupSkipLowStorage: StateFlow<Boolean> = preferencesManager.autoBackupSkipLowStorage
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val autoBackupLastTime: StateFlow<Long> = preferencesManager.autoBackupLastTime
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)
    val autoBackupLastSize: StateFlow<Long> = preferencesManager.autoBackupLastSize
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)
    val autoBackupLastStatus: StateFlow<String> = preferencesManager.autoBackupLastStatus
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    // Scheduled Reminders & Floating Notifications Flows
    val scheduledReminders: StateFlow<List<com.example.data.model.ScheduledReminder>> = preferencesManager.scheduledRemindersJson
        .map { com.example.data.model.ScheduledReminder.listFromJson(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val floatingNotificationConfig: StateFlow<com.example.data.model.FloatingNotificationConfig> = preferencesManager.floatingNotificationConfigJson
        .map { com.example.data.model.FloatingNotificationConfig.fromJson(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.example.data.model.FloatingNotificationConfig())

    // Active in-app floating reminder
    val activeFloatingReminder: StateFlow<com.example.data.model.ScheduledReminder?> =
        com.example.notification.ReminderScheduler.activeFloatingReminder

    fun dismissFloatingReminder() {
        com.example.notification.ReminderScheduler.dismissFloatingReminder()
    }

    fun saveScheduledReminder(reminder: com.example.data.model.ScheduledReminder) {
        viewModelScope.launch {
            val currentList = scheduledReminders.value.toMutableList()
            val existingIndex = currentList.indexOfFirst { it.id == reminder.id }
            if (existingIndex >= 0) {
                currentList[existingIndex] = reminder
            } else {
                currentList.add(reminder)
            }
            val json = com.example.data.model.ScheduledReminder.listToJson(currentList)
            preferencesManager.setScheduledRemindersJson(json)
            com.example.notification.ReminderScheduler.rescheduleAll(getApplication(), currentList)
        }
    }

    fun deleteScheduledReminder(reminderId: String) {
        viewModelScope.launch {
            val currentList = scheduledReminders.value.toMutableList()
            val reminderToRemove = currentList.find { it.id == reminderId }
            if (reminderToRemove != null) {
                currentList.remove(reminderToRemove)
                val json = com.example.data.model.ScheduledReminder.listToJson(currentList)
                preferencesManager.setScheduledRemindersJson(json)
                com.example.notification.ReminderScheduler.cancelSingle(getApplication(), reminderToRemove)
            }
        }
    }

    fun toggleScheduledReminderEnabled(reminderId: String, isEnabled: Boolean) {
        viewModelScope.launch {
            val currentList = scheduledReminders.value.toMutableList()
            val index = currentList.indexOfFirst { it.id == reminderId }
            if (index >= 0) {
                val updated = currentList[index].copy(isEnabled = isEnabled)
                currentList[index] = updated
                val json = com.example.data.model.ScheduledReminder.listToJson(currentList)
                preferencesManager.setScheduledRemindersJson(json)
                com.example.notification.ReminderScheduler.rescheduleAll(getApplication(), currentList)
            }
        }
    }

    fun updateFloatingNotificationConfig(config: com.example.data.model.FloatingNotificationConfig) {
        viewModelScope.launch {
            preferencesManager.setFloatingNotificationConfigJson(config.toJson().toString())
        }
    }

    fun previewFloatingNotification(reminder: com.example.data.model.ScheduledReminder) {
        com.example.notification.ReminderScheduler.showFloatingReminder(reminder)
    }

    val defaultReminderMessage: StateFlow<String> = preferencesManager.defaultReminderMessage
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "Did I forget to journal today?")

    fun setDefaultReminderMessage(message: String) {
        viewModelScope.launch {
            preferencesManager.setDefaultReminderMessage(message)
        }
    }

    val persistentNotificationEnabled: StateFlow<Boolean> = preferencesManager.persistentNotificationEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setPersistentNotificationEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.setPersistentNotificationEnabled(enabled)
        }
    }

    val exitAppEvent = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    // UI state
    // userWantsBuiltIn reflects the toggle in the toolbar / settings
    private val _userWantsBuiltInKeyboard = MutableStateFlow(true)
    val userWantsBuiltInKeyboard: StateFlow<Boolean> = _userWantsBuiltInKeyboard.asStateFlow()

    // 3x10 Layout State (Keyboard 1 & Keyboard 2)
    private val _keyboardLayout = MutableStateFlow(KeyboardLayouts.getDefault3x10Layout())
    val keyboardLayout: StateFlow<KeyboardLayout> = _keyboardLayout.asStateFlow()

    private val _keyboardLayout2 = MutableStateFlow(KeyboardLayouts.getDefault3x10Layout2())
    val keyboardLayout2: StateFlow<KeyboardLayout> = _keyboardLayout2.asStateFlow()

    private val _activeKeyboardIndex = MutableStateFlow(0)
    val activeKeyboardIndex: StateFlow<Int> = _activeKeyboardIndex.asStateFlow()

    private val _currentScreen = MutableStateFlow("EDITOR") // "EDITOR" or "SETTINGS"
    val currentScreen: StateFlow<String> = _currentScreen.asStateFlow()

    private val _currentDailyJournalDate = MutableStateFlow<String?>(null)
    val currentDailyJournalDate: StateFlow<String?> = _currentDailyJournalDate.asStateFlow()

    enum class NoteNavigationContext {
        NOTE_MANAGER,
        DAILY_JOURNAL
    }

    private val _noteNavigationContext = MutableStateFlow(NoteNavigationContext.NOTE_MANAGER)
    val noteNavigationContext: StateFlow<NoteNavigationContext> = _noteNavigationContext.asStateFlow()

    // Dialog & Sheet states
    val showStyleSheet = MutableStateFlow(false)
    val showLanguagePicker = MutableStateFlow(false)
    val showRenameDialog = MutableStateFlow(false)
    val showTemplatesSheet = MutableStateFlow(false)
    val editingKey = MutableStateFlow<KeyboardKey?>(null)

    // Auto-save debounce job
    private var autoSaveJob: Job? = null
    private var lastDeletedNote: Note? = null
    private var isCurrentNoteAutoCreated: Boolean = false

    init {
        // Collect supervisor finalized text
        viewModelScope.launch {
            speechSupervisor.finalCommittedText.collect { rawText ->
                processAndCommitDictatedText(rawText)
            }
        }

        // Collect batch voice journal transcripts (bypasses SpokenCommandsPipelineStep)
        viewModelScope.launch {
            vjApp.voiceJournalCoordinator.transcriptEvents.collect { event ->
                insertBatchVoiceJournalText(event)
            }
        }

        // Refresh active editor text if WorkManager appended a queued voice journal note
        viewModelScope.launch {
            vjApp.voiceJournalCoordinator.backgroundNoteUpdated.collect { updatedNote ->
                if (_currentNote.value?.id == updatedNote.id) {
                    _currentNote.value = updatedNote
                    _textFieldValue.value = TextFieldValue(
                        text = updatedNote.content,
                        selection = TextRange(updatedNote.content.length)
                    )
                }
            }
        }

        // Surface concise coordinator status toasts
        viewModelScope.launch {
            vjApp.voiceJournalCoordinator.statusToastEvents.collect { msg ->
                android.widget.Toast.makeText(getApplication(), msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        // Initialize non-blocking voice journal credential/model snapshots
        viewModelScope.launch(Dispatchers.IO) {
            _hasGeminiApiKey.value = vjApp.secureKeyStore.hasGeminiApiKey()
            _sherpaModelInfo.value = vjApp.modelAssetManager.inspectModel(
                com.example.engine.voicejournal.VoiceJournalEngineType.SHERPA_ZIPFORMER_BN
            )
            _tinyAsrAssetStatus.value = vjApp.modelAssetManager.getTinyAsrAssetStatus()
        }

        // Load persisted keyboard layout from DataStore
        viewModelScope.launch {
            val v = preferencesManager.keyboardLayoutVersion.first()
            if (v < 4) {
                preferencesManager.setKeyboardLayoutJson(null)
                preferencesManager.setKeyboardLayoutVersion(4)
                _keyboardLayout.value = KeyboardLayouts.getDefault3x10Layout()
            }
            preferencesManager.keyboardLayoutJson.collect { jsonStr ->
                if (!jsonStr.isNullOrBlank()) {
                    try {
                        _keyboardLayout.value = KeyboardLayouts.deserializeFromJson(jsonStr)
                    } catch (_: Exception) {
                        _keyboardLayout.value = KeyboardLayouts.getDefault3x10Layout()
                    }
                } else {
                    _keyboardLayout.value = KeyboardLayouts.getDefault3x10Layout()
                }
            }
        }

        viewModelScope.launch {
            preferencesManager.keyboardLayout2Json.collect { jsonStr ->
                if (!jsonStr.isNullOrBlank()) {
                    try {
                        _keyboardLayout2.value = KeyboardLayouts.deserializeFromJson(jsonStr)
                    } catch (_: Exception) {
                        _keyboardLayout2.value = KeyboardLayouts.getDefault3x10Layout2()
                    }
                } else {
                    _keyboardLayout2.value = KeyboardLayouts.getDefault3x10Layout2()
                }
            }
        }

        viewModelScope.launch {
            preferencesManager.activeKeyboardIndex.collect { idx ->
                _activeKeyboardIndex.value = idx.coerceIn(0, 1)
            }
        }

        // Auto-clean trash on start if configured
        viewModelScope.launch(Dispatchers.IO) {
            val days = preferencesManager.trashAutoEmptyDays.first()
            if (days > 0) {
                val cutoff = System.currentTimeMillis() - (days.toLong() * 24 * 60 * 60 * 1000)
                noteRepository.autoCleanTrash(cutoff)
            }
        }

        // Ensure returning users with existing notes are never prompted for onboarding
        viewModelScope.launch(Dispatchers.IO) {
            val existing = noteRepository.getLatestNote()
            if (existing != null && !preferencesManager.isOnboardingCompletedSync()) {
                preferencesManager.setOnboardingCompleted(true)
            }
        }

        // Cold start launches directly into the last note previously read/edited in reading mode
        viewModelScope.launch {
            checkMicrophonePermission()
            _isReadingMode.value = true
            val lastNoteId = preferencesManager.getLastOpenedNoteIdSync()
            var noteToLoad: Note? = null
            if (lastNoteId > 0L) {
                val found = noteRepository.getNoteOnce(lastNoteId)
                if (found != null && !found.isDeleted && !found.isArchived) {
                    noteToLoad = found
                }
            }
            if (noteToLoad == null) {
                noteToLoad = noteRepository.getLatestActiveNote() ?: noteRepository.getLatestNote()
            }
            if (noteToLoad == null) {
                val today = LocalDate.now()
                noteToLoad = getOrCreateDailyJournalNote(today)
            }

            val dateStr = com.example.ui.notes.extractNoteJournalDate(noteToLoad)
                ?.format(DateTimeFormatter.ISO_LOCAL_DATE)
                ?: noteToLoad.title.takeIf { it.length >= 10 && it[4] == '-' && it[7] == '-' }?.substring(0, 10)
                ?: runCatching {
                    java.time.Instant.ofEpochMilli(noteToLoad.createdAt).atZone(ZoneId.systemDefault()).toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE)
                }.getOrNull()
                ?: LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)

            withContext(Dispatchers.Main) {
                openDailyJournalNote(noteToLoad, dateStr, startInEditMode = false)
            }
        }

        // Auto Backup on app open check (skips if last backup is less than 1 hour old)
        viewModelScope.launch(Dispatchers.IO) {
            val enabled = preferencesManager.autoBackupEnabled.first()
            val onOpen = preferencesManager.autoBackupOnAppOpen.first()
            if (enabled && onOpen) {
                val lastTime = preferencesManager.autoBackupLastTime.first()
                val now = System.currentTimeMillis()
                if (now - lastTime >= 3600_000L) {
                    AutoBackupManager.performBackup(getApplication(), force = false)
                }
            }
        }

        // Reschedule reminders on app startup
        viewModelScope.launch(Dispatchers.IO) {
            val json = preferencesManager.scheduledRemindersJson.first()
            val list = com.example.data.model.ScheduledReminder.listFromJson(json)
            if (list.isNotEmpty()) {
                com.example.notification.ReminderScheduler.rescheduleAll(getApplication(), list)
            }
        }

        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(persistentNotificationEnabled, defaultReminderMessage) { enabled, msg ->
                Pair(enabled, msg)
            }.collect { (enabled, msg) ->
                com.example.notification.ReminderScheduler.updatePersistentNotification(getApplication(), enabled, msg)
            }
        }
    }

    private var isAppInForeground: Boolean = true

    private suspend fun cleanupEmptyNoteIfAbandoned(noteToLeave: Note?) {
        if (noteToLeave == null) return
        // Daily journal notes must always remain saved and associated with their date
        if (com.example.ui.notes.isDailyJournalNote(noteToLeave) ||
            _currentDailyJournalDate.value != null ||
            _noteNavigationContext.value == NoteNavigationContext.DAILY_JOURNAL) {
            return
        }

        val currentText = _textFieldValue.value.text.trim()
        val isCompletelyEmpty = noteToLeave.content.trim().isEmpty() && currentText.isEmpty()
        val isUntitledOrAuto = isCurrentNoteAutoCreated ||
                noteToLeave.title.startsWith("Untitled", ignoreCase = true) ||
                noteToLeave.title.matches(Regex("\\d+( \\d+)?"))

        if (isCompletelyEmpty && isUntitledOrAuto && !noteToLeave.isDeleted && !noteToLeave.isArchived) {
            autoSaveJob?.cancel()
            noteRepository.delete(noteToLeave)
            if (_currentNote.value?.id == noteToLeave.id) {
                withContext(Dispatchers.Main) {
                    _currentNote.value = null
                    _textFieldValue.value = TextFieldValue("")
                }
            }
        }
    }

    fun onAppForegroundStateChanged(inForeground: Boolean) {
        isAppInForeground = inForeground
        if (!inForeground) {
            val current = _currentNote.value
            if (current != null && (
                com.example.ui.notes.isDailyJournalNote(current) ||
                _currentDailyJournalDate.value != null ||
                _noteNavigationContext.value == NoteNavigationContext.DAILY_JOURNAL
            )) {
                flushAutoSave()
                return
            }

            val currentText = _textFieldValue.value.text.trim()
            val isCompletelyEmpty = (current?.content?.trim()?.isEmpty() == true) && currentText.isEmpty()
            val isUntitledOrAuto = isCurrentNoteAutoCreated ||
                    (current != null && (
                        current.title.startsWith("Untitled", ignoreCase = true) ||
                        current.title.matches(Regex("\\d+( \\d+)?"))
                    ))
            if (current != null && isCompletelyEmpty && isUntitledOrAuto && !current.isDeleted && !current.isArchived) {
                autoSaveJob?.cancel()
                (getApplication<Application>() as KothaPadApp).applicationScope.launch(Dispatchers.IO + NonCancellable) {
                    noteRepository.delete(current)
                }
                _currentNote.value = null
            } else {
                flushAutoSave()
            }
        }
    }

    fun loadNote(note: Note, preserveReadingMode: Boolean = true) {
        if (!preserveReadingMode) {
            _isReadingMode.value = false
        }
        val current = _currentNote.value
        if (current != null && current.id != note.id) {
            val noteToCleanup = current
            viewModelScope.launch(Dispatchers.IO) {
                cleanupEmptyNoteIfAbandoned(noteToCleanup)
            }
            if (!current.isDeleted && !current.isArchived) {
                flushAutoSave()
            }
            // Cancel any active refinement and clear pre-refine undo snapshot when switching notes
            if (refinementJob?.isActive == true) {
                cancelRefinement()
            }
            _lastPreRefineSnapshot.value = null
            _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Idle
        } else {
            autoSaveJob?.cancel()
        }
        isCurrentNoteAutoCreated = false
        _currentNote.value = note
        _textFieldValue.value = TextFieldValue(
            text = note.content,
            selection = TextRange(note.content.length)
        )
        undoStack.clear()
        redoStack.clear()
        updateUndoRedoStates()

        if (note.folder.isNotBlank()) {
            preferencesManager.setLastActiveFolderSync(note.folder)
            viewModelScope.launch {
                preferencesManager.setLastActiveFolder(note.folder)
            }
        }

        preferencesManager.setLastOpenedNoteIdSync(note.id)
        viewModelScope.launch {
            preferencesManager.setLastOpenedNoteId(note.id)
        }
    }

    fun updateTextFieldValue(newValue: TextFieldValue, isUserTyping: Boolean = true) {
        if (isUserTyping && newValue.text != _textFieldValue.value.text) {
            pushUndoState(_textFieldValue.value)
        }
        if (newValue.text.trim().isNotEmpty()) {
            isCurrentNoteAutoCreated = false
        }
        _textFieldValue.value = newValue
        triggerAutoSave(newValue.text)
    }

    fun triggerAutoSave(newContent: String) {
        autoSaveJob?.cancel()
        autoSaveJob = viewModelScope.launch(Dispatchers.IO) {
            delay(800) // ~800 ms after typing stops
            val note = _currentNote.value ?: return@launch
            if (note.isDeleted || note.isArchived) return@launch
            val updated = note.copy(
                content = newContent,
                updatedAt = System.currentTimeMillis()
            )
            noteRepository.update(updated)
            _currentNote.value = updated
        }
    }

    fun flushAutoSave() {
        autoSaveJob?.cancel()
        val note = _currentNote.value ?: return
        if (note.isDeleted || note.isArchived) return
        val currentText = _textFieldValue.value.text
        (getApplication<Application>() as KothaPadApp).applicationScope.launch(Dispatchers.IO + NonCancellable) {
            try {
                val toSave = if (note.content != currentText) {
                    note.copy(content = currentText, updatedAt = System.currentTimeMillis())
                } else {
                    note
                }
                if (!toSave.isDeleted && !toSave.isArchived) {
                    noteRepository.update(toSave)
                    withContext(Dispatchers.Main) {
                        if (_currentNote.value?.id == toSave.id) {
                            _currentNote.value = toSave
                        }
                    }
                }
            } catch (_: Exception) {
                // Non-blocking error
            }
        }
    }







    fun checkMicrophonePermission() {
        val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
            getApplication(),
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            showFinishSetupDialog.value = true
        }
    }

    // In-memory Undo / Redo
    private fun pushUndoState(oldValue: TextFieldValue) {
        if (undoStack.size > 50) {
            undoStack.removeAt(0)
        }
        undoStack.add(oldValue)
        redoStack.clear()
        updateUndoRedoStates()
    }

    fun undo() {
        if (undoStack.isNotEmpty()) {
            val current = _textFieldValue.value
            redoStack.add(current)
            val previous = undoStack.removeAt(undoStack.lastIndex)
            _textFieldValue.value = previous
            triggerAutoSave(previous.text)
            updateUndoRedoStates()
        }
    }

    fun redo() {
        if (redoStack.isNotEmpty()) {
            val current = _textFieldValue.value
            undoStack.add(current)
            val next = redoStack.removeAt(redoStack.lastIndex)
            _textFieldValue.value = next
            triggerAutoSave(next.text)
            updateUndoRedoStates()
        }
    }

    private fun updateUndoRedoStates() {
        _canUndo.value = undoStack.isNotEmpty()
        _canRedo.value = redoStack.isNotEmpty()
    }

    // Keyboard Key Action Handler
    fun onKeyboardKey(key: KeyboardKey) {
        val currentVal = _textFieldValue.value
        val text = currentVal.text
        val selection = currentVal.selection

        when (key.actionType) {
            KeyActionType.INSERT -> {
                val output = key.outputText ?: key.label
                // Check if output contains date/time/weekday/cursor tokens
                if (output.contains("{date}") || output.contains("{time}") ||
                    output.contains("{datetime}") || output.contains("{weekday}") ||
                    output.contains("{cursor}")) {
                    val processed = StampProcessor.processTemplate(
                        template = output,
                        customDateFormat = key.dateFormat,
                        customTimeFormat = key.timeFormat
                    )
                    insertTextAtSelection(processed.outputText, processed.cursorOffsetFromStart)
                } else if (key.smartSpacing) {
                    insertSmartPunctuation(output)
                } else {
                    insertTextAtSelection(output)
                }
            }
            KeyActionType.SPACE -> {
                insertTextAtSelection(" ")
            }
            KeyActionType.ENTER -> {
                if (markdownSettings.value.markdownEnabled && markdownSettings.value.autoContinueLists) {
                    val continued = com.example.markdown.MarkdownListAutoContinuer.handleEnter(_textFieldValue.value)
                    if (continued != null) {
                        updateTextFieldValue(continued)
                    } else {
                        insertTextAtSelection("\n")
                    }
                } else {
                    insertTextAtSelection("\n")
                }
            }
            KeyActionType.NEW_PARAGRAPH -> {
                insertTextAtSelection("\n\n")
            }
            KeyActionType.BACKSPACE -> {
                if (selection.start != selection.end) {
                    val newText = text.removeRange(selection.min, selection.max)
                    updateTextFieldValue(
                        TextFieldValue(newText, TextRange(selection.min))
                    )
                } else if (selection.start > 0) {
                    val deletePos = selection.start - 1
                    val newText = text.removeRange(deletePos, deletePos + 1)
                    updateTextFieldValue(
                        TextFieldValue(newText, TextRange(deletePos))
                    )
                }
            }
            KeyActionType.DELETE_WORD -> {
                deleteLastWord()
            }
            KeyActionType.CURSOR_LEFT -> {
                if (selection.min > 0) {
                    val newPos = (selection.min - 1).coerceAtLeast(0)
                    _textFieldValue.value = currentVal.copy(selection = TextRange(newPos))
                }
            }
            KeyActionType.CURSOR_RIGHT -> {
                if (selection.max < text.length) {
                    val newPos = (selection.max + 1).coerceAtMost(text.length)
                    _textFieldValue.value = currentVal.copy(selection = TextRange(newPos))
                }
            }
            KeyActionType.CURSOR_UP -> {
                moveCursorVertically(up = true)
            }
            KeyActionType.CURSOR_DOWN -> {
                moveCursorVertically(up = false)
            }
            KeyActionType.WORD_LEFT -> {
                val cursor = selection.min
                val before = text.take(cursor).trimEnd()
                val lastSpace = before.lastIndexOfAny(charArrayOf(' ', '\n', '\t', '।', '.', ',', '?', '!'))
                val newPos = if (lastSpace >= 0) lastSpace + 1 else 0
                _textFieldValue.value = currentVal.copy(selection = TextRange(newPos))
            }
            KeyActionType.WORD_RIGHT -> {
                val cursor = selection.max
                val after = text.substring(cursor)
                val firstSpace = after.indexOfAny(charArrayOf(' ', '\n', '\t', '।', '.', ',', '?', '!'))
                val newPos = if (firstSpace >= 0) {
                    (cursor + firstSpace + 1).coerceAtMost(text.length)
                } else text.length
                _textFieldValue.value = currentVal.copy(selection = TextRange(newPos))
            }
            KeyActionType.LINE_START -> {
                val cursor = selection.min
                val lineStart = text.lastIndexOf('\n', cursor - 1)
                val newPos = if (lineStart >= 0) lineStart + 1 else 0
                _textFieldValue.value = currentVal.copy(selection = TextRange(newPos))
            }
            KeyActionType.LINE_END -> {
                val cursor = selection.max
                val lineEnd = text.indexOf('\n', cursor)
                val newPos = if (lineEnd >= 0) lineEnd else text.length
                _textFieldValue.value = currentVal.copy(selection = TextRange(newPos))
            }
            KeyActionType.OPEN_TEMPLATES -> {
                showTemplatesSheet.value = true
            }
            KeyActionType.CHANGE_LANGUAGE -> {
                showLanguagePicker.value = true
            }
            KeyActionType.UNDO -> {
                undo()
            }
            KeyActionType.REDO -> {
                redo()
            }
            KeyActionType.SELECT_ALL -> {
                _textFieldValue.value = currentVal.copy(selection = TextRange(0, text.length))
            }
            KeyActionType.PASTE -> {
                val clipboard = getApplication<Application>().getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val item = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
                if (!item.isNullOrEmpty()) {
                    insertTextAtSelection(item)
                }
            }
            KeyActionType.TOGGLE_SYSTEM_KEYBOARD -> {
                _userWantsBuiltInKeyboard.value = !_userWantsBuiltInKeyboard.value
            }
            KeyActionType.TOGGLE_EDIT_MODE -> {
                setKeyboardEditMode(!keyboardEditMode.value)
            }
            KeyActionType.SWITCH_LAYOUT -> {
                switchKeyboardLayout()
            }
            KeyActionType.DISMISS_KEYBOARD -> {
                _userWantsBuiltInKeyboard.value = false
            }
            KeyActionType.EXIT -> {
                exitAppEvent.tryEmit(Unit)
            }
        }
    }

    private fun insertSmartPunctuation(mark: String) {
        val currentVal = _textFieldValue.value
        val text = currentVal.text
        val selection = currentVal.selection
        val start = selection.min
        val end = selection.max

        // Check if there is one trailing space right before the cursor
        val deleteTrailingSpace = (start > 0 && text[start - 1] == ' ')
        val actualStart = if (deleteTrailingSpace) start - 1 else start

        val insertion = "$mark "
        val newText = text.substring(0, actualStart) + insertion + text.substring(end)
        val newCursor = (actualStart + insertion.length).coerceIn(0, newText.length)

        updateTextFieldValue(
            TextFieldValue(text = newText, selection = TextRange(newCursor))
        )
    }

    private fun moveCursorVertically(up: Boolean) {
        val currentVal = _textFieldValue.value
        val text = currentVal.text
        val cursor = currentVal.selection.min
        val lines = text.split("\n")

        var currentLineIndex = 0
        var charCount = 0
        var colInLine = 0

        for ((index, line) in lines.withIndex()) {
            val lineLengthWithNewline = line.length + 1
            if (cursor <= charCount + line.length) {
                currentLineIndex = index
                colInLine = cursor - charCount
                break
            }
            charCount += lineLengthWithNewline
        }

        val targetLineIndex = if (up) currentLineIndex - 1 else currentLineIndex + 1
        if (targetLineIndex in lines.indices) {
            var targetCharOffset = 0
            for (i in 0 until targetLineIndex) {
                targetCharOffset += lines[i].length + 1
            }
            val targetLine = lines[targetLineIndex]
            val newCursor = (targetCharOffset + minOf(colInLine, targetLine.length)).coerceIn(0, text.length)
            _textFieldValue.value = currentVal.copy(selection = TextRange(newCursor))
        } else {
            // Reached start or end
            val newCursor = if (up) 0 else text.length
            _textFieldValue.value = currentVal.copy(selection = TextRange(newCursor))
        }
    }

    fun insertTextAtSelection(insertText: String, cursorRelativeOffset: Int = insertText.length) {
        val currentVal = _textFieldValue.value
        val text = currentVal.text
        val selection = currentVal.selection

        val start = selection.min
        val end = selection.max

        val newText = text.substring(0, start) + insertText + text.substring(end)
        val newCursor = (start + cursorRelativeOffset).coerceIn(0, newText.length)

        updateTextFieldValue(
            TextFieldValue(text = newText, selection = TextRange(newCursor))
        )
    }

    // Templates & Stamps
    fun insertTemplate(template: Stamp) {
        val processed = StampProcessor.processTemplate(template.templateText)
        insertTextAtSelection(processed.outputText, processed.cursorOffsetFromStart)
    }

    fun saveTemplate(template: Stamp) {
        viewModelScope.launch(Dispatchers.IO) {
            if (template.id == 0L) {
                stampRepository.insert(template)
            } else {
                stampRepository.update(template)
            }
        }
    }

    fun deleteTemplate(template: Stamp) {
        viewModelScope.launch(Dispatchers.IO) {
            stampRepository.delete(template)
        }
    }

    // Keyboard Customization & Persistence
    fun switchKeyboardLayout() {
        val nextIndex = if (_activeKeyboardIndex.value == 0) 1 else 0
        setActiveKeyboardIndex(nextIndex)
    }

    fun setActiveKeyboardIndex(index: Int) {
        val target = index.coerceIn(0, 1)
        _activeKeyboardIndex.value = target
        viewModelScope.launch(Dispatchers.IO) {
            preferencesManager.setActiveKeyboardIndex(target)
        }
    }

    fun updateKeyInLayout(updatedKey: KeyboardKey) {
        val isLayout2Key = _keyboardLayout2.value.rows.any { row -> row.keys.any { it.id == updatedKey.id } } ||
                (_activeKeyboardIndex.value == 1 && !_keyboardLayout.value.rows.any { row -> row.keys.any { it.id == updatedKey.id } })

        val current = if (isLayout2Key) _keyboardLayout2.value else _keyboardLayout.value
        val oldKey = current.rows.flatMap { it.keys }.find { it.id == updatedKey.id }
        if (oldKey?.actionType == KeyActionType.TOGGLE_EDIT_MODE && updatedKey.actionType != KeyActionType.TOGGLE_EDIT_MODE) {
            val totalEditKeys = current.rows.sumOf { r -> r.keys.count { it.actionType == KeyActionType.TOGGLE_EDIT_MODE } }
            if (totalEditKeys <= 1) {
                return
            }
        }

        if (isLayout2Key) {
            val newRows = current.rows.map { row ->
                val newKeys = row.keys.map { k ->
                    if (k.id == updatedKey.id) updatedKey else k
                }
                row.copy(keys = newKeys)
            }
            val newLayout = KeyboardLayouts.ensureEditingTogglePresence(current.copy(rows = newRows))
            _keyboardLayout2.value = newLayout

            viewModelScope.launch(Dispatchers.IO) {
                val json = KeyboardLayouts.serializeToJson(newLayout)
                preferencesManager.setKeyboardLayout2Json(json)
            }
        } else {
            val newRows = current.rows.map { row ->
                val newKeys = row.keys.map { k ->
                    if (k.id == updatedKey.id) updatedKey else k
                }
                row.copy(keys = newKeys)
            }
            val newLayout = KeyboardLayouts.ensureEditingTogglePresence(current.copy(rows = newRows))
            _keyboardLayout.value = newLayout

            viewModelScope.launch(Dispatchers.IO) {
                val json = KeyboardLayouts.serializeToJson(newLayout)
                preferencesManager.setKeyboardLayoutJson(json)
            }
        }
    }

    fun swapKeysInLayout(fromRow: Int, fromCol: Int, toRow: Int, toCol: Int, keyboardIndex: Int = _activeKeyboardIndex.value) {
        if (fromRow == toRow && fromCol == toCol) return
        val currentLayout = if (keyboardIndex == 1) _keyboardLayout2.value else _keyboardLayout.value
        if (fromRow !in currentLayout.rows.indices || toRow !in currentLayout.rows.indices) return
        if (fromCol !in currentLayout.rows[fromRow].keys.indices || toCol !in currentLayout.rows[toRow].keys.indices) return

        val newRows = currentLayout.rows.map { it.keys.toMutableList() }.toMutableList()
        val temp = newRows[fromRow][fromCol]
        newRows[fromRow][fromCol] = newRows[toRow][toCol]
        newRows[toRow][toCol] = temp

        val updatedLayout = currentLayout.copy(rows = newRows.map { com.example.data.model.KeyboardRow(it) })
        if (keyboardIndex == 1) {
            _keyboardLayout2.value = updatedLayout
            viewModelScope.launch(Dispatchers.IO) {
                preferencesManager.setKeyboardLayout2Json(KeyboardLayouts.serializeToJson(updatedLayout))
            }
        } else {
            _keyboardLayout.value = updatedLayout
            viewModelScope.launch(Dispatchers.IO) {
                preferencesManager.setKeyboardLayoutJson(KeyboardLayouts.serializeToJson(updatedLayout))
            }
        }
    }

    fun swapKeysBetweenLayouts(fromKbd: Int, fromRow: Int, fromCol: Int, toKbd: Int, toRow: Int, toCol: Int) {
        if (fromKbd == toKbd) {
            swapKeysInLayout(fromRow, fromCol, toRow, toCol, fromKbd)
            return
        }
        val layout1 = _keyboardLayout.value
        val layout2 = _keyboardLayout2.value

        val rows1 = layout1.rows.map { it.keys.toMutableList() }.toMutableList()
        val rows2 = layout2.rows.map { it.keys.toMutableList() }.toMutableList()

        val fromKey = if (fromKbd == 0) rows1.getOrNull(fromRow)?.getOrNull(fromCol) else rows2.getOrNull(fromRow)?.getOrNull(fromCol)
        val toKey = if (toKbd == 0) rows1.getOrNull(toRow)?.getOrNull(toCol) else rows2.getOrNull(toRow)?.getOrNull(toCol)

        if (fromKey == null || toKey == null) return

        val fromKbdEditKeysCount = (if (fromKbd == 0) rows1 else rows2).sumOf { r -> r.count { it.actionType == KeyActionType.TOGGLE_EDIT_MODE } }
        val toKbdEditKeysCount = (if (toKbd == 0) rows1 else rows2).sumOf { r -> r.count { it.actionType == KeyActionType.TOGGLE_EDIT_MODE } }

        if (fromKey.actionType == KeyActionType.TOGGLE_EDIT_MODE && fromKbdEditKeysCount <= 1 && toKey.actionType != KeyActionType.TOGGLE_EDIT_MODE) {
            return
        }
        if (toKey.actionType == KeyActionType.TOGGLE_EDIT_MODE && toKbdEditKeysCount <= 1 && fromKey.actionType != KeyActionType.TOGGLE_EDIT_MODE) {
            return
        }

        if (fromKbd == 0) {
            rows1[fromRow][fromCol] = toKey
            rows2[toRow][toCol] = fromKey
        } else {
            rows2[fromRow][fromCol] = toKey
            rows1[toRow][toCol] = fromKey
        }

        val updatedLayout1 = KeyboardLayouts.ensureEditingTogglePresence(layout1.copy(rows = rows1.map { com.example.data.model.KeyboardRow(it) }))
        val updatedLayout2 = KeyboardLayouts.ensureEditingTogglePresence(layout2.copy(rows = rows2.map { com.example.data.model.KeyboardRow(it) }))

        _keyboardLayout.value = updatedLayout1
        _keyboardLayout2.value = updatedLayout2

        viewModelScope.launch(Dispatchers.IO) {
            preferencesManager.setKeyboardLayoutJson(KeyboardLayouts.serializeToJson(updatedLayout1))
            preferencesManager.setKeyboardLayout2Json(KeyboardLayouts.serializeToJson(updatedLayout2))
        }
    }

    fun resetKeyToDefault(keyToReset: KeyboardKey) {
        val isLayout2Key = _keyboardLayout2.value.rows.any { row -> row.keys.any { it.id == keyToReset.id } } || _activeKeyboardIndex.value == 1
        val defaultLayout = if (isLayout2Key) KeyboardLayouts.getDefault3x10Layout2() else KeyboardLayouts.getDefault3x10Layout()
        val defaultKey = defaultLayout.rows.flatMap { it.keys }.find { it.id == keyToReset.id } ?: return
        updateKeyInLayout(defaultKey)
    }

    fun resetKeyboardLayout(keyboardIndex: Int = _activeKeyboardIndex.value) {
        if (keyboardIndex == 1) {
            val defaultLayout = KeyboardLayouts.getDefault3x10Layout2()
            _keyboardLayout2.value = defaultLayout
            viewModelScope.launch(Dispatchers.IO) {
                preferencesManager.setKeyboardLayout2Json(null)
            }
        } else {
            val defaultLayout = KeyboardLayouts.getDefault3x10Layout()
            _keyboardLayout.value = defaultLayout
            viewModelScope.launch(Dispatchers.IO) {
                preferencesManager.setKeyboardLayoutJson(null)
            }
        }
    }

    fun importKeyboardLayoutJson(jsonStr: String, keyboardIndex: Int = _activeKeyboardIndex.value): Boolean {
        return try {
            val layout = KeyboardLayouts.deserializeFromJson(jsonStr)
            if (keyboardIndex == 1) {
                _keyboardLayout2.value = layout
                viewModelScope.launch(Dispatchers.IO) {
                    preferencesManager.setKeyboardLayout2Json(jsonStr)
                }
            } else {
                _keyboardLayout.value = layout
                viewModelScope.launch(Dispatchers.IO) {
                    preferencesManager.setKeyboardLayoutJson(jsonStr)
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun exportKeyboardLayoutJson(keyboardIndex: Int = _activeKeyboardIndex.value): String {
        val layout = if (keyboardIndex == 1) _keyboardLayout2.value else _keyboardLayout.value
        return KeyboardLayouts.serializeToJson(layout)
    }

    fun setUserWantsBuiltInKeyboard(wants: Boolean) {
        _userWantsBuiltInKeyboard.value = wants
    }

    // Dictated Text Processing via Pipeline
    private suspend fun processAndCommitDictatedText(rawSpeech: String) {
        val activeLang = _currentNote.value?.languageCode ?: defaultLanguage.value
        val activeCommands = withContext(Dispatchers.IO) {
            spokenCommandRepository.getCommandsForLanguage(if (activeLang.startsWith("bn")) "bn" else "en")
        }

        val pipeline = TextPipeline.createDefault(
            spacingEnabled = pipelineSpacingPref.value,
            autoCapEnabled = pipelineAutoCapPref.value,
            commandsEnabled = pipelineCommandsPref.value
        )

        val currentVal = _textFieldValue.value
        val preceding = currentVal.text.take(currentVal.selection.min)

        val context = PipelineContext(
            languageCode = activeLang,
            precedingText = preceding,
            activeCommands = activeCommands,
            onTriggerAction = { actionCode ->
                handleSpokenAction(actionCode)
            }
        )

        val processedText = pipeline.execute(rawSpeech, context)

        if (processedText.isNotEmpty()) {
            withContext(Dispatchers.Main) {
                when (insertionModePref.value) {
                    "APPEND_END" -> {
                        val currentText = _textFieldValue.value.text
                        val separator = if (currentText.isNotEmpty() && !currentText.endsWith(" ") && !currentText.endsWith("\n")) " " else ""
                        val finalText = currentText + separator + processedText
                        updateTextFieldValue(
                            TextFieldValue(finalText, TextRange(finalText.length))
                        )
                    }
                    "REPLACE_SELECTION", "AT_CURSOR" -> {
                        insertTextAtSelection(processedText)
                    }
                    else -> insertTextAtSelection(processedText)
                }
            }
        }
    }

    private fun handleSpokenAction(actionCode: String) {
        viewModelScope.launch(Dispatchers.Main) {
            when (actionCode) {
                "DELETE_LAST_WORD" -> {
                    deleteLastWord()
                }
                "UNDO" -> {
                    undo()
                }
                "STOP_DICTATION" -> {
                    stopDictation()
                }
            }
        }
    }

    private fun deleteLastWord() {
        val currentVal = _textFieldValue.value
        val text = currentVal.text
        val cursor = currentVal.selection.min
        if (cursor <= 0) return

        val beforeCursor = text.substring(0, cursor)
        val trimmed = beforeCursor.trimEnd()
        val lastSpaceIndex = trimmed.lastIndexOfAny(charArrayOf(' ', '\n', '\t', '।', '.', ',', '?', '!'))

        val newCursor = if (lastSpaceIndex >= 0) lastSpaceIndex + 1 else 0
        val newText = text.substring(0, newCursor) + text.substring(cursor)

        updateTextFieldValue(
            TextFieldValue(newText, TextRange(newCursor))
        )
    }

    // Dictation Supervisor Controls
    fun toggleDictation() {
        when (dictationState.value) {
            is DictationState.Idle -> startDictation()
            is DictationState.Listening, is DictationState.Starting, is DictationState.Restarting -> stopDictation()
            is DictationState.Paused -> resumeDictation()
            is DictationState.Error -> startDictation()
        }
    }

    fun startDictation() {
        if (vjApp.voiceJournalCoordinator.isRecordingOrPaused) {
            android.widget.Toast.makeText(
                getApplication(),
                "Stop voice journal recording first",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        _isReadingMode.value = false
        val lang = _currentNote.value?.languageCode ?: defaultLanguage.value
        val mode = DictationMode.valueOf(dictationModePref.value)

        speechSupervisor.startDictation(
            language = lang,
            mode = mode,
            offline = offlinePreferredPref.value,
            muteBeepMethod = muteBeepMethodPref.value,
            pauseToleranceSec = pauseToleranceSecPref.value,
            idleStopMin = idleAutoStopMinPref.value,
            timedDurationMin = timedMinutesPref.value
        )

        // Start background foreground service for microphone
        DictationService.startService(getApplication())
    }

    fun stopDictation() {
        speechSupervisor.stopDictation()
        DictationService.stopService(getApplication())
    }

    fun pauseDictation() {
        speechSupervisor.pauseDictation()
    }

    fun resumeDictation() {
        speechSupervisor.resumeDictation()
    }

    fun setDictationMode(mode: DictationMode) {
        viewModelScope.launch {
            preferencesManager.setDictationMode(mode.name)
        }
    }

    fun onPushToTalkPress(isPressed: Boolean) {
        if (isPressed) {
            startDictation()
        } else {
            speechSupervisor.pauseDictation()
        }
    }

    // Language
    fun setNoteLanguage(langCode: String) {
        val note = _currentNote.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val updated = note.copy(languageCode = langCode)
            noteRepository.update(updated)
            _currentNote.value = updated
        }
    }

    fun cycleFavoriteLanguage() {
        val favorites = favoriteLanguages.value.toList()
        if (favorites.isEmpty()) return
        val currentLang = _currentNote.value?.languageCode ?: defaultLanguage.value
        val currentIndex = favorites.indexOfFirst { it.equals(currentLang, ignoreCase = true) }
        val nextIndex = if (currentIndex != -1) (currentIndex + 1) % favorites.size else 0
        setNoteLanguage(favorites[nextIndex])
    }

    fun toggleFavoriteLanguage(langCode: String) {
        val current = favoriteLanguages.value.toMutableSet()
        if (current.contains(langCode)) {
            if (current.size > 1) current.remove(langCode)
        } else {
            current.add(langCode)
        }
        viewModelScope.launch {
            preferencesManager.setFavoriteLanguages(current)
        }
    }

    // Notes Management
    fun createNewNote(
        folder: String? = null,
        template: Stamp? = null,
        customTitle: String? = null,
        startRecording: Boolean = false
    ) {
        clearDailyJournalNavigation()
        _isReadingMode.value = false
        flushAutoSave()
        viewModelScope.launch(Dispatchers.IO) {
            val defaultLang = defaultLanguage.value
            val locationMode = preferencesManager.newNoteLocationMode.first()
            val fixedFolder = preferencesManager.fixedNewNoteFolder.first()
            val lastActive = preferencesManager.getLastActiveFolderSync()

            val targetFolder = when {
                !folder.isNullOrBlank() -> folder
                locationMode == "LAST_WORKED_ON" -> if (lastActive.isNotBlank()) lastActive else "General"
                locationMode == "CURRENT_OPEN" -> _currentNote.value?.folder ?: "General"
                locationMode == "FIXED" -> if (fixedFolder.isNotBlank()) fixedFolder else "General"
                locationMode == "ROOT" -> "General"
                locationMode == "ASK_POPUP" -> if (lastActive.isNotBlank()) lastActive else "General"
                else -> if (lastActive.isNotBlank()) lastActive else "General"
            }

            preferencesManager.setLastActiveFolder(targetFolder)

            val namingRule = preferencesManager.newNoteNamingRule.first()
            val initialTitle = if (!customTitle.isNullOrBlank()) {
                customTitle
            } else if (template != null) {
                template.label
            } else {
                when (namingRule) {
                    "UNTITLED" -> "Untitled note"
                    "DATE_TIME" -> java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
                    "DATE_ONLY" -> java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).format(java.util.Date())
                    "FIRST_LINE" -> "Untitled note"
                    "ASK_ME" -> "Untitled note"
                    else -> "Untitled note"
                }
            }

            val initialContent = if (template != null) {
                StampProcessor.processTemplate(template.templateText).outputText
            } else ""

            val newNote = Note(
                title = initialTitle,
                content = initialContent,
                languageCode = defaultLang,
                folder = targetFolder,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis()
            )
            val id = noteRepository.insert(newNote)
            val inserted = noteRepository.getNoteOnce(id)

            val afterAction = preferencesManager.afterCreatingNote.first()

            withContext(Dispatchers.Main) {
                if (inserted != null) {
                    loadNote(inserted)
                    isCurrentNoteAutoCreated = true
                    if (startRecording) {
                        startDictation()
                    }
                }
            }
        }
    }

    fun renameCurrentNote(newTitle: String) {
        val note = _currentNote.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val updated = note.copy(title = newTitle, updatedAt = System.currentTimeMillis())
            noteRepository.update(updated, writeContent = false)
            _currentNote.value = updated
        }
    }

    fun togglePinCurrentNote(note: Note) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = note.copy(isPinned = !note.isPinned)
            noteRepository.update(updated, writeContent = false)
            if (_currentNote.value?.id == note.id) {
                _currentNote.value = updated
            }
        }
    }

    // Soft Delete (Trash)
    fun trashNote(note: Note) {
        lastDeletedNote = note
        autoSaveJob?.cancel()
        val isCurrentNote = _currentNote.value?.id == note.id
        if (isCurrentNote) {
            _currentNote.value = null
        }
        viewModelScope.launch(Dispatchers.IO) {
            val updated = note.copy(isDeleted = true, deletedAt = System.currentTimeMillis(), isPinned = false)
            noteRepository.update(updated, writeContent = false)
            if (isCurrentNote) {
                val remaining = noteRepository.getLatestActiveNote()
                withContext(Dispatchers.Main) {
                    if (remaining != null) {
                        loadNote(remaining)
                    } else {
                        createNewNote()
                    }
                }
            }
        }
    }

    // Restore from Trash
    fun restoreNote(note: Note) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = note.copy(isDeleted = false, deletedAt = null)
            noteRepository.update(updated, writeContent = false)
        }
    }

    // Permanent Delete
    fun permanentlyDeleteNote(note: Note) {
        autoSaveJob?.cancel()
        val isCurrent = _currentNote.value?.id == note.id
        if (isCurrent) {
            _currentNote.value = null
        }
        viewModelScope.launch(Dispatchers.IO) {
            noteRepository.delete(note)
            if (isCurrent) {
                val remaining = noteRepository.getLatestActiveNote()
                withContext(Dispatchers.Main) {
                    if (remaining != null) loadNote(remaining) else createNewNote()
                }
            }
        }
    }

    fun emptyTrash() {
        viewModelScope.launch(Dispatchers.IO) {
            noteRepository.emptyTrash()
        }
    }

    // Archive / Unarchive
    fun toggleArchiveNote(note: Note) {
        val willArchive = !note.isArchived
        val isCurrent = _currentNote.value?.id == note.id
        if (willArchive && isCurrent) {
            autoSaveJob?.cancel()
            _currentNote.value = null
        }
        viewModelScope.launch(Dispatchers.IO) {
            val updated = note.copy(isArchived = willArchive)
            noteRepository.update(updated, writeContent = false)
            if (willArchive && isCurrent) {
                val remaining = noteRepository.getLatestActiveNote()
                withContext(Dispatchers.Main) {
                    if (remaining != null) loadNote(remaining) else createNewNote()
                }
            }
        }
    }

    fun deleteNote(note: Note, onDeleted: () -> Unit) {
        trashNote(note)
        onDeleted()
    }

    fun restoreLastDeletedNote() {
        val note = lastDeletedNote ?: return
        restoreNote(note)
        loadNote(note)
    }

    // Notes Manager & Tree Explorer Operations
    fun setShowNoteMetricsInList(show: Boolean) {
        viewModelScope.launch {
            preferencesManager.setShowNoteMetricsInList(show)
        }
    }

    fun setNoteMetricsStyle(style: String) {
        viewModelScope.launch {
            preferencesManager.setNoteMetricsStyle(style)
        }
    }


    fun duplicateNote(note: Note) {
        viewModelScope.launch(Dispatchers.IO) {
            val copy = note.copy(
                id = 0,
                title = note.title,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
                isPinned = false
            )
            val newId = noteRepository.insert(copy)
            val inserted = noteRepository.getNoteOnce(newId)
            if (inserted != null) {
                withContext(Dispatchers.Main) {
                    loadNote(inserted)
                }
            }
        }
    }

    fun renameNote(note: Note, newTitle: String) {
        val trimmed = newTitle.trim()
        viewModelScope.launch(Dispatchers.IO) {
            val updated = note.copy(title = trimmed, updatedAt = System.currentTimeMillis())
            noteRepository.update(updated, writeContent = false)
            if (_currentNote.value?.id == note.id) {
                _currentNote.value = updated
            }
        }
    }

    // Template Operations
    fun togglePinTemplate(stamp: Stamp) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = stamp.copy(isPinned = !stamp.isPinned)
            stampRepository.update(updated)
        }
    }

    fun reorderTemplates(stamps: List<Stamp>) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = stamps.mapIndexed { idx, s -> s.copy(orderIndex = idx) }
            stampRepository.updateAll(updated)
        }
    }

    fun setTrashAutoEmptyDaysPref(days: Int) {
        viewModelScope.launch {
            preferencesManager.setTrashAutoEmptyDays(days)
        }
    }

    fun setDefaultNewNoteFolderPref(folder: String) {
        viewModelScope.launch {
            preferencesManager.setDefaultNewNoteFolder(folder)
        }
    }

    fun clearCurrentNoteText() {
        pushUndoState(_textFieldValue.value)
        updateTextFieldValue(TextFieldValue(""))
    }

    // Styling & Appearance Settings
    fun setFontSize(size: Float) {
        viewModelScope.launch { preferencesManager.setEditorFontSize(size) }
    }

    fun zoomIn() {
        val newSize = (editorFontSize.value + 2f).coerceAtMost(32f)
        setFontSize(newSize)
    }

    fun zoomOut() {
        val newSize = (editorFontSize.value - 2f).coerceAtLeast(12f)
        setFontSize(newSize)
    }

    fun setLineSpacing(spacing: Float) {
        viewModelScope.launch { preferencesManager.setEditorLineSpacing(spacing) }
    }

    fun setFontFamily(family: String) {
        viewModelScope.launch { preferencesManager.setEditorFontFamily(family) }
    }

    fun setNoteHighlight(tintKey: String?) {
        val note = _currentNote.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val updated = note.copy(highlightColor = tintKey)
            noteRepository.update(updated, writeContent = false)
            _currentNote.value = updated
        }
    }

    fun toggleKeyboard() {
        _userWantsBuiltInKeyboard.value = !_userWantsBuiltInKeyboard.value
    }

    fun setKeyboardKeyHeightDp(dp: Int) = viewModelScope.launch { preferencesManager.setKeyboardKeyHeightDp(dp) }
    fun setKeyboardFontSizeSp(sp: Int) = viewModelScope.launch { preferencesManager.setKeyboardFontSizeSp(sp) }
    fun setKeyboardHaptic(enabled: Boolean) = viewModelScope.launch { preferencesManager.setKeyboardHaptic(enabled) }
    fun setKeyboardHoldBehavior(behavior: String) = viewModelScope.launch { preferencesManager.setKeyboardHoldBehavior(behavior) }
    fun setKeyboardEditMode(editMode: Boolean) = viewModelScope.launch { preferencesManager.setKeyboardEditMode(editMode) }

    fun navigateTo(screen: String) {
        _currentScreen.value = screen
    }

    fun openDailyJournalManager() {
        _currentScreen.value = "DAILY_JOURNAL_MANAGER"
    }

    fun onBackFromDailyJournalManager() {
        _currentScreen.value = "EDITOR"
    }

    fun returnToDailyJournalManager() {
        flushAutoSave()
        _currentDailyJournalDate.value = null
        _noteNavigationContext.value = NoteNavigationContext.NOTE_MANAGER
        _currentScreen.value = "DAILY_JOURNAL_MANAGER"
    }

    fun clearDailyJournalNavigation() {
        _currentDailyJournalDate.value = null
        _noteNavigationContext.value = NoteNavigationContext.NOTE_MANAGER
    }

    fun openDailyJournalNote(note: Note, dateStr: String, startInEditMode: Boolean = false) {
        flushAutoSave()
        loadNote(note, preserveReadingMode = false)
        setReadingMode(!startInEditMode)
        _noteNavigationContext.value = NoteNavigationContext.DAILY_JOURNAL
        _currentDailyJournalDate.value = dateStr
        if (startInEditMode) {
            triggerEditorFocus()
        }
        navigateTo("EDITOR")
    }

    fun getJournalNotesSortedChronologically(): List<Pair<LocalDate, Note>> {
        return allNotes.value
            .filter { !it.isDeleted && !it.isArchived }
            .mapNotNull { note ->
                val date = com.example.ui.notes.extractNoteJournalDate(note)
                    ?: runCatching {
                        java.time.Instant.ofEpochMilli(note.createdAt).atZone(ZoneId.systemDefault()).toLocalDate()
                    }.getOrNull()
                if (date != null) Pair(date, note) else null
            }
            .groupBy { it.first }
            .mapValues { (_, notesForDate) ->
                notesForDate.find { com.example.ui.notes.isDailyJournalNote(it.second) }?.second
                    ?: notesForDate.maxByOrNull { it.second.updatedAt }?.second
                    ?: notesForDate.first().second
            }
            .map { Pair(it.key, it.value) }
            .sortedBy { it.first }
    }

    fun getCurrentJournalDate(): LocalDate? {
        val dateStr = _currentDailyJournalDate.value
        if (!dateStr.isNullOrBlank()) {
            val parsed = runCatching { LocalDate.parse(dateStr) }.getOrNull()
            if (parsed != null) return parsed
        }
        val note = _currentNote.value ?: return null
        val fromTitle = com.example.ui.notes.extractNoteJournalDate(note)
        if (fromTitle != null) return fromTitle
        return runCatching {
            java.time.Instant.ofEpochMilli(note.createdAt).atZone(ZoneId.systemDefault()).toLocalDate()
        }.getOrNull()
    }

    fun getNextJournalNote(): Pair<LocalDate, Note>? {
        val currentDate = getCurrentJournalDate() ?: return null
        val entries = getJournalNotesSortedChronologically()
        return entries.firstOrNull { it.first > currentDate }
    }

    fun getPreviousJournalNote(): Pair<LocalDate, Note>? {
        val currentDate = getCurrentJournalDate() ?: return null
        val entries = getJournalNotesSortedChronologically()
        return entries.lastOrNull { it.first < currentDate }
    }

    fun hasNextJournalEntry(): Boolean = getNextJournalNote() != null

    fun hasPreviousJournalEntry(): Boolean = getPreviousJournalNote() != null

    fun navigateToNextJournalEntry(): Boolean {
        val next = getNextJournalNote() ?: return false
        val (nextDate, nextNote) = next
        flushAutoSave()
        loadNote(nextNote, preserveReadingMode = true)
        _isReadingMode.value = true
        _noteNavigationContext.value = NoteNavigationContext.DAILY_JOURNAL
        _currentDailyJournalDate.value = nextDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
        return true
    }

    fun navigateToPreviousJournalEntry(): Boolean {
        val prev = getPreviousJournalNote() ?: return false
        val (prevDate, prevNote) = prev
        flushAutoSave()
        loadNote(prevNote, preserveReadingMode = true)
        _isReadingMode.value = true
        _noteNavigationContext.value = NoteNavigationContext.DAILY_JOURNAL
        _currentDailyJournalDate.value = prevDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
        return true
    }

    suspend fun findDailyJournalNoteForDate(date: LocalDate): Note? {
        val dateStr = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val fromDb = noteRepository.getDailyJournalNote(dateStr)
        if (fromDb != null) return fromDb

        // Fallback: check in-memory allNotes by date or title match
        return allNotes.value.firstOrNull {
            !it.isDeleted &&
                (com.example.ui.notes.isDailyJournalNote(it) || it.folder.trim().equals("Daily Journal", ignoreCase = true) || it.folder.trim().equals("Daily Journals", ignoreCase = true)) &&
                (it.title.trim() == dateStr || it.title.trim().startsWith(dateStr) || com.example.ui.notes.extractNoteJournalDate(it) == date)
        }
    }

    suspend fun getOrCreateDailyJournalNote(date: LocalDate): Note {
        val existing = findDailyJournalNoteForDate(date)
        if (existing != null) return existing

        val dateStr = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val newNote = Note(
            title = dateStr,
            content = "",
            folder = "Daily Journal",
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
        val id = noteRepository.insert(newNote)
        return newNote.copy(id = id)
    }

    fun handleDailyJournalDateTap(date: LocalDate) {
        val dateStr = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        flushAutoSave()
        _noteNavigationContext.value = NoteNavigationContext.DAILY_JOURNAL
        _currentDailyJournalDate.value = dateStr

        viewModelScope.launch(Dispatchers.IO) {
            val existing = findDailyJournalNoteForDate(date)
            if (existing != null) {
                withContext(Dispatchers.Main) {
                    openDailyJournalNote(existing, dateStr, startInEditMode = false)
                }
            } else {
                val created = getOrCreateDailyJournalNote(date)
                withContext(Dispatchers.Main) {
                    openDailyJournalNote(created, dateStr, startInEditMode = true)
                }
            }
        }
    }

    fun handleDailyJournalTodayFabClick() {
        val today = LocalDate.now()
        val dateStr = today.format(DateTimeFormatter.ISO_LOCAL_DATE)
        flushAutoSave()
        _noteNavigationContext.value = NoteNavigationContext.DAILY_JOURNAL
        _currentDailyJournalDate.value = dateStr

        viewModelScope.launch(Dispatchers.IO) {
            val existing = findDailyJournalNoteForDate(today)
            if (existing != null) {
                withContext(Dispatchers.Main) {
                    openDailyJournalNote(existing, dateStr, startInEditMode = true)
                }
            } else {
                val created = getOrCreateDailyJournalNote(today)
                withContext(Dispatchers.Main) {
                    openDailyJournalNote(created, dateStr, startInEditMode = true)
                }
            }
        }
    }

    fun createNewDailyJournalNote(date: LocalDate, startInEditMode: Boolean = true) {
        val dateStr = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        flushAutoSave()
        _noteNavigationContext.value = NoteNavigationContext.DAILY_JOURNAL
        _currentDailyJournalDate.value = dateStr

        viewModelScope.launch(Dispatchers.IO) {
            val noteToOpen = getOrCreateDailyJournalNote(date)
            withContext(Dispatchers.Main) {
                openDailyJournalNote(noteToOpen, dateStr, startInEditMode = startInEditMode)
            }
        }
    }

    fun updateMarkdownSettings(transform: (com.example.markdown.MarkdownSettings) -> com.example.markdown.MarkdownSettings) {
        viewModelScope.launch { markdownSettingsRepository.updateSettings(transform) }
    }

    fun resetMarkdownSettingsToDefault() {
        viewModelScope.launch { markdownSettingsRepository.resetToDefaults() }
    }

    fun completeOnboarding() {
        viewModelScope.launch {
            preferencesManager.setOnboardingCompleted(true)
        }
    }

    // Settings proxies
    fun setDictationModePref(mode: String) = viewModelScope.launch { preferencesManager.setDictationMode(mode) }
    fun setTimedMinutesPref(min: Int) = viewModelScope.launch { preferencesManager.setTimedMinutes(min) }
    fun setPauseToleranceSecPref(sec: Int) = viewModelScope.launch { preferencesManager.setPauseToleranceSeconds(sec) }
    fun setIdleAutoStopMinPref(min: Int) = viewModelScope.launch { preferencesManager.setIdleAutoStopMinutes(min) }
    fun setMuteBeepMethodPref(method: String) = viewModelScope.launch { preferencesManager.setMuteBeepMethod(method) }
    fun setInsertionModePref(mode: String) = viewModelScope.launch { preferencesManager.setInsertionMode(mode) }
    fun setOfflinePreferredPref(offline: Boolean) = viewModelScope.launch { preferencesManager.setOfflinePreferred(offline) }
    fun setKeepScreenOnPref(keep: Boolean) = viewModelScope.launch { preferencesManager.setKeepScreenOn(keep) }
    fun setAppThemePref(theme: String) = viewModelScope.launch { preferencesManager.setAppTheme(theme) }
    fun setPipelineSpacingPref(enabled: Boolean) = viewModelScope.launch { preferencesManager.setPipelineSpacing(enabled) }
    fun setPipelineAutoCapPref(enabled: Boolean) = viewModelScope.launch { preferencesManager.setPipelineAutoCap(enabled) }
    fun setPipelineCommandsPref(enabled: Boolean) = viewModelScope.launch { preferencesManager.setPipelineCommands(enabled) }
    fun setShowWordCountPref(show: Boolean) = viewModelScope.launch { preferencesManager.setShowWordCount(show) }
    fun setDefaultLanguagePref(lang: String) = viewModelScope.launch { preferencesManager.setDefaultLanguage(lang) }

    // Appearance & Custom Theme
    fun setCustomThemeColors(primary: Int, bg: Int, surface: Int, text: Int, secondary: Int) {
        viewModelScope.launch {
            preferencesManager.setCustomThemeColors(
                primary = primary,
                bg = bg,
                surface = surface,
                text = text,
                secondary = secondary,
                updateAppThemeToCustom = true
            )
        }
    }

    // Typography
    fun setCustomFont(name: String, path: String?) {
        viewModelScope.launch { preferencesManager.setCustomFont(name, path) }
    }
    fun setLetterSpacing(spacing: Float) = viewModelScope.launch { preferencesManager.setEditorLetterSpacing(spacing) }
    fun setParagraphSpacing(spacing: Int) = viewModelScope.launch { preferencesManager.setEditorParagraphSpacing(spacing) }
    fun setTextAlignment(align: String) = viewModelScope.launch { preferencesManager.setEditorTextAlignment(align) }
    fun setMarginDp(margin: Int) = viewModelScope.launch { preferencesManager.setEditorMarginDp(margin) }
    fun setMaxWidthDp(width: Int) = viewModelScope.launch { preferencesManager.setEditorMaxWidthDp(width) }

    // Toolbar Order & Visibility
    fun setToolbarItemOrder(order: String) = viewModelScope.launch { preferencesManager.setToolbarItemOrder(order) }
    fun setToolbarHiddenItems(hidden: Set<String>) = viewModelScope.launch { preferencesManager.setToolbarHiddenItems(hidden) }

    fun moveToolbarItem(fromIndex: Int, toIndex: Int) {
        val currentOrder = toolbarItemOrder.value.split(",").map { it.trim() }.toMutableList()
        if (fromIndex in currentOrder.indices && toIndex in currentOrder.indices) {
            val item = currentOrder.removeAt(fromIndex)
            currentOrder.add(toIndex, item)
            setToolbarItemOrder(currentOrder.joinToString(","))
        }
    }

    fun toggleToolbarItemVisibility(item: String) {
        val currentHidden = toolbarHiddenItems.value.toMutableSet()
        if (currentHidden.contains(item)) {
            currentHidden.remove(item)
        } else {
            currentHidden.add(item)
        }
        setToolbarHiddenItems(currentHidden)
    }

    fun resetToolbarOrder() {
        setToolbarItemOrder("DICTATION_STATUS,METRICS,KEYBOARD_MODE,TEXT_SIZE,TEXT_STYLE,AUDIO_SOURCE")
        setToolbarHiddenItems(emptySet())
    }

    // Mic Button & Cluster Settings
    fun setMicButtonSize(size: String) = viewModelScope.launch { preferencesManager.setMicButtonSize(size) }
    fun setMicButtonShape(shape: String) = viewModelScope.launch { preferencesManager.setMicButtonShape(shape) }
    fun setMicButtonColor(color: String) = viewModelScope.launch { preferencesManager.setMicButtonColor(color) }
    fun setMicButtonPosition(pos: String) = viewModelScope.launch { preferencesManager.setMicButtonPosition(pos) }
    fun setMicButtonOffsetY(offset: Int) = viewModelScope.launch { preferencesManager.setMicButtonOffsetY(offset) }

    // Visual Polish, Animation & Haptics
    fun setStatusChipStyle(style: String) = viewModelScope.launch { preferencesManager.setStatusChipStyle(style) }
    fun setUiDensity(density: String) = viewModelScope.launch { preferencesManager.setUiDensity(density) }
    fun setCornerRadiusDp(radius: Int) = viewModelScope.launch { preferencesManager.setCornerRadiusDp(radius) }
    fun setDictationAnimationStyle(style: String) = viewModelScope.launch { preferencesManager.setDictationAnimationStyle(style) }
    fun setHapticsLevel(level: String) = viewModelScope.launch { preferencesManager.setHapticsLevel(level) }

    // Floating Controls Layout ("Side Rail") Methods
    fun setFloatingUseSideRail(enabled: Boolean) = viewModelScope.launch { preferencesManager.setFloatingUseSideRail(enabled) }
    fun setRailSide(side: String) = viewModelScope.launch { preferencesManager.setRailSide(side) }
    fun setRailScale(scale: Float) = viewModelScope.launch { preferencesManager.setRailScale(scale) }
    fun setRailBottomOffsetDp(offset: Int) = viewModelScope.launch { preferencesManager.setRailBottomOffsetDp(offset) }
    fun setRailSpacingDp(spacing: Int) = viewModelScope.launch { preferencesManager.setRailSpacingDp(spacing) }
    fun setRailKeepTextClear(keepClear: Boolean) = viewModelScope.launch { preferencesManager.setRailKeepTextClear(keepClear) }
    fun moveRailButtonItem(fromIndex: Int, toIndex: Int) {
        val currentOrder = floatingLayoutSettings.value.railButtonOrder.toMutableList()
        if (fromIndex in currentOrder.indices && toIndex in currentOrder.indices) {
            val item = currentOrder.removeAt(fromIndex)
            currentOrder.add(toIndex, item)
            viewModelScope.launch { preferencesManager.setRailButtonOrder(currentOrder) }
        }
    }
    fun resetRailButtonOrder() = viewModelScope.launch {
        preferencesManager.setRailButtonOrder(com.example.data.model.FloatingLayoutSettings.DEFAULT_RAIL_BUTTON_ORDER)
    }
    fun setToggleScale(scale: Float) = viewModelScope.launch { preferencesManager.setToggleScale(scale) }
    fun setToggleBottomOffsetDp(offset: Int) = viewModelScope.launch { preferencesManager.setToggleBottomOffsetDp(offset) }
    fun setToggleGapDp(gap: Int) = viewModelScope.launch { preferencesManager.setToggleGapDp(gap) }
    fun setFormatBarScale(scale: Float) = viewModelScope.launch { preferencesManager.setFormatBarScale(scale) }
    fun setFormatBarBottomOffsetDp(offset: Int) = viewModelScope.launch { preferencesManager.setFormatBarBottomOffsetDp(offset) }
    fun setFormatBarWidthPercent(percent: Int) = viewModelScope.launch { preferencesManager.setFormatBarWidthPercent(percent) }
    fun setFormatBarAlignment(align: String) = viewModelScope.launch { preferencesManager.setFormatBarAlignment(align) }
    fun setFormatBarVisibleDuringDictation(visible: Boolean) = viewModelScope.launch {
        preferencesManager.setFormatBarVisibleDuringDictation(visible)
    }
    fun setFormatBarVisibleWithoutCursor(visible: Boolean) = viewModelScope.launch {
        preferencesManager.setFormatBarVisibleWithoutCursor(visible)
    }
    fun setWaveformScale(scale: Float) = viewModelScope.launch { preferencesManager.setWaveformScale(scale) }
    fun setWaveformShow(show: Boolean) = viewModelScope.launch { preferencesManager.setWaveformShow(show) }
    fun setReadingNavBottomOffsetDp(offset: Int) = viewModelScope.launch { preferencesManager.setReadingNavBottomOffsetDp(offset) }
    fun setReadingNavButtonSizeDp(sizeDp: Int) = viewModelScope.launch { preferencesManager.setReadingNavButtonSizeDp(sizeDp) }
    fun resetFloatingLayoutToDefaults() = viewModelScope.launch { preferencesManager.resetFloatingLayoutToDefaults() }

    // Notes Manager Settings Flows & Methods
    val newNoteLocationMode: StateFlow<String> = preferencesManager.newNoteLocationMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "LAST_WORKED_ON")
    val fixedNewNoteFolder: StateFlow<String> = preferencesManager.fixedNewNoteFolder
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "General")
    val askBeforeCreating: StateFlow<Boolean> = preferencesManager.askBeforeCreating
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val askChooseTemplateToggle: StateFlow<Boolean> = preferencesManager.askChooseTemplateToggle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val askStartRecordingToggle: StateFlow<Boolean> = preferencesManager.askStartRecordingToggle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val newNoteNamingRule: StateFlow<String> = preferencesManager.newNoteNamingRule
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "UNTITLED")
    val afterCreatingNote: StateFlow<String> = preferencesManager.afterCreatingNote
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "OPEN_EDITOR")
    val lastActiveFolder: StateFlow<String> = preferencesManager.lastActiveFolder
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "General")

    fun setNewNoteLocationMode(mode: String) = viewModelScope.launch { preferencesManager.setNewNoteLocationMode(mode) }
    fun setFixedNewNoteFolder(folder: String) = viewModelScope.launch { preferencesManager.setFixedNewNoteFolder(folder) }
    fun setAskBeforeCreating(ask: Boolean) = viewModelScope.launch { preferencesManager.setAskBeforeCreating(ask) }
    fun setAskChooseTemplateToggle(toggle: Boolean) = viewModelScope.launch { preferencesManager.setAskChooseTemplateToggle(toggle) }
    fun setAskStartRecordingToggle(toggle: Boolean) = viewModelScope.launch { preferencesManager.setAskStartRecordingToggle(toggle) }
    fun setNewNoteNamingRule(rule: String) = viewModelScope.launch { preferencesManager.setNewNoteNamingRule(rule) }
    fun setAfterCreatingNote(action: String) = viewModelScope.launch { preferencesManager.setAfterCreatingNote(action) }


    fun setNoteMetricsOrder(order: String) = viewModelScope.launch { preferencesManager.setNoteMetricsOrder(order) }
    fun setNoteMetricsHiddenItems(hidden: Set<String>) = viewModelScope.launch { preferencesManager.setNoteMetricsHiddenItems(hidden) }

    fun moveNoteMetricItem(fromIndex: Int, toIndex: Int) {
        val currentOrder = com.example.ui.notes.NoteMetricsConfig.parseOrder(noteMetricsOrder.value).toMutableList()
        if (fromIndex in currentOrder.indices && toIndex in currentOrder.indices) {
            val item = currentOrder.removeAt(fromIndex)
            currentOrder.add(toIndex, item)
            setNoteMetricsOrder(currentOrder.joinToString(","))
        }
    }

    fun toggleNoteMetricVisibility(itemKey: String) {
        val currentHidden = noteMetricsHiddenItems.value.toMutableSet()
        if (currentHidden.contains(itemKey)) {
            currentHidden.remove(itemKey)
        } else {
            currentHidden.add(itemKey)
        }
        setNoteMetricsHiddenItems(currentHidden)
    }

    fun resetNoteMetricsOrder() {
        setNoteMetricsOrder(com.example.ui.notes.NoteMetricsConfig.DEFAULT_ORDER_STRING)
        setNoteMetricsHiddenItems(emptySet())
    }

    // Backup & Restore Operations
    fun exportBackup(uri: Uri, onResult: (Result<BackupSummary>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            try {
                val outputStream = app.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Unable to open output destination.")
                val summary = BackupManager.exportBackup(
                    context = app,
                    noteRepository = noteRepository,
                    stampRepository = stampRepository,
                    spokenCommandRepository = spokenCommandRepository,
                    preferencesManager = preferencesManager,
                    outputStream = outputStream
                )
                withContext(Dispatchers.Main) {
                    onResult(Result.success(summary))
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onResult(Result.failure(e))
                }
            }
        }
    }

    fun validateBackup(uri: Uri, onResult: (Result<ParsedBackupData>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            try {
                val inputStream = app.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Unable to open backup file.")
                val parsed = inputStream.use {
                    BackupManager.validateAndParseBackup(it)
                }
                withContext(Dispatchers.Main) {
                    onResult(Result.success(parsed))
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onResult(Result.failure(e))
                }
            }
        }
    }

    fun restoreBackup(backupData: ParsedBackupData, onResult: (Result<BackupSummary>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            try {
                val summary = BackupManager.restoreBackup(
                    context = app,
                    noteRepository = noteRepository,
                    stampRepository = stampRepository,
                    spokenCommandRepository = spokenCommandRepository,
                    preferencesManager = preferencesManager,
                    backupData = backupData
                )
                reloadAfterImport()
                withContext(Dispatchers.Main) {
                    onResult(Result.success(summary))
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onResult(Result.failure(e))
                }
            }
        }
    }

    // Auto Backup Settings Methods
    fun setAutoBackupEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.setAutoBackupEnabled(enabled)
            rescheduleAutoBackup()
        }
    }

    fun setAutoBackupSchedule(schedule: String) {
        viewModelScope.launch {
            preferencesManager.setAutoBackupSchedule(schedule)
            rescheduleAutoBackup()
        }
    }

    fun setAutoBackupCustomInterval(value: Int, unit: String) {
        viewModelScope.launch {
            preferencesManager.setAutoBackupCustomValue(value)
            preferencesManager.setAutoBackupCustomUnit(unit)
            rescheduleAutoBackup()
        }
    }

    fun setAutoBackupOnAppOpen(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.setAutoBackupOnAppOpen(enabled)
        }
    }

    fun setAutoBackupKeepCount(count: Int) {
        viewModelScope.launch {
            preferencesManager.setAutoBackupKeepCount(count)
        }
    }

    fun setAutoBackupLocationUri(uri: String) {
        viewModelScope.launch {
            preferencesManager.setAutoBackupLocationUri(uri)
        }
    }

    fun setAutoBackupOnlyCharging(charging: Boolean) {
        viewModelScope.launch {
            preferencesManager.setAutoBackupOnlyCharging(charging)
            rescheduleAutoBackup()
        }
    }

    fun setAutoBackupSkipLowStorage(skip: Boolean) {
        viewModelScope.launch {
            preferencesManager.setAutoBackupSkipLowStorage(skip)
            rescheduleAutoBackup()
        }
    }

    private suspend fun rescheduleAutoBackup() {
        val enabled = preferencesManager.autoBackupEnabled.first()
        val schedule = preferencesManager.autoBackupSchedule.first()
        val customVal = preferencesManager.autoBackupCustomValue.first()
        val customUnit = preferencesManager.autoBackupCustomUnit.first()
        val charging = preferencesManager.autoBackupOnlyCharging.first()
        val lowStorage = preferencesManager.autoBackupSkipLowStorage.first()

        AutoBackupManager.scheduleAutoBackup(
            context = getApplication(),
            enabled = enabled,
            schedule = schedule,
            customValue = customVal,
            customUnit = customUnit,
            onlyCharging = charging,
            skipLowStorage = lowStorage
        )
    }

    fun triggerManualAutoBackup(onResult: (Result<AutoBackupExecutionResult>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = AutoBackupManager.performBackup(getApplication(), force = true)
            withContext(Dispatchers.Main) {
                onResult(result)
            }
        }
    }

    fun restoreAutoBackupFile(backup: BackupFileInfo, onResult: (Result<BackupSummary>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = AutoBackupManager.restoreAutoBackup(getApplication(), backup)
            if (result.isSuccess) {
                reloadAfterImport()
            }
            withContext(Dispatchers.Main) {
                onResult(result)
            }
        }
    }

    suspend fun reloadAfterImport() {
        val latest = noteRepository.getLatestActiveNote() ?: noteRepository.getLatestNote()
        withContext(Dispatchers.Main) {
            if (latest != null) {
                loadNote(latest)
            } else {
                val today = LocalDate.now()
                val journal = getOrCreateDailyJournalNote(today)
                openDailyJournalNote(journal, today.format(DateTimeFormatter.ISO_LOCAL_DATE), startInEditMode = false)
            }
        }

        val layoutJson = preferencesManager.keyboardLayoutJson.first()
        withContext(Dispatchers.Main) {
            if (!layoutJson.isNullOrBlank()) {
                try {
                    _keyboardLayout.value = KeyboardLayouts.deserializeFromJson(layoutJson)
                } catch (_: Exception) {
                    _keyboardLayout.value = KeyboardLayouts.getDefault3x10Layout()
                }
            } else {
                _keyboardLayout.value = KeyboardLayouts.getDefault3x10Layout()
            }
        }

        val layout2Json = preferencesManager.keyboardLayout2Json.first()
        val activeIndex = preferencesManager.activeKeyboardIndex.first()
        withContext(Dispatchers.Main) {
            _activeKeyboardIndex.value = activeIndex.coerceIn(0, 1)
            if (!layout2Json.isNullOrBlank()) {
                try {
                    _keyboardLayout2.value = KeyboardLayouts.deserializeFromJson(layout2Json)
                } catch (_: Exception) {
                    _keyboardLayout2.value = KeyboardLayouts.getDefault3x10Layout2()
                }
            } else {
                _keyboardLayout2.value = KeyboardLayouts.getDefault3x10Layout2()
            }
        }

        val remindersJson = preferencesManager.scheduledRemindersJson.first()
        val reminders = com.example.data.model.ScheduledReminder.listFromJson(remindersJson)
        com.example.notification.ReminderScheduler.rescheduleAll(getApplication(), reminders)
    }

    // =========================================================================
    // Standalone Batch Voice-Journaling Actions
    // =========================================================================

    fun toggleVoiceJournalRecording() {
        when (voiceJournalState.value) {
            is com.example.engine.voicejournal.VoiceJournalState.Idle,
            is com.example.engine.voicejournal.VoiceJournalState.Error,
            is com.example.engine.voicejournal.VoiceJournalState.QueuedOffline -> {
                if (dictationState.value !is DictationState.Idle) {
                    android.widget.Toast.makeText(
                        getApplication(),
                        "Stop live dictation first",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    return
                }
                val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
                    getApplication(),
                    android.Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (!hasMic) {
                    showFinishSetupDialog.value = true
                    return
                }
                _isReadingMode.value = false
                val targetId = _currentNote.value?.id ?: -1L
                val cursorOffset = _textFieldValue.value.selection.min.coerceAtLeast(0)
                vjApp.voiceJournalCoordinator.startRecording(
                    targetNoteId = targetId,
                    cursorOffset = cursorOffset,
                    isLiveDictationActive = dictationState.value !is DictationState.Idle
                )
            }
            is com.example.engine.voicejournal.VoiceJournalState.Recording,
            is com.example.engine.voicejournal.VoiceJournalState.Paused -> {
                vjApp.voiceJournalCoordinator.stopAndTranscribe()
            }
            is com.example.engine.voicejournal.VoiceJournalState.Trimming,
            is com.example.engine.voicejournal.VoiceJournalState.Transcribing -> {
                // Already processing; user uses explicit Cancel in status banner
            }
        }
    }

    fun pauseVoiceJournalRecording() {
        vjApp.voiceJournalCoordinator.pauseRecording()
    }

    fun resumeVoiceJournalRecording() {
        vjApp.voiceJournalCoordinator.resumeRecording()
    }

    fun finishVoiceJournalAndTranscribe() {
        vjApp.voiceJournalCoordinator.stopAndTranscribe()
    }

    fun cancelVoiceJournal() {
        vjApp.voiceJournalCoordinator.cancelActive()
    }

    fun dismissVoiceJournalBanner() {
        vjApp.voiceJournalCoordinator.dismissNonActiveState()
    }

    fun retryVoiceJournalCachedAudio(cachedAudioPath: String) {
        val targetId = _currentNote.value?.id ?: -1L
        val cursorOffset = _textFieldValue.value.selection.min.coerceAtLeast(0)
        vjApp.voiceJournalCoordinator.retryCachedAudio(cachedAudioPath, targetId, cursorOffset)
    }

    fun selectVoiceJournalEngine(engineType: com.example.engine.voicejournal.VoiceJournalEngineType) {
        vjApp.voiceJournalEngineRegistry.selectEngine(engineType, persist = true)
    }

    fun cycleReadyVoiceJournalEngine() {
        val readiness = voiceJournalReadinessMap.value
        val readyTypes = com.example.engine.voicejournal.VoiceJournalEngineType.entries.filter { type ->
            val st = readiness[type]
            st is com.example.engine.voicejournal.EngineReadinessStatus.Ready ||
                st is com.example.engine.voicejournal.EngineReadinessStatus.LowMemoryWarning
        }
        if (readyTypes.isEmpty()) {
            android.widget.Toast.makeText(
                getApplication(),
                "No ready Voice Journal engine. Open picker to configure.",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            showVoiceModelPicker.value = true
            return
        }
        val current = voiceJournalSelectedEngine.value
        val idx = readyTypes.indexOf(current)
        val next = readyTypes[(idx + 1) % readyTypes.size]
        selectVoiceJournalEngine(next)
        android.widget.Toast.makeText(
            getApplication(),
            "Switched to ${next.displayName}",
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    private suspend fun insertBatchVoiceJournalText(
        event: com.example.engine.voicejournal.VoiceJournalTranscriptEvent
    ) {
        val rawFormatted = event.formattedText.trim()
        if (rawFormatted.isEmpty()) {
            vjApp.voiceJournalCoordinator.confirmTranscriptSaved(event.sessionId, event.deleteAudioAfterSave)
            return
        }

        val currentNoteSnapshot = _currentNote.value
        val isSameNoteOpen = currentNoteSnapshot != null &&
            (event.targetNoteId <= 0L || currentNoteSnapshot.id == event.targetNoteId)

        if (isSameNoteOpen && currentNoteSnapshot != null) {
            withContext(Dispatchers.Main) {
                val curTfv = _textFieldValue.value
                val text = curTfv.text
                val insertPos = if (insertionModePref.value == "APPEND_END") {
                    text.length
                } else {
                    event.savedCursorOffset.coerceIn(0, text.length)
                }
                val before = text.substring(0, insertPos)
                val after = text.substring(insertPos)
                val leadingSep = when {
                    before.isEmpty() -> ""
                    before.endsWith("\n") || before.endsWith(" ") -> ""
                    else -> if (insertionModePref.value == "APPEND_END") "\n\n" else " "
                }
                val trailingSep = if (after.isNotEmpty() && !after.startsWith(" ") && !after.startsWith("\n")) " " else ""
                val newText = before + leadingSep + rawFormatted + trailingSep + after
                val newCursor = before.length + leadingSep.length + rawFormatted.length
                updateTextFieldValue(TextFieldValue(newText, TextRange(newCursor)), isUserTyping = true)

                val wordCount = newText.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
                val updated = currentNoteSnapshot.copy(
                    content = newText,
                    wordCount = wordCount,
                    charCount = newText.length,
                    statsStale = false,
                    updatedAt = System.currentTimeMillis()
                )
                viewModelScope.launch(Dispatchers.IO + NonCancellable) {
                    noteRepository.update(updated)
                    withContext(Dispatchers.Main) {
                        if (_currentNote.value?.id == updated.id) {
                            _currentNote.value = updated
                        }
                    }
                    vjApp.voiceJournalCoordinator.confirmTranscriptSaved(
                        event.sessionId,
                        event.deleteAudioAfterSave
                    )
                }
            }
        } else {
            // Note was switched while transcribing -> append safely to target note in DB
            withContext(Dispatchers.IO + NonCancellable) {
                val target = if (event.targetNoteId > 0L) {
                    noteRepository.getNoteOnce(event.targetNoteId)
                } else {
                    null
                } ?: noteRepository.getLatestActiveNote()
                if (target != null) {
                    val sep = when {
                        target.content.isEmpty() || target.content.endsWith("\n") -> ""
                        else -> "\n\n"
                    }
                    val newContent = target.content + sep + rawFormatted
                    val wordCount = newContent.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
                    val updated = target.copy(
                        content = newContent,
                        wordCount = wordCount,
                        charCount = newContent.length,
                        statsStale = false,
                        updatedAt = System.currentTimeMillis()
                    )
                    noteRepository.update(updated)
                    vjApp.voiceJournalCoordinator.notifyBackgroundNoteUpdated(updated)
                }
                vjApp.voiceJournalCoordinator.confirmTranscriptSaved(
                    event.sessionId,
                    event.deleteAudioAfterSave
                )
            }
        }
    }

    fun saveGeminiApiKey(apiKey: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                vjApp.secureKeyStore.saveGeminiApiKey(apiKey)
            }.onSuccess {
                _hasGeminiApiKey.value = vjApp.secureKeyStore.hasGeminiApiKey()
                vjApp.voiceJournalEngineRegistry.refreshReadiness(
                    com.example.engine.voicejournal.VoiceJournalEngineType.GEMINI_API
                )
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        getApplication(),
                        err.message ?: "Failed to save API key securely.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    fun clearGeminiApiKey() {
        viewModelScope.launch(Dispatchers.IO) {
            vjApp.secureKeyStore.clearGeminiApiKey()
            _hasGeminiApiKey.value = false
            vjApp.voiceJournalEngineRegistry.refreshReadiness(
                com.example.engine.voicejournal.VoiceJournalEngineType.GEMINI_API
            )
        }
    }

    fun setVjGeminiModel(modelId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            preferencesManager.setVjGeminiModel(modelId.trim())
        }
    }

    fun testGeminiConnection(overrideModelId: String, callback: (Result<String>) -> Unit) {
        viewModelScope.launch {
            val result = vjApp.geminiTranscriptionEngine.testConnection(overrideModelId)
            callback(result)
        }
    }

    fun setVjSilenceTrimEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjSilenceTrimEnabled(enabled) }
    }

    fun setVjMinSilenceMs(ms: Int) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjMinSilenceMs(ms) }
    }

    fun setVjKeepPaddingMs(ms: Int) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjKeepPaddingMs(ms) }
    }

    fun setVjRmsThreshold(threshold: Float) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjRmsThreshold(threshold) }
    }

    fun setVjDeleteAudioAfterSuccess(delete: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjDeleteAudioAfterSuccess(delete) }
    }

    fun setVjAutoRetryOffline(autoRetry: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjAutoRetryOffline(autoRetry) }
    }

    fun setVjTinyAsrBeamSize(beamSize: Int) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjTinyAsrBeamSize(beamSize) }
    }

    fun setVjTinyAsrPunctuation(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjTinyAsrPunctuation(enabled) }
    }

    fun setVjTinyAsrAutoParagraph(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjTinyAsrAutoParagraph(enabled) }
    }

    fun setVjTinyAsrUseInternalVad(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjTinyAsrUseInternalVad(enabled) }
    }

    fun setVjTinyAsrThreads(threads: Int) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setVjTinyAsrThreads(threads) }
    }

    fun downloadTinyAsrComponent(
        component: com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent
    ) {
        tinyAsrDownloadJobs[component]?.cancel()
        val job = viewModelScope.launch(Dispatchers.IO) {
            val result = vjApp.tinyAsrModelDownloader.downloadComponent(component)
            refreshVoiceModels()
            withContext(Dispatchers.Main) {
                when (result) {
                    is com.example.engine.voicejournal.tinyasr.DownloadResult.Success -> {
                        android.widget.Toast.makeText(
                            getApplication(),
                            "${component.installedFileName} downloaded.",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    is com.example.engine.voicejournal.tinyasr.DownloadResult.Failed -> {
                        android.widget.Toast.makeText(
                            getApplication(),
                            result.userMessage,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                    is com.example.engine.voicejournal.tinyasr.DownloadResult.Cancelled -> Unit
                }
            }
        }
        tinyAsrDownloadJobs[component] = job
    }

    fun cancelTinyAsrDownload(
        component: com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent
    ) {
        tinyAsrDownloadJobs.remove(component)?.cancel()
        vjApp.tinyAsrModelDownloader.cancelDownload(component)
    }

    fun importTinyAsrComponent(
        component: com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent,
        uri: Uri
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val tinyType = com.example.engine.voicejournal.VoiceJournalEngineType.TINY_ASR_BN
            _modelImportProgress.value = _modelImportProgress.value + (tinyType to (0.05f to "Importing ${component.installedFileName}…"))
            val result = vjApp.modelAssetManager.importTinyAsrComponentFromUri(
                component = component,
                uri = uri,
                onProgress = { progress, message ->
                    _modelImportProgress.value = _modelImportProgress.value + (tinyType to (progress to message))
                }
            )
            _modelImportProgress.value = _modelImportProgress.value - tinyType
            result.onSuccess {
                vjApp.tinyAsrModelDownloader.resetErrorState(component)
                refreshVoiceModels()
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        getApplication(),
                        "${component.installedFileName} imported.",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        getApplication(),
                        "Import failed: ${err.message}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    fun deleteTinyAsrComponent(
        component: com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            vjApp.modelAssetManager.deleteTinyAsrComponent(component)
            vjApp.tinyAsrModelDownloader.resetErrorState(component)
            refreshVoiceModels()
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(
                    getApplication(),
                    "${component.installedFileName} deleted.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun deleteAllTinyAsrModels() {
        viewModelScope.launch(Dispatchers.IO) {
            vjApp.modelAssetManager.deleteAllTinyAsrModels()
            com.example.engine.voicejournal.tinyasr.TinyAsrAssetComponent.entries.forEach {
                vjApp.tinyAsrModelDownloader.resetErrorState(it)
            }
            refreshVoiceModels()
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(
                    getApplication(),
                    "TinyASR BN files deleted.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun refreshVoiceModels() {
        viewModelScope.launch(Dispatchers.IO) {
            _hasGeminiApiKey.value = vjApp.secureKeyStore.hasGeminiApiKey()
            _sherpaModelInfo.value = vjApp.modelAssetManager.inspectModel(
                com.example.engine.voicejournal.VoiceJournalEngineType.SHERPA_ZIPFORMER_BN
            )
            _tinyAsrAssetStatus.value = vjApp.modelAssetManager.getTinyAsrAssetStatus()
            vjApp.voiceJournalEngineRegistry.refreshReadiness()
            vjApp.pendingTranscriptionQueue.ensureLoaded()
        }
    }

    fun importVoiceModelZip(engineType: com.example.engine.voicejournal.VoiceJournalEngineType, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _modelImportProgress.value = _modelImportProgress.value + (engineType to (0f to "Preparing ZIP import…"))
            val result = vjApp.modelAssetManager.importFromZipUri(
                engineType = engineType,
                zipUri = uri,
                onProgress = { progress, message ->
                    _modelImportProgress.value = _modelImportProgress.value + (engineType to (progress to message))
                }
            )
            _modelImportProgress.value = _modelImportProgress.value - engineType
            result.onSuccess {
                refreshVoiceModels()
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        getApplication(),
                        "${engineType.displayName} model imported.",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        getApplication(),
                        "Import failed: ${err.message}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    fun importVoiceModelTree(engineType: com.example.engine.voicejournal.VoiceJournalEngineType, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _modelImportProgress.value = _modelImportProgress.value + (engineType to (0f to "Scanning folder…"))
            val result = vjApp.modelAssetManager.importFromTreeUri(
                engineType = engineType,
                treeUri = uri,
                onProgress = { progress, message ->
                    _modelImportProgress.value = _modelImportProgress.value + (engineType to (progress to message))
                }
            )
            _modelImportProgress.value = _modelImportProgress.value - engineType
            result.onSuccess {
                refreshVoiceModels()
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        getApplication(),
                        "${engineType.displayName} model imported.",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        getApplication(),
                        "Import failed: ${err.message}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    fun deleteVoiceModel(engineType: com.example.engine.voicejournal.VoiceJournalEngineType) {
        viewModelScope.launch(Dispatchers.IO) {
            vjApp.modelAssetManager.deleteModel(engineType)
            refreshVoiceModels()
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(
                    getApplication(),
                    "${engineType.displayName} model deleted.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun retryAllPendingVoiceJournalJobs() {
        viewModelScope.launch(Dispatchers.IO) {
            vjApp.pendingTranscriptionQueue.retryAllNow(getApplication())
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(
                    getApplication(),
                    "Retry scheduled for queued voice journals.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun clearFailedVoiceJournalJobs() {
        viewModelScope.launch(Dispatchers.IO) {
            val removed = vjApp.pendingTranscriptionQueue.clearFailed()
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(
                    getApplication(),
                    if (removed == 1) "Removed 1 failed job." else "Removed $removed failed jobs.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // --- AI Note Refinement (Gemini) ---

    fun setRefineEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setRefineEnabled(enabled) }
    }

    fun setRefineGeminiModel(modelId: String) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setRefineGeminiModel(modelId) }
    }

    fun setRefineCustomPrompt(prompt: String) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setRefineCustomPrompt(prompt) }
    }

    fun setRefinePreserveMarkdown(preserve: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { preferencesManager.setRefinePreserveMarkdown(preserve) }
    }

    fun resetRefinePromptToDefault() {
        viewModelScope.launch(Dispatchers.IO) {
            preferencesManager.setRefineCustomPrompt(PreferencesManager.DEFAULT_REFINE_PROMPT)
        }
    }

    fun refineCurrentNote() {
        if (_refinementState.value is com.example.engine.voicejournal.gemini.RefinementState.Refining) {
            return
        }

        if (!vjApp.secureKeyStore.hasGeminiApiKey()) {
            _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Error(
                message = "Add Gemini API key in Settings to refine notes.",
                code = com.example.engine.voicejournal.gemini.RefinementErrorCode.MissingApiKey
            )
            _refinementEvents.tryEmit(RefinementUiEvent.MissingApiKey)
            return
        }

        if (dictationState.value !is DictationState.Idle) {
            _refinementEvents.tryEmit(RefinementUiEvent.Blocked("Stop live dictation before refining."))
            return
        }

        val vjState = voiceJournalState.value
        if (vjState is com.example.engine.voicejournal.VoiceJournalState.Recording ||
            vjState is com.example.engine.voicejournal.VoiceJournalState.Paused ||
            vjState is com.example.engine.voicejournal.VoiceJournalState.Trimming ||
            vjState is com.example.engine.voicejournal.VoiceJournalState.Transcribing
        ) {
            _refinementEvents.tryEmit(RefinementUiEvent.Blocked("Finish active voice journal before refining."))
            return
        }

        val noteSnapshot = _currentNote.value ?: return
        val currentTfv = _textFieldValue.value
        if (currentTfv.text.isBlank()) {
            _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Error(
                message = "Note is empty.",
                code = com.example.engine.voicejournal.gemini.RefinementErrorCode.EmptyNote
            )
            _refinementEvents.tryEmit(RefinementUiEvent.Blocked("Note is empty. Add text before refining."))
            return
        }

        val preSnapshot = PreRefineSnapshot(
            noteId = noteSnapshot.id,
            originalText = currentTfv.text,
            cursorPosition = currentTfv.selection.end.coerceIn(0, currentTfv.text.length),
            timestamp = System.currentTimeMillis()
        )
        _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Refining()

        refinementJob?.cancel()
        refinementJob = viewModelScope.launch {
            val result = vjApp.noteRefinementEngine.refine(preSnapshot.originalText)
            result.onSuccess { refinement ->
                val activeNote = _currentNote.value
                if (activeNote == null || activeNote.id != preSnapshot.noteId) {
                    _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Idle
                    return@launch
                }

                // Store Undo snapshot immediately before replacing note text
                _lastPreRefineSnapshot.value = preSnapshot
                val refined = refinement.refinedText
                val clampedCursor = preSnapshot.cursorPosition.coerceIn(0, refined.length)
                updateTextFieldValue(
                    TextFieldValue(text = refined, selection = TextRange(clampedCursor)),
                    isUserTyping = true
                )

                val words = refined.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
                val updatedNote = activeNote.copy(
                    content = refined,
                    wordCount = words,
                    charCount = refined.length,
                    statsStale = false,
                    updatedAt = System.currentTimeMillis()
                )
                withContext(Dispatchers.IO + NonCancellable) {
                    noteRepository.update(updatedNote)
                }
                if (_currentNote.value?.id == updatedNote.id) {
                    _currentNote.value = updatedNote
                }

                _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Success(
                    originalCharCount = refinement.originalCharCount,
                    refinedCharCount = refinement.refinedCharCount,
                    modelUsed = refinement.modelUsed
                )
                _refinementEvents.emit(RefinementUiEvent.Refined(refinement.modelUsed))
            }.onFailure { err ->
                val refErr = err as? com.example.engine.voicejournal.gemini.NoteRefinementException
                val code = refErr?.code ?: com.example.engine.voicejournal.gemini.RefinementErrorCode.ServerError
                val message = refErr?.message ?: err.message ?: "Refinement failed."
                if (code == com.example.engine.voicejournal.gemini.RefinementErrorCode.Cancelled ||
                    err is CancellationException
                ) {
                    _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Idle
                    _refinementEvents.tryEmit(RefinementUiEvent.Cancelled)
                } else {
                    _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Error(
                        message = message,
                        code = code
                    )
                    _refinementEvents.tryEmit(RefinementUiEvent.Failed(message))
                }
            }
        }
    }

    fun undoLastRefinement() {
        val snapshot = _lastPreRefineSnapshot.value ?: return
        val activeNote = _currentNote.value ?: return
        if (activeNote.id != snapshot.noteId) {
            _lastPreRefineSnapshot.value = null
            return
        }

        val clampedCursor = snapshot.cursorPosition.coerceIn(0, snapshot.originalText.length)
        updateTextFieldValue(
            TextFieldValue(text = snapshot.originalText, selection = TextRange(clampedCursor)),
            isUserTyping = false
        )

        val words = snapshot.originalText.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
        val restoredNote = activeNote.copy(
            content = snapshot.originalText,
            wordCount = words,
            charCount = snapshot.originalText.length,
            statsStale = false,
            updatedAt = System.currentTimeMillis()
        )
        viewModelScope.launch(Dispatchers.IO + NonCancellable) {
            noteRepository.update(restoredNote)
            withContext(Dispatchers.Main) {
                if (_currentNote.value?.id == restoredNote.id) {
                    _currentNote.value = restoredNote
                }
            }
        }
        _lastPreRefineSnapshot.value = null
        _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Idle
    }

    fun cancelRefinement() {
        vjApp.noteRefinementEngine.cancel()
        refinementJob?.cancel()
        refinementJob = null
        _refinementState.value = com.example.engine.voicejournal.gemini.RefinementState.Idle
    }

    override fun onCleared() {
        super.onCleared()
        vjApp.noteRefinementEngine.cancel()
        flushAutoSave()
    }
}
