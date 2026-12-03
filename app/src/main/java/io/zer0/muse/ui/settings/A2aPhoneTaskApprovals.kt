package io.zer0.muse.ui.settings

import io.zer0.muse.ui.common.form.MuseTextAction
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.MainActivity
import io.zer0.muse.data.agentbot.RoutineWorkflowPlan
import io.zer0.muse.data.agentbot.RoutineWorkflowStatus
import io.zer0.muse.notification.MuseNotificationTarget
import io.zer0.muse.ui.agentbot.agentStatusLabel
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.findActivity
import io.zer0.muse.ui.common.surface.CardGroup
import io.zer0.muse.ui.common.surface.actionItem
import io.zer0.muse.ui.common.surface.navigationItem
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.web.WebServer
import io.zer0.muse.web.a2a.A2aConnection
import io.zer0.muse.web.a2a.A2aPhoneTask
import io.zer0.muse.web.a2a.PhoneRoutineDecision
import io.zer0.muse.web.a2a.PhoneTaskAccess
import io.zer0.muse.web.a2a.SharedWorkflowFile
import io.zer0.muse.web.a2a.WorkflowShareDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun A2aPhoneTaskApprovals(server: WebServer, running: Boolean) {
    var retry by remember { mutableStateOf(0) }
    var loadFailed by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Pair<A2aPhoneTask, A2aConnection>?>(null) }
    val approvals = remember(server, retry) {
        combine(server.a2aPendingPhoneTasks, server.a2aConnections) { tasks, connections ->
            val owners = connections.associateBy { it.id }
            tasks.mapNotNull { task -> owners[task.owner]?.let { task to it } }
        }.catch { error ->
            Logger.w("A2aPhoneTasks", "Unable to read pending phone tasks", error)
            loadFailed = true
        }
    }
    val requests by approvals.collectAsStateWithLifecycle(initialValue = emptyList())
    if (requests.isNotEmpty() || loadFailed) {
        CardGroup(title = { Text(stringResource(R.string.a2a_phone_requests)) }) {
            if (loadFailed) {
                item(headlineContent = { Text(stringResource(R.string.a2a_phone_requests_failed)) })
                actionItem(stringResource(R.string.common_retry), onClick = {
                    loadFailed = false
                    retry++
                })
            } else {
                for (entry in requests) {
                    val (task, owner) = entry
                    navigationItem(
                        key = task.id,
                        title = phoneRequestTitle(task),
                        subtitle = a2aConnectionName(owner),
                        onClick = { selected = entry },
                    )
                }
            }
        }
    }
    selected?.let { (task, owner) ->
        val close = { selected = null }
        when (task.access) {
            PhoneTaskAccess.APP_LAUNCH -> A2aPhoneTaskDialog(task, owner, server, running, onClose = close)
            PhoneTaskAccess.WORKFLOW_RESULT -> A2aPreviewApprovalDialog(
                task, owner, server, running, close,
                labels = PhonePreviewLabels(
                    R.string.a2a_workflow_share_effect, R.string.a2a_workflow_share_approve, R.string.a2a_workflow_share_sent,
                    R.string.a2a_workflow_share_unavailable, R.string.a2a_workflow_share_changed,
                ),
                load = { server.previewA2aWorkflowResult(task) },
                approve = { preview, ready ->
                    when (server.approveA2aWorkflowResult(task, preview, ready)) {
                        WorkflowShareDecision.SHARED -> PhonePreviewDecision.ACCEPTED
                        WorkflowShareDecision.CHANGED -> PhonePreviewDecision.CHANGED
                        WorkflowShareDecision.UNAVAILABLE -> PhonePreviewDecision.UNAVAILABLE
                    }
                },
            ) { preview ->
                val file = preview.result.file
                if (file == null) Text(preview.result.text)
                else A2aSharedFilePreview(preview.result.name, file)
            }
            PhoneTaskAccess.WORKFLOW_RUN -> A2aPreviewApprovalDialog(
                task, owner, server, running, close,
                labels = PhonePreviewLabels(
                    R.string.a2a_workflow_run_effect, R.string.a2a_workflow_run_approve, R.string.a2a_workflow_run_started,
                    R.string.a2a_workflow_run_unavailable, R.string.a2a_workflow_run_changed,
                ),
                load = { server.previewA2aWorkflowRun(task) },
                approve = { preview, ready ->
                    when (server.approveA2aWorkflowRun(task, preview, ready)) {
                        PhoneRoutineDecision.STARTED -> PhonePreviewDecision.ACCEPTED
                        PhoneRoutineDecision.CHANGED -> PhonePreviewDecision.CHANGED
                        PhoneRoutineDecision.UNAVAILABLE -> PhonePreviewDecision.UNAVAILABLE
                    }
                },
            ) { preview ->
                Text(preview.routine.title, style = MaterialTheme.typography.titleSmall)
                Text(preview.routine.goalPrompt)
                for ((index, step) in RoutineWorkflowPlan.stepsFrom(preview.routine.stepsSummary).withIndex()) {
                    Text(stringResource(R.string.workflow_recovery_step, index + 1, step))
                }
                if (preview.input.isNotBlank()) {
                    Text(stringResource(R.string.a2a_workflow_run_input), style = MaterialTheme.typography.labelMedium)
                    Text(preview.input)
                }
            }
        }
    }
}

