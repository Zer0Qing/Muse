package io.zer0.muse.ui.agentbot

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.automation.AutomationRuntime
import io.zer0.muse.automation.ui.VirtualDisplayHandoffPanel
import io.zer0.muse.automation.vdisplay.UiAgentDisplayControl
import io.zer0.muse.automation.vdisplay.VirtualDisplayHandoffRegistry
import io.zer0.muse.data.agentbot.AgentBotProjection
import io.zer0.muse.data.agentbot.AgentBotUiState
import io.zer0.muse.data.agentbot.AgentGoalEntity
import io.zer0.muse.data.agentbot.AgentGoalMilestone
import io.zer0.muse.data.agentbot.AgentGoalStatus
import io.zer0.muse.data.agentbot.AgentWatcherEntity
import io.zer0.muse.data.agentbot.AgentWatcherStatus
import io.zer0.muse.data.agentbot.GitHubPullRequestWatcher
import io.zer0.muse.data.agentbot.BotCardKind
import io.zer0.muse.data.agentbot.BotCardStatus
import io.zer0.muse.data.agentbot.LiveMissionProgressBus
import io.zer0.muse.data.agentbot.ReconnectActionKind
import io.zer0.muse.data.agentbot.ReconnectCardPayload
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.settings.ConfirmDeleteDialog
import io.zer0.muse.ui.common.settings.SectionLabel
import io.zer0.muse.ui.common.state.MuseProgressBar
import io.zer0.muse.ui.theme.MuseAlpha
import io.zer0.muse.ui.theme.MuseBorderWidth
import io.zer0.muse.ui.theme.MuseButtonSize
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.pill
import io.zer0.muse.ui.theme.semiLarge
import io.zer0.muse.ui.theme.statusColors
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private const val FOLLOW_UP_TAG = "WorkbenchFollowUpTab"

private val followUpJson = Json { ignoreUnknownKeys = true }

/**
 * 工作台「跟进与目标」页。
 *
 * 四个分区按用户要处理的顺序排列：先拍板，再看 Watcher 与 Goal，
 * 最后才是正在执行的实况与可折叠的沙盒终端。MuseBottomSheet 外层已带滚动，
 * 本页只使用有界的内层滚动区域。
 */
