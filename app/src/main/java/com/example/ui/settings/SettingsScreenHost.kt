package com.example.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.example.ui.editor.EditorViewModel

@Composable
fun SettingsScreenHost(
    viewModel: EditorViewModel,
    appTheme: String,
    customPrimary: Int,
    customBg: Int,
    customSurface: Int,
    customText: Int,
    customSecondary: Int,
    cornerRadiusDp: Int
) {
    val allStamps by viewModel.allStamps.collectAsState()
    val dictationMode by viewModel.dictationModePref.collectAsState()
    val timedMinutes by viewModel.timedMinutesPref.collectAsState()
    val pauseToleranceSec by viewModel.pauseToleranceSecPref.collectAsState()
    val idleAutoStopMin by viewModel.idleAutoStopMinPref.collectAsState()
    val muteBeepMethod by viewModel.muteBeepMethodPref.collectAsState()
    val insertionMode by viewModel.insertionModePref.collectAsState()
    val offlinePreferred by viewModel.offlinePreferredPref.collectAsState()
    val keepScreenOn by viewModel.keepScreenOnPref.collectAsState()
    val defaultLang by viewModel.defaultLanguage.collectAsState()
    val fontSize by viewModel.editorFontSize.collectAsState()
    val lineSpacing by viewModel.editorLineSpacing.collectAsState()
    val fontFamily by viewModel.editorFontFamily.collectAsState()
    val pipelineSpacing by viewModel.pipelineSpacingPref.collectAsState()
    val pipelineAutoCap by viewModel.pipelineAutoCapPref.collectAsState()
    val pipelineCommands by viewModel.pipelineCommandsPref.collectAsState()
    val showWordCount by viewModel.showWordCountPref.collectAsState()
    val showNoteMetrics by viewModel.showNoteMetricsInList.collectAsState()
    val noteMetricsStyle by viewModel.noteMetricsStyle.collectAsState()
    val noteMetricsOrder by viewModel.noteMetricsOrder.collectAsState()
    val noteMetricsHiddenItems by viewModel.noteMetricsHiddenItems.collectAsState()
    val keyHeightDp by viewModel.keyboardKeyHeightDp.collectAsState()
    val keyFontSizeSp by viewModel.keyboardFontSizeSp.collectAsState()
    val keyHaptic by viewModel.keyboardHaptic.collectAsState()
    val keyHoldBehavior by viewModel.keyboardHoldBehavior.collectAsState()
    val activeKeyboardIndex by viewModel.activeKeyboardIndex.collectAsState()

    val customFontName by viewModel.customFontName.collectAsState()
    val customFontPath by viewModel.customFontPath.collectAsState()
    val letterSpacing by viewModel.editorLetterSpacing.collectAsState()
    val paragraphSpacing by viewModel.editorParagraphSpacing.collectAsState()
    val textAlignment by viewModel.editorTextAlignment.collectAsState()
    val marginDp by viewModel.editorMarginDp.collectAsState()
    val maxWidthDp by viewModel.editorMaxWidthDp.collectAsState()
    val toolbarItemOrder by viewModel.toolbarItemOrder.collectAsState()
    val toolbarHiddenItems by viewModel.toolbarHiddenItems.collectAsState()
    val micButtonSize by viewModel.micButtonSize.collectAsState()
    val micButtonShape by viewModel.micButtonShape.collectAsState()
    val micButtonColor by viewModel.micButtonColor.collectAsState()
    val micButtonPosition by viewModel.micButtonPosition.collectAsState()
    val micButtonOffsetY by viewModel.micButtonOffsetY.collectAsState()
    val statusChipStyle by viewModel.statusChipStyle.collectAsState()
    val uiDensity by viewModel.uiDensity.collectAsState()
    val dictationAnimationStyle by viewModel.dictationAnimationStyle.collectAsState()
    val hapticsLevel by viewModel.hapticsLevel.collectAsState()
    val floatingLayoutSettings by viewModel.floatingLayoutSettings.collectAsState()
    val markdownSettings by viewModel.markdownSettings.collectAsState()
    val trashedNotes by viewModel.trashedNotes.collectAsState()

    val autoBackupEnabled by viewModel.autoBackupEnabled.collectAsState()
    val autoBackupSchedule by viewModel.autoBackupSchedule.collectAsState()
    val autoBackupCustomValue by viewModel.autoBackupCustomValue.collectAsState()
    val autoBackupCustomUnit by viewModel.autoBackupCustomUnit.collectAsState()
    val autoBackupOnAppOpen by viewModel.autoBackupOnAppOpen.collectAsState()
    val autoBackupKeepCount by viewModel.autoBackupKeepCount.collectAsState()
    val autoBackupLocationUri by viewModel.autoBackupLocationUri.collectAsState()
    val autoBackupOnlyCharging by viewModel.autoBackupOnlyCharging.collectAsState()
    val autoBackupSkipLowStorage by viewModel.autoBackupSkipLowStorage.collectAsState()
    val autoBackupLastTime by viewModel.autoBackupLastTime.collectAsState()
    val autoBackupLastSize by viewModel.autoBackupLastSize.collectAsState()
    val autoBackupLastStatus by viewModel.autoBackupLastStatus.collectAsState()
    val scheduledReminders by viewModel.scheduledReminders.collectAsState()
    val floatingNotificationConfig by viewModel.floatingNotificationConfig.collectAsState()
    val defaultReminderMessage by viewModel.defaultReminderMessage.collectAsState()
    val persistentNotificationEnabled by viewModel.persistentNotificationEnabled.collectAsState()

    SettingsScreen(
        dictationMode = dictationMode,
        timedMinutes = timedMinutes,
        pauseToleranceSeconds = pauseToleranceSec,
        idleAutoStopMinutes = idleAutoStopMin,
        muteBeepMethod = muteBeepMethod,
        insertionMode = insertionMode,
        offlinePreferred = offlinePreferred,
        keepScreenOn = keepScreenOn,
        defaultLanguage = defaultLang,
        appTheme = appTheme,
        fontSize = fontSize,
        lineSpacing = lineSpacing,
        fontFamily = fontFamily,
        pipelineSpacing = pipelineSpacing,
        pipelineAutoCap = pipelineAutoCap,
        pipelineCommands = pipelineCommands,
        showWordCount = showWordCount,
        customPrimaryColor = customPrimary,
        customBackgroundColor = customBg,
        customSurfaceColor = customSurface,
        customTextColor = customText,
        customSecondaryColor = customSecondary,
        onCustomThemeColorsChange = { p, b, s, t, sec -> viewModel.setCustomThemeColors(p, b, s, t, sec) },
        customFontName = customFontName,
        customFontPath = customFontPath,
        letterSpacing = letterSpacing,
        paragraphSpacing = paragraphSpacing,
        textAlignment = textAlignment,
        marginDp = marginDp,
        maxWidthDp = maxWidthDp,
        onCustomFontChange = { name, path -> viewModel.setCustomFont(name, path) },
        onLetterSpacingChange = { viewModel.setLetterSpacing(it) },
        onParagraphSpacingChange = { viewModel.setParagraphSpacing(it) },
        onTextAlignmentChange = { viewModel.setTextAlignment(it) },
        onMarginDpChange = { viewModel.setMarginDp(it) },
        onMaxWidthDpChange = { viewModel.setMaxWidthDp(it) },
        toolbarItemOrder = toolbarItemOrder,
        toolbarHiddenItems = toolbarHiddenItems,
        onMoveToolbarItem = { from, to -> viewModel.moveToolbarItem(from, to) },
        onToggleToolbarItemVisibility = { viewModel.toggleToolbarItemVisibility(it) },
        onResetToolbarOrder = { viewModel.resetToolbarOrder() },
        micButtonSize = micButtonSize,
        micButtonShape = micButtonShape,
        micButtonColor = micButtonColor,
        micButtonPosition = micButtonPosition,
        micButtonOffsetY = micButtonOffsetY,
        onMicButtonSizeChange = { viewModel.setMicButtonSize(it) },
        onMicButtonShapeChange = { viewModel.setMicButtonShape(it) },
        onMicButtonColorChange = { viewModel.setMicButtonColor(it) },
        onMicButtonPositionChange = { viewModel.setMicButtonPosition(it) },
        onMicButtonOffsetYChange = { viewModel.setMicButtonOffsetY(it) },
        statusChipStyle = statusChipStyle,
        uiDensity = uiDensity,
        cornerRadiusDp = cornerRadiusDp,
        dictationAnimationStyle = dictationAnimationStyle,
        hapticsLevel = hapticsLevel,
        onStatusChipStyleChange = { viewModel.setStatusChipStyle(it) },
        onUiDensityChange = { viewModel.setUiDensity(it) },
        onCornerRadiusDpChange = { viewModel.setCornerRadiusDp(it) },
        onDictationAnimationStyleChange = { viewModel.setDictationAnimationStyle(it) },
        onHapticsLevelChange = { viewModel.setHapticsLevel(it) },
        activeKeyboardIndex = activeKeyboardIndex,
        onActiveKeyboardIndexChange = { viewModel.setActiveKeyboardIndex(it) },
        keyboardKeyHeightDp = keyHeightDp,
        keyboardFontSizeSp = keyFontSizeSp,
        keyboardHaptic = keyHaptic,
        keyboardHoldBehavior = keyHoldBehavior,
        onKeyboardKeyHeightChange = { viewModel.setKeyboardKeyHeightDp(it) },
        onKeyboardFontSizeChange = { viewModel.setKeyboardFontSizeSp(it) },
        onKeyboardHapticChange = { viewModel.setKeyboardHaptic(it) },
        onKeyboardHoldBehaviorChange = { viewModel.setKeyboardHoldBehavior(it) },
        onResetKeyboardLayout = { idx -> viewModel.resetKeyboardLayout(idx) },
        onExportKeyboardLayout = { idx -> viewModel.exportKeyboardLayoutJson(idx) },
        onImportKeyboardLayout = { json, idx -> viewModel.importKeyboardLayoutJson(json, idx) },
        onDictationModeChange = { viewModel.setDictationModePref(it) },
        onTimedMinutesChange = { viewModel.setTimedMinutesPref(it) },
        onPauseToleranceChange = { viewModel.setPauseToleranceSecPref(it) },
        onIdleAutoStopChange = { viewModel.setIdleAutoStopMinPref(it) },
        onMuteBeepMethodChange = { viewModel.setMuteBeepMethodPref(it) },
        onInsertionModeChange = { viewModel.setInsertionModePref(it) },
        onOfflinePreferredChange = { viewModel.setOfflinePreferredPref(it) },
        onKeepScreenOnChange = { viewModel.setKeepScreenOnPref(it) },
        onAppThemeChange = { viewModel.setAppThemePref(it) },
        onFontSizeChange = { viewModel.setFontSize(it) },
        onLineSpacingChange = { viewModel.setLineSpacing(it) },
        onFontFamilyChange = { viewModel.setFontFamily(it) },
        onPipelineSpacingChange = { viewModel.setPipelineSpacingPref(it) },
        onPipelineAutoCapChange = { viewModel.setPipelineAutoCapPref(it) },
        onPipelineCommandsChange = { viewModel.setPipelineCommandsPref(it) },
        onShowWordCountChange = { viewModel.setShowWordCountPref(it) },
        showNoteMetrics = showNoteMetrics,
        noteMetricsStyle = noteMetricsStyle,
        noteMetricsOrder = noteMetricsOrder,
        noteMetricsHiddenItems = noteMetricsHiddenItems,
        onShowNoteMetricsChange = { viewModel.setShowNoteMetricsInList(it) },
        onNoteMetricsStyleChange = { viewModel.setNoteMetricsStyle(it) },
        onMoveNoteMetricItem = { from, to -> viewModel.moveNoteMetricItem(from, to) },
        onToggleNoteMetricVisibility = { viewModel.toggleNoteMetricVisibility(it) },
        onResetNoteMetricsOrder = { viewModel.resetNoteMetricsOrder() },
        onOpenMarkdownSettings = { viewModel.navigateTo("MARKDOWN_SETTINGS") },
        floatingLayoutSettings = floatingLayoutSettings,
        onFloatingUseSideRailChange = { viewModel.setFloatingUseSideRail(it) },
        onRailSideChange = { viewModel.setRailSide(it) },
        onRailScaleChange = { viewModel.setRailScale(it) },
        onRailBottomOffsetChange = { viewModel.setRailBottomOffsetDp(it) },
        onRailSpacingChange = { viewModel.setRailSpacingDp(it) },
        onRailKeepTextClearChange = { viewModel.setRailKeepTextClear(it) },
        onMoveRailButtonItem = { from, to -> viewModel.moveRailButtonItem(from, to) },
        onResetRailButtonOrder = { viewModel.resetRailButtonOrder() },
        onToggleScaleChange = { viewModel.setToggleScale(it) },
        onToggleBottomOffsetChange = { viewModel.setToggleBottomOffsetDp(it) },
        onToggleGapChange = { viewModel.setToggleGapDp(it) },
        onFormatBarScaleChange = { viewModel.setFormatBarScale(it) },
        onFormatBarBottomOffsetChange = { viewModel.setFormatBarBottomOffsetDp(it) },
        onFormatBarWidthPercentChange = { viewModel.setFormatBarWidthPercent(it) },
        onFormatBarAlignmentChange = { viewModel.setFormatBarAlignment(it) },
        onFormatBarVisibleDuringDictationChange = { viewModel.setFormatBarVisibleDuringDictation(it) },
        onFormatBarVisibleWithoutCursorChange = { viewModel.setFormatBarVisibleWithoutCursor(it) },
        markdownSettings = markdownSettings,
        onUpdateMarkdownSettings = { viewModel.updateMarkdownSettings(it) },
        onWaveformScaleChange = { viewModel.setWaveformScale(it) },
        onWaveformShowChange = { viewModel.setWaveformShow(it) },
        onReadingNavBottomOffsetChange = { viewModel.setReadingNavBottomOffsetDp(it) },
        onReadingNavButtonSizeChange = { viewModel.setReadingNavButtonSizeDp(it) },
        onResetFloatingLayout = { viewModel.resetFloatingLayoutToDefaults() },
        templates = allStamps,
        onSaveTemplate = { viewModel.saveTemplate(it) },
        onDeleteTemplate = { viewModel.deleteTemplate(it) },
        onPinTemplate = { viewModel.togglePinTemplate(it) },
        onReorderTemplates = { viewModel.reorderTemplates(it) },
        trashedNotes = trashedNotes,
        onRestoreNote = { viewModel.restoreNote(it) },
        onPermanentlyDeleteNote = { viewModel.permanentlyDeleteNote(it) },
        onEmptyTrash = { viewModel.emptyTrash() },
        onExportBackup = { uri, cb -> viewModel.exportBackup(uri, cb) },
        onValidateBackup = { uri, cb -> viewModel.validateBackup(uri, cb) },
        onRestoreBackup = { backup, cb -> viewModel.restoreBackup(backup, cb) },
        autoBackupEnabled = autoBackupEnabled,
        autoBackupSchedule = autoBackupSchedule,
        autoBackupCustomValue = autoBackupCustomValue,
        autoBackupCustomUnit = autoBackupCustomUnit,
        autoBackupOnAppOpen = autoBackupOnAppOpen,
        autoBackupKeepCount = autoBackupKeepCount,
        autoBackupLocationUri = autoBackupLocationUri,
        autoBackupOnlyCharging = autoBackupOnlyCharging,
        autoBackupSkipLowStorage = autoBackupSkipLowStorage,
        autoBackupLastTime = autoBackupLastTime,
        autoBackupLastSize = autoBackupLastSize,
        autoBackupLastStatus = autoBackupLastStatus,
        onAutoBackupEnabledChange = { viewModel.setAutoBackupEnabled(it) },
        onAutoBackupScheduleChange = { viewModel.setAutoBackupSchedule(it) },
        onAutoBackupCustomIntervalChange = { v, u -> viewModel.setAutoBackupCustomInterval(v, u) },
        onAutoBackupOnAppOpenChange = { viewModel.setAutoBackupOnAppOpen(it) },
        onAutoBackupKeepCountChange = { viewModel.setAutoBackupKeepCount(it) },
        onAutoBackupLocationUriChange = { viewModel.setAutoBackupLocationUri(it) },
        onAutoBackupOnlyChargingChange = { viewModel.setAutoBackupOnlyCharging(it) },
        onAutoBackupSkipLowStorageChange = { viewModel.setAutoBackupSkipLowStorage(it) },
        onTriggerManualAutoBackup = { cb -> viewModel.triggerManualAutoBackup(cb) },
        onViewAutoBackupsClick = { viewModel.navigateTo("AUTO_BACKUP_RESTORE") },
        scheduledReminders = scheduledReminders,
        floatingNotificationConfig = floatingNotificationConfig,
        onSaveScheduledReminder = { viewModel.saveScheduledReminder(it) },
        onDeleteScheduledReminder = { viewModel.deleteScheduledReminder(it) },
        onToggleScheduledReminderEnabled = { id, en -> viewModel.toggleScheduledReminderEnabled(id, en) },
        onUpdateFloatingNotificationConfig = { viewModel.updateFloatingNotificationConfig(it) },
        onPreviewFloatingNotification = { viewModel.previewFloatingNotification(it) },
        defaultReminderMessage = defaultReminderMessage,
        onDefaultReminderMessageChange = { viewModel.setDefaultReminderMessage(it) },
        persistentNotificationEnabled = persistentNotificationEnabled,
        onPersistentNotificationEnabledChange = { viewModel.setPersistentNotificationEnabled(it) },
        voiceJournalSectionContent = { VoiceJournalSettingsHost(viewModel = viewModel) },
        noteRefinementSectionContent = { NoteRefinementSettingsHost(viewModel = viewModel) },
        onBackClick = { viewModel.navigateTo("EDITOR") }
    )
}

