package com.mvrk.vrka

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun SettingsH264Card(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_h264_title),
            subtitle = if (settings.h264CompatibilityMode) {
                stringResource(R.string.desc_h264_enabled)
            } else {
                stringResource(R.string.desc_h264_disabled)
            },
        ) {
            VrkaSwitch(
                checked = settings.h264CompatibilityMode,
                onCheckedChange = { scope.launch { repository.setH264CompatibilityMode(it) } },
            )
        }
        Text(
            stringResource(R.string.desc_h264_helper),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
            color = VrkaTokens.TextTertiary,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
}

@Composable
internal fun SettingsCustomCommandsCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    var showTemplateEditor by remember { mutableStateOf(false) }
    var editingTemplateId by remember { mutableStateOf<String?>(null) }
    var templateName by remember { mutableStateOf("") }
    var templateArgumentText by remember { mutableStateOf("") }
    var templateError by remember { mutableStateOf("") }

    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_custom_commands),
            subtitle = if (settings.customCommandMode) {
                stringResource(R.string.desc_custom_commands_enabled)
            } else {
                stringResource(R.string.desc_custom_commands_disabled)
            },
        ) {
            VrkaSwitch(
                checked = settings.customCommandMode,
                onCheckedChange = { scope.launch { repository.setCustomCommandMode(it) } },
            )
        }
        Text(
            stringResource(R.string.desc_custom_commands_helper),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
            color = VrkaTokens.TextTertiary,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )

        settings.customCommandTemplates.forEach { template ->
            val reviewReason = template.validationError()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { scope.launch { repository.selectCustomCommandTemplate(template.id) } }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = template.id == settings.selectedCustomCommandTemplateId,
                    onClick = { scope.launch { repository.selectCustomCommandTemplate(template.id) } },
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(template.name, style = MaterialTheme.typography.bodyMedium, color = VrkaTokens.TextPrimary)
                    Text(
                        template.arguments.joinToString(" "),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                        color = VrkaTokens.TextTertiary,
                    )
                    if (reviewReason != null) {
                        Text(
                            stringResource(R.string.label_template_needs_review, reviewReason),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VrkaOutlinedButton(
                text = stringResource(R.string.btn_add_template),
                onClick = {
                    editingTemplateId = null
                    templateName = ""
                    templateArgumentText = ""
                    templateError = ""
                    showTemplateEditor = true
                },
                height = 32.dp,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            )
            val selectedTemplate = settings.customCommandTemplates.firstOrNull {
                it.id == settings.selectedCustomCommandTemplateId
            }
            VrkaOutlinedButton(
                text = stringResource(R.string.btn_edit),
                onClick = {
                    selectedTemplate?.let { template ->
                        editingTemplateId = template.id
                        templateName = template.name
                        templateArgumentText = template.arguments.joinToString(" ") { argument ->
                            if (argument.any { it.isWhitespace() }) "\"${argument.replace("\\", "\\\\").replace("\"", "\\\"")}\"" else argument
                        }
                        templateError = template.validationError().orEmpty()
                        showTemplateEditor = true
                    }
                },
                enabled = selectedTemplate != null,
                height = 32.dp,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            )
            VrkaTextButton(
                text = stringResource(R.string.action_delete),
                onClick = {
                    selectedTemplate?.let { template ->
                        scope.launch { repository.deleteCustomCommandTemplate(template.id) }
                    }
                },
                enabled = selectedTemplate != null,
                color = VrkaTokens.Destructive,
            )
        }
    }

    if (showTemplateEditor) {
        AlertDialog(
            onDismissRequest = { showTemplateEditor = false },
            title = {
                Text(
                    if (editingTemplateId == null) {
                        stringResource(R.string.dialog_new_template_title)
                    } else {
                        stringResource(R.string.dialog_edit_template_title)
                    },
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = templateName,
                        onValueChange = { templateName = it.take(80) },
                        label = { Text(stringResource(R.string.label_template_name)) },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = templateArgumentText,
                        onValueChange = { templateArgumentText = it.take(CustomCommandPolicy.MAX_TEMPLATE_CHARS) },
                        label = { Text("yt-dlp arguments") },
                        placeholder = { Text("--no-playlist --embed-metadata") },
                        minLines = 3,
                        maxLines = 7,
                    )
                    if (templateError.isNotBlank()) {
                        Text(templateError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val parsed = runCatching { CustomCommandPolicy.parseArgumentLine(templateArgumentText) }
                    if (parsed.isFailure) {
                        templateError = parsed.exceptionOrNull()?.message.orEmpty()
                    } else {
                        val template = YtDlpCommandTemplate(
                            id = editingTemplateId ?: java.util.UUID.randomUUID().toString(),
                            name = templateName.trim(),
                            arguments = parsed.getOrThrow(),
                        )
                        templateError = CustomCommandPolicy.validateTemplate(template.name, template.arguments).orEmpty()
                        if (templateError.isBlank()) {
                            scope.launch {
                                repository.saveCustomCommandTemplate(template)
                                showTemplateEditor = false
                            }
                        }
                    }
                }) { Text(stringResource(R.string.btn_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showTemplateEditor = false }) { Text(stringResource(R.string.fallback_cancel)) }
            },
        )
    }
}
