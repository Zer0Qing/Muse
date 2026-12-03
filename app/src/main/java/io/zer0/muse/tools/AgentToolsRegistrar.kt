package io.zer0.muse.tools

import android.content.Context
import io.zer0.memory.experience.ExperienceRepository
import io.zer0.memory.fact.FactStore
import io.zer0.memory.runtime.DeleteMemoryRequest
import io.zer0.memory.runtime.DeleteMemoryResult
import io.zer0.memory.runtime.MemoryScopeKey
import io.zer0.memory.runtime.MemorySearchRequest
import io.zer0.memory.runtime.MemorySearchResult
import io.zer0.memory.runtime.MemoryUseCases
import io.zer0.memory.runtime.PinMemoryRequest
import io.zer0.memory.runtime.PinMemoryResult
import io.zer0.memory.runtime.SaveMemoryRequest
import io.zer0.memory.runtime.SaveMemoryResult
import io.zer0.memory.runtime.UnpinMemoryRequest
import io.zer0.memory.runtime.UnpinMemoryResult
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.card.CardTemplate
import io.zer0.muse.data.card.StructuredCard
import io.zer0.muse.data.subagent.SubagentThreadStore
import io.zer0.muse.notification.MuseNotificationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking

/**
 * Agent 工具注册器（实现自既有工具系统）。
 *
 * 将所有从 既有工具系统实现的工具注册到现有 ToolRegistry：
 *  - pin_memory / unpin_memory（Phase 1C）
 *  - memory_config_get / memory_config_set（记忆系统参数读写）
 *  - recall_experience / record_experience（Phase 3B）
 *  - search_memory（Phase 1 v6）
 *  - save_memory / delete_memory（v2.x: 记忆库自管 — 显式写入/删除）
 *  - todo_write（Phase 4A）
 *  - show_card（Phase 4B）
 *  - notify（Phase 4C）
 *  - current_status（Phase 4D）
 *  - subagent_task（Phase 5A / v1.202: launch+reply+close 三件套）
 *  - subagent_run（v1.0.52 P2-1: 同步阻塞式独立子 agent,完整工具循环 + XML 协议）
 *  - find_tools（v2.x: 工具库按需检索 — 分层收窄的补全通道,命中即装载后续轮次可见）
 *  - get_token_usage（v2.x: token 消耗与上下文占用自查）
 */