@Composable
fun WorkbenchFollowUpTab(
    projection: AgentBotProjection?,
    watchers: List<AgentWatcherEntity>,
    githubScheduleEnabled: Boolean,
    goals: List<AgentGoalEntity>,
    sandboxLogs: List<LiveMissionProgressBus.SandboxLogLine>,
    activeVirtualDisplays: List<LiveMissionProgressBus.ActiveVirtualDisplay>,
    onOpenTask: (String) -> Unit,
    onSteerTask: suspend (AgentBotUiState.TaskRow, String) -> Boolean,
    onOpenSteeringQueue: (AgentBotUiState.TaskRow) -> Unit,
    onVoiceSteerTask: (String) -> Unit,
    onSaveTaskAsRoutine: (String) -> Unit,
    onContinueTask: (String) -> Unit,
    onRetryTask: (String) -> Unit,
    onCancelTask: (String) -> Unit,
    onApprove: (AgentBotUiState.ApprovalRow) -> Unit,
    onDeny: (AgentBotUiState.ApprovalRow) -> Unit,
    onClearSandboxLogs: () -> Unit,
    onCheckWatcherNow: (String) -> Unit,
    onPauseWatcher: (String) -> Unit,
    onResumeWatcher: (String) -> Unit,
    onEndWatcher: (String) -> Unit,
    onToggleGoalMilestone: (goalId: String, milestoneId: String, done: Boolean) -> Unit,
    onRefineGoalInChat: (goalId: String, title: String) -> Unit,
    onFixReconnect: (ReconnectActionKind?) -> Unit,
    onResumeReconnect: (cardId: String, taskId: String) -> Unit,
    onDismissCard: (String) -> Unit,
    modifier: Modifier = Modifier,
    initialPreviewDisplayId: Int? = null,
) {
    var endWatcherTarget by remember { mutableStateOf<AgentWatcherEntity?>(null) }
    val nowMillis = System.currentTimeMillis()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(MusePaddings.sectionGap),
    ) {
        WorkbenchPendingSection(
            projection = projection,
            onOpenTask = onOpenTask,
            onApprove = onApprove,
            onDeny = onDeny,
            onFixReconnect = onFixReconnect,
            onResumeReconnect = onResumeReconnect,
            onDismissCard = onDismissCard,
        )
        WorkbenchWatchersSection(
            watchers = watchers,
            githubScheduleEnabled = githubScheduleEnabled,
            nowMillis = nowMillis,
            onCheckNow = onCheckWatcherNow,
            onPause = onPauseWatcher,
            onResume = onResumeWatcher,
            onEnd = { endWatcherTarget = it },
        )
        WorkbenchGoalsSection(
            goals = goals,
            onToggleMilestone = onToggleGoalMilestone,
            onRefineInChat = onRefineGoalInChat,
        )
        WorkbenchLiveSection(
            projection = projection,
            sandboxLogs = sandboxLogs,
            activeVirtualDisplays = activeVirtualDisplays,
            initialPreviewDisplayId = initialPreviewDisplayId,
            onOpenTask = onOpenTask,
            onSteerTask = onSteerTask,
            onOpenSteeringQueue = onOpenSteeringQueue,
            onVoiceSteerTask = onVoiceSteerTask,
            onSaveTaskAsRoutine = onSaveTaskAsRoutine,
            onContinueTask = onContinueTask,
            onRetryTask = onRetryTask,
            onCancelTask = onCancelTask,
            onClearSandboxLogs = onClearSandboxLogs,
        )
    }

    endWatcherTarget?.let { watcher ->
        ConfirmDeleteDialog(
            title = stringResource(R.string.agent_follow_up_watcher_end_confirm_title),
            itemName = watcher.title,
            consequence = stringResource(R.string.agent_follow_up_watcher_end_confirm_body),
            onConfirm = {
                endWatcherTarget = null
                onEndWatcher(watcher.watcherId)
            },
            onDismiss = { endWatcherTarget = null },
        )
    }
}

