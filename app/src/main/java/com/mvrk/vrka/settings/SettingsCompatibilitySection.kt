package com.mvrk.vrka

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsTokens
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun SettingsCustomCommandsGroup(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    var showTemplateEditor by remember { mutableStateOf(false) }
    var editingTemplateId by remember { mutableStateOf<String?>(null) }
    var templateName by remember { mutableStateOf("") }
    var templateArgumentText by remember { mutableStateOf("") }
    var templateError by remember { mutableStateOf("") }

    val selectedTemplate = settings.customCommandTemplates.firstOrNull {
        it.id == settings.selectedCustomCommandTemplateId
    }
    var learnMoreExpanded by remember { mutableStateOf(false) }
    var menuTemplateId by remember { mutableStateOf<String?>(null) }
    val builtInTemplateId = remember { CustomCommandPolicy.starterTemplate().id }

    SettingsSectionLabel(stringResource(R.string.settings_label_custom_commands))

    SettingsGroupCard {
        row {
            SettingsToggleRow(
                title = stringResource(R.string.pref_custom_commands),
                summary = if (settings.customCommandMode) {
                    stringResource(
                        R.string.desc_custom_commands_on_template,
                        selectedTemplate?.name ?: stringResource(R.string.settings_template_none),
                    )
                } else {
                    stringResource(R.string.desc_custom_commands_off)
                },
                checked = settings.customCommandMode,
                highlighted = highlightedSettingId == SettingsRegistry.ID_CUSTOM_COMMAND_MODE,
                onCheckedChange = { enabled ->
                    scope.launch { repository.setCustomCommandMode(enabled) }
                },
            )
        }
        if (settings.customCommandMode) {
            row {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = SettingsTokens.RowStartPadding,
                            end = SettingsTokens.RowEndPadding,
                            top = SettingsTokens.RowVerticalPadding,
                            bottom = SettingsTokens.RowVerticalPadding,
                        ),
                ) {
                    Text(
                        text = stringResource(R.string.custom_commands_helper_short),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                    TextButton(
                        onClick = { learnMoreExpanded = !learnMoreExpanded },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = if (learnMoreExpanded) {
                                stringResource(R.string.custom_commands_learn_less)
                            } else {
                                stringResource(R.string.custom_commands_learn_more)
                            },
                            style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.Purple),
                        )
                    }
                    AnimatedVisibility(visible = learnMoreExpanded) {
                        Text(
                            text = stringResource(R.string.custom_commands_helper_long),
                            style = SettingsTokens.RowSummaryStyle,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                    }
                }
            }
            if (settings.customCommandTemplates.isEmpty()) {
                row {
                    SettingsInfoRow(
                        title = stringResource(R.string.settings_template_none),
                        highlighted = highlightedSettingId == SettingsRegistry.ID_CUSTOM_COMMAND_TEMPLATES,
                    )
                }
            } else {
                settings.customCommandTemplates.forEach { template ->
                    row {
                        val reviewReason = template.validationError()
                        val selected = template.id == settings.selectedCustomCommandTemplateId
                        val canDelete = template.id != builtInTemplateId && !selected
                        SettingsHighlightableRowBox(
                            highlighted = highlightedSettingId == SettingsRegistry.ID_CUSTOM_COMMAND_TEMPLATES && selected,
                            onClick = { scope.launch { repository.selectCustomCommandTemplate(template.id) } },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = null,
                                    colors = RadioButtonDefaults.colors(
                                        selectedColor = SettingsTokens.Purple,
                                        unselectedColor = SettingsTokens.ChevronColor,
                                    ),
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = template.name,
                                        style = SettingsTokens.RowTitleStyle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = template.arguments.joinToString(" "),
                                        style = SettingsTokens.MonoValueStyle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (reviewReason != null) {
                                        Text(
                                            text = stringResource(R.string.label_template_needs_review, reviewReason),
                                            style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusError),
                                        )
                                    }
                                }
                                Box {
                                    IconButton(
                                        onClick = { menuTemplateId = template.id },
                                        modifier = Modifier.size(SettingsTokens.BackTouchTarget),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_more_vert),
                                            contentDescription = stringResource(R.string.menu_template_actions),
                                            tint = SettingsTokens.ChevronColor,
                                            modifier = Modifier.size(SettingsTokens.ChevronSize),
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = menuTemplateId == template.id,
                                        onDismissRequest = { menuTemplateId = null },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.btn_edit)) },
                                            onClick = {
                                                menuTemplateId = null
                                                editingTemplateId = template.id
                                                templateName = template.name
                                                templateArgumentText = template.arguments.joinToString(" ") { argument ->
                                                    if (argument.any { it.isWhitespace() }) {
                                                        "\"${argument.replace("\\", "\\\\").replace("\"", "\\\"")}\""
                                                    } else {
                                                        argument
                                                    }
                                                }
                                                templateError = template.validationError().orEmpty()
                                                showTemplateEditor = true
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = stringResource(R.string.action_delete),
                                                    color = if (canDelete) {
                                                        SettingsTokens.StatusError
                                                    } else {
                                                        SettingsTokens.SummaryColor
                                                    },
                                                )
                                            },
                                            enabled = canDelete,
                                            onClick = {
                                                menuTemplateId = null
                                                scope.launch { repository.deleteCustomCommandTemplate(template.id) }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            row {
                SettingsActionRow(
                    title = stringResource(R.string.btn_add_template),
                    leadingIconRes = R.drawable.ic_add,
                    onClick = {
                        editingTemplateId = null
                        templateName = ""
                        templateArgumentText = ""
                        templateError = ""
                        showTemplateEditor = true
                    },
                )
            }
        }
    }

    if (showTemplateEditor) {
        AlertDialog(
            onDismissRequest = { showTemplateEditor = false },
            shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
            containerColor = SettingsTokens.GroupCardSurface,
            title = {
                Text(
                    text = if (editingTemplateId == null) {
                        stringResource(R.string.dialog_new_template_title)
                    } else {
                        stringResource(R.string.dialog_edit_template_title)
                    },
                    style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 19.sp),
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = templateName,
                        onValueChange = { templateName = it.take(80) },
                        label = { Text(stringResource(R.string.label_template_name), style = SettingsTokens.RowSummaryStyle) },
                        textStyle = SettingsTokens.RowTitleStyle.copy(fontSize = 15.sp),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = templateArgumentText,
                        onValueChange = { templateArgumentText = it.take(CustomCommandPolicy.MAX_TEMPLATE_CHARS) },
                        label = { Text(stringResource(R.string.label_template_arguments), style = SettingsTokens.RowSummaryStyle) },
                        placeholder = { Text("--no-playlist --embed-metadata", style = SettingsTokens.MonoValueStyle) },
                        textStyle = SettingsTokens.MonoValueStyle.copy(color = SettingsTokens.TitleColor),
                        minLines = 3,
                        maxLines = 7,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (templateError.isNotBlank()) {
                        Text(
                            text = templateError,
                            style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusError),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val parsed = runCatching { CustomCommandPolicy.parseArgumentLine(templateArgumentText) }
                        if (parsed.isFailure) {
                            templateError = parsed.exceptionOrNull()?.message.orEmpty()
                        } else {
                            val template = YtDlpCommandTemplate(
                                id = editingTemplateId ?: UUID.randomUUID().toString(),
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
                    },
                ) {
                    Text(
                        text = stringResource(R.string.btn_save),
                        style = SettingsTokens.RowTitleStyle.copy(
                            fontSize = 15.sp,
                            color = SettingsTokens.Purple,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showTemplateEditor = false }) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            },
        )
    }
}
