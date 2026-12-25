package com.example.ui.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.engine.voicejournal.VoiceJournalCoordinator
import com.example.engine.voicejournal.VoiceJournalState
import com.example.ui.theme.MicErrorRed
import com.example.ui.theme.MicPausedAmber

private val VoiceJournalAccent = Color(0xFF7C4DFF)

@Composable
fun VoiceJournalStatusBanner(
    state: VoiceJournalState,
    onPauseClick: () -> Unit,
    onResumeClick: () -> Unit,
    onFinishClick: () -> Unit,
    onCancelClick: () -> Unit,
    onRetryCachedAudio: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (state is VoiceJournalState.Idle) return

    val borderColor = when (state) {
        is VoiceJournalState.Recording -> VoiceJournalAccent.copy(alpha = 0.7f)
        is VoiceJournalState.Paused -> MicPausedAmber.copy(alpha = 0.8f)
        is VoiceJournalState.Trimming, is VoiceJournalState.Transcribing -> VoiceJournalAccent.copy(alpha = 0.6f)
        is VoiceJournalState.QueuedOffline -> Color(0xFF1976D2).copy(alpha = 0.7f)
        is VoiceJournalState.Error -> MicErrorRed.copy(alpha = 0.8f)
        VoiceJournalState.Idle -> Color.Transparent
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.96f),
        border = BorderStroke(1.25.dp, borderColor),
        shadowElevation = 8.dp,
        modifier = modifier
            .widthIn(min = 220.dp, max = 560.dp)
            .fillMaxWidth()
            .testTag("voice_journal_status_banner")
    ) {
        when (state) {
            is VoiceJournalState.Recording -> {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(VoiceJournalAccent)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Recording • ${VoiceJournalCoordinator.formatElapsed(state.elapsedMs)}",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                        Text(
                            text = "Batch → ${state.engineType.displayName}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onPauseClick,
                        modifier = Modifier.testTag("vj_pause_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Pause,
                            contentDescription = "Pause recording",
                            tint = MicPausedAmber
                        )
                    }
                    IconButton(
                        onClick = onCancelClick,
                        modifier = Modifier.testTag("vj_cancel_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel recording",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FilledTonalIconButton(
                        onClick = onFinishClick,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = VoiceJournalAccent,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.testTag("vj_finish_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Finish and transcribe"
                        )
                    }
                }
            }

            is VoiceJournalState.Paused -> {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(MicPausedAmber)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Paused • ${VoiceJournalCoordinator.formatElapsed(state.elapsedMs)}",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = MicPausedAmber,
                            maxLines = 1
                        )
                        Text(
                            text = "Resume or finish to transcribe with ${state.engineType.shortPillLabel}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onResumeClick,
                        modifier = Modifier.testTag("vj_resume_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = "Resume recording",
                            tint = VoiceJournalAccent
                        )
                    }
                    IconButton(
                        onClick = onCancelClick,
                        modifier = Modifier.testTag("vj_cancel_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel recording",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FilledTonalIconButton(
                        onClick = onFinishClick,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = VoiceJournalAccent,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.testTag("vj_finish_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Finish and transcribe"
                        )
                    }
                }
            }

            is VoiceJournalState.Trimming -> {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.5.dp,
                        color = VoiceJournalAccent
                    )
                    Text(
                        text = "Trimming pauses…",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = onCancelClick,
                        modifier = Modifier.testTag("vj_cancel_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel trimming",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            is VoiceJournalState.Transcribing -> {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val progress = state.progressFraction
                    if (progress != null && progress in 0f..1f) {
                        CircularProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.5.dp,
                            color = VoiceJournalAccent
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.5.dp,
                            color = VoiceJournalAccent
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.statusMessage.ifBlank { "Transcribing with ${state.engineType.displayName}…" },
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (progress != null && progress in 0f..1f) {
                            Text(
                                text = "${(progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    IconButton(
                        onClick = onCancelClick,
                        modifier = Modifier.testTag("vj_cancel_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel transcription",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            is VoiceJournalState.QueuedOffline -> {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.CloudQueue,
                        contentDescription = "Queued offline",
                        tint = Color(0xFF1976D2),
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Queued for retry (${state.pendingCount} pending)",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        state.lastError?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("vj_dismiss_banner_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Dismiss",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            is VoiceJournalState.Error -> {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = "Voice journal error",
                            tint = MicErrorRed,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("vj_dismiss_banner_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss error",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        if (!state.cachedAudioPath.isNullOrBlank()) {
                            TextButton(
                                onClick = { onRetryCachedAudio(state.cachedAudioPath) },
                                modifier = Modifier.testTag("vj_retry_cached_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(" Retry", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (state.message.contains("Settings", ignoreCase = true) ||
                            state.message.contains("API key", ignoreCase = true) ||
                            state.message.contains("model", ignoreCase = true)
                        ) {
                            TextButton(
                                onClick = onOpenSettings,
                                modifier = Modifier.testTag("vj_open_settings_button")
                            ) {
                                Text("Settings", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            VoiceJournalState.Idle -> {}
        }
    }
}
