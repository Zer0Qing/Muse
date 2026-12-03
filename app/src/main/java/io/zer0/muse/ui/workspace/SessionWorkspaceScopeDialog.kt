package io.zer0.muse.ui.workspace

import io.zer0.muse.ui.common.form.MuseCheckbox
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.zer0.muse.R
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseSwitch
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.workspace.WorkspaceManager
import io.zer0.muse.workspace.WorkspaceMount
import io.zer0.muse.workspace.WorkspaceMountStore
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
internal fun SessionWorkspaceScopeDialog(
    sessionId: String,
    onDismiss: () -> Unit,
    manager: WorkspaceManager = koinInject(),
) {
    var mounts by remember(sessionId) { mutableStateOf<List<WorkspaceMount>?>(null) }
    var restricted by remember(sessionId) { mutableStateOf(false) }
    var selected by remember(sessionId) { mutableStateOf<Set<String>>(emptySet()) }
    var saving by remember(sessionId) { mutableStateOf(false) }
    var failed by remember(sessionId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(sessionId, manager) {
        val allowed = manager.sessionMountIds(sessionId)
        val available = manager.mounts().filter { it.capabilities.isNotEmpty() }
        restricted = allowed != null
        selected = allowed.orEmpty().intersect(available.mapTo(mutableSetOf()) { it.id })
        mounts = available
    }
    MuseDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = stringResource(R.string.workspace_session_scope),
        confirmText = stringResource(R.string.common_save),
        confirmEnabled = mounts != null && !saving,
        onConfirm = {
            val allowed = selected.takeIf { restricted }
            saving = true
            scope.launch {
                failed = !manager.replaceSessionMountScope(sessionId, allowed)
                saving = false
                if (!failed) onDismiss()
            }
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.xs)) {
                MuseListItem(
                    headlineContent = { Text(stringResource(R.string.workspace_session_limit)) },
                    trailingContent = {
                        MuseSwitch(
                            checked = restricted,
                            onCheckedChange = if (mounts != null && !saving) ({ restricted = it }) else null,
                        )
                    },
                )
                if (restricted) {
                    Text(stringResource(R.string.workspace_session_limit_hint), style = MaterialTheme.typography.bodySmall)
                    mounts.orEmpty().forEach { mount ->
                        val update: (Boolean) -> Unit = { checked ->
                            selected = if (checked) selected + mount.id else selected - mount.id
                        }
                        val label = when (mount.id) {
                            WorkspaceMount.MAIN_ID -> stringResource(R.string.workspace_title)
                            WorkspaceMountStore.TOOL_OUTPUTS_MOUNT_ID -> stringResource(R.string.workspace_tool_outputs)
                            else -> mount.label
                        }
                        MuseListItem(
                            onClick = if (saving) null else ({ update(mount.id !in selected) }),
                            headlineContent = { Text(label) },
                            trailingContent = {
                                MuseCheckbox(checked = mount.id in selected, enabled = !saving, onCheckedChange = update)
                            },
                        )
                    }
                }
                if (failed) Text(stringResource(R.string.common_save_failed), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}
