package com.example.ui.settings

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.example.data.preferences.PreferencesManager

@Composable
fun NoteRefinementSettingsSection(
    refineEnabled: Boolean,
    hasGeminiKey: Boolean,
    refineModelId: String,
    customPrompt: String,
    preserveMarkdown: Boolean,
    onRefineEnabledChange: (Boolean) -> Unit,
    onRefineModelIdChange: (String) -> Unit,
    onCustomPromptChange: (String) -> Unit,
    onPreserveMarkdownChange: (Boolean) -> Unit,
    onResetPromptToDefault: () -> Unit
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var modelIdDraft by rememberSaveable { mutableStateOf(refineModelId) }
    var isModelDirty by rememberSaveable { mutableStateOf(false) }
    var promptDraft by rememberSaveable { mutableStateOf(customPrompt) }
    var isPromptDirty by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(refineModelId) {
        if (!isModelDirty) {
            modelIdDraft = refineModelId
        }
    }
    LaunchedEffect(customPrompt) {
        if (!isPromptDirty) {
            promptDraft = customPrompt
        }
    }

    val badgeColor = if (hasGeminiKey) Color(0xFF2E7D32) else Color(0xFFF57C00)
    val badgeLabel = if (hasGeminiKey) "API Key: Saved" else "API Key: Missing"

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .testTag("ai_note_refinement_card")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // API Key status pill (shares encrypted key saved in Voice Journal Engines above)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Uses your securely saved Gemini API key from Voice Journal Engines above.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp)
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = badgeColor.copy(alpha = 0.14f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(badgeColor)
                        )
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = badgeColor
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

            // Enable Refine Button toggle
            RefinementToggleRow(
                title = "Enable Refine button",
                subtitle = "Show the one-tap sparkle Refine action in the Editor top bar",
                checked = refineEnabled,
                onCheckedChange = onRefineEnabledChange,
                testTag = "refine_enabled_switch"
            )

            // Independent Refinement Model ID field
            OutlinedTextField(
                value = modelIdDraft,
                onValueChange = {
                    modelIdDraft = it
                    isModelDirty = true
                },
                label = { Text("Refinement Model ID") },
                placeholder = { Text(PreferencesManager.DEFAULT_REFINE_GEMINI_MODEL) },
                supportingText = if (isModelDirty) {
                    { Text("Unsaved change — press Done or tap Save Prompt & Settings") }
                } else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = {
                        val trimmedModel = modelIdDraft.trim()
                            .ifEmpty { PreferencesManager.DEFAULT_REFINE_GEMINI_MODEL }
                        modelIdDraft = trimmedModel
                        isModelDirty = false
                        onRefineModelIdChange(trimmedModel)
                        keyboardController?.hide()
                        focusManager.clearFocus()
                        Toast.makeText(context, "Refinement model saved.", Toast.LENGTH_SHORT).show()
                    }
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("refine_model_id_input")
            )

            // Preserve Markdown toggle
            RefinementToggleRow(
                title = "Preserve Markdown formatting",
                subtitle = "Keep # headings, ==highlights==, - [ ] checkboxes, and lists intact",
                checked = preserveMarkdown,
                onCheckedChange = onPreserveMarkdownChange,
                testTag = "refine_preserve_markdown_switch"
            )

            // Spacious custom refinement prompt editor
            OutlinedTextField(
                value = promptDraft,
                onValueChange = {
                    promptDraft = it
                    isPromptDirty = true
                },
                label = { Text("Custom Refinement Prompt") },
                minLines = 5,
                maxLines = 12,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("refine_custom_prompt_input")
            )

            // Action buttons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        val trimmedModel = modelIdDraft.trim()
                            .ifEmpty { PreferencesManager.DEFAULT_REFINE_GEMINI_MODEL }
                        val trimmedPrompt = promptDraft.trim()
                            .ifEmpty { PreferencesManager.DEFAULT_REFINE_PROMPT }
                        modelIdDraft = trimmedModel
                        promptDraft = trimmedPrompt
                        isModelDirty = false
                        isPromptDirty = false
                        onRefineModelIdChange(trimmedModel)
                        onCustomPromptChange(trimmedPrompt)
                        keyboardController?.hide()
                        focusManager.clearFocus()
                        Toast.makeText(context, "Refinement prompt & settings saved.", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.testTag("refine_save_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Save,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Save Prompt & Settings")
                }

                OutlinedButton(
                    onClick = {
                        promptDraft = PreferencesManager.DEFAULT_REFINE_PROMPT
                        isPromptDirty = false
                        onResetPromptToDefault()
                        Toast.makeText(context, "Reset to default refinement prompt.", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.testTag("refine_reset_prompt_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.RestartAlt,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Reset to Default Prompt")
                }
            }

            // Compact privacy notice
            Text(
                text = "Tapping Refine sends the current note text to Google Gemini using your API key.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RefinementToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
