package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.data.model.DictationState
import com.example.ui.editor.EditorScreen
import com.example.ui.editor.EditorViewModel
import com.example.ui.settings.SettingsScreen
import com.example.ui.theme.KothaPadTheme

class MainActivity : ComponentActivity() {

    private val viewModel: EditorViewModel by viewModels {
        val app = application as KothaPadApp
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return EditorViewModel(
                    application = app,
                    noteRepository = app.noteRepository,
                    stampRepository = app.stampRepository,
                    spokenCommandRepository = app.spokenCommandRepository,
                    preferencesManager = app.preferencesManager,
                    speechSupervisor = app.speechSupervisor
                ) as T
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        handleNotificationIntent(intent)

        setContent {
            val appTheme by viewModel.appTheme.collectAsState()
            val customPrimary by viewModel.customPrimaryColor.collectAsState()
            val customBg by viewModel.customBackgroundColor.collectAsState()
            val customSurface by viewModel.customSurfaceColor.collectAsState()
            val customText by viewModel.customTextColor.collectAsState()
            val customSecondary by viewModel.customSecondaryColor.collectAsState()
            val cornerRadiusDp by viewModel.cornerRadiusDp.collectAsState()
            val currentScreen by viewModel.currentScreen.collectAsState()
            val showRenameDialog by viewModel.showRenameDialog.collectAsState()
            val showLanguagePicker by viewModel.showLanguagePicker.collectAsState()
            val showStyleSheet by viewModel.showStyleSheet.collectAsState()
            val showTemplatesSheet by viewModel.showTemplatesSheet.collectAsState()
            val allStamps by viewModel.allStamps.collectAsState()
            val editingKey by viewModel.editingKey.collectAsState()
            val userWantsBuiltIn by viewModel.userWantsBuiltInKeyboard.collectAsState()
            val dictationState by viewModel.dictationState.collectAsState()
            val voiceJournalState by viewModel.voiceJournalState.collectAsState()
            val refinementState by viewModel.refinementState.collectAsState()
            val showVoiceModelPicker by viewModel.showVoiceModelPicker.collectAsState()
            val onboardingCompleted by viewModel.onboardingCompletedPref.collectAsState()
            val isReadingMode by viewModel.isReadingMode.collectAsState()
            val showFinishSetupDialog by viewModel.showFinishSetupDialog.collectAsState()

            val density = LocalDensity.current
            val imeInsets = WindowInsets.ime
            val isImeVisible = remember(density, imeInsets) {
                androidx.compose.runtime.derivedStateOf { imeInsets.getBottom(density) > 0 }
            }.value

            var lastBackPressTime by remember { mutableStateOf(0L) }

            // Centralized Back Navigation Hierarchy
            // Priority 1: System keyboard open -> Do NOT intercept, let default behavior dismiss keyboard
            BackHandler(enabled = !isImeVisible || isReadingMode || currentScreen != "EDITOR") {
                when {
                    // Priority 2: Dialog, bottom sheet, popup, or key customization open -> close it
                    editingKey != null -> {
                        viewModel.editingKey.value = null
                    }
                    showRenameDialog -> {
                        viewModel.showRenameDialog.value = false
                    }
                    showLanguagePicker -> {
                        viewModel.showLanguagePicker.value = false
                    }
                    showStyleSheet -> {
                        viewModel.showStyleSheet.value = false
                    }
                    showTemplatesSheet -> {
                        viewModel.showTemplatesSheet.value = false
                    }
                    showVoiceModelPicker -> {
                        viewModel.showVoiceModelPicker.value = false
                    }
                    !onboardingCompleted -> {
                        viewModel.completeOnboarding()
                    }

                    currentScreen == "MARKDOWN_SETTINGS" -> {
                        viewModel.navigateTo("SETTINGS")
                    }

                    currentScreen == "AUTO_BACKUP_RESTORE" -> {
                        viewModel.navigateTo("SETTINGS")
                    }

                    currentScreen == "DAILY_JOURNAL_MANAGER" -> {
                        viewModel.onBackFromDailyJournalManager()
                    }

                    // Priority 4: Settings screen or any sub-screen open -> return to editor (preserves reading/editing mode)
                    currentScreen != "EDITOR" -> {
                        viewModel.navigateTo("EDITOR")
                    }

                    // Priority 6: Recording/dictation or batch voice journal active -> do NOT stop or exit, show toast
                    dictationState !is DictationState.Idle -> {
                        Toast.makeText(this@MainActivity, "Recording in progress. Tap mic to pause or stop.", Toast.LENGTH_SHORT).show()
                    }
                    voiceJournalState is com.example.engine.voicejournal.VoiceJournalState.Recording ||
                        voiceJournalState is com.example.engine.voicejournal.VoiceJournalState.Paused ||
                        voiceJournalState is com.example.engine.voicejournal.VoiceJournalState.Trimming ||
                        voiceJournalState is com.example.engine.voicejournal.VoiceJournalState.Transcribing -> {
                        Toast.makeText(this@MainActivity, "Voice journal in progress. Pause, stop, or cancel first.", Toast.LENGTH_SHORT).show()
                    }
                    refinementState is com.example.engine.voicejournal.gemini.RefinementState.Refining -> {
                        viewModel.cancelRefinement()
                        Toast.makeText(this@MainActivity, "Refinement cancelled.", Toast.LENGTH_SHORT).show()
                    }

                    // Priority 7: Editing mode active -> Switch to Reading mode (primary workspace)
                    !isReadingMode -> {
                        viewModel.setReadingMode(true)
                    }

                    // Priority 8: Reading mode active (final workspace screen before app exit) -> exit confirmation (toast within 2s)
                    else -> {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressTime < 2000L) {
                            viewModel.flushAutoSave()
                            com.example.notification.ReminderScheduler.updatePersistentNotification(this@MainActivity, false)
                            finishAffinity()
                        } else {
                            lastBackPressTime = now
                            Toast.makeText(this@MainActivity, "Press back again to exit", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            // Keyboard or action Exit App event handler
            LaunchedEffect(Unit) {
                viewModel.exitAppEvent.collect {
                    viewModel.flushAutoSave()
                    com.example.notification.ReminderScheduler.updatePersistentNotification(this@MainActivity, false)
                    finishAffinity()
                }
            }

            // Centralized Immersive Mode: strictly limited to Reading Mode in EditorScreen
            // System navigation bar is automatically shown on all other screens (Settings, Calendar) and editing mode
            val shouldBeImmersive = currentScreen == "EDITOR" && isReadingMode
            LaunchedEffect(shouldBeImmersive) {
                applyImmersiveMode(shouldBeImmersive)
            }
            DisposableEffect(shouldBeImmersive) {
                applyImmersiveMode(shouldBeImmersive)
                onDispose {
                    applyImmersiveMode(false)
                }
            }

            KothaPadTheme(
                themeSetting = appTheme,
                customPrimary = androidx.compose.ui.graphics.Color(customPrimary),
                customBackground = androidx.compose.ui.graphics.Color(customBg),
                customSurface = androidx.compose.ui.graphics.Color(customSurface),
                customText = androidx.compose.ui.graphics.Color(customText),
                customSecondary = androidx.compose.ui.graphics.Color(customSecondary),
                cornerRadiusDp = cornerRadiusDp
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        // Main Editor Screen is kept alive underneath to preserve note and edit state
                        EditorScreen(viewModel = viewModel)

                            AnimatedVisibility(
                                visible = currentScreen == "SETTINGS",
                                enter = slideInHorizontally(tween(200, easing = FastOutSlowInEasing)) { it } + fadeIn(tween(160)),
                                exit = slideOutHorizontally(tween(180, easing = FastOutSlowInEasing)) { it } + fadeOut(tween(140))
                            ) {
                                com.example.ui.settings.SettingsScreenHost(
                                    viewModel = viewModel,
                                    appTheme = appTheme,
                                    customPrimary = customPrimary,
                                    customBg = customBg,
                                    customSurface = customSurface,
                                    customText = customText,
                                    customSecondary = customSecondary,
                                    cornerRadiusDp = cornerRadiusDp
                                )
                            }

                            AnimatedVisibility(
                                visible = currentScreen == "MARKDOWN_SETTINGS",
                                enter = slideInHorizontally(tween(200, easing = FastOutSlowInEasing)) { it } + fadeIn(tween(160)),
                                exit = slideOutHorizontally(tween(180, easing = FastOutSlowInEasing)) { it } + fadeOut(tween(140))
                            ) {
                                val markdownSettings by viewModel.markdownSettings.collectAsState()
                                com.example.markdown.MarkdownSettingsScreen(
                                    settings = markdownSettings,
                                    onUpdateSettings = { viewModel.updateMarkdownSettings(it) },
                                    onResetToDefaults = { viewModel.resetMarkdownSettingsToDefault() },
                                    onBackClick = { viewModel.navigateTo("SETTINGS") }
                                )
                            }

                            AnimatedVisibility(
                                visible = currentScreen == "AUTO_BACKUP_RESTORE",
                                enter = slideInHorizontally(tween(200, easing = FastOutSlowInEasing)) { it } + fadeIn(tween(160)),
                                exit = slideOutHorizontally(tween(180, easing = FastOutSlowInEasing)) { it } + fadeOut(tween(140))
                            ) {
                                com.example.ui.settings.AutoBackupRestoreScreen(
                                    onBackClick = { viewModel.navigateTo("SETTINGS") },
                                    onRestoreBackupFile = { backup, cb ->
                                        viewModel.restoreAutoBackupFile(backup, cb)
                                    }
                                )
                            }

                            AnimatedVisibility(
                                visible = currentScreen == "DAILY_JOURNAL_MANAGER",
                                enter = slideInHorizontally(tween(200, easing = FastOutSlowInEasing)) { -it } + fadeIn(tween(160)),
                                exit = slideOutHorizontally(tween(180, easing = FastOutSlowInEasing)) { -it } + fadeOut(tween(140))
                            ) {
                                val allNotes by viewModel.allNotes.collectAsState()
                                val currentJournalDate = viewModel.getCurrentJournalDate()
                                com.example.ui.notes.DailyJournalManagerScreen(
                                    allNotes = allNotes,
                                    selectedDate = currentJournalDate,
                                    onDateClick = { date ->
                                        viewModel.handleDailyJournalDateTap(date)
                                    },
                                    onTodayPlusClick = {
                                        viewModel.handleDailyJournalTodayFabClick()
                                    },
                                    onBackClick = {
                                        viewModel.onBackFromDailyJournalManager()
                                    }
                                )
                            }

                        if (showFinishSetupDialog) {
                            com.example.ui.dialogs.FinishSetupDialog(
                                onDismiss = { viewModel.showFinishSetupDialog.value = false }
                            )
                        }

                        // Floating Notification Overlay Banner with dedicated PLUS (+) button
                        val activeFloatingReminder by viewModel.activeFloatingReminder.collectAsState()
                        val floatingConfig by viewModel.floatingNotificationConfig.collectAsState()

                        AnimatedVisibility(
                            visible = activeFloatingReminder != null,
                            enter = slideInVertically(tween(250, easing = FastOutSlowInEasing)) { -it } + fadeIn(tween(200)),
                            exit = slideOutVertically(tween(200, easing = FastOutSlowInEasing)) { -it } + fadeOut(tween(150))
                        ) {
                            com.example.ui.editor.FloatingNotificationBanner(
                                reminder = activeFloatingReminder,
                                config = floatingConfig,
                                onTodayPlusClick = {
                                    viewModel.dismissFloatingReminder()
                                    viewModel.handleDailyJournalTodayFabClick()
                                },
                                onDismiss = {
                                    viewModel.dismissFloatingReminder()
                                }
                            )
                        }

                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: android.content.Intent?) {
        if (intent == null) return
        if (intent.action == com.example.notification.ReminderScheduler.ACTION_PLUS_CLICK) {
            viewModel.handleDailyJournalTodayFabClick()
        }
    }

    private fun applyImmersiveMode(immersive: Boolean) {
        val w = window ?: return
        val insetsController = WindowCompat.getInsetsController(w, w.decorView)
        if (immersive) {
            insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.navigationBars())
        } else {
            insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            insetsController.show(WindowInsetsCompat.Type.navigationBars())
        }
    }

    override fun onResume() {
        super.onResume()
        KothaPadApp.isActivityInForeground = true
        com.example.notification.ScreenOverlayManager.removeOverlay()
        viewModel.onAppForegroundStateChanged(true)
        val shouldBeImmersive = viewModel.currentScreen.value == "EDITOR" && viewModel.isReadingMode.value
        applyImmersiveMode(shouldBeImmersive)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val shouldBeImmersive = viewModel.currentScreen.value == "EDITOR" && viewModel.isReadingMode.value
            applyImmersiveMode(shouldBeImmersive)
        }
    }

    override fun onPause() {
        super.onPause()
        KothaPadApp.isActivityInForeground = false
        applyImmersiveMode(false)
        viewModel.onAppForegroundStateChanged(false)
        viewModel.flushAutoSave()
    }

    override fun onStop() {
        super.onStop()
        KothaPadApp.isActivityInForeground = false
        viewModel.onAppForegroundStateChanged(false)
        viewModel.flushAutoSave()
    }

    override fun onDestroy() {
        super.onDestroy()
        (application as? KothaPadApp)?.speechSupervisor?.restoreCrashSafetyMute()
        com.example.notification.ReminderScheduler.updatePersistentNotification(this, false)
    }
}