// 该注册器聚合多个工具域依赖，拆分需同步调整工具注册生命周期，暂保留局部豁免。
@Suppress("LongParameterList")
class AgentToolsRegistrar(
    private val toolRegistry: ToolRegistry,
    private val experienceRepository: ExperienceRepository,
    /**
     * 记忆读写的唯一生产入口。
     *
     * 必需而不是可空：注册器一旦允许缺它，就同时存在「use cases」与「直接 store」两套真相，
     * 而抑制态默认不外泄、跨空间删除拒绝、助手隔离只在其中一套里生效 —— 漂移只是时间问题。
     */
    private val memoryUseCases: MemoryUseCases,
    private val settings: SettingsRepository,
    private val notificationManager: MuseNotificationManager,
    private val context: Context,
    // v1.202: SubagentTool 所需依赖 — 委派执行 / 线程管理 / 异步结果回灌 / 后台 Scope
    private val skillExecutor: SkillExecutor,
    private val subagentThreadStore: SubagentThreadStore,
    private val deferredResultStore: DeferredResultStore,
    private val appScope: CoroutineScope,
    // v1.0.52 P2-1: SubagentRunSkill 所需 — 同步阻塞式独立子 agent 运行器
    private val subagentRunner: SubagentRunner,
    // v2.0: 卡片数据绑定 — show_card 数据写入 + update_card_data 工具
    private val cardDataStore: io.zer0.muse.data.card.CardDataStore? = null,
    /**
     * v2.6.7: tool_status 需要读三层通道就绪状态。
     *
     * 为 null 时不注册该工具（测试环境或未装配自动化模块的宿主）——
     * 宁可不提供，也不能提供一个拿不到真实状态的假货。
     */
    private val automationManager: io.zer0.muse.automation.core.AutomationManager? = null,
    /** v2.6.9: 牵挂账本 —— note_thought 工具写入，主动消息调度的燃料。 */
    private val proactiveThoughtStore: io.zer0.muse.data.proactive.ProactiveThoughtRepository? = null,
    /** v2.x: token 用量自查 — 用量流水只读口；为 null 时工具回报不可用，不用空数据冒充。 */
    private val usageRecordDao: io.zer0.muse.data.stats.UsageRecordDao? = null,
    /** 本会话用量读取器（用量流水没有会话维度，该数字取自消息行的实测字段）。 */
    private val sessionUsageReader: (suspend (String) -> TokenUsageTool.SessionUsage?)? = null,
    /** 当前上下文占用（占用, 上限）；由 ChatViewModel 绑定，未绑定时工具侧整行省略。 */
    private val contextOccupancy: (() -> Pair<Int, Int>?)? = null,
    /** facts 表查不到时的编译摘要回落口；为空时 search_memory 只报事实表结果。 */
    private val compiledSummarySearch: SearchMemoryTool.CompiledSummarySearch? = null,
) {
    init {
        registerAll()
    }

    /**
     * 注册牵挂记账工具。
     *
     * 账本未就绪时也给模型一个真实答复，而不是抛异常：
     * 工具列表是全局共享的，某个工具在特定宿主下不可用属于正常情况。
     * 单独抽成函数是因为 registerAll 的圈复杂度已经贴着上限，
     * 再往里塞一个分支就会爆。
     */
    private fun registerNoteThought() {
        toolRegistry.registerWithContext(NoteThoughtTool.toolDef()) { args, executionContext ->
            proactiveThoughtStore?.let { store ->
                NoteThoughtTool.execute(args, store, executionContext)
            } ?: "Error: 牵挂账本未就绪"
        }
    }

    /**
     * token 用量自查（get_token_usage）。
     *
     * 三个数据源各自独立降级：用量流水缺失 → 明确报不可用；会话读取器缺失 → 只少一行；
     * 上下文探针未绑定（后台任务 / 未打开对话）→ 整行省略。任何一项都不会被编成 0。
     */
    private fun registerTokenUsage() {
        toolRegistry.registerWithContext(TokenUsageTool.toolDef()) { args, executionContext ->
            TokenUsageTool.execute(
                args = args,
                context = executionContext,
                dao = usageRecordDao,
                sessionUsage = sessionUsageReader,
                contextOccupancy = contextOccupancy,
            )
        }
    }

    fun registerAll() {
        // v2.6.7: 工具可用性总览 —— 一次告诉模型「现在真正能用什么」。
        // 助手自审：「206 个工具，而且没有地图」。它要的不是更多工具，是边界。
        automationManager?.let { manager ->
            toolRegistry.register(ToolStatusTool.toolDef()) { args ->
                ToolStatusTool.execute(
                    args,
                    toolRegistry,
                    manager,
                    runtimePermissionChecks = mapOf(
                        ToolRequirements.Channel.CONTACTS to (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED),
                        ToolRequirements.Channel.CALENDAR to (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_CALENDAR) == android.content.pm.PackageManager.PERMISSION_GRANTED),
                        ToolRequirements.Channel.CALENDAR_WRITE to (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_CALENDAR) == android.content.pm.PackageManager.PERMISSION_GRANTED),
                        ToolRequirements.Channel.WRITE_SYSTEM_SETTINGS to android.provider.Settings.System.canWrite(context),
                    ),
                )
            }
        }

        // Phase 1C：置顶记忆
        toolRegistry.registerWithContext(PinMemoryTool.toolDef()) { args, executionContext ->
            longTermMemoryWriteBlockReason(executionContext)
                ?: runBlocking { pinMemoryViaUseCases(memoryUseCases, executionContext, args) }
        }
        // 记忆系统参数：此前只有内容读写，参数只能在设置页手拖。
        toolRegistry.registerWithContext(MemoryConfigTool.getDef()) { _, _ ->
            MemoryConfigTool.get(settings)
        }
        toolRegistry.registerWithContext(MemoryConfigTool.setDef()) { args, _ ->
            MemoryConfigTool.set(args, settings)
        }
        toolRegistry.registerWithContext(UnpinMemoryTool.toolDef()) { args, executionContext ->
            longTermMemoryWriteBlockReason(executionContext, "modify")
                ?: runBlocking { unpinMemoryViaUseCases(memoryUseCases, executionContext, args) }
        }

        // Phase 3B：经验工具
        toolRegistry.registerOutcomeWithContext(RecallExperienceTool.toolDef()) { args, executionContext ->
            ToolOutcome.ok(RecallExperienceTool.execute(args, experienceRepository, executionContext))
        }
        toolRegistry.registerWithContext(RecordExperienceTool.toolDef()) { args, executionContext ->
            RecordExperienceTool.execute(args, experienceRepository, executionContext)
        }

        // Phase 1 v6：长期记忆搜索
        toolRegistry.registerWithContext(SearchMemoryTool.toolDef()) { args, executionContext ->
            SearchMemoryTool.executeWithUseCases(args, memoryUseCases, executionContext, compiledSummarySearch)
        }

        // v2.x: 记忆库显式写入/删除 — 助手自管记忆能力(作用域/空间走执行上下文,不可伪造)
        toolRegistry.registerWithContext(SaveMemoryTool.toolDef()) { args, executionContext ->
            longTermMemoryWriteBlockReason(executionContext, "save")
                ?: runBlocking { saveMemoryViaUseCases(memoryUseCases, executionContext, args) }
        }
        toolRegistry.registerWithContext(DeleteMemoryTool.toolDef()) { args, executionContext ->
            longTermMemoryWriteBlockReason(executionContext, "delete")
                ?: runBlocking { deleteMemoryViaUseCases(memoryUseCases, executionContext, args) }
        }

        // v2.x 阶段3:工具库按需检索(命中即装载,后续轮次可见;装载 ≠ 放行)
        toolRegistry.registerWithContext(FindToolsTool.toolDef()) { args, executionContext ->
            FindToolsTool.execute(args, toolRegistry, executionContext)
        }

        // v2.x 终端一期:应用沙盒终端命令(工作目录 = 应用工作区)
        val workspaceBindings = io.zer0.muse.workspace.WorkspaceSessionBindingStore(context)
        toolRegistry.registerOutcomeWithContext(TerminalExecTool.toolDef()) { args, executionContext ->
            val sessionId = executionContext?.sessionId?.takeIf(String::isNotBlank)
                ?: return@registerOutcomeWithContext ToolOutcome.error("终端命令需要会话。")
            TerminalExecTool.execute(
                args,
                io.zer0.muse.workspace.WorkspaceLocation.resolve(context).apply { mkdirs() },
                java.io.File(context.filesDir, TOOL_OUTPUTS_DIR),
            ) { launch, collect -> workspaceBindings.withUnrestrictedProcess(sessionId, launch, collect) }
        }
        // 手机上下文：统一信封（来源/覆盖范围/权限状态），区分"未授权"与"确实没有"
        toolRegistry.register(PhoneContextTool.toolDef()) { args -> PhoneContextTool.execute(args, context) }
        // 后台终端 job：提交 → 轮询 → 终止（长任务用，terminal_exec 仍负责同步短命令）
        TerminalJobTools.register(
            toolRegistry,
            io.zer0.muse.workspace.WorkspaceLocation.resolve(context).apply { mkdirs() },
            workspaceBindings,
        )
        // v2.2.1 Termux 通道:完整 Linux 环境命令执行(需用户安装 Termux 并授权;未就绪时返回配置引导)
        toolRegistry.registerOutcomeWithContext(TermuxExecTool.toolDef()) { args, executionContext ->
            io.zer0.muse.workspace.WorkspaceScriptScope.execute(context, executionContext?.sessionId) {
                ToolOutcome.ok(TermuxExecTool.execute(args, context))
            } ?: ToolOutcome.error(
                io.zer0.muse.workspace.WorkspaceScriptScope.EXTERNAL_OUTPUT_REFUSED,
                mapOf("errorType" to "workspace_directory_scope"),
            )
        }

        // 普通聊天里的“许愿”：把当前助手绑定到主动消息调度器。
        toolRegistry.registerWithContext(ProactiveWishTool.toolDef()) { args, executionContext ->
            ProactiveWishTool.execute(args, settings, executionContext, proactiveThoughtStore)
        }

        // v2.6.9: 牵挂记账 —— 主动消息新机制的主要燃料。
        // 日常对话里顺手记下「隔几天再问会显得有人味」的事，
        // 没有它账本就是空的，主动消息退回成定时问候。
        // 单独抽成函数是因为 registerAll 已经贴着圈复杂度上限，
        // 再往里塞一个分支就会爆。
        registerNoteThought()

        // Phase 4A：待办
        // v2.6.7: 走持久化入口 —— 此前只写进程内存，切会话即丢。
        // v2.6.7 fix (AUDIT F5): 会话 id 改由宿主上下文注入 ——
        // 旧实现要模型自己传 session_id，而模型无从得知当前会话 UUID。
        toolRegistry.registerWithContext(TodoTool.toolDef()) { args, executionContext ->
            val sessionId = executionContext.sessionId?.trim().orEmpty()
            if (sessionId.isEmpty()) {
                "Error: current session is unavailable."
            } else {
                TodoTool.executePersistedForSession(sessionId, args)
            }
        }

        // v2.6.7：读用户设备上的文件（SAF，需用户点选）
        toolRegistry.register(ReadUserFileTool.toolDef()) { args ->
            ReadUserFileTool.execute(args)
        }

        // v2.6.7：用户偏好学习 —— 用户说「以后别…」时存成硬约束
        toolRegistry.register(UserPreferenceTool.toolDef()) { args ->
            val store =
                org.koin.core.context.GlobalContext.get()
                    .get<io.zer0.muse.data.PreferenceStore>()
            UserPreferenceTool.execute(args, store)
        }

        // Phase 4B：展示卡片（v2.0: 支持绑定结构化数据）
        //
        // v2.6.13: 改用 context 版注册 —— 卡片的身份是承载它的消息 id，
        // 模型在生成过程中拿不到它，必须由宿主注入（[io.zer0.muse.tools.ToolExecutionContext.messageId]）。
        // 回执里带上这个 id，模型下一轮想更新同一张卡就有据可依。
        val renderedCardIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        toolRegistry.registerWithContext(ShowCardTool.toolDef()) { args, ctx ->
            val result = ShowCardTool.execute(args, ctx.messageId)
            val cardId = ctx.messageId?.trim().orEmpty()
            if (!result.startsWith("Error:") && cardId.isNotEmpty()) {
                renderedCardIds.add(cardId)
                val template = CardTemplate.fromName(args["template"]?.trim())
                val initialData = if (template != null) {
                    StructuredCard.supportedData(template, args["data"], args["title"])?.boundData(template)
                } else {
                    args["data"]
                }
                if (!initialData.isNullOrBlank()) {
                    cardDataStore?.put(cardId, initialData)
                }
            }
            result
        }
        // v2.x: bounded chart/table output rendered directly in the tool result card.
        toolRegistry.register(RenderDataTool.toolDef()) { args ->
            RenderDataTool.execute(args)
        }

        // v2.0: 卡片数据绑定 — 更新已展示卡片的数据
        //
        // v2.6.13: 键改为**消息 id**。
        //
        // 旧参数说明写的是“show_card 返回的 card_id（形如 c_xxx）”，但渲染层注入给卡片的
        // window.muse.cardId 是消息 id —— 两个不同的 id 域。按旧说明传 c_xxx 时，写入落在
        // 一个渲染侧永远不会去查的 key 上，于是“数据更新了但卡片没变”，也从不报错。
        // 现在统一到消息 id：卡片自己读 window.muse.cardId 拿到的就是它，
        // 模型只需要知道“哪条消息上的卡片”，而不是一个它无法从 show_card 拿到的一次性 id。
        toolRegistry.registerWithContext(
            ToolRegistry.ToolDef(
                name = "update_card_data",
                description = "更新已展示卡片所绑定的结构化数据。" +
                    "卡片会通过 window.muse.getData() 与 window.muse.data.onChange 重新读取。" +
                    "省略 card_id 时默认更新当前这条消息上的卡片。模板卡须保持数据结构，清单同一项须保留原 id。",
                parameters = mapOf(
                    "card_id" to "Optional. The message id carrying the card. Omit it to update the card on the current message.",
                    "data" to "Required. JSON text with the new data.",
                ),
                required = setOf("data"),
                category = "built-in",
                riskLevel = ToolRiskLevel.NORMAL,
            ),
        ) { args, ctx ->
            val requested = args["card_id"]?.trim().orEmpty()
            val data = args["data"].orEmpty()
            // 省略 card_id 时指向本轮这条助手消息：模型刚 show_card 完想换数据，
            // 它手上唯一确定的就是「当前这条消息」，而不是一个它从未见过的 id。
            val cardId = ShowCardTool.resolveCardTarget(requested, ctx.messageId)
            when {
                data.isBlank() -> "Error: data is required."
                cardId.isBlank() -> "Error: card_id is required when the current message id is unavailable."
                cardDataStore == null -> "Error: card data store unavailable."
                else -> {
                    // 写入前先看一眼这个 id 以前绑过数据没有：
                    // 写到一个没人读的键上不会报错，表现只是「卡片不动」，极难排查。
                    val previousData = cardDataStore.get(cardId)
                    val previouslyBound = previousData != null || renderedCardIds.contains(cardId)
                    val binding = StructuredCard.fromBinding(previousData)
                    val nextData = if (binding == null) {
                        data
                    } else {
                        val (template, title) = binding
                        StructuredCard.supportedData(template, data, title)?.boundData(template)
                            ?: return@registerWithContext "Error: invalid ${template.toolName} update. The existing card was kept."
                    }
                    cardDataStore.put(cardId, nextData)
                    if (previouslyBound || cardId == ctx.messageId) {
                        "Card '$cardId' data updated (${data.length} chars)."
                    } else {
                        "Wrote ${data.length} chars to '$cardId', but nothing was ever bound to that id. " +
                            "If the card does not change, the id is wrong — omit card_id to target the current message."
                    }
                }
            }
        }

        // Phase 4C：通知
        toolRegistry.register(NotifyTool.toolDef()) { args ->
            NotifyTool.execute(args, notificationManager)
        }

        // Phase 4D：当前状态
        toolRegistry.register(CurrentStatusTool.toolDef()) { args ->
            CurrentStatusTool.execute(args, context)
        }

        // token 用量自查：让模型答得出「我花了多少」「上下文还剩多少」。
        registerTokenUsage()

        // v1.202: 子 agent 任务工具(launch / reply / close 三件套 + status / cancel / list)
        // 之前漏注册导致 subagent_task 工具永远不可用,此处补齐
        toolRegistry.register(SubagentTool.toolDef()) { args ->
            SubagentTool.execute(
                args = args,
                skillExecutor = skillExecutor,
                subagentThreadStore = subagentThreadStore,
                deferredResultStore = deferredResultStore,
                appScope = appScope,
            )
        }

        // v1.0.52 P2-1: 同步阻塞式独立子 agent(完整工具循环 + maxToolCalls 限制 + XML 协议)
        // 与 subagent_task(非阻塞异步)互补:适合短调研任务,主 agent 等待并收到结构化 XML
        toolRegistry.register(SubagentRunSkill.toolDef()) { args ->
            SubagentRunSkill.execute(args, subagentRunner)
        }

        // v1.0.53 Phase 1: subagent_close — 主动关闭子 agent 线程
        // 主 agent 用此工具释放不再需要的线程;子 agent 内部禁止调用(SubagentRunner RECURSIVE_FORBIDDEN_TOOLS)
        toolRegistry.register(SubagentCloseTool.toolDef()) { args ->
            SubagentCloseTool.execute(args, subagentThreadStore)
        }
    }
}