@Composable
private fun VoiceJournalSettingsHost(viewModel: EditorViewModel) {
    val selectedEngine by viewModel.voiceJournalSelectedEngine.collectAsState()
    val readinessMap by viewModel.voiceJournalReadinessMap.collectAsState()
    val hasGeminiKey by viewModel.hasGeminiApiKey.collectAsState()
    val geminiModelId by viewModel.vjGeminiModelPref.collectAsState()
    val silenceTrimEnabled by viewModel.vjSilenceTrimEnabledPref.collectAsState()
    val minSilenceMs by viewModel.vjMinSilenceMsPref.collectAsState()
    val keepPaddingMs by viewModel.vjKeepPaddingMsPref.collectAsState()
    val rmsThreshold by viewModel.vjRmsThresholdPref.collectAsState()
    val deleteAudioAfterSuccess by viewModel.vjDeleteAudioAfterSuccessPref.collectAsState()
    val autoRetryOffline by viewModel.vjAutoRetryOfflinePref.collectAsState()
    val pendingJobs by viewModel.pendingVoiceJournalJobs.collectAsState()
    val sherpaModelInfo by viewModel.sherpaModelInfo.collectAsState()
    val tinyAsrAssetStatus by viewModel.tinyAsrAssetStatus.collectAsState()
    val tinyAsrDownloadStates by viewModel.tinyAsrDownloadStates.collectAsState()
    val tinyAsrBeamSize by viewModel.vjTinyAsrBeamSizePref.collectAsState()
    val tinyAsrPunctuation by viewModel.vjTinyAsrPunctuationPref.collectAsState()
    val tinyAsrAutoParagraph by viewModel.vjTinyAsrAutoParagraphPref.collectAsState()
    val tinyAsrUseInternalVad by viewModel.vjTinyAsrUseInternalVadPref.collectAsState()
    val tinyAsrThreads by viewModel.vjTinyAsrThreadsPref.collectAsState()
    val modelImportProgress by viewModel.modelImportProgress.collectAsState()

    VoiceJournalSettingsSection(
        selectedEngine = selectedEngine,
        readinessMap = readinessMap,
        hasGeminiKey = hasGeminiKey,
        geminiModelId = geminiModelId,
        silenceTrimEnabled = silenceTrimEnabled,
        minSilenceMs = minSilenceMs,
        keepPaddingMs = keepPaddingMs,
        rmsThreshold = rmsThreshold,
        deleteAudioAfterSuccess = deleteAudioAfterSuccess,
        autoRetryOffline = autoRetryOffline,
        pendingJobs = pendingJobs,
        sherpaModelInfo = sherpaModelInfo,
        tinyAsrAssetStatus = tinyAsrAssetStatus,
        tinyAsrDownloadStates = tinyAsrDownloadStates,
        tinyAsrBeamSize = tinyAsrBeamSize,
        tinyAsrPunctuation = tinyAsrPunctuation,
        tinyAsrAutoParagraph = tinyAsrAutoParagraph,
        tinyAsrUseInternalVad = tinyAsrUseInternalVad,
        tinyAsrThreads = tinyAsrThreads,
        modelImportProgress = modelImportProgress,
        onSelectEngine = { viewModel.selectVoiceJournalEngine(it) },
        onSaveGeminiKey = { viewModel.saveGeminiApiKey(it) },
        onClearGeminiKey = { viewModel.clearGeminiApiKey() },
        onGeminiModelIdChange = { viewModel.setVjGeminiModel(it) },
        onTestGeminiConnection = { model, cb -> viewModel.testGeminiConnection(model, cb) },
        onSilenceTrimEnabledChange = { viewModel.setVjSilenceTrimEnabled(it) },
        onMinSilenceMsChange = { viewModel.setVjMinSilenceMs(it) },
        onKeepPaddingMsChange = { viewModel.setVjKeepPaddingMs(it) },
        onRmsThresholdChange = { viewModel.setVjRmsThreshold(it) },
        onDeleteAudioAfterSuccessChange = { viewModel.setVjDeleteAudioAfterSuccess(it) },
        onAutoRetryOfflineChange = { viewModel.setVjAutoRetryOffline(it) },
        onImportModelZip = { type, uri -> viewModel.importVoiceModelZip(type, uri) },
        onImportModelTree = { type, uri -> viewModel.importVoiceModelTree(type, uri) },
        onDeleteModel = { viewModel.deleteVoiceModel(it) },
        onDownloadTinyAsrComponent = { viewModel.downloadTinyAsrComponent(it) },
        onCancelTinyAsrDownload = { viewModel.cancelTinyAsrDownload(it) },
        onImportTinyAsrComponent = { comp, uri -> viewModel.importTinyAsrComponent(comp, uri) },
        onDeleteTinyAsrComponent = { viewModel.deleteTinyAsrComponent(it) },
        onDeleteAllTinyAsrModels = { viewModel.deleteAllTinyAsrModels() },
        onTinyAsrBeamSizeChange = { viewModel.setVjTinyAsrBeamSize(it) },
        onTinyAsrPunctuationChange = { viewModel.setVjTinyAsrPunctuation(it) },
        onTinyAsrAutoParagraphChange = { viewModel.setVjTinyAsrAutoParagraph(it) },
        onTinyAsrUseInternalVadChange = { viewModel.setVjTinyAsrUseInternalVad(it) },
        onTinyAsrThreadsChange = { viewModel.setVjTinyAsrThreads(it) },
        onRetryAllPendingJobs = { viewModel.retryAllPendingVoiceJournalJobs() },
        onClearFailedJobs = { viewModel.clearFailedVoiceJournalJobs() },
        onRefreshModels = { viewModel.refreshVoiceModels() }
    )
}

@Composable
private fun NoteRefinementSettingsHost(viewModel: EditorViewModel) {
    val hasGeminiKey by viewModel.hasGeminiApiKey.collectAsState()
    val refineEnabled by viewModel.refineEnabledPref.collectAsState()
    val refineModelId by viewModel.refineGeminiModelPref.collectAsState()
    val customPrompt by viewModel.refineCustomPromptPref.collectAsState()
    val preserveMarkdown by viewModel.refinePreserveMarkdownPref.collectAsState()

    NoteRefinementSettingsSection(
        refineEnabled = refineEnabled,
        hasGeminiKey = hasGeminiKey,
        refineModelId = refineModelId,
        customPrompt = customPrompt,
        preserveMarkdown = preserveMarkdown,
        onRefineEnabledChange = { viewModel.setRefineEnabled(it) },
        onRefineModelIdChange = { viewModel.setRefineGeminiModel(it) },
        onCustomPromptChange = { viewModel.setRefineCustomPrompt(it) },
        onPreserveMarkdownChange = { viewModel.setRefinePreserveMarkdown(it) },
        onResetPromptToDefault = { viewModel.resetRefinePromptToDefault() }
    )
}
