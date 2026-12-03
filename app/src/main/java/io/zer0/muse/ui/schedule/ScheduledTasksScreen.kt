@file:Suppress("FunctionNaming", "LongMethod", "LongParameterList")
@file:OptIn(ExperimentalLayoutApi::class)

package io.zer0.muse.ui.schedule

import io.zer0.muse.ui.common.form.MuseTactileButton
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.assistant.AssistantEntity
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.schedule.AutomationConfig
import io.zer0.muse.data.schedule.AutomationConfig.toAction
import io.zer0.muse.data.schedule.AutomationConfig.toCondition
import io.zer0.muse.data.schedule.AutomationConfig.toIdsJson
import io.zer0.muse.data.schedule.AutomationConfig.toIdsList
import io.zer0.muse.data.schedule.AutomationConfig.toJson
import io.zer0.muse.data.schedule.SCHEDULED_TASK_IN_PROGRESS
import io.zer0.muse.data.schedule.ScheduledTaskDao
import io.zer0.muse.data.schedule.ScheduledTaskEntity
import io.zer0.muse.data.schedule.ScheduledTaskExecutionDao
import io.zer0.muse.data.schedule.ScheduledTaskExecutionEntity
import io.zer0.muse.data.schedule.ScheduledTaskNoticeStatus
import io.zer0.muse.data.schedule.TaskIdName
import io.zer0.muse.data.schedule.pausedCopy
import io.zer0.muse.data.schedule.parseScheduledToolParameters
import io.zer0.muse.data.schedule.scheduledNoticeStatus
import io.zer0.muse.data.schedule.scheduledText
import io.zer0.muse.schedule.BackgroundWakeDiagnostics
import io.zer0.muse.schedule.CronExpression
import io.zer0.muse.schedule.DailyScheduleTimes
import io.zer0.muse.schedule.ScheduledTaskRunner
import io.zer0.muse.schedule.WakeDiagnostics
import io.zer0.muse.schedule.WakeState
import io.zer0.muse.schedule.WakeStopReason
import io.zer0.muse.schedule.WakeWorkEntry
import io.zer0.muse.schedule.WakeWorkKind
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.findActivity
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseAnchoredMenu
import io.zer0.muse.ui.common.form.MuseBottomSheet
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseFloatingButton
import io.zer0.muse.ui.common.form.MuseSwitch
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.navigation.MuseTopBar
import io.zer0.muse.ui.common.settings.ConfirmDeleteDialog
import io.zer0.muse.ui.common.state.MuseEmptyState
import io.zer0.muse.ui.common.state.MuseErrorStateBox
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.theme.MuseAnimation
import io.zer0.muse.ui.theme.MuseButtonSize
import io.zer0.muse.ui.theme.MuseDateFormats
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MuseMotion
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.ui.theme.MuseStatusColors
import io.zer0.muse.ui.theme.huge
import io.zer0.muse.ui.theme.statusColors
import io.zer0.muse.ui.theme.titleSmallStrong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.koin.compose.koinInject
import java.text.SimpleDateFormat
import java.time.LocalTime
import java.util.Calendar
import java.util.Date
import java.util.UUID
import java.util.Locale

/**
 * v1.104: 把 5 字段 Cron 表达式转为人类可读的中文描述。
 *
 * 覆盖常见模式:每天/每小时/每分钟/工作日/周末/指定星期/指定日期。
 * 不覆盖的复杂表达式返回 null(UI 不显示描述,回退到原始表达式)。
 * 字段顺序:minute hour day-of-month month day-of-week
 */
private fun describeCron(expr: String, res: Resources): String? {
    val parts = expr.trim().split(Regex("\\s+"))
    if (parts.size != 5) return null
    val (minute, hour, dom, month, dow) = parts

    fun weekdayName(day: String): String? = when (day) {
        "0", "7" -> res.getString(R.string.schedule_cron_sun)
        "1" -> res.getString(R.string.schedule_cron_mon)
        "2" -> res.getString(R.string.schedule_cron_tue)
        "3" -> res.getString(R.string.schedule_cron_wed)
        "4" -> res.getString(R.string.schedule_cron_thu)
        "5" -> res.getString(R.string.schedule_cron_fri)
        "6" -> res.getString(R.string.schedule_cron_sat)
        else -> null
    }
    fun fmtTime(h: String, m: String): String {
        val hh = h.padStart(2, '0')
        val mm = m.padStart(2, '0')
        return "$hh:$mm"
    }

    // 每天 H:M
    if (dom == "*" && month == "*" && dow == "*" && minute != "*" && hour != "*" && !minute.contains("-") && !hour.contains("-")) {
        return res.getString(R.string.schedule_cron_daily, fmtTime(hour, minute))
    }
    // 每小时 M 分
    if (hour == "*" && dom == "*" && month == "*" && dow == "*" && minute != "*" && !minute.contains("-")) {
        return res.getString(R.string.schedule_cron_hourly, minute)
    }
    // 每分钟
    if (minute == "*" && hour == "*" && dom == "*" && month == "*" && dow == "*") {
        return res.getString(R.string.schedule_cron_every_minute)
    }
    // 工作日 H:M(dow = 1-5)
    if (dom == "*" && month == "*" && dow == "1-5" && minute != "*" && hour != "*" && !minute.contains("-") && !hour.contains("-")) {
        return res.getString(R.string.schedule_cron_workday, fmtTime(hour, minute))
    }
    // 周末 H:M(dow = 0,6 或 6,0)
    if (dom == "*" && month == "*" && (dow == "0,6" || dow == "6,0") && minute != "*" && hour != "*" && !minute.contains("-") && !hour.contains("-")) {
        return res.getString(R.string.schedule_cron_weekend, fmtTime(hour, minute))
    }
    // 指定星期 H:M(dow 是单个数字或逗号列表)
    if (dom == "*" && month == "*" && dow != "*" && minute != "*" && hour != "*" && !minute.contains("-") && !hour.contains("-")) {
        val dayNames = dow.split(",").mapNotNull { weekdayName(it.trim()) }
        if (dayNames.isNotEmpty()) {
            return res.getString(R.string.schedule_cron_weekdays, dayNames.joinToString("、"), fmtTime(hour, minute))
        }
    }
    // 每月指定日 H:M
    if (dom != "*" && month == "*" && dow == "*" && minute != "*" && hour != "*" && !minute.contains("-") && !hour.contains("-") && !dom.contains("-")) {
        return res.getString(R.string.schedule_cron_monthly, dom, fmtTime(hour, minute))
    }
    return null
}

// M-SC2 修复: interval 原先直接显示英文值(once/hourly/daily/weekly/cron),
// 现统一映射为中文标签,避免用户看到原始枚举值
@Composable
private fun intervalToLabel(interval: String): String = when (interval) {
    "once" -> stringResource(R.string.schedule_interval_once)
    "hourly" -> stringResource(R.string.schedule_interval_hourly)
    "daily" -> stringResource(R.string.schedule_interval_daily)
    "weekly" -> stringResource(R.string.schedule_interval_weekly)
    "cron" -> stringResource(R.string.schedule_interval_cron)
    else -> interval
}

/**
 * U-13: CALL_TOOL 动作的常见工具速填模板(帮用户在高级页避免手写内部 toolId/JSON)。
 * 仅收录稳定、公开的公共工具(对应 ToolRegistry.BUILT_IN_TOOL_IDS),不含高风险工具。
 */
private data class ToolTemplate(
    val id: String,
    @androidx.annotation.StringRes val labelRes: Int,
    val paramsJson: String,
)

