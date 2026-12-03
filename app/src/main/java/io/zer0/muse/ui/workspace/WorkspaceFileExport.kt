package io.zer0.muse.ui.workspace

import android.app.Activity
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.workspace.WorkspaceManager
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
internal fun rememberWorkspaceFileExport(workspace: WorkspaceManager, sessionId: String? = null): ((String, String) -> Unit)? {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sourcePath by rememberSaveable { mutableStateOf<String?>(null) }
    var writing by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val source = sourcePath
        sourcePath = null
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val destination = result.data?.data
        if (source == null || destination == null) {
            MuseToast.show(context.getString(R.string.workspace_export_failed))
            return@rememberLauncherForActivityResult
        }
        writing = true
        scope.launch {
            try {
                val message = when (workspace.exportToNewDocument(source, destination, workspace.sessionMountIds(sessionId))) {
                    WorkspaceManager.FileExportResult.SAVED -> R.string.workspace_export_saved
                    WorkspaceManager.FileExportResult.FAILED -> R.string.workspace_export_failed
                    WorkspaceManager.FileExportResult.INCOMPLETE -> R.string.workspace_export_incomplete
                }
                MuseToast.show(context.getString(message))
            } finally {
                writing = false
            }
        }
    }
    if (writing || sourcePath != null) return null
    return { path, name ->
        if (!writing && sourcePath == null) {
            val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mime ?: "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, name)
            }
            sourcePath = path
            runCatching { launcher.launch(intent) }.onFailure { error ->
                sourcePath = null
                Logger.w("WorkspaceFileExport", "无法打开系统保存位置", error)
                MuseToast.show(context.getString(R.string.workspace_export_failed))
            }
        }
    }
}
