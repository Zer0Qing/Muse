package io.zer0.muse.data.agentbot

import io.zer0.common.ProcessWriteGate
import io.zer0.muse.automation.vdisplay.UiAgentDisplayControl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Agent 运行期实时事件总线。
 *
 * 承担三类高频、低延迟状态传递，避免将高频输出与实时日志反复刷写 Room：
 * 1. 动态任务卡的实时步骤进度（持久化落地仍由 `bot_task_steps` 负责）；
 * 2. 本地沙盒（proot Ubuntu / Python / Node / Shell）实时终端日志流；
 * 3. 运行中任务的活体插话队列（Steering）与活跃虚拟屏句柄状态。
 */
class LiveMissionProgressBus {

    data class LiveStep(
        val stepId: String,
        val taskId: String,
        val stepIndex: Int,
        val toolName: String,
        val displayLabel: String,
        val status: String,
        val summary: String = "",
        val assigneeBotId: String = "",
        val startedAt: Long = System.currentTimeMillis(),
        val finishedAt: Long = 0L,
    )

    data class SandboxLogLine(
        val id: Long,
        val taskId: String,
        val source: String,
        val text: String,
        val isError: Boolean = false,
        val timestamp: Long = System.currentTimeMillis(),
    )

    data class ActiveVirtualDisplay(
        val displayId: Int,
        val packageName: String,
        val taskId: String = "",
        /** 当前正在执行的动作字幕；空串表示只展示包名。 */
        val action: String = "",
        val updatedAt: Long = System.currentTimeMillis(),
        val control: UiAgentDisplayControl? = null,
    )

    private val _liveSteps = MutableStateFlow<Map<String, List<LiveStep>>>(emptyMap())
    val liveSteps: StateFlow<Map<String, List<LiveStep>>> = _liveSteps.asStateFlow()

    private val _sandboxLogs = MutableStateFlow<List<SandboxLogLine>>(emptyList())
    val sandboxLogs: StateFlow<List<SandboxLogLine>> = _sandboxLogs.asStateFlow()

    private val _activeVirtualDisplays = MutableStateFlow<Map<Int, ActiveVirtualDisplay>>(emptyMap())
    val activeVirtualDisplays: StateFlow<Map<Int, ActiveVirtualDisplay>> = _activeVirtualDisplays.asStateFlow()

    private val _pendingSteering = MutableStateFlow<Map<String, PendingTaskSteering>>(emptyMap())
    internal val pendingSteering = _pendingSteering.asStateFlow()
    private val steeringLock = Any()
    private var steeringSequence = 0L
    private val logSeq = java.util.concurrent.atomic.AtomicLong(0L)

    fun onStepStarted(step: LiveStep) {
        _liveSteps.update { current ->
            val list = current[step.taskId].orEmpty().filterNot { it.stepId == step.stepId } + step
            current + (step.taskId to list.sortedBy { it.stepIndex })
        }
        appendSandboxLog(
            taskId = step.taskId,
            source = step.toolName.ifBlank { "agent" },
            text = "▸ ${step.displayLabel.ifBlank { step.toolName }}",
        )
    }

    fun onStepFinished(
        taskId: String,
        stepId: String,
        status: String = StepExecutionStatus.SUCCEEDED,
        summary: String = "",
        finishedAt: Long = System.currentTimeMillis(),
    ) {
        _liveSteps.update { current ->
            val existing = current[taskId] ?: return@update current
            val updated = existing.map { item ->
                if (item.stepId == stepId) {
                    item.copy(
                        status = status,
                        summary = summary.ifBlank { item.summary },
                        finishedAt = finishedAt,
                    )
                } else {
                    item
                }
            }
            current + (taskId to updated)
        }
        if (summary.isNotBlank()) {
            appendSandboxLog(
                taskId = taskId,
                source = "output",
                text = summary.take(MAX_LOG_LINE_CHARS),
                isError = status == StepExecutionStatus.FAILED,
            )
        }
    }

    fun clearTaskSteps(taskId: String) {
        _liveSteps.update { it - taskId }
    }