@Composable
private fun A2aSharedFilePreview(name: String, file: SharedWorkflowFile) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cached = remember(name, file, context.cacheDir) {
        val extension = name.substringAfterLast('.').filter(Char::isLetterOrDigit)
        File(context.cacheDir, "a2a-workflow-preview/${UUID.randomUUID()}.$extension")
    }
    val disposed = remember(cached) { AtomicBoolean(false) }
    var loading by remember(cached) { mutableStateOf(false) }
    DisposableEffect(cached) {
        onDispose {
            disposed.set(true)
            if (!cached.delete() && cached.exists()) Logger.w("A2aPhoneTasks", "Unable to clear a local file preview")
        }
    }
    Text(name, style = MaterialTheme.typography.titleSmall)
    Text(android.text.format.Formatter.formatShortFileSize(context, file.sizeBytes.toLong()))
    MuseTextAction(
        text = stringResource(R.string.a2a_workflow_preview_file),
        enabled = !loading,
        onClick = {
            loading = true
            scope.launch {
                try {
                    resultOf {
                        withContext(Dispatchers.IO) {
                            val bytes = Base64.getDecoder().decode(file.base64)
                            check(bytes.size == file.sizeBytes && !disposed.get())
                            cached.parentFile?.mkdirs()
                            cached.writeBytes(bytes)
                            if (disposed.get()) cached.delete()
                        }
                        if (!disposed.get()) {
                            val activity = checkNotNull(context.findActivity()) { "File preview requires an activity" }
                            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", cached)
                            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, file.mimeType)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            activity.startActivity(Intent.createChooser(view, context.getString(R.string.a2a_workflow_preview_file)))
                        }
                    }.onError { _, cause ->
                        Logger.w("A2aPhoneTasks", "Unable to open a local file preview: ${cause?.javaClass?.simpleName}")
                        MuseToast.show(context.getString(R.string.a2a_workflow_preview_file_failed))
                    }
                } finally {
                    loading = false
                }
            }
        },
    )
}

@Composable
internal fun A2aWorkflowRuns(server: WebServer) {
    val context = LocalContext.current
    val history = remember(server) {
        server.a2aLocalWorkflowRuns.catch { error ->
            Logger.w("A2aPhoneTasks", "Unable to load automation history: ${error.javaClass.simpleName}")
            emit(emptyList())
        }
    }
    val runs by history.collectAsStateWithLifecycle(initialValue = emptyList())
    if (runs.isEmpty()) return
    CardGroup(title = { Text(stringResource(R.string.a2a_workflow_run_history)) }) {
        for (run in runs) {
            navigationItem(
                key = run.sessionId,
                title = run.title.ifBlank { stringResource(R.string.a2a_workflow_run_approve) },
                subtitle = if (run.status == RoutineWorkflowStatus.PAUSED) {
                    stringResource(R.string.routine_workflow_paused)
                } else {
                    agentStatusLabel(run.status)
                },
                onClick = {
                    val activity = context.findActivity() ?: return@navigationItem
                    val intent = Intent(Intent.ACTION_VIEW, MuseNotificationTarget.Session(run.sessionId).deepLink, activity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    resultOf { activity.startActivity(intent) }.onError { _, error ->
                        Logger.w("A2aPhoneTasks", "Unable to open automation session: ${error?.javaClass?.simpleName}")
                        MuseToast.show(context.getString(R.string.a2a_phone_task_unavailable))
                    }
                },
            )
        }
    }
}

@Composable
private fun phoneRequestTitle(task: A2aPhoneTask): String {
    val routine = task.routineRequest
    if (routine != null) return stringResource(R.string.a2a_workflow_run_request, routine.routineId.takeLast(8))
    val share = task.shareRequest ?: return stringResource(R.string.a2a_phone_request_title, task.packageName)
    return if (share.fileName == null) {
        stringResource(R.string.a2a_workflow_share_request, share.runId.takeLast(8))
    } else {
        stringResource(R.string.a2a_workflow_share_file_request, share.fileName)
    }
}

@Composable
private fun A2aPhoneTaskDialog(task: A2aPhoneTask, owner: A2aConnection, server: WebServer, running: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var saving by remember(task.id) { mutableStateOf(false) }

    fun decide(approve: Boolean) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                resultOf {
                    if (approve) {
                        when (server.approveA2aPhoneTask(task) { packageName ->
                            launchApprovedApp(context.findActivity(), lifecycle, packageName)
                        }) {
                            true -> null
                            false -> R.string.a2a_phone_launch_failed
                            null -> R.string.a2a_phone_task_unavailable
                        }
                    } else {
                        R.string.a2a_phone_task_unavailable.takeUnless { server.denyA2aPhoneTask(task) }
                    }
                }.onSuccess { message ->
                    message?.let { MuseToast.show(context.getString(it)) }
                    onClose()
                }.onError { _, error ->
                    Logger.w("A2aPhoneTasks", "Unable to settle a phone task", error)
                    MuseToast.show(context.getString(R.string.a2a_phone_decision_failed))
                }
            } finally {
                saving = false
            }
        }
    }

    MuseDialog(
        title = stringResource(R.string.a2a_phone_request_title, task.packageName),
        content = { Text(stringResource(R.string.a2a_phone_request_effect, a2aConnectionName(owner))) },
        onDismissRequest = { if (!saving) onClose() },
        confirmText = stringResource(R.string.a2a_phone_approve),
        confirmEnabled = running && !saving,
        onConfirm = { decide(approve = true) },
        dismissText = stringResource(R.string.a2a_phone_deny),
        onDismiss = { decide(approve = false) },
    )
}

