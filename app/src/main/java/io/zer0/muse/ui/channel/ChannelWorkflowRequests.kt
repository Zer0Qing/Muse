package io.zer0.muse.ui.channel

import android.app.KeyguardManager
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.MainActivity
import io.zer0.muse.R
import io.zer0.muse.channel.ChannelConfig
import io.zer0.muse.channel.ChannelWorkflowApproval
import io.zer0.muse.channel.ChannelWorkflowNoticeState
import io.zer0.muse.channel.ChannelWorkflowPreview
import io.zer0.muse.channel.ChannelWorkflowService
import io.zer0.muse.channel.ChannelWorkflowTicket
import io.zer0.muse.channel.replyScope
import io.zer0.muse.data.agentbot.RoutineWorkflowPlan
import io.zer0.muse.notification.MuseNotificationTarget
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.findActivity
import io.zer0.muse.ui.common.form.MuseActionSheetRow
import io.zer0.muse.ui.common.form.MuseSelectionSheet
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseSpacing
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
internal fun ChannelWorkflowRequests(config: ChannelConfig, from: String, contactName: String) {
    val service: ChannelWorkflowService = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries = remember(config.replyScope, config.platform, from, service) {
        service.observeTickets(config, from).catch { error ->
            Logger.w("ChannelWorkflow", "Unable to read channel request list: ${error.javaClass.simpleName}")
            emit(emptyList())
        }
    }
    val records by entries.collectAsStateWithLifecycle(initialValue = emptyList())
    var now by remember(config.replyScope, from) { mutableStateOf(System.currentTimeMillis()) }
    var showList by remember(config.replyScope, from) { mutableStateOf(false) }
    var selected by remember(config.replyScope, from) { mutableStateOf<String?>(null) }
    LaunchedEffect(records) {
        while (true) {
            val time = System.currentTimeMillis()
            now = time
            val next = records.filter { it.canDecide(time) }.minOfOrNull { it.approvalDeadline } ?: break
            delay((next - time).coerceAtLeast(1L))
        }
    }
    val visible = records.filter { it.origin.allows(config) && (it.canDecide(now) || it.approved) }
    if (visible.isNotEmpty()) {
        MuseActionSheetRow(
            text = stringResource(R.string.channel_workflow_requests),
            modifier = Modifier.padding(horizontal = MusePaddings.pageMargin),
            onClick = { showList = true },
        )
    }
    if (showList) {
        val notices = remember(service) {
            service.observeNoticeStates().catch { error ->
                Logger.w("ChannelWorkflow", "Unable to read completion notices: ${error.javaClass.simpleName}")
                emit(emptyMap())
            }
        }
        val noticeStates by notices.collectAsStateWithLifecycle(initialValue = emptyMap())
        MuseSelectionSheet(
            title = stringResource(R.string.channel_workflow_requests),
            onDismissRequest = { showList = false },
        ) {
            if (visible.isEmpty()) Text(stringResource(R.string.channel_workflow_empty))
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = MusePaddings.dialogContentMaxHeight),
                verticalArrangement = Arrangement.spacedBy(MusePaddings.itemGap),
            ) {
                items(visible, key = { it.id }) { ticket ->
                    val label = if (ticket.canDecide(now)) R.string.channel_workflow_review_request else R.string.channel_workflow_open_run
                    val title = stringResource(label, ticket.id.takeLast(8))
                    val member = if (ticket.origin.isGroup) {
                        stringResource(R.string.channel_workflow_group_actor, ticket.origin.groupSenderId.takeLast(8))
                    } else ""
                    val notice = when (noticeStates[ticket.id]) {
                        ChannelWorkflowNoticeState.UNKNOWN -> stringResource(R.string.channel_workflow_notice_unknown)
                        ChannelWorkflowNoticeState.FAILED -> stringResource(R.string.channel_workflow_notice_failed)
                        ChannelWorkflowNoticeState.PENDING, ChannelWorkflowNoticeState.SENDING, ChannelWorkflowNoticeState.SENT, null -> ""
                    }
                    val description = listOf(title, member, notice).filter(String::isNotEmpty).joinToString("\n")
                    MuseActionSheetRow(text = description) {
                        if (ticket.canDecide(System.currentTimeMillis())) {
                            showList = false
                            selected = ticket.id
                        } else {
                            scope.launch {
                                val sessionId = resultOf { service.localRun(ticket) }
                                    .onError { _, cause -> Logger.w("ChannelWorkflow", "Unable to open run: ${cause?.javaClass?.simpleName}") }
                                    .getOrNull()
                                val activity = context.findActivity()
                                if (sessionId == null || activity == null) {
                                    MuseToast.show(context.getString(R.string.channel_workflow_unavailable))
                                } else {
                                    showList = false
                                    val intent = Intent(
                                        Intent.ACTION_VIEW, MuseNotificationTarget.Session(sessionId).deepLink, activity, MainActivity::class.java,
                                    ).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    resultOf { activity.startActivity(intent) }.onError { _, cause ->
                                        Logger.w("ChannelWorkflow", "Unable to open local run: ${cause?.javaClass?.simpleName}")
                                        MuseToast.show(context.getString(R.string.channel_workflow_unavailable))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    records.firstOrNull { it.id == selected }?.let { ticket ->
        ChannelWorkflowApprovalDialog(ticket, contactName, service, onDismiss = { selected = null })
    }
}

@Composable
private fun ChannelWorkflowApprovalDialog(
    ticket: ChannelWorkflowTicket,
    contactName: String,
    service: ChannelWorkflowService,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var preview by remember(ticket) { mutableStateOf<ChannelWorkflowPreview?>(null) }
    var loading by remember(ticket) { mutableStateOf(true) }
    var saving by remember(ticket.id) { mutableStateOf(false) }
    var refresh by remember(ticket.id) { mutableStateOf(0) }
    var feedback by remember(ticket.id) { mutableStateOf<Int?>(null) }

    LaunchedEffect(ticket, refresh) {
        loading = true
        preview = resultOf { service.preview(ticket) }
            .onError { _, cause -> Logger.w("ChannelWorkflow", "Unable to read run preview: ${cause?.javaClass?.simpleName}") }
            .getOrNull()
        loading = false
    }

    MuseDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = stringResource(R.string.channel_workflow_review_title),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(
                    if (ticket.origin.isGroup) {
                        stringResource(
                            R.string.channel_workflow_review_group_effect,
                            contactName,
                            ticket.origin.groupSenderId.takeLast(8),
                        )
                    } else {
                        stringResource(R.string.channel_workflow_review_effect, contactName)
                    },
                )
                Text(stringResource(R.string.channel_workflow_review_notice))
                Text(stringResource(R.string.channel_workflow_review_file))
                feedback?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                val model = preview
                when {
                    loading -> MuseSpinner(size = MuseIconSizes.iconMedium)
                    model == null -> Text(stringResource(R.string.channel_workflow_unavailable))
                    else -> ChannelWorkflowPreviewContent(model)
                }
            }
        },
        confirmText = stringResource(R.string.channel_workflow_review_approve),
        confirmEnabled = !loading && !saving && preview != null,
        onConfirm = {
            val expected = preview
            if (expected != null && !saving) {
                saving = true
                scope.launch {
                    try {
                        resultOf {
                            service.approve(expected) {
                                val activity = context.findActivity()
                                activity != null && !activity.isFinishing && !activity.isDestroyed &&
                                    lifecycle.currentState == Lifecycle.State.RESUMED &&
                                    activity.getSystemService(KeyguardManager::class.java)?.let { !it.isDeviceLocked && !it.isKeyguardLocked } == true
                            }
                        }.onSuccess { outcome ->
                            when (outcome) {
                                ChannelWorkflowApproval.STARTED -> {
                                    MuseToast.show(context.getString(R.string.channel_workflow_queued))
                                    onDismiss()
                                }
                                ChannelWorkflowApproval.CHANGED -> {
                                    feedback = R.string.channel_workflow_review_changed
                                    preview = null
                                    refresh++
                                }
                                ChannelWorkflowApproval.UNAVAILABLE -> {
                                    feedback = R.string.channel_workflow_unavailable
                                    preview = null
                                }
                            }
                        }.onError { _, cause ->
                            Logger.w("ChannelWorkflow", "Unable to approve channel request: ${cause?.javaClass?.simpleName}")
                            feedback = R.string.channel_workflow_unavailable
                        }
                    } finally {
                        saving = false
                    }
                }
            }
        },
        dismissText = stringResource(if (preview != null) R.string.channel_workflow_review_deny else R.string.common_close),
        onDismiss = {
            if (!saving) {
                if (preview == null) {
                    onDismiss()
                } else {
                    saving = true
                    scope.launch {
                        try {
                            val denied = resultOf { service.deny(ticket) }
                                .onError { _, cause -> Logger.w("ChannelWorkflow", "Unable to decline request: ${cause?.javaClass?.simpleName}") }
                                .getOrNull()
                            if (denied == true) onDismiss() else feedback = R.string.channel_workflow_unavailable
                        } finally {
                            saving = false
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun ChannelWorkflowPreviewContent(preview: ChannelWorkflowPreview) {
    Text(preview.routine.title.ifBlank { preview.routine.routineId }, style = MaterialTheme.typography.titleMedium)
    if (preview.routine.goalPrompt.isNotBlank()) Text(preview.routine.goalPrompt)
    if (preview.routine.resourceScope.isNotBlank()) {
        Text(stringResource(R.string.channel_workflow_review_scope, preview.routine.resourceScope))
    }
    if (preview.input.isNotBlank()) Text(stringResource(R.string.channel_workflow_review_input, preview.input))
    RoutineWorkflowPlan.stepsFrom(preview.routine.stepsSummary).forEachIndexed { index, step ->
        Text(stringResource(R.string.channel_workflow_review_step, index + 1, step))
    }
}