    fun appendSandboxLog(taskId: String, source: String, text: String, isError: Boolean = false) {
        if (text.isBlank()) return
        val entry = SandboxLogLine(
            id = logSeq.incrementAndGet(),
            taskId = taskId,
            source = source,
            text = text.trimEnd().take(MAX_LOG_LINE_CHARS),
            isError = isError,
        )
        _sandboxLogs.update { current ->
            (current + entry).takeLast(MAX_SANDBOX_LOG_LINES)
        }
    }

    fun clearSandboxLogs() {
        _sandboxLogs.value = emptyList()
    }

    internal fun enqueueSteer(
        target: TaskSteeringTarget,
        generation: Long,
        instruction: String,
        runId: String? = null,
    ): Boolean = synchronized(steeringLock) {
        val cleaned = instruction.trim()
        if (target.taskId.isBlank() || cleaned.isBlank() || !isCurrentSteeringGeneration(generation)) return@synchronized false
        val previous = currentSteering(target, generation)?.instructions.orEmpty()
        val updated = previous + PendingTaskInstruction(++steeringSequence, cleaned, runId = runId)
        setSteering(target, generation, updated)
        true
    }

    internal fun currentSteering(target: TaskSteeringTarget, generation: Long): PendingTaskSteering? =
        _pendingSteering.value[target.taskId]?.takeIf {
            it.target == target && it.restoreGeneration == generation && isCurrentSteeringGeneration(generation)
        }

    internal fun updateSteer(
        target: TaskSteeringTarget,
        generation: Long,
        expected: PendingTaskInstruction,
        replacement: String?,
    ): Boolean = synchronized(steeringLock) {
        val cleaned = replacement?.trim()
        if (cleaned != null && cleaned.isBlank()) return@synchronized false
        val pending = currentSteering(target, generation)?.instructions ?: return@synchronized false
        val index = pending.indexOf(expected)
        if (index < 0) return@synchronized false
        val updated = pending.toMutableList()
        if (cleaned == null) updated.removeAt(index)
        else updated[index] = expected.copy(text = cleaned, editVersion = expected.editVersion + 1)
        setSteering(target, generation, updated)
        true
    }

    /** 领取与编辑使用同一把锁，执行器只接收领取时的版本。 */
    internal fun drainSteer(target: TaskSteeringTarget, generation: Long, runId: String? = null): List<String> = synchronized(steeringLock) {
        val pending = currentSteering(target, generation) ?: return@synchronized emptyList()
        val (claimed, retained) = pending.instructions.partition { it.runId == null || it.runId == runId }
        setSteering(target, generation, retained)
        claimed.map { it.text }
    }

    internal fun discardRunSteering(target: TaskSteeringTarget, generation: Long, runId: String) {
        synchronized(steeringLock) {
            val pending = currentSteering(target, generation) ?: return@synchronized
            setSteering(target, generation, pending.instructions.filterNot { it.runId == runId })
        }
    }

    internal fun discardSteer(target: TaskSteeringTarget, generation: Long) {
        synchronized(steeringLock) {
            if (currentSteering(target, generation) != null) setSteering(target, generation, emptyList())
        }
    }

    private fun isCurrentSteeringGeneration(generation: Long): Boolean =
        !ProcessWriteGate.restoring && generation == ProcessWriteGate.generation

    private fun setSteering(target: TaskSteeringTarget, generation: Long, instructions: List<PendingTaskInstruction>) {
        val current = _pendingSteering.value.filterValues { it.restoreGeneration == generation }
        _pendingSteering.value = if (instructions.isEmpty()) current - target.taskId
        else current + (target.taskId to PendingTaskSteering(target, generation, instructions))
    }

    fun reportVirtualDisplay(
        displayId: Int,
        packageName: String,
        taskId: String = "",
        action: String = "",
        control: UiAgentDisplayControl? = null,
    ) {
        val display = ActiveVirtualDisplay(
            displayId = displayId,
            packageName = packageName,
            taskId = taskId,
            action = action,
            control = control,
        )
        _activeVirtualDisplays.update { it + (displayId to display) }
    }

    fun clearVirtualDisplay(displayId: Int, control: UiAgentDisplayControl? = null) {
        _activeVirtualDisplays.update { displays ->
            if (displays[displayId]?.control === control) displays - displayId else displays
        }
    }

    companion object {
        private const val MAX_SANDBOX_LOG_LINES = 240
        private const val MAX_LOG_LINE_CHARS = 400
    }
}
