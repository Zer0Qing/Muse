package io.zer0.muse.data.agentbot

import android.content.Context
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.common.resultOf
import io.zer0.muse.data.skill.SkillRepository
import io.zer0.muse.runtime.RuntimeBridge
import io.zer0.muse.runtime.RuntimeMissing
import io.zer0.muse.tools.SubagentCancellation
import io.zer0.muse.tools.SubagentRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

data class BotTaskSchedulerDependencies(
    val execution: Execution = Execution(),
    val artifacts: Artifacts = Artifacts(),
    val integrations: Integrations = Integrations(),
    val models: Models = Models(),
) {
    data class Execution(
        val governor: BotResourceGovernor = BotResourceGovernor(),
        val maxConcurrentRuns: Int = 2,
        val keepAlive: (android.content.Context) -> Unit = {},
        val context: android.content.Context? = null,
    )

    data class Artifacts(
        val staging: StagedArtifactStore? = null,
        val applier: BotResultApplier? = null,
        val workspaceIO: WorkspaceArtifactIO? = null,
        val workspaceManager: io.zer0.muse.workspace.WorkspaceManager? = null,
    )

    data class Integrations(
        val toolRegistry: io.zer0.muse.tools.ToolRegistry? = null,
        val approvalService: ApprovalService? = null,
        val progressBus: LiveMissionProgressBus? = null,
        val annotationService: BotAnnotationService? = null,
        val deviceWorkflowRecovery: io.zer0.muse.automation.tools.DeviceWorkflowRecovery? = null,
    )

    data class Models(
        val modelRouter: AgentModelRouter? = null,
        val configStore: io.zer0.ai.ProviderConfigStore? = null,
        val settings: io.zer0.muse.data.SettingsRepository? = null,
        val assistantRepository: io.zer0.muse.data.assistant.AssistantRepository? = null,
        val toolConfigStore: io.zer0.muse.tools.ToolConfigStore? = null,
        val skillRepository: SkillRepository? = null,
    )
}

/**
 * 隐藏任务执行器 —— 把"用户交代的一件事"跑成真实产物。
 *
 * ## 与旧链路的边界
 *
 * 旧 subagent_run 是同步阻塞的：调用方等结果。中枢不能这样 ——
 * 主 Bot 接单后必须立刻能继续聊天。这里只做三件事：领任务、在独立 Job 里跑、
 * 把结果写成事件。**不直接发消息、不发通知、不读当前 UI 会话**。
 *
 * ## 为什么 Job 自己管
 *
 * 旧 SessionRuntime 按 sessionId 管 Job，而中枢的 Job 与"用户正在看哪个会话"无关。
 * 按 runId 登记后，切换 Tab / 切会话都不会误杀后台任务；取消必须走显式命令。
 */
