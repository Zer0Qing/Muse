package io.zer0.muse.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.muse.R
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.prompttemplate.PromptTemplate
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseAnchoredMenu
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.state.MuseEmptyState
import io.zer0.muse.ui.common.surface.CardGroup
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.ui.theme.pill
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Prompt 模板管理页：支持新建 / 编辑 / 复制 / 删除 / 上下排序。
 */
@Composable
fun PromptTemplateManagerPage(onBack: () -> Unit) {
    val settings: SettingsRepository = koinInject()
    val templates by settings.promptTemplatesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()

    var editing by remember { mutableStateOf<PromptTemplate?>(null) }
    var isNew by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<PromptTemplate?>(null) }
    var editorName by remember { mutableStateOf("") }
    var editorCategory by remember { mutableStateOf("") }
    var editorContent by remember { mutableStateOf("") }

    fun persist(updated: List<PromptTemplate>) {
        scope.launch { settings.savePromptTemplates(updated) }
    }

    val openCreate: () -> Unit = {
        editing = PromptTemplate(
            id = "",
            name = "",
            category = "",
            content = "",
            builtIn = false,
        )
        isNew = true
        editorName = ""
        editorCategory = ""
        editorContent = ""
    }

    val openEdit: (PromptTemplate) -> Unit = { template ->
        editing = template
        isNew = false
        editorName = template.name
        editorCategory = template.category
        editorContent = template.content
    }

    SettingsSubPageScaffold(
        title = stringResource(R.string.prompt_template_manager_title),
        onBack = onBack,
        headerActions = {
            MuseTactileButton(
                icon = MuseIcons.plus,
                onClick = openCreate,
                contentDescription = stringResource(R.string.prompt_template_manager_add),
                tint = MaterialTheme.colorScheme.primary,
                compact = true,
            )
        },
    ) {
        if (templates.isEmpty()) {
            item(key = "templates_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = MuseSpacing.xxxl),
                    contentAlignment = Alignment.Center,
                ) {
                    MuseEmptyState(
                        icon = MuseIcons.note,
                        title = stringResource(R.string.prompt_template_manager_empty),
                        actionText = stringResource(R.string.prompt_template_manager_add),
                        onAction = openCreate,
                    )
                }
            }
        } else {
            item(key = "templates_list") {
                CardGroup(title = { Text(stringResource(R.string.prompt_template_manager_list)) }) {
                    templates.forEachIndexed { index, template ->
                        item(
                            key = template.id,
                            onClick = { openEdit(template) },
                            headlineContent = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MuseSpacing.smTight),
                                ) {
                                    Text(
                                        text = template.name,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (template.builtIn) {
                                        Surface(
                                            shape = MuseShapes.pill,
                                            color = MaterialTheme.colorScheme.surfaceVariant,
                                        ) {
                                            Text(
                                                text = stringResource(R.string.prompt_template_manager_built_in),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(
                                                    horizontal = MuseSpacing.smTight,
                                                    vertical = MuseSpacing.xxs,
                                                ),
                                            )
                                        }
                                    }
                                }
                            },
                            supportingContent = {
                                Text(
                                    text = template.category.ifBlank { "-" },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingContent = {
                                var menuExpanded by remember { mutableStateOf(false) }
                                Box {
                                    MuseTactileButton(
                                        icon = MuseIcons.moreHorizontal,
                                        onClick = { menuExpanded = true },
                                        contentDescription = stringResource(R.string.settings_mcp_more),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        compact = true,
                                    )
                                    MuseAnchoredMenu(
                                        expanded = menuExpanded,
                                        onDismissRequest = { menuExpanded = false },
                                        alignEnd = true,
                                    ) {
                                        if (index > 0) {
                                            MuseListItem(
                                                onClick = {
                                                    menuExpanded = false
                                                    val list = templates.toMutableList()
                                                    val tmp = list[index - 1]
                                                    list[index - 1] = list[index]
                                                    list[index] = tmp
                                                    persist(list)
                                                },
                                                leadingContent = {
                                                    Icon(
                                                        imageVector = MuseIcons.arrowUp,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(MuseIconSizes.iconSmall),
                                                    )
                                                },
                                                headlineContent = {
                                                    Text(stringResource(R.string.prompt_template_manager_move_up))
                                                },
                                            )
                                        }
                                        if (index < templates.lastIndex) {
                                            MuseListItem(
                                                onClick = {
                                                    menuExpanded = false
                                                    val list = templates.toMutableList()
                                                    val tmp = list[index + 1]
                                                    list[index + 1] = list[index]
                                                    list[index] = tmp
                                                    persist(list)
                                                },
                                                leadingContent = {
                                                    Icon(
                                                        imageVector = MuseIcons.arrowDown,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(MuseIconSizes.iconSmall),
                                                    )
                                                },
                                                headlineContent = {
                                                    Text(stringResource(R.string.prompt_template_manager_move_down))
                                                },
                                            )
                                        }
                                        MuseListItem(
                                            onClick = {
                                                menuExpanded = false
                                                openEdit(template)
                                            },
                                            leadingContent = {
                                                Icon(
                                                    imageVector = MuseIcons.edit,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                                                )
                                            },
                                            headlineContent = { Text(stringResource(R.string.common_edit)) },
                                        )
                                        if (template.builtIn) {
                                            MuseListItem(
                                                onClick = {
                                                    menuExpanded = false
                                                    val copy = template.copy(
                                                        id = "custom_${System.currentTimeMillis()}",
                                                        builtIn = false,
                                                        name = "${template.name} (copy)",
                                                    )
                                                    persist(templates + copy)
                                                },
                                                leadingContent = {
                                                    Icon(
                                                        imageVector = MuseIcons.copy,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(MuseIconSizes.iconSmall),
                                                    )
                                                },
                                                headlineContent = { Text(stringResource(R.string.common_copy)) },
                                            )
                                        } else {
                                            MuseListItem(
                                                onClick = {
                                                    menuExpanded = false
                                                    deleting = template
                                                },
                                                leadingContent = {
                                                    Icon(
                                                        imageVector = MuseIcons.trash,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.error,
                                                        modifier = Modifier.size(MuseIconSizes.iconSmall),
                                                    )
                                                },
                                                headlineContent = {
                                                    Text(
                                                        text = stringResource(R.string.common_delete),
                                                        color = MaterialTheme.colorScheme.error,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    editing?.let { template ->
        MuseDialog(
            onDismissRequest = { editing = null },
            title = stringResource(
                if (isNew) {
                    R.string.prompt_template_manager_add
                } else {
                    R.string.common_edit
                },
            ),
            content = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm),
                ) {
                    MuseTextField(
                        value = editorName,
                        onValueChange = { editorName = it },
                        label = { Text(stringResource(R.string.common_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    MuseTextField(
                        value = editorCategory,
                        onValueChange = { editorCategory = it },
                        label = { Text(stringResource(R.string.prompt_template_manager_category)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    MuseTextField(
                        value = editorContent,
                        onValueChange = { editorContent = it },
                        label = { Text(stringResource(R.string.prompt_template_manager_content)) },
                        supportingText = if (template.id.startsWith("bi_")) null else {
                            { Text(stringResource(R.string.prompt_template_draft_field_hint)) }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = EDITOR_CONTENT_MIN_HEIGHT),
                    )
                }
            },
            confirmText = stringResource(R.string.common_save),
            onConfirm = {
                val name = editorName.trim()
                val content = editorContent.trim()
                if (name.isNotBlank() && content.isNotBlank()) {
                    val saved = if (isNew) {
                        template.copy(
                            id = "custom_${System.currentTimeMillis()}",
                            name = name,
                            category = editorCategory.trim(),
                            content = content,
                        )
                    } else {
                        template.copy(
                            name = name,
                            category = editorCategory.trim(),
                            content = content,
                        )
                    }
                    persist(
                        if (isNew) {
                            templates + saved
                        } else {
                            templates.map { if (it.id == saved.id) saved else it }
                        },
                    )
                }
                editing = null
            },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { editing = null },
        )
    }

    deleting?.let { template ->
        MuseDialog(
            onDismissRequest = { deleting = null },
            title = stringResource(R.string.common_delete),
            content = {
                Text(
                    text = stringResource(R.string.prompt_template_manager_delete_confirm, template.name),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmText = stringResource(R.string.common_delete),
            destructive = true,
            onConfirm = {
                persist(templates.filterNot { it.id == template.id })
                deleting = null
            },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { deleting = null },
        )
    }
}

private val EDITOR_CONTENT_MIN_HEIGHT = 120.dp