private data class PhonePreviewLabels(val effect: Int, val confirm: Int, val accepted: Int, val unavailable: Int, val changed: Int)
private enum class PhonePreviewDecision { ACCEPTED, CHANGED, UNAVAILABLE }

@Composable
private fun <T : Any> A2aPreviewApprovalDialog(
    task: A2aPhoneTask,
    owner: A2aConnection,
    server: WebServer,
    running: Boolean,
    onClose: () -> Unit,
    labels: PhonePreviewLabels,
    load: suspend () -> T?,
    approve: suspend (T, () -> Boolean) -> PhonePreviewDecision,
    previewContent: @Composable (T) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var preview by remember(task.id) { mutableStateOf<T?>(null) }
    var loading by remember(task.id) { mutableStateOf(true) }
    var saving by remember(task.id) { mutableStateOf(false) }
    var attempt by remember(task.id) { mutableStateOf(0) }
    var feedback by remember(task.id) { mutableStateOf<Int?>(null) }

    LaunchedEffect(task.id, running, attempt) {
        preview = null
        loading = running
        if (running) {
            preview = resultOf { load() }
                .onError { _, error -> Logger.w("A2aPhoneTasks", "Unable to read phone task preview", error) }
                .getOrNull()
            loading = false
        }
    }

    MuseDialog(
        title = phoneRequestTitle(task),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(stringResource(labels.effect, a2aConnectionName(owner)))
                feedback?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                val snapshot = preview
                when {
                    loading -> Text(stringResource(R.string.a2a_workflow_share_loading))
                    snapshot != null -> previewContent(snapshot)
                    else -> Text(stringResource(labels.unavailable))
                }
            }
        },
        onDismissRequest = { if (!saving) onClose() },
        confirmText = stringResource(labels.confirm),
        confirmEnabled = running && !loading && !saving && preview != null,
        onConfirm = {
            val snapshot = preview
            if (snapshot != null && !saving) {
                saving = true
                feedback = null
                scope.launch {
                    try {
                        resultOf {
                            approve(snapshot) {
                                canConfirmPhoneAction(context.findActivity(), lifecycle)
                            }
                        }.onSuccess { decision ->
                            when (decision) {
                                PhonePreviewDecision.ACCEPTED -> {
                                    MuseToast.show(context.getString(labels.accepted))
                                    onClose()
                                }
                                PhonePreviewDecision.CHANGED -> {
                                    preview = null
                                    feedback = labels.changed
                                    attempt++
                                }
                                PhonePreviewDecision.UNAVAILABLE -> {
                                    feedback = R.string.a2a_phone_task_unavailable
                                    preview = null
                                }
                            }
                        }.onError { _, error ->
                            Logger.w("A2aPhoneTasks", "Unable to approve phone task", error)
                            feedback = R.string.a2a_phone_decision_failed
                        }
                    } finally {
                        saving = false
                    }
                }
            }
        },
        dismissText = stringResource(R.string.a2a_phone_deny),
        onDismiss = {
            if (!saving) {
                saving = true
                scope.launch {
                    try {
                        resultOf { server.denyA2aPhoneTask(task) }
                            .onSuccess { onClose() }
                            .onError { _, error ->
                                Logger.w("A2aPhoneTasks", "Unable to deny phone task", error)
                                feedback = R.string.a2a_phone_decision_failed
                            }
                    } finally {
                        saving = false
                    }
                }
            }
        },
    )
}

private fun canConfirmPhoneAction(activity: android.app.Activity?, lifecycle: Lifecycle): Boolean =
    activity != null && !activity.isFinishing && !activity.isDestroyed && lifecycle.currentState == Lifecycle.State.RESUMED &&
        activity.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != true

private fun launchApprovedApp(activity: android.app.Activity?, lifecycle: Lifecycle, packageName: String): Boolean {
    if (activity == null || !canConfirmPhoneAction(activity, lifecycle)) return false
    val intent = activity.packageManager.getLaunchIntentForPackage(packageName) ?: return false
    return try {
        activity.startActivity(intent)
        true
    } catch (error: ActivityNotFoundException) {
        Logger.w("A2aPhoneTasks", "Approved app launch no longer has a handler", error)
        false
    } catch (error: SecurityException) {
        Logger.w("A2aPhoneTasks", "Android refused the approved app launch", error)
        false
    }
}
