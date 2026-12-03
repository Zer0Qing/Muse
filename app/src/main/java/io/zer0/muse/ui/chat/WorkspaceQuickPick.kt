package io.zer0.muse.ui.chat

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.zer0.muse.R
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.screen.workspaceDirectoryLabelRes
import io.zer0.muse.ui.theme.MuseCornerRadius
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.workspace.WorkspaceManager

/**
 * 当前层的标题：根显示「工作区」；目录显示末段名；
 * 停在挂载根时 `path` 形如 `docs:`（尾斜杠被下钻栈吃掉），直接显示它就成了机器标识，
 * 所以这里换成挂载标签 —— 这是用户唯一能认出"我在哪个工作区"的地方。
 */
internal fun workspacePickTitle(path: String, mountLabels: Map<String, String>, rootLabel: String): String {
    if (path.isEmpty()) return rootLabel
    val slash = path.lastIndexOf('/')
    if (slash < 0) {
        val mountId = path.removeSuffix(":")
        return mountLabels[mountId] ?: mountId
    }
    return path.substring(slash + 1).ifEmpty { mountLabels[path.substringBefore(':')] ?: path }
}

/** 可下钻的条目：只要文件夹，且跳过 `.` 开头的隐藏目录（不是给用户挑的）。 */
internal fun workspacePickFolders(entries: List<WorkspaceManager.WorkspaceEntry>): List<WorkspaceManager.WorkspaceEntry> =
    entries.filter { it.isDirectory && !it.name.startsWith(".") }

/**
 * 从工作区根目录下钻，沿用目录列表对挂载和相对路径的处理。
 */
@Composable
internal fun WorkspaceQuickPickDialog(
    onOpen: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
    sessionId: String? = null,
    onSelectFile: ((String) -> Unit)? = null,
) {
    val manager: WorkspaceManager = org.koin.compose.koinInject()
    val pickingFile = onSelectFile != null
    var editScope by remember(sessionId) { mutableStateOf(false) }
    val stack = remember { WorkspacePickStack() }
    var path by remember { mutableStateOf(WorkspacePickStack.ROOT) }
    var entries by remember { mutableStateOf<List<WorkspaceManager.WorkspaceEntry>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var mountLabels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    LaunchedEffect(path, sessionId, pickingFile) {
        entries = null
        failure = null
        if (mountLabels.isEmpty()) {
            // 只为把 `docs:` 这种挂载根显示成人类看得懂的名字（标签表取一次就够）
            mountLabels = manager.mounts().associate { it.id to it.label }
        }
        val scope = if (pickingFile) manager.sessionMountIds(sessionId) else null
        when (val result = manager.listDir(path, scope)) {
            is WorkspaceManager.ListResult.Success -> {
                entries = if (pickingFile) result.entries.filterNot { it.name.startsWith('.') }
                else workspacePickFolders(result.entries)
            }

            is WorkspaceManager.ListResult.Error -> {
                entries = emptyList()
                failure = result.message
            }
        }
    }

    if (editScope && !sessionId.isNullOrBlank()) {
        io.zer0.muse.ui.workspace.SessionWorkspaceScopeDialog(sessionId, onDismiss = { editScope = false }, manager = manager)
        return
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(MuseCornerRadius.CARD.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            LazyColumn {
                item {
                    MuseListItem(
                        onClick = if (stack.canGoBack) {
                            { if (stack.back()) path = stack.current }
                        } else {
                            null
                        },
                        leadingContent = {
                            Icon(
                                imageVector = MuseIcons.arrowLeft,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(MuseIconSizes.iconMedium),
                            )
                        },
                        headlineContent = {
                            Text(workspacePickTitle(path, mountLabels, stringResource(R.string.workspace_title)))
                        },
                        supportingContent = {
                            Text(stringResource(if (pickingFile) R.string.chat_artifact_choose_file else R.string.workspace_pick_hint))
                        },
                    )
                }
                if (!pickingFile && !sessionId.isNullOrBlank()) {
                    item {
                        MuseListItem(
                            onClick = { editScope = true },
                            headlineContent = { Text(stringResource(R.string.workspace_session_scope)) },
                        )
                    }
                }
                val visibleEntries = entries
                if (visibleEntries == null) {
                    item { MuseListItem(headlineContent = { MuseSpinner() }) }
                } else if (visibleEntries.isEmpty()) {
                    item {
                        val message = when {
                            failure != null -> R.string.workspace_pick_failed
                            pickingFile -> R.string.chat_artifact_choose_empty
                            else -> R.string.workspace_pick_empty
                        }
                        MuseListItem(
                            headlineContent = { Text(stringResource(message)) },
                            supportingContent = failure?.let { { Text(it) } },
                        )
                    }
                }
                items(visibleEntries.orEmpty(), key = { it.relativePath }) { entry ->
                    MuseListItem(
                        onClick = {
                            if (entry.isDirectory) {
                                stack.enter(WorkspacePickStack.normalize(entry.relativePath))
                                path = stack.current
                            } else {
                                onSelectFile?.invoke(entry.relativePath)
                            }
                        },
                        leadingContent = {
                            Icon(
                                imageVector = if (entry.isDirectory) MuseIcons.folder else MuseIcons.fileText,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(MuseIconSizes.iconMedium),
                            )
                        },
                        // 与 WorkspaceScreen 条目行同一份内置目录映射，选择器与打开页叫法一致。
                        headlineContent = {
                            Text(
                                entry.name.takeIf { entry.isDirectory }?.let(::workspaceDirectoryLabelRes)
                                    ?.let { stringResource(it) } ?: entry.name,
                            )
                        },
                    )
                }
                if (onOpen != null) {
                    item {
                        MuseListItem(
                            onClick = { onOpen(path) },
                            leadingContent = {
                                Icon(
                                    imageVector = MuseIcons.folderOpen,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(MuseIconSizes.iconMedium),
                                )
                            },
                            headlineContent = { Text(stringResource(R.string.workspace_pick_open_here)) },
                        )
                    }
                }
                item {
                    MuseListItem(
                        onClick = onDismiss,
                        headlineContent = { Text(stringResource(R.string.common_cancel)) },
                    )
                }
            }
        }
    }
}