private fun io.zer0.muse.tools.ToolExecutionContext.scopeKey(): MemoryScopeKey = MemoryScopeKey(
    assistantId = assistantId?.takeIf { it.isNotBlank() } ?: "default",
    scope = scope,
    spaceId = spaceId,
)

/**
 * 长期记忆写入的统一守卫：子代理等不可信上下文只许读，不许改用户的记忆。
 *
 * 守卫放在这里而不是每个分支各写一句，是为了让 pin/unpin/save/delete 四条入口
 * 不可能出现「某条忘了挡」的情况。
 */
internal fun longTermMemoryWriteBlockReason(context: ToolExecutionContext, action: String = "write"): String? =
    if (context.isSubagentContext) "subagent context cannot $action long-term memory" else null

/** save_memory 的唯一实现路径：解析参数 → MemoryUseCases → 面向模型的文案。 */
internal suspend fun saveMemoryViaUseCases(useCases: MemoryUseCases, context: ToolExecutionContext, args: Map<String, String>): String {
    val content = args["content"]?.trim().orEmpty()
    if (content.isEmpty()) return "Error: content parameter is required."
    val tags = args["tags"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    val importance = (args["importance"]?.trim()?.toIntOrNull() ?: 0).coerceIn(0, 2)
    val category = args["category"]?.trim()?.takeIf { it.isNotEmpty() } ?: "general"
    return when (
        val result = useCases.save(
            SaveMemoryRequest(
                scope = context.scopeKey(),
                fact = FactStore.Fact(
                    fact = content,
                    tags = tags,
                    importance = importance,
                    category = category,
                    source = "user_explicit",
                    confidence = 1.0f,
                ),
            ),
        )
    ) {
        is SaveMemoryResult.Saved -> "Saved to long-term memory (id: ${result.id})."
        is SaveMemoryResult.Rejected -> "Error: ${result.reason}"
    }
}

/** pin_memory 的唯一实现路径。 */
internal suspend fun pinMemoryViaUseCases(useCases: MemoryUseCases, context: ToolExecutionContext, args: Map<String, String>): String {
    val content = args["content"]?.trim().orEmpty()
    if (content.isBlank()) return "Error: content parameter is required."
    return when (val result = useCases.pin(PinMemoryRequest(context.scopeKey(), content))) {
        is PinMemoryResult.Pinned -> "Pinned successfully (id: ${result.id.take(8)}...)."
        is PinMemoryResult.Rejected -> "Error: ${result.reason}"
    }
}

/** unpin_memory 的唯一实现路径。 */
internal suspend fun unpinMemoryViaUseCases(useCases: MemoryUseCases, context: ToolExecutionContext, args: Map<String, String>): String =
    when (
        useCases.unpin(
            UnpinMemoryRequest(
                scope = context.scopeKey(),
                id = args["id"]?.trim(),
                keyword = args["keyword"]?.trim(),
            ),
        )
    ) {
        UnpinMemoryResult.Removed -> "Unpinned successfully."
        UnpinMemoryResult.Missing -> "No matching pinned memory found."
    }

/**
 * delete_memory 的唯一实现路径。
 *
 * 只给 `match` 时先按同一作用域检索再删；检索带 includeSuppressed=true，
 * 否则「已退出自动召回」的记忆用户明确要求忘掉时反而删不掉。跨空间由 use case 拒绝。
 */
internal suspend fun deleteMemoryViaUseCases(useCases: MemoryUseCases, context: ToolExecutionContext, args: Map<String, String>): String {
    val scope = context.scopeKey()
    val idArg = args["id"]?.trim()?.toLongOrNull()
    val targetId = if (idArg != null && idArg > 0) {
        idArg
    } else {
        val match = args["match"]?.trim().orEmpty()
        if (match.isBlank()) {
            null
        } else {
            when (
                val found = useCases.search(MemorySearchRequest(scope = scope, query = match, limit = 5, includeSuppressed = true))
            ) {
                is MemorySearchResult.Found -> found.facts.firstOrNull()?.id
                MemorySearchResult.Empty -> null
            }
        }
    }
    if (targetId == null) return "No matching memory found to delete."
    return when (val result = useCases.delete(DeleteMemoryRequest(scope, targetId))) {
        is DeleteMemoryResult.Deleted -> "Deleted from long-term memory (id: ${result.id})."
        DeleteMemoryResult.Missing -> "No matching memory found to delete."
        is DeleteMemoryResult.Rejected -> "Error: ${result.reason}"
    }
}