private val TOOL_TEMPLATES = listOf(
    ToolTemplate("get_current_time", R.string.audit_schedule_template_time, "{\"timezone\":\"Asia/Shanghai\"}"),
    ToolTemplate("calculator", R.string.audit_schedule_template_calculate, "{\"expression\":\"1+2*3\"}"),
    ToolTemplate("browser_navigate", R.string.audit_schedule_template_webpage, "{\"url\":\"https://example.com\"}"),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduledTasksScreen(
    onBack: () -> Unit,
    initialTaskId: String? = null,
    initialExecutionId: String? = null,
    dao: ScheduledTaskDao = koinInject(),
    executionDao: ScheduledTaskExecutionDao = koinInject(),
    assistantRepository: AssistantRepository = koinInject(),
    runner: ScheduledTaskRunner = koinInject(),
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val listState = rememberLazyListState()
    // v1.48: h13 initialValue 用 null,首次进入显示加载态而非闪空状态
    // ST-01: DAO Flow 加错误捕获 + 重试。loadError 独立于 produceState,
    // producer 仅在 retryKey 变化时重启,避免在 producer 内写 loadError 触发重组死循环。
    var tasksRetryKey by remember { mutableStateOf(0) }
    var tasksLoadError by remember { mutableStateOf<String?>(null) }
    val tasks by produceState<List<ScheduledTaskEntity>?>(null, tasksRetryKey) {
        value = null
        try {
            dao.observeAll().collect { value = it }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            tasksLoadError = e.message ?: context.getString(R.string.common_load_failed)
        }
    }
    // 助手列表(用于新建/编辑任务时选择执行助手)
    val assistants by assistantRepository.observeAll.collectAsStateWithLifecycle(initialValue = emptyList())
    var showCreate by remember { mutableStateOf(false) }
    var taskToEdit by remember { mutableStateOf<ScheduledTaskEntity?>(null) }
    var taskCopy by remember { mutableStateOf<ScheduledTaskEntity?>(null) }
    var showWakeDiagnostics by rememberSaveable { mutableStateOf(false) }
    var detailsTaskId by rememberSaveable(initialTaskId, initialExecutionId) { mutableStateOf(initialTaskId) }
    var detailsExecutionId by rememberSaveable(initialTaskId, initialExecutionId) { mutableStateOf(initialExecutionId) }

    io.zer0.muse.ui.common.surface.MusePageScaffold(
        topBar = {
            MuseTopBar(
                title = stringResource(R.string.schedule_title),
                onBack = onBack,
                largeTitle = true,
                actions = {
                    // 后台唤醒状态:后台调度不可见时,用户只能靠猜。只读面板,不改动任何调度。
                    MuseTactileButton(
                        icon = MuseIcons.gauge,
                        onClick = { showWakeDiagnostics = true },
                        contentDescription = stringResource(R.string.wake_diagnostics_open),
                    )
                },
            )
        },
        floatingActionButton = {
            // L-SC5: 使用 MuseFloatingButton,与应用风格一致
            MuseFloatingButton(
                icon = MuseIcons.plus,
                onClick = { showCreate = true },
                contentDescription = stringResource(R.string.schedule_new_task),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        val tasksList = tasks
        // ST-01: 加载失败错误态 + 重试(仅在无数据时显示,避免与已有列表重叠)
        if (tasksLoadError != null && tasksList == null) {
            Box(
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                MuseErrorStateBox(
                    message = tasksLoadError.orEmpty(),
                    onRetry = {
                        tasksLoadError = null
                        tasksRetryKey++
                    },
                )
            }
        } else if (tasksList == null) {
            // v1.48: h13 首次加载显示居中加载指示器
            Column(
                Modifier.fillMaxSize().padding(innerPadding),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MuseSpinner()
            }
        } else if (tasksList.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(innerPadding),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MuseEmptyState(
                    icon = MuseIcons.clock,
                    title = stringResource(R.string.schedule_empty_title),
                    actionText = stringResource(R.string.schedule_new_task),
                    onAction = { showCreate = true },
                )
            }
        } else {
            LaunchedEffect(initialTaskId, tasksList) {
                val targetIndex = initialTaskId?.let { id -> tasksList.indexOfFirst { it.id == id } } ?: -1
                if (targetIndex >= 0) {
                    listState.scrollToItem(targetIndex)
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(tasksList, key = { it.id }) { task ->
                    TaskCard(
                        task = task,
                        executionDao = executionDao,
                        runner = runner,
                        initiallyExpanded = task.id == initialTaskId,
                        onOpenExecution = { execution ->
                            detailsTaskId = task.id
                            detailsExecutionId = execution.id
                        },
                        onToggle = { enabled -> scope.launch { dao.setEnabled(task.id, enabled) } },
                        onEdit = { taskToEdit = it },
                        onDuplicate = {
                            taskCopy = task.pausedCopy(
                                id = "task-" + UUID.randomUUID(),
                                name = context.getString(R.string.schedule_copy_name, task.name),
                                now = System.currentTimeMillis(),
                            )
                        },
                        onDelete = {
                            scope.launch {
                                executionDao.deleteByTaskId(task.id)
                                dao.delete(task.id)
                                MuseToast.show(context.getString(R.string.schedule_deleted))
                            }
                        },
                    )
                }
            }
        }
    }

    // 新建任务弹窗
    if (showCreate) {
        TaskDialog(
            existingTask = null,
            assistants = assistants,
            onDismiss = { showCreate = false },
            onSave = { task ->
                scope.launch {
                    resultOf { check(dao.saveConfiguration(task, expected = null)) }
                        .onSuccess { showCreate = false }
                        .onError { _, error ->
                            Logger.w("ScheduledTasks", "Could not create task", error)
                            MuseToast.show(context.getString(R.string.schedule_save_failed))
                        }
                }
            },
        )
    }
    // 编辑任务弹窗(传入现有 task 时预填字段)
    (taskToEdit ?: taskCopy)?.let { editing ->
        val copying = taskCopy?.id == editing.id
        TaskDialog(
            existingTask = editing,
            copying = copying,
            assistants = assistants,
            onDismiss = {
                taskToEdit = null
                taskCopy = null
            },
            onSave = { task ->
                scope.launch {
                    resultOf { dao.saveConfiguration(task, expected = editing.takeUnless { copying }) }.onSuccess { saved ->
                        if (saved) {
                            if (copying) MuseToast.show(context.getString(R.string.schedule_copy_paused))
                            taskToEdit = null
                            taskCopy = null
                        } else {
                            MuseToast.show(context.getString(R.string.schedule_save_conflict))
                        }
                    }.onError { _, error ->
                        Logger.w("ScheduledTasks", "Could not save task: " + error?.javaClass?.simpleName)
                        MuseToast.show(context.getString(R.string.schedule_save_failed))
                    }
                }
            },
        )
    }
    if (showWakeDiagnostics) {
        BackgroundWakeSheet(onDismiss = { showWakeDiagnostics = false })
    }
    val taskId = detailsTaskId
    val executionId = detailsExecutionId
    if (taskId != null && executionId != null) key(taskId, executionId) {
        ExecutionDetailsDialog(
            taskId = taskId,
            executionId = executionId,
            taskName = tasks?.firstOrNull { it.id == taskId }?.name,
            executionDao = executionDao,
            onDismiss = { detailsExecutionId = null },
        )
    }
}

@Composable
private fun TaskCard(
    task: ScheduledTaskEntity,
    executionDao: ScheduledTaskExecutionDao,
    runner: ScheduledTaskRunner,
    initiallyExpanded: Boolean = false,
    onOpenExecution: (ScheduledTaskExecutionEntity) -> Unit,
    onToggle: (Boolean) -> Unit,
    onEdit: (ScheduledTaskEntity) -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    // P1-7: 任务项可展开,展示最近 5 次执行历史
    var expanded by rememberSaveable(task.id) { mutableStateOf(initiallyExpanded) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // U-25: "查看全部历史"对话框状态
    var showAllHistory by remember { mutableStateOf(false) }
    // "立即执行"按钮的执行中状态(调试用,调用 ScheduledTaskRunner.executeTask)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var executing by remember { mutableStateOf(false) }

    val executionsFlow = remember(executionDao, task.id, expanded) {
        if (expanded) executionDao.observeByTaskId(task.id, limit = 20) else flowOf(emptyList())
    }
    val executions by executionsFlow.collectAsStateWithLifecycle(initialValue = emptyList())

    val enabledTint = if (task.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Surface(
        shape = MuseShapes.extraLarge,
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(0.6.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            // 头部:状态图标砖 + 名称/内容 + 启停开关(点击整行展开执行历史)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(MuseShapes.small)
                        .background(enabledTint.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = MuseIcons.clock,
                        contentDescription = null,
                        tint = enabledTint,
                        modifier = Modifier.size(MuseIconSizes.iconSmall),
                    )
                }
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = task.name,
                        style = MaterialTheme.typography.titleSmallStrong,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // 不再预览 prompt 前 80 字：定时任务的识别靠名字，
                    // 而 80 字截断的 prompt 既读不成句子，也占掉一整行。
                    // 要确认任务内容就点开编辑。
                }
                MuseSwitch(checked = task.enabled, onCheckedChange = onToggle)
            }

            // 元信息只留两个：周期 + 下次执行。
            // 「上次执行」在卡片展开后的执行历史里有完整记录，这里再挂一个时间戳
            // 只是让每张卡多一个 chip —— 用户判断「这个任务还活着吗」看的是下次执行。
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 68.dp, end = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TaskMetaChip(text = intervalToLabel(task.interval))
                NextRunChip(task)
            }

            Spacer(Modifier.size(10.dp))

            // 操作行:立即执行 / 编辑 / 删除 / 历史展开
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (executing) {
                    Box(
                        modifier = Modifier.size(MuseIconSizes.touchTarget),
                        contentAlignment = Alignment.Center,
                    ) {
                        MuseSpinner(size = MuseIconSizes.iconSmallTiny)
                    }
                } else {
                    MuseCapsuleButton(
                        text = stringResource(R.string.schedule_run_now),
                        onClick = {
                            scope.launch {
                                executing = true
                                val latest = try {
                                    resultOf { runner.executeTask(task) }.getOrNull()
                                } finally {
                                    executing = false
                                }
                                val msg = if (latest == null) {
                                    context.getString(R.string.schedule_run_not_recorded)
                                } else {
                                    when (latest.status) {
                                        "failed" -> context.getString(
                                            R.string.schedule_run_failed_detail,
                                            latest.errorMessage.ifBlank { latest.replySummary }.take(60),
                                        )
                                        "skipped" -> context.getString(R.string.schedule_condition_not_met)
                                        else -> context.getString(
                                            R.string.schedule_run_success_detail,
                                            latest.replySummary.take(60),
                                        )
                                    }
                                }
                                MuseToast.show(msg)
                            }
                        },
                        variant = IosCapsuleButtonVariant.Text,
                        fillWidth = false,
                    )
                }
                MuseCapsuleButton(
                    text = stringResource(R.string.common_edit),
                    onClick = { onEdit(task) },
                    variant = IosCapsuleButtonVariant.Text,
                    fillWidth = false,
                )
                MuseCapsuleButton(
                    text = stringResource(R.string.common_delete),
                    onClick = { showDeleteConfirm = true },
                    variant = IosCapsuleButtonVariant.Text,
                    fillWidth = false,
                )
                Spacer(Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .size(MuseIconSizes.touchTarget)
                        .clip(MuseShapes.small)
                        .clickable { expanded = !expanded },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (expanded) MuseIcons.chevronUp else MuseIcons.chevronDown,
                        contentDescription = if (expanded) {
                            stringResource(R.string.schedule_collapse_history)
                        } else {
                            stringResource(R.string.schedule_expand_history)
                        },
                        tint = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // P1-7: 展开时显示最近执行历史(时间 + 状态图标 + 回复摘要),失败任务红色标记
            if (expanded) {
                MuseCapsuleButton(
                    text = stringResource(R.string.schedule_copy_task),
                    onClick = onDuplicate,
                    modifier = Modifier.padding(horizontal = MusePaddings.screen),
                    variant = IosCapsuleButtonVariant.Text,
                    fillWidth = false,
                )
                ExecutionHistorySection(
                    executions = executions,
                    initiallyExpandLatest = initiallyExpanded,
                    onOpenDetails = onOpenExecution,
                    onViewAll = { showAllHistory = true },
                )
            }
        }
    }
    // U-25: 全部执行历史对话框
    if (showAllHistory) {
        val historyFlow = remember(executionDao, task.id) { executionDao.observeByTaskId(task.id, limit = 100) }
        val allHistory by historyFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        MuseDialog(
            onDismissRequest = { showAllHistory = false },
            title = stringResource(R.string.schedule_view_all_history),
            content = {
                if (allHistory.isEmpty()) {
                    Text(
                        stringResource(R.string.schedule_no_executions),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                } else {
                    // v2.0.1 fix（真机崩溃）: MuseDialog 内容区自带 verticalScroll —
                    // 此处不得再嵌套滚动容器(内层会拿到无限高度约束,实测必崩)。
                    Column(Modifier.fillMaxWidth()) {
                        allHistory.forEach { exec ->
                            ExecutionRow(execution = exec, onOpenDetails = {
                                showAllHistory = false
                                onOpenExecution(exec)
                            })
                            Spacer(Modifier.size(6.dp))
                        }
                    }
                }
            },
            onConfirm = null,
            dismissText = stringResource(R.string.common_close),
            onDismiss = { showAllHistory = false },
        )
    }
    if (showDeleteConfirm) {
        ConfirmDeleteDialog(
            title = stringResource(R.string.schedule_delete_task),
            itemName = task.name,
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            },
            onDismiss = { showDeleteConfirm = false },
        )
    }
}

/**
 * 任务元信息小胶囊:周期 / 下次执行 / 上次执行的统一视觉。
 */
@Composable
private fun TaskMetaChip(text: String, highlighted: Boolean = false) {
    Surface(
        shape = MuseShapes.huge,
        color = if (highlighted) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/**
 * P1-7: 执行历史区域。
 *
 * 在任务卡展开后渲染最近 5 次执行记录。每条记录包含:
 *  - 状态图标(成功 CheckCircle / 失败 Error)
 *  - 执行时间
 *  - 回复摘要(成功)或错误信息(失败),失败用红色标记
 */
@Composable
private fun ExecutionHistorySection(
    executions: List<ScheduledTaskExecutionEntity>,
    initiallyExpandLatest: Boolean = false,
    onOpenDetails: ((ScheduledTaskExecutionEntity) -> Unit)? = null,
    /** U-25: 非空时显示"查看全部历史"入口。 */
    onViewAll: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            stringResource(R.string.schedule_execution_history),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.outline,
        )
        Spacer(Modifier.size(4.dp))
        if (executions.isEmpty()) {
            Text(
                stringResource(R.string.schedule_no_executions),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        } else {
            executions.forEachIndexed { index, exec ->
                if (index > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                ExecutionRow(
                    execution = exec,
                    initiallyExpanded = initiallyExpandLatest && index == 0,
                    onOpenDetails = onOpenDetails?.let { open -> { open(exec) } },
                )
            }
        }
        // U-25: 查看全部历史入口
        if (onViewAll != null && executions.isNotEmpty()) {
            Spacer(Modifier.size(4.dp))
            Text(
                text = stringResource(R.string.schedule_view_all_history),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clip(MuseShapes.small)
                    .clickable(onClick = onViewAll)
                    .padding(vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun ExecutionDetailsDialog(
    taskId: String,
    executionId: String,
    taskName: String?,
    executionDao: ScheduledTaskExecutionDao,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var retry by remember(taskId, executionId) { mutableStateOf(0) }
    val state by produceState<ExecutionDetailsState>(ExecutionDetailsState.Loading, taskId, executionId, retry) {
        value = ExecutionDetailsState.Loading
        resultOf {
            executionDao.observeExecution(taskId, executionId).collect { execution ->
                value = if (execution == null) ExecutionDetailsState.Missing else ExecutionDetailsState.Found(execution)
            }
        }.onError { _, error ->
            Logger.w("ScheduledTasks", "无法读取指定执行记录", error)
            value = ExecutionDetailsState.Failed
        }
    }
    val hasExecution = state is ExecutionDetailsState.Found
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    MuseDialog(
        title = stringResource(R.string.schedule_execution_details),
        onDismissRequest = onDismiss,
        content = {
            when (val current = state) {
                ExecutionDetailsState.Loading -> MuseSpinner()
                ExecutionDetailsState.Missing -> Text(stringResource(R.string.schedule_execution_not_found))
                ExecutionDetailsState.Failed -> MuseErrorStateBox(
                    message = stringResource(R.string.common_load_failed),
                    onRetry = { retry++ },
                )
                is ExecutionDetailsState.Found -> Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm),
                ) {
                    if (!taskName.isNullOrBlank()) Text(taskName, style = MaterialTheme.typography.titleSmall)
                    ExecutionRow(current.execution, initiallyExpanded = true)
                }
            }
        },
        confirmText = stringResource(R.string.schedule_copy_execution_id),
        onConfirm = if (hasExecution && clipboard != null) {
            {
                clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.schedule_copy_execution_id), executionId))
                MuseToast.show(context.getString(R.string.chat_copied_toast))
            }
        } else null,
        dismissText = stringResource(R.string.common_close),
        onDismiss = onDismiss,
    )
}

private sealed interface ExecutionDetailsState {
    data object Loading : ExecutionDetailsState
    data object Failed : ExecutionDetailsState
    data object Missing : ExecutionDetailsState
    data class Found(val execution: ScheduledTaskExecutionEntity) : ExecutionDetailsState
}

@Composable
private fun ExecutionRow(
    execution: ScheduledTaskExecutionEntity,
    initiallyExpanded: Boolean = false,
    onOpenDetails: (() -> Unit)? = null,
) {
    val failed = execution.status == "failed"
    val missed = execution.status == ScheduledTaskRunner.STATUS_MISSED
    val skipped = execution.status == "skipped"
    val summary = if (failed) execution.errorMessage else execution.replySummary
    val canExpand = summary.length > 120
    var expanded by rememberSaveable(execution.id) { mutableStateOf(initiallyExpanded) }
    // L-SC3 修复: 用 MuseDateFormats.DATE_TIME_FULL_SEC 令牌替代硬编码 "MM-dd HH:mm:ss"
    val fmt = remember { SimpleDateFormat(MuseDateFormats.DATE_TIME_FULL_SEC, Locale.getDefault()) }
    val iconTint = when {
        failed -> MaterialTheme.colorScheme.error
        missed || skipped -> MaterialTheme.colorScheme.outline
        else -> MaterialTheme.colorScheme.primary
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = MuseMotion.tween(MuseAnimation.NORMAL_MS, easing = MuseAnimation.GrowEase),
            )
            .clickable(
                enabled = canExpand || onOpenDetails != null,
                role = Role.Button,
                onClick = onOpenDetails ?: { expanded = !expanded },
            )
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = if (failed || missed || skipped) MuseIcons.alertCircle else MuseIcons.circleCheck,
            contentDescription = when {
                failed -> stringResource(R.string.schedule_execution_failed)
                missed -> stringResource(R.string.schedule_execution_missed)
                skipped -> stringResource(R.string.schedule_execution_skipped)
                else -> stringResource(R.string.schedule_execution_success)
            },
            tint = iconTint,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.size(8.dp))
        Column(Modifier.weight(1f)) {
            // 时间 + 失败时整行用红色强调
            val timeColor = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
            Text(
                text = fmt.format(Date(execution.executedAt)),
                style = MaterialTheme.typography.labelSmall,
                color = timeColor,
            )
            if (summary.isNotEmpty()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                )
            }
            if (!failed && execution.errorMessage.isNotBlank()) {
                Text(
                    text = execution.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            val noticeLabel = when (execution.scheduledNoticeStatus) {
                ScheduledTaskNoticeStatus.SENT -> R.string.schedule_notice_sent
                ScheduledTaskNoticeStatus.RETRY -> R.string.schedule_notice_retry
                ScheduledTaskNoticeStatus.PENDING -> R.string.schedule_notice_pending
                null -> null
            }
            if (noticeLabel != null) {
                Text(
                    text = stringResource(noticeLabel),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (onOpenDetails != null || canExpand) {
            Icon(
                imageVector = when {
                    onOpenDetails != null -> MuseIcons.chevronRight
                    expanded -> MuseIcons.chevronUp
                    else -> MuseIcons.chevronDown
                },
                contentDescription = stringResource(
                    when {
                        onOpenDetails != null -> R.string.schedule_execution_details
                        expanded -> R.string.schedule_collapse_history
                        else -> R.string.schedule_expand_history
                    },
                ),
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * v1.137: 新建/编辑任务弹窗(支持条件触发、多动作类型、链式任务)。
 */
@Composable
private fun TaskDialog(
    existingTask: ScheduledTaskEntity?,
    assistants: List<AssistantEntity>,
    dao: ScheduledTaskDao = koinInject(),
    onDismiss: () -> Unit,
    onSave: (ScheduledTaskEntity) -> Unit,
    copying: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 基础字段
    var name by rememberSaveable { mutableStateOf(existingTask?.name ?: "") }
    var prompt by rememberSaveable { mutableStateOf(existingTask?.prompt ?: "") }
    var assistantId by rememberSaveable { mutableStateOf(existingTask?.assistantId ?: "default") }
    var interval by rememberSaveable { mutableStateOf(existingTask?.interval ?: "daily") }
    var cronExpr by rememberSaveable { mutableStateOf(existingTask?.takeUnless { it.interval == "daily" }?.cronExpr.orEmpty()) }
    var dailyExpression by rememberSaveable { mutableStateOf(existingTask?.takeIf { it.interval == "daily" }?.cronExpr.orEmpty()) }
    val scheduleExpression = if (interval == "daily") dailyExpression else cronExpr
    // 一次性任务的「何时执行」就是它的 nextRunAt；原来没有入口，建完就只能等下一轮轮询
    val initialOnceAt = existingTask?.takeIf { it.interval == "once" }
        ?.nextRunAt?.takeUnless { it == SCHEDULED_TASK_IN_PROGRESS } ?: 0L
    var onceAt by rememberSaveable { mutableStateOf(initialOnceAt) }

    // 自动化字段
    val initialCondition =
        remember(existingTask?.conditionJson) { existingTask?.conditionJson?.toCondition() ?: AutomationConfig.Condition() }
    var conditionType by rememberSaveable { mutableStateOf(initialCondition.type) }
    var conditionKeyword by rememberSaveable { mutableStateOf(initialCondition.config["keyword"]?.toString()?.trim('"') ?: "") }
    var conditionTag by rememberSaveable { mutableStateOf(initialCondition.config["tag"]?.toString()?.trim('"') ?: "") }
    var conditionStartHour by rememberSaveable { mutableStateOf(initialCondition.config["startHour"]?.toString()?.trim('"') ?: "0") }
    var conditionEndHour by rememberSaveable { mutableStateOf(initialCondition.config["endHour"]?.toString()?.trim('"') ?: "23") }
    val initialBatteryChange = initialCondition.config["changePoints"]?.toString()?.trim('"')
        ?: AutomationConfig.Condition.DEFAULT_BATTERY_CHANGE_POINTS.toString()
    var batteryChange by rememberSaveable { mutableStateOf(initialBatteryChange) }

    val initialAction = remember(existingTask?.actionConfigJson) {
        existingTask?.actionConfigJson?.toAction() ?: AutomationConfig.Action()
    }
    var actionType by rememberSaveable { mutableStateOf(existingTask?.actionType ?: AutomationConfig.Action.AI_PROMPT) }
    var noteTitle by rememberSaveable { mutableStateOf(initialAction.scheduledText("title").orEmpty()) }
    var noteContent by rememberSaveable { mutableStateOf(initialAction.scheduledText("content").orEmpty()) }
    var noteTags by rememberSaveable { mutableStateOf(initialAction.scheduledText("tags").orEmpty()) }
    var toolId by rememberSaveable { mutableStateOf(initialAction.scheduledText("toolId").orEmpty()) }
    var toolParams by rememberSaveable {
        mutableStateOf(
            when (val p = initialAction.config["params"]) {
                null -> "{}"
                is kotlinx.serialization.json.JsonPrimitive -> p.content
                else -> p.toString()
            },
        )
    }
    var notifyTitle by rememberSaveable { mutableStateOf(initialAction.scheduledText("title").orEmpty()) }
    var notifyMessage by rememberSaveable { mutableStateOf(initialAction.scheduledText("message").orEmpty()) }

    var nextTaskIds by rememberSaveable { mutableStateOf(existingTask?.nextTaskIdsJson?.toIdsList() ?: emptyList()) }
    var chainCandidates by remember { mutableStateOf<List<io.zer0.muse.data.schedule.TaskIdName>>(emptyList()) }
    // v1.0.17: 全量任务映射,用于链式任务循环检测(DFS 遍历 nextTaskIdsJson)
    var allTasksMap by remember { mutableStateOf<Map<String, ScheduledTaskEntity>>(emptyMap()) }
    LaunchedEffect(existingTask?.id) {
        chainCandidates = dao.listChainCandidates(existingTask?.id ?: "")
        allTasksMap = dao.getAll().associateBy { it.id }
    }

    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var errorMessage by rememberSaveable { mutableStateOf<String?>(null) }

    val errNameRequired = stringResource(R.string.schedule_err_name_required)
    val errContentRequired = stringResource(R.string.schedule_err_content_required)
    val errCronInvalid = stringResource(R.string.schedule_err_cron_invalid)
    val errOnceTimeRequired = stringResource(R.string.schedule_err_once_time_required)

    val isEdit = existingTask != null
    val selectedAssistantName = assistants.firstOrNull { it.id == assistantId }?.name
        ?: if (assistantId == "default" || assistantId.isBlank()) stringResource(R.string.schedule_default_assistant) else assistantId

    val upcomingRuns by produceState(emptyList<Long>(), interval, scheduleExpression, onceAt) {
        value = emptyList()
        value = withContext(Dispatchers.Default) {
            ScheduledTaskRunner.previewUpcomingRuns(interval, scheduleExpression, onceAt, System.currentTimeMillis())
        }
    }

    // 未保存修改检测
    var showDiscardConfirm by rememberSaveable { mutableStateOf(false) }
    val initialName = remember(existingTask?.name) { existingTask?.name ?: "" }
    val initialPrompt = remember(existingTask?.prompt) { existingTask?.prompt ?: "" }
    val initialAssistantId = remember(existingTask?.assistantId) { existingTask?.assistantId ?: "default" }
    val initialInterval = remember(existingTask?.interval) { existingTask?.interval ?: "daily" }
    val initialCronExpr = remember(existingTask?.cronExpr) { existingTask?.cronExpr ?: "" }
    val initialActionType = remember(existingTask?.actionType) { existingTask?.actionType ?: AutomationConfig.Action.AI_PROMPT }
    val initialNextTaskIds = remember(existingTask?.nextTaskIdsJson) { existingTask?.nextTaskIdsJson?.toIdsList() ?: emptyList<String>() }
    val hasUnsavedChanges = remember(
        name, prompt, assistantId, interval, scheduleExpression, onceAt, actionType, conditionType,
        conditionKeyword, conditionTag, conditionStartHour, conditionEndHour, batteryChange,
        noteTitle, noteContent, noteTags, toolId, toolParams, notifyTitle, notifyMessage, nextTaskIds,
        initialName, initialPrompt, initialAssistantId, initialInterval, initialCronExpr, initialActionType, initialNextTaskIds,
    ) {
        val conditionChanged = conditionType != initialCondition.type ||
            conditionKeyword != (initialCondition.config["keyword"]?.toString()?.trim('"') ?: "") ||
            conditionTag != (initialCondition.config["tag"]?.toString()?.trim('"') ?: "") ||
            conditionStartHour != (initialCondition.config["startHour"]?.toString()?.trim('"') ?: "0") ||
            conditionEndHour != (initialCondition.config["endHour"]?.toString()?.trim('"') ?: "23") ||
            batteryChange != initialBatteryChange
        name != initialName || prompt != initialPrompt || assistantId != initialAssistantId ||
            interval != initialInterval || scheduleExpression != initialCronExpr || onceAt != initialOnceAt ||
            actionType != initialActionType ||
            conditionChanged || nextTaskIds != initialNextTaskIds
    }
    val dismissWithCheck = { if (hasUnsavedChanges) showDiscardConfirm = true else onDismiss() }
    BackHandler { dismissWithCheck() }

    MuseDialog(
        onDismissRequest = { dismissWithCheck() },
        title = stringResource(
            when {
                copying -> R.string.schedule_copy_task
                isEdit -> R.string.schedule_edit_title
                else -> R.string.schedule_new_task
            },
        ),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MuseTextField(value = name, onValueChange = {
                    name = it
                    // 红字挂在已经填好的字段下面，比不报错更让人不敢提交
                    errorMessage = null
                }, label = { Text(stringResource(R.string.schedule_task_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                MuseTextField(value = prompt, onValueChange = {
                    prompt = it
                }, label = {
                    Text(stringResource(R.string.schedule_task_content))
                }, placeholder = {
                    Text(
                        stringResource(R.string.schedule_content_placeholder),
                    )
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp))
                AssistantSelector(
                    selectedName = selectedAssistantName,
                    assistants = assistants,
                    onSelect = { assistantId = it },
                )
                // v1.0.28: 改用 FlowRow 自动换行,避免 5 个选项在横向 Row 中空间不足
                // 导致"自定义 Cron"等长文本竖排崩坏。
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        "once" to stringResource(R.string.schedule_interval_once),
                        "hourly" to stringResource(R.string.schedule_interval_hourly),
                        "daily" to stringResource(R.string.schedule_interval_daily),
                        "weekly" to stringResource(R.string.schedule_interval_weekly),
                        "cron" to stringResource(R.string.schedule_interval_cron),
                    ).forEach { (value, label) ->
                        Surface(
                            shape = MuseShapes.small,
                            color = if (interval == value) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.clickable(
                                role = Role.Button,
                            ) {
                                interval = value
                            },
                        ) {
                            Text(
                                label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (interval == value) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
                val dailyTimes = remember(dailyExpression) { DailyScheduleTimes.editableTimes(dailyExpression) }
                if (interval == "daily" && dailyTimes != null) {
                    DailyScheduleTimeRows(
                        times = dailyTimes,
                        onTimesChanged = { dailyExpression = DailyScheduleTimes.encode(it) },
                    )
                } else if (interval == "daily" || interval == "weekly" || interval == "once") {
                    ScheduleTimeRow(
                        interval = interval,
                        cronExpr = scheduleExpression,
                        onceAt = onceAt,
                        onDailyTime = { hour, minute ->
                            dailyExpression = DailyScheduleTimes.encode(listOf(LocalTime.of(hour, minute)))
                        },
                        onWeeklyTime = { hour, minute, weekday -> cronExpr = "$minute $hour * * $weekday" },
                        onOnceAt = { millis -> onceAt = millis },
                    )
                }
                if (interval == "cron") {
                    MuseTextField(value = cronExpr, onValueChange = {
                        cronExpr = it
                    }, label = {
                        Text(stringResource(R.string.schedule_cron_label))
                    }, placeholder = {
                        Text(
                            stringResource(R.string.schedule_cron_placeholder),
                        )
                    }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            stringResource(R.string.schedule_preset_workday_9) to "0 9 * * 1-5",
                            stringResource(R.string.schedule_preset_daily_8) to "0 8 * * *",
                            stringResource(R.string.schedule_interval_hourly) to "0 * * * *",
                            stringResource(R.string.schedule_preset_midnight) to "0 0 * * *",
                        ).forEach { (label, expr) ->
                            Surface(
                                shape = MuseShapes.small,
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.clickable(
                                    role = Role.Button,
                                ) {
                                    cronExpr = expr
                                },
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                    if (cronExpr.isNotBlank()) {
                        val desc = remember(cronExpr) { describeCron(cronExpr.trim(), context.resources) } // 前端修复 (i18n-5)
                        if (desc != null) {
                            Text(
                                text = desc,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (upcomingRuns.isNotEmpty()) {
                    Text(
                        stringResource(R.string.schedule_upcoming_runs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    val previewFmt = MuseDateFormats.dateTimeShort()
                    upcomingRuns.forEach { timestamp ->
                        Text(previewFmt.format(Date(timestamp)), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (copying) {
                    Text(
                        stringResource(R.string.schedule_copy_paused),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // v1.137: 高级自动化配置
                MuseCapsuleButton(
                    text = stringResource(if (showAdvanced) R.string.schedule_hide_advanced else R.string.schedule_show_advanced),
                    onClick = { showAdvanced = !showAdvanced },
                    variant = IosCapsuleButtonVariant.Text,
                    fillWidth = false,
                )
                if (showAdvanced) {
                    AutomationConditionSection(
                        conditionType = conditionType,
                        onConditionTypeChange = { conditionType = it },
                        keyword = conditionKeyword,
                        onKeywordChange = { conditionKeyword = it },
                        tag = conditionTag,
                        onTagChange = { conditionTag = it },
                        startHour = conditionStartHour,
                        onStartHourChange = { conditionStartHour = it },
                        endHour = conditionEndHour,
                        onEndHourChange = { conditionEndHour = it },
                        batteryChange = batteryChange,
                        onBatteryChange = { batteryChange = it },
                    )
                    AutomationActionSection(
                        actionType = actionType,
                        onActionTypeChange = { actionType = it },
                        noteTitle = noteTitle,
                        onNoteTitleChange = { noteTitle = it },
                        noteContent = noteContent,
                        onNoteContentChange = { noteContent = it },
                        noteTags = noteTags,
                        onNoteTagsChange = { noteTags = it },
                        toolId = toolId,
                        onToolIdChange = { toolId = it },
                        toolParams = toolParams,
                        onToolParamsChange = { toolParams = it },
                        notifyTitle = notifyTitle,
                        onNotifyTitleChange = { notifyTitle = it },
                        notifyMessage = notifyMessage,
                        onNotifyMessageChange = { notifyMessage = it },
                    )
                    AutomationChainSection(
                        candidates = chainCandidates,
                        selectedIds = nextTaskIds,
                        onSelectionChange = { newIds ->
                            // v1.0.17: 链式任务循环检测 — 勾选新任务时检查是否会形成环
                            val currentTaskId = existingTask?.id ?: ""
                            val addedId = newIds.firstOrNull { it !in nextTaskIds }
                            if (addedId != null && currentTaskId.isNotBlank() &&
                                hasChainCycle(addedId, currentTaskId, allTasksMap)
                            ) {
                                MuseToast.show(context.getString(R.string.schedule_chain_cycle_error)) // 前端修复 (i18n-5)
                            } else {
                                nextTaskIds = newIds
                            }
                        },
                    )
                }

                errorMessage?.let { msg ->
                    Text(text = msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmText = if (isEdit) stringResource(R.string.common_save) else stringResource(R.string.schedule_create_btn),
        onConfirm = {
            if (name.isBlank()) {
                errorMessage = errNameRequired
                return@MuseDialog
            }
            if (prompt.isBlank()) {
                errorMessage = errContentRequired
                return@MuseDialog
            }
            val batteryChangePoints = if (conditionType == AutomationConfig.Condition.BATTERY_CHANGE) {
                if (interval == "once") {
                    errorMessage = context.getString(R.string.schedule_condition_battery_recurring)
                    return@MuseDialog
                }
                batteryChange.toIntOrNull()?.takeIf { it in 1..100 } ?: run {
                    errorMessage = context.getString(R.string.schedule_condition_battery_invalid)
                    return@MuseDialog
                }
            } else {
                AutomationConfig.Condition.DEFAULT_BATTERY_CHANGE_POINTS
            }
            // U-13: CALL_TOOL 动作前置校验 — 工具 ID 非空 + 参数必须是合法 JSON
            val parsedToolParams = if (actionType == AutomationConfig.Action.CALL_TOOL) {
                if (toolId.isBlank()) {
                    errorMessage = context.getString(R.string.schedule_err_tool_id_required)
                    return@MuseDialog
                }
                resultOf { parseScheduledToolParameters(toolParams) }.getOrNull() ?: run {
                    errorMessage = context.getString(R.string.schedule_err_tool_params_object)
                    return@MuseDialog
                }
            } else JsonObject(emptyMap())
            val now = System.currentTimeMillis()
            if (interval == "once" && onceAt <= 0L) {
                errorMessage = errOnceTimeRequired
                return@MuseDialog
            }
            val cronValue = scheduleExpression.trim()
            if (cronValue.isNotEmpty()) {
                // cron 表达式非法时仍要拦在保存前;ScheduledTaskRunner 对非法值只降级成
                // 「无下次执行」,静默保存会把用户语法错误变成一个跑一次就消失的任务。
                val parsed = runCatching { CronExpression.parse(cronValue) }.getOrNull()
                if (parsed == null) {
                    errorMessage = errCronInvalid
                    return@MuseDialog
                }
            }
            val nextRun = if (interval == "once") {
                onceAt
            } else {
                ScheduledTaskRunner.initialNextRunAt(interval, cronValue, now)
            }

            val conditionConfig = when (conditionType) {
                AutomationConfig.Condition.TIME_RANGE -> JsonObject(
                    mapOf(
                        "startHour" to kotlinx.serialization.json.JsonPrimitive(conditionStartHour.toIntOrNull() ?: 0),
                        "endHour" to kotlinx.serialization.json.JsonPrimitive(conditionEndHour.toIntOrNull() ?: 23),
                    ),
                )
                AutomationConfig.Condition.QUICK_NOTE_EXISTS -> JsonObject(
                    mapOf(
                        "tag" to kotlinx.serialization.json.JsonPrimitive(conditionTag),
                        "keyword" to kotlinx.serialization.json.JsonPrimitive(conditionKeyword),
                    ),
                )
                AutomationConfig.Condition.CONTAINS -> JsonObject(
                    mapOf("keyword" to kotlinx.serialization.json.JsonPrimitive(conditionKeyword)),
                )
                AutomationConfig.Condition.BATTERY_CHANGE -> JsonObject(
                    mapOf("changePoints" to kotlinx.serialization.json.JsonPrimitive(batteryChangePoints)),
                )
                else -> if (conditionType == initialCondition.type) initialCondition.config else JsonObject(emptyMap())
            }
            val condition = AutomationConfig.Condition(type = conditionType, config = conditionConfig)

            val actionConfig = when (actionType) {
                AutomationConfig.Action.CREATE_QUICK_NOTE -> JsonObject(
                    mapOf(
                        "title" to kotlinx.serialization.json.JsonPrimitive(noteTitle.ifBlank { name.trim() }),
                        "content" to kotlinx.serialization.json.JsonPrimitive(noteContent),
                        "tags" to kotlinx.serialization.json.JsonPrimitive(noteTags),
                    ),
                )
                AutomationConfig.Action.CALL_TOOL -> JsonObject(
                    mapOf(
                        "toolId" to kotlinx.serialization.json.JsonPrimitive(toolId.trim()),
                        "params" to parsedToolParams,
                    ),
                )
                AutomationConfig.Action.NOTIFY -> JsonObject(
                    mapOf(
                        "title" to kotlinx.serialization.json.JsonPrimitive(notifyTitle.ifBlank { name.trim() }),
                        "message" to kotlinx.serialization.json.JsonPrimitive(notifyMessage.ifBlank { prompt.trim() }),
                    ),
                )
                else -> JsonObject(emptyMap())
            }
            val action = AutomationConfig.Action(type = actionType, config = actionConfig)

            errorMessage = null
            val id = existingTask?.id ?: "task-$now"
            onSave(
                ScheduledTaskEntity(
                    id = id,
                    name = name.trim(),
                    prompt = prompt.trim(),
                    assistantId = assistantId,
                    interval = interval,
                    cronExpr = cronValue,
                    enabled = existingTask?.enabled ?: true,
                    nextRunAt = nextRun,
                    lastRunAt = existingTask?.lastRunAt ?: 0,
                    createdAt = existingTask?.createdAt ?: now,
                    updatedAt = now,
                    dedicatedSessionId = existingTask?.dedicatedSessionId ?: "",
                    conditionJson = condition.toJson(),
                    actionType = action.type,
                    actionConfigJson = action.toJson(),
                    nextTaskIdsJson = nextTaskIds.toIdsJson(),
                    parentTaskId = existingTask?.parentTaskId ?: "",
                    createdBy = existingTask?.createdBy ?: "user",
                    retryCount = existingTask?.retryCount ?: 0,
                    maxRetries = existingTask?.maxRetries ?: 3,
                ),
            )
        },
        dismissText = stringResource(R.string.common_cancel),
        onDismiss = { dismissWithCheck() },
    )
    if (showDiscardConfirm) {
        MuseDialog(
            onDismissRequest = { showDiscardConfirm = false },
            title = stringResource(R.string.schedule_unsaved_title),
            content = { Text(text = stringResource(R.string.schedule_unsaved_message), style = MaterialTheme.typography.bodyMedium) },
            confirmText = stringResource(R.string.schedule_discard),
            onConfirm = {
                showDiscardConfirm = false
                onDismiss()
            },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { showDiscardConfirm = false },
            destructive = true,
        )
    }
}

/**
 * 助手选择器:展示当前选中助手名称,点击展开下拉菜单选择,绑定 assistantId。
 */
@Composable
private fun AssistantSelector(selectedName: String, assistants: List<AssistantEntity>, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Surface(
            shape = MuseShapes.small,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth().clickable { expanded = true },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.schedule_assistant),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    selectedName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    MuseIcons.chevronDown,
                    stringResource(R.string.schedule_select_assistant),
                    tint = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        MuseAnchoredMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            if (assistants.isEmpty()) {
                MuseListItem(
                    onClick = { expanded = false },
                    headlineContent = { Text(stringResource(R.string.schedule_no_assistants)) },
                )
            } else {
                assistants.forEach { a ->
                    MuseListItem(
                        onClick = {
                            onSelect(a.id)
                            expanded = false
                        },
                        headlineContent = {
                            Column {
                                Text(a.name.ifBlank { a.id })
                                // v1.0.17: 能力标签 — 模型名 + 绑定工具数
                                val toolCount = runCatching {
                                    AppJson.decodeFromString<List<String>>(a.toolIdsJson).size
                                }.getOrNull() ?: 0
                                val modelLabel = a.modelId ?: stringResource(R.string.schedule_default_model) // 前端修复 (i18n-5)
                                Text(
                                    stringResource(R.string.schedule_assistant_tools, modelLabel, toolCount), // 前端修复 (i18n-5)
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

/**
 * v1.137: 条件触发配置区。
 *
 * 支持选择条件类型并填写对应参数:
 *  - always: 无条件执行
 *  - network_available: 有可用网络时执行
 *  - time_range: 在指定小时范围内执行
 *  - contains: task.prompt 包含指定关键词时执行
 *  - quick_note_exists: 存在匹配标签/关键词的快速记录时执行
 */
@Composable
private fun AutomationConditionSection(
    conditionType: String,
    onConditionTypeChange: (String) -> Unit,
    keyword: String,
    onKeywordChange: (String) -> Unit,
    tag: String,
    onTagChange: (String) -> Unit,
    startHour: String,
    onStartHourChange: (String) -> Unit,
    endHour: String,
    onEndHourChange: (String) -> Unit,
    batteryChange: String,
    onBatteryChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.schedule_condition_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                AutomationConfig.Condition.ALWAYS to stringResource(R.string.schedule_condition_type_always),
                AutomationConfig.Condition.NETWORK_AVAILABLE to stringResource(R.string.schedule_condition_type_network_available),
                AutomationConfig.Condition.TIME_RANGE to stringResource(R.string.schedule_condition_type_time_range),
                AutomationConfig.Condition.CONTAINS to stringResource(R.string.schedule_condition_type_contains),
                AutomationConfig.Condition.QUICK_NOTE_EXISTS to stringResource(R.string.schedule_condition_type_quick_note_exists),
                AutomationConfig.Condition.BATTERY_CHANGE to stringResource(R.string.schedule_condition_type_battery_change),
            ).forEach { (value, label) ->
                Surface(
                    shape = MuseShapes.small,
                    color = if (conditionType == value) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.clickable(role = Role.Button) { onConditionTypeChange(value) },
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (conditionType == value) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
        when (conditionType) {
            AutomationConfig.Condition.TIME_RANGE -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    MuseTextField(
                        value = startHour,
                        onValueChange = { onStartHourChange(it.filter { c -> c.isDigit() }.take(2)) },
                        label = { Text(stringResource(R.string.schedule_condition_start_hour)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    MuseTextField(
                        value = endHour,
                        onValueChange = { onEndHourChange(it.filter { c -> c.isDigit() }.take(2)) },
                        label = { Text(stringResource(R.string.schedule_condition_end_hour)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            AutomationConfig.Condition.BATTERY_CHANGE -> {
                MuseTextField(
                    value = batteryChange,
                    onValueChange = { onBatteryChange(it.filter { character -> character in '0'..'9' }.take(3)) },
                    label = { Text(stringResource(R.string.schedule_condition_battery_threshold)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            AutomationConfig.Condition.CONTAINS -> {
                MuseTextField(
                    value = keyword,
                    onValueChange = onKeywordChange,
                    label = { Text(stringResource(R.string.schedule_condition_keyword)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            AutomationConfig.Condition.QUICK_NOTE_EXISTS -> {
                MuseTextField(
                    value = tag,
                    onValueChange = onTagChange,
                    label = { Text(stringResource(R.string.schedule_condition_tag)) },
                    placeholder = { Text(stringResource(R.string.schedule_condition_tag_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MuseTextField(
                    value = keyword,
                    onValueChange = onKeywordChange,
                    label = { Text(stringResource(R.string.schedule_condition_keyword)) },
                    placeholder = { Text(stringResource(R.string.schedule_condition_keyword_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * v1.137: 动作配置区。
 *
 * 支持选择动作类型并填写对应参数:
 *  - ai_prompt: 调用 AI 执行 prompt(默认)
 *  - create_quick_note: 创建一条快速记录
 *  - call_tool: 调用指定工具
 *  - notify: 发送通知
 */
@Composable
private fun AutomationActionSection(
    actionType: String,
    onActionTypeChange: (String) -> Unit,
    noteTitle: String,
    onNoteTitleChange: (String) -> Unit,
    noteContent: String,
    onNoteContentChange: (String) -> Unit,
    noteTags: String,
    onNoteTagsChange: (String) -> Unit,
    toolId: String,
    onToolIdChange: (String) -> Unit,
    toolParams: String,
    onToolParamsChange: (String) -> Unit,
    notifyTitle: String,
    onNotifyTitleChange: (String) -> Unit,
    notifyMessage: String,
    onNotifyMessageChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.schedule_action_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                AutomationConfig.Action.AI_PROMPT to stringResource(R.string.schedule_action_type_ai_prompt),
                AutomationConfig.Action.CREATE_QUICK_NOTE to stringResource(R.string.schedule_action_type_create_quick_note),
                AutomationConfig.Action.CALL_TOOL to stringResource(R.string.schedule_action_type_call_tool),
                AutomationConfig.Action.NOTIFY to stringResource(R.string.schedule_action_type_notify),
            ).forEach { (value, label) ->
                Surface(
                    shape = MuseShapes.small,
                    color = if (actionType == value) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.clickable(role = Role.Button) { onActionTypeChange(value) },
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (actionType == value) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
        when (actionType) {
            AutomationConfig.Action.CREATE_QUICK_NOTE -> {
                MuseTextField(
                    value = noteTitle,
                    onValueChange = onNoteTitleChange,
                    label = { Text(stringResource(R.string.schedule_action_note_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MuseTextField(
                    value = noteContent,
                    onValueChange = onNoteContentChange,
                    label = { Text(stringResource(R.string.schedule_action_note_content)) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                )
                MuseTextField(
                    value = noteTags,
                    onValueChange = onNoteTagsChange,
                    label = { Text(stringResource(R.string.schedule_action_note_tags)) },
                    placeholder = { Text(stringResource(R.string.schedule_action_note_tags_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            AutomationConfig.Action.CALL_TOOL -> {
                MuseTextField(
                    value = toolId,
                    onValueChange = onToolIdChange,
                    label = { Text(stringResource(R.string.schedule_action_tool_id)) },
                    placeholder = { Text(stringResource(R.string.schedule_action_tool_id_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MuseTextField(
                    value = toolParams,
                    onValueChange = onToolParamsChange,
                    label = { Text(stringResource(R.string.schedule_action_tool_params)) },
                    placeholder = { Text(stringResource(R.string.schedule_action_tool_params_placeholder)) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                )
                // U-13: 常见工具速填模板(选中自动填入工具 ID 与示例参数)
                var showToolTemplates by remember { mutableStateOf(false) }
                Box {
                    Surface(
                        shape = MuseShapes.small,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth().clickable { showToolTemplates = true },
                    ) {
                        Text(
                            text = stringResource(R.string.schedule_tool_templates_title),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                    MuseAnchoredMenu(
                        expanded = showToolTemplates,
                        onDismissRequest = { showToolTemplates = false },
                    ) {
                        TOOL_TEMPLATES.forEach { t ->
                            MuseListItem(
                                onClick = {
                                    onToolIdChange(t.id)
                                    onToolParamsChange(t.paramsJson)
                                    showToolTemplates = false
                                },
                                headlineContent = { Text(stringResource(t.labelRes)) },
                            )
                        }
                    }
                }
                // U-13: 高级工具说明,引导用户优先用 AI 描述
                Text(
                    text = stringResource(R.string.schedule_tool_advanced_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
            AutomationConfig.Action.NOTIFY -> {
                MuseTextField(
                    value = notifyTitle,
                    onValueChange = onNotifyTitleChange,
                    label = { Text(stringResource(R.string.schedule_action_notify_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MuseTextField(
                    value = notifyMessage,
                    onValueChange = onNotifyMessageChange,
                    label = { Text(stringResource(R.string.schedule_action_notify_message)) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                )
            }
        }
    }
}

/**
 * v1.0.17: 检测从 taskId 出发沿 nextTaskIdsJson 链是否能回到 targetId(形成环)。
 *
 * DFS 遍历后续任务链,若途中遇到 targetId 则说明加入该任务会形成循环链。
 */
private fun hasChainCycle(
    taskId: String,
    targetId: String,
    allTasks: Map<String, ScheduledTaskEntity>,
    visited: MutableSet<String> = mutableSetOf(),
): Boolean {
    if (taskId == targetId) return true
    if (taskId in visited) return false
    visited.add(taskId)
    val task = allTasks[taskId] ?: return false
    val nextIds = task.nextTaskIdsJson.toIdsList()
    for (nextId in nextIds) {
        if (hasChainCycle(nextId, targetId, allTasks, visited)) return true
    }
    return false
}

/**
 * v1.137: 链式任务配置区。
 *
 * 从候选任务列表多选后续任务,当前任务成功执行后会触发这些任务立即执行。
 */
@Composable
private fun AutomationChainSection(candidates: List<TaskIdName>, selectedIds: List<String>, onSelectionChange: (List<String>) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.schedule_chain_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        if (candidates.isEmpty()) {
            Text(
                stringResource(R.string.schedule_chain_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        } else {
            candidates.forEach { candidate ->
                val selected = selectedIds.contains(candidate.id)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectionChange(if (selected) selectedIds - candidate.id else selectedIds + candidate.id) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MuseSwitch(checked = selected, onCheckedChange = null)
                    Spacer(Modifier.size(12.dp))
                    Text(candidate.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

// ── 后台唤醒状态 ─────────────────────────────────────────────────────
// 定时任务「一次都没跑」时,应用自己的执行历史里不会留下任何痕迹:
// 没有唤醒 → 没有执行记录 → 用户在任务页只看到「上次执行」停在很久以前。
// 唯一能回答「系统到底有没有排这次唤醒」的就是 WorkManager 队列本身,
// 所以这里把队列原样摊开(状态 / 下次运行 / 系统停跑原因),并给一份可复制的纯文本快照。
// 只读:不注册、不取消、不重排任何任务。

/**
 * 后台唤醒状态面板。
 *
 * 数据源是 WorkManager 队列本身(见 [BackgroundWakeDiagnostics]):定时任务「一次都没跑」时,
 * 应用自己的执行历史里不会留下任何痕迹,只有这里能回答「系统到底有没有排这次唤醒」。
 */
@Composable
private fun BackgroundWakeSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var reloadKey by remember { mutableStateOf(0) }
    val diagnostics by produceState<WakeDiagnostics?>(initialValue = null, reloadKey) {
        value = BackgroundWakeDiagnostics.collectWithSettings(context)
    }
    MuseBottomSheet(onDismissRequest = onDismiss) {
        Text(
            text = stringResource(R.string.wake_diagnostics_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.size(4.dp))
        Text(
            text = stringResource(R.string.wake_diagnostics_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(12.dp))
        val report = diagnostics
        if (report == null) {
            Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                MuseSpinner()
            }
        } else {
            WakeDiagnosticsHeader(report)
            Spacer(Modifier.size(8.dp))
            if (report.entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.wake_diagnostics_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                report.entries.forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    WakeEntryRow(entry)
                }
            }
            Spacer(Modifier.size(12.dp))
            MuseCapsuleButton(
                text = stringResource(R.string.wake_diagnostics_copy),
                onClick = { copyWakeSnapshot(context, report) },
                leadingIcon = MuseIcons.copy,
            )
            Spacer(Modifier.size(8.dp))
            MuseCapsuleButton(
                text = stringResource(R.string.wake_diagnostics_refresh),
                onClick = { reloadKey++ },
                variant = IosCapsuleButtonVariant.Secondary,
                leadingIcon = MuseIcons.refresh,
            )
            Spacer(Modifier.size(10.dp))
            Text(
                text = stringResource(R.string.wake_diagnostics_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

/** 顶部环境事实:总控开关、电池优化豁免、WorkManager 是否可用。 */
@Composable
private fun WakeDiagnosticsHeader(report: WakeDiagnostics) {
    val statusColors = MaterialTheme.statusColors
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        val masterState = when (report.backgroundWorkEnabled) {
            true -> stringResource(R.string.wake_diagnostics_total_control_on)
            false -> stringResource(R.string.wake_diagnostics_total_control_off)
            null -> stringResource(R.string.wake_diagnostics_total_control_unknown)
        }
        Text(
            text = stringResource(R.string.wake_diagnostics_total_control, masterState),
            style = MaterialTheme.typography.bodySmall,
            color = if (report.backgroundWorkEnabled == false) {
                statusColors.warning
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Text(
            text = stringResource(
                R.string.wake_diagnostics_battery,
                stringResource(
                    if (report.batteryOptimizationExempt) {
                        R.string.wake_diagnostics_granted
                    } else {
                        R.string.wake_diagnostics_denied
                    },
                ),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        report.error?.let { message ->
            Text(
                text = stringResource(R.string.wake_diagnostics_read_failed, message),
                style = MaterialTheme.typography.bodySmall,
                color = statusColors.error,
            )
        }
    }
}

/** 单条任务:类型 + 状态 + 下次运行 + 重试次数 + 系统停跑原因。 */
@Composable
private fun WakeEntryRow(entry: WakeWorkEntry) {
    val statusColors = MaterialTheme.statusColors
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = wakeKindLabel(entry.kind),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = wakeStateLabel(entry.state),
                style = MaterialTheme.typography.labelMedium,
                color = wakeStateColor(entry.state, statusColors),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 原始队列名保留：它是 adb / 系统日志里能直接搜到的写法，
        // 支持排查时用户要复制的就是这一串
        Text(
            text = entry.uniqueName,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = wakeNextRunLabel(entry),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val extras = buildList {
            if (entry.runAttemptCount > 0) add(stringResource(R.string.wake_diagnostics_attempts, entry.runAttemptCount))
            if (entry.historyCount > 1) add(stringResource(R.string.wake_diagnostics_history, entry.historyCount - 1))
            if (entry.constrained) add(stringResource(R.string.wake_diagnostics_constrained))
        }
        Text(
            text = extras.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        if (entry.stopReason != WakeStopReason.NOT_STOPPED) {
            Text(
                text = stringResource(
                    R.string.wake_diagnostics_stop_reason,
                    wakeStopReasonLabel(entry.stopReason),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = if (entry.stopReason.isExternalLimit) {
                    statusColors.warning
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun wakeKindLabel(kind: WakeWorkKind): String = when (kind) {
    WakeWorkKind.SCHEDULED_TASK -> stringResource(R.string.wake_kind_scheduled_task)
    WakeWorkKind.PROACTIVE -> stringResource(R.string.wake_kind_proactive)
    WakeWorkKind.DAILY_SUMMARY -> stringResource(R.string.wake_kind_daily_summary)
    WakeWorkKind.CLOUD_BACKUP -> stringResource(R.string.wake_kind_cloud_backup)
    WakeWorkKind.AUTO_BACKUP -> stringResource(R.string.wake_kind_auto_backup)
    WakeWorkKind.STATS_CACHE -> stringResource(R.string.wake_kind_stats_cache)
}

@Composable
private fun wakeStateLabel(state: WakeState): String = when (state) {
    WakeState.ENQUEUED -> stringResource(R.string.wake_state_enqueued)
    WakeState.RUNNING -> stringResource(R.string.wake_state_running)
    WakeState.BLOCKED -> stringResource(R.string.wake_state_blocked)
    WakeState.SUCCEEDED -> stringResource(R.string.wake_state_succeeded)
    WakeState.FAILED -> stringResource(R.string.wake_state_failed)
    WakeState.CANCELLED -> stringResource(R.string.wake_state_cancelled)
    WakeState.NOT_REGISTERED -> stringResource(R.string.wake_state_not_registered)
    WakeState.UNKNOWN -> stringResource(R.string.wake_state_unknown)
}

@Composable
private fun wakeStopReasonLabel(reason: WakeStopReason): String = when (reason) {
    WakeStopReason.NOT_STOPPED -> stringResource(R.string.wake_stop_not_stopped)
    WakeStopReason.UNKNOWN -> stringResource(R.string.wake_stop_unknown)
    WakeStopReason.CANCELLED_BY_APP -> stringResource(R.string.wake_stop_cancelled_by_app)
    WakeStopReason.PREEMPT -> stringResource(R.string.wake_stop_preempt)
    WakeStopReason.TIMEOUT -> stringResource(R.string.wake_stop_timeout)
    WakeStopReason.DEVICE_STATE -> stringResource(R.string.wake_stop_device_state)
    WakeStopReason.CONSTRAINT_BATTERY -> stringResource(R.string.wake_stop_battery)
    WakeStopReason.CONSTRAINT_CHARGING -> stringResource(R.string.wake_stop_charging)
    WakeStopReason.CONSTRAINT_NETWORK -> stringResource(R.string.wake_stop_network)
    WakeStopReason.DEVICE_IDLE -> stringResource(R.string.wake_stop_device_idle)
    WakeStopReason.CONSTRAINT_STORAGE -> stringResource(R.string.wake_stop_storage)
    WakeStopReason.QUOTA -> stringResource(R.string.wake_stop_quota)
    WakeStopReason.BACKGROUND_RESTRICTION -> stringResource(R.string.wake_stop_background_restriction)
    WakeStopReason.APP_STANDBY -> stringResource(R.string.wake_stop_app_standby)
    WakeStopReason.USER -> stringResource(R.string.wake_stop_user)
    WakeStopReason.SYSTEM_PROCESSING -> stringResource(R.string.wake_stop_system_processing)
    WakeStopReason.ESTIMATED_APP_LAUNCH_TIME_CHANGED -> stringResource(R.string.wake_stop_launch_time)
}

private fun wakeStateColor(state: WakeState, colors: MuseStatusColors): Color = when (state) {
    WakeState.ENQUEUED -> colors.info
    WakeState.RUNNING -> colors.success
    WakeState.BLOCKED -> colors.warning
    WakeState.SUCCEEDED -> colors.success
    WakeState.FAILED -> colors.error
    WakeState.CANCELLED -> colors.neutral
    WakeState.NOT_REGISTERED -> colors.error
    WakeState.UNKNOWN -> colors.neutral
}

/** 面板里给用户看的本地时间;快照里的时间由 [BackgroundWakeDiagnostics.formatSnapshot] 固定格式输出。 */
private fun formatWakeTime(millis: Long?): String? = millis?.let { at ->
    MuseDateFormats.format(MuseDateFormats.DATE_TIME_FULL, at)
}

/**
 * 「下次运行」那一行。
 *
 * WorkManager 在任务被推迟（约束未满足、Doze、应用待机）时会把 `nextScheduleTimeMillis`
 * 一直冻在原定的那个时刻，于是界面会把几个小时前的时间当成「下次运行」显示出来。
 * 过去的时间必须换个说法：已经到点了，正在等系统把它捞起来。
 */
@Composable
private fun wakeNextRunLabel(entry: WakeWorkEntry): String {
    val at = entry.nextRunAtMillis
        ?: return stringResource(R.string.wake_diagnostics_next_run, stringResource(R.string.wake_diagnostics_next_run_none))
    val formatted = formatWakeTime(at) ?: return stringResource(R.string.wake_diagnostics_next_run, at.toString())
    // 60s 容差：刚好到点的那一瞬间不算「已过期」，避免文案在两行之间抖动。
    val overdue = entry.state == WakeState.ENQUEUED && at < System.currentTimeMillis() - 60_000L
    return if (overdue) {
        val template = if (entry.constrained) {
            R.string.wake_diagnostics_next_run_overdue_constrained
        } else {
            R.string.wake_diagnostics_next_run_overdue
        }
        stringResource(template, formatted)
    } else {
        stringResource(R.string.wake_diagnostics_next_run, formatted)
    }
}

private fun copyWakeSnapshot(context: Context, report: WakeDiagnostics) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(
        ClipData.newPlainText("Muse Wake Snapshot", BackgroundWakeDiagnostics.formatSnapshot(report)),
    )
    MuseToast.show(context.getString(R.string.wake_diagnostics_copied))
}

/**
 * 下次执行胶囊：领取哨兵与 cron 无匹配都不是"下次时刻"，
 * 直接拿去格式化会显示 08-17 07:12 这种假日期（实机走查 三-S3）。
 */
@Composable
private fun NextRunChip(task: io.zer0.muse.data.schedule.ScheduledTaskEntity) {
    when {
        ScheduledTaskRunner.isPlaceholderNextRun(task.nextRunAt) ->
            TaskMetaChip(text = stringResource(R.string.schedule_status_running), highlighted = false)

        !task.enabled && task.interval == "once" && task.lastRunAt > 0 ->
            TaskMetaChip(text = stringResource(R.string.common_done), highlighted = false)

        task.nextRunAt > 0 -> {
            val nextFmt = remember { MuseDateFormats.dateTimeShort() }
            TaskMetaChip(
                text = stringResource(R.string.schedule_next_run, nextFmt.format(Date(task.nextRunAt))),
                highlighted = task.enabled,
            )
        }
    }
}

@Composable
private fun DailyScheduleTimeRows(times: List<LocalTime>, onTimesChanged: (List<LocalTime>) -> Unit) {
    val context = LocalContext.current
    val editTime = { existing: LocalTime? ->
        context.findActivity()?.let { activity ->
            val initial = existing ?: LocalTime.now()
            TimePickerDialog(
                activity,
                { _, hour, minute ->
                    val selected = LocalTime.of(hour, minute)
                    if (selected != existing && selected in times) {
                        MuseToast.show(context.getString(R.string.schedule_time_duplicate))
                    } else {
                        onTimesChanged(times.filterNot { it == existing } + selected)
                    }
                },
                initial.hour,
                initial.minute,
                true,
            ).show()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.xs)) {
        times.forEach { time ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                MuseCapsuleButton(
                    text = time.toString(),
                    onClick = { editTime(time) },
                    variant = IosCapsuleButtonVariant.Secondary,
                    fillWidth = false,
                    size = MuseButtonSize.Compact,
                )
                MuseTactileButton(
                    icon = MuseIcons.x,
                    onClick = { onTimesChanged(times - time) },
                    contentDescription = stringResource(R.string.schedule_time_remove, time.toString()),
                )
            }
        }
        MuseCapsuleButton(
            text = stringResource(R.string.schedule_time_add),
            onClick = { editTime(null) },
            variant = IosCapsuleButtonVariant.Text,
            fillWidth = false,
            size = MuseButtonSize.Compact,
        )
    }
}

/**
 * 定点时间选择行：weekly 写 cronExpr，once 写绝对时刻。
 *
 * 原来只有"自定义 cron"一条路能设时间，普通用户想"每天早上 8 点提醒"就卡死在这里。
 */
@Composable
private fun ScheduleTimeRow(
    interval: String,
    cronExpr: String,
    onceAt: Long,
    onDailyTime: (Int, Int) -> Unit,
    onWeeklyTime: (Int, Int, Int) -> Unit,
    onOnceAt: (Long) -> Unit,
) {
    val context = LocalContext.current
    val timeFmt = remember { SimpleDateFormat(MuseDateFormats.TIME_SHORT, Locale.getDefault()) }
    val fullFmt = remember { MuseDateFormats.dateTimeShort() }
    val label = when (interval) {
        "weekly" -> stringResource(R.string.schedule_time_weekly)
        "once" -> stringResource(R.string.schedule_time_once)
        else -> stringResource(R.string.schedule_time_daily)
    }
    val unset = stringResource(R.string.schedule_time_unset)
    val value = when {
        interval == "once" -> if (onceAt > 0L) fullFmt.format(Date(onceAt)) else unset
        else -> cronTimeText(cronExpr, timeFmt) ?: unset
    }
    Surface(
        shape = MuseShapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) {
                // 原生日期/时间对话框必须有 Activity 的窗口 token（见笔记提醒同类崩溃）
                val activity = context.findActivity() ?: return@clickable
                val now = Calendar.getInstance()
                if (interval == "once") {
                    DatePickerDialog(
                        activity,
                        { _, year, month, day ->
                            TimePickerDialog(
                                activity,
                                { _, hour, minute ->
                                    val cal = Calendar.getInstance().apply {
                                        set(year, month, day, hour, minute, 0)
                                        set(Calendar.MILLISECOND, 0)
                                    }
                                    onOnceAt(cal.timeInMillis)
                                },
                                now.get(Calendar.HOUR_OF_DAY),
                                now.get(Calendar.MINUTE),
                                true,
                            ).show()
                        },
                        now.get(Calendar.YEAR),
                        now.get(Calendar.MONTH),
                        now.get(Calendar.DAY_OF_MONTH),
                    ).show()
                } else {
                    TimePickerDialog(
                        activity,
                        { _, hour, minute ->
                            if (interval == "weekly") {
                                // 星期几取"今天这一天"，用户选的是"每周的这个时刻"
                                onWeeklyTime(hour, minute, now.get(Calendar.DAY_OF_WEEK) - 1)
                            } else {
                                onDailyTime(hour, minute)
                            }
                        },
                        now.get(Calendar.HOUR_OF_DAY),
                        now.get(Calendar.MINUTE),
                        true,
                    ).show()
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
            )
        }
    }
}

/** 把写好的 cron 读回成「08:00」这样的时刻；表达式坏掉或永不匹配时返回 null，界面回落到「点选时间」。 */
private fun cronTimeText(cronExpr: String, fmt: SimpleDateFormat): String? {
    if (cronExpr.isBlank()) return null
    val next = runCatching { CronExpression.parse(cronExpr.trim()).nextRunAfter(System.currentTimeMillis()) }
        .getOrNull()
        ?.takeIf { it > 0L && !ScheduledTaskRunner.isPlaceholderNextRun(it) }
        ?: return null
    return fmt.format(Date(next))
}