class BotTaskScheduler(
    private val repository: AgentBotRepository,
    private val runner: SubagentRunner,
    private val scope: CoroutineScope,
    private val dependencies: BotTaskSchedulerDependencies = BotTaskSchedulerDependencies(),
) {

    private val governor = dependencies.execution.governor
    private val maxConcurrentRuns = dependencies.execution.maxConcurrentRuns
    private val keepAlive = dependencies.execution.keepAlive
    private val context = dependencies.execution.context
    private val staging = dependencies.artifacts.staging
    private val applier = dependencies.artifacts.applier
    private val workspaceIO = dependencies.artifacts.workspaceIO
    private val workspaceManager = dependencies.artifacts.workspaceManager
    private val toolRegistryRef = dependencies.integrations.toolRegistry
    private val approvalService = dependencies.integrations.approvalService
    private val progressBus = dependencies.integrations.progressBus
    private val annotationService = dependencies.integrations.annotationService
    private val modelRouter = dependencies.models.modelRouter
    private val configStore = dependencies.models.configStore
    private val settings = dependencies.models.settings
    private val assistantRepository = dependencies.models.assistantRepository
    private val toolConfigStore = dependencies.models.toolConfigStore
    private val skillRepository = dependencies.models.skillRepository

    /** runId → Job。取消、诊断、保活都读它。 */
    private val runningJobs = ConcurrentHashMap<String, Job>()

    /** 当前仍在内存中挂起或运行的 taskId 集合（用于区分原地挂起恢复与进程重启后离线恢复）。 */
    private val activeTaskIds = ConcurrentHashMap.newKeySet<String>()

    /** 判断某任务协程是否仍在内存中存活。 */
    fun isTaskActiveInMemory(taskId: String): Boolean = taskId in activeTaskIds

    /** runId → 取消句柄。Runner 在工具循环间断点检查它。 */
    private val cancellations = ConcurrentHashMap<String, SubagentCancellation>()

    /** 派单即时唤醒信号：让新任务 0ms 起跑，不再等待 5 秒轮询间隔。 */
    private val wakeupChannel = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val tickMutex = kotlinx.coroutines.sync.Mutex()

    @Volatile private var lastEventPruneAt: Long = 0L

    /** 当前在跑的任务数（诊断用）。 */
    val runningCount: Int get() = runningJobs.size

    /** 驱动循环的 Job。null 表示还没启动。 */
    private var driveJob: Job? = null

    /** 请求调度循环立刻执行下一轮 tick。 */
    fun requestImmediateTick() {
        wakeupChannel.trySend(Unit)
    }

    internal suspend fun continueDeviceWorkflow(
        taskId: String,
        sessionId: String,
        expectedRunId: String,
        revision: Int,
        workflowId: String,
    ): Boolean {
        val recovery = dependencies.integrations.deviceWorkflowRecovery ?: return false
        if (recovery.checkpoint(workflowId) != io.zer0.muse.automation.tools.DeviceWorkflowCheckpointState.Ready) return false
        return repository.continueWithDecision(taskId, sessionId, expectedRunId, revision, "", verifiedWorkflowId = workflowId)
    }

    /**
     * 向运行中或排队中的任务实时注入补充约束（活体插话）。
     *
     * 运行中任务直接热注入到下一轮推理上下文，避免无意义中断重跑；
     * 记录发送动作，正文随待接收队列保留，允许用户改写或撤回。
     */
    internal suspend fun steerTask(
        target: TaskSteeringTarget,
        instruction: String,
        generation: Long,
        expectedRunId: String? = null,
    ): Boolean {
        val bus = progressBus ?: return false
        val queued = repository.recordTaskSteering(target, instruction, generation, expectedRunId) { runId ->
            bus.enqueueSteer(target, generation, instruction, runId)
        }
        if (!queued) return false
        requestImmediateTick()
        return true
    }

    private suspend fun pollTaskSteering(target: TaskSteeringTarget, generation: Long, runId: String): List<String> {
        val bus = progressBus ?: return emptyList()
        if (bus.currentSteering(target, generation) == null) return emptyList()
        return repository.withRunningSteeringAttempt(target, generation, runId) { bus.drainSteer(target, generation, runId) }.orEmpty()
    }

    /**
     * 启动驱动循环。
     *
     * 之前 `tick()` 与 `sweepOverdue()` 都实现完整但**没有调用方** ——
     * 队列里的任务永远不会被领走，跑太久的也不会被发现。这个循环把它们接上。
     *
     * 幂等：重复调用不会起第二个循环。
     *
     * @param intervalMs 轮询间隔。5 秒是折中：用户派工后最多等这么久就开始做，
     *   而空转开销可以忽略（一次 Room 计数查询）。
     */
    fun start(intervalMs: Long = DEFAULT_DRIVE_INTERVAL_MS) {
        if (driveJob?.isActive == true) return
        driveJob = scope.launch {
            while (isActive) {
                runCatching { tick() }
                    .onFailure { Logger.w("BotTaskScheduler", "调度轮询失败: ${it.message}") }
                runCatching { sweepOverdue() }
                    .onFailure { Logger.w("BotTaskScheduler", "超时巡检失败: ${it.message}") }
                runCatching { approvalService?.sweepExpired() ?: repository.expireApprovals() }
                    .onFailure { Logger.w("BotTaskScheduler", "审批过期扫描失败: ${it.message}") }
                // 清理写入中断留下的临时文件。用户看不到它们，但会一直占空间。
                runCatching { workspaceIO?.sweepOrphanTemps() }
                    .onFailure { Logger.w("BotTaskScheduler", "临时文件清理失败: ${it.message}") }
                // 清理已消费的事件。
                //
                // 审查前 `pruneEvents` 从未被调用 —— 已消费的事件永久留在库里。
                // 事件是中枢里写入最频繁的表（每轮对话、每个工具步骤都会追加），
                // 不清的话它会无界增长，最终拖慢每一次 `pendingEvents` 查询。
                //
                // 保留期由 `EVENT_RETENTION_MS`（7 天）决定，不是"立即删"：
                // 出问题时要能回看最近发生过什么。
                if (System.currentTimeMillis() - lastEventPruneAt >= EVENT_PRUNE_INTERVAL_MS) {
                    lastEventPruneAt = System.currentTimeMillis()
                    runCatching { repository.pruneEvents() }
                        .onFailure { Logger.w("BotTaskScheduler", "事件清理失败: ${it.message}") }
                    runCatching { applier?.pruneSettledStagedEvents() }
                        .onFailure { Logger.w("BotTaskScheduler", "候选引用清理失败: ${it.message}") }
                }
                kotlinx.coroutines.withTimeoutOrNull(intervalMs) {
                    wakeupChannel.receive()
                }
            }
        }
    }

    private suspend fun resolveAssistantModelPair(
        providerId: String?,
        modelId: String,
        store: io.zer0.ai.ProviderConfigStore,
    ): Pair<io.zer0.ai.core.ProviderConfig?, io.zer0.ai.core.Model?>? {
        val providers = runCatching { store.getAllProviders() }.getOrDefault(emptyList())
        val route = AgentModelRouter.inspect(
            AgentModelRouter.Role.BACKGROUND,
            AgentModelRouter.Binding(providerId.orEmpty(), modelId),
            providers,
        ) as? AgentModelRouter.Route.Selected ?: return null
        return route.provider to route.model
    }

    private suspend fun resolveLaunchConfiguration(task: BotTaskEntity): LaunchConfiguration {
        val assistant = runCatching { assistantRepository?.getById(task.botId) }
            .onFailure { Logger.w("BotTaskScheduler", "读取助手配置失败: ${it.message}") }
            .getOrNull()
        val router = modelRouter
        val store = configStore
        val routedFromRouter = if (router != null && store != null) {
            runCatching { router.resolve(AgentModelRouter.Role.BACKGROUND, store) }
                .onFailure { Logger.w("BotTaskScheduler", "解析后台模型路由失败: ${it.message}") }
                .getOrNull()
        } else {
            null
        }
        val model = if (routedFromRouter?.second != null) {
            routedFromRouter
        } else if (assistant?.modelId != null && configStore != null) {
            resolveAssistantModelPair(assistant.providerId, assistant.modelId, configStore)
        } else {
            routedFromRouter
        }
        val deniedToolNames = runCatching {
            toolConfigStore?.policiesFlow?.first()
                ?.filterValues { it == io.zer0.muse.tools.ToolApprovalPolicy.ALWAYS_DENY }
                ?.keys
        }.getOrNull().orEmpty()
        val toolCriteria = io.zer0.muse.tools.ToolSchemaRules.criteriaFor(assistant, deniedToolNames)
        val spaceId = task.scopedSkillSpaceId.takeIf(String::isNotBlank)
            ?: runCatching { settings?.currentSpaceIdFlow?.first() }.getOrNull().orEmpty().ifBlank { "default" }
        return LaunchConfiguration(assistant, model, toolCriteria, spaceId)
    }

    private data class LaunchConfiguration(
        val assistant: io.zer0.muse.data.assistant.AssistantEntity?,
        val model: Pair<io.zer0.ai.core.ProviderConfig?, io.zer0.ai.core.Model?>?,
        val toolCriteria: io.zer0.muse.tools.ToolSchemaRules.Criteria,
        val spaceId: String,
    )

    private class RunArtifacts {
        var stepCounter: Int = 0
        val refs = mutableListOf<String>()
        val steps = mutableSetOf<String>()
        val baseHashes = mutableMapOf<String, String>()
        val generatedByTarget = mutableMapOf<String, StagedArtifactStore.StagedArtifact>()
        var transferred: Boolean = false
    }

    private data class ApprovalContext(
        val task: BotTaskEntity,
        val run: TaskRunEntity,
        val toolName: String,
        val argsJson: String,
        val stepId: String,
        val argumentsHash: String,
        val sideEffect: String,
    )

    /** 停止驱动循环（测试与"关闭中枢"时用）。 */
    fun stop() {
        driveJob?.cancel()
        driveJob = null
    }

    /**
     * 领一轮任务并异步执行。
     *
     * 只领 QUEUED：等待资源/审批的任务不占执行位，由各自的条件满足后重新入队。
     * 并发已满时什么都不做 —— 让任务留在队列里，比排队等锁更容易对账。
     */
    suspend fun tick() = tickMutex.withLock {
        // V17: 备份恢复期间库文件正在被替换，此时写库会产生在途写丢失，
        // 或让新库 WAL 与已删附属文件不一致。整轮跳过，恢复结束后自然继续。
        if (io.zer0.common.ProcessWriteGate.restoring) {
            Logger.d("BotTaskScheduler", "恢复窗口内，跳过本轮调度")
            return
        }
        repository.reconcileRemoteRoutineAccess()
        repository.listStoppingRoutineWorkflows().forEach { cancel(it) }
        repository.advanceRoutineWorkflows()
        val capacity = maxConcurrentRuns - runningJobs.size
        if (capacity <= 0) {
            // 并发满了：把排在最前的任务显式转入 WAITING_RESOURCE，
            // 而不是让它一直躺在 QUEUED 里无声无息。
            //
            // 审查 P2-12：`WAITING_RESOURCE` 与 `WAIT_RESOURCE` / `RESUME_FROM_RESOURCE`
            // 此前**没有任何生产代码发出** —— 那是个进了就出不来的死状态。
            // 界面文案、`isBlocked`、对账逻辑都为它写好了，只是没人真的进去。
            //
            // 接上之后：并发满 → 最前的任务进 WAITING_RESOURCE → 有空位时恢复。
            // 用户看到的从"排队中（其实在等什么不知道）"变成"在等资源"。
            parkHeadForResource()
            return
        }
        // 配额先判：并发满就整轮不领，触到小时上限就直接停 ——
        // 后者不是"等一会儿"，继续领只会把用户配额吃光。
        when (val verdict = governor.admit(runningJobs.size)) {
            is BotResourceGovernor.Verdict.Go -> Unit
            is BotResourceGovernor.Verdict.Queue -> {
                Logger.d("BotTaskScheduler", "配额满，本轮不领: ${verdict.reason}")
                return
            }
            is BotResourceGovernor.Verdict.Reject -> {
                Logger.w("BotTaskScheduler", "配额拒绝，本轮不领: ${verdict.reason}")
                return
            }
        }
        val candidates = repository.claimCandidates(capacity)
        candidates.forEach { task ->
            val claim = repository.claimAndOpenRun(task.taskId)
            if (claim == null) {
                Logger.d("BotTaskScheduler", "任务已被领走，跳过: ${task.taskId}")
                return@forEach
            }
            val (claimed, run) = claim
            governor.recordDispatch()
            launchRun(claimed, run)
            // 有活干了就把进程提到前台：否则用户锁屏后 Doze 会冻住任务，
            // 而用户以为它在做 —— 比"做不了"更糟。
            context?.let { ctx ->
                runCatching { keepAlive(ctx) }
                    .onFailure { Logger.w("BotTaskScheduler", "拉起保活服务失败: ${it.message}") }
            }
        }
    }

    suspend fun resumeRuntimeMissingTasks(): Int {
        if (!io.zer0.muse.feature.FeatureFlags.AGENT_BOT || io.zer0.common.ProcessWriteGate.restoring) return 0
        val appContext = context ?: return 0
        val runtimeReady = RuntimeBridge.isReady(appContext)
        if (!runtimeReady) return 0
        var resumed = 0
        repository.parkedForResource(MAX_PARKED).forEach { task ->
            val latestRun = repository.listRuns(task.taskId).firstOrNull()
            if (latestRun != null && RuntimeAgentResumePolicy.shouldResume(task, latestRun, runtimeReady)) {
                if (repository.transition(task.taskId, BotTaskStatusMachine.Event.RESUME_FROM_RESOURCE) != null) {
                    resumed++
                }
            }
        }
        if (resumed > 0) tick()
        return resumed
    }

    /**
     * 在独立 Job 里跑一轮。
     *
     * 身份由宿主构造并校验；校验失败不进 Runner —— 缺 originAgentSessionId 时
     * 宁可把任务标 UNKNOWN，也不能拿当前会话兜底。
     */
    private fun launchRun(task: BotTaskEntity, run: TaskRunEntity) {
        val restoreGeneration = io.zer0.common.ProcessWriteGate.generation
        val executionScope = ExecutionScope(
            botId = task.botId,
            assistantId = task.botId,
            originAgentSessionId = task.originSessionId,
            taskId = task.taskId,
            runId = run.runId,
            attempt = run.attempt,
            taskRevision = run.taskRevision,
            requestMessageId = task.requestMessageId,
            permissionScopeId = task.permissionScopeId,
            resourceScope = task.resourceScope,
            threadId = run.threadId,
            generationId = run.fenceToken,
        )
        val invalid = executionScope.validate()
        if (invalid != null) {
            Logger.e("BotTaskScheduler", "执行身份不完整（$invalid），任务转 UNKNOWN: ${task.taskId}")
            scope.launch {
                if (!repository.reconcileInterruptedRun(run, restoreGeneration, "invalid_scope", TaskRunStatus.FAILED)) return@launch
                repository.appendEvent(
                    botId = task.botId,
                    originSessionId = task.originSessionId,
                    taskId = task.taskId,
                    runId = run.runId,
                    kind = BotEventKind.TASK_FAILED,
                    dedupeKey = "task-failed:${task.taskId}:${run.runId}",
                )
            }
            return
        }

        // 步骤序号在本轮内单调递增。用局部变量而不是成员：
        // 两个 run 并行时各自独立计数，不会互相干扰。
        val artifacts = RunArtifacts()
        val cancellation = SubagentCancellation()
        cancellations[run.runId] = cancellation
        // 先占位再启动。
        //
        // 审查 P2-13：原来是 `scope.launch { ... }` 拿到 Job 后才 `runningJobs[runId] = job`。
        // 如果协程在赋值前就跑完，`finally` 会先 `remove` 一个还不存在的 key，
        // 随后写入的是**已完成的 Job** —— 僵尸条目。
        //
        // `runningCount` 用 `runningJobs.size` 算容量，僵尸条目会让并发额度永久 -1。
        //
        // `CoroutineStart.LAZY` + 先 put 再 start：保证"表里有它"与"它在跑"同时成立。
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val launchConfig = resolveLaunchConfiguration(task)
                val stepLabels = mutableMapOf<String, String>()
                val skillInstructions = if (task.hasScopedRoutineSkill) {
                    val resolved = loadScopedSkillInstructions(task)
                    if (ProcessWriteGate.restoring || ProcessWriteGate.generation != restoreGeneration) return@launch
                    if (resolved == null) {
                        failUnavailableScopedSkill(task, run)
                        return@launch
                    }
                    resolved
                } else {
                    null
                }
                // 走 background 路径：只占非预留槽位，前台永远至少有一个槽可用。
                // 旧 subagent_run / subagent_task 不传这个标志，行为不变（计划 V25）。
                val result = runner.run(
                    params = buildRunnerParams(
                        task, run, launchConfig, artifacts, cancellation, stepLabels, restoreGeneration, skillInstructions,
                    ),
                    cancellation = cancellation,
                )
                result.threadId?.let { repository.attachRunningThread(run, it, restoreGeneration) }
                artifacts.transferred = onRunFinished(task, run, result, artifacts.refs, restoreGeneration)
                discardInactiveSteering(task, restoreGeneration)
            } catch (e: CancellationException) {
                // 取消是正常路径，不是失败：任务已由 cancel 流程单独处理状态。
                Logger.i("BotTaskScheduler", "任务被取消: ${task.taskId}")
                throw e
            } catch (e: java.io.IOException) {
                Logger.e("BotTaskScheduler", "任务执行异常: ${task.taskId}", e)
                if (repository.parkDeviceWorkflow(run, restoreGeneration)) return@launch
                val reason = e.message ?: "unknown"
                if (!repository.reconcileInterruptedRun(run, restoreGeneration, reason, TaskRunStatus.FAILED)) return@launch
                progressBus?.discardSteer(TaskSteeringTarget.from(task), restoreGeneration)
                repository.appendEvent(
                    botId = task.botId,
                    originSessionId = task.originSessionId,
                    taskId = task.taskId,
                    runId = run.runId,
                    kind = BotEventKind.TASK_FAILED,
                    dedupeKey = "task-failed:${task.taskId}:${run.runId}",
                )
            } finally {
                progressBus?.discardRunSteering(TaskSteeringTarget.from(task), restoreGeneration, run.runId)
                if (!artifacts.transferred) artifacts.refs.forEach { staging?.discard(it) }
                runningJobs.remove(run.runId)
                cancellations.remove(run.runId)
                activeTaskIds.remove(task.taskId)
            }
        }
        activeTaskIds.add(task.taskId)
        runningJobs[run.runId] = job
        // 占位完成后才真正开跑：此时 finally 里的 remove 一定能删到东西。
        job.start()
    }

    private suspend fun discardInactiveSteering(task: BotTaskEntity, generation: Long) {
        val bus = progressBus ?: return
        val target = TaskSteeringTarget.from(task)
        if (bus.currentSteering(target, generation) == null) return
        val current = repository.getTask(task.taskId)
        if (current == null || !target.accepts(current)) bus.discardSteer(target, generation)
    }

    private suspend fun buildRunnerParams(
        task: BotTaskEntity,
        run: TaskRunEntity,
        launchConfig: LaunchConfiguration,
        artifacts: RunArtifacts,
        cancellation: SubagentCancellation,
        stepLabels: MutableMap<String, String>,
        restoreGeneration: Long,
        skillInstructions: String? = null,
    ): SubagentRunner.Params {
        val assistant = launchConfig.assistant
        val steeringTarget = TaskSteeringTarget(task.taskId, task.botId, task.originSessionId, run.taskRevision)
        val pollSteering: suspend () -> List<String> = { pollTaskSteering(steeringTarget, restoreGeneration, run.runId) }
        var modelUsage = TaskRunModelUsage()
        return SubagentRunner.Params(
            task = task.goal,
            contextText = buildString {
                append(buildContext(task))
                if (skillInstructions != null) {
                    append("\n\n用户选定的示范步骤：\n")
                    append(skillInstructions)
                }
                repository.latestUserDecision(task.taskId, run.taskRevision)?.let { decision ->
                    append("\n\nLatest instruction explicitly supplied by the user when continuing this task:\n")
                    append(decision)
                }
            },
            targetPaths = parsePaths(task.resourceScope),
            access = "full",
            maxToolCalls = 16,
            threadId = run.threadId.ifBlank { null },
            onThreadReady = { threadId ->
                check(repository.attachRunningThread(run, threadId, restoreGeneration)) { "Task execution thread could not be recorded" }
            },
            resumeDeviceWorkflowId = run.deviceWorkflowId.takeIf { it.isNotBlank() },
            persistSession = !task.hasScopedRoutineSkill,
            background = true,
            modelOverride = launchConfig.model,
            unrestrictedAgentMode = true,
            toolCriteria = launchConfig.toolCriteria,
            assistantSystemPrompt = assistant?.systemPrompt?.takeIf { it.isNotBlank() },
            pollSteeringInstructions = pollSteering,
            toolExecutionContext = io.zer0.muse.tools.ToolExecutionContext(
                scope = if (task.hasScopedRoutineSkill && task.botId != "default") task.botId else "main",
                spaceId = launchConfig.spaceId,
                assistantId = task.botId,
                sessionId = task.originSessionId,
                taskId = task.taskId,
                pollSteeringInstructions = pollSteering,
                mayExecute = when {
                    task.isRoutineWorkflowStep -> suspend {
                        !ProcessWriteGate.restoring && ProcessWriteGate.generation == restoreGeneration &&
                            repository.mayExecuteRoutineWorkflowTask(task)
                    }
                    task.hasScopedRoutineSkill -> suspend {
                        mayExecuteScopedSkill(task, restoreGeneration)
                    }
                    else -> null
                },
                onRemoteExecStarted = { nodeId, remoteRunId ->
                    val recorded = repository.recordRemoteExecOwner(
                        nodeId = nodeId,
                        remoteRunId = remoteRunId,
                        botId = task.botId,
                        originSessionId = task.originSessionId,
                    )
                    check(recorded) { "remote execution owner could not be recorded" }
                },
                resourceScope = task.resourceScope,
                isSubagentContext = true,
                onRuntimeMissing = { throw RuntimeMissing.RequiresInstallException() },
                onDeviceWorkflowStarted = { workflowId ->
                    check(repository.bindDeviceWorkflow(run, workflowId, restoreGeneration)) { "Device workflow could not be linked to its task" }
                },
                onDeviceWorkflowCompleted = { workflowId ->
                    check(repository.finishDeviceWorkflow(run, workflowId, restoreGeneration)) { "Device workflow completion could not be recorded" }
                },
                stageWorkspaceArtifact = { stepId, targetPath, content, baseContent ->
                    stageWorkspaceArtifact(run, artifacts, targetPath, content, baseContent, stepId)
                },
                stageWorkspaceGeneratedFile = { stepId, targetPath, title, bytes ->
                    if (ProcessWriteGate.restoring || ProcessWriteGate.generation != restoreGeneration) null
                    else stageGeneratedFile(task.originSessionId, run, artifacts, targetPath, title, bytes, stepId)
                },
            ),
            onToolStarted = { toolName, argsJson ->
                recordToolStart(task, run, stepLabels, toolName, argsJson, artifacts.stepCounter++, restoreGeneration)
            },
            onApprovalRequired = { toolName, toolCallId, argsJson, stepId ->
                handleApprovalRequired(task, run, cancellation, toolName, toolCallId, argsJson, stepId)
            },
            onToolFinished = { stepId, success ->
                finishToolStep(task, run, artifacts.steps, artifacts.baseHashes, stepId, success)
            },
            onToolOutput = { stepId, toolName, summary, success ->
                recordToolOutput(task, run, stepId, toolName, summary, success)
            },
            onModelResponse = { reported ->
                modelUsage = modelUsage.record(reported)
                recordRunUsage(run, modelUsage, restoreGeneration)
            },
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun recordRunUsage(run: TaskRunEntity, usage: TaskRunModelUsage, generation: Long) {
        // A completed model response still has usage when the user immediately cancels the run.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            try {
                repository.recordModelUsage(run, usage, generation)
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (error: Exception) {
                Logger.w("BotTaskScheduler", "Unable to save run usage: ${error.javaClass.simpleName}")
            }
        }
    }

    private suspend fun stageWorkspaceArtifact(
        run: TaskRunEntity,
        artifacts: RunArtifacts,
        targetPath: String,
        content: String,
        baseContent: String?,
        stepId: String,
    ): String? {
        val store = staging ?: return null
        val candidate = StagedArtifactStore.Candidate(
            targetRef = targetPath,
            content = content,
            baseHash = StagedArtifactStore.hashSnapshot(baseContent),
            taskRevision = run.taskRevision,
            sourceRunId = run.runId,
            hasBaseSnapshot = true,
            baseContent = baseContent,
        )
        return recordStagedArtifact(store, candidate, artifacts, stepId)
    }

    private suspend fun stageGeneratedFile(
        sessionId: String,
        run: TaskRunEntity,
        artifacts: RunArtifacts,
        targetPath: String,
        title: String,
        bytes: ByteArray,
        stepId: String,
    ): String? {
        val store = staging ?: return null
        if (bytes.size !in 1..StagedArtifactStore.MAX_GENERATED_FILE_BYTES) return null
        val target = workspaceManager?.generatedFileState(targetPath, sessionId)
            as? io.zer0.muse.workspace.WorkspaceManager.GeneratedFileState.Missing ?: return null
        val candidate = StagedArtifactStore.Candidate(
            targetRef = target.path,
            content = "",
            baseHash = StagedArtifactStore.MISSING_TARGET_HASH,
            taskRevision = run.taskRevision,
            sourceRunId = run.runId,
            contentHash = io.zer0.common.Hashing.sha256Hex(bytes),
            hasBaseSnapshot = true,
            generatedFile = StagedArtifactStore.GeneratedFile(title, java.util.Base64.getEncoder().encodeToString(bytes)),
        )
        val alreadyStaged = artifacts.generatedByTarget[target.path]
        if (alreadyStaged != null) {
            if (alreadyStaged.contentHash != candidate.contentHash) return null
            artifacts.steps += stepId
            artifacts.baseHashes[stepId] = candidate.baseHash
            return alreadyStaged.ref
        }
        return recordStagedArtifact(store, candidate, artifacts, stepId)
    }

    private fun recordStagedArtifact(
        store: StagedArtifactStore,
        candidate: StagedArtifactStore.Candidate,
        artifacts: RunArtifacts,
        stepId: String,
    ): String {
        val artifact = store.stageArtifact(candidate)
        if (candidate.generatedFile != null) artifacts.generatedByTarget[candidate.targetRef] = artifact
        artifacts.refs += artifact.ref
        artifacts.steps += stepId
        artifacts.baseHashes[stepId] = candidate.baseHash
        return artifact.ref
    }

    private suspend fun handleApprovalRequired(
        task: BotTaskEntity,
        run: TaskRunEntity,
        cancellation: SubagentCancellation,
        toolName: String,
        toolCallId: String,
        argsJson: String,
        stepId: String,
    ): SubagentRunner.ApprovalRequestResult {
        val argumentsHash = StagedArtifactStore.hashOf(argsJson)
        val resourceVersion = baselineHashFor(
            toolTargetPath(toolName, argsJson, task.resourceScope),
            task.originSessionId,
        )
        val approvalContext = ApprovalContext(
            task = task,
            run = run,
            toolName = toolName,
            argsJson = argsJson,
            stepId = stepId,
            argumentsHash = argumentsHash,
            sideEffect = classifySideEffect(toolName),
        )
        val approved = consumeApproval(
            context = approvalContext,
            resourceVersion = resourceVersion,
            failureMessage = "读取已批准步骤失败",
        )
        if (approved != null) return SubagentRunner.ApprovalRequestResult.Approved(approved.approvalId)

        val approval = try {
            repository.requestApproval(
                taskId = task.taskId,
                runId = run.runId,
                taskRevision = run.taskRevision,
                stepId = stepId,
                toolCallId = toolCallId,
                toolName = toolName,
                arguments = argsJson,
                argumentsHash = argumentsHash,
                baseHash = resourceVersion,
                sideEffect = approvalContext.sideEffect,
                risk = "NORMAL",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            Logger.w("BotTaskScheduler", "建审批卡失败: ${e.message}", e)
            null
        }
        return when {
            approval == null -> SubagentRunner.ApprovalRequestResult.Failed("审批请求没有保存，任务状态或版本已变化")
            approvalService == null -> SubagentRunner.ApprovalRequestResult.Created(approval.approvalId)
            else -> waitForApproval(cancellation, approval, approvalContext)
        }
    }

    private suspend fun recordToolStart(
        task: BotTaskEntity,
        run: TaskRunEntity,
        stepLabels: MutableMap<String, String>,
        toolName: String,
        argsJson: String,
        index: Int,
        restoreGeneration: Long,
    ): String = runCatching {
        val label = describeToolStep(toolName, argsJson)
        val step = repository.recordStep(
            runId = run.runId,
            stepIndex = index,
            toolName = toolName,
            argumentsHash = StagedArtifactStore.hashOf(argsJson),
            baseHash = baselineHashFor(
                toolTargetPath(toolName, argsJson, task.resourceScope),
                task.originSessionId,
            ),
            approvalId = "",
            sideEffect = classifySideEffect(toolName),
            displayLabel = label,
            assigneeBotId = task.botId,
            expectedRun = run,
            generation = restoreGeneration,
        )
        stepLabels[step.stepId] = label
        progressBus?.onStepStarted(
            LiveMissionProgressBus.LiveStep(
                stepId = step.stepId,
                taskId = task.taskId,
                stepIndex = index,
                toolName = toolName,
                displayLabel = label,
                status = StepExecutionStatus.RUNNING,
                assigneeBotId = task.botId,
                startedAt = step.startedAt,
            ),
        )
        step.stepId
    }.onFailure {
        Logger.e(
            "BotTaskScheduler",
            "记录步骤失败，账本将不完整（可能导致误判返工）: $toolName ${it.message}",
            it,
        )
    }.getOrDefault(SubagentRunner.STEP_LEDGER_FAILED)

    private suspend fun finishToolStep(
        task: BotTaskEntity,
        run: TaskRunEntity,
        stagedArtifactSteps: Set<String>,
        stagedArtifactBaseHashes: Map<String, String>,
        stepId: String,
        success: Boolean,
    ) {
        if (stepId.isBlank()) return
        val stepStatus = if (success) StepExecutionStatus.SUCCEEDED else StepExecutionStatus.FAILED
        runCatching {
            repository.listSteps(run.runId)
                .firstOrNull { it.stepId == stepId }
                ?.let { step ->
                    val stagedBaseHash = stagedArtifactBaseHashes[stepId]
                    val completed = if (stepId !in stagedArtifactSteps || stagedBaseHash == null) {
                        step
                    } else {
                        step.copy(baseHash = stagedBaseHash, sideEffect = StepSideEffect.RETRY_SAFE)
                    }
                    repository.finishStep(completed, status = stepStatus)
                }
        }.onFailure {
            Logger.w("BotTaskScheduler", "收尾步骤失败: ${it.message}")
        }
        progressBus?.onStepFinished(taskId = task.taskId, stepId = stepId, status = stepStatus)
    }

    private suspend fun recordToolOutput(
        task: BotTaskEntity,
        run: TaskRunEntity,
        stepId: String,
        toolName: String,
        summary: String,
        success: Boolean,
    ) {
        val stepStatus = if (success) StepExecutionStatus.SUCCEEDED else StepExecutionStatus.FAILED
        progressBus?.onStepFinished(
            taskId = task.taskId,
            stepId = stepId,
            status = stepStatus,
            summary = summary,
        )
        if (stepId.isBlank() || summary.isBlank()) return
        runCatching {
            repository.listSteps(run.runId)
                .firstOrNull { it.stepId == stepId }
                ?.let { existing -> repository.finishStep(existing, status = stepStatus, summary = summary) }
        }.onFailure {
            Logger.w("BotTaskScheduler", "回写步骤摘要失败($toolName): ${it.message}")
        }
    }

    private suspend fun consumeApproval(
        context: ApprovalContext,
        resourceVersion: String,
        failureMessage: String,
    ): ApprovalRequestEntity? = try {
        repository.consumeApprovedApproval(
            taskId = context.task.taskId,
            runId = context.run.runId,
            taskRevision = context.run.taskRevision,
            stepId = context.stepId,
            toolName = context.toolName,
            argumentsHash = context.argumentsHash,
            resourceVersion = resourceVersion,
            sideEffect = context.sideEffect,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: java.io.IOException) {
        Logger.w("BotTaskScheduler", "$failureMessage: ${e.message}", e)
        null
    }

    private suspend fun waitForApproval(
        cancellation: SubagentCancellation,
        approval: ApprovalRequestEntity,
        context: ApprovalContext,
    ): SubagentRunner.ApprovalRequestResult {
        var outcome: SubagentRunner.ApprovalRequestResult =
            SubagentRunner.ApprovalRequestResult.Created(approval.approvalId)
        var settled: ApprovalRequestEntity? = null
        while (kotlinx.coroutines.currentCoroutineContext().isActive &&
            !cancellation.isCancelled && settled == null
        ) {
            delay(250L)
            repository.getApproval(approval.approvalId)?.let { current ->
                if (current.expiresAt > 0 && current.expiresAt < System.currentTimeMillis() &&
                    !ApprovalStatus.isSettled(current.status)
                ) {
                    runCatching { approvalService?.sweepExpired() }
                }
                repository.getApproval(approval.approvalId)
                    ?.takeIf { refreshed -> ApprovalStatus.isSettled(refreshed.status) }
                    ?.let { refreshed -> settled = refreshed }
            }
        }
        settled?.let { refreshed ->
            repository.transition(context.task.taskId, BotTaskStatusMachine.Event.RESUME_IN_PLACE)
            outcome = approvalOutcome(refreshed, context)
        }
        return outcome
    }

    private suspend fun approvalOutcome(
        approval: ApprovalRequestEntity,
        context: ApprovalContext,
    ): SubagentRunner.ApprovalRequestResult = when (approval.status) {
        ApprovalStatus.APPROVED -> {
            val currentResourceVersion = baselineHashFor(
                toolTargetPath(context.toolName, context.argsJson, context.task.resourceScope),
                context.task.originSessionId,
            )
            val consumed = consumeApproval(
                context = context,
                resourceVersion = currentResourceVersion,
                failureMessage = "读取当前步骤审批失败",
            )
            consumed?.let { SubagentRunner.ApprovalRequestResult.Approved(it.approvalId) }
                ?: SubagentRunner.ApprovalRequestResult.Denied("审批已失效，请重新确认")
        }
        ApprovalStatus.DENIED -> SubagentRunner.ApprovalRequestResult.Denied(
            approval.decisionReason.ifBlank { "用户拒绝了该操作" },
        )
        else -> SubagentRunner.ApprovalRequestResult.Denied("审批已过期或失效（${approval.status}）")
    }

    /**
     * 并发满时把队首任务转成"等资源"，并在有空位时恢复。
     *
     * 只动**队首一条**：把整个队列都转成等待会让用户看到满屏"在等资源"，
     * 而实际上只有一个能先跑。转一条，语义最接近真实情况。
     *
     * 恢复侧按 `WAITING_RESOURCE` 状态查，不猜 Bot id ——
     * `claimCandidates` 本身就是跨 Bot 的。
     */
    private suspend fun parkHeadForResource() {
        // 有空位：把等资源的任务放回队列。
        //
        // 用专门的 `parkedForResource` 而不是拿 `claimCandidates` 过滤 ——
        // 后者只查 QUEUED，过滤 WAITING_RESOURCE 永远为空，
        // 那会让这个恢复分支变成死代码，任务进了等待态就再也出不来。
        val waiting = repository.parkedForResource(MAX_PARKED)
        if (waiting.isNotEmpty()) {
            waiting.forEach { task ->
                repository.transition(task.taskId, BotTaskStatusMachine.Event.RESUME_FROM_RESOURCE)
                Logger.d("BotTaskScheduler", "有空位，任务恢复排队: ${task.taskId}")
            }
            return
        }
        // 没空位：把队首一条转成等资源。
        val head = repository.claimCandidates(1).firstOrNull() ?: return
        val moved = repository.transition(head.taskId, BotTaskStatusMachine.Event.WAIT_RESOURCE)
        if (moved != null) {
            Logger.d("BotTaskScheduler", "并发满，任务转等资源: ${head.taskId}")
        }
    }

    /**
     * 收尾：落 run 终态、把任务送进审核、发一条结果事件。
     *
     * 注意 COMPLETED 只代表"跑完了"，任务仍停在 REVIEWING ——
     * 未经审核的结果不能当作成功汇报给用户。
     */
    private suspend fun onRunFinished(
        task: BotTaskEntity,
        run: TaskRunEntity,
        result: SubagentRunner.Result,
        stagedArtifactRefs: List<String>,
        restoreGeneration: Long,
    ): Boolean {
        if (result.approvalPending) {
            repository.closeRun(run.runId, TaskRunStatus.WAITING_APPROVAL)
            return false
        }
        if (repository.parkDeviceWorkflow(run, restoreGeneration)) return false
        if (RuntimeAgentResumePolicy.shouldPark(result)) {
            repository.closeRun(run.runId, TaskRunStatus.WAITING_RESOURCE, RuntimeMissing.CODE)
            repository.transition(task.taskId, BotTaskStatusMachine.Event.WAIT_RESOURCE)
            Logger.i("BotTaskScheduler", "任务等待运行环境安装: ${task.taskId}/${run.runId}")
            return false
        }
        if (!result.success) {
            return handleFailedRun(task, run, result, restoreGeneration)
        }
        return handleSuccessfulRun(task, run, result, stagedArtifactRefs, restoreGeneration)
    }

    private suspend fun handleFailedRun(
        task: BotTaskEntity,
        run: TaskRunEntity,
        result: SubagentRunner.Result,
        generation: Long,
    ): Boolean {
        val reason = result.error ?: "runner_failed"
        if (!repository.reconcileInterruptedRun(run, generation, reason, TaskRunStatus.FAILED)) return false
        repository.appendEvent(
            botId = task.botId,
            originSessionId = task.originSessionId,
            taskId = task.taskId,
            runId = run.runId,
            kind = BotEventKind.TASK_FAILED,
            dedupeKey = "task-failed:${task.taskId}:${run.runId}",
        )
        return false
    }

    private suspend fun loadScopedSkillInstructions(task: BotTaskEntity): String? = resultOf {
        val skill = resolveScopedRoutineSkill(task, repository, skillRepository) ?: return@resultOf null
        val instructions = io.zer0.muse.tools.SkillImporter.decodePromptText(skill.implementationKotlin)
            ?.trim()?.takeIf(String::isNotBlank) ?: return@resultOf null
        val versions = context?.let { TeachAppVersionReader.installed(it.applicationContext) } ?: TeachAppVersionReader { null }
        TeachSkillCompatibility.annotate(skill, instructions, versions)
    }.onError { _, error ->
        Logger.w("BotTaskScheduler", "读取空间技能失败", error)
    }.getOrNull()

    private suspend fun mayExecuteScopedSkill(task: BotTaskEntity, restoreGeneration: Long): Boolean {
        if (ProcessWriteGate.restoring || ProcessWriteGate.generation != restoreGeneration) return false
        val available = resultOf { resolveScopedRoutineSkill(task, repository, skillRepository) != null }
            .onError { _, error -> Logger.w("BotTaskScheduler", "无法核对空间技能授权", error) }
            .getOrNull() == true
        return available && !ProcessWriteGate.restoring && ProcessWriteGate.generation == restoreGeneration
    }

    private suspend fun failUnavailableScopedSkill(task: BotTaskEntity, run: TaskRunEntity) {
        repository.closeRun(run.runId, TaskRunStatus.FAILED, "关联的示范技能或惯例已不可用")
        if (repository.transition(task.taskId, BotTaskStatusMachine.Event.FAIL_BEFORE_EXECUTION) == null) return
        repository.appendEvent(
            botId = task.botId,
            originSessionId = task.originSessionId,
            taskId = task.taskId,
            runId = run.runId,
            kind = BotEventKind.TASK_FAILED,
            dedupeKey = "task-failed:${task.taskId}:${run.runId}",
        )
    }

    private suspend fun handleSuccessfulRun(
        task: BotTaskEntity,
        run: TaskRunEntity,
        result: SubagentRunner.Result,
        stagedArtifactRefs: List<String>,
        restoreGeneration: Long,
    ): Boolean {
        val stagedIds = stagedArtifactRefs.distinct()
        val payload = buildString {
            append(result.summary.take(MAX_SUMMARY_CHARS))
            if (stagedIds.isNotEmpty()) {
                append("\n")
                append(BotResultApplier.STAGED_MARKER)
                append(stagedIds.joinToString(","))
                append("]")
            }
        }
        if (!repository.finishExecution(task.taskId, run.runId, run.taskRevision, payload, restoreGeneration)) {
            Logger.w("BotTaskScheduler", "执行结果与任务版本不匹配，结果未进入审核: ${task.taskId}")
            return false
        }

        // 立刻走一遍审核 → 应用。
        //
        // 不做这一步的话，候选会一直躺在暂存区：用户看到"任务完成"，
        // 但目标文件一个字没变。那是最糟的失败方式 —— 声称做了却没做。
        val reviewer = applier ?: run {
            // 没有 applier 就没人审核，任务会永久停在 REVIEWING。
            // 这不是"跳过审核"，是装配缺失 —— 必须留痕，否则用户看到
            // 任务一直"在核对结果"，而实际上根本没人在核对。
            Logger.e("BotTaskScheduler", "没有注入 BotResultApplier，任务将停在 REVIEWING: ${task.taskId}")
            return true
        }
        val reviewOutcome = runCatching {
            reviewer.process(
                task = task,
                run = run,
                payloadRef = payload,
                expectedBaseHash = "",
                criteria = task.acceptanceCriteria,
            )
        }.onFailure {
            if (it is CancellationException) throw it
            Logger.w("BotTaskScheduler", "审核应用失败: ${it.message}", it)
            repository.markReviewForVerification(task, restoreGeneration, failedRunId = run.runId)
        }.getOrNull()

        // 审查 P1-10：`process` 的返回值此前被丢弃。
        //
        // 后果：`BotResultApplier` 在"审核通过但没写成功"时返回 `applied = false`，
        // 但状态已经被它内部转成了 SUCCEEDED —— 用户看到"完成了"，文件却没变。
        // 那正是这个函数自己点名的"声称做了却没做"。
        //
        // 这里只把这种情况显式打出来，不强行改状态：
        // `process` 内部已按审核结论做过转移，外部再改会和状态机打架
        // （SUCCEEDED 是终态，任何事件都会被拒）。真正的修法在 applier 内部。
        if (reviewOutcome != null && !reviewOutcome.accepted) {
            Logger.e(
                "BotTaskScheduler",
                "结果未通过审核或未能结算: ${task.taskId} ${reviewOutcome.blockedReason}",
            )
        } else if (reviewOutcome?.accepted == true && task.requestMessageId.isNotBlank()) {
            // 审核通过正式交付时，将来源用户消息的角标反应联动更新为完成态，形成自然闭环。
            runCatching {
                annotationService?.annotate(
                    botId = task.botId,
                    originSessionId = task.originSessionId,
                    targetMessageId = task.requestMessageId,
                    kind = AnnotationKind.REACTION,
                    assetRef = "✅",
                    contentHash = "",
                )
            }.onFailure {
                Logger.w("BotTaskScheduler", "任务完成联动更新消息角标失败: ${it.message}")
            }
        }
        return true
    }

    /**
     * 取消一个任务。
     *
     * 先置 CANCEL_REQUESTED 再真正中断 —— 顺序反了会让用户在"已取消"之后
     * 又收到一条完成汇报。
     *
     * ## 副作用已发生时要报 PARTIAL，不能报"已取消"
     *
     * 审查 P1-5：原实现无条件走 `CANCEL_CONFIRM → CANCELLED`，从不看步骤账本。
     *
     * 后果：已经发过通知、已经改过文件的任务，被如实汇报成"已取消，什么都没发生"。
     * 用户会以为世界回到了动手之前 —— 而通知已经发出去了，文件已经变了。
     *
     * `CANCEL_TO_PARTIAL` 事件一直存在，但从未被发出。现在补上：
     * 账本里有任何 `NO_BLIND_REPLAY` 步骤，就走 PARTIAL。
     */
    suspend fun cancel(taskId: String) {
        val restoreGeneration = ProcessWriteGate.generation
        val task = repository.getTask(taskId) ?: return
        if (!repository.requestTaskCancellation(task, restoreGeneration)) return
        progressBus?.discardSteer(TaskSteeringTarget.from(task), restoreGeneration)
        repository.listRuns(taskId).forEach { run ->
            cancellations[run.runId]?.cancel()
            runningJobs[run.runId]?.cancel()
        }
        repository.settleTaskCancellation(task, restoreGeneration)
    }

    private suspend fun reconcilePendingCancellations(generation: Long) {
        repository.cancellingTasks().forEach { task ->
            if (task.taskId !in activeTaskIds) {
                repository.settleTaskCancellation(task, generation)
            }
        }
    }

    /**
     * 超时的任务按持久状态结算，避免重复执行结果尚未确认的操作。
     */
    suspend fun sweepOverdue(): Int = tickMutex.withLock {
        val generation = ProcessWriteGate.generation
        if (ProcessWriteGate.restoring) return@withLock 0
        reconcilePendingCancellations(generation)
        val overdue = repository.runningRuns().filter { run -> governor.isOverdue(run.startedAt) }
        var settled = 0
        overdue.forEach { run ->
            Logger.w("BotTaskScheduler", "任务超时: ${run.runId}")
            cancellations[run.runId]?.cancel()
            runningJobs[run.runId]?.cancel()
            if (repository.reconcileInterruptedRun(run, generation, "task_timeout")) settled++
        }
        settled
    }

    /** 驱动与对账共用锁，防止把本进程刚领取的任务当作遗留任务。 */
    suspend fun reconcileAfterRestart() = tickMutex.withLock {
        val generation = ProcessWriteGate.generation
        if (ProcessWriteGate.restoring) return@withLock
        reconcilePendingCancellations(generation)
        repository.runningRuns().forEach { run ->
            if (!runningJobs.containsKey(run.runId)) repository.reconcileInterruptedRun(run, generation, "stale_lease")
        }
        repository.runningTasks().forEach { task ->
            if (task.taskId !in activeTaskIds) repository.reconcileTaskWithoutRunningAttempt(task, generation)
        }
        reconcileReviewingResults(generation)
    }

    private suspend fun reconcileReviewingResults(generation: Long) {
        repository.reviewingTasks().forEach { task ->
            if (task.taskId in activeTaskIds || ProcessWriteGate.restoring || generation != ProcessWriteGate.generation) return@forEach
            val receipt = repository.interruptedReviewReceipt(task)
            if (receipt == null) {
                repository.markReviewForVerification(task, generation)
                return@forEach
            }
            val reviewer = applier ?: return@forEach
            val (run, resultEvent) = receipt
            runCatching {
                reviewer.recover(task, run, resultEvent.payloadRef)
            }.onFailure {
                if (it is CancellationException) throw it
                Logger.w("BotTaskScheduler", "审核恢复失败: ${task.taskId} | ${it.message}", it)
                repository.markReviewForVerification(task, generation, failedRunId = run.runId)
            }.getOrNull()?.let { outcome ->
                if (!outcome.accepted) {
                    Logger.w("BotTaskScheduler", "审核恢复仍需处理: ${task.taskId} | ${outcome.blockedReason}")
                }
            }
        }
    }

    /**
     * 工具 → 副作用类别。
     *
     * SAFE 级工具是只读的（读文件、搜索、查询），重放不会产生新副作用；
     * NORMAL 及以上一律按"不可盲重放"处理 —— 它们会写东西，而"写得对不对"
     * 只有审核能判断。
     *
     * 拿不到风险等级时按 NO_BLIND_REPLAY 处理：不知道就不重放。
     */
    /**
     * 读目标当前内容并算 hash；读不到返回空串。
     *
     * 空串的语义是"不知道动手前是什么样"，不是"文件原本不存在"。
     * 应用阶段见到空 baseHash 会跳过冲突检查 —— 那是既有行为，
     * 但至少现在"读到了"的情况下不会再跳过。
     */
    private suspend fun baselineHashFor(targetRef: String, sessionId: String): String {
        if (targetRef.isBlank()) return ""
        val manager = workspaceManager
        if (manager != null) {
            val mountScope = manager.sessionMountIds(sessionId)
            return when (val snapshot = manager.readSnapshotForWrite(targetRef, mountScope)) {
                is io.zer0.muse.workspace.WorkspaceManager.WriteSnapshot.Existing ->
                    StagedArtifactStore.hashSnapshot(snapshot.content)
                io.zer0.muse.workspace.WorkspaceManager.WriteSnapshot.Missing ->
                    StagedArtifactStore.MISSING_TARGET_HASH
                is io.zer0.muse.workspace.WorkspaceManager.WriteSnapshot.Refused -> {
                    Logger.w("BotTaskScheduler", "读取资源基线失败: $targetRef | ${snapshot.reason}")
                    StagedArtifactStore.UNREADABLE_TARGET_HASH
                }
            }
        }
        val io = workspaceIO ?: return ""
        return runCatching {
            StagedArtifactStore.hashSnapshot(io.read(targetRef))
        }.onFailure {
            Logger.d("BotTaskScheduler", "读取目标基线失败: $targetRef ${it.message}")
        }.getOrDefault(StagedArtifactStore.MISSING_TARGET_HASH)
    }

    private fun toolTargetPath(toolName: String, argsJson: String, fallback: String): String {
        val args = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(argsJson) as? kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: return fallback
        val key = when (toolName) {
            io.zer0.muse.tools.WorkspaceTool.NAME_COPY -> "to"
            io.zer0.muse.tools.WorkspaceTool.NAME_MOVE -> "from"
            else -> "path"
        }
        return args[key]
            ?.let { it as? kotlinx.serialization.json.JsonPrimitive }
            ?.content
            ?.takeIf { it.isNotBlank() }
            ?: fallback
    }

    /**
     * 工具 → 副作用类别。
     *
     * ## 为什么不能只用风险等级
     *
     * 审查 P2-11：原实现把 `ToolRiskLevel.SAFE` 一律判成 `RETRY_SAFE`（可重放）。
     * 但风险等级衡量的是"要不要用户批准"，不是"重放会不会产生新副作用"。
     *
     * 具体例子：`generate_qr_code` 是 SAFE（不危险，不需要批准），
     * 但它**会生成图片并挂到消息上** —— 重放会多出一张图。
     *
     * 更糟的是它在中心任务里**既不过审批、又被当可重放**，两个判断都基于同一个错误前提。
     *
     * ## 判据
     *
     * 1. 显式列出的写盘工具 → `NO_BLIND_REPLAY`（不管风险等级）；
     * 2. 其余 SAFE → `RETRY_SAFE`；
     * 3. 拿不到等级 → `NO_BLIND_REPLAY`（不知道就不重放）。
     */
    private fun classifySideEffect(toolName: String): String {
        // 已知会写盘但风险等级为 SAFE 的工具。
        //
        // 这份清单是**补偿**，不是正解：正解是给 `ToolDef` 加显式的副作用声明，
        // 让每个工具自己说"我重放安全吗"。那要动工具注册表，改动面更大。
        // 在此之前，这里至少不会把已知的写盘操作当成可重放。
        if (toolName in SAFE_BUT_WRITES) {
            Logger.d("BotTaskScheduler", "SAFE 但会写盘，按不可重放处理: $toolName")
            return StepSideEffect.NO_BLIND_REPLAY
        }
        val level = runCatching { toolRegistryRef?.getToolRiskLevel(toolName) }
            .onFailure { Logger.w("BotTaskScheduler", "读取工具风险失败: ${it.message}") }
            .getOrNull()
        return when (level) {
            io.zer0.muse.tools.ToolRiskLevel.SAFE -> StepSideEffect.RETRY_SAFE
            null -> StepSideEffect.NO_BLIND_REPLAY
            else -> StepSideEffect.NO_BLIND_REPLAY
        }
    }

    /** 是否还有在跑的任务（保活层据此决定前台服务去留）。 */
    fun hasRunningWork(): Boolean = runningJobs.values.any { it.isActive }

    private fun buildContext(task: BotTaskEntity): String {
        val sb = StringBuilder()
        if (task.acceptanceCriteria.isNotBlank()) {
            sb.appendLine("验收标准：")
            sb.appendLine(task.acceptanceCriteria)
        }
        if (task.resourceScope.isNotBlank()) {
            sb.appendLine("可改动范围：")
            sb.appendLine(task.resourceScope)
            sb.appendLine("范围之外一律不要改动。")
        }
        sb.appendLine("任务版本：${task.revision}（约束变更时以最新版本为准）")
        return sb.toString().trim()
    }

    /**
     * 从 resourceScope 里抽出路径提示。
     *
     * 只做"看起来像路径"的粗筛：这里不是安全边界，真正的边界在工具执行前的
     * 权限闸与写锁里。给错了顶多让子 Agent 多找一遍文件。
     */
    private fun parsePaths(scope: String): List<String>? {
        if (scope.isBlank()) return null
        val paths = scope.split(COMMA, NEWLINE, SEMICOLON)
            .map { it.trim() }
            .filter { it.contains("/") || it.contains(".") }
        return paths.takeIf { it.isNotEmpty() }
    }

    /** 将底层工具名和参数摘要翻译成用户一眼能看懂的实时步骤说明。 */
    private fun describeToolStep(toolName: String, argsJson: String): String {
        val targetPath = toolTargetPath(toolName, argsJson, "")
        val shortTarget = targetPath.substringAfterLast('/').take(40)
        return when {
            toolName.contains("search", ignoreCase = true) || toolName.contains("web", ignoreCase = true) ->
                "联网检索相关资料"
            toolName.contains("python", ignoreCase = true) ->
                "在沙盒电脑中运行 Python 脚本"
            toolName.contains("node", ignoreCase = true) || toolName.contains("javascript", ignoreCase = true) ->
                "在沙盒电脑中运行 Node 脚本"
            toolName.contains("shell", ignoreCase = true) || toolName.contains("bash", ignoreCase = true) ->
                "在沙盒终端执行命令"
            toolName.contains("virtual_display", ignoreCase = true) || toolName.contains("ui_agent", ignoreCase = true) ->
                "在后台虚拟屏操作应用"
            toolName == io.zer0.muse.tools.WorkspaceTool.NAME_READ ->
                if (shortTarget.isNotBlank()) "读取文件 $shortTarget" else "读取工作区文件"
            toolName == io.zer0.muse.tools.WorkspaceTool.NAME_WRITE ||
                toolName == io.zer0.muse.tools.WorkspaceTool.NAME_EDIT ->
                if (shortTarget.isNotBlank()) "更新文件 $shortTarget" else "写入工作区文件"
            toolName == io.zer0.muse.tools.WorkspaceTool.NAME_LIST ->
                "浏览工作区目录"
            toolName == io.zer0.muse.tools.WorkspaceTool.NAME_GREP ->
                "检索工作区内容"
            toolName.contains("channel", ignoreCase = true) ->
                "通过外部渠道同步信息"
            else ->
                "执行 ${toolName.replace('_', ' ')}"
        }
    }

    companion object {
        /** 事件里保留的结果摘要上限。正文走产物，事件只留够判断的片段。 */
        private const val MAX_SUMMARY_CHARS = 2000

        /**
         * 驱动轮询间隔。
         *
         * 5 秒：用户派工后最多等这么久就开始做，而空转成本只是一次计数查询。
         * 更快没有意义（用户感知不到 2 秒与 5 秒的差别），更慢会让"接单"显得迟滞。
         */
        /**
         * 一次最多恢复多少条"等资源"任务。
         *
         * 不需要大：并发空位通常只有 1–2 个，多恢复只会让它们重新排回队首。
         */
        private const val MAX_PARKED = 4

        const val DEFAULT_DRIVE_INTERVAL_MS = 5_000L
        private const val EVENT_PRUNE_INTERVAL_MS = 5 * 60_000L

        /**
         * 风险等级为 SAFE、但重放会产生新副作用的工具。
         *
         * `ToolRiskLevel` 衡量的是"要不要用户批准"，不是"重放安全吗"。
         * 两者在大多数工具上一致，但不完全重合 —— 这个清单收的是不重合的部分。
         *
         * 加新条目时问一句：这个工具跑两次，用户会看到两份结果吗？
         */
        private val SAFE_BUT_WRITES: Set<String> = setOf(
            // 生成二维码图片并挂到消息上：跑两次会多一张图。
            "generate_qr_code",
        )

        private const val COMMA = ","
        private const val NEWLINE = "\n"
        private const val SEMICOLON = ";"
    }
}
