package com.example.ui.editor

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import com.example.ui.navigation.horizontalSwipeNavigation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import com.example.data.model.DictationMode
import com.example.data.model.DictationState
import com.example.data.model.KeyActionType
import com.example.ui.dialogs.EditKeyDialog
import com.example.ui.dialogs.LanguagePickerDialog
import com.example.ui.dialogs.OnboardingDialog
import com.example.ui.dialogs.RenameNoteDialog
import com.example.ui.dialogs.StyleSheetBottomSheet
import com.example.ui.dialogs.TemplatesBottomSheet
import com.example.ui.keyboard.InAppKeyboard
import com.example.ui.theme.HighlightCoral
import com.example.ui.theme.HighlightCyan
import com.example.ui.theme.HighlightGold
import com.example.ui.theme.HighlightMint
import com.example.ui.theme.HighlightSaffron
import com.example.ui.theme.MicPausedAmber
import com.example.ui.theme.getFontFamilyByOption
import kotlinx.coroutines.launch

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun EditorScreen(
    viewModel: EditorViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    var isTextFieldFocused by remember { mutableStateOf(false) }

    val currentScreen by viewModel.currentScreen.collectAsState()
    val showNoteMetrics by viewModel.showNoteMetricsInList.collectAsState()
    val noteMetricsStyle by viewModel.noteMetricsStyle.collectAsState()
    val noteMetricsOrder by viewModel.noteMetricsOrder.collectAsState()
    val noteMetricsHiddenItems by viewModel.noteMetricsHiddenItems.collectAsState()

    // State collections
    val currentNote by viewModel.currentNote.collectAsState()
    val allNotes by viewModel.allNotes.collectAsState()
    val allStamps by viewModel.allStamps.collectAsState()
    val textFieldValue by viewModel.textFieldValue.collectAsState()
    val isReadingMode by viewModel.isReadingMode.collectAsState()
    val editorFocusTrigger by viewModel.editorFocusTrigger.collectAsState()
    val canUndo by viewModel.canUndo.collectAsState()
    val canRedo by viewModel.canRedo.collectAsState()
    val dictationState by viewModel.dictationState.collectAsState()
    val partialText by viewModel.partialText.collectAsState()
    val audioLevelRms by viewModel.audioLevelRms.collectAsState()
    val audioSourceType by viewModel.audioSourceType.collectAsState()
    val isOnDevice by viewModel.isOnDevice.collectAsState()

    // Settings collections
    val defaultLanguage by viewModel.defaultLanguage.collectAsState()
    val favoriteLanguages by viewModel.favoriteLanguages.collectAsState()
    val fontSize by viewModel.editorFontSize.collectAsState()
    val lineSpacing by viewModel.editorLineSpacing.collectAsState()
    val fontFamilyOption by viewModel.editorFontFamily.collectAsState()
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
    val dictationAnimationStyle by viewModel.dictationAnimationStyle.collectAsState()
    val hapticsLevel by viewModel.hapticsLevel.collectAsState()
    val dictationModeStr by viewModel.dictationModePref.collectAsState()
    val keepScreenOn by viewModel.keepScreenOnPref.collectAsState()
    val showWordCount by viewModel.showWordCountPref.collectAsState()
    val onboardingCompleted by viewModel.onboardingCompletedPref.collectAsState()
    val markdownSettings by viewModel.markdownSettings.collectAsState()
    val floatingLayoutSettings by viewModel.floatingLayoutSettings.collectAsState()

    val currentDailyJournalDate by viewModel.currentDailyJournalDate.collectAsState()
    val noteNavContext by viewModel.noteNavigationContext.collectAsState()
    val isDailyJournalMode = noteNavContext == com.example.ui.editor.EditorViewModel.NoteNavigationContext.DAILY_JOURNAL && currentDailyJournalDate != null

    val hasNextJournalEntry by remember(currentDailyJournalDate, currentNote?.id, allNotes) {
        derivedStateOf { viewModel.hasNextJournalEntry() }
    }
    val hasPrevJournalEntry by remember(currentDailyJournalDate, currentNote?.id, allNotes) {
        derivedStateOf { viewModel.hasPreviousJournalEntry() }
    }
    // Keyboard Settings & State
    val userWantsBuiltIn by viewModel.userWantsBuiltInKeyboard.collectAsState()
    val keyboardLayout by viewModel.keyboardLayout.collectAsState()
    val keyboardLayout2 by viewModel.keyboardLayout2.collectAsState()
    val activeKeyboardIndex by viewModel.activeKeyboardIndex.collectAsState()
    val currentKeyboardLayout = if (activeKeyboardIndex == 1) keyboardLayout2 else keyboardLayout
    val keyHeightDp by viewModel.keyboardKeyHeightDp.collectAsState()
    val keyboardFontSizeSp by viewModel.keyboardFontSizeSp.collectAsState()
    val keyboardHaptic by viewModel.keyboardHaptic.collectAsState()
    val keyboardHoldBehavior by viewModel.keyboardHoldBehavior.collectAsState()
    val keyboardEditMode by viewModel.keyboardEditMode.collectAsState()

    // Dialog state collections
    val showStyleSheet by viewModel.showStyleSheet.collectAsState()
    val showLanguagePicker by viewModel.showLanguagePicker.collectAsState()
    val showRenameDialog by viewModel.showRenameDialog.collectAsState()
    val showTemplatesSheet by viewModel.showTemplatesSheet.collectAsState()
    val editingKey by viewModel.editingKey.collectAsState()

    // Batch Voice Journal state
    val voiceJournalState by viewModel.voiceJournalState.collectAsState()
    val voiceJournalAudioLevelRms by viewModel.voiceJournalAudioLevelRms.collectAsState()
    val voiceJournalSelectedEngine by viewModel.voiceJournalSelectedEngine.collectAsState()
    val voiceJournalReadinessMap by viewModel.voiceJournalReadinessMap.collectAsState()
    val showVoiceModelPicker by viewModel.showVoiceModelPicker.collectAsState()

    // AI Note Refinement state
    val refinementState by viewModel.refinementState.collectAsState()
    val refineEnabled by viewModel.refineEnabledPref.collectAsState()
    val hasGeminiApiKey by viewModel.hasGeminiApiKey.collectAsState()
    val isRefining = refinementState is com.example.engine.voicejournal.gemini.RefinementState.Refining

    // IME Detection via WindowInsets
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeBottom = imeInsets.getBottom(density)
    val isImeVisible = imeBottom > 0

    val builtInKeyboardVisible = userWantsBuiltIn
    val isEditorTextInputActive = currentScreen == "EDITOR" &&
        !showStyleSheet && !showLanguagePicker && !showRenameDialog &&
        !showTemplatesSheet && !showVoiceModelPicker && (editingKey == null)

    // Handle switching between In-App Custom Keyboard and System Keyboard
    LaunchedEffect(userWantsBuiltIn) {
        if (!isEditorTextInputActive) return@LaunchedEffect
        if (isReadingMode) {
            keyboardController?.hide()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val windowToken = (context as? Activity)?.window?.decorView?.windowToken
            if (windowToken != null) {
                imm?.hideSoftInputFromWindow(windowToken, 0)
            }
            return@LaunchedEffect
        }
        if (!userWantsBuiltIn) {
            // Switching to System Keyboard: request focus and show soft input only if text field is already active
            if (isTextFieldFocused) {
                try { focusRequester.requestFocus() } catch (_: Exception) {}
                keyboardController?.show()
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                val activity = context as? Activity
                val view = activity?.currentFocus ?: activity?.window?.decorView
                if (view != null) {
                    imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        } else {
            // Switching to Custom In-App Keyboard: hide system keyboard and retain editor focus if already active
            keyboardController?.hide()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val windowToken = (context as? Activity)?.window?.decorView?.windowToken
            if (windowToken != null) {
                imm?.hideSoftInputFromWindow(windowToken, 0)
            }
            if (isTextFieldFocused) {
                try { focusRequester.requestFocus() } catch (_: Exception) {}
            }
        }
    }

    // Hide system keyboard if it somehow becomes visible while user is actively editing in custom keyboard mode
    LaunchedEffect(userWantsBuiltIn, isImeVisible, isEditorTextInputActive) {
        if (isEditorTextInputActive && userWantsBuiltIn && isImeVisible) {
            keyboardController?.hide()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val windowToken = (context as? Activity)?.window?.decorView?.windowToken
            if (windowToken != null) {
                imm?.hideSoftInputFromWindow(windowToken, 0)
            }
        }
    }

    // Request focus on editor when note is opened/loaded initially (never automatically on exiting reading mode)
    LaunchedEffect(currentNote?.id) {
        if (isEditorTextInputActive && !isReadingMode) {
            try { focusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    // Trigger explicit focus and keyboard when requested (e.g. Plus button or calendar empty date tap)
    LaunchedEffect(editorFocusTrigger) {
        if (isEditorTextInputActive && editorFocusTrigger > 0L && !isReadingMode) {
            kotlinx.coroutines.delay(60)
            try {
                focusRequester.requestFocus()
                if (!userWantsBuiltIn) {
                    keyboardController?.show()
                }
            } catch (_: Exception) {}
        }
    }

    // When entering reading mode, ensure focus is explicitly cleared and soft keyboard is hidden
    LaunchedEffect(isReadingMode) {
        if (isEditorTextInputActive && isReadingMode) {
            keyboardController?.hide()
            focusManager.clearFocus(force = true)
        }
    }

    val exitApp: () -> Unit = {
        viewModel.flushAutoSave()
        com.example.notification.ReminderScheduler.updatePersistentNotification(context, false)
        var act: Activity? = context as? Activity
        if (act == null && context is android.content.ContextWrapper) {
            var currentContext: android.content.Context = context
            while (currentContext is android.content.ContextWrapper) {
                if (currentContext is Activity) {
                    act = currentContext
                    break
                }
                currentContext = currentContext.baseContext
            }
        }
        act?.finishAffinity()
    }



    // Keep screen on when dictating or batch voice journaling is active
    val isVoiceJournalBusy = voiceJournalState is com.example.engine.voicejournal.VoiceJournalState.Recording ||
        voiceJournalState is com.example.engine.voicejournal.VoiceJournalState.Trimming ||
        voiceJournalState is com.example.engine.voicejournal.VoiceJournalState.Transcribing
    DisposableEffect(keepScreenOn, dictationState, isVoiceJournalBusy) {
        val activity = context as? Activity
        val shouldKeepOn = keepScreenOn && (dictationState !is DictationState.Idle || isVoiceJournalBusy)
        if (shouldKeepOn) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Surface AI Note Refinement feedback with instant Undo / Settings actions
    LaunchedEffect(viewModel) {
        viewModel.refinementEvents.collect { event ->
            when (event) {
                is EditorViewModel.RefinementUiEvent.MissingApiKey -> {
                    val res = snackbarHostState.showSnackbar(
                        message = "Add Gemini API key in Settings to refine notes",
                        actionLabel = "Settings",
                        duration = SnackbarDuration.Long
                    )
                    if (res == SnackbarResult.ActionPerformed) {
                        viewModel.navigateTo("SETTINGS")
                    }
                }
                is EditorViewModel.RefinementUiEvent.Refined -> {
                    val res = snackbarHostState.showSnackbar(
                        message = "Note refined with Gemini",
                        actionLabel = "Undo",
                        duration = SnackbarDuration.Long
                    )
                    if (res == SnackbarResult.ActionPerformed) {
                        viewModel.undoLastRefinement()
                    }
                }
                is EditorViewModel.RefinementUiEvent.Failed -> {
                    snackbarHostState.showSnackbar(
                        message = event.message,
                        duration = SnackbarDuration.Long
                    )
                }
                is EditorViewModel.RefinementUiEvent.Cancelled -> {
                    snackbarHostState.showSnackbar(
                        message = "Refinement cancelled",
                        duration = SnackbarDuration.Short
                    )
                }
                is EditorViewModel.RefinementUiEvent.Blocked -> {
                    snackbarHostState.showSnackbar(
                        message = event.message,
                        duration = SnackbarDuration.Short
                    )
                }
            }
        }
    }

    val activeLanguage = currentNote?.languageCode ?: defaultLanguage
    val currentDictationMode = remember(dictationModeStr) {
        try { DictationMode.valueOf(dictationModeStr) } catch (_: Exception) { DictationMode.CONTINUOUS }
    }

    // Metrics
    val wordCount = remember(textFieldValue.text) {
        if (textFieldValue.text.isBlank()) 0
        else textFieldValue.text.trim().split("\\s+".toRegex()).size
    }
    val charCount = remember(textFieldValue.text) {
        textFieldValue.text.length
    }

    val primaryColor = MaterialTheme.colorScheme.primary
    // Note highlight tint
    val highlightBgColor = remember(currentNote?.highlightColor, primaryColor) {
        when (currentNote?.highlightColor) {
            "SAFFRON" -> primaryColor.copy(alpha = 0.2f)
            "GOLD" -> HighlightGold
            "CORAL" -> HighlightCoral
            "MINT" -> HighlightMint
            "CYAN" -> HighlightCyan
            else -> Color.Transparent
        }
    }

    val isAnyDialogOpen = showStyleSheet || showLanguagePicker || showRenameDialog ||
            showTemplatesSheet || showVoiceModelPicker || (editingKey != null)
    val isEditorActive = currentScreen == "EDITOR"

    Box(
        modifier = modifier.fillMaxSize()
    ) {
        // Main Editor View
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (isReadingMode) {
                        Modifier.horizontalSwipeNavigation(
                            enabled = isEditorActive && !isAnyDialogOpen,
                            allowSwipeLeft = true,  // right-to-left: opens Settings
                            allowSwipeRight = true, // left-to-right: opens Calendar
                            onSwipeLeft = {
                                keyboardController?.hide()
                                focusManager.clearFocus(force = true)
                                viewModel.navigateTo("SETTINGS")
                            },
                            onSwipeRight = {
                                keyboardController?.hide()
                                focusManager.clearFocus(force = true)
                                viewModel.openDailyJournalManager()
                            }
                        )
                    } else Modifier
                )
                .imePadding()
                .testTag("editor_screen"),
            topBar = {
                if (!isReadingMode) {
                    Column {
                        EditorTopBar(
                            noteTitle = currentNote?.title ?: "Untitled Note",
                            currentLanguageCode = activeLanguage,
                            isKeyboardEditMode = keyboardEditMode,
                            isDailyJournalMode = isDailyJournalMode,
                            onDailyJournalBackClick = {
                                keyboardController?.hide()
                                focusManager.clearFocus(force = true)
                                if (!isReadingMode) {
                                    viewModel.setReadingMode(true)
                                } else {
                                    viewModel.returnToDailyJournalManager()
                                }
                            },
                            onMenuClick = {
                                keyboardController?.hide()
                                focusManager.clearFocus(force = true)
                                viewModel.openDailyJournalManager()
                            },
                            onTitleClick = { viewModel.showRenameDialog.value = true },
                            onLanguageClick = { viewModel.showLanguagePicker.value = true },
                            onLanguageLongClick = { viewModel.cycleFavoriteLanguage() },
                            onShareClick = {
                                val sendIntent = Intent().apply {
                                    action = Intent.ACTION_SEND
                                    putExtra(Intent.EXTRA_TEXT, textFieldValue.text)
                                    putExtra(Intent.EXTRA_TITLE, currentNote?.title ?: "Note")
                                    type = "text/plain"
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Share Note via"))
                            },
                            onNewNoteClick = {
                                viewModel.handleDailyJournalTodayFabClick()
                            },
                            onSettingsClick = { viewModel.navigateTo("SETTINGS") },
                            onToggleKeyboardEditMode = { viewModel.setKeyboardEditMode(!keyboardEditMode) },
                            onClearNoteClick = { viewModel.clearCurrentNoteText() },
                            onDeleteNoteClick = {
                                currentNote?.let { note ->
                                    viewModel.trashNote(note)
                                    scope.launch {
                                        val result = snackbarHostState.showSnackbar(
                                            message = "Note moved to trash",
                                            actionLabel = "Undo",
                                            duration = SnackbarDuration.Short
                                        )
                                        if (result == SnackbarResult.ActionPerformed) {
                                            viewModel.restoreLastDeletedNote()
                                        }
                                    }
                                }
                            },
                            onHelpClick = {
                                (allNotes.find { it.title.contains("KothaPad Tips") }
                                    ?: allNotes.find { it.title.contains("Quick Tips") }
                                    ?: allNotes.find { it.title.contains("KothaPad features") })?.let {
                                    viewModel.loadNote(it)
                                }
                            },
                            showRefineButton = refineEnabled,
                            isRefining = isRefining,
                            isRefineReady = hasGeminiApiKey && textFieldValue.text.isNotBlank(),
                            onRefineClick = {
                                viewModel.refineCurrentNote()
                            }
                        )

                        EditorToolBar(
                            isInAppKeyboardActive = builtInKeyboardVisible,
                            dictationState = dictationState,
                            audioSourceType = audioSourceType,
                            isOnDevice = isOnDevice,
                            wordCount = wordCount,
                            charCount = charCount,
                            showWordCount = showWordCount,
                            onZoomOutClick = { viewModel.zoomOut() },
                            onZoomInClick = { viewModel.zoomIn() },
                            onStyleSheetClick = { viewModel.showStyleSheet.value = true },
                            onHighlightClick = { viewModel.showStyleSheet.value = true },
                            onKeyboardToggleClick = {
                                viewModel.setUserWantsBuiltInKeyboard(!builtInKeyboardVisible)
                            },
                            toolbarItemOrder = toolbarItemOrder,
                            hiddenItems = toolbarHiddenItems,
                            statusChipStyle = statusChipStyle,
                            hapticsLevel = hapticsLevel,
                            sessionDurationSec = currentNote?.sessionDurationSec ?: 0L,
                            voiceJournalEngine = voiceJournalSelectedEngine,
                            voiceJournalReadiness = voiceJournalReadinessMap[voiceJournalSelectedEngine],
                            onVoiceEnginePillClick = { viewModel.showVoiceModelPicker.value = true },
                            onVoiceEnginePillLongClick = { viewModel.cycleReadyVoiceJournalEngine() }
                        )
                    }
                }
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!isReadingMode && builtInKeyboardVisible) {
                    InAppKeyboard(
                        layout = currentKeyboardLayout,
                        activeKeyboardIndex = activeKeyboardIndex,
                        onSwitchKeyboard = {
                            viewModel.switchKeyboardLayout()
                        },
                        onSwapKeysInLayout = { fromRow, fromCol, toRow, toCol ->
                            viewModel.swapKeysInLayout(fromRow, fromCol, toRow, toCol, activeKeyboardIndex)
                        },
                        onSwapKeysBetweenLayouts = { fromKbd, fromRow, fromCol, toKbd, toRow, toCol ->
                            viewModel.swapKeysBetweenLayouts(fromKbd, fromRow, fromCol, toKbd, toRow, toCol)
                        },
                        onToggleEditMode = {
                            viewModel.setKeyboardEditMode(!keyboardEditMode)
                        },
                        keyHeightDp = keyHeightDp,
                        fontSizeSp = keyboardFontSizeSp,
                        hapticEnabled = keyboardHaptic,
                        holdBehavior = keyboardHoldBehavior,
                        isEditMode = keyboardEditMode,
                        onKeyAction = { key ->
                            if (key.actionType == KeyActionType.EXIT) {
                                exitApp()
                            } else {
                                viewModel.onKeyboardKey(key)
                            }
                        },
                        onKeyEditRequest = { key ->
                            viewModel.editingKey.value = key
                        }
                    )
                }
            }
        ) { innerPadding ->
            var viewportCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
            var centerCursorTrigger by remember { mutableIntStateOf(0) }

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .background(highlightBgColor)
                    .onGloballyPositioned { coords ->
                        viewportCoordinates = coords
                    }
                    .then(
                        if (!isReadingMode) {
                            Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                val textLen = textFieldValue.text.length
                                viewModel.updateTextFieldValue(
                                    textFieldValue.copy(selection = TextRange(textLen))
                                )
                                try { focusRequester.requestFocus() } catch (_: Exception) {}
                                if (!userWantsBuiltIn) {
                                    keyboardController?.show()
                                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                                    val activity = context as? Activity
                                    val view = activity?.currentFocus ?: activity?.window?.decorView
                                    if (view != null) {
                                        imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                                    }
                                } else {
                                    keyboardController?.hide()
                                }
                                centerCursorTrigger++
                            }
                        } else Modifier
                    )
            ) {
                val viewportMaxHeight = maxHeight
                val bottomSpacerHeight = remember(viewportMaxHeight) {
                    (viewportMaxHeight * 0.65f).coerceAtLeast(200.dp)
                }
                val scrollState = rememberScrollState()
                var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }
                var textFieldCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
                var bottomControlsHeightPx by remember { mutableFloatStateOf(0f) }

                var lastScrollPosition by remember { mutableIntStateOf(0) }
                var isModeTransitioning by remember { mutableStateOf(false) }

                // Continuously track scroll position when not transitioning modes
                LaunchedEffect(scrollState.value) {
                    if (!isModeTransitioning) {
                        lastScrollPosition = scrollState.value
                    }
                }

                // Preserve exact visible scroll position when switching modes
                LaunchedEffect(isReadingMode) {
                    isModeTransitioning = true
                    val target = lastScrollPosition
                    snapshotFlow { scrollState.maxValue }
                        .first()
                    scrollState.scrollTo(target.coerceIn(0, scrollState.maxValue))
                    kotlinx.coroutines.delay(60)
                    scrollState.scrollTo(target.coerceIn(0, scrollState.maxValue))
                    isModeTransitioning = false
                }

                // Reset scroll position on note change
                LaunchedEffect(currentNote?.id) {
                    lastScrollPosition = 0
                    isModeTransitioning = false
                    scrollState.scrollTo(0)
                }

                val fontFam = remember(fontFamilyOption, customFontPath) {
                    getFontFamilyByOption(fontFamilyOption, customFontPath)
                }

                val textAlignValue = when (textAlignment.uppercase()) {
                    "CENTER" -> TextAlign.Center
                    "RIGHT" -> TextAlign.Right
                    "JUSTIFY" -> TextAlign.Justify
                    else -> TextAlign.Start
                }

                var wasImeVisible by remember { mutableStateOf(false) }
                var wasBuiltInVisible by remember { mutableStateOf(false) }

                LaunchedEffect(isImeVisible) {
                    if (isImeVisible && !wasImeVisible && isTextFieldFocused && !isReadingMode && !isModeTransitioning) {
                        centerCursorTrigger++
                    }
                    wasImeVisible = isImeVisible
                }

                LaunchedEffect(builtInKeyboardVisible) {
                    if (builtInKeyboardVisible && !wasBuiltInVisible && isTextFieldFocused && !isReadingMode && !isModeTransitioning) {
                        centerCursorTrigger++
                    }
                    wasBuiltInVisible = builtInKeyboardVisible
                }

                // Center cursor near vertical midpoint of usable space ONLY when intentionally triggered by a tap
                LaunchedEffect(centerCursorTrigger) {
                    if (centerCursorTrigger == 0) return@LaunchedEffect
                    if (isReadingMode || isModeTransitioning) return@LaunchedEffect
                    val layout = textLayoutResult ?: return@LaunchedEffect
                    val tfCoords = textFieldCoordinates ?: return@LaunchedEffect
                    val vpCoords = viewportCoordinates ?: return@LaunchedEffect
                    if (!tfCoords.isAttached || !vpCoords.isAttached) return@LaunchedEffect

                    val curValue = viewModel.textFieldValue.value
                    val textLen = layout.layoutInput.text.length
                    val cursorOffset = curValue.selection.end.coerceIn(0, textLen)
                    val lineIndex = try {
                        layout.getLineForOffset(cursorOffset)
                    } catch (_: Exception) {
                        0
                    }
                    val lineTop = try { layout.getLineTop(lineIndex) } catch (_: Exception) { 0f }
                    val lineBottom = try { layout.getLineBottom(lineIndex) } catch (_: Exception) { 0f }
                    val cursorLineCenterInTf = (lineTop + lineBottom) / 2f

                    val cursorPositionInVp = try {
                        vpCoords.localPositionOf(tfCoords, Offset(0f, cursorLineCenterInTf))
                    } catch (_: Exception) {
                        return@LaunchedEffect
                    }
                    val currentCursorYOnScreen = cursorPositionInVp.y
                    val viewportHeightPx = vpCoords.size.height.toFloat()
                    if (viewportHeightPx <= 0f) return@LaunchedEffect

                    val usableHeightPx = (viewportHeightPx - bottomControlsHeightPx).coerceAtLeast(100f)
                    val targetCenterY = usableHeightPx / 2f
                    val diff = currentCursorYOnScreen - targetCenterY

                    if (abs(diff) > 8f) {
                        val targetScroll = (scrollState.value + diff).roundToInt()
                            .coerceIn(0, scrollState.maxValue)
                        if (targetScroll != scrollState.value) {
                            scrollState.animateScrollTo(
                                value = targetScroll,
                                animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing)
                            )
                        }
                    }
                }

                val isRecordingState = dictationState !is DictationState.Idle
                val railScale = floatingLayoutSettings.railScale.coerceIn(0.5f, 1.5f)
                val railClearance = (48 * railScale).dp + 12.dp
                val isRailLeft = floatingLayoutSettings.railSide.uppercase() == "LEFT"

                val editorStartPad = marginDp.dp + if (floatingLayoutSettings.useSideRail && floatingLayoutSettings.keepTextClearOfRail && isRailLeft && !isReadingMode) railClearance else 0.dp
                val editorEndPad = marginDp.dp + if (floatingLayoutSettings.useSideRail && floatingLayoutSettings.keepTextClearOfRail && !isRailLeft && !isReadingMode) railClearance else 0.dp

                val maxBottomRowHeight = maxOf(40.dp * floatingLayoutSettings.formatBarScale, 40.dp * floatingLayoutSettings.toggleScale, 48.dp * railScale)
                val maxBottomOffset = maxOf(floatingLayoutSettings.railBottomOffsetDp.dp, floatingLayoutSettings.toggleBottomOffsetDp.dp, floatingLayoutSettings.formatBarBottomOffsetDp.dp)
                val waveHeight = if (isRecordingState && floatingLayoutSettings.showWaveform) (36.dp * floatingLayoutSettings.waveformScale + 8.dp) else 0.dp
                val reservedControlsHeight = if (floatingLayoutSettings.useSideRail && !isReadingMode) {
                    maxBottomRowHeight + maxBottomOffset + waveHeight + 20.dp
                } else {
                    0.dp
                }

                val animatedReservedControlsHeight by androidx.compose.animation.core.animateDpAsState(
                    targetValue = reservedControlsHeight,
                    animationSpec = tween(durationMillis = 200),
                    label = "reserved_controls_height"
                )

                // Editor takes all space
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (!isReadingMode) {
                                Modifier.horizontalSwipeNavigation(
                                    enabled = isEditorActive && !isAnyDialogOpen,
                                    allowSwipeLeft = true,  // right-to-left: opens Settings
                                    allowSwipeRight = true, // left-to-right: opens Calendar
                                    onSwipeLeft = {
                                        keyboardController?.hide()
                                        focusManager.clearFocus(force = true)
                                        viewModel.navigateTo("SETTINGS")
                                    },
                                    onSwipeRight = {
                                        keyboardController?.hide()
                                        focusManager.clearFocus(force = true)
                                        viewModel.openDailyJournalManager()
                                    }
                                )
                            } else Modifier
                        )
                        .verticalScroll(scrollState)
                        .padding(start = editorStartPad, end = editorEndPad, top = 12.dp, bottom = 12.dp)
                        .then(
                            if (maxWidthDp > 0) Modifier.widthIn(max = maxWidthDp.dp).align(Alignment.TopCenter)
                            else Modifier
                        )
                ) {
                    if (isReadingMode) {
                        if (markdownSettings.markdownEnabled) {
                            com.example.markdown.MarkdownRenderer(
                                text = textFieldValue.text,
                                settings = markdownSettings,
                                baseTextStyle = TextStyle(
                                    fontFamily = fontFam,
                                    fontSize = fontSize.sp,
                                    lineHeight = (fontSize * lineSpacing).sp,
                                    letterSpacing = letterSpacing.sp,
                                    textAlign = textAlignValue,
                                    color = MaterialTheme.colorScheme.onBackground
                                ),
                                onTextChange = { updatedText ->
                                    viewModel.updateTextFieldValue(
                                        TextFieldValue(
                                            text = updatedText,
                                            selection = TextRange(updatedText.length)
                                        ),
                                        isUserTyping = true
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("reading_mode_text")
                            )
                        } else {
                            SelectionContainer {
                                Text(
                                    text = textFieldValue.text.ifEmpty { "Empty note" },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("reading_mode_text"),
                                    style = TextStyle(
                                        fontFamily = fontFam,
                                        fontSize = fontSize.sp,
                                        lineHeight = (fontSize * lineSpacing).sp,
                                        letterSpacing = letterSpacing.sp,
                                        textAlign = textAlignValue,
                                        color = if (textFieldValue.text.isEmpty()) {
                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                        } else {
                                            MaterialTheme.colorScheme.onBackground
                                        }
                                    )
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(bottomSpacerHeight))
                    } else {
                        val defaultKeyboardController = LocalSoftwareKeyboardController.current
                        val customKeyboardController = remember(userWantsBuiltIn, defaultKeyboardController) {
                            object : SoftwareKeyboardController {
                                override fun show() {
                                    if (!userWantsBuiltIn) {
                                        defaultKeyboardController?.show()
                                    }
                                }
                                override fun hide() {
                                    defaultKeyboardController?.hide()
                                }
                            }
                        }

                        // Main Editable Text Field
                        val markdownVisualTransformation = com.example.markdown.rememberMarkdownVisualTransformation(
                            settings = markdownSettings,
                            baseFontSize = fontSize
                        )

                        key(userWantsBuiltIn) {
                            CompositionLocalProvider(
                                LocalSoftwareKeyboardController provides customKeyboardController
                            ) {
                                InterceptPlatformTextInput(
                                    interceptor = { request, nextHandler ->
                                        if (userWantsBuiltIn) {
                                            // Custom keyboard mode: prevent system IME from opening while keeping
                                            // text field editable with a visible, blinking cursor and no popup flickering
                                            awaitCancellation()
                                        } else {
                                            // System keyboard mode: pass through directly to Android platform IME
                                            nextHandler.startInputMethod(request)
                                        }
                                    }
                                ) {
                                    BasicTextField(
                                        value = textFieldValue,
                                        onValueChange = { newValue ->
                                            val processed = if (markdownSettings.markdownEnabled && markdownSettings.autoContinueLists) {
                                                com.example.markdown.MarkdownListAutoContinuer.handleValueChange(
                                                    oldValue = textFieldValue,
                                                    newValue = newValue
                                                )
                                            } else {
                                                newValue
                                            }
                                            viewModel.updateTextFieldValue(processed)
                                        },
                                        visualTransformation = markdownVisualTransformation,
                                        onTextLayout = { result ->
                                            textLayoutResult = result
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .defaultMinSize(minHeight = 240.dp)
                                            .onGloballyPositioned { coords ->
                                                textFieldCoordinates = coords
                                            }
                                            .onFocusChanged { focusState ->
                                                isTextFieldFocused = focusState.isFocused
                                            }
                                            .focusRequester(focusRequester)
                                            .pointerInput(Unit) {
                                                awaitEachGesture {
                                                    val down = awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
                                                    val startPos = down.position
                                                    val startTime = System.currentTimeMillis()
                                                    var isTap = true
                                                    while (true) {
                                                        val event = awaitPointerEvent(pass = PointerEventPass.Final)
                                                        val change = event.changes.find { it.id == down.id }
                                                        if (change == null) {
                                                            isTap = false
                                                            break
                                                        }
                                                        if ((change.position - startPos).getDistance() > 18f) {
                                                            isTap = false
                                                        }
                                                        if (!change.pressed) {
                                                            val duration = System.currentTimeMillis() - startTime
                                                            if (isTap && duration < 500) {
                                                                centerCursorTrigger++
                                                            }
                                                            break
                                                        }
                                                    }
                                                }
                                            }
                                            .testTag("editor_text_input"),
                                        textStyle = TextStyle(
                                            fontFamily = fontFam,
                                            fontSize = fontSize.sp,
                                            lineHeight = (fontSize * lineSpacing).sp,
                                            letterSpacing = letterSpacing.sp,
                                            textAlign = textAlignValue,
                                            color = MaterialTheme.colorScheme.onBackground
                                        ),
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        decorationBox = { innerTextField ->
                                            Box(modifier = Modifier.fillMaxWidth()) {
                                                if (textFieldValue.text.isEmpty() && partialText.isEmpty()) {
                                                    Text(
                                                        text = "Start typing or tap the mic to speak...",
                                                        style = TextStyle(
                                                            fontFamily = fontFam,
                                                            fontSize = fontSize.sp,
                                                            lineHeight = (fontSize * lineSpacing).sp,
                                                            letterSpacing = letterSpacing.sp,
                                                            textAlign = textAlignValue,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                                        )
                                                    )
                                                }
                                                innerTextField()
                                            }
                                        }
                                    )
                                }
                            }
                        }


                        // Blank space at the end of the note is clickable to place cursor at the end and activate editing
                        val bottomSpacerHeight = remember(viewportMaxHeight) {
                            (viewportMaxHeight * 0.65f).coerceAtLeast(200.dp)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(bottomSpacerHeight + animatedReservedControlsHeight)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    val textLen = textFieldValue.text.length
                                    viewModel.updateTextFieldValue(
                                        textFieldValue.copy(selection = TextRange(textLen))
                                    )
                                    try { focusRequester.requestFocus() } catch (_: Exception) {}
                                    if (!userWantsBuiltIn) {
                                        keyboardController?.show()
                                        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                                        val activity = context as? Activity
                                        val view = activity?.currentFocus ?: activity?.window?.decorView
                                        if (view != null) {
                                            imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                                        }
                                    } else {
                                        keyboardController?.hide()
                                    }
                                    centerCursorTrigger++
                                }
                        )
                    }
                }

                if (isReadingMode) {
                    val navBtnSize = floatingLayoutSettings.readingNavButtonSizeDp.dp
                    val navIconSize = (floatingLayoutSettings.readingNavButtonSizeDp * 20f / 44f).dp
                    val navSpacing = (floatingLayoutSettings.readingNavButtonSizeDp * 18f / 44f).coerceIn(10f, 24f).dp



                    // Floating Navigation Cluster in Reading Mode: Previous Note, Mode Toggle, Next Note, Exit
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.navigationBars)
                            .padding(bottom = floatingLayoutSettings.readingNavBottomOffsetDp.dp),
                        horizontalArrangement = Arrangement.spacedBy(navSpacing),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Left floating button: Quickly open previous available note from earlier date
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(
                                alpha = if (hasPrevJournalEntry) 0.72f else 0.35f
                            ),
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.onSurface.copy(
                                    alpha = if (hasPrevJournalEntry) 0.12f else 0.05f
                                )
                            ),
                            shadowElevation = if (hasPrevJournalEntry) 4.dp else 0.dp,
                            modifier = Modifier.size(navBtnSize)
                        ) {
                            IconButton(
                                onClick = {
                                    if (hasPrevJournalEntry) {
                                        viewModel.navigateToPreviousJournalEntry()
                                    }
                                },
                                enabled = hasPrevJournalEntry,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("previous_note_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Previous Note",
                                    tint = MaterialTheme.colorScheme.onSurface.copy(
                                        alpha = if (hasPrevJournalEntry) 0.8f else 0.25f
                                    ),
                                    modifier = Modifier.size(navIconSize)
                                )
                            }
                        }

                        // Center-left button: Toggle between reading and editing mode
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
                            ),
                            shadowElevation = 4.dp,
                            modifier = Modifier.size(navBtnSize)
                        ) {
                            IconButton(
                                onClick = {
                                    viewModel.setReadingMode(false)
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("exit_reading_mode_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.MenuBook,
                                    contentDescription = "Exit Reading Mode",
                                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                                    modifier = Modifier.size(navIconSize)
                                )
                            }
                        }

                        // Center-right floating button: Quickly open next available note from later date
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(
                                alpha = if (hasNextJournalEntry) 0.72f else 0.35f
                            ),
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.onSurface.copy(
                                    alpha = if (hasNextJournalEntry) 0.12f else 0.05f
                                )
                            ),
                            shadowElevation = if (hasNextJournalEntry) 4.dp else 0.dp,
                            modifier = Modifier.size(navBtnSize)
                        ) {
                            IconButton(
                                onClick = {
                                    if (hasNextJournalEntry) {
                                        viewModel.navigateToNextJournalEntry()
                                    }
                                },
                                enabled = hasNextJournalEntry,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("next_note_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = "Next Note",
                                    tint = MaterialTheme.colorScheme.onSurface.copy(
                                        alpha = if (hasNextJournalEntry) 0.8f else 0.25f
                                    ),
                                    modifier = Modifier.size(navIconSize)
                                )
                            }
                        }

                        // Most right floating button: Immediately close app
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
                            ),
                            shadowElevation = 4.dp,
                            modifier = Modifier.size(navBtnSize)
                        ) {
                            IconButton(
                                onClick = {
                                    exitApp()
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("exit_app_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                                    contentDescription = "Exit",
                                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                                    modifier = Modifier.size(navIconSize)
                                )
                            }
                        }
                    }
                } else {
                    val isKeyboardOpen = builtInKeyboardVisible || isImeVisible

                    if (floatingLayoutSettings.useSideRail) {
                        EditorSideRailLayout(
                            settings = floatingLayoutSettings,
                            dictationState = dictationState,
                            dictationMode = currentDictationMode,
                            audioLevelRms = audioLevelRms,
                            canUndo = canUndo,
                            canRedo = canRedo,
                            onUndoClick = { viewModel.undo() },
                            onRedoClick = { viewModel.redo() },
                            onCopyClick = {
                                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                val clip = android.content.ClipData.newPlainText("KothaPad Note", textFieldValue.text)
                                clipboard.setPrimaryClip(clip)
                                scope.launch {
                                    snackbarHostState.showSnackbar("Note text copied to clipboard")
                                }
                            },
                            onMicClick = { viewModel.toggleDictation() },
                            onMicLongClick = { },
                            onModeSelect = { mode -> viewModel.setDictationMode(mode) },
                            onPushToTalkPress = { isPressed -> viewModel.onPushToTalkPress(isPressed) },
                            onReadingModeClick = { viewModel.setReadingMode(true) },
                            markdownSettings = markdownSettings,
                            onFormatBarAction = { buttonId ->
                                val newTfv = com.example.markdown.MarkdownActions.applyActionById(buttonId, textFieldValue)
                                viewModel.updateTextFieldValue(newTfv, isUserTyping = true)
                            },
                            isTextFieldFocused = isTextFieldFocused,
                            isKeyboardOpen = isKeyboardOpen,
                            micButtonColor = micButtonColor,
                            dictationAnimationStyle = dictationAnimationStyle,
                            hapticsLevel = hapticsLevel,
                            voiceJournalState = voiceJournalState,
                            voiceJournalAudioLevelRms = voiceJournalAudioLevelRms,
                            onVoiceJournalClick = { viewModel.toggleVoiceJournalRecording() },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .onGloballyPositioned { coords ->
                                    bottomControlsHeightPx = coords.size.height.toFloat()
                                }
                        )
                    } else {
                        val isRecording = dictationState !is DictationState.Idle
                        val showFormatBar = markdownSettings.markdownEnabled &&
                                markdownSettings.formatBarEnabled &&
                                (floatingLayoutSettings.formatBarVisibleWithoutCursor || (isTextFieldFocused && isKeyboardOpen)) &&
                                (floatingLayoutSettings.formatBarVisibleDuringDictation || !isRecording)

                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .onGloballyPositioned { coords ->
                                    bottomControlsHeightPx = coords.size.height.toFloat()
                                },
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (showFormatBar) {
                                com.example.markdown.MarkdownFormatBar(
                                    enabledButtonIds = markdownSettings.formatBarButtons,
                                    onAction = { buttonId ->
                                        val newTfv = com.example.markdown.MarkdownActions.applyActionById(buttonId, textFieldValue)
                                        viewModel.updateTextFieldValue(newTfv, isUserTyping = true)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 2.dp)
                                )
                            }

                            // Bottom Floating Cluster
                            EditorFloatingCluster(
                                canUndo = canUndo,
                                canRedo = canRedo,
                                dictationState = dictationState,
                                dictationMode = currentDictationMode,
                                audioLevelRms = audioLevelRms,
                                onUndoClick = { viewModel.undo() },
                                onRedoClick = { viewModel.redo() },
                                onCopyClick = {
                                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    val clip = android.content.ClipData.newPlainText("KothaPad Note", textFieldValue.text)
                                    clipboard.setPrimaryClip(clip)
                                    scope.launch {
                                        snackbarHostState.showSnackbar("Note text copied to clipboard")
                                    }
                                },
                                onMicClick = { viewModel.toggleDictation() },
                                onMicLongClick = { },
                                onModeSelect = { mode -> viewModel.setDictationMode(mode) },
                                onPushToTalkPress = { isPressed -> viewModel.onPushToTalkPress(isPressed) },
                                onReadingModeClick = { viewModel.setReadingMode(true) },
                                modifier = Modifier.fillMaxWidth(),
                                micButtonSize = micButtonSize,
                                micButtonShape = micButtonShape,
                                micButtonColor = micButtonColor,
                                micButtonPosition = micButtonPosition,
                                micButtonOffsetY = micButtonOffsetY,
                                dictationAnimationStyle = dictationAnimationStyle,
                                hapticsLevel = hapticsLevel,
                                voiceJournalState = voiceJournalState,
                                voiceJournalAudioLevelRms = voiceJournalAudioLevelRms,
                                onVoiceJournalClick = { viewModel.toggleVoiceJournalRecording() }
                            )
                        }
                    }
                }

                // CONTINUOUS FLOATING LIVE TEXT OVERLAY FOR VOICE TYPING
                val isVoiceTypingActive = dictationState !is DictationState.Idle
                AnimatedVisibility(
                    visible = isVoiceTypingActive && !isReadingMode,
                    enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 3 },
                    exit = fadeOut(tween(180)) + slideOutVertically(tween(180)) { it / 3 },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            bottom = if (floatingLayoutSettings.useSideRail) {
                                animatedReservedControlsHeight.coerceAtLeast(64.dp) + 8.dp
                            } else {
                                (80 + micButtonOffsetY.coerceAtLeast(0)).dp
                            }
                        )
                ) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.95f),
                        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                        shadowElevation = 8.dp,
                        modifier = Modifier
                            .widthIn(min = 120.dp, max = 560.dp)
                            .testTag("interim_speech_text")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val infiniteTransition = rememberInfiniteTransition(label = "speech_overlay_pulse")
                            val pulseAlpha by infiniteTransition.animateFloat(
                                initialValue = 0.4f,
                                targetValue = 1.0f,
                                animationSpec = infiniteRepeatable(
                                    animation = tween(800, easing = FastOutSlowInEasing),
                                    repeatMode = RepeatMode.Reverse
                                ),
                                label = "pulse_alpha"
                            )

                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (dictationState is DictationState.Paused) MicPausedAmber
                                        else MaterialTheme.colorScheme.primary.copy(alpha = if (partialText.isNotBlank()) 1.0f else pulseAlpha)
                                    )
                            )

                            Text(
                                text = if (partialText.isNotBlank()) {
                                    partialText
                                } else when (dictationState) {
                                    is DictationState.Paused -> "Dictation paused"
                                    is DictationState.Starting, is DictationState.Restarting -> "Listening..."
                                    is DictationState.Listening -> "Listening... speak now"
                                    is DictationState.Error -> "Reconnecting..."
                                    else -> "Listening..."
                                },
                                style = TextStyle(
                                    fontFamily = fontFam,
                                    fontSize = 15.sp,
                                    fontStyle = if (partialText.isBlank()) FontStyle.Italic else FontStyle.Normal,
                                    fontWeight = if (partialText.isNotBlank()) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (partialText.isNotBlank()) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                                    }
                                ),
                                maxLines = 4,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // INLINE BATCH VOICE JOURNAL STATUS BANNER
                val showVjBanner = voiceJournalState !is com.example.engine.voicejournal.VoiceJournalState.Idle &&
                    (!isReadingMode ||
                        voiceJournalState is com.example.engine.voicejournal.VoiceJournalState.Error ||
                        voiceJournalState is com.example.engine.voicejournal.VoiceJournalState.QueuedOffline)
                AnimatedVisibility(
                    visible = showVjBanner,
                    enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 3 },
                    exit = fadeOut(tween(180)) + slideOutVertically(tween(180)) { it / 3 },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            bottom = if (floatingLayoutSettings.useSideRail) {
                                animatedReservedControlsHeight.coerceAtLeast(64.dp) + 8.dp
                            } else {
                                (80 + micButtonOffsetY.coerceAtLeast(0)).dp
                            }
                        )
                ) {
                    VoiceJournalStatusBanner(
                        state = voiceJournalState,
                        onPauseClick = { viewModel.pauseVoiceJournalRecording() },
                        onResumeClick = { viewModel.resumeVoiceJournalRecording() },
                        onFinishClick = { viewModel.finishVoiceJournalAndTranscribe() },
                        onCancelClick = { viewModel.cancelVoiceJournal() },
                        onRetryCachedAudio = { path -> viewModel.retryVoiceJournalCachedAudio(path) },
                        onOpenSettings = {
                            viewModel.dismissVoiceJournalBanner()
                            viewModel.navigateTo("SETTINGS")
                        },
                        onDismiss = { viewModel.dismissVoiceJournalBanner() }
                    )
                }
            }
        }


    }

    // Dialogs & Sheets
    if (showRenameDialog) {
        RenameNoteDialog(
            initialTitle = currentNote?.title ?: "",
            onConfirm = { newTitle -> viewModel.renameCurrentNote(newTitle) },
            onDismiss = { viewModel.showRenameDialog.value = false }
        )
    }

    if (showLanguagePicker) {
        LanguagePickerDialog(
            currentLanguageCode = activeLanguage,
            favoriteLanguages = favoriteLanguages,
            onSelectLanguage = { code -> viewModel.setNoteLanguage(code) },
            onToggleFavorite = { code -> viewModel.toggleFavoriteLanguage(code) },
            onDismiss = { viewModel.showLanguagePicker.value = false }
        )
    }

    if (showStyleSheet) {
        StyleSheetBottomSheet(
            fontSize = fontSize,
            lineSpacing = lineSpacing,
            fontFamilyOption = fontFamilyOption,
            currentHighlightHex = currentNote?.highlightColor,
            onFontSizeChange = { viewModel.setFontSize(it) },
            onLineSpacingChange = { viewModel.setLineSpacing(it) },
            onFontFamilyChange = { viewModel.setFontFamily(it) },
            onHighlightChange = { viewModel.setNoteHighlight(it) },
            onDismiss = { viewModel.showStyleSheet.value = false }
        )
    }

    if (showTemplatesSheet) {
        TemplatesBottomSheet(
            templates = allStamps,
            onSelectTemplate = { template ->
                viewModel.insertTemplate(template)
            },
            onSaveTemplate = { updated ->
                viewModel.saveTemplate(updated)
            },
            onDeleteTemplate = { deleted ->
                viewModel.deleteTemplate(deleted)
            },
            onPinTemplate = { template ->
                viewModel.togglePinTemplate(template)
            },
            onReorderTemplates = { reordered ->
                viewModel.reorderTemplates(reordered)
            },
            onDismiss = { viewModel.showTemplatesSheet.value = false }
        )
    }

    if (showVoiceModelPicker) {
        com.example.ui.dialogs.VoiceModelPickerSheet(
            selectedEngine = voiceJournalSelectedEngine,
            readinessMap = voiceJournalReadinessMap,
            onSelectEngine = { engine -> viewModel.selectVoiceJournalEngine(engine) },
            onOpenSettings = { viewModel.navigateTo("SETTINGS") },
            onDismiss = { viewModel.showVoiceModelPicker.value = false }
        )
    }

    editingKey?.let { keyToEdit ->
        val currentLayoutForEdit = if (activeKeyboardIndex == 1) keyboardLayout2 else keyboardLayout
        val editKeysCount = currentLayoutForEdit.rows.sumOf { r -> r.keys.count { it.actionType == com.example.data.model.KeyActionType.TOGGLE_EDIT_MODE } }
        val isMandatory = (keyToEdit.actionType == com.example.data.model.KeyActionType.TOGGLE_EDIT_MODE && editKeysCount <= 1)

        EditKeyDialog(
            key = keyToEdit,
            isMandatoryEditKey = isMandatory,
            onSaveKey = { updated ->
                viewModel.updateKeyInLayout(updated)
                viewModel.editingKey.value = null
            },
            onResetKey = {
                viewModel.resetKeyToDefault(keyToEdit)
                viewModel.editingKey.value = null
            },
            onDismiss = { viewModel.editingKey.value = null }
        )
    }

    if (!onboardingCompleted) {
        OnboardingDialog(
            selectedLanguage = defaultLanguage,
            selectedTheme = viewModel.appTheme.collectAsState().value,
            onLanguageChange = { viewModel.setDefaultLanguagePref(it) },
            onThemeChange = { viewModel.setAppThemePref(it) },
            onCompleteOnboarding = { viewModel.completeOnboarding() }
        )
    }
}