@Composable
private fun WorkbenchPendingSection(
    projection: AgentBotProjection?,
    onOpenTask: (String) -> Unit,
    onApprove: (AgentBotUiState.ApprovalRow) -> Unit,
    onDeny: (AgentBotUiState.ApprovalRow) -> Unit,
    onFixReconnect: (ReconnectActionKind?) -> Unit,
    onResumeReconnect: (cardId: String, taskId: String) -> Unit,
    onDismissCard: (String) -> Unit,
) {
    val approvals = projection?.pendingApprovals.orEmpty()
    val reconnectCards = projection?.cards.orEmpty().filter { card ->
        card.kind == BotCardKind.RECONNECT && card.status == BotCardStatus.ACTIVE
    }
    if (approvals.isEmpty() && reconnectCards.isEmpty()) return

    Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
        SectionLabel(text = stringResource(R.string.agent_follow_up_pending_title))
        approvals.forEach { approval ->
            AgentInlineApprovalCard(
                row = approval,
                onApprove = onApprove,
                onDeny = onDeny,
                onOpenTask = onOpenTask,
            )
        }
        reconnectCards.forEach { card ->
            val payload = remember(card.payloadJson) { ReconnectCardPayload.decode(card.payloadJson) }
            AgentReconnectCard(
                card = card,
                onFix = { onFixReconnect(payload?.action) },
                onResume = { onResumeReconnect(card.cardId, card.taskId) },
                onDismiss = onDismissCard,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkbenchWatchersSection(
    watchers: List<AgentWatcherEntity>,
    githubScheduleEnabled: Boolean,
    nowMillis: Long,
    onCheckNow: (String) -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onEnd: (AgentWatcherEntity) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
        SectionLabel(text = stringResource(R.string.agent_follow_up_watchers_title))
        if (watchers.isEmpty()) {
            Text(
                text = stringResource(R.string.agent_follow_up_watchers_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(MusePaddings.contentGap),
            )
            return@Column
        }
        watchers.forEach { watcher ->
            WatcherCard(
                watcher = watcher,
                githubScheduleEnabled = githubScheduleEnabled,
                nowMillis = nowMillis,
                onCheckNow = { onCheckNow(watcher.watcherId) },
                onPause = { onPause(watcher.watcherId) },
                onResume = { onResume(watcher.watcherId) },
                onEnd = { onEnd(watcher) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WatcherCard(
    watcher: AgentWatcherEntity,
    githubScheduleEnabled: Boolean,
    nowMillis: Long,
    onCheckNow: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onEnd: () -> Unit,
) {
    val statusColor = watcherStatusColor(watcher.status)
    Surface(
        shape = MuseShapes.semiLarge,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(MuseBorderWidth.hairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MusePaddings.cardInner),
            verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        ) {
            WatcherCardHeader(watcher = watcher, statusColor = statusColor)
            Text(
                text = watcherLastCheckedLabel(watcher.lastCheckedAt, nowMillis),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (watcher.scriptKind == GitHubPullRequestWatcher.KIND && watcher.status == AgentWatcherStatus.ACTIVE &&
                watcher.nextCheckAt > 0L
            ) {
                val next = DateUtils.getRelativeTimeSpanString(watcher.nextCheckAt, nowMillis, DateUtils.MINUTE_IN_MILLIS)
                Text(
                    text = stringResource(R.string.github_pr_watcher_next_check, next.toString()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            WatcherCardOutcome(watcher = watcher, githubScheduleEnabled = githubScheduleEnabled)
            WatcherCardActions(
                watcher = watcher,
                onCheckNow = onCheckNow,
                onPause = onPause,
                onResume = onResume,
                onEnd = onEnd,
            )
        }
    }
}

@Composable
private fun WatcherCardHeader(watcher: AgentWatcherEntity, statusColor: androidx.compose.ui.graphics.Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
    ) {
        Icon(
            imageVector = MuseIcons.timer,
            contentDescription = null,
            tint = statusColor,
            modifier = Modifier.size(MuseIconSizes.iconSmall),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = watcher.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(
                    R.string.agent_follow_up_watcher_meta,
                    watcherTargetLabel(watcher),
                    watcher.intervalMinutes,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        StatusPill(label = watcherStatusLabel(watcher.status), color = statusColor)
    }
}

internal fun isWatcherNotificationPausedBySchedule(
    watcher: AgentWatcherEntity,
    githubScheduleEnabled: Boolean,
): Boolean = !githubScheduleEnabled &&
    watcher.scriptKind == GitHubPullRequestWatcher.KIND &&
    watcher.lastError.startsWith(AgentWatcherStatus.WATCHER_NOTIFY_PENDING_PREFIX)

@Composable
private fun WatcherCardOutcome(watcher: AgentWatcherEntity, githubScheduleEnabled: Boolean) {
    val pausedBySchedule = isWatcherNotificationPausedBySchedule(watcher, githubScheduleEnabled)
    val watcherErrorText = when {
        pausedBySchedule -> stringResource(R.string.agent_follow_up_watcher_notify_paused)
        else -> when (watcher.lastError) {
        AgentWatcherStatus.ERROR_REMOTE_REVOCATION_PENDING -> stringResource(R.string.agent_follow_up_watcher_remote_pending)
        AgentWatcherStatus.ERROR_REMOTE_BINDING_UNKNOWN -> stringResource(R.string.agent_follow_up_watcher_remote_unknown)
        else -> when {
            watcher.lastError.startsWith(AgentWatcherStatus.WATCHER_NOTIFY_PENDING_PREFIX) ->
                stringResource(R.string.agent_follow_up_watcher_notify_pending)
            watcher.lastError.isNotBlank() ->
                stringResource(R.string.agent_follow_up_watcher_last_error, watcher.lastError)
            else -> null
        }
        }
    }
    when {
        watcherErrorText != null -> Text(
            text = watcherErrorText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.statusColors.error,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        watcher.lastResult.isNotBlank() -> Text(
            text = stringResource(
                R.string.agent_follow_up_watcher_last_result,
                if (watcher.scriptKind == GitHubPullRequestWatcher.KIND) {
                    GitHubPullRequestWatcher.describeSnapshot(watcher.lastResult, java.util.Locale.getDefault().language)
                } else {
                    watcher.lastResult
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WatcherCardActions(
    watcher: AgentWatcherEntity,
    onCheckNow: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onEnd: () -> Unit,
) {
    if (watcher.status == AgentWatcherStatus.ENDED) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(MusePaddings.labelVerticalGap),
        verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap),
    ) {
        MuseCapsuleButton(
            text = stringResource(R.string.agent_follow_up_watcher_check_now),
            onClick = onCheckNow,
            leadingIcon = MuseIcons.refresh,
            variant = IosCapsuleButtonVariant.Secondary,
            fillWidth = false,
            size = MuseButtonSize.Compact,
        )
        MuseCapsuleButton(
            text = stringResource(
                if (watcher.status == AgentWatcherStatus.ACTIVE) {
                    R.string.agent_follow_up_watcher_pause
                } else {
                    R.string.agent_follow_up_watcher_resume
                },
            ),
            onClick = if (watcher.status == AgentWatcherStatus.ACTIVE) onPause else onResume,
            leadingIcon = if (watcher.status == AgentWatcherStatus.ACTIVE) MuseIcons.pause else MuseIcons.play,
            variant = IosCapsuleButtonVariant.Secondary,
            fillWidth = false,
            size = MuseButtonSize.Compact,
        )
        MuseCapsuleButton(
            text = stringResource(R.string.agent_follow_up_watcher_end),
            onClick = onEnd,
            leadingIcon = MuseIcons.trash,
            destructive = true,
            fillWidth = false,
            size = MuseButtonSize.Compact,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkbenchGoalsSection(
    goals: List<AgentGoalEntity>,
    onToggleMilestone: (goalId: String, milestoneId: String, done: Boolean) -> Unit,
    onRefineInChat: (goalId: String, title: String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
        SectionLabel(text = stringResource(R.string.agent_follow_up_goals_title))
        if (goals.isEmpty()) {
            Text(
                text = stringResource(R.string.agent_follow_up_goals_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(MusePaddings.contentGap),
            )
            return@Column
        }
        goals.forEach { goal ->
            GoalCard(
                goal = goal,
                onToggleMilestone = { milestoneId, done ->
                    onToggleMilestone(goal.goalId, milestoneId, done)
                },
                onRefineInChat = { onRefineInChat(goal.goalId, goal.title) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GoalCard(goal: AgentGoalEntity, onToggleMilestone: (milestoneId: String, done: Boolean) -> Unit, onRefineInChat: () -> Unit) {
    val milestones = remember(goal.milestonesJson) { decodeGoalMilestones(goal.milestonesJson) }
    val statusColor = goalStatusColor(goal.status)
    Surface(
        shape = MuseShapes.semiLarge,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(MuseBorderWidth.hairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MusePaddings.cardInner),
            verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
            ) {
                Icon(
                    imageVector = MuseIcons.circleCheck,
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                )
                Text(
                    text = goal.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                StatusPill(label = goalStatusLabel(goal.status), color = statusColor)
            }
            if (goal.description.isNotBlank()) {
                Text(
                    text = goal.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
            ) {
                Text(
                    text = stringResource(R.string.agent_follow_up_goal_progress, goal.progress),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                MuseProgressBar(
                    progress = goal.progress.coerceIn(0, 100) / 100f,
                    modifier = Modifier.weight(1f),
                )
            }
            if (milestones.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.agent_follow_up_goal_milestones),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                milestones.forEach { milestone ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MusePaddings.tightGap),
                    ) {
                        MuseTactileButton(
                            icon = if (milestone.done) MuseIcons.circleCheck else MuseIcons.circle,
                            onClick = { onToggleMilestone(milestone.id, !milestone.done) },
                            contentDescription = milestone.title,
                            tint = if (milestone.done) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            size = MuseIconSizes.touchTarget,
                            iconSize = MuseIconSizes.iconSmall,
                        )
                        Text(
                            text = milestone.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (milestone.done) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.labelVerticalGap),
                verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap),
            ) {
                MuseCapsuleButton(
                    text = stringResource(R.string.agent_follow_up_goal_refine),
                    onClick = onRefineInChat,
                    leadingIcon = MuseIcons.edit,
                    variant = IosCapsuleButtonVariant.Secondary,
                    fillWidth = false,
                    size = MuseButtonSize.Compact,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkbenchLiveSection(
    projection: AgentBotProjection?,
    sandboxLogs: List<LiveMissionProgressBus.SandboxLogLine>,
    activeVirtualDisplays: List<LiveMissionProgressBus.ActiveVirtualDisplay>,
    initialPreviewDisplayId: Int?,
    onOpenTask: (String) -> Unit,
    onSteerTask: suspend (AgentBotUiState.TaskRow, String) -> Boolean,
    onOpenSteeringQueue: (AgentBotUiState.TaskRow) -> Unit,
    onVoiceSteerTask: (String) -> Unit,
    onSaveTaskAsRoutine: (String) -> Unit,
    onContinueTask: (String) -> Unit,
    onRetryTask: (String) -> Unit,
    onCancelTask: (String) -> Unit,
    onClearSandboxLogs: () -> Unit,
) {
    var previewDisplayId by rememberSaveable(initialPreviewDisplayId) { mutableStateOf(initialPreviewDisplayId) }
    var terminalExpanded by rememberSaveable { mutableStateOf(false) }
    val handoffs by VirtualDisplayHandoffRegistry.handoffsFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val activeTasks = projection?.let { it.inProgress + it.needsAction }.orEmpty()
    val activeTaskIds = activeTasks.mapTo(hashSetOf()) { it.taskId }
    val visibleDisplays = activeVirtualDisplays.filter { it.taskId.isBlank() || it.taskId in activeTaskIds }
    val activeDisplayIds = activeVirtualDisplays.mapTo(hashSetOf()) { it.displayId }
    val finishedDisplays = handoffs.filterNot { it.displayId in activeDisplayIds || it.isExpired(System.currentTimeMillis()) }

    Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
        SectionLabel(text = stringResource(R.string.agent_follow_up_live_title))
        if (activeTasks.isEmpty() && visibleDisplays.isEmpty() && finishedDisplays.isEmpty() && sandboxLogs.isEmpty()) {
            Text(
                text = stringResource(R.string.agent_follow_up_live_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(MusePaddings.contentGap),
            )
        } else {
            LiveMissionTaskList(
                tasks = activeTasks,
                activeVirtualDisplays = visibleDisplays,
                onOpenTask = onOpenTask,
                onOpenComputer = { previewDisplayId = it },
                onSteerTask = onSteerTask,
                onOpenSteeringQueue = onOpenSteeringQueue,
                onVoiceSteerTask = onVoiceSteerTask,
                onSaveTaskAsRoutine = onSaveTaskAsRoutine,
                onContinueTask = onContinueTask,
                onRetryTask = onRetryTask,
                onCancelTask = onCancelTask,
            )
        }
        for (display in visibleDisplays) {
            key(display.displayId, display.control) {
                LiveVirtualDisplayCard(
                    displayId = display.displayId,
                    packageName = display.packageName,
                    previewOpen = previewDisplayId == display.displayId,
                    finishedHandoff = false,
                    control = display.control,
                    onVoiceSteer = display.taskId.takeIf { it.isNotBlank() }?.let { taskId -> { onVoiceSteerTask(taskId) } },
                    onTogglePreview = { previewDisplayId = display.displayId.takeUnless { it == previewDisplayId } },
                    onClose = { previewDisplayId = null },
                )
            }
        }
        for (display in finishedDisplays) {
            LiveVirtualDisplayCard(
                displayId = display.displayId,
                packageName = display.packageName,
                previewOpen = previewDisplayId == display.displayId,
                finishedHandoff = true,
                onTogglePreview = { previewDisplayId = display.displayId.takeUnless { it == previewDisplayId } },
                onClose = {
                    scope.launch {
                        val removed = VirtualDisplayHandoffRegistry.take(display.displayId, System.currentTimeMillis())
                        if (removed != null) AutomationRuntime.destroy(removed.displayId)
                        previewDisplayId = null
                    }
                },
            )
        }
        if (sandboxLogs.isNotEmpty()) {
            SandboxLogsCard(
                logs = sandboxLogs,
                expanded = terminalExpanded,
                onToggle = { terminalExpanded = !terminalExpanded },
                onClear = onClearSandboxLogs,
            )
        }
    }
}

@Composable
private fun LiveMissionTaskList(
    tasks: List<AgentBotUiState.TaskRow>,
    activeVirtualDisplays: List<LiveMissionProgressBus.ActiveVirtualDisplay>,
    onOpenTask: (String) -> Unit,
    onOpenComputer: (Int) -> Unit,
    onSteerTask: suspend (AgentBotUiState.TaskRow, String) -> Boolean,
    onOpenSteeringQueue: (AgentBotUiState.TaskRow) -> Unit,
    onVoiceSteerTask: (String) -> Unit,
    onSaveTaskAsRoutine: (String) -> Unit,
    onContinueTask: (String) -> Unit,
    onRetryTask: (String) -> Unit,
    onCancelTask: (String) -> Unit,
) {
    tasks.forEach { task ->
        val display = activeVirtualDisplays.firstOrNull { it.taskId == task.taskId }
        val openPreview: () -> Unit = { if (display != null) onOpenComputer(display.displayId) else onOpenTask(task.taskId) }
        AgentLiveMissionCard(
            row = task,
            onOpenDetails = onOpenTask,
            onOpenComputer = openPreview,
            onSteer = onSteerTask,
            onOpenSteeringQueue = onOpenSteeringQueue,
            onVoiceSteer = onVoiceSteerTask,
            onSaveAsRoutine = onSaveTaskAsRoutine,
            onContinue = onContinueTask,
            onRetry = onRetryTask,
            onCancel = onCancelTask,
            activeVirtualDisplay = display,
            onOpenVirtualDisplay = openPreview,
        )
    }
}

@Composable
private fun LiveVirtualDisplayCard(
    displayId: Int,
    packageName: String,
    previewOpen: Boolean,
    finishedHandoff: Boolean,
    onTogglePreview: () -> Unit,
    onClose: () -> Unit,
    control: UiAgentDisplayControl? = null,
    onVoiceSteer: (() -> Unit)? = null,
) {
    val controlState = control?.state?.collectAsStateWithLifecycle()?.value?.takeIf { it.displayId == displayId }
    val userControlsScreen = controlState?.owner == UiAgentDisplayControl.Owner.USER
    val scope = rememberCoroutineScope()
    var changingOwner by remember(control) { mutableStateOf(false) }
    var ownerChangeFailed by remember(control) { mutableStateOf(false) }

    suspend fun runManualInput(action: suspend () -> Boolean): Boolean {
        if (finishedHandoff) return action()
        val observed = controlState ?: return false
        return control?.runForUser(observed, action) ?: false
    }

    Surface(
        shape = MuseShapes.semiLarge,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = MuseAlpha.mutedSurface),
        border = BorderStroke(MuseBorderWidth.hairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MusePaddings.cardInner),
            verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
            ) {
                Icon(
                    imageVector = MuseIcons.deviceMobile,
                    contentDescription = null,
                    tint = MaterialTheme.statusColors.info,
                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                )
                Text(
                    text = packageName.ifBlank { stringResource(R.string.agent_hub_computer_vdisplay_title) },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                MuseCapsuleButton(
                    text = stringResource(
                        when {
                            previewOpen -> R.string.automation_vdisplay_hide_preview
                            finishedHandoff -> R.string.agent_hub_computer_vdisplay_takeover
                            else -> R.string.automation_vdisplay_show_preview
                        },
                    ),
                    onClick = onTogglePreview,
                    variant = IosCapsuleButtonVariant.Secondary,
                    fillWidth = false,
                    size = MuseButtonSize.Compact,
                )
            }
            if (control != null && controlState != null &&
                controlState.owner != UiAgentDisplayControl.Owner.CLOSED && (previewOpen || userControlsScreen)
            ) {
                if (userControlsScreen || ownerChangeFailed) {
                    Text(
                        text = stringResource(if (ownerChangeFailed) R.string.automation_vdisplay_control_changed else R.string.automation_vdisplay_user_controls),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (userControlsScreen && onVoiceSteer != null) {
                    MuseCapsuleButton(
                        text = stringResource(R.string.agent_steer_voice_title),
                        onClick = onVoiceSteer,
                        variant = IosCapsuleButtonVariant.Secondary,
                        fillWidth = false,
                        size = MuseButtonSize.Compact,
                    )
                }
                MuseCapsuleButton(
                    text = stringResource(
                        if (userControlsScreen) R.string.automation_vdisplay_return_to_agent else R.string.automation_vdisplay_take_control,
                    ),
                    enabled = !changingOwner,
                    loading = changingOwner,
                    onClick = {
                        changingOwner = true
                        ownerChangeFailed = false
                        scope.launch {
                            try {
                                val changed = if (userControlsScreen) control.returnToAssistant(controlState)
                                else control.takeOver(controlState)
                                ownerChangeFailed = !changed
                            } finally {
                                changingOwner = false
                            }
                        }
                    },
                    variant = IosCapsuleButtonVariant.Secondary,
                    fillWidth = false,
                    size = MuseButtonSize.Compact,
                )
            }
            if (previewOpen) {
                key(controlState?.revision) {
                    VirtualDisplayHandoffPanel(
                        displayId = displayId,
                        packageName = packageName,
                        screenshot = { AutomationRuntime.screenshot(displayId) },
                        tap = { x, y -> runManualInput { AutomationRuntime.tap(displayId, x, y) } },
                        swipe = { x1, y1, x2, y2 -> runManualInput { AutomationRuntime.swipe(displayId, x1, y1, x2, y2) } },
                        keyEvent = { name -> runManualInput { AutomationRuntime.keyEvent(displayId, name) } },
                        inputText = { text -> runManualInput { AutomationRuntime.inputText(displayId, text) } },
                        bringToMain = { AutomationRuntime.launchOnMain(packageName) },
                        onClose = onClose,
                        interactive = finishedHandoff || userControlsScreen,
                        showHandoffActions = finishedHandoff,
                    )
                }
            }
        }
    }
}

@Composable
private fun SandboxLogsCard(
    logs: List<LiveMissionProgressBus.SandboxLogLine>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onClear: () -> Unit,
) {
    Surface(
        shape = MuseShapes.semiLarge,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = MuseAlpha.mutedSurface),
        border = BorderStroke(MuseBorderWidth.hairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MusePaddings.cardInner),
            verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
            ) {
                Icon(
                    imageVector = MuseIcons.terminal,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(MuseIconSizes.iconSmall),
                )
                Text(
                    text = stringResource(R.string.agent_follow_up_terminal_title),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(R.string.agent_follow_up_terminal_lines, logs.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    imageVector = if (expanded) MuseIcons.chevronUp else MuseIcons.chevronDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(MuseIconSizes.iconSmallTiny),
                )
            }
            if (expanded) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    MuseCapsuleButton(
                        text = stringResource(R.string.agent_hub_computer_clear_logs),
                        onClick = onClear,
                        variant = IosCapsuleButtonVariant.Text,
                        fillWidth = false,
                        size = MuseButtonSize.Compact,
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = MusePaddings.dialogContentMaxHeight)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap),
                ) {
                    logs.takeLast(80).forEach { line ->
                        Text(
                            text = "[${line.source}] ${line.text}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = if (line.isError) {
                                MaterialTheme.statusColors.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(label: String, color: androidx.compose.ui.graphics.Color) {
    Surface(
        shape = MuseShapes.pill,
        color = color.copy(alpha = MuseAlpha.statusTint),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(
                horizontal = MusePaddings.contentGap,
                vertical = MusePaddings.tinyGap,
            ),
        )
    }
}

@Composable
private fun watcherStatusLabel(status: String): String = when (status) {
    AgentWatcherStatus.ACTIVE -> stringResource(R.string.agent_follow_up_watcher_status_active)
    AgentWatcherStatus.PAUSED -> stringResource(R.string.agent_follow_up_watcher_status_paused)
    AgentWatcherStatus.ERROR -> stringResource(R.string.agent_follow_up_watcher_status_error)
    AgentWatcherStatus.ENDED -> stringResource(R.string.agent_follow_up_watcher_status_ended)
    else -> stringResource(R.string.agent_follow_up_watcher_status_ended)
}

@Composable
private fun watcherStatusColor(status: String): androidx.compose.ui.graphics.Color = when (status) {
    AgentWatcherStatus.ACTIVE -> MaterialTheme.statusColors.success
    AgentWatcherStatus.PAUSED -> MaterialTheme.statusColors.warning
    AgentWatcherStatus.ERROR -> MaterialTheme.statusColors.error
    AgentWatcherStatus.ENDED -> MaterialTheme.statusColors.neutral
    else -> MaterialTheme.statusColors.neutral
}

@Composable
private fun watcherTargetLabel(watcher: AgentWatcherEntity): String = if (watcher.computeTarget.equals("cloud", ignoreCase = true)) {
    stringResource(R.string.agent_follow_up_watcher_target_cloud)
} else {
    stringResource(R.string.agent_follow_up_watcher_target_local)
}

@Composable
private fun watcherLastCheckedLabel(lastCheckedAt: Long, nowMillis: Long): String = if (lastCheckedAt > 0L) {
    stringResource(
        R.string.agent_follow_up_watcher_last_checked,
        DateUtils.getRelativeTimeSpanString(
            lastCheckedAt,
            nowMillis,
            DateUtils.MINUTE_IN_MILLIS,
        ).toString(),
    )
} else {
    stringResource(R.string.agent_follow_up_watcher_never_checked)
}

@Composable
private fun goalStatusLabel(status: String): String = when (status) {
    AgentGoalStatus.ACTIVE -> stringResource(R.string.agent_follow_up_goal_status_active)
    AgentGoalStatus.PAUSED -> stringResource(R.string.agent_follow_up_goal_status_paused)
    AgentGoalStatus.ACHIEVED -> stringResource(R.string.agent_follow_up_goal_status_achieved)
    AgentGoalStatus.ABANDONED -> stringResource(R.string.agent_follow_up_goal_status_abandoned)
    else -> stringResource(R.string.agent_follow_up_goal_status_active)
}

@Composable
private fun goalStatusColor(status: String): androidx.compose.ui.graphics.Color = when (status) {
    AgentGoalStatus.ACTIVE -> MaterialTheme.colorScheme.primary
    AgentGoalStatus.PAUSED -> MaterialTheme.statusColors.warning
    AgentGoalStatus.ACHIEVED -> MaterialTheme.statusColors.success
    AgentGoalStatus.ABANDONED -> MaterialTheme.statusColors.neutral
    else -> MaterialTheme.colorScheme.primary
}

private fun decodeGoalMilestones(raw: String): List<AgentGoalMilestone> {
    val text = raw.trim()
    if (text.isBlank()) return emptyList()
    return runCatching {
        followUpJson.decodeFromString(ListSerializer(AgentGoalMilestone.serializer()), text)
    }.onFailure { error ->
        Logger.w(FOLLOW_UP_TAG, "解析目标里程碑失败: ${error.message}")
    }.getOrDefault(emptyList())
}
