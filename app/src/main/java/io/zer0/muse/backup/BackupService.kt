@file:Suppress("TooGenericExceptionCaught", "ThrowsCount")

package io.zer0.muse.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import io.zer0.memory.fact.FactDb
import io.zer0.memory.fact.FACT_DB_VERSION
import io.zer0.memory.fact.FactEntity
import io.zer0.memory.summary.CompiledSectionEntity
import io.zer0.memory.summary.ScopedCompiledSectionEntity
import io.zer0.memory.summary.DailyStateEntity
import io.zer0.memory.summary.MemoryDb
import io.zer0.memory.summary.MEMORY_DB_VERSION
import io.zer0.memory.summary.SessionSummaryEntity
import io.zer0.memory.summary.ContextCheckpointEntity
import io.zer0.muse.R
import io.zer0.muse.data.SecureKeyStore
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.SettingsSnapshotPolicy
import io.zer0.muse.data.computenode.RemoteComputeNodeEntity
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.stats.AutoBackupHelper
import io.zer0.muse.data.stats.AutoBackupLogDao
import io.zer0.muse.data.stats.AutoBackupLogEntity
import io.zer0.muse.data.session.SessionEntity
import io.zer0.muse.data.session.MessageEntity
import io.zer0.muse.data.session.MessageImageStore
import io.zer0.muse.data.assistant.AssistantEntity
import io.zer0.muse.data.lorebook.LorebookEntity
import io.zer0.muse.data.skill.SkillEntity
import io.zer0.muse.data.artifact.ArtifactEntity
import io.zer0.muse.data.quickmsg.QuickMessageEntity
import io.zer0.muse.data.promptinjection.PromptInjectionEntity
import io.zer0.muse.data.session.FolderEntity
import io.zer0.muse.data.groupchat.GroupChatEntity
import io.zer0.muse.data.groupchat.GroupChatMessageEntity
import io.zer0.muse.data.schedule.ScheduledTaskEntity
import io.zer0.muse.data.schedule.ScheduledTaskExecutionEntity
import io.zer0.muse.data.knowledge.KnowledgeDocEntity
import io.zer0.muse.data.knowledge.KnowledgeChunkEntity
import io.zer0.muse.data.experience.ExperienceEntity
import io.zer0.muse.data.milestone.MilestoneEntity
import io.zer0.muse.data.agentdm.AgentMessageEntity
// P0-10: 此前缺失的会话域实体(备份补齐)
import io.zer0.muse.data.session.ConversationEventEntity
import io.zer0.muse.data.session.ConversationTurnEntity
import io.zer0.muse.data.session.MessagePartEntity
import io.zer0.muse.data.session.MessageOutboxEntity
// P0-10: 其余缺失的用户数据实体(翻译历史/知识库/子线程/工具轮/分支头/群聊记忆)
import io.zer0.muse.data.knowledge.KnowledgeBaseEntity
import io.zer0.muse.data.session.ToolRoundEntity
import io.zer0.muse.data.session.SessionBranchHeadEntity
import io.zer0.muse.data.groupchat.GroupChatMemoryEntity
import io.zer0.muse.data.subagent.SubagentThreadEntity
import io.zer0.muse.ui.translate.TranslateHistoryEntity
import io.zer0.common.Hashing
import io.zer0.common.Logger
import io.zer0.common.resultOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Phase 5-I: 备份导出/导入服务。
 *
 * Phase 7 扩展:纳入 memory.db + facts.db 全量数据(4 张表)。
 * Phase 8.9 扩展:增加 S3 / WebDAV 云端上传/下载。
 * Phase 12 扩展:全表备份(MuseDb 全部用户数据表 + DataStore 设置快照)。
 *
 * 设计:
 *  - 用 SAF (Storage Access Framework) 让用户选择导出/导入位置
 *  - JSON 格式序列化所有会话 + 消息 + memory 数据 + 扩展表
 *  - 版本号字段 [Backup.version] 便于后续迁移
 *  - 三个独立 Room DB(MuseDb/MemoryDb/FactDb)分别开事务
 *  - 云备份:本地序列化 → 字节 → CloudBackupService.uploadBackupWithLatest
 *  - 云恢复:CloudBackupService.downloadLatestBackup → 字节 → 反序列化导入
 *
 * 限制:
 *  - 大数据量(10000+ 消息)JSON 一次性序列化可能 OOM,留后续分片
 *  - 不含图片二进制(只存 URL,URL 可能失效)
 */
internal suspend fun <T> withBackupImportWriteGate(block: suspend () -> T): T {
    require(io.zer0.common.ProcessWriteGate.begin()) { "已有备份导入或恢复正在进行,请勿重复操作" }
    io.zer0.memory.runtime.DefaultMemoryWriteGate.shared.open()
    return try {
        block()
    } finally {
        io.zer0.memory.runtime.DefaultMemoryWriteGate.shared.close()
        io.zer0.common.ProcessWriteGate.end()
    }
}

@Suppress(
    "LongParameterList",
    "TooGenericExceptionCaught",
    "ThrowsCount",
) // 依赖注入构造与跨存储恢复需要保留显式边界，避免大范围行为变更。
class BackupService(
    private val db: MuseDb,
    private val memoryDb: MemoryDb,
    private val factDb: FactDb,
    private val cloudBackupService: CloudBackupService,
    private val settings: SettingsRepository,
    /** F-04: 备份记录持久化(诊断页可见 + 读回校验失败分类记录)。 */
    private val autoBackupLogDao: AutoBackupLogDao,
    /** v1.0.74: 导入后重建 FTS 索引(直插消息绕过 FTS 同步)。 */
    private val sessionRepository: io.zer0.muse.data.session.SessionRepository,
    /** 跨数据库恢复阶段账本；不保存备份正文或敏感设置值。 */
    private val restoreJournal: RestoreJournal,
    /** 跨进程保留目标备份与导入前恢复点。 */
    private val restoreStagingStore: RestoreStagingStore,
    /** F-27: 应用上下文 — 定位数据库文件路径与临时解压目录。 */
    private val context: Context,
    /** F-27: 事实存储 — 自动备份恢复后重建 facts FTS 索引。 */
    private val factStore: io.zer0.memory.fact.FactStore,
    /** P0-10: 分库提供者 — 子助手事实库(facts_<id>.db)的枚举/写入。 */
    private val factDbProvider: io.zer0.memory.fact.FactDbProvider,
    /** 恢复成功后清理旧消息不再引用的图片 sidecar。 */
    private val messageImageStore: MessageImageStore,
    /** 恢复后使 RagService 的派生 HNSW 状态失效；null 兼容测试/旧装配。 */
    private val ragIndexInvalidator: (suspend () -> Unit)? = null,
    /**
     * B-23: 单 JSON 备份体量上限(字节)。
     *
     * 该上限仅作用于"确实需要全量解析"的路径(单 JSON 备份必须整份 decode 到内存,
     * 否则恶意/损坏备份会把进程 OOM)。保持向后兼容,默认仍为 64MB;
     * 若业务确实存在超过该体量的合法单 JSON 备份,允许通过构造参数调大。
     * NDJSON 路径走流式逐行解析,不消耗该上限(天然防 OOM)。
     */
    private val singleJsonMaxBytes: Long = MAX_SINGLE_JSON_BACKUP_BYTES,
    private val afterRestore: suspend () -> Unit = {},
) {
    /**
     * 最近一次导入的可读摘要，供 UI 在完成后如实展示。
     *
     * 放在服务上而不是返回值里：`import` 的返回类型 `Pair<Int, Int>` 被界面、
     * 云端恢复、测试多处依赖，改成新类型会牵连一大片无关代码；
     * 而"这次导入了什么"本质上是给用户看的结果快照，读一次就该被丢弃。
     */
    @Volatile
    var lastImportSummary: BackupImportSummary? = null
        private set
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    private suspend fun invalidateRagAfterRestore() {
        resultOf { ragIndexInvalidator?.invoke() }
            .onError { msg, _ -> Logger.w("BackupService", "恢复后 HNSW 索引失效处理失败: $msg") }
    }

    private suspend fun runAfterRestoreRecovery() {
        try {
            afterRestore()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Logger.w("BackupService", "恢复后调度对账失败: ${error.message}", error)
        }
    }

    /**
     * 备份数据结构。
     *
     * version=1: 仅 sessions + messages(Phase 5-I)
     * version=2: 含 memory 数据(Phase 7)— 新字段带默认值,兼容旧备份导入
     * version=3: 全表备份(Phase 12)— 新增所有 MuseDb 用户数据表 + DataStore 设置快照
     */
    @Serializable
    data class Backup(
        val version: Int = 5,
        val exportedAt: Long,
        // ── 原有字段(v1/v2) ──
        val sessions: List<SessionEntity>,
        val messages: List<MessageEntity>,
        val sessionSummaries: List<SessionSummaryEntity> = emptyList(),
        val contextCheckpoints: List<ContextCheckpointEntity> = emptyList(),
        val dailyStates: List<DailyStateEntity> = emptyList(),
        val compiledSections: List<CompiledSectionEntity> = emptyList(),
        val scopedCompiledSections: List<ScopedCompiledSectionEntity> = emptyList(),
        val facts: List<FactEntity> = emptyList(),
        // ── v3 新增: MuseDb 扩展表 ──
        val assistants: List<AssistantEntity> = emptyList(),
        val lorebooks: List<LorebookEntity> = emptyList(),
        val skills: List<SkillEntity> = emptyList(),
        val artifacts: List<ArtifactEntity> = emptyList(),
        val quickMessages: List<QuickMessageEntity> = emptyList(),
        val promptInjections: List<PromptInjectionEntity> = emptyList(),
        val folders: List<FolderEntity> = emptyList(),
        val groupChats: List<GroupChatEntity> = emptyList(),
        val groupChatMessages: List<GroupChatMessageEntity> = emptyList(),
        val scheduledTasks: List<ScheduledTaskEntity> = emptyList(),
        val scheduledTaskExecutions: List<ScheduledTaskExecutionEntity> = emptyList(),
        val knowledgeDocs: List<KnowledgeDocEntity> = emptyList(),
        val knowledgeChunks: List<KnowledgeChunkEntity> = emptyList(),
        val experiences: List<ExperienceEntity> = emptyList(),
        val milestones: List<MilestoneEntity> = emptyList(),
        val agentMessages: List<AgentMessageEntity> = emptyList(),
        // ── P0-10: 此前缺失的实体(换机恢复丢数据)──
        val quickNotes: List<io.zer0.muse.data.quicknote.QuickNoteEntity> = emptyList(),
        val worldBookEntries: List<io.zer0.muse.worldbook.WorldBookEntryEntity> = emptyList(),
        val conversationEvents: List<ConversationEventEntity> = emptyList(),
        val conversationTurns: List<ConversationTurnEntity> = emptyList(),
        val conversationCommandReceipts: List<io.zer0.muse.data.conversation.ConversationCommandReceiptEntity> = emptyList(),
        val conversationSelections: List<io.zer0.muse.data.conversation.ConversationSelectionEntity> = emptyList(),
        val conversationDisplaySlots: List<io.zer0.muse.data.conversation.ConversationDisplaySlotEntity> = emptyList(),
        val messageParts: List<MessagePartEntity> = emptyList(),
        val messageOutboxes: List<MessageOutboxEntity> = emptyList(),
        // P0-10: 子助手分库事实(facts_<id>.db)— assistantId → facts
        val scopedFacts: Map<String, List<FactEntity>> = emptyMap(),
        // P0-10: 其余此前缺失的用户数据实体(换机恢复丢数据)
        val translateHistories: List<TranslateHistoryEntity> = emptyList(),
        val knowledgeBases: List<KnowledgeBaseEntity> = emptyList(),
        // v2.4.6: 知识库文件夹(含空文件夹) — 用户数据,随备份迁移
        val knowledgeFolders: List<io.zer0.muse.data.knowledge.KnowledgeFolderEntity> = emptyList(),
        val subagentThreads: List<SubagentThreadEntity> = emptyList(),
        val toolRounds: List<ToolRoundEntity> = emptyList(),
        val sessionBranchHeads: List<SessionBranchHeadEntity> = emptyList(),
        /** v2.6.7（P1-1）: 角色关系状态 — 用户资产，换机必须保留。 */
        val assistantRelationships: List<io.zer0.muse.data.relationship.AssistantRelationshipEntity> = emptyList(),
        /** v2.6.7: 会话待办 — 用户资产（"我记下了"不能换机就丢）。 */
        val sessionTodos: List<io.zer0.muse.data.todo.SessionTodoEntity> = emptyList(),
        /**
         * v2.6.9: 牵挂账本 —— 助手记着「以后要问他的事」。
         *
         * 这是主动消息的燃料，也是这个助手与这个用户之间关系的具体内容。
         * 不备份等于换机后它把你说过的事全忘光，而那正是它显得像人的部分。
         */
        val pendingThoughts: List<io.zer0.muse.data.proactive.PendingThoughtEntity> = emptyList(),
        /** v2.6.9: 结果账 —— 点开/回复/划掉的历史，亲密度是从这里学出来的。 */
        val proactiveOutcomes: List<io.zer0.muse.data.proactive.ProactiveOutcomeEntity> = emptyList(),
        /** v2.6.9: 关系亲密度与主动等级。 */
        val proactiveRelations: List<io.zer0.muse.data.proactive.ProactiveRelationEntity> = emptyList(),
        /** backlog 的待派发账本；恢复时废弃旧 claim lease。 */
        val proactiveBacklogDispatches: List<io.zer0.muse.data.proactive.ProactiveBacklogDispatchEntity> = emptyList(),
        /** backlog 的全局最早派发时间。 */
        val proactiveBacklogSchedule: List<io.zer0.muse.data.proactive.ProactiveBacklogScheduleEntity> = emptyList(),
        /** v2.6.21: 单个会话的主动消息静音偏好。 */
        val sessionProactivePreferences: List<io.zer0.muse.proactive.SessionProactivePreferenceEntity> = emptyList(),
        /** AgentBot: 任务、运行、审批、事件与发布状态，恢复后由启动对账处理旧 lease。 */
        val botBindings: List<io.zer0.muse.data.agentbot.BotBindingEntity> = emptyList(),
        val botTasks: List<io.zer0.muse.data.agentbot.BotTaskEntity> = emptyList(),
        val botTaskRuns: List<io.zer0.muse.data.agentbot.TaskRunEntity> = emptyList(),
        val botTaskSteps: List<io.zer0.muse.data.agentbot.TaskStepEntity> = emptyList(),
        val botEvents: List<io.zer0.muse.data.agentbot.BotEventEntity> = emptyList(),
        val botApprovals: List<io.zer0.muse.data.agentbot.ApprovalRequestEntity> = emptyList(),
        val botPublications: List<io.zer0.muse.data.agentbot.PublicationOutboxEntity> = emptyList(),
        val botAnnotations: List<io.zer0.muse.data.agentbot.BotAnnotationEntity> = emptyList(),
        val botMessageCards: List<io.zer0.muse.data.agentbot.BotMessageCardEntity> = emptyList(),
        val botRoutines: List<io.zer0.muse.data.agentbot.BotRoutineEntity> = emptyList(),
        val routineWorkflows: List<io.zer0.muse.data.agentbot.RoutineWorkflowRun> = emptyList(),
        /** v2.7.x: 帮你跟进（Watcher）—— 换机后仍要盯住同一件事。 */
        val agentWatchers: List<io.zer0.muse.data.agentbot.AgentWatcherEntity> = emptyList(),
        /** v2.7.x: 长期目标（Goal）—— 里程碑与进度是用户资产。 */
        val agentGoals: List<io.zer0.muse.data.agentbot.AgentGoalEntity> = emptyList(),
        /** Linux 轻量云电脑节点；includeSecrets=false 时两个凭据列为空。 */
        val remoteComputeNodes: List<RemoteComputeNodeEntity> = emptyList(),
        /**
         * v2.7.x(E2): 术语表 —— 用户确认过的黑话与新词。

         * 词本身可以从历史消息里重抽，"这条我确认过"不能。不接备份等于
         * 换机后助手把用户的既定说法全忘掉，而那正是术语这个功能的全部价值。
         */
        val sessionTerms: List<io.zer0.muse.data.terms.SessionTermEntity> = emptyList(),
        val groupChatMemories: List<GroupChatMemoryEntity> = emptyList(),
        /**
         * v2.6.8: 卡片实体（`card_entities`）。
         *
         * 卡片停靠后即离开消息流，消息里只剩一条占位条；不备份这一表，换机后
         * 所有停靠卡与悬浮卡永久丢失，且无法从消息重建（消息只存了一个 cardId 引用）。
         * 线格式用 [CardEntityRecord]，与 Room 实体解耦，理由见该类的说明。
         */
        val cardEntities: List<CardEntityRecord> = emptyList(),
        /**
         * Media Studio 生成记录与资产行，换机不丢收藏与提示词。
         *
         * 只带行不带文件本体：图片/视频文件走 [BackupBinaryFiles] 的 `media_studio/` 前缀，
         * 受单文件与目录容量上限约束。文件被裁掉时 [io.zer0.muse.data.media.MediaGenAssetEntity.remoteUrl]
         * 仍是原始远程地址，行还在就能重新取回。
         */
        val mediaGenTasks: List<io.zer0.muse.data.media.MediaGenTaskEntity> = emptyList(),
        val mediaGenAssets: List<io.zer0.muse.data.media.MediaGenAssetEntity> = emptyList(),
        // ── v3 新增: DataStore 设置快照 ──
        val settingsSnapshot: Map<String, String> = emptyMap(),
        // ── v4 新增: 文件型存储快照(文件名 → 内容)──
        // 覆盖渠道/连接器/批注/收件箱/插件注册表与配置;凭据字段本身已是密文。
        val fileStores: Map<String, String> = emptyMap(),
        // ── v4.1 新增: 目录型文件快照(相对 filesDir 的路径 → Base64 内容)──
        // 覆盖 note_attachments/(笔记附件)与 avatar/(头像私有副本);
        // 这两类此前完全不进备份,恢复后引用全失效。见 [BackupBinaryFiles]。
        // 旧备份无此字段时反序列化为空 map,恢复照常;新备份被旧版本读取时该字段被忽略。
        val binaryFiles: Map<String, String> = emptyMap(),
        /**
         * R9: 知识库 V2 便携备份（完整 revision/目录/绑定/legacy chunks）。
         * 旧备份无此字段时为 null，恢复照常；新备份被旧版本读取时该字段被忽略。
         */
        val knowledgeV2Portable: io.zer0.muse.knowledge.backup.KnowledgePortableBackup? = null,
    )

    /** 空备份保护需要覆盖所有导出表,不能只检查 sessions/messages。 */
    private fun Backup.hasAnyData(): Boolean = sessions.isNotEmpty() || messages.isNotEmpty() || sessionSummaries.isNotEmpty() ||
        contextCheckpoints.isNotEmpty() ||
        dailyStates.isNotEmpty() || compiledSections.isNotEmpty() || scopedCompiledSections.isNotEmpty() ||
        facts.isNotEmpty() || assistants.isNotEmpty() || lorebooks.isNotEmpty() || skills.isNotEmpty() ||
        artifacts.isNotEmpty() || quickMessages.isNotEmpty() || promptInjections.isNotEmpty() ||
        folders.isNotEmpty() || groupChats.isNotEmpty() || groupChatMessages.isNotEmpty() ||
        scheduledTasks.isNotEmpty() || scheduledTaskExecutions.isNotEmpty() || knowledgeDocs.isNotEmpty() ||
        knowledgeChunks.isNotEmpty() || experiences.isNotEmpty() || milestones.isNotEmpty() ||
        agentMessages.isNotEmpty() || quickNotes.isNotEmpty() || worldBookEntries.isNotEmpty() ||
        conversationEvents.isNotEmpty() || conversationTurns.isNotEmpty() ||
        conversationCommandReceipts.isNotEmpty() || conversationSelections.isNotEmpty() ||
        conversationDisplaySlots.isNotEmpty() || messageParts.isNotEmpty() ||
        messageOutboxes.isNotEmpty() || scopedFacts.isNotEmpty() ||
        translateHistories.isNotEmpty() || knowledgeBases.isNotEmpty() || knowledgeFolders.isNotEmpty() ||
        subagentThreads.isNotEmpty() ||
        toolRounds.isNotEmpty() || sessionBranchHeads.isNotEmpty() || assistantRelationships.isNotEmpty() ||
        sessionTodos.isNotEmpty() ||
        pendingThoughts.isNotEmpty() || proactiveOutcomes.isNotEmpty() || proactiveRelations.isNotEmpty() ||
        proactiveBacklogDispatches.isNotEmpty() || proactiveBacklogSchedule.isNotEmpty() ||
        sessionProactivePreferences.isNotEmpty() || sessionTerms.isNotEmpty() ||
        botBindings.isNotEmpty() || botTasks.isNotEmpty() || botTaskRuns.isNotEmpty() ||
        botTaskSteps.isNotEmpty() || botEvents.isNotEmpty() || botApprovals.isNotEmpty() ||
        botPublications.isNotEmpty() || botAnnotations.isNotEmpty() ||
        botMessageCards.isNotEmpty() || botRoutines.isNotEmpty() ||
        agentWatchers.isNotEmpty() || agentGoals.isNotEmpty() ||
        remoteComputeNodes.isNotEmpty() ||
        groupChatMemories.isNotEmpty() ||
        cardEntities.isNotEmpty() ||
        mediaGenTasks.isNotEmpty() || mediaGenAssets.isNotEmpty() ||
        settingsSnapshot.isNotEmpty() || fileStores.isNotEmpty() || binaryFiles.isNotEmpty() ||
        knowledgeV2Portable?.docs?.isNotEmpty() == true

    /**
     * 导出全部会话 + 消息 + memory 数据到指定 URI。
     * @return 导出的会话数 + 消息数(用于 UI 提示)
     */
    suspend fun export(context: Context, uri: Uri, includeSecrets: Boolean = false): Pair<Int, Int> {
        // P0-1: 密码失效(Keystore 丢失)时拒绝降级为明文导出,提示重新设置而非静默明文写盘
        requireBackupPasswordAvailable(context)
        val backup = buildBackup(includeSecrets)
        val text = json.encodeToString(Backup.serializer(), backup)
        // F-28: 本地导出在配置了备份密码时使用与云备份相同的加密格式(MENC),兑现
        // "备份文件加密,只有你的密码能解开"的产品承诺;未配置密码时保持明文兼容旧流程。
        val password = settings.cloudBackupConfigFlow.first().backupPassword
        withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri)?.use { os: OutputStream ->
                if (password.isNotEmpty()) {
                    val encrypted = BackupCrypto.encrypt(text.toByteArray(Charsets.UTF_8), password)
                    os.write(encrypted)
                } else {
                    OutputStreamWriter(os, Charsets.UTF_8).use { writer ->
                        writer.write(text)
                    }
                }
            } ?: error(context.getString(R.string.backup_cannot_write, uri))
        }
        return backup.sessions.size to backup.messages.size
    }

    /**
     * 从指定 URI 导入备份。
     *
     * [mode] 决定语义：
     * - [BackupImportMode.OVERWRITE]：清空三库全部表 → 写入备份（既有行为，逐字节不变）。
     * - [BackupImportMode.MERGE]：只把对话记录换新 id 后并入本机，不动助手/设置/记忆（详见 [BackupMergeImporter]）。
     * @param backupPassword B-8: 导入加密备份时的用户输入密码;为空时回退到云端备份配置中的密码。
     * @return 导入的会话数 + 消息数
     */
    suspend fun import(
        context: Context,
        uri: Uri,
        backupPassword: String? = null,
        mode: BackupImportMode = BackupImportMode.OVERWRITE,
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val imported = withBackupImportWriteGate {
            val rawInput = context.contentResolver.openInputStream(uri)
                ?: error(context.getString(R.string.backup_cannot_read, uri))
            withPortableBackupReader(context, rawInput, backupPassword) { reader, _ ->
                importReader(context, reader, mode)
            }
        }
        runAfterRestoreRecovery()
        imported
    }

    internal suspend fun prepareImport(context: Context, uri: Uri, password: String?): PreparedBackupImport =
        prepareBackupFile(context.cacheDir) { file ->
            val input = context.contentResolver.openInputStream(uri)
                ?: error(context.getString(R.string.backup_cannot_read, uri))
            copyBackupForPreview(input, file)
            withPortableBackupReader(context, file.inputStream(), password) { reader, resolvedPassword ->
                PreparedBackupImport(file, readImportPreview(context, reader), resolvedPassword)
            }
        }

    internal suspend fun prepareCloudImport(fileName: String?): PreparedBackupImport =
        prepareBackupFile(context.cacheDir) { file ->
            val config = settings.cloudBackupConfigFlow.first()
            check(cloudBackupService.downloadBackupTo(config, fileName, file)) { "Cloud backup could not be downloaded" }
            file.inputStream().buffered().use { input ->
                val password = config.backupPassword.takeIf { BackupCrypto.isEncrypted(readBackupHeader(input)) }
                openCloudBackup(input, config).bufferedReader(Charsets.UTF_8).use { reader ->
                    PreparedBackupImport(file, readImportPreview(context, reader), password)
                }
            }
        }

    private suspend fun prepareBackupFile(
        cacheDir: File,
        stage: suspend (File) -> PreparedBackupImport,
    ): PreparedBackupImport {
        var staged: File? = null
        try {
            val prepared = withContext(Dispatchers.IO) {
                val file = BackupPreviewFiles.create(cacheDir)
                staged = file
                stage(file)
            }
            currentCoroutineContext().ensureActive()
            staged = null
            return prepared
        } finally {
            staged?.let(::deletePreparedBackupFile)
        }
    }

    internal suspend fun importPrepared(
        context: Context,
        prepared: PreparedBackupImport,
        mode: BackupImportMode,
    ): Pair<Int, Int> {
        val file = prepared.claimFile()
        try {
            require(!prepared.preview.isLegacy || mode == BackupImportMode.OVERWRITE) {
                context.getString(R.string.settings_backup_merge_unsupported)
            }
            return withContext(Dispatchers.IO) {
                val imported = withBackupImportWriteGate {
                    withPortableBackupReader(context, file.inputStream(), prepared.password) { reader, _ ->
                        importReader(context, reader, mode)
                    }
                }
                runAfterRestoreRecovery()
                imported
            }
        } finally {
            deletePreparedBackupFile(file)
        }
    }

    private suspend fun copyBackupForPreview(input: InputStream, destination: File) {
        val coroutine = currentCoroutineContext()
        input.use { source ->
            destination.outputStream().buffered().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    coroutine.ensureActive()
                    val count = source.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    private suspend fun <T> withPortableBackupReader(
        context: Context,
        input: InputStream,
        backupPassword: String?,
        read: suspend (BufferedReader, String?) -> T,
    ): T = input.buffered().use { buffered ->
        val header = readBackupHeader(buffered)
        when {
            BackupCrypto.isEncrypted(header) -> {
                val password = backupPassword?.takeIf { it.isNotEmpty() }
                    ?: settings.cloudBackupConfigFlow.first().backupPassword
                if (password.isEmpty()) {
                    throw BackupPasswordRequired(context.getString(R.string.backup_encrypted_need_password))
                }
                decryptBackup(buffered, header, password).bufferedReader(Charsets.UTF_8).use { read(it, password) }
            }
            header.size >= 4 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte() -> {
                ZipInputStream(buffered).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null && (entry.isDirectory || !isBackupEntry(entry.name))) {
                        entry = zip.nextEntry
                    }
                    checkNotNull(entry) { context.getString(R.string.backup_format_unrecognized) }
                    zip.bufferedReader(Charsets.UTF_8).use { read(it, null) }
                }
            }
            else -> buffered.bufferedReader(Charsets.UTF_8).use { read(it, null) }
        }
    }

    private fun readImportPreview(context: Context, reader: BufferedReader): PortableBackupPreview {
        val firstLine = readBackupFirstLine(context, reader)
        val meta = readBackupMeta(firstLine)
        if (meta != null) {
            val counts = backupDeclaredCounts(meta, ndjsonTypeToMetaKey.values.toSet())
            if (counts.values.none { it > 0 }) {
                check(generateSequence { reader.readLine() }.any { it.isNotBlank() }) {
                    "空备份文件(meta 无任何数据),已拒绝导入"
                }
            }
            return PortableBackupPreview(
                exportedAt = (meta["exportedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull(),
                counts = counts.toBackupImportSummary(),
                isLegacy = false,
                hasSettings = (counts["settings"] ?: 0) > 0,
            )
        }
        val backup = readLegacyBackup(context, reader, firstLine)
        return PortableBackupPreview(
            exportedAt = backup.exportedAt,
            counts = backup.toImportSummary(),
            isLegacy = true,
            hasSettings = backup.settingsSnapshot.isNotEmpty(),
        )
    }

    private fun readBackupFirstLine(context: Context, reader: BufferedReader): String =
        generateSequence { reader.readLine() }.firstOrNull { it.isNotBlank() }
            ?: error(context.getString(R.string.backup_format_unrecognized))

    private fun readBackupMeta(firstLine: String): JsonObject? =
        resultOf { json.decodeFromString(JsonObject.serializer(), firstLine) }.getOrNull()
            ?.takeIf { (it["type"] as? JsonPrimitive)?.content == "meta" }

    private fun readBackupHeader(input: BufferedInputStream): ByteArray {
        val header = ByteArray(5)
        input.mark(header.size)
        var read = 0
        while (read < header.size) {
            val count = input.read(header, read, header.size - read)
            if (count < 0) break
            read += count
        }
        input.reset()
        return header.copyOf(read)
    }

    private fun decryptBackup(input: BufferedInputStream, header: ByteArray, password: String): InputStream {
        val version = header.getOrNull(4)?.toInt()
        if (version == FramedBackupCrypto.VERSION) {
            java.io.DataInputStream(input).readFully(ByteArray(header.size))
            return FramedBackupCrypto.decryptingStream(input, password)
        }
        require(version == 1) { "Unsupported encrypted backup version" }
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            val total = bytes.size().toLong() + count
            check(total <= singleJsonMaxBytes) { singleJsonTooLargeConfiguredMessage(total) }
            bytes.write(buffer, 0, count)
        }
        return BackupCrypto.decrypt(bytes.toByteArray(), password).inputStream()
    }

    /** 识别本地备份 ZIP 中可能承载全量数据的 JSON/NDJSON 文件。 */
    private fun isBackupEntry(name: String): Boolean {
        val lower = name.lowercase()
        val fileName = lower.substringAfterLast('/')
        // ZIP 常带 manifest/metadata 文件,这些文件不是 Muse 全量备份正文。
        if (fileName.startsWith("manifest.") || fileName.startsWith("metadata.") || fileName == "index.json") {
            return false
        }
        return lower.endsWith(".json") || lower.endsWith(".ndjson") || lower.contains("backup")
    }

    private suspend fun importReader(context: Context, reader: BufferedReader): Pair<Int, Int> =
        importReader(context, reader, BackupImportMode.OVERWRITE)

    /**
     * 从已定位到正文开头的 reader 导入单 JSON 或 NDJSON。
     *
     * [mode] 只影响 NDJSON 正文（当前导出格式）；单 JSON 旧备份一律按覆盖处理，
     * 因为它没有可安全重映射的引用关系，强行合并会产生悬空外键。
     */
    private suspend fun importReader(context: Context, reader: BufferedReader, mode: BackupImportMode): Pair<Int, Int> {
        reader.use { source ->
            val firstLine = readBackupFirstLine(context, source)
            if (readBackupMeta(firstLine) != null) {
                // B4-07: 首行已消费,继续从 reader 流式读取,不整读
                val rest = sequence {
                    while (true) {
                        val line = source.readLine() ?: break
                        yield(line)
                    }
                }
                val imported = if (mode == BackupImportMode.MERGE) {
                    applyNdJsonMerge(sequenceOf(firstLine) + rest)
                } else {
                    applyNdJsonStreamingWithImageCleanup(sequenceOf(firstLine) + rest)
                }
                warmUpRoomAfterImport()
                return imported
            }
            if (mode == BackupImportMode.MERGE) {
                // 旧单 JSON 备份没有可安全重映射的引用关系，合并会造悬空外键，
                // 因此明确拒绝而不是静默退化成覆盖（静默覆盖会删掉用户全部数据）。
                error(context.getString(R.string.settings_backup_merge_unsupported))
            }
            val backup = readLegacyBackup(context, source, firstLine)
            lastImportSummary = backup.toImportSummary()
            val imported = applyBackup(backup)
            warmUpRoomAfterImport()
            return imported
        }
    }

    private fun readLegacyBackup(context: Context, reader: BufferedReader, firstLine: String): Backup {
        val text = readSingleJsonWithLimit(reader, firstLine)
        val backup = resultOf { json.decodeFromString(Backup.serializer(), text) }
            .onError { _, error -> Logger.w("BackupService", "单 JSON 备份解析失败: ${error?.javaClass?.simpleName}") }
            .getOrNull()
            ?: error(context.getString(R.string.backup_format_unrecognized))
        check(backup.hasAnyData()) { "空备份文件,已拒绝导入" }
        return backup
    }

    private fun Backup.toImportSummary(): BackupImportSummary = BackupImportSummary(
        sessions = sessions.size,
        messages = messages.size,
        assistants = assistants.size,
        knowledgeDocs = knowledgeDocs.size,
        scheduledTasks = scheduledTasks.size,
        quickNotes = quickNotes.size,
        groupChats = groupChats.size,
        providersIncluded = settingsSnapshot.containsKey(KEY_PROVIDERS_SETTING),
        mcpServersIncluded = countPortableMcpServers(settingsSnapshot),
        mcpCredentialsOmitted = settingsSnapshot[SettingsSnapshotPolicy.MCP_CREDENTIALS_OMITTED_KEY] == "true",
        settingsKeys = settingsSnapshot.size,
    )

    /**
     * B-25: 读取单 JSON 备份文本并做体量上限校验。
     *
     * 逐行读入时按 UTF-8 字节累计 [第一行 + 后续行],一旦超过 [MAX_SINGLE_JSON_BACKUP_BYTES]
     * 立即抛 [IllegalArgumentException] 给出明确上限,不再静默读入整份超大文本。
     *
     * @param reader 已消费过 [firstLine] 的 reader(首行在格式识别阶段读出)
     * @param firstLine 已读出的首个非空行(计入体量)
     */
    private fun readSingleJsonWithLimit(reader: java.io.BufferedReader, firstLine: String): String {
        var cumulative = firstLine.toByteArray(Charsets.UTF_8).size.toLong()
        check(withinConfigurableLimit(cumulative, 0L)) {
            singleJsonTooLargeConfiguredMessage(cumulative)
        }
        return buildString {
            appendLine(firstLine)
            while (true) {
                val line = reader.readLine() ?: break
                cumulative += line.toByteArray(Charsets.UTF_8).size.toLong()
                check(withinConfigurableLimit(cumulative, 0L)) {
                    singleJsonTooLargeConfiguredMessage(cumulative)
                }
                appendLine(line)
            }
        }
    }

    /**
     * B-23: 以可配置的 [singleJsonMaxBytes] 为上限判断单 JSON 备份体量是否仍在允许范围内。
     * [MAX_SINGLE_JSON_BACKUP_BYTES] 是向后兼容的默认上限,构造参数可调大以兼容更大合法备份。
     */
    private fun withinConfigurableLimit(cumulativeUtf8Bytes: Long, additionalUtf8Bytes: Long): Boolean =
        cumulativeUtf8Bytes <= singleJsonMaxBytes - additionalUtf8Bytes

    /** B-23: 生成单 JSON 备份超限错误信息,反映实例配置的实际上限(默认 64MB)。 */
    private fun singleJsonTooLargeConfiguredMessage(cumulativeUtf8Bytes: Long): String =
        "单 JSON 备份体量 ${(cumulativeUtf8Bytes + 1024 * 1024 - 1) / (1024 * 1024)}MB 超过上限 " +
            "${singleJsonMaxBytes / (1024 * 1024)}MB,已拒绝导入"

    /**
     * Phase 11.2.2: 流式分片导出(NDJSON 格式)。
     *
     * 解决大数据量(10000+ 消息)一次性 JSON 序列化 OOM 问题。
     * 格式:首行 meta({type:"meta",version,counts...}),后续每行一条记录。
     *
     * @return 导出的会话数 + 消息数
     */
    suspend fun exportStreaming(context: Context, uri: Uri, includeSecrets: Boolean = false): Pair<Int, Int> {
        val report = exportStreamingWithReport(context, uri, includeSecrets)
        return report.sessions to report.messages
    }

    /** 本地 SAF 导出结果；跳过统计不暴露具体路径或资产内容。 */
    data class ExportReport(
        val sessions: Int,
        val messages: Int,
        val skippedBinaryFiles: Int,
        val skippedBinaryBytes: Long,
    )

    /**
     * 本地明文 NDJSON 导出，并返回可能被容量/读取限制跳过的私有文件聚合统计。
     * 云端密码仅保护云备份，不影响此处的用户明文确认导出。
     */
    suspend fun exportStreamingWithReport(context: Context, uri: Uri, includeSecrets: Boolean = false): ExportReport =
        withContext(Dispatchers.IO) {
            val result = context.contentResolver.openOutputStream(uri, "wt")?.use { os: OutputStream ->
                BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8)).use { writer ->
                    val wrote = writeNdJson(writer, includeSecrets)
                    writer.flush()
                    Logger.i("BackupService", "流式导出完成: ${wrote.sessions} 会话, ${wrote.messages} 消息")
                    wrote
                }
            } ?: error(context.getString(R.string.backup_cannot_write, uri))
            ExportReport(
                sessions = result.sessions,
                messages = result.messages,
                skippedBinaryFiles = result.skippedBinaryFiles.skippedFiles,
                skippedBinaryBytes = result.skippedBinaryFiles.skippedBytes,
            )
        }

    /**
     * B-25: NDJSON 全量数据拉取 + 逐行写入的公共实现。
     *
     * 由 [exportStreaming](本地 SAF 文件)与 [exportToCloud](云端字节流)复用。
     * 逐条序列化逐行写出,消息按会话分批拉取,不整份 buildBackup + encodeToString,
     * 避免"Backup 全量对象 + 巨串 + 字节数组"三份内存同时驻留导致的 OOM。
     *
     * @return 各主要表计数(供调用方打印规模诊断日志)
     */
    private suspend fun writeNdJson(writer: BufferedWriter, includeSecrets: Boolean = false): NdJsonExportSummary {
        // B-32: 全部 MuseDb 表读取包进单一事务,获得一致快照。
        // 旧实现逐表非事务 getAll + 逐会话 observeBySession,与运行中写库并发时,
        // 不同表/会话可能读到不同时间点的数据 → 产生 torn 备份。改为在 db.withTransaction
        // 内一次读出全部 MuseDb 数据,事务提交后再流式写出 NDJSON,不占用事务期间的 IO 时间。
        // 事务仅覆盖读取(很快),正式写出在事务外逐行流式进行,不影响流式导出防 OOM 的目标;
        // 事务在 Dispatchers.IO 上执行,不阻塞主线程。
        // memoryDb/factDb/settings 为独立库,无法并入 MuseDb 事务,仍各自读取。
        val muse = db.withTransaction {
            val s = db.sessionDao().observeAll().first()
            val msgs = s.flatMap { db.messageDao().observeBySession(it.id).first() }
            val backlogSnapshot = snapshotBacklogForBackup(System.currentTimeMillis())
            ExportedMuseSnapshot(
                sessions = s,
                messages = msgs,
                assistants = db.assistantDao().getAll(),
                lorebooks = db.lorebookDao().getAll(),
                skills = db.skillDao().getAll(),
                artifacts = db.artifactDao().getAll(),
                quickMessages = db.quickMessageDao().getAll(),
                promptInjections = db.promptInjectionDao().getAll(),
                folders = db.folderDao().getAll(),
                groupChats = db.groupChatDao().getAll(),
                groupChatMessages = db.groupChatMessageDao().getAll(),
                scheduledTasks = db.scheduledTaskDao().getAll(),
                scheduledTaskExecutions = db.scheduledTaskExecutionDao().getAll(),
                knowledgeDocs = db.knowledgeDocDao().getAll(),
                knowledgeChunks = db.knowledgeChunkDao().getAll(),
                experiences = db.experienceDao().getAll(),
                milestones = db.milestoneDao().getAll(),
                agentMessages = db.agentMessageDao().getAll(),
                // P0-10: 此前缺失的实体(换机恢复丢数据)
                quickNotes = db.quickNoteDao().getAll(),
                worldBookEntries = db.worldBookDao().getAll(),
                conversationEvents = db.conversationEventDao().getAll(),
                conversationTurns = db.conversationTurnDao().getAll(),
                conversationCommandReceipts = db.conversationCommandReceiptDao().getAll(),
                conversationSelections = db.conversationSelectionDao().getAll(),
                conversationDisplaySlots = db.conversationDisplaySlotDao().getAll(),
                messageParts = db.messagePartDao().getAll(),
                messageOutboxes = db.messageOutboxDao().getAll(),
                translateHistories = db.translateHistoryDao().getAll(),
                knowledgeBases = db.knowledgeBaseDao().getAll(),
                knowledgeFolders = db.knowledgeFolderDao().getAll(),
                subagentThreads = db.subagentThreadDao().getAll(),
                toolRounds = db.toolRoundDao().getAll(),
                sessionBranchHeads = db.sessionBranchHeadDao().getAll(),
                assistantRelationships = db.assistantRelationshipDao().getAll(),
                sessionTodos = db.sessionTodoDao().getAll(),
                pendingThoughts = db.pendingThoughtDao().getAll(),
                proactiveOutcomes = db.proactiveOutcomeDao().getAll(),
                proactiveRelations = db.proactiveRelationDao().getAll(),
                proactiveBacklogDispatches = backlogSnapshot.dispatches,
                proactiveBacklogSchedule = backlogSnapshot.schedule,
                sessionProactivePreferences = db.sessionProactivePreferenceDao().getAll(),
                botBindings = db.botBindingDao().getAll(),
                botTasks = db.botTaskDao().getAll(),
                botTaskRuns = db.taskRunDao().getAll(),
                botTaskSteps = db.taskStepDao().getAll(),
                botEvents = db.botEventDao().getAll(),
                botApprovals = db.approvalRequestDao().getAll(),
                botPublications = db.publicationOutboxDao().getAll(),
                botAnnotations = db.botAnnotationDao().getAll(),
                botMessageCards = db.botMessageCardDao().getAll(),
                botRoutines = db.botRoutineDao().getAll(),
                routineWorkflows = db.routineWorkflowRunDao().getAll(),
                agentWatchers = db.agentWatcherDao().getAll(),
                agentGoals = db.agentGoalDao().getAll(),
                remoteComputeNodes = db.remoteComputeNodeDao().getAll(),
                sessionTerms = db.sessionTermDao().getAll(),
                groupChatMemories = db.groupChatMemoryDao().getAll(),
                // v2.6.8: 卡片实体（NDJSON 导出，与单 JSON 同一定序）。
                // v2.6.9: 走 DAO 全量查询，不再手写列清单（见 CardEntityBackup.kt）。
                cardEntities = db.cardEntityDao().getAll().map { it.toRecord() }.inDockOrder(),
                // Media Studio：与卡片同一定序（DAO 全量查询按 createdAt 升序）。
                mediaGenTasks = db.mediaGenDao().getAllTasks(),
                mediaGenAssets = db.mediaGenDao().getAllAssets(),
                // R9: 知识库 V2 便携备份，与上述表同一事务快照。
                knowledgeV2Portable = io.zer0.muse.knowledge.backup.KnowledgePortableBackupService(
                    v2Dao = db.knowledgeV2Dao(),
                    folderDao = db.knowledgeFolderV2Dao(),
                    jobDao = db.knowledgeJobDao(),
                ).export(),
            )
        }
        val sessions = muse.sessions
        val allMessages = muse.messages
        val sessionSummaries = memoryDb.sessionSummaryDao().getAll()
        val contextCheckpoints = memoryDb.contextCheckpointDao().getAll()
        val compiledSections = memoryDb.compiledSectionDao().getAll()
        val scopedCompiledSections = memoryDb.scopedCompiledSectionDao().getAll()
        val dailyState = memoryDb.dailyStateDao().getAll()
        val facts = factDb.factDao().getAll()
        val assistants = muse.assistants
        val lorebooks = muse.lorebooks
        val skills = muse.skills
        val artifacts = muse.artifacts
        val quickMessages = muse.quickMessages
        val promptInjections = muse.promptInjections
        val folders = muse.folders
        val groupChats = muse.groupChats
        val groupChatMessages = muse.groupChatMessages
        val scheduledTasks = muse.scheduledTasks
        val scheduledTaskExecutions = muse.scheduledTaskExecutions
        val knowledgeDocs = muse.knowledgeDocs
        val knowledgeChunks = muse.knowledgeChunks
        val experiences = muse.experiences
        val milestones = muse.milestones
        val agentMessages = muse.agentMessages
        // P0-10: 此前缺失的实体
        val quickNotes = muse.quickNotes
        val worldBookEntries = muse.worldBookEntries
        val conversationEvents = muse.conversationEvents
        val conversationTurns = muse.conversationTurns
        val conversationCommandReceipts = muse.conversationCommandReceipts
        val conversationSelections = muse.conversationSelections
        val conversationDisplaySlots = muse.conversationDisplaySlots
        val messageParts = muse.messageParts
        val messageOutboxes = muse.messageOutboxes
        val translateHistories = muse.translateHistories
        val knowledgeBases = muse.knowledgeBases
        val knowledgeFolders = muse.knowledgeFolders
        val subagentThreads = muse.subagentThreads
        val toolRounds = muse.toolRounds
        val sessionBranchHeads = muse.sessionBranchHeads
        val assistantRelationships = muse.assistantRelationships
        val sessionTodos = muse.sessionTodos
        val pendingThoughts = muse.pendingThoughts
        val proactiveOutcomes = muse.proactiveOutcomes
        val proactiveRelations = muse.proactiveRelations
        val proactiveBacklogDispatches = muse.proactiveBacklogDispatches
        val proactiveBacklogSchedule = muse.proactiveBacklogSchedule
        val sessionProactivePreferences = muse.sessionProactivePreferences
        val botBindings = muse.botBindings
        val botTasks = muse.botTasks
        val botTaskRuns = muse.botTaskRuns
        val botTaskSteps = muse.botTaskSteps
        val botEvents = muse.botEvents
        val botApprovals = muse.botApprovals
        val botPublications = muse.botPublications
        val botAnnotations = muse.botAnnotations
        val botMessageCards = muse.botMessageCards
        val botRoutines = muse.botRoutines
        val routineWorkflows = muse.routineWorkflows
        val agentWatchers = muse.agentWatchers
        val agentGoals = muse.agentGoals
        // 供应商密钥开关仅覆盖供应商配置，节点备份只含连接配置。
        val remoteComputeNodes = sanitizeRemoteComputeNodesForExport(muse.remoteComputeNodes, includeSecrets = false)
        val sessionTerms = muse.sessionTerms
        val groupChatMemories = muse.groupChatMemories
        // v2.6.8: 卡片实体。
        val cardEntities = muse.cardEntities
        // Media Studio 生成记录与资产行（文件本体走 binaryFiles）。
        val mediaGenTasks = muse.mediaGenTasks
        val mediaGenAssets = muse.mediaGenAssets
        val knowledgeV2Portable = muse.knowledgeV2Portable
        // P0-10: 子助手分库(facts_<id>.db)
        val scopedFactIds = listScopedFactDbIds()
        val settingsSnapshot = settings.exportSettingsSnapshot(includeSecrets)
        val fileStores = readFileStores()
        val binaryFiles = withContext(Dispatchers.IO) { BackupBinaryFiles.listForStreaming(context.filesDir) }

        // Step 2: 写 meta 行
        val meta = buildJsonObject {
            put("type", "meta")
            put("version", NDJSON_BACKUP_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("sessions", sessions.size)
            put("messages", allMessages.size)
            put("sessionSummaries", sessionSummaries.size)
            put("contextCheckpoints", contextCheckpoints.size)
            put("dailyStates", dailyState.size)
            put("compiledSections", compiledSections.size)
            put("scopedCompiledSections", scopedCompiledSections.size)
            put("facts", facts.size)
            put("assistants", assistants.size)
            put("lorebooks", lorebooks.size)
            put("skills", skills.size)
            put("artifacts", artifacts.size)
            put("quickMessages", quickMessages.size)
            put("promptInjections", promptInjections.size)
            put("folders", folders.size)
            put("groupChats", groupChats.size)
            put("groupChatMessages", groupChatMessages.size)
            put("scheduledTasks", scheduledTasks.size)
            put("scheduledTaskExecutions", scheduledTaskExecutions.size)
            put("knowledgeDocs", knowledgeDocs.size)
            put("knowledgeChunks", knowledgeChunks.size)
            put("experiences", experiences.size)
            put("milestones", milestones.size)
            put("agentMessages", agentMessages.size)
            // P0-10: 此前缺失的实体
            put("quickNotes", quickNotes.size)
            put("worldBookEntries", worldBookEntries.size)
            put("conversationEvents", conversationEvents.size)
            put("conversationTurns", conversationTurns.size)
            put("conversationCommandReceipts", conversationCommandReceipts.size)
            put("conversationSelections", conversationSelections.size)
            put("conversationDisplaySlots", conversationDisplaySlots.size)
            put("messageParts", messageParts.size)
            put("messageOutboxes", messageOutboxes.size)
            put("scopedFacts", scopedFactIds.size)
            put("translateHistories", translateHistories.size)
            put("knowledgeBases", knowledgeBases.size)
            put("knowledgeFolders", knowledgeFolders.size)
            put("subagentThreads", subagentThreads.size)
            put("toolRounds", toolRounds.size)
            put("sessionBranchHeads", sessionBranchHeads.size)
            put("sessionTodos", sessionTodos.size)
            put("pendingThoughts", pendingThoughts.size)
            put("proactiveOutcomes", proactiveOutcomes.size)
            put("proactiveRelations", proactiveRelations.size)
            put("proactiveBacklogDispatches", proactiveBacklogDispatches.size)
            put("proactiveBacklogSchedule", proactiveBacklogSchedule.size)
            put("botBindings", botBindings.size)
            put("botTasks", botTasks.size)
            put("botTaskRuns", botTaskRuns.size)
            put("botTaskSteps", botTaskSteps.size)
            put("botEvents", botEvents.size)
            put("botApprovals", botApprovals.size)
            put("botPublications", botPublications.size)
            put("botAnnotations", botAnnotations.size)
            put("botMessageCards", botMessageCards.size)
            put("botRoutines", botRoutines.size)
            put("agentWatchers", agentWatchers.size)
            put("agentGoals", agentGoals.size)
            put("remoteComputeNodes", remoteComputeNodes.size)
            put("sessionTerms", sessionTerms.size)
            put("sessionProactivePreferences", sessionProactivePreferences.size)
            put("assistantRelationships", assistantRelationships.size)
            put("groupChatMemories", groupChatMemories.size)
            put("cardEntities", cardEntities.size)
            put("mediaGenTasks", mediaGenTasks.size)
            put("mediaGenAssets", mediaGenAssets.size)
            // settings 是一条可选记录，用 0/1 表示是否实际写出。
            put("settings", if (settingsSnapshot.isEmpty()) 0 else 1)
            put("fileStores", fileStores.size)
            put("binaryFiles", binaryFiles.size)
            // R9: 知识库 V2 便携备份作为单条记录写出(0/1)。
            put("knowledgeV2Portable", if (knowledgeV2Portable.docs.isEmpty()) 0 else 1)
        }
        writer.write(meta.toString())
        writer.newLine()

        // Step 2.5: v4 文件型存储(小体积,直接内联写入)
        fileStores.forEach { (name, content) ->
            val line = buildJsonObject {
                put("type", "fileStore")
                put("name", name)
                put("content", content)
            }
            writer.write(line.toString())
            writer.newLine()
        }

        withContext(Dispatchers.IO) {
            binaryFiles.forEach { (path, file) -> BackupStreamFiles.write(writer, path, file) }
        }

        // Step 3: 写 sessions
        var sessionCount = 0
        sessions.forEach { session ->
            val line = buildJsonObject {
                put("type", "session")
                put("data", json.encodeToJsonElement(SessionEntity.serializer(), session))
            }
            writer.write(line.toString())
            writer.newLine()
            sessionCount++
        }

        // Step 4: 写 messages(B-32: 直接写事务快照中的消息列表,不再逐会话重查)
        var messageCount = 0
        allMessages.forEach { msg ->
            val line = buildJsonObject {
                put("type", "message")
                put("data", json.encodeToJsonElement(MessageEntity.serializer(), msg))
            }
            writer.write(line.toString())
            writer.newLine()
            messageCount++
        }

        // Step 5: 写 memory 数据
        sessionSummaries.forEach { summary ->
            val line = buildJsonObject {
                put("type", "summary")
                put("data", json.encodeToJsonElement(SessionSummaryEntity.serializer(), summary))
            }
            writer.write(line.toString())
            writer.newLine()
        }
        contextCheckpoints.forEach { checkpoint ->
            val line = buildJsonObject {
                put("type", "contextCheckpoint")
                put("data", json.encodeToJsonElement(ContextCheckpointEntity.serializer(), checkpoint))
            }
            writer.write(line.toString())
            writer.newLine()
        }
        dailyState.forEach { ds ->
            val line = buildJsonObject {
                put("type", "dailyState")
                put("data", json.encodeToJsonElement(DailyStateEntity.serializer(), ds))
            }
            writer.write(line.toString())
            writer.newLine()
        }
        compiledSections.forEach { cs ->
            val line = buildJsonObject {
                put("type", "compiledSection")
                put("data", json.encodeToJsonElement(CompiledSectionEntity.serializer(), cs))
            }
            writer.write(line.toString())
            writer.newLine()
        }
        scopedCompiledSections.forEach { cs ->
            val line = buildJsonObject {
                put("type", "scopedCompiledSection")
                put("data", json.encodeToJsonElement(ScopedCompiledSectionEntity.serializer(), cs))
            }
            writer.write(line.toString())
            writer.newLine()
        }

        // Step 6: 写 facts
        facts.forEach { fact ->
            val line = buildJsonObject {
                put("type", "fact")
                put("data", json.encodeToJsonElement(FactEntity.serializer(), fact))
            }
            writer.write(line.toString())
            writer.newLine()
        }

        // Step 7: 写扩展表(v3)
        writeTypedLines(writer, "assistant", assistants, AssistantEntity.serializer())
        writeTypedLines(writer, "lorebook", lorebooks, LorebookEntity.serializer())
        writeTypedLines(writer, "skill", skills, SkillEntity.serializer())
        writeTypedLines(writer, "artifact", artifacts, ArtifactEntity.serializer())
        writeTypedLines(writer, "quickMessage", quickMessages, QuickMessageEntity.serializer())
        writeTypedLines(writer, "promptInjection", promptInjections, PromptInjectionEntity.serializer())
        writeTypedLines(writer, "folder", folders, FolderEntity.serializer())
        writeTypedLines(writer, "groupChat", groupChats, GroupChatEntity.serializer())
        writeTypedLines(writer, "groupChatMessage", groupChatMessages, GroupChatMessageEntity.serializer())
        writeTypedLines(writer, "scheduledTask", scheduledTasks, ScheduledTaskEntity.serializer())
        writeTypedLines(writer, "scheduledTaskExecution", scheduledTaskExecutions, ScheduledTaskExecutionEntity.serializer())
        writeTypedLines(writer, "knowledgeDoc", knowledgeDocs, KnowledgeDocEntity.serializer())
        writeTypedLines(writer, "knowledgeChunk", knowledgeChunks, KnowledgeChunkEntity.serializer())
        writeTypedLines(writer, "experience", experiences, ExperienceEntity.serializer())
        writeTypedLines(writer, "milestone", milestones, MilestoneEntity.serializer())
        writeTypedLines(writer, "agentMessage", agentMessages, AgentMessageEntity.serializer())
        // P0-10: 此前缺失的实体
        writeTypedLines(writer, "quickNote", quickNotes, io.zer0.muse.data.quicknote.QuickNoteEntity.serializer())
        writeTypedLines(writer, "worldBookEntry", worldBookEntries, io.zer0.muse.worldbook.WorldBookEntryEntity.serializer())
        writeTypedLines(writer, "conversationEvent", conversationEvents, ConversationEventEntity.serializer())
        writeTypedLines(writer, "conversationTurn", conversationTurns, ConversationTurnEntity.serializer())
        writeTypedLines(writer, "messagePart", messageParts, MessagePartEntity.serializer())
        writeTypedLines(writer, "messageOutbox", messageOutboxes, MessageOutboxEntity.serializer())
        // P0-10: 其余此前缺失的用户数据实体
        writeTypedLines(writer, "translateHistory", translateHistories, TranslateHistoryEntity.serializer())
        writeTypedLines(writer, "knowledgeBase", knowledgeBases, KnowledgeBaseEntity.serializer())
        writeTypedLines(
            writer,
            "knowledgeFolder",
            knowledgeFolders,
            io.zer0.muse.data.knowledge.KnowledgeFolderEntity.serializer(),
        )
        // R9: 知识库 V2 便携备份单条记录(完整 revision/目录/绑定/legacy chunks)。
        if (knowledgeV2Portable.docs.isNotEmpty()) {
            val line = buildJsonObject {
                put("type", "knowledgeV2Portable")
                put(
                    "data",
                    json.encodeToJsonElement(
                        io.zer0.muse.knowledge.backup.KnowledgePortableBackup.serializer(),
                        knowledgeV2Portable,
                    ),
                )
            }
            writer.write(line.toString())
            writer.newLine()
        }
        writeTypedLines(writer, "subagentThread", subagentThreads, SubagentThreadEntity.serializer())
        writeTypedLines(writer, "toolRound", toolRounds, ToolRoundEntity.serializer())
        writeTypedLines(writer, "sessionBranchHead", sessionBranchHeads, SessionBranchHeadEntity.serializer())
        writeTypedLines(
            writer,
            "conversationCommandReceipt",
            conversationCommandReceipts,
            io.zer0.muse.data.conversation.ConversationCommandReceiptEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "conversationSelection",
            conversationSelections,
            io.zer0.muse.data.conversation.ConversationSelectionEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "conversationDisplaySlot",
            conversationDisplaySlots,
            io.zer0.muse.data.conversation.ConversationDisplaySlotEntity.serializer(),
        )
        writeTypedLines(writer, "groupChatMemory", groupChatMemories, GroupChatMemoryEntity.serializer())
        // v2.6.8: 卡片实体。停靠卡离开消息流后只存在这张表里，漏写就是换机丢卡。
        writeTypedLines(writer, "cardEntity", cardEntities, CardEntityRecord.serializer())
        // Media Studio：行必须写出，否则 meta 声明的计数与实际行数不符，导入对账会整体回滚。
        writeTypedLines(
            writer,
            "mediaGenTask",
            mediaGenTasks,
            io.zer0.muse.data.media.MediaGenTaskEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "mediaGenAsset",
            mediaGenAssets,
            io.zer0.muse.data.media.MediaGenAssetEntity.serializer(),
        )
        // v2.6.7 fix (AUDIT F1): 会话待办与角色关系此前只进了 meta 计数与清空路径，
        // 没有写数据行 —— 恢复时 deleteAll 之后无分支回填，备份出来等于白备。
        writeTypedLines(
            writer,
            "sessionTodo",
            sessionTodos,
            io.zer0.muse.data.todo.SessionTodoEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "pendingThought",
            pendingThoughts,
            io.zer0.muse.data.proactive.PendingThoughtEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "sessionTerm",
            sessionTerms,
            io.zer0.muse.data.terms.SessionTermEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "proactiveOutcome",
            proactiveOutcomes,
            io.zer0.muse.data.proactive.ProactiveOutcomeEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "proactiveRelation",
            proactiveRelations,
            io.zer0.muse.data.proactive.ProactiveRelationEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "proactiveBacklogDispatch",
            proactiveBacklogDispatches,
            io.zer0.muse.data.proactive.ProactiveBacklogDispatchEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "proactiveBacklogSchedule",
            proactiveBacklogSchedule,
            io.zer0.muse.data.proactive.ProactiveBacklogScheduleEntity.serializer(),
        )
        writeTypedLines(
            writer,
            "sessionProactivePreference",
            sessionProactivePreferences,
            io.zer0.muse.proactive.SessionProactivePreferenceEntity.serializer(),
        )
        writeTypedLines(writer, "botBinding", botBindings, io.zer0.muse.data.agentbot.BotBindingEntity.serializer())
        writeTypedLines(writer, "botTask", botTasks, io.zer0.muse.data.agentbot.BotTaskEntity.serializer())
        writeTypedLines(writer, "botTaskRun", botTaskRuns, io.zer0.muse.data.agentbot.TaskRunEntity.serializer())
        writeTypedLines(writer, "botTaskStep", botTaskSteps, io.zer0.muse.data.agentbot.TaskStepEntity.serializer())
        writeTypedLines(writer, "botEvent", botEvents, io.zer0.muse.data.agentbot.BotEventEntity.serializer())
        writeTypedLines(writer, "botApproval", botApprovals, io.zer0.muse.data.agentbot.ApprovalRequestEntity.serializer())
        writeTypedLines(writer, "botPublication", botPublications, io.zer0.muse.data.agentbot.PublicationOutboxEntity.serializer())
        writeTypedLines(writer, "botAnnotation", botAnnotations, io.zer0.muse.data.agentbot.BotAnnotationEntity.serializer())
        writeTypedLines(writer, "botMessageCard", botMessageCards, io.zer0.muse.data.agentbot.BotMessageCardEntity.serializer())
        writeTypedLines(writer, "botRoutine", botRoutines, io.zer0.muse.data.agentbot.BotRoutineEntity.serializer())
        writeTypedLines(writer, "routineWorkflow", routineWorkflows, io.zer0.muse.data.agentbot.RoutineWorkflowRun.serializer())
        writeTypedLines(writer, "agentWatcher", agentWatchers, io.zer0.muse.data.agentbot.AgentWatcherEntity.serializer())
        writeTypedLines(writer, "agentGoal", agentGoals, io.zer0.muse.data.agentbot.AgentGoalEntity.serializer())
        writeTypedLines(writer, "remoteComputeNode", remoteComputeNodes, RemoteComputeNodeEntity.serializer())
        writeTypedLines(
            writer,
            "assistantRelationship",
            assistantRelationships,
            io.zer0.muse.data.relationship.AssistantRelationshipEntity.serializer(),
        )
        // P0-10: 子助手分库 — 每库一行,data 为该库全量 facts
        scopedFactIds.forEach { id ->
            val line = buildJsonObject {
                put("type", "scopedFact")
                put("scope", id)
                put(
                    "data",
                    json.encodeToJsonElement(
                        ListSerializer(FactEntity.serializer()),
                        readScopedFacts(id),
                    ),
                )
            }
            writer.write(line.toString())
            writer.newLine()
        }

        // Step 8: 写设置快照
        if (settingsSnapshot.isNotEmpty()) {
            val line = buildJsonObject {
                put("type", "settings")
                put(
                    "data",
                    json.encodeToJsonElement(
                        MapSerializer(
                            String.serializer(),
                            String.serializer(),
                        ),
                        settingsSnapshot,
                    ),
                )
            }
            writer.write(line.toString())
            writer.newLine()
        }

        return NdJsonExportSummary(
            sessions = sessionCount,
            messages = messageCount,
            facts = facts.size,
            groupChatMessages = groupChatMessages.size,
            skippedBinaryFiles = BackupBinaryFiles.SkipStats(),
        )
    }

    /**
     * NDJSON 流式写入 helper: 逐条序列化写入 type + data 行。
     */
    private fun <T> writeTypedLines(
        writer: BufferedWriter,
        type: String,
        items: List<T>,
        serializer: kotlinx.serialization.KSerializer<T>,
    ) {
        items.forEach { item ->
            val line = buildJsonObject {
                put("type", type)
                put("data", json.encodeToJsonElement(serializer, item))
            }
            writer.write(line.toString())
            writer.newLine()
        }
    }

    /**
     * B-25: [writeNdJson] 的统计结果,供导出方打印规模诊断日志。
     */
    private data class NdJsonExportSummary(
        val sessions: Int,
        val messages: Int,
        val facts: Int,
        val groupChatMessages: Int,
        val skippedBinaryFiles: BackupBinaryFiles.SkipStats,
    )

    /**
     * B-32: [writeNdJson] 在单一 [MuseDb] 事务内读出的一致快照。
     * 事务提交后据此流式写出 NDJSON;持有实体对象列表(轻量)而不持有序列化巨串,
     * 兼顾一致快照与流式导出防 OOM 的目标。
     */
    private data class ExportedMuseSnapshot(
        val sessions: List<SessionEntity>,
        val messages: List<MessageEntity>,
        val assistants: List<AssistantEntity>,
        val lorebooks: List<LorebookEntity>,
        val skills: List<SkillEntity>,
        val artifacts: List<ArtifactEntity>,
        val quickMessages: List<QuickMessageEntity>,
        val promptInjections: List<PromptInjectionEntity>,
        val folders: List<FolderEntity>,
        val groupChats: List<GroupChatEntity>,
        val groupChatMessages: List<GroupChatMessageEntity>,
        val scheduledTasks: List<ScheduledTaskEntity>,
        val scheduledTaskExecutions: List<ScheduledTaskExecutionEntity>,
        val knowledgeDocs: List<KnowledgeDocEntity>,
        val knowledgeChunks: List<KnowledgeChunkEntity>,
        val experiences: List<ExperienceEntity>,
        val milestones: List<MilestoneEntity>,
        val agentMessages: List<AgentMessageEntity>,
        // P0-10: 此前缺失的实体(换机恢复丢数据)
        val quickNotes: List<io.zer0.muse.data.quicknote.QuickNoteEntity>,
        val worldBookEntries: List<io.zer0.muse.worldbook.WorldBookEntryEntity>,
        val conversationEvents: List<ConversationEventEntity>,
        val conversationTurns: List<ConversationTurnEntity>,
        val conversationCommandReceipts: List<io.zer0.muse.data.conversation.ConversationCommandReceiptEntity>,
        val conversationSelections: List<io.zer0.muse.data.conversation.ConversationSelectionEntity>,
        val conversationDisplaySlots: List<io.zer0.muse.data.conversation.ConversationDisplaySlotEntity>,
        val messageParts: List<MessagePartEntity>,
        val messageOutboxes: List<MessageOutboxEntity>,
        // P0-10: 其余此前缺失的用户数据实体(换机恢复丢数据)
        val translateHistories: List<TranslateHistoryEntity>,
        val knowledgeBases: List<KnowledgeBaseEntity>,
        val knowledgeFolders: List<io.zer0.muse.data.knowledge.KnowledgeFolderEntity>,
        val subagentThreads: List<SubagentThreadEntity>,
        val toolRounds: List<ToolRoundEntity>,
        val sessionBranchHeads: List<SessionBranchHeadEntity>,
        /** v2.6.7（P1-1）: 角色关系状态。 */
        val assistantRelationships: List<io.zer0.muse.data.relationship.AssistantRelationshipEntity>,
        /** v2.6.7: 会话待办。 */
        val sessionTodos: List<io.zer0.muse.data.todo.SessionTodoEntity>,
        /** v2.6.9: 牵挂账本 / 结果账 / 关系亲密度。 */
        val pendingThoughts: List<io.zer0.muse.data.proactive.PendingThoughtEntity>,
        val proactiveOutcomes: List<io.zer0.muse.data.proactive.ProactiveOutcomeEntity>,
        val proactiveRelations: List<io.zer0.muse.data.proactive.ProactiveRelationEntity>,
        val proactiveBacklogDispatches: List<io.zer0.muse.data.proactive.ProactiveBacklogDispatchEntity>,
        val proactiveBacklogSchedule: List<io.zer0.muse.data.proactive.ProactiveBacklogScheduleEntity>,
        val sessionProactivePreferences: List<io.zer0.muse.proactive.SessionProactivePreferenceEntity>,
        val botBindings: List<io.zer0.muse.data.agentbot.BotBindingEntity>,
        val botTasks: List<io.zer0.muse.data.agentbot.BotTaskEntity>,
        val botTaskRuns: List<io.zer0.muse.data.agentbot.TaskRunEntity>,
        val botTaskSteps: List<io.zer0.muse.data.agentbot.TaskStepEntity>,
        val botEvents: List<io.zer0.muse.data.agentbot.BotEventEntity>,
        val botApprovals: List<io.zer0.muse.data.agentbot.ApprovalRequestEntity>,
        val botPublications: List<io.zer0.muse.data.agentbot.PublicationOutboxEntity>,
        val botAnnotations: List<io.zer0.muse.data.agentbot.BotAnnotationEntity>,
        val botMessageCards: List<io.zer0.muse.data.agentbot.BotMessageCardEntity>,
        val botRoutines: List<io.zer0.muse.data.agentbot.BotRoutineEntity>,
        val routineWorkflows: List<io.zer0.muse.data.agentbot.RoutineWorkflowRun>,
        /** v2.7.x: 帮你跟进（Watcher）与长期目标（Goal）。 */
        val agentWatchers: List<io.zer0.muse.data.agentbot.AgentWatcherEntity>,
        val agentGoals: List<io.zer0.muse.data.agentbot.AgentGoalEntity>,
        /** Linux 轻量云电脑节点。 */
        val remoteComputeNodes: List<RemoteComputeNodeEntity>,
        /** v2.7.x(E2): 术语表。 */
        val sessionTerms: List<io.zer0.muse.data.terms.SessionTermEntity>,
        /** v2.6.8: 卡片实体（`card_entities`）—— 停靠卡离开消息流后唯一的存身处。 */
        val cardEntities: List<CardEntityRecord>,
        /** Media Studio 生成任务与资产行（与其它表同一 MuseDb 事务内读取）。 */
        val mediaGenTasks: List<io.zer0.muse.data.media.MediaGenTaskEntity>,
        val mediaGenAssets: List<io.zer0.muse.data.media.MediaGenAssetEntity>,
        val groupChatMemories: List<GroupChatMemoryEntity>,
        /** R9: 知识库 V2 便携备份快照(与其它表同一 MuseDb 事务内读取)。 */
        val knowledgeV2Portable: io.zer0.muse.knowledge.backup.KnowledgePortableBackup,
    )

    /**
     * v1.104: 流式解析 NDJSON 备份并分批插入 DB。
     *
     * 解决大备份(10000+ 消息)导入时全量累积 List 导致 OOM 的问题:
     *  - 逐行解析,按 type 分发到对应批次 buffer
     *  - buffer 达 [IMPORT_BATCH] 时用 withTransaction 分批插入并清空
     *  - 内存峰值 = 一批记录(约几百条),而非全量
     *  - 容错:跳过无法解析的行(继续后续记录,部分恢复)
     *
     * @return 导入的会话数 + 消息数
     */
    private suspend fun applyNdJsonStreaming(lines: Sequence<String>, allowEmptyBackup: Boolean = false): Pair<Int, Int> =
        BackupStreamFiles.Staging(context.cacheDir, context.filesDir).use { stagedFiles ->
            applyNdJsonRecords(lines, allowEmptyBackup, stagedFiles)
        }

    private class NdJsonRestoreBuffers {
        val summary = mutableListOf<SessionSummaryEntity>()
        val contextCheckpoint = mutableListOf<ContextCheckpointEntity>()
        val daily = mutableListOf<DailyStateEntity>()
        val compiled = mutableListOf<CompiledSectionEntity>()
        val scopedCompiled = mutableListOf<ScopedCompiledSectionEntity>()
        val facts = mutableListOf<FactEntity>()
        val scopedFacts = LinkedHashMap<String, MutableList<FactEntity>>()
        val fileStores = mutableMapOf<String, String>()
        val binaryFiles = BackupBinaryFiles.Buffer()
        var settings: Map<String, String> = emptyMap()
    }

    private suspend fun restoreNdJsonMuseDb(
        remaining: Sequence<String>,
        expectedCounts: Map<String, Int>,
        actualCounts: MutableMap<String, Int>,
        typeToMetaKey: Map<String, String>,
        stagedFiles: BackupStreamFiles.Staging,
        buffers: NdJsonRestoreBuffers,
        importer: NdJsonMuseImporter,
    ) {
        db.withTransaction {
            importer.clearAllTables()
            remaining.forEachIndexed { index, line ->
                processNdJsonLine(
                    line = line,
                    index = index,
                    typeToMetaKey = typeToMetaKey,
                    actualCounts = actualCounts,
                    stagedFiles = stagedFiles,
                    buffers = buffers,
                    importer = importer,
                )
            }
            stagedFiles.requireComplete()
            expectedCounts.forEach { (key, expected) ->
                check((actualCounts[key] ?: 0) == expected) {
                    "备份记录数不一致: $key 声明 $expected, 实际 ${actualCounts[key] ?: 0}"
                }
            }
            importer.logSkippedMiniPhoneSummary()
            importer.flushAllRemaining()
            verifyInsertedCounts(expectedCounts, skippedSessionCount = importer.skippedMiniPhoneSessions)
        }
    }

    private suspend fun processNdJsonLine(
        line: String,
        index: Int,
        typeToMetaKey: Map<String, String>,
        actualCounts: MutableMap<String, Int>,
        stagedFiles: BackupStreamFiles.Staging,
        buffers: NdJsonRestoreBuffers,
        importer: NdJsonMuseImporter,
    ) {
        if (line.isBlank()) return
        val obj = resultOf { json.decodeFromString(JsonObject.serializer(), line) }
            .onError { msg, t ->
                Logger.w("BackupService", "第 ${index + 1} 行 JSON 解析失败,跳过: ${t?.message ?: msg}", t)
            }
            .getOrNull() ?: return
        val type = obj["type"]?.let { (it as? JsonPrimitive)?.content } ?: return
        stagedFiles.read(type, obj)
        updateNdJsonCounts(type, obj, typeToMetaKey, actualCounts)
        when (type) {
            BackupStreamFiles.START, BackupStreamFiles.CHUNK, BackupStreamFiles.END, "meta" -> Unit
            "fileStore" -> addFileStoreRecord(obj, buffers.fileStores)
            "binaryFile" -> addBinaryFileRecord(obj, buffers.binaryFiles)
            "summary" -> obj["data"]?.let {
                buffers.summary.add(json.decodeFromJsonElement(SessionSummaryEntity.serializer(), it))
            }
            "contextCheckpoint" -> obj["data"]?.let {
                buffers.contextCheckpoint.add(json.decodeFromJsonElement(ContextCheckpointEntity.serializer(), it))
            }
            "dailyState" -> obj["data"]?.let {
                buffers.daily.add(json.decodeFromJsonElement(DailyStateEntity.serializer(), it))
            }
            "compiledSection" -> obj["data"]?.let {
                buffers.compiled.add(json.decodeFromJsonElement(CompiledSectionEntity.serializer(), it))
            }
            "scopedCompiledSection" -> obj["data"]?.let {
                buffers.scopedCompiled.add(json.decodeFromJsonElement(ScopedCompiledSectionEntity.serializer(), it))
            }
            "fact" -> obj["data"]?.let {
                buffers.facts.add(json.decodeFromJsonElement(FactEntity.serializer(), it))
            }
            "scopedFact" -> addScopedFacts(obj, buffers.scopedFacts)
            "settings" -> updateSettingsSnapshot(obj, buffers)
            else -> importer.ingestRecord(type, obj)
        }
    }

    private fun updateNdJsonCounts(
        type: String,
        obj: JsonObject,
        typeToMetaKey: Map<String, String>,
        actualCounts: MutableMap<String, Int>,
    ) {
        if (type == "meta" || type !in typeToMetaKey) return
        if (type != "fileStore" && type != "binaryFile" && type != BackupStreamFiles.START) {
            require(obj["data"] != null) { "备份记录缺少 data: $type" }
        }
        val key = typeToMetaKey.getValue(type)
        actualCounts[key] = (actualCounts[key] ?: 0) + 1
    }

    private fun addFileStoreRecord(obj: JsonObject, stores: MutableMap<String, String>) {
        val name = obj["name"]?.let { (it as? JsonPrimitive)?.content }
        val content = obj["content"]?.let { (it as? JsonPrimitive)?.content }
        if (!name.isNullOrBlank() && content != null) stores[name] = content
    }

    private fun addBinaryFileRecord(obj: JsonObject, files: BackupBinaryFiles.Buffer) {
        val path = obj["path"]?.let { (it as? JsonPrimitive)?.content }
        val content = obj["content"]?.let { (it as? JsonPrimitive)?.content }
        if (!path.isNullOrBlank() && content != null) files.offer(path, content)
    }

    private fun addScopedFacts(obj: JsonObject, scopedFacts: LinkedHashMap<String, MutableList<FactEntity>>) {
        val scope = (obj["scope"] as? JsonPrimitive)?.contentOrNull ?: return
        val facts = obj["data"]?.let {
            json.decodeFromJsonElement(ListSerializer(FactEntity.serializer()), it)
        } ?: return
        scopedFacts.getOrPut(scope) { mutableListOf() }.addAll(facts)
    }

    private fun updateSettingsSnapshot(obj: JsonObject, buffers: NdJsonRestoreBuffers) {
        obj["data"]?.let {
            buffers.settings = json.decodeFromJsonElement(
                MapSerializer(String.serializer(), String.serializer()),
                it,
            )
            lastImportSummary = lastImportSummary?.copy(
                settingsKeys = buffers.settings.size,
                providersIncluded = buffers.settings.containsKey(KEY_PROVIDERS_SETTING),
                mcpServersIncluded = countPortableMcpServers(buffers.settings),
                mcpCredentialsOmitted = buffers.settings[
                    SettingsSnapshotPolicy.MCP_CREDENTIALS_OMITTED_KEY,
                ] == "true",
            )
        }
    }

    private fun parseNdJsonMeta(
        firstLine: String?,
        allowEmptyBackup: Boolean,
        typeToMetaKey: Map<String, String>,
    ): Map<String, Int> {
        if (firstLine.isNullOrBlank()) {
            throw IllegalArgumentException("备份文件为空,已拒绝导入")
        }
        return resultOf {
            val obj = json.decodeFromString(JsonObject.serializer(), firstLine)
            val type = obj["type"]?.let { (it as? JsonPrimitive)?.content }
            require(type == "meta") { "NDJSON 备份缺少 meta 首行,已拒绝导入" }
            val expectedCounts = backupDeclaredCounts(obj, typeToMetaKey.values.toSet())
            if (!allowEmptyBackup && expectedCounts.values.none { it > 0 }) {
                throw IllegalArgumentException("空备份文件(meta 无任何数据),已拒绝导入")
            }
            lastImportSummary = expectedCounts.toBackupImportSummary()
            expectedCounts
        }.onError { msg, t ->
            throw IllegalArgumentException(t?.message ?: msg)
        }.getOrThrow()
    }

    private suspend fun applyNdJsonRecords(
        lines: Sequence<String>,
        allowEmptyBackup: Boolean,
        stagedFiles: BackupStreamFiles.Staging,
    ): Pair<Int, Int> {
        lastImportSummary = null
        // v1.0.74 fix: 空备份保护 — 云端路径有"0 会话 0 消息拒绝恢复",本地路径没有,
        // 误选空/损坏文件会先清空全部表。先读 meta 行校验再决定是否继续。
        val lineIter = lines.iterator()
        val firstLine = if (lineIter.hasNext()) lineIter.next() else null
        val typeToMetaKey = ndjsonTypeToMetaKey
        val actualCounts = mutableMapOf<String, Int>()
        val expectedCounts = parseNdJsonMeta(firstLine, allowEmptyBackup, typeToMetaKey)
        val firstLineValue = firstLine ?: error("备份文件为空,已拒绝导入")
        val remaining = sequenceOf(firstLineValue).plus(lineIter.asSequence())

        // 审计修复 (0.5): 清空 + 全部 MuseDb 插入包进同一个事务。
        // 原实现清空是独立事务、插入是分批独立事务,解析中途异常/取消会留下半空库
        // (对话与记忆全丢)。Room 嵌套 withTransaction 会 join 外层事务,
        // 任一分批失败 → 整个事务(含清空)回滚,数据保持导入前状态。
        // C-10: memoryDb / factDb 为独立数据库,无法与 MuseDb 跨库原子,
        // 故只在 MuseDb 事务成功后再于各自独立事务内统一"清空 + 插入",
        // 消除在 MuseDb 事务内提前提交 memory/fact 造成的跨库半状态及早前重复 flush。
        val restoreBuffers = NdJsonRestoreBuffers()
        val backlogRestoreAt = System.currentTimeMillis()
        val museImporter = NdJsonMuseImporter(backlogRestoreAt)
        try {
            restoreNdJsonMuseDb(
                remaining = remaining,
                expectedCounts = expectedCounts,
                actualCounts = actualCounts,
                typeToMetaKey = typeToMetaKey,
                stagedFiles = stagedFiles,
                buffers = restoreBuffers,
                importer = museImporter,
            )

            // C-10: memory/fact 依赖独立数据库,无法与 MuseDb 跨库原子。
            // 只在 MuseDb 事务成功(走到这里)后,各自在单一事务内"先清空旧数据再插入新数据",
            // 避免旧实现"插入→再清空→缓冲已空无法二次插入"导致的 memory/fact 数据丢失,
            // 也消除了在 MuseDb 事务内提前 flush 造成的提前提交。
            // 取舍:memory/fact 记录全部暂存内存后一次性落库,可接受——
            // 其数据量远小于 messages,且换来了正确的先后顺序与一致的提交边界。
            memoryDb.withTransaction {
                memoryDb.sessionSummaryDao().deleteAll()
                memoryDb.contextCheckpointDao().deleteAll()
                memoryDb.dailyStateDao().deleteAll()
                memoryDb.compiledSectionDao().deleteAll()
                memoryDb.scopedCompiledSectionDao().deleteAll()
                restoreBuffers.summary.forEach { memoryDb.sessionSummaryDao().upsert(it) }
                restoreBuffers.contextCheckpoint.forEach { memoryDb.contextCheckpointDao().upsert(it) }
                restoreBuffers.daily.forEach { memoryDb.dailyStateDao().upsert(it) }
                restoreBuffers.compiled.forEach { memoryDb.compiledSectionDao().upsert(it) }
                restoreBuffers.scopedCompiled.forEach { memoryDb.scopedCompiledSectionDao().upsert(it) }
            }
            factDb.withTransaction {
                factDb.factDao().deleteAll()
                if (restoreBuffers.facts.isNotEmpty()) {
                    factDb.factDao().insertAll(restoreBuffers.facts.map { it.copy(id = 0) })
                }
            }
            replaceScopedFacts(restoreBuffers.scopedFacts)
            // 恢复设置快照
            if (restoreBuffers.settings.isNotEmpty()) {
                settings.restoreSettingsSnapshot(
                    rewritePrivateSettingReferences(restoreBuffers.settings),
                    includeSecrets = SettingsSnapshotPolicy.providerSecretsIncluded(restoreBuffers.settings),
                )
            }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("BackupService", "流式导入失败,已回滚: ${e.message}", e)
            throw e
        }
        // v1.0.74 fix: 直插 messages 绕过 FTS 同步,启动时 ensureFtsIndexConsistent 的计数启发式
        // (消息数恰好相同)会跳过 rebuild,搜索索引停留在导入前。导入完成显式重建。
        // FTS 是恢复结果的一部分；失败必须向外传播，触发持久化 recovery point 回滚，
        // 不能像普通派生索引刷新那样只记日志后继续宣称恢复成功。
        sessionRepository.rebuildFtsIndex()
        invalidateRagAfterRestore()

        // v4: 恢复文件型存储(白名单内,单个失败不阻塞)
        writeFileStores(restoreBuffers.fileStores.filterKeys { it != "workspace_session_mounts.json" })
        io.zer0.muse.workspace.WorkspaceSessionBindingStore(context).restoreSnapshot(
            restoreBuffers.fileStores["workspace_session_mounts.json"],
            db.sessionDao().observeAll().first().mapTo(mutableSetOf()) { it.id },
        )
        // v4.1: 恢复目录型文件(白名单 + 容量上限;写失败向上传播触发回滚)
        if (restoreBuffers.binaryFiles.stats.skippedFiles > 0) {
            Logger.w(
                "BackupService",
                "NDJSON 导入跳过了 ${restoreBuffers.binaryFiles.stats.skippedFiles} 个目录文件" +
                    "(${restoreBuffers.binaryFiles.stats.skippedBytes} 字节),恢复后的附件/头像可能不完整",
            )
        }
        if (restoreBuffers.binaryFiles.toMap().isNotEmpty()) writeBinaryFiles(restoreBuffers.binaryFiles.toMap())
        withContext(Dispatchers.IO) { stagedFiles.publish() }

        // 跳过项如实记账：用户看到附件变少时，这里能说清是"备份里没有"还是"被容量上限裁掉"。
        lastImportSummary = lastImportSummary?.copy(
            skippedFiles = restoreBuffers.binaryFiles.stats.skippedFiles,
            skippedMiniPhoneSessions = museImporter.skippedMiniPhoneSessions,
            skippedMiniPhoneMessages = museImporter.skippedMiniPhoneMessages,
        )

        Logger.i("BackupService", "流式导入完成: ${museImporter.sessionCount} 会话, ${museImporter.messageCount} 消息")
        return museImporter.sessionCount to museImporter.messageCount
    }

    /**
     * NDJSON 流式恢复的 MuseDb 表导入器。
     *
     * 将 40+ 张 MuseDb 表的清空、分批入库与尾部刷盘拆成独立挂起方法，
     * 避免单协程状态机超过 JVM 64KB 方法字节码上限，同时统一维护外键父子刷盘顺序。
     */
    private inner class NdJsonMuseImporter(private val backlogRestoreAt: Long) {
        var sessionCount = 0
        var messageCount = 0
        var knowledgeV2PortableBuf: io.zer0.muse.knowledge.backup.KnowledgePortableBackup? = null
        val sessionBuf = mutableListOf<SessionEntity>()
        val messageBuf = mutableListOf<MessageEntity>()

        // 旧小手机已下线:备份里残留的 isMiniPhone 会话不再作为普通会话恢复。
        // 过滤发生在写入前(不写库再删),其消息与其余外键子表也一并跳过,避免悬空外键。
        val skippedMiniPhoneSessionIds = mutableSetOf<String>()
        val skippedMiniPhoneMessageIds = mutableSetOf<String>()
        val skippedMiniPhoneTurnIds = mutableSetOf<String>()
        var skippedMiniPhoneSessions = 0
        var skippedMiniPhoneMessages = 0

        // v3: 扩展表 buffer
        val assistantBuf = mutableListOf<AssistantEntity>()
        val lorebookBuf = mutableListOf<LorebookEntity>()
        val skillBuf = mutableListOf<SkillEntity>()
        val artifactBuf = mutableListOf<ArtifactEntity>()
        val quickMsgBuf = mutableListOf<QuickMessageEntity>()
        val promptInjBuf = mutableListOf<PromptInjectionEntity>()
        val folderBuf = mutableListOf<FolderEntity>()
        val groupChatBuf = mutableListOf<GroupChatEntity>()
        val groupChatMsgBuf = mutableListOf<GroupChatMessageEntity>()
        val schedTaskBuf = mutableListOf<ScheduledTaskEntity>()
        val schedExecBuf = mutableListOf<ScheduledTaskExecutionEntity>()
        val knowDocBuf = mutableListOf<KnowledgeDocEntity>()
        val knowChunkBuf = mutableListOf<KnowledgeChunkEntity>()
        val experienceBuf = mutableListOf<ExperienceEntity>()
        val milestoneBuf = mutableListOf<MilestoneEntity>()
        val agentMsgBuf = mutableListOf<AgentMessageEntity>()

        // P0-10: 此前缺失的实体
        val quickNoteBuf = mutableListOf<io.zer0.muse.data.quicknote.QuickNoteEntity>()
        val worldBookBuf = mutableListOf<io.zer0.muse.worldbook.WorldBookEntryEntity>()
        val convEventBuf = mutableListOf<ConversationEventEntity>()
        val convTurnBuf = mutableListOf<ConversationTurnEntity>()
        val messagePartBuf = mutableListOf<MessagePartEntity>()
        val messageOutboxBuf = mutableListOf<MessageOutboxEntity>()
        val translateHistoryBuf = mutableListOf<TranslateHistoryEntity>()
        val knowledgeBaseBuf = mutableListOf<KnowledgeBaseEntity>()

        // AUD-20261011-NDJSON-FOLDERS: 知识库文件夹此前只有导出行、没有恢复分支,
        // 清空阶段 deleteAll 后无法回填(每次 NDJSON 恢复清空全部文件夹)。
        val knowledgeFolderBuf = mutableListOf<io.zer0.muse.data.knowledge.KnowledgeFolderEntity>()
        val subagentThreadBuf = mutableListOf<SubagentThreadEntity>()
        val toolRoundBuf = mutableListOf<ToolRoundEntity>()
        val sessionBranchHeadBuf = mutableListOf<SessionBranchHeadEntity>()
        val conversationCommandReceiptBuf =
            mutableListOf<io.zer0.muse.data.conversation.ConversationCommandReceiptEntity>()
        val conversationSelectionBuf =
            mutableListOf<io.zer0.muse.data.conversation.ConversationSelectionEntity>()
        val conversationDisplaySlotBuf =
            mutableListOf<io.zer0.muse.data.conversation.ConversationDisplaySlotEntity>()
        val groupChatMemoryBuf = mutableListOf<GroupChatMemoryEntity>()

        // v2.6.7 fix (AUDIT F1): 待办与角色关系的恢复缓冲区。
        val sessionTodoBuf = mutableListOf<io.zer0.muse.data.todo.SessionTodoEntity>()

        // v2.6.9: 主动消息三表恢复缓冲。
        val pendingThoughtBuf = mutableListOf<io.zer0.muse.data.proactive.PendingThoughtEntity>()
        val sessionTermBuf = mutableListOf<io.zer0.muse.data.terms.SessionTermEntity>()
        val proactiveOutcomeBuf = mutableListOf<io.zer0.muse.data.proactive.ProactiveOutcomeEntity>()
        val proactiveRelationBuf = mutableListOf<io.zer0.muse.data.proactive.ProactiveRelationEntity>()
        val sessionProactivePreferenceBuf =
            mutableListOf<io.zer0.muse.proactive.SessionProactivePreferenceEntity>()
        val assistantRelationshipBuf =
            mutableListOf<io.zer0.muse.data.relationship.AssistantRelationshipEntity>()

        // v2.6.8: 卡片实体恢复缓冲。
        val cardEntityBuf = mutableListOf<CardEntityRecord>()

        suspend fun clearAllTables() {
            clearConversationStateForRestore(db)
            db.assistantDao().deleteAll()
            db.lorebookDao().deleteAll()
            db.skillDao().deleteAll()
            db.artifactDao().deleteAll()
            db.quickMessageDao().deleteAll()
            db.promptInjectionDao().deleteAll()
            db.folderDao().deleteAll()
            db.groupChatMessageDao().deleteAll()
            db.groupChatDao().deleteAll()
            db.scheduledTaskExecutionDao().deleteAll()
            db.scheduledTaskDao().deleteAll()
            db.knowledgeChunkDao().deleteAll()
            db.knowledgeDocDao().deleteAll()
            db.experienceDao().deleteAll()
            db.milestoneDao().deleteAll()
            db.agentMessageDao().deleteAll()
            // P0-10: 此前缺失的实体
            db.quickNoteDao().deleteAll()
            db.worldBookDao().deleteAll()
            db.conversationEventDao().deleteAll()
            db.conversationTurnDao().deleteAll()
            db.conversationCommandReceiptDao().deleteAll()
            db.conversationSelectionDao().deleteAll()
            db.conversationDisplaySlotDao().deleteAll()
            db.messagePartDao().deleteAll()
            db.messageOutboxDao().deleteAll()
            db.translateHistoryDao().deleteAll()
            db.knowledgeBaseDao().deleteAll()
            db.knowledgeFolderDao().deleteAll()
            db.sessionTodoDao().deleteAll()
            db.pendingThoughtWriteDao().deleteAll()
            db.proactiveOutcomeDao().deleteAll()
            db.proactiveRelationDao().deleteAll()
            db.proactiveBacklogDao().deleteAll()
            db.proactiveBacklogScheduleDao().deleteAll()
            db.sessionProactivePreferenceDao().deleteAll()
            db.botRoutineDao().deleteAll()
            db.routineWorkflowRunDao().deleteAll()
            db.agentGoalDao().deleteAll()
            db.agentWatcherDao().deleteAll()
            db.remoteComputeNodeDao().deleteAll()
            // Media Studio 两张表也要清空：只导不恢复等于白备，只恢复不清空会与旧行混合。
            db.mediaGenDao().deleteAllAssets()
            db.mediaGenDao().deleteAllTasks()
            db.botMessageCardDao().deleteAll()
            db.botAnnotationDao().deleteAll()
            db.publicationOutboxDao().deleteAll()
            db.approvalRequestDao().deleteAll()
            db.botEventDao().deleteAll()
            db.taskStepDao().deleteAll()
            db.taskRunDao().deleteAll()
            db.botTaskDao().deleteAll()
            db.botBindingDao().deleteAll()
            db.sessionTermDao().deleteAll()
            db.assistantRelationshipDao().deleteAll()
            db.subagentThreadDao().deleteAll()
            db.toolRoundDao().deleteAll()
            db.sessionBranchHeadDao().deleteAll()
            db.groupChatMemoryDao().deleteAll()
            // v2.6.8: 卡片实体。
            db.cardEntityDao().deleteAll()
            // R9: 知识库 V2 真源清空(恢复前);旧表由既有 deleteAll 覆盖。
            db.knowledgeJobDao().deleteAllGenLexical()
            db.knowledgeJobDao().deleteAllGenChunks()
            db.knowledgeJobDao().deleteAllGenerations()
            db.knowledgeJobDao().deleteAllActiveGenerations()
            db.knowledgeJobDao().deleteAllJobItems()
            db.knowledgeJobDao().deleteAllJobs()
            db.knowledgeV2Dao().deleteAllRevisions()
            db.knowledgeV2Dao().deleteAllDocs()
            db.knowledgeV2Dao().deleteAllEpochs()
            db.knowledgeV2Dao().deleteAllLeases()
            db.knowledgeFolderV2Dao().deleteAllFolders()
            db.knowledgeFolderV2Dao().deleteAllBindings()
        }

        // 流式分批按外键依赖顺序先落父表再落子表：
        // sessions -> messages -> message_parts；sessions -> conversation_turns -> tool_rounds；
        // 以及其余直接引用 sessions(id) 的子表。若父表未满 IMPORT_BATCH 仍滞留内存，
        // 子表先满批落库会触发 SQLITE_CONSTRAINT_FOREIGNKEY。
        private suspend fun flushSessionsIfNeeded() {
            if (sessionBuf.isNotEmpty()) {
                sessionCount += sessionBuf.size
                flushBatch(sessionBuf) { batch -> db.withTransaction { batch.forEach { db.sessionDao().insert(it) } } }
            }
        }

        private suspend fun flushMessagesIfNeeded() {
            flushSessionsIfNeeded()
            if (messageBuf.isNotEmpty()) {
                messageCount += messageBuf.size
                flushBatch(messageBuf) { batch -> db.withTransaction { batch.forEach { db.messageDao().upsert(it) } } }
            }
        }

        private suspend fun flushConversationTurnsIfNeeded() {
            flushSessionsIfNeeded()
            if (convTurnBuf.isNotEmpty()) {
                flushBatch(convTurnBuf) { batch ->
                    db.withTransaction {
                        batch.forEach { db.conversationTurnDao().upsert(it) }
                    }
                }
            }
        }

        suspend fun ingestRecord(type: String, obj: JsonObject) {
            if (ingestPrimaryRecord(type, obj)) return
            ingestExtendedRecord(type, obj)
        }

        private suspend fun ingestPrimaryRecord(type: String, obj: JsonObject): Boolean {
            when (type) {
                "session" -> obj["data"]?.let {
                    val session = json.decodeFromJsonElement(SessionEntity.serializer(), it)
                    if (session.isMiniPhone) {
                        skippedMiniPhoneSessionIds += session.id
                        skippedMiniPhoneSessions += 1
                    } else {
                        // v2.x 导入预热:恢复的会话首轮以全量历史构建上下文一次
                        sessionBuf.add(session.copy(warmupPending = true))
                        if (sessionBuf.size >= IMPORT_BATCH) flushSessionsIfNeeded()
                    }
                }
                "message" -> obj["data"]?.let {
                    val message = json.decodeFromJsonElement(MessageEntity.serializer(), it)
                    if (message.sessionId in skippedMiniPhoneSessionIds) {
                        skippedMiniPhoneMessageIds += message.id
                        skippedMiniPhoneMessages += 1
                        return@let
                    }
                    messageBuf.add(rebaseMessageAssets(message))
                    if (messageBuf.size >= IMPORT_BATCH) flushMessagesIfNeeded()
                }
                else -> return ingestPrimaryExtension(type, obj)
            }
            return true
        }

        private suspend fun ingestPrimaryExtension(type: String, obj: JsonObject): Boolean {
            if (ingestPrimaryBase(type, obj)) return true
            return ingestPrimaryKnowledge(type, obj)
        }

        private suspend fun ingestPrimaryBase(type: String, obj: JsonObject): Boolean {
            when (type) {
                "assistant" -> obj["data"]?.let {
                    val assistant = json.decodeFromJsonElement(AssistantEntity.serializer(), it)
                    assistantBuf.add(
                        assistant.copy(
                            avatarImageUrl = BackupBinaryFiles.rebasePrivateFileReference(
                                assistant.avatarImageUrl,
                                context.filesDir,
                                context.packageName,
                            ),
                        ),
                    )
                    if (assistantBuf.size >= IMPORT_BATCH) {
                        flushBatch(
                            assistantBuf,
                        ) { batch -> db.withTransaction { db.assistantDao().insertAll(batch) } }
                    }
                }
                "lorebook" -> obj["data"]?.let {
                    lorebookBuf.add(json.decodeFromJsonElement(LorebookEntity.serializer(), it))
                    if (lorebookBuf.size >= IMPORT_BATCH) {
                        flushBatch(
                            lorebookBuf,
                        ) { batch -> db.withTransaction { db.lorebookDao().insertAll(batch) } }
                    }
                }
                "skill" -> obj["data"]?.let {
                    skillBuf.add(json.decodeFromJsonElement(SkillEntity.serializer(), it))
                    if (skillBuf.size >= IMPORT_BATCH) {
                        flushBatch(
                            skillBuf,
                        ) { batch -> db.withTransaction { batch.forEach { db.skillDao().upsert(it) } } }
                    }
                }
                "artifact" -> obj["data"]?.let {
                    val artifact = json.decodeFromJsonElement(ArtifactEntity.serializer(), it)
                    if (artifact.sessionId in skippedMiniPhoneSessionIds) return@let
                    artifactBuf.add(artifact.copy(content = rebasePrivatePath(artifact.content)))
                    if (artifactBuf.size >= IMPORT_BATCH) {
                        flushSessionsIfNeeded()
                        flushBatch(artifactBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.artifactDao().upsert(it) }
                            }
                        }
                    }
                }
                "quickMessage" -> obj["data"]?.let {
                    quickMsgBuf.add(json.decodeFromJsonElement(QuickMessageEntity.serializer(), it))
                    if (quickMsgBuf.size >= IMPORT_BATCH) {
                        flushBatch(
                            quickMsgBuf,
                        ) { batch -> db.withTransaction { db.quickMessageDao().insertAll(batch) } }
                    }
                }
                "promptInjection" -> obj["data"]?.let {
                    promptInjBuf.add(json.decodeFromJsonElement(PromptInjectionEntity.serializer(), it))
                    if (promptInjBuf.size >= IMPORT_BATCH) {
                        flushBatch(
                            promptInjBuf,
                        ) { batch -> db.withTransaction { db.promptInjectionDao().insertAll(batch) } }
                    }
                }
                "folder" -> obj["data"]?.let {
                    folderBuf.add(json.decodeFromJsonElement(FolderEntity.serializer(), it))
                    if (folderBuf.size >= IMPORT_BATCH) {
                        flushBatch(
                            folderBuf,
                        ) { batch -> db.withTransaction { batch.forEach { db.folderDao().insert(it) } } }
                    }
                }
                "groupChat" -> obj["data"]?.let {
                    groupChatBuf.add(json.decodeFromJsonElement(GroupChatEntity.serializer(), it))
                    if (groupChatBuf.size >= IMPORT_BATCH) {
                        flushBatch(groupChatBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.groupChatDao().upsert(it) }
                            }
                        }
                    }
                }
                "groupChatMessage" -> obj["data"]?.let {
                    groupChatMsgBuf.add(rebaseGroupMessageAssets(json.decodeFromJsonElement(GroupChatMessageEntity.serializer(), it)))
                    if (groupChatMsgBuf.size >= IMPORT_BATCH) {
                        flushBatch(groupChatMsgBuf) { batch ->
                            db.withTransaction {
                                db.groupChatMessageDao().insertAll(batch)
                            }
                        }
                    }
                }
                else -> return false
            }
            return true
        }

        private suspend fun ingestPrimaryKnowledge(type: String, obj: JsonObject): Boolean {
            when (type) {
                "scheduledTask" -> obj["data"]?.let {
                    schedTaskBuf.add(json.decodeFromJsonElement(ScheduledTaskEntity.serializer(), it))
                    if (schedTaskBuf.size >= IMPORT_BATCH) {
                        flushBatch(schedTaskBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.scheduledTaskDao().upsert(it) }
                            }
                        }
                    }
                }
                "scheduledTaskExecution" -> obj["data"]?.let {
                    schedExecBuf.add(json.decodeFromJsonElement(ScheduledTaskExecutionEntity.serializer(), it))
                    if (schedExecBuf.size >= IMPORT_BATCH) {
                        flushBatch(schedExecBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.scheduledTaskExecutionDao().insert(it) }
                            }
                        }
                    }
                }
                "knowledgeDoc" -> obj["data"]?.let {
                    knowDocBuf.add(json.decodeFromJsonElement(KnowledgeDocEntity.serializer(), it))
                    if (knowDocBuf.size >= IMPORT_BATCH) {
                        flushBatch(knowDocBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.knowledgeDocDao().upsert(it) }
                            }
                        }
                    }
                }
                "knowledgeChunk" -> obj["data"]?.let {
                    knowChunkBuf.add(json.decodeFromJsonElement(KnowledgeChunkEntity.serializer(), it))
                    if (knowChunkBuf.size >= IMPORT_BATCH) {
                        flushBatch(
                            knowChunkBuf,
                        ) { batch -> db.withTransaction { db.knowledgeChunkDao().insertAll(batch) } }
                    }
                }
                "knowledgeV2Portable" -> obj["data"]?.let {
                    knowledgeV2PortableBuf = json.decodeFromJsonElement(
                        io.zer0.muse.knowledge.backup.KnowledgePortableBackup.serializer(),
                        it,
                    )
                }
                "experience" -> obj["data"]?.let {
                    experienceBuf.add(json.decodeFromJsonElement(ExperienceEntity.serializer(), it))
                    if (experienceBuf.size >= IMPORT_BATCH) {
                        flushBatch(experienceBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.experienceDao().upsert(it) }
                            }
                        }
                    }
                }
                "milestone" -> obj["data"]?.let {
                    milestoneBuf.add(json.decodeFromJsonElement(MilestoneEntity.serializer(), it))
                    if (milestoneBuf.size >= IMPORT_BATCH) {
                        flushBatch(milestoneBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.milestoneDao().upsert(it) }
                            }
                        }
                    }
                }
                "agentMessage" -> obj["data"]?.let {
                    agentMsgBuf.add(json.decodeFromJsonElement(AgentMessageEntity.serializer(), it))
                    if (agentMsgBuf.size >= IMPORT_BATCH) {
                        flushBatch(agentMsgBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.agentMessageDao().upsert(it) }
                            }
                        }
                    }
                }
                else -> return false
            }
            return true
        }

        private suspend fun ingestExtendedRecord(type: String, obj: JsonObject) {
            if (ingestExtendedConversation(type, obj)) return
            if (ingestExtendedKnowledge(type, obj)) return
            if (ingestExtendedProactive(type, obj)) return
            ingestExtendedTail(type, obj)
        }

        private suspend fun ingestExtendedConversation(type: String, obj: JsonObject): Boolean {
            when (type) {
                "quickNote" -> obj["data"]?.let {
                    quickNoteBuf.add(json.decodeFromJsonElement(io.zer0.muse.data.quicknote.QuickNoteEntity.serializer(), it))
                    if (quickNoteBuf.size >= IMPORT_BATCH) {
                        flushBatch(quickNoteBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.quickNoteDao().upsert(it) }
                            }
                        }
                    }
                }
                "worldBookEntry" -> obj["data"]?.let {
                    worldBookBuf.add(json.decodeFromJsonElement(io.zer0.muse.worldbook.WorldBookEntryEntity.serializer(), it))
                    if (worldBookBuf.size >= IMPORT_BATCH) {
                        flushBatch(worldBookBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.worldBookDao().upsert(it) }
                            }
                        }
                    }
                }
                "conversationEvent" -> obj["data"]?.let {
                    val event = json.decodeFromJsonElement(ConversationEventEntity.serializer(), it)
                    if (event.sessionId in skippedMiniPhoneSessionIds) return@let
                    convEventBuf.add(event)
                    if (convEventBuf.size >= IMPORT_BATCH) {
                        flushSessionsIfNeeded()
                        flushBatch(convEventBuf) { batch ->
                            db.withTransaction {
                                db.conversationEventDao().insertAll(batch)
                            }
                        }
                    }
                }
                "conversationTurn" -> obj["data"]?.let {
                    val turn = json.decodeFromJsonElement(ConversationTurnEntity.serializer(), it)
                    if (turn.sessionId in skippedMiniPhoneSessionIds) {
                        skippedMiniPhoneTurnIds += turn.turnId
                        return@let
                    }
                    convTurnBuf.add(turn)
                    if (convTurnBuf.size >= IMPORT_BATCH) {
                        flushConversationTurnsIfNeeded()
                    }
                }
                "conversationCommandReceipt" -> obj["data"]?.let {
                    conversationCommandReceiptBuf.add(
                        json.decodeFromJsonElement(
                            io.zer0.muse.data.conversation.ConversationCommandReceiptEntity.serializer(),
                            it,
                        ),
                    )
                    if (conversationCommandReceiptBuf.size >= IMPORT_BATCH) {
                        flushBatch(conversationCommandReceiptBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.conversationCommandReceiptDao().insert(it) }
                            }
                        }
                    }
                }
                "conversationSelection" -> obj["data"]?.let {
                    conversationSelectionBuf.add(
                        json.decodeFromJsonElement(
                            io.zer0.muse.data.conversation.ConversationSelectionEntity.serializer(),
                            it,
                        ),
                    )
                    if (conversationSelectionBuf.size >= IMPORT_BATCH) {
                        flushBatch(conversationSelectionBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.conversationSelectionDao().insert(it) }
                            }
                        }
                    }
                }
                else -> return false
            }
            return true
        }

        private suspend fun ingestExtendedKnowledge(type: String, obj: JsonObject): Boolean {
            when (type) {
                "conversationDisplaySlot" -> obj["data"]?.let {
                    val slot = json.decodeFromJsonElement(
                        io.zer0.muse.data.conversation.ConversationDisplaySlotEntity.serializer(),
                        it,
                    )
                    if (slot.sessionId in skippedMiniPhoneSessionIds) return@let
                    conversationDisplaySlotBuf.add(slot)
                    if (conversationDisplaySlotBuf.size >= IMPORT_BATCH) {
                        flushSessionsIfNeeded()
                        flushBatch(conversationDisplaySlotBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.conversationDisplaySlotDao().upsert(it) }
                            }
                        }
                    }
                }
                "messagePart" -> obj["data"]?.let {
                    val part = json.decodeFromJsonElement(MessagePartEntity.serializer(), it)
                    if (part.messageId in skippedMiniPhoneMessageIds) return@let
                    messagePartBuf.add(part)
                    if (messagePartBuf.size >= IMPORT_BATCH) {
                        flushMessagesIfNeeded()
                        flushBatch(
                            messagePartBuf,
                        ) { batch -> db.withTransaction { db.messagePartDao().upsertAll(batch) } }
                    }
                }
                "messageOutbox" -> obj["data"]?.let {
                    val outbox = json.decodeFromJsonElement(MessageOutboxEntity.serializer(), it)
                    if (outbox.sessionId in skippedMiniPhoneSessionIds) return@let
                    messageOutboxBuf.add(outbox)
                    if (messageOutboxBuf.size >= IMPORT_BATCH) {
                        flushSessionsIfNeeded()
                        flushBatch(messageOutboxBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.messageOutboxDao().upsert(it) }
                            }
                        }
                    }
                }
                "translateHistory" -> obj["data"]?.let {
                    translateHistoryBuf.add(json.decodeFromJsonElement(TranslateHistoryEntity.serializer(), it))
                    if (translateHistoryBuf.size >= IMPORT_BATCH) {
                        flushBatch(translateHistoryBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.translateHistoryDao().insert(it) }
                            }
                        }
                    }
                }
                "knowledgeBase" -> obj["data"]?.let {
                    knowledgeBaseBuf.add(json.decodeFromJsonElement(KnowledgeBaseEntity.serializer(), it))
                    if (knowledgeBaseBuf.size >= IMPORT_BATCH) {
                        flushBatch(knowledgeBaseBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.knowledgeBaseDao().upsert(it) }
                            }
                        }
                    }
                }
                // AUD-20261011-NDJSON-FOLDERS: 与导出侧 writeTypedLines("knowledgeFolder") 对应,
                // 先于 knowledgeDoc/knowledgeChunk flush,保证外键/关联语义与导出顺序一致。
                "knowledgeFolder" -> obj["data"]?.let {
                    knowledgeFolderBuf.add(
                        json.decodeFromJsonElement(
                            io.zer0.muse.data.knowledge.KnowledgeFolderEntity.serializer(),
                            it,
                        ),
                    )
                    if (knowledgeFolderBuf.size >= IMPORT_BATCH) {
                        flushBatch(knowledgeFolderBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.knowledgeFolderDao().upsert(it) }
                            }
                        }
                    }
                }
                else -> return false
            }
            return true
        }

        private suspend fun ingestExtendedProactive(type: String, obj: JsonObject): Boolean {
            when (type) {
                "subagentThread" -> obj["data"]?.let {
                    subagentThreadBuf.add(json.decodeFromJsonElement(SubagentThreadEntity.serializer(), it))
                    if (subagentThreadBuf.size >= IMPORT_BATCH) {
                        flushBatch(subagentThreadBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.subagentThreadDao().upsert(it) }
                            }
                        }
                    }
                }
                "toolRound" -> obj["data"]?.let {
                    val toolRound = json.decodeFromJsonElement(ToolRoundEntity.serializer(), it)
                    if (toolRound.turnId in skippedMiniPhoneTurnIds) return@let
                    toolRoundBuf.add(toolRound)
                    if (toolRoundBuf.size >= IMPORT_BATCH) {
                        flushConversationTurnsIfNeeded()
                        flushBatch(
                            toolRoundBuf,
                        ) { batch -> db.withTransaction { db.toolRoundDao().upsertAll(batch) } }
                    }
                }
                "sessionBranchHead" -> obj["data"]?.let {
                    val head = json.decodeFromJsonElement(SessionBranchHeadEntity.serializer(), it)
                    if (head.sessionId in skippedMiniPhoneSessionIds) return@let
                    sessionBranchHeadBuf.add(head)
                    if (sessionBranchHeadBuf.size >= IMPORT_BATCH) {
                        flushSessionsIfNeeded()
                        flushBatch(sessionBranchHeadBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.sessionBranchHeadDao().upsert(it) }
                            }
                        }
                    }
                }
                // v2.6.7 fix (AUDIT F1): 恢复待办与角色关系。
                // 清空阶段已 deleteAll，此处必须回填，否则导出内容被丢弃。
                "sessionTodo" -> obj["data"]?.let {
                    sessionTodoBuf.add(
                        json.decodeFromJsonElement(
                            io.zer0.muse.data.todo.SessionTodoEntity.serializer(),
                            it,
                        ),
                    )
                    if (sessionTodoBuf.size >= IMPORT_BATCH) {
                        flushBatch(sessionTodoBuf) { batch ->
                            db.withTransaction { batch.forEach { db.sessionTodoDao().upsert(it) } }
                        }
                    }
                }
                "sessionTerm" -> obj["data"]?.let {
                    sessionTermBuf.add(
                        json.decodeFromJsonElement(
                            io.zer0.muse.data.terms.SessionTermEntity.serializer(),
                            it,
                        ),
                    )
                    if (sessionTermBuf.size >= IMPORT_BATCH) {
                        flushBatch(sessionTermBuf) { batch ->
                            db.withTransaction { batch.forEach { db.sessionTermDao().upsert(it) } }
                        }
                    }
                }
                "pendingThought" -> obj["data"]?.let {
                    pendingThoughtBuf.add(
                        json.decodeFromJsonElement(
                            io.zer0.muse.data.proactive.PendingThoughtEntity.serializer(),
                            it,
                        ),
                    )
                    if (pendingThoughtBuf.size >= IMPORT_BATCH) {
                        flushBatch(pendingThoughtBuf) { batch ->
                            db.withTransaction { batch.forEach { db.pendingThoughtDao().upsert(it) } }
                        }
                    }
                }
                else -> return false
            }
            return true
        }

        private suspend fun ingestExtendedTail(type: String, obj: JsonObject) {
            when (type) {
                "proactiveOutcome" -> obj["data"]?.let {
                    proactiveOutcomeBuf.add(
                        json.decodeFromJsonElement(
                            io.zer0.muse.data.proactive.ProactiveOutcomeEntity.serializer(),
                            it,
                        ),
                    )
                    if (proactiveOutcomeBuf.size >= IMPORT_BATCH) {
                        flushBatch(proactiveOutcomeBuf) { batch ->
                            db.withTransaction { batch.forEach { db.proactiveOutcomeDao().upsert(it) } }
                        }
                    }
                }
                "proactiveRelation" -> obj["data"]?.let {
                    proactiveRelationBuf.add(
                        json.decodeFromJsonElement(
                            io.zer0.muse.data.proactive.ProactiveRelationEntity.serializer(),
                            it,
                        ),
                    )
                    if (proactiveRelationBuf.size >= IMPORT_BATCH) {
                        flushBatch(proactiveRelationBuf) { batch ->
                            db.withTransaction { batch.forEach { db.proactiveRelationDao().upsert(it) } }
                        }
                    }
                }
                "sessionProactivePreference" -> obj["data"]?.let {
                    val pref = json.decodeFromJsonElement(
                        io.zer0.muse.proactive.SessionProactivePreferenceEntity.serializer(),
                        it,
                    )
                    if (pref.sessionId in skippedMiniPhoneSessionIds) return@let
                    sessionProactivePreferenceBuf.add(pref)
                    if (sessionProactivePreferenceBuf.size >= IMPORT_BATCH) {
                        flushSessionsIfNeeded()
                        flushBatch(sessionProactivePreferenceBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.sessionProactivePreferenceDao().upsert(it) }
                            }
                        }
                    }
                }
                "assistantRelationship" -> obj["data"]?.let {
                    assistantRelationshipBuf.add(
                        json.decodeFromJsonElement(
                            io.zer0.muse.data.relationship.AssistantRelationshipEntity.serializer(),
                            it,
                        ),
                    )
                    if (assistantRelationshipBuf.size >= IMPORT_BATCH) {
                        flushBatch(assistantRelationshipBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.assistantRelationshipDao().upsert(it) }
                            }
                        }
                    }
                }
                "groupChatMemory" -> obj["data"]?.let {
                    groupChatMemoryBuf.add(json.decodeFromJsonElement(GroupChatMemoryEntity.serializer(), it))
                    if (groupChatMemoryBuf.size >= IMPORT_BATCH) {
                        flushBatch(groupChatMemoryBuf) { batch ->
                            db.withTransaction {
                                batch.forEach { db.groupChatMemoryDao().insert(it) }
                            }
                        }
                    }
                }
                // v2.6.8: 卡片实体。停靠槽位有唯一索引，分批 flush 时要先校验重复，
                // 否则会在 SQLite 层抛 "UNIQUE constraint failed"，排障看不出是备份数据坏了。
                "cardEntity" -> obj["data"]?.let {
                    cardEntityBuf.add(json.decodeFromJsonElement(CardEntityRecord.serializer(), it))
                    if (cardEntityBuf.size >= IMPORT_BATCH) {
                        flushBatch(cardEntityBuf) { batch ->
                            db.withTransaction { db.appendCardEntities(batch) }
                        }
                    }
                }
                else -> obj["data"]?.let { data ->
                    restoreSupplementalMuseRecord(type, data, backlogRestoreAt)
                }
            }
        }

        fun logSkippedMiniPhoneSummary() {
            // 跳过不是静默行为:旧小手机会话被丢弃时要留下痕迹
            if (skippedMiniPhoneSessions > 0) {
                Logger.w(
                    "BackupService",
                    "跳过 $skippedMiniPhoneSessions 条旧小手机会话及其 $skippedMiniPhoneMessages 条消息" +
                        "（该功能已下线，不再作为普通会话恢复）",
                )
            }
        }

        suspend fun flushAllRemaining() {
            flushCoreRemaining()
            flushExtendedRemaining()
            restoreKnowledgeV2Portable()
        }

        private suspend fun flushCoreRemaining() {
            flushSessionsIfNeeded()
            flushMessagesIfNeeded()
            // v3: flush 扩展表
            flushBatch(assistantBuf) { batch -> db.withTransaction { db.assistantDao().insertAll(batch) } }
            flushBatch(lorebookBuf) { batch -> db.withTransaction { db.lorebookDao().insertAll(batch) } }
            flushBatch(skillBuf) { batch -> db.withTransaction { batch.forEach { db.skillDao().upsert(it) } } }
            flushBatch(artifactBuf) { batch -> db.withTransaction { batch.forEach { db.artifactDao().upsert(it) } } }
            flushBatch(quickMsgBuf) { batch -> db.withTransaction { db.quickMessageDao().insertAll(batch) } }
            flushBatch(promptInjBuf) { batch -> db.withTransaction { db.promptInjectionDao().insertAll(batch) } }
            flushBatch(folderBuf) { batch -> db.withTransaction { batch.forEach { db.folderDao().insert(it) } } }
            flushBatch(groupChatBuf) { batch -> db.withTransaction { batch.forEach { db.groupChatDao().upsert(it) } } }
            flushBatch(groupChatMsgBuf) { batch -> db.withTransaction { db.groupChatMessageDao().insertAll(batch) } }
            flushBatch(schedTaskBuf) { batch -> db.withTransaction { batch.forEach { db.scheduledTaskDao().upsert(it) } } }
            flushBatch(schedExecBuf) { batch -> db.withTransaction { batch.forEach { db.scheduledTaskExecutionDao().insert(it) } } }
            flushBatch(knowDocBuf) { batch -> db.withTransaction { batch.forEach { db.knowledgeDocDao().upsert(it) } } }
            flushBatch(knowChunkBuf) { batch -> db.withTransaction { db.knowledgeChunkDao().insertAll(batch) } }
            flushBatch(experienceBuf) { batch -> db.withTransaction { batch.forEach { db.experienceDao().upsert(it) } } }
            flushBatch(milestoneBuf) { batch -> db.withTransaction { batch.forEach { db.milestoneDao().upsert(it) } } }
            flushBatch(agentMsgBuf) { batch -> db.withTransaction { batch.forEach { db.agentMessageDao().upsert(it) } } }
        }

        private suspend fun flushExtendedRemaining() {
            flushConversationTail()
            flushStateTail()
            flushProactiveTail()
        }

        private suspend fun flushConversationTail() {
            // P0-10: 此前缺失的实体
            flushBatch(quickNoteBuf) { batch -> db.withTransaction { batch.forEach { db.quickNoteDao().upsert(it) } } }
            flushBatch(worldBookBuf) { batch -> db.withTransaction { batch.forEach { db.worldBookDao().upsert(it) } } }
            flushBatch(convEventBuf) { batch -> db.withTransaction { db.conversationEventDao().insertAll(batch) } }
            flushConversationTurnsIfNeeded()
            flushBatch(messagePartBuf) { batch -> db.withTransaction { db.messagePartDao().upsertAll(batch) } }
            flushBatch(messageOutboxBuf) { batch -> db.withTransaction { batch.forEach { db.messageOutboxDao().upsert(it) } } }
            flushBatch(translateHistoryBuf) { batch -> db.withTransaction { batch.forEach { db.translateHistoryDao().insert(it) } } }
            flushBatch(knowledgeBaseBuf) { batch -> db.withTransaction { batch.forEach { db.knowledgeBaseDao().upsert(it) } } }
            // AUD-20261011-NDJSON-FOLDERS: 剩余缓冲 flush(与知识库同组,事务内落库)
            flushBatch(knowledgeFolderBuf) { batch ->
                db.withTransaction { batch.forEach { db.knowledgeFolderDao().upsert(it) } }
            }
            flushBatch(subagentThreadBuf) { batch -> db.withTransaction { batch.forEach { db.subagentThreadDao().upsert(it) } } }
            flushBatch(toolRoundBuf) { batch -> db.withTransaction { db.toolRoundDao().upsertAll(batch) } }
            flushBatch(sessionBranchHeadBuf) { batch -> db.withTransaction { batch.forEach { db.sessionBranchHeadDao().upsert(it) } } }
        }

        private suspend fun flushStateTail() {
            flushBatch(conversationCommandReceiptBuf) { batch ->
                db.withTransaction { batch.forEach { db.conversationCommandReceiptDao().insert(it) } }
            }
            flushBatch(conversationSelectionBuf) { batch ->
                db.withTransaction { batch.forEach { db.conversationSelectionDao().insert(it) } }
            }
            flushBatch(conversationDisplaySlotBuf) { batch ->
                db.withTransaction { batch.forEach { db.conversationDisplaySlotDao().upsert(it) } }
            }
            flushBatch(groupChatMemoryBuf) { batch -> db.withTransaction { batch.forEach { db.groupChatMemoryDao().insert(it) } } }
            // v2.6.7 fix (AUDIT F1): 尾部 flush 待办与角色关系。
        }

        private suspend fun flushProactiveTail() {
            flushBatch(sessionTodoBuf) { batch -> db.withTransaction { batch.forEach { db.sessionTodoDao().upsert(it) } } }
            // v2.6.9: 主动消息三表尾部 flush。
            // v2.7.x(E2): 术语尾部 flush —— 分批读到的尾巴必须落库，否则末批术语会丢。
            flushBatch(sessionTermBuf) { batch -> db.withTransaction { batch.forEach { db.sessionTermDao().upsert(it) } } }
            flushBatch(pendingThoughtBuf) { batch ->
                db.withTransaction { batch.forEach { db.pendingThoughtDao().upsert(it) } }
            }
            flushBatch(proactiveOutcomeBuf) { batch ->
                db.withTransaction { batch.forEach { db.proactiveOutcomeDao().upsert(it) } }
            }
            flushBatch(proactiveRelationBuf) { batch ->
                db.withTransaction { batch.forEach { db.proactiveRelationDao().upsert(it) } }
            }
            flushBatch(sessionProactivePreferenceBuf) { batch ->
                db.withTransaction {
                    batch.forEach { db.sessionProactivePreferenceDao().upsert(it) }
                }
            }
            flushBatch(assistantRelationshipBuf) { batch ->
                db.withTransaction { batch.forEach { db.assistantRelationshipDao().upsert(it) } }
            }
            // v2.6.8: 卡片实体尾部 flush（停靠卡与未停靠卡同一顺序写回）。
            flushBatch(cardEntityBuf) { batch ->
                db.withTransaction { db.appendCardEntities(batch) }
            }
        }

        private suspend fun restoreKnowledgeV2Portable() {
            // R9: 恢复知识库 V2 便携备份(同一 MuseDb 事务;失败随整体回滚)。
            knowledgeV2PortableBuf?.let { portable ->
                val report = io.zer0.muse.knowledge.backup.KnowledgePortableBackupService(
                    v2Dao = db.knowledgeV2Dao(),
                    folderDao = db.knowledgeFolderV2Dao(),
                    jobDao = db.knowledgeJobDao(),
                ).restore(portable)
                check(report.success) { "知识库 V2 恢复失败: ${report.failureReason}" }
            }
        }
    }

    /**
     * 叠加导入：把 NDJSON 备份里的对话记录并入本机，不删除任何现有数据。
     *
     * 与覆盖导入的关键差别：
     * - 不清空任何表，也不碰助手/技能/知识库/自动化/设置/记忆；
     * - 每条会话与消息都换新 id（见 [BackupMergeImporter]），所以同一份备份
     *   导两次会得到两份副本，而不是互相覆盖；
     * - 不走 recovery journal：没有任何破坏性写点，失败只需整体事务回滚。
     */
    private suspend fun applyNdJsonMerge(lines: Sequence<String>): Pair<Int, Int> {
        lastImportSummary = null
        val importer = BackupMergeImporter(db)
        var sawMeta = false
        var sawAnyRecord = false
        for (line in lines) {
            if (line.isNotBlank()) {
                val obj = resultOf { json.decodeFromString(JsonObject.serializer(), line) }
                    .onError { msg, t ->
                        Logger.w("BackupService", "合并导入跳过无法解析的行: ${t?.message ?: msg}", t)
                    }
                    .getOrNull()
                val type = obj?.let { (it["type"] as? JsonPrimitive)?.contentOrNull }
                if (type == "meta") {
                    sawMeta = true
                } else if (type != null) {
                    sawAnyRecord = true
                    importer.ingest(type, obj)
                }
            }
        }
        require(sawMeta || sawAnyRecord) { "备份文件为空,已拒绝导入" }
        val result = importer.commit()
        if (result.first == 0) {
            // 备份里一条对话都没有（例如只有供应商配置的备份）：明确告知，不要假装成功。
            error(context.getString(R.string.settings_backup_merge_nothing_to_import))
        }
        lastImportSummary = BackupImportSummary(
            mode = BackupImportMode.MERGE,
            sessions = result.first,
            messages = result.second,
            skippedMiniPhoneSessions = importer.skippedRecords,
        )
        Logger.i("BackupService", "合并导入完成: ${result.first} 会话, ${result.second} 消息")
        return result
    }

    private suspend fun applyNdJsonStreamingWithImageCleanup(lines: Sequence<String>): Pair<Int, Int> {
        return restoreAndPruneMessageImages(
            imageStore = messageImageStore,
            restore = { applyNdJsonStreamingWithRecovery(lines) },
            readReferencedPaths = { readReferencedMessageImagePaths() },
        )
    }

    /**
     * NDJSON 导入的跨库恢复包装。
     *
     * NDJSON 正文不能复用单 JSON staging；这里先把当前状态以 NDJSON 流式写入
     * 持久化 recovery point，再执行目标导入。任一独立数据库或 FTS 步骤失败，
     * 都从该恢复点流式回滚。
     */
    private suspend fun applyNdJsonStreamingWithRecovery(lines: Sequence<String>): Pair<Int, Int> {
        val journalEntry = restoreJournal.begin(
            restoreId = "restore-${UUID.randomUUID()}",
            sourceHash = "ndjson-${UUID.randomUUID()}",
            backupVersion = NDJSON_BACKUP_VERSION,
            recoveryFormat = RestoreJournal.RecoveryFormat.NDJSON,
        )
        var currentJournal = journalEntry
        return try {
            currentJournal = restoreJournal.advance(currentJournal, RestoreJournal.Phase.STAGING)
            captureLocalRecoveryCredentials(currentJournal)
            restoreStagingStore.writeRecoveryNdJson(currentJournal) { writer ->
                writeNdJson(writer)
            }
            currentJournal = restoreJournal.advance(currentJournal, RestoreJournal.Phase.VALIDATING)
            currentJournal = restoreJournal.advance(currentJournal, RestoreJournal.Phase.COMMITTING)
            val result = applyNdJsonStreaming(lines)
            currentJournal = restoreJournal.advance(
                currentJournal,
                RestoreJournal.Phase.REBUILDING,
                completedStores = setOf(
                    RestoreJournal.Store.MUSE_DB,
                    RestoreJournal.Store.MEMORY_DB,
                    RestoreJournal.Store.FACT_DB,
                    RestoreJournal.Store.SETTINGS,
                    RestoreJournal.Store.FTS,
                ),
            )
            restoreJournal.complete(currentJournal)
            restoreStagingStore.cleanup(currentJournal)
            result
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            handleNdJsonRestoreFailure(currentJournal, e)
            throw e
        } catch (e: Exception) {
            handleNdJsonRestoreFailure(currentJournal, e)
            throw e
        }
    }

    private fun discardUncommittedRestore(entry: RestoreJournal.Entry): Boolean {
        if (entry.phase !in setOf(RestoreJournal.Phase.PREPARING, RestoreJournal.Phase.STAGING, RestoreJournal.Phase.VALIDATING)) {
            return false
        }
        restoreJournal.complete(entry)
        restoreStagingStore.cleanup(entry)
        return true
    }

    private suspend fun handleNdJsonRestoreFailure(entry: RestoreJournal.Entry, error: Throwable) {
        if (!discardUncommittedRestore(entry) && !rollbackNdJsonRestore(entry, error)) restoreJournal.fail(entry, error)
    }

    private suspend fun rollbackNdJsonRestore(entry: RestoreJournal.Entry, originalError: Throwable): Boolean =
        withContext(kotlinx.coroutines.NonCancellable) {
            try {
                Logger.w("BackupService", "NDJSON 恢复失败,回滚持久化恢复点: ${originalError.message}", originalError)
                var rollbackJournal = restoreJournal.advance(entry, RestoreJournal.Phase.ROLLING_BACK)
                restoreNdJsonRecoveryPoint(entry)
                rollbackJournal = restoreJournal.advance(
                    rollbackJournal,
                    RestoreJournal.Phase.REBUILDING,
                    completedStores = setOf(
                        RestoreJournal.Store.MUSE_DB,
                        RestoreJournal.Store.MEMORY_DB,
                        RestoreJournal.Store.FACT_DB,
                        RestoreJournal.Store.SETTINGS,
                        RestoreJournal.Store.FTS,
                    ),
                )
                restoreJournal.complete(rollbackJournal)
                restoreStagingStore.cleanup(rollbackJournal)
                true
            } catch (rollbackError: Exception) {
                Logger.e("BackupService", "NDJSON 恢复点回滚失败,保留账本和副本: ${rollbackError.message}", rollbackError)
                false
            }
        }

    private suspend fun captureLocalRecoveryCredentials(entry: RestoreJournal.Entry) {
        restoreStagingStore.writeRecoveryCredentials(
            entry,
            RestoreStagingStore.RecoveryCredentials(
                rawProviders = settings.rawProvidersForLocalRecovery()?.takeUnless(String::isEmpty),
                nodes = db.remoteComputeNodeDao().getAll().filter {
                    it.encryptedCredential.isNotEmpty() || it.encryptedNodeToken.isNotEmpty()
                },
            ),
        )
    }

    private suspend fun restoreLocalRecoveryCredentials(entry: RestoreJournal.Entry) {
        val credentials = restoreStagingStore.readRecoveryCredentials(entry) ?: return
        settings.restoreLocalProviders(credentials.rawProviders)
        if (credentials.nodes.isNotEmpty()) db.remoteComputeNodeDao().upsertAll(credentials.nodes)
    }

    private suspend fun restoreNdJsonRecoveryPoint(entry: RestoreJournal.Entry) {
        restoreStagingStore.readRecoveryNdJson(entry) { recoveryLines ->
            try {
                applyNdJsonStreaming(recoveryLines, allowEmptyBackup = true)
            } finally {
                restoreLocalRecoveryCredentials(entry)
            }
        }
    }

    private suspend fun applyJsonRecoveryPoint(entry: RestoreJournal.Entry, recovery: Backup) {
        try {
            applyBackupInternal(recovery)
        } finally {
            restoreLocalRecoveryCredentials(entry)
        }
    }

    /**
     * P0-10: 枚举磁盘上已存在的子助手分库文件 facts_<id>.db,返回 assistantId 列表。
     * 不含默认库 facts.db(其数据经 [factDb] 单独导出);-wal/-shm 附属文件一并排除。
     */
    private fun listScopedFactDbIds(): List<String> {
        val defaultDb = context.getDatabasePath(FACT_DB_FILE_NAME)
        val parent = defaultDb.parentFile ?: return emptyList()
        return parent.listFiles { f ->
            f.isFile && f.name.startsWith(SCOPED_FACT_DB_PREFIX) && f.name.endsWith(".db")
        }?.mapNotNull { f ->
            f.name.removePrefix(SCOPED_FACT_DB_PREFIX).removeSuffix(".db")
                .takeIf { it.isNotBlank() && it != "db" && it != "default" }
        }?.distinct() ?: emptyList()
    }

    /**
     * P0-10: 读取指定分库的全部事实(供导出)。
     * 分库独立于默认库,不参与 MuseDb 事务;读取后经 provider.release 释放缓存句柄,
     * 避免长期备份累积 fd(与删除助手时的释放语义一致)。
     */
    private suspend fun readScopedFacts(assistantId: String): List<FactEntity> {
        val db = factDbProvider.getFactDb(assistantId)
        return try {
            db.factDao().getAll()
        } finally {
            runCatching { factDbProvider.release(assistantId) }
        }
    }

    /**
     * P0-10: 将分库事实写入指定 assistantId 的 facts_<id>.db(恢复用)。
     * 先清空再插入(与默认库恢复语义一致),id 自增主键导入时重置为 0 由 DB 重新分配。
     */
    private suspend fun writeScopedFacts(assistantId: String, facts: List<FactEntity>) {
        val db = factDbProvider.getFactDb(assistantId)
        try {
            db.withTransaction {
                db.factDao().deleteAll()
                if (facts.isNotEmpty()) db.factDao().insertAll(facts.map { it.copy(id = 0) })
            }
        } finally {
            runCatching { factDbProvider.release(assistantId) }
        }
    }

    private suspend fun replaceScopedFacts(facts: Map<String, List<FactEntity>>) {
        val scopedIds = facts.keys.filterNot { it.isBlank() || it == "default" }
        require(scopedIds.none { '/' in it || '\\' in it || '\u0000' in it || it == "." || it == ".." }) {
            "Invalid assistant identifier in backup"
        }
        for (assistantId in (listScopedFactDbIds() + scopedIds).distinct()) {
            writeScopedFacts(assistantId, facts[assistantId].orEmpty())
        }
    }

    /**
     * 分批插入 helper:非空时执行插入并清空 buffer。
     */
    private suspend fun <T> flushBatch(buf: MutableList<T>, insert: suspend (List<T>) -> Unit) {
        if (buf.isEmpty()) return
        insert(buf.toList())
        buf.clear()
    }

    private suspend fun restoreSupplementalMuseRecord(type: String, data: JsonElement, now: Long) {
        if (restoreSupplementalCore(type, data, now)) return
        restoreSupplementalBot(type, data, now)
    }

    private suspend fun restoreSupplementalCore(type: String, data: JsonElement, now: Long): Boolean {
        when (type) {
            "remoteComputeNode" -> {
                val node = json.decodeFromJsonElement(RemoteComputeNodeEntity.serializer(), data)
                db.remoteComputeNodeDao().upsert(encryptRemoteComputeNodesForRestore(listOf(node)).single())
            }
            // Media Studio：行是无外键的独立用户资产，逐条 upsert 即可（表已在清空阶段 deleteAll）。
            "mediaGenTask" -> db.mediaGenDao().upsertTask(
                json.decodeFromJsonElement(io.zer0.muse.data.media.MediaGenTaskEntity.serializer(), data),
            )
            "mediaGenAsset" -> db.mediaGenDao().insertAssets(
                listOf(
                    rebaseMediaAsset(json.decodeFromJsonElement(io.zer0.muse.data.media.MediaGenAssetEntity.serializer(), data)),
                ),
            )
            "proactiveBacklogDispatch" -> {
                val source = json.decodeFromJsonElement(
                    io.zer0.muse.data.proactive.ProactiveBacklogDispatchEntity.serializer(),
                    data,
                )
                val wasClaimed = source.state == io.zer0.muse.data.proactive.BacklogDispatchState.CLAIMED
                val safe = if (wasClaimed) {
                    source.copy(
                        state = io.zer0.muse.data.proactive.BacklogDispatchState.READY,
                        claimToken = null,
                        claimUntil = null,
                        nextAttemptAt = maxOf(
                            source.nextAttemptAt,
                            now + io.zer0.muse.data.proactive.ProactiveBacklogRepository.DISPATCH_GAP_MS,
                        ),
                        updatedAt = now,
                    )
                } else {
                    source.copy(claimToken = null, claimUntil = null)
                }
                db.proactiveBacklogDao().upsertAll(listOf(safe))
                db.proactiveBacklogScheduleDao().deferUntil(safe.nextAttemptAt, now)
            }
            "proactiveBacklogSchedule" -> {
                val schedule = json.decodeFromJsonElement(
                    io.zer0.muse.data.proactive.ProactiveBacklogScheduleEntity.serializer(),
                    data,
                )
                db.proactiveBacklogScheduleDao().deferUntil(schedule.nextBacklogDispatchAt, now)
            }
            else -> return false
        }
        return true
    }

    private suspend fun restoreSupplementalBot(type: String, data: JsonElement, now: Long) {
        when (type) {
            "botBinding" -> db.botBindingDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.BotBindingEntity.serializer(), data),
            )
            "botTask" -> db.botTaskDao().upsert(
                normalizeBotTaskForRestore(
                    json.decodeFromJsonElement(io.zer0.muse.data.agentbot.BotTaskEntity.serializer(), data),
                    now,
                ),
            )
            "botTaskRun" -> db.taskRunDao().upsert(
                normalizeBotRunForRestore(
                    json.decodeFromJsonElement(io.zer0.muse.data.agentbot.TaskRunEntity.serializer(), data),
                    now,
                ),
            )
            "botTaskStep" -> db.taskStepDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.TaskStepEntity.serializer(), data),
            )
            "botEvent" -> db.botEventDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.BotEventEntity.serializer(), data),
            )
            "botApproval" -> db.approvalRequestDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.ApprovalRequestEntity.serializer(), data),
            )
            "botPublication" -> db.publicationOutboxDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.PublicationOutboxEntity.serializer(), data),
            )
            "botAnnotation" -> db.botAnnotationDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.BotAnnotationEntity.serializer(), data),
            )
            "botMessageCard" -> db.botMessageCardDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.BotMessageCardEntity.serializer(), data),
            )
            "botRoutine" -> db.botRoutineDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.BotRoutineEntity.serializer(), data),
            )
            "routineWorkflow" -> db.routineWorkflowRunDao().upsert(
                normalizeRoutineWorkflowForRestore(
                    json.decodeFromJsonElement(io.zer0.muse.data.agentbot.RoutineWorkflowRun.serializer(), data),
                    now,
                ),
            )
            "agentWatcher" -> db.agentWatcherDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.AgentWatcherEntity.serializer(), data),
            )
            "agentGoal" -> db.agentGoalDao().upsert(
                json.decodeFromJsonElement(io.zer0.muse.data.agentbot.AgentGoalEntity.serializer(), data),
            )
            else -> Unit
        }
    }

    /** v2.0: 文件级导入后显式预热 Room,避免后续首次写入撞上 closed connection。 */
    private fun warmUpRoomAfterImport() {
        runCatching { db.openHelper.writableDatabase }
            .onFailure { Logger.w("BackupService", "导入后 Room 重开失败", it) }
        // v2.6.7 fix (AUDIT F7): DB 已被整体替换，内存里的待办快照必须作废。
        // UI 只订阅 TodoTool 的内存流，不清理会继续显示恢复前的旧清单。
        runCatching { io.zer0.muse.tools.TodoTool.clearAll() }
            .onFailure { Logger.w("BackupService", "导入后清理待办快照失败", it) }
    }
    private fun countPortableMcpServers(snapshot: Map<String, String>): Int = snapshot[SettingsSnapshotPolicy.MCP_SERVERS_KEY]?.let { raw ->
        runCatching {
            json.decodeFromString(
                ListSerializer(io.zer0.muse.mcp.McpServerConfig.serializer()),
                raw,
            ).size
        }.getOrElse { error ->
            Logger.w("BackupService", "备份中的 MCP 配置计数失败", error)
            0
        }
    } ?: 0

    companion object {
        private const val NDJSON_BACKUP_VERSION = 6

        /** 供应商配置在设置快照里的键名（与 [SettingsRepository] 的落盘键一致）。 */
        internal const val KEY_PROVIDERS_SETTING = "providers_json"

        /** v4: 纳入备份的文件型存储(相对 filesDir)。 */
        internal val backupFileStorePaths = listOf(
            "workspace_session_mounts.json",
            "channel_configs.json",
            "connector_configs.json",
            "annotations.json",
            "channel_inbox.json",
            "plugin_configs.json",
            "plugin_registry.json",
            "pinned_memory/pinned-memory.json",
            "pinned_memory/pinned.md",
            // v4.1: 卡片数据绑定(cardId → JSON 文本)。此前漏在白名单外,
            // 恢复后所有 show_card/update_card_data 写入的卡片数据丢失。
            "card_data.json",
        )

        /** P0-10: 默认事实库文件名(facts.db)。 */
        internal const val FACT_DB_FILE_NAME = "facts.db"

        /** P0-10: 子助手分库文件前缀(facts_<id>.db)。 */
        internal const val SCOPED_FACT_DB_PREFIX = "facts_"

        /** 流式导入每批插入条数(平衡事务开销与内存峰值)。 */
        private const val IMPORT_BATCH = 500

        /**
         * B-25: 单 JSON 备份最大体量上限(字节,64MB)。
         * 超过即视为恶意/损坏备份,导入时拒绝解析以防 OOM。
         */
        internal const val MAX_SINGLE_JSON_BACKUP_BYTES: Long = 64L * 1024 * 1024

        /**
         * B-25: 判断单 JSON 备份累计体量是否仍在上限内。
         * 逐行读入时以 [cumulativeUtf8Bytes] 累计已消费字节,追加 [additionalUtf8Bytes] 后判断是否超限。
         * @return true 未超限;false 已超限(调用方应中止并报错)。
         */
        internal fun withinSingleJsonLimit(cumulativeUtf8Bytes: Long, additionalUtf8Bytes: Long): Boolean =
            cumulativeUtf8Bytes <= MAX_SINGLE_JSON_BACKUP_BYTES - additionalUtf8Bytes

        /** B-25: 生成单 JSON 备份超限的明确错误信息(含当前体量字节与默认上限 64MB)。 */
        internal fun singleJsonTooLargeMessage(cumulativeUtf8Bytes: Long): String =
            "单 JSON 备份体量 ${(cumulativeUtf8Bytes + 1024 * 1024 - 1) / (1024 * 1024)}MB 超过上限 " +
                "${MAX_SINGLE_JSON_BACKUP_BYTES / (1024 * 1024)}MB,已拒绝导入"

        /**
         * P0-1: 备份密码失效判定(导出/上传共用的单一守卫)。
         * 用户曾设置过密码([CloudBackupConfig.backupPasswordSet])但 Keystore 密钥丢失后
         * decrypt 读回为空串 → 禁止降级为明文写入,必须拒绝并提示重新设置。
         * 独立为 internal 判定便于单测(不依赖 Context/ContentResolver)。
         */
        @JvmStatic
        internal fun isBackupPasswordUnavailable(config: CloudBackupConfig): Boolean =
            config.backupPasswordSet && config.backupPassword.isBlank()

        internal fun requiresCloudBackupPassword(config: CloudBackupConfig, includeSecrets: Boolean): Boolean =
            config.backupPassword.isBlank() && (config.backupPasswordSet || includeSecrets)

        /**
         * 问题7.3: 设备相关设置 key 集合,恢复 settingsSnapshot 时跳过这些 key。
         *
         * - "theme_mode":主题模式可能跟随系统/设备状态,跨设备恢复无意义
         * - "bool:dynamic_color":Material You 动态色彩依赖设备壁纸,跨设备不适用
         * - "display_density"/"window_width_class":预留(当前快照未导出,但作为未来扩展防御)
         */
        private val DEVICE_SPECIFIC_KEYS = setOf(
            "theme_mode",
            "bool:dynamic_color",
            "display_density",
            "window_width_class",
        )
    }

    /**
     * Phase 8.9: 上传当前数据到云端(S3 / WebDAV)。
     * 同时上传带时间戳的归档版本 + muse-backup-latest.json(用于快速恢复)。
     * @return true 成功;false 失败或未配置云备份
     */
    /**
     * F-04: 云备份结果分类。区别于布尔值,失败原因决定通知文案与诊断日志:
     *  - [WRITE_FAILED]: 上传本身失败(网络/远端拒绝/鉴权);
     *  - [VERIFY_FAILED]: 上传成功但读回校验失败(大小不匹配/读回为空),数据可能不完整;
     *  - [NOT_CONFIGURED]: 未配置云备份,不打扰用户。
     */
    enum class CloudBackupOutcome { SUCCESS, WRITE_FAILED, VERIFY_FAILED, NOT_CONFIGURED, PASSWORD_UNAVAILABLE }

    /**
     * F-04: 写入备份记录(auto_backup_log 表,诊断页可见)。
     * @param status success / write_failed / verify_failed
     */
    private suspend fun logCloudBackup(status: String, size: Long, messageCount: Long, error: String) {
        try {
            autoBackupLogDao.insert(
                AutoBackupLogEntity(
                    backupPath = "cloud",
                    fileSizeBytes = size,
                    status = status,
                    errorMessage = error,
                    messageCount = messageCount,
                ),
            )
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            // 日志写入失败不阻断备份主流程,仅记录
            Logger.w("BackupService", "logCloudBackup failed: ${e.message}")
        }
    }

    /**
     * F-04: 云备份三段式收据 — 写入 + 读回校验 + 记录。
     *
     * 历史事故: 上传成功即返回 true, 无任何校验; 云端静默丢字节/半写时用户
     * 无从得知备份已损坏, 恢复后数据缺失。现流程:
     *  1. 写出 NDJSON(内存字节,与旧实现一致);
     *  2. 上传至云端;
     *  3. 上传成功后 [downloadLatestBackup] 读回并比对字节数(写入后读回校验);
     *  4. 结果(含失败原因)写入 auto_backup_log, 供备份页诊断展示。
     */
    suspend fun exportToCloud(includeSecrets: Boolean = false): CloudBackupOutcome {
        val config = settings.cloudBackupConfigFlow.first()
        // ReturnCount 约束(阈值 2): 全程仅 1 个 return, 结果统一 when 汇总
        return when {
            !config.isConfigured -> CloudBackupOutcome.NOT_CONFIGURED
            // B-9/P0-1: 用户曾设置备份密码但 Keystore 解密失败(password 为空)时,
            // 拒绝降级为明文上传(与本地导出走同一判定 [isBackupPasswordUnavailable]),
            // 提示重新设置,避免敏感对话以明文落云端。
            requiresCloudBackupPassword(config, includeSecrets) -> CloudBackupOutcome.PASSWORD_UNAVAILABLE
            else -> {
                val write = resultOf { writeBackupToCloud(config, includeSecrets) }
                    .onError { message, error -> Logger.w("BackupService", "云备份无法完成: $message", error) }
                    .getOrNull()
                when {
                    write == null -> CloudBackupOutcome.WRITE_FAILED
                    !verifyCloudBackupWrite(config, write) -> CloudBackupOutcome.VERIFY_FAILED
                    else -> {
                        settings.saveCloudBackupConfig(config.copy(lastSyncAt = System.currentTimeMillis()))
                        CloudBackupOutcome.SUCCESS
                    }
                }
            }
        }
    }

    /**
     * P0-1: 备份密码失效判定(导出/上传共用的单一守卫)。
     * 用户曾设置过密码([CloudBackupConfig.backupPasswordSet])但 Keystore 密钥丢失后
     * decrypt 读回为空串 → 禁止降级为明文写入,必须拒绝并提示重新设置。
     * 独立为 internal 顶层判定便于单测(不依赖 Context/ContentResolver)。
     */
    private suspend fun requireBackupPasswordAvailable(context: Context) {
        if (isBackupPasswordUnavailable(settings.cloudBackupConfigFlow.first())) {
            error(context.getString(R.string.settings_backup_password_unavailable))
        }
    }

    /** F-04: 一次云备份写入的规模信息(供读回校验与日志)。摘要针对上传密文。 */
    private data class CloudWrite(
        val bytes: Long,
        val messages: Long,
        val sha256: String,
    )

    /**
     * F-04: 写出 NDJSON(内存字节)并上传云端;失败记录 write_failed 日志。
     * @return 上传成功时的规模信息;null 表示写入/上传失败
     */
    private suspend fun writeBackupToCloud(config: CloudBackupConfig, includeSecrets: Boolean): CloudWrite? = withCloudBackupFile { file ->
        val summary = file.outputStream().use { output ->
            val stream = if (config.backupPassword.isNotBlank()) {
                FramedBackupCrypto.encryptingStream(output, config.backupPassword)
            } else {
                output
            }
            stream.bufferedWriter(Charsets.UTF_8).use { writer -> writeNdJson(writer, includeSecrets) }
        }
        if (!cloudBackupService.uploadBackupWithLatest(config, file)) {
            logCloudBackup("write_failed", file.length(), summary.messages.toLong(), "upload failed")
            return@withCloudBackupFile null
        }
        CloudWrite(file.length(), summary.messages.toLong(), Hashing.sha256Hex(file))
    }

    private suspend fun <T> withCloudBackupFile(block: suspend (File) -> T): T = withContext(Dispatchers.IO) {
        val file = File.createTempFile("muse-cloud-backup-", ".tmp", context.cacheDir)
        try {
            block(file)
        } finally {
            if (file.exists() && !file.delete()) Logger.w("BackupService", "Unable to remove temporary cloud backup")
        }
    }

    /**
     * F-04: 写入后读回校验 — 下载刚上传的备份并比对字节数 + SHA-256。
     *
     * Phase 3 (可靠性 P1): 字节层一致后追加解密后 NDJSON 结构/meta 校验
     * (见 [validateCloudReadBackNdjson]),避免"字节一致但解密后内容非法"被记为成功。
     * 校验结果(成功或 verify_failed,含明确失败原因)写入 auto_backup_log。
     */
    private suspend fun verifyCloudBackupWrite(config: CloudBackupConfig, write: CloudWrite): Boolean = withCloudBackupFile { readBack ->
        val downloaded = cloudBackupService.downloadBackupTo(config, fileName = null, target = readBack)
        val error = if (!downloaded || readBack.length() != write.bytes || Hashing.sha256Hex(readBack) != write.sha256) {
            "read-back size or checksum mismatch"
        } else {
            resultOf {
                readBack.inputStream().buffered().use { input ->
                    openCloudBackup(input, config).bufferedReader(Charsets.UTF_8).use(::validateCloudReadBackReader)
                }
            }.onError { _, failure -> Logger.w("BackupService", "Cloud backup read-back could not be decoded", failure) }
                .let { result -> result.getOrNull() ?: if (result.isSuccess) null else "read-back decode failed" }
        }
        logCloudBackup(if (error == null) "success" else "verify_failed", write.bytes, write.messages, error.orEmpty())
        error == null
    }

    /**
     * Phase 8.9: 从云端下载最新备份并导入。
     * @return 导入的会话数 + 消息数;null 表示无备份或下载失败
     */
    suspend fun importFromCloud(mode: BackupImportMode = BackupImportMode.OVERWRITE): Pair<Int, Int>? =
        importCloudBackup(fileName = null, mode = mode)

    /**
     * v1.132: 从云端下载指定归档版本并导入(供 CloudBackupPage "按版本恢复"使用)。
     * @param fileName 归档文件名(如 muse-backup-20250719-153000.json)
     * @return 导入的会话数 + 消息数;null 表示无备份或下载失败
     */
    suspend fun importFromCloudFile(fileName: String, mode: BackupImportMode = BackupImportMode.OVERWRITE): Pair<Int, Int>? =
        importCloudBackup(fileName, mode)

    private suspend fun importCloudBackup(fileName: String?, mode: BackupImportMode): Pair<Int, Int>? = withCloudBackupFile { file ->
        val config = settings.cloudBackupConfigFlow.first()
        if (!cloudBackupService.downloadBackupTo(config, fileName, file)) return@withCloudBackupFile null
        val imported = resultOf {
            withBackupImportWriteGate {
                file.inputStream().buffered().use { input ->
                    importReader(context, openCloudBackup(input, config).bufferedReader(Charsets.UTF_8), mode)
                }
            }
        }.onError { _, error -> Logger.w("BackupService", "Cloud backup restore failed", error) }.getOrNull()
        if (imported != null) runAfterRestoreRecovery()
        imported
    }

    /**
     * F-27(功能完善度审查): 从内部自动备份包(muse_backup_*.zip)恢复三个数据库。
     *
     * 自动备份包由 [io.zer0.muse.data.stats.AutoBackupHelper] 对 MuseDb/MemoryDb/FactDb
     * 逐个 VACUUM INTO 后打包生成。恢复采用"文件级替换 + 完整性校验 + 失败回滚":
     *   1. 关闭三个 Room 单例,避免文件句柄指向将被替换的旧文件;
     *   2. 先把当前三库复制到回滚目录(替换失败可还原);
     *   3. 用快照覆盖当前三库,清理残留的 -wal/-shm/-journal;
     *   4. 对恢复后的 muse.db 执行 PRAGMA integrity_check 校验;
     *   5. 重建消息与事实 FTS 索引(VACUUM 快照的 FTS 影子表可能不一致);
     *   6. 返回恢复后的会话数 + 消息数。
     *
     * 上述步骤任一失败都会回滚到替换前的状态并抛出异常。
     *
     * @param path 备份包完整路径(来自 auto_backup_log.backupPath)
     * @return 恢复后的会话数 + 消息数
     */
    suspend fun restoreFromAutoBackup(path: String): Pair<Int, Int> =
        autoBackupOperationMutex.withLock { restoreAutoBackupLocked(path) }

    internal suspend fun previewAutoBackup(path: String): AutoBackupRestorePreview = withContext(Dispatchers.IO) {
        autoBackupOperationMutex.withLock { inspectAutoBackup(File(path)) }
    }

    internal suspend fun restoreFromAutoBackup(preview: AutoBackupRestorePreview): Pair<Int, Int> = withContext(Dispatchers.IO) {
        autoBackupOperationMutex.withLock {
            preview.checkStillAvailable()
            restoreAutoBackupLocked(preview.file.path)
        }
    }

    private suspend fun restoreAutoBackupLocked(path: String): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val bundle = File(path)
        require(bundle.isFile) { "自动备份文件不存在" }
        check(!AutoBackupDatabaseRecovery.hasUncommittedRecovery(context.filesDir)) { "存在未完成的本机快照恢复，请重启应用后重试" }
        require(io.zer0.common.ProcessWriteGate.begin()) { "已有备份恢复正在进行，请勿重复操作" }
        val suffix = UUID.randomUUID()
        val staging = File(context.cacheDir, "auto_restore_$suffix")
        val recovery = File(context.filesDir, "auto_restore_recovery_$suffix")
        var restoreSucceeded = false
        var retainRecovery = false
        try {
            check(staging.mkdirs()) { "无法创建快照暂存目录" }
            val legacySingleDb = path.endsWith(".db", ignoreCase = true)
            if (!legacySingleDb) extractAutoBackupBundle(bundle, staging)
            val mainName = AutoBackupHelper.ENTITY_MUSE_DB
            val memoryName = AutoBackupHelper.ENTITY_MEMORY_DB
            val factsName = AutoBackupHelper.ENTITY_FACTS_DB
            val schemaVersions = mapOf(
                mainName to MuseDb.LATEST_SCHEMA_VERSION,
                memoryName to MEMORY_DB_VERSION,
                factsName to FACT_DB_VERSION,
            )
            val settingsFile = File(staging, AutoBackupHelper.ENTITY_SETTINGS)
            val format = File(staging, AutoBackupHelper.ENTITY_FORMAT)
            val targets = listOf(mainName, memoryName, factsName).mapNotNull { name ->
                val source = if (legacySingleDb && name == mainName) bundle else File(staging, name)
                if (source.isFile) source to context.getDatabasePath(name) else null
            }
            require(targets.any { (_, target) -> target.name == mainName }) { "备份包缺少会话数据库" }
            if (format.isFile) {
                require(format.readText() == AutoBackupHelper.FORMAT_COMPLETE) { "不支持的快照格式" }
                require(targets.size == 3 && settingsFile.isFile) { "本机数据库快照不完整" }
            }
            val snapshot = settingsFile.takeIf(File::isFile)?.let {
                json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), it.readText())
            }
            targets.forEach { (source, target) ->
                require(verifyDbIntegrity(source, schemaVersions.getValue(target.name))) {
                    "${target.name} 快照损坏或来自更新版本"
                }
            }

            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            withContext(kotlinx.coroutines.NonCancellable) {
                settings.withExclusiveLocalWrites {
                    closeAutoRestoreDatabases()
                    lateinit var oldSettings: androidx.datastore.preferences.core.Preferences
                    lateinit var saved: AutoBackupDatabaseRecovery
                    settings.captureLocalPreferencesForRecovery { preferences ->
                        oldSettings = preferences
                        saved = AutoBackupDatabaseRecovery.captureDurable(
                            targets.map { it.second }, recovery, File(context.filesDir, "datastore/muse_settings.preferences_pb"),
                        )
                    }
                    try {
                        targets.forEach { (source, target) -> AutoBackupDatabaseRecovery.replace(source, target) }
                        db.openHelper.writableDatabase
                        if (targets.any { (_, target) -> target.name == memoryName }) memoryDb.openHelper.writableDatabase
                        if (targets.any { (_, target) -> target.name == factsName }) factDb.openHelper.writableDatabase
                        val sessionCount = db.sessionDao().count()
                        val messageCount = db.messageDao().countMessages()
                        // DataStore 写入是最后一步；失败时由它保留原设置，数据库仍可回滚。
                        snapshot?.let { settings.restoreSettingsSnapshot(it, includeSecrets = false) }
                        saved.markCommitted()
                        restoreSucceeded = true
                        sessionCount to messageCount
                    } catch (error: Exception) {
                        retainRecovery = true
                        try {
                            closeAutoRestoreDatabases()
                            saved.restore()
                            settings.restoreLocalPreferencesForRecovery(oldSettings)
                            retainRecovery = false
                        } catch (rollbackError: Exception) {
                            // 回滚失败后不能放开写入：保护副本仍在，下一步必须进入隔离恢复。
                            retainRecovery = true
                            io.zer0.common.ProcessWriteGate.lockAfterFailedRecovery()
                            val marker = File(recovery, "ROLLBACK_FAILED")
                            resultOf { marker.writeText("rollback failed; recovery copy retained") }
                                .onError { msg, t -> Logger.e("BackupService", "写入恢复失败标记未完成: $msg", t) }
                            Logger.e("BackupService", "本机数据库快照回滚未完成，保护副本已保留且写入闸门保持关闭", rollbackError)
                            error.addSuppressed(rollbackError)
                        }
                        throw error
                    }
                }
            }.also {
                resultOf { sessionRepository.rebuildFtsIndex() }
                    .onError { _, error -> Logger.w("BackupService", "恢复后消息索引重建失败", error) }
                resultOf { factStore.rebuildFtsIndex() }
                    .onError { _, error -> Logger.w("BackupService", "恢复后事实索引重建失败", error) }
                invalidateRagAfterRestore()
            }
        } finally {
            if (!retainRecovery && recovery.exists()) {
                resultOf { AutoBackupDatabaseRecovery.discard(recovery) }
                    .onError { _, error -> Logger.w("BackupService", "恢复副本清理未完成，稍后重试", error) }
            }
            staging.deleteRecursively()
            io.zer0.common.ProcessWriteGate.end()
            if (restoreSucceeded) runAfterRestoreRecovery()
        }
    }

    private fun closeAutoRestoreDatabases() {
        db.close()
        memoryDb.close()
        factDb.close()
    }

    private fun extractAutoBackupBundle(bundle: File, targetDir: File) {
        val seen = mutableSetOf<String>()
        ZipInputStream(BufferedInputStream(bundle.inputStream())).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name.substringAfterLast('/')
                if (name in autoBackupSnapshotEntryNames && !entry.isDirectory) {
                    require(seen.add(name)) { "备份包有重复的快照文件" }
                    File(targetDir, name).outputStream().use { output ->
                        val limit = when (name) {
                            AutoBackupHelper.ENTITY_FORMAT -> 16L
                            AutoBackupHelper.ENTITY_SETTINGS -> 32L * 1024 * 1024
                            else -> targetDir.usableSpace
                        }
                        var written = 0L
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var count = zip.read(buffer)
                        while (count != -1) {
                            written += count
                            require(written <= limit) { "快照文件超出可用容量" }
                            output.write(buffer, 0, count)
                            count = zip.read(buffer)
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    /** F-27: 用 PRAGMA integrity_check 校验 SQLite 文件完整性。 */
    private fun verifyDbIntegrity(file: File, supportedVersion: Int): Boolean {
        return runCatching {
            android.database.sqlite.SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            ).use { conn ->
                if (conn.version !in 1..supportedVersion) return false
                conn.rawQuery("PRAGMA integrity_check", null).use { c ->
                    if (c.moveToFirst()) c.getString(0) == "ok" else false
                }
            }
        }.onFailure { error ->
            Logger.w("BackupService", "无法校验本机数据库快照", error)
        }.getOrDefault(false)
    }

    private fun openCloudBackup(input: BufferedInputStream, config: CloudBackupConfig): InputStream {
        val header = readBackupHeader(input)
        require(!shouldRejectPlaintextCloudBackup(header, config.backupPasswordSet, config.backupPassword)) {
            "Plaintext backup while cloud encryption is configured"
        }
        return if (BackupCrypto.isEncrypted(header)) {
            require(config.backupPassword.isNotBlank()) { "Cloud backup password is required" }
            decryptBackup(input, header, config.backupPassword)
        } else {
            input
        }
    }

    suspend fun hasCloudBackup(): Boolean {
        val config = settings.cloudBackupConfigFlow.first()
        if (!config.isConfigured) return false
        return cloudBackupService.hasBackup(config)
    }

    /**
     * Phase 8.9: 收集全部数据生成 [Backup](供本地导出和云端上传复用)。
     * v3: 包含所有 MuseDb 用户数据表 + DataStore 设置快照。
     */
    /** B-23: MuseDb 全表一致性快照(事务内一次性读取,避免 torn 视图)。 */
    private data class DbSnapshot(
        val sessions: List<SessionEntity>,
        val allMessages: List<MessageEntity>,
        val assistants: List<AssistantEntity>,
        val lorebooks: List<LorebookEntity>,
        val skills: List<SkillEntity>,
        val artifacts: List<ArtifactEntity>,
        val quickMessages: List<QuickMessageEntity>,
        val promptInjections: List<PromptInjectionEntity>,
        val folders: List<FolderEntity>,
        val groupChats: List<GroupChatEntity>,
        val groupChatMessages: List<GroupChatMessageEntity>,
        val scheduledTasks: List<ScheduledTaskEntity>,
        val scheduledTaskExecutions: List<ScheduledTaskExecutionEntity>,
        val knowledgeDocs: List<KnowledgeDocEntity>,
        val knowledgeChunks: List<KnowledgeChunkEntity>,
        val experiences: List<ExperienceEntity>,
        val milestones: List<MilestoneEntity>,
        val agentMessages: List<AgentMessageEntity>,
        // P0-10: 此前缺失的实体(换机恢复丢数据)
        val quickNotes: List<io.zer0.muse.data.quicknote.QuickNoteEntity>,
        val worldBookEntries: List<io.zer0.muse.worldbook.WorldBookEntryEntity>,
        val conversationEvents: List<ConversationEventEntity>,
        val conversationTurns: List<ConversationTurnEntity>,
        val conversationCommandReceipts: List<io.zer0.muse.data.conversation.ConversationCommandReceiptEntity>,
        val conversationSelections: List<io.zer0.muse.data.conversation.ConversationSelectionEntity>,
        val conversationDisplaySlots: List<io.zer0.muse.data.conversation.ConversationDisplaySlotEntity>,
        val messageParts: List<MessagePartEntity>,
        val messageOutboxes: List<MessageOutboxEntity>,
        // P0-10: 其余此前缺失的用户数据实体(换机恢复丢数据)
        val translateHistories: List<TranslateHistoryEntity>,
        val knowledgeBases: List<KnowledgeBaseEntity>,
        val knowledgeFolders: List<io.zer0.muse.data.knowledge.KnowledgeFolderEntity>,
        val subagentThreads: List<SubagentThreadEntity>,
        val toolRounds: List<ToolRoundEntity>,
        val sessionBranchHeads: List<SessionBranchHeadEntity>,
        /** v2.6.7（P1-1）: 角色关系状态。 */
        val assistantRelationships: List<io.zer0.muse.data.relationship.AssistantRelationshipEntity>,
        /** v2.6.7: 会话待办。 */
        val sessionTodos: List<io.zer0.muse.data.todo.SessionTodoEntity>,
        /** v2.6.9: 牵挂账本 / 结果账 / 关系亲密度。 */
        val pendingThoughts: List<io.zer0.muse.data.proactive.PendingThoughtEntity>,
        val proactiveOutcomes: List<io.zer0.muse.data.proactive.ProactiveOutcomeEntity>,
        val proactiveRelations: List<io.zer0.muse.data.proactive.ProactiveRelationEntity>,
        val proactiveBacklogDispatches: List<io.zer0.muse.data.proactive.ProactiveBacklogDispatchEntity>,
        val proactiveBacklogSchedule: List<io.zer0.muse.data.proactive.ProactiveBacklogScheduleEntity>,
        val sessionProactivePreferences: List<io.zer0.muse.proactive.SessionProactivePreferenceEntity>,
        val botBindings: List<io.zer0.muse.data.agentbot.BotBindingEntity>,
        val botTasks: List<io.zer0.muse.data.agentbot.BotTaskEntity>,
        val botTaskRuns: List<io.zer0.muse.data.agentbot.TaskRunEntity>,
        val botTaskSteps: List<io.zer0.muse.data.agentbot.TaskStepEntity>,
        val botEvents: List<io.zer0.muse.data.agentbot.BotEventEntity>,
        val botApprovals: List<io.zer0.muse.data.agentbot.ApprovalRequestEntity>,
        val botPublications: List<io.zer0.muse.data.agentbot.PublicationOutboxEntity>,
        val botAnnotations: List<io.zer0.muse.data.agentbot.BotAnnotationEntity>,
        val botMessageCards: List<io.zer0.muse.data.agentbot.BotMessageCardEntity>,
        val botRoutines: List<io.zer0.muse.data.agentbot.BotRoutineEntity>,
        val routineWorkflows: List<io.zer0.muse.data.agentbot.RoutineWorkflowRun>,
        /** v2.7.x: 帮你跟进（Watcher）与长期目标（Goal）。 */
        val agentWatchers: List<io.zer0.muse.data.agentbot.AgentWatcherEntity>,
        val agentGoals: List<io.zer0.muse.data.agentbot.AgentGoalEntity>,
        /** Linux 轻量云电脑节点。 */
        val remoteComputeNodes: List<RemoteComputeNodeEntity>,
        /** v2.7.x(E2): 术语表。 */
        val sessionTerms: List<io.zer0.muse.data.terms.SessionTermEntity>,
        /** v2.6.8: 卡片实体。 */
        val cardEntities: List<CardEntityRecord>,
        /** Media Studio 生成任务与资产行（用户资产，换机不丢收藏与提示词）。 */
        val mediaGenTasks: List<io.zer0.muse.data.media.MediaGenTaskEntity>,
        val mediaGenAssets: List<io.zer0.muse.data.media.MediaGenAssetEntity>,
        val groupChatMemories: List<GroupChatMemoryEntity>,
        /** R9: 知识库 V2 便携备份快照(与其它表同一 MuseDb 事务内读取)。 */
        val knowledgeV2Portable: io.zer0.muse.knowledge.backup.KnowledgePortableBackup,
    )

    /** v4: 读取文件型存储快照(缺失/失败跳过)。 */
    private suspend fun readFileStores(): Map<String, String> = withContext(Dispatchers.IO) {
        readBackupFileStores(backupFileStorePaths.filterNot { it == "workspace_session_mounts.json" }) { name ->
            val file = File(context.filesDir, name)
            file.takeIf { it.isFile }?.readText()
        } + ("workspace_session_mounts.json" to io.zer0.muse.workspace.WorkspaceSessionBindingStore(context).backupSnapshot())
    }

    /** v4: 恢复文件型存储(白名单内逐个写回,单个失败不阻塞其余)。 */
    private suspend fun writeFileStores(stores: Map<String, String>) = withContext(Dispatchers.IO) {
        restoreBackupFileStores(
            stores = stores,
            allowedPaths = backupFileStorePaths.toSet(),
        ) { name, content ->
            val target = File(context.filesDir, name)
            target.parentFile?.mkdirs()
            io.zer0.muse.data.AtomicFileStore.writeText(target, content)
        }
    }

    /** v4.1: 读取目录型文件快照(note_attachments/ + avatar/),超限/不可读的跳过并记日志。 */
    private suspend fun readBinaryFiles(): Map<String, String> = withContext(Dispatchers.IO) {
        BackupBinaryFiles.read(context.filesDir).asBase64Map()
    }

    /**
     * v4.1: 恢复目录型文件快照。
     *
     * 白名单前缀与容量上限在 [BackupBinaryFiles.restore] 内校验;
     * 写失败向上传播(共享恢复账本,fail-fast 才能触发 recovery point 回滚)。
     */
    private suspend fun writeBinaryFiles(files: Map<String, String>) = withContext(Dispatchers.IO) {
        BackupBinaryFiles.restore(files = files, filesDir = context.filesDir)
    }

    private fun rebasePrivatePath(value: String): String =
        BackupBinaryFiles.rebasePrivateFileReference(value, context.filesDir, context.packageName)

    private fun rewritePrivateSettingReferences(snapshot: Map<String, String>): Map<String, String> =
        snapshot.mapValues { (_, value) -> rebasePrivatePath(value) }

    private fun rebaseImagePaths(encoded: String): String {
        if (!encoded.contains("/data/")) return encoded
        val serializer = ListSerializer(String.serializer())
        val oldPaths = resultOf { json.decodeFromString(serializer, encoded) }
            .onError { _, error -> Logger.w("BackupService", "Invalid image paths in a restored message", error) }
            .getOrNull() ?: return encoded
        val paths = oldPaths.map(::rebasePrivatePath)
        return if (paths == oldPaths) encoded else json.encodeToString(serializer, paths)
    }

    private fun rebaseMessageAssets(message: MessageEntity): MessageEntity = message.copy(
        imageUrlsJson = rebaseImagePaths(message.imageUrlsJson),
        imageBase64Json = rebaseImagePaths(message.imageBase64Json),
        voiceUri = message.voiceUri?.let(::rebasePrivatePath),
        videoFileUri = message.videoFileUri?.let(::rebasePrivatePath),
    )

    private fun rebaseGroupMessageAssets(message: GroupChatMessageEntity): GroupChatMessageEntity = message.copy(
        imageBase64Json = rebaseImagePaths(message.imageBase64Json),
        videoFileUri = message.videoFileUri?.let(::rebasePrivatePath),
    )

    private fun rebaseMediaAsset(asset: io.zer0.muse.data.media.MediaGenAssetEntity) = asset.copy(
        localPath = rebasePrivatePath(asset.localPath),
        thumbnailPath = asset.thumbnailPath?.let(::rebasePrivatePath),
    )

    private suspend fun snapshotBacklogForBackup(now: Long): RestoredBacklogSnapshot {
        val dispatches = db.proactiveBacklogDao().getAll()
        val schedules = db.proactiveBacklogScheduleDao().getAll()
        return prepareBacklogRestoreSnapshot(dispatches, schedules, now)
    }

    private fun prepareBacklogForRestore(backup: Backup, now: Long): RestoredBacklogSnapshot =
        prepareBacklogRestoreSnapshot(backup.proactiveBacklogDispatches, backup.proactiveBacklogSchedule, now)

    private fun normalizeBotTaskForRestore(
        task: io.zer0.muse.data.agentbot.BotTaskEntity,
        now: Long,
    ): io.zer0.muse.data.agentbot.BotTaskEntity = if (
        task.status == io.zer0.muse.data.agentbot.BotTaskStatus.RUNNING ||
        task.status == io.zer0.muse.data.agentbot.BotTaskStatus.CANCEL_REQUESTED ||
        task.requestMessageId.startsWith(io.zer0.muse.data.agentbot.ROUTINE_WORKFLOW_STEP_PREFIX) &&
        !io.zer0.muse.data.agentbot.BotTaskStatus.isTerminal(task.status)
    ) {
        task.copy(status = io.zer0.muse.data.agentbot.BotTaskStatus.UNKNOWN, updatedAt = now)
    } else {
        task
    }

    private fun normalizeRoutineWorkflowForRestore(
        run: io.zer0.muse.data.agentbot.RoutineWorkflowRun,
        now: Long,
    ): io.zer0.muse.data.agentbot.RoutineWorkflowRun {
        val restored = run.copy(summaryPending = false, noticeDueAt = 0L, noticeAttempts = 0)
        return when (run.status) {
            io.zer0.muse.data.agentbot.RoutineWorkflowStatus.RUNNING, io.zer0.muse.data.agentbot.RoutineWorkflowStatus.STOPPING ->
                restored.copy(status = io.zer0.muse.data.agentbot.RoutineWorkflowStatus.NEEDS_REVIEW, pauseRequested = false, updatedAt = now)
            else -> restored
        }
    }

    private fun normalizeBotRunForRestore(
        run: io.zer0.muse.data.agentbot.TaskRunEntity,
        now: Long,
    ): io.zer0.muse.data.agentbot.TaskRunEntity = if (
        run.status == io.zer0.muse.data.agentbot.TaskRunStatus.RUNNING
    ) {
        run.copy(
            status = io.zer0.muse.data.agentbot.TaskRunStatus.UNKNOWN,
            leaseOwner = "",
            leaseUntil = 0L,
            finishedAt = now,
            errorCode = "restore_requires_user_review",
        )
    } else {
        run
    }

    /**
     * 导出云电脑节点：默认只带元数据；显式包含密钥时，把本机 Keystore 密文解成明文放进备份载荷，
     * 由备份自身的密码加密保护，换机导入时再按新设备密钥重新加密。
     */
    private suspend fun sanitizeRemoteComputeNodesForExport(
        nodes: List<RemoteComputeNodeEntity>,
        includeSecrets: Boolean,
    ): List<RemoteComputeNodeEntity> {
        if (nodes.isEmpty()) return emptyList()
        if (!includeSecrets) {
            return nodes.map { it.copy(encryptedCredential = "", encryptedNodeToken = "") }
        }
        return nodes.map { node ->
            node.copy(
                encryptedCredential = decryptRemoteNodeSecret(node.nodeId, "credential", node.encryptedCredential),
                encryptedNodeToken = decryptRemoteNodeSecret(node.nodeId, "token", node.encryptedNodeToken),
            )
        }
    }

    /** 单条节点凭据解密；失败时只记节点与字段名，不回显任何密文或明文。 */
    private suspend fun decryptRemoteNodeSecret(nodeId: String, field: String, stored: String): String {
        if (stored.isEmpty()) return ""
        return SecureKeyStore.decryptOrNull(stored) ?: run {
            Logger.w("BackupService", "云电脑节点 $nodeId 的 $field 解密失败，本次备份不携带该凭据")
            ""
        }
    }

    /**
     * 导入云电脑节点：备份里的凭据是跨设备可迁移的明文，写库前必须换成本机 Keystore 密文。
     * encrypt 对空值与已带 enc_v1: 前缀的值幂等，重复导入不会二次加密。
     */
    private suspend fun encryptRemoteComputeNodesForRestore(nodes: List<RemoteComputeNodeEntity>): List<RemoteComputeNodeEntity> =
        nodes.map { node ->
            node.copy(
                encryptedCredential = SecureKeyStore.encrypt(node.encryptedCredential),
                encryptedNodeToken = SecureKeyStore.encrypt(node.encryptedNodeToken),
            )
        }

    private suspend fun buildBackup(includeSecrets: Boolean = false): Backup {
        // B-23: MuseDb 读取包事务,避免与并发写交织产生 torn 快照(回滚 recovery point 一致性)。
        // memory/fact 各库读取量小且为单表,由上层 recoverIncompleteRestore 分层处理跨库一致性。
        val snap = db.withTransaction {
            val backlogSnapshot = snapshotBacklogForBackup(System.currentTimeMillis())
            DbSnapshot(
                sessions = db.sessionDao().observeAll().first(),
                allMessages = db.sessionDao().observeAll().first().flatMap { session ->
                    db.messageDao().observeBySession(session.id).first()
                },
                assistants = db.assistantDao().getAll(),
                lorebooks = db.lorebookDao().getAll(),
                skills = db.skillDao().getAll(),
                artifacts = db.artifactDao().getAll(),
                quickMessages = db.quickMessageDao().getAll(),
                promptInjections = db.promptInjectionDao().getAll(),
                folders = db.folderDao().getAll(),
                groupChats = db.groupChatDao().getAll(),
                groupChatMessages = db.groupChatMessageDao().getAll(),
                scheduledTasks = db.scheduledTaskDao().getAll(),
                scheduledTaskExecutions = db.scheduledTaskExecutionDao().getAll(),
                knowledgeDocs = db.knowledgeDocDao().getAll(),
                knowledgeChunks = db.knowledgeChunkDao().getAll(),
                experiences = db.experienceDao().getAll(),
                milestones = db.milestoneDao().getAll(),
                agentMessages = db.agentMessageDao().getAll(),
                // P0-10: 此前缺失的实体(换机恢复丢数据)
                quickNotes = db.quickNoteDao().getAll(),
                worldBookEntries = db.worldBookDao().getAll(),
                conversationEvents = db.conversationEventDao().getAll(),
                conversationTurns = db.conversationTurnDao().getAll(),
                conversationCommandReceipts = db.conversationCommandReceiptDao().getAll(),
                conversationSelections = db.conversationSelectionDao().getAll(),
                conversationDisplaySlots = db.conversationDisplaySlotDao().getAll(),
                messageParts = db.messagePartDao().getAll(),
                messageOutboxes = db.messageOutboxDao().getAll(),
                translateHistories = db.translateHistoryDao().getAll(),
                knowledgeBases = db.knowledgeBaseDao().getAll(),
                knowledgeFolders = db.knowledgeFolderDao().getAll(),
                subagentThreads = db.subagentThreadDao().getAll(),
                toolRounds = db.toolRoundDao().getAll(),
                sessionBranchHeads = db.sessionBranchHeadDao().getAll(),
                assistantRelationships = db.assistantRelationshipDao().getAll(),
                sessionTodos = db.sessionTodoDao().getAll(),
                pendingThoughts = db.pendingThoughtDao().getAll(),
                proactiveOutcomes = db.proactiveOutcomeDao().getAll(),
                proactiveRelations = db.proactiveRelationDao().getAll(),
                proactiveBacklogDispatches = backlogSnapshot.dispatches,
                proactiveBacklogSchedule = backlogSnapshot.schedule,
                sessionProactivePreferences = db.sessionProactivePreferenceDao().getAll(),
                botBindings = db.botBindingDao().getAll(),
                botTasks = db.botTaskDao().getAll(),
                botTaskRuns = db.taskRunDao().getAll(),
                botTaskSteps = db.taskStepDao().getAll(),
                botEvents = db.botEventDao().getAll(),
                botApprovals = db.approvalRequestDao().getAll(),
                botPublications = db.publicationOutboxDao().getAll(),
                botAnnotations = db.botAnnotationDao().getAll(),
                botMessageCards = db.botMessageCardDao().getAll(),
                botRoutines = db.botRoutineDao().getAll(),
                routineWorkflows = db.routineWorkflowRunDao().getAll(),
                agentWatchers = db.agentWatcherDao().getAll(),
                agentGoals = db.agentGoalDao().getAll(),
                remoteComputeNodes = db.remoteComputeNodeDao().getAll(),
                sessionTerms = db.sessionTermDao().getAll(),
                groupChatMemories = db.groupChatMemoryDao().getAll(),
                // v2.6.8 / v2.6.9: 卡片实体。走 DAO 全量查询（Room 生成的映射，
                // 实体加列不会再静默丢字段）。导出即按停靠顺序定序。
                cardEntities = db.cardEntityDao().getAll().map { it.toRecord() }.inDockOrder(),
                // Media Studio：单 JSON 导出与回滚恢复点共用同一快照，漏传会在回滚时清空生成记录。
                mediaGenTasks = db.mediaGenDao().getAllTasks(),
                mediaGenAssets = db.mediaGenDao().getAllAssets(),
                knowledgeV2Portable = io.zer0.muse.knowledge.backup.KnowledgePortableBackupService(
                    v2Dao = db.knowledgeV2Dao(),
                    folderDao = db.knowledgeFolderV2Dao(),
                    jobDao = db.knowledgeJobDao(),
                ).export(),
            )
        }
        val sessions = snap.sessions
        val allMessages = snap.allMessages
        // memory 数据(4 张表)
        val sessionSummaries = memoryDb.sessionSummaryDao().getAll()
        val contextCheckpoints = memoryDb.contextCheckpointDao().getAll()
        val compiledSections = memoryDb.compiledSectionDao().getAll()
        val scopedCompiledSections = memoryDb.scopedCompiledSectionDao().getAll()
        val dailyState = memoryDb.dailyStateDao().getAll()
        val facts = factDb.factDao().getAll()
        val assistants = snap.assistants
        val lorebooks = snap.lorebooks
        val skills = snap.skills
        val artifacts = snap.artifacts
        val quickMessages = snap.quickMessages
        val promptInjections = snap.promptInjections
        val folders = snap.folders
        val groupChats = snap.groupChats
        val groupChatMessages = snap.groupChatMessages
        val scheduledTasks = snap.scheduledTasks
        val scheduledTaskExecutions = snap.scheduledTaskExecutions
        val knowledgeDocs = snap.knowledgeDocs
        val knowledgeChunks = snap.knowledgeChunks
        val experiences = snap.experiences
        val milestones = snap.milestones
        val agentMessages = snap.agentMessages
        // P0-10: 此前缺失的实体
        val quickNotes = snap.quickNotes
        val worldBookEntries = snap.worldBookEntries
        val conversationEvents = snap.conversationEvents
        val conversationTurns = snap.conversationTurns
        val conversationCommandReceipts = snap.conversationCommandReceipts
        val conversationSelections = snap.conversationSelections
        val conversationDisplaySlots = snap.conversationDisplaySlots
        val messageParts = snap.messageParts
        val messageOutboxes = snap.messageOutboxes
        val translateHistories = snap.translateHistories
        val knowledgeBases = snap.knowledgeBases
        // AUD-20261011-NDJSON-FOLDERS: 快照已读到 folders,但此前 Backup(...) 构造漏传 ——
        // 单 JSON 导出丢文件夹,且 recovery point(本函数产物)回滚会清空全部文件夹。
        val knowledgeFolders = snap.knowledgeFolders
        val knowledgeV2Portable = snap.knowledgeV2Portable
        val subagentThreads = snap.subagentThreads
        val toolRounds = snap.toolRounds
        val sessionBranchHeads = snap.sessionBranchHeads
        val assistantRelationships = snap.assistantRelationships
        // v2.6.7 fix (AUDIT F2): DbSnapshot 已读到待办，但构造 Backup 时漏传。
        // 单 JSON 导出会丢；且本函数同时是恢复失败回滚的快照来源。
        val sessionTodos = snap.sessionTodos
        val proactiveBacklogDispatches = snap.proactiveBacklogDispatches
        val proactiveBacklogSchedule = snap.proactiveBacklogSchedule
        val botBindings = snap.botBindings
        val botTasks = snap.botTasks
        val botTaskRuns = snap.botTaskRuns
        val botTaskSteps = snap.botTaskSteps
        val botEvents = snap.botEvents
        val botApprovals = snap.botApprovals
        val botPublications = snap.botPublications
        val botAnnotations = snap.botAnnotations
        val botMessageCards = snap.botMessageCards
        val botRoutines = snap.botRoutines
        val routineWorkflows = snap.routineWorkflows
        val agentWatchers = snap.agentWatchers
        val agentGoals = snap.agentGoals
        val sessionProactivePreferences = snap.sessionProactivePreferences
        val sessionTerms = snap.sessionTerms
        val groupChatMemories = snap.groupChatMemories
        // v2.6.8: 卡片实体（停靠卡 / 悬浮卡）。buildBackup 同时是恢复失败回滚的 recovery point
        // 来源，漏传就会在回滚时清空用户全部卡片。
        val cardEntities = snap.cardEntities
        // Media Studio 生成记录与资产行（单 JSON 导出与回滚恢复点共用）。
        val mediaGenTasks = snap.mediaGenTasks
        val mediaGenAssets = snap.mediaGenAssets
        val remoteComputeNodes = sanitizeRemoteComputeNodesForExport(snap.remoteComputeNodes, includeSecrets)
        // P0-10: 子助手分库(facts_<id>.db)
        val scopedFacts = listScopedFactDbIds().associateWith { id ->
            readScopedFacts(id)
        }.filterValues { it.isNotEmpty() }
        // 设置快照
        val settingsSnapshot = settings.exportSettingsSnapshot(includeSecrets)
        // v4: 文件型存储快照(渠道/连接器/批注/收件箱/插件)
        val fileStores = readFileStores()
        // v4.1: 目录型文件快照(笔记附件/头像)
        val binaryFiles = readBinaryFiles()

        return Backup(
            version = 5,
            exportedAt = System.currentTimeMillis(),
            sessions = sessions,
            messages = allMessages,
            sessionSummaries = sessionSummaries,
            contextCheckpoints = contextCheckpoints,
            dailyStates = dailyState,
            compiledSections = compiledSections,
            scopedCompiledSections = scopedCompiledSections,
            facts = facts,
            assistants = assistants,
            lorebooks = lorebooks,
            skills = skills,
            artifacts = artifacts,
            quickMessages = quickMessages,
            promptInjections = promptInjections,
            folders = folders,
            groupChats = groupChats,
            groupChatMessages = groupChatMessages,
            scheduledTasks = scheduledTasks,
            scheduledTaskExecutions = scheduledTaskExecutions,
            knowledgeDocs = knowledgeDocs,
            knowledgeChunks = knowledgeChunks,
            experiences = experiences,
            milestones = milestones,
            agentMessages = agentMessages,
            quickNotes = quickNotes,
            worldBookEntries = worldBookEntries,
            conversationEvents = conversationEvents,
            conversationTurns = conversationTurns,
            conversationCommandReceipts = conversationCommandReceipts,
            conversationSelections = conversationSelections,
            conversationDisplaySlots = conversationDisplaySlots,
            messageParts = messageParts,
            messageOutboxes = messageOutboxes,
            scopedFacts = scopedFacts,
            translateHistories = translateHistories,
            knowledgeBases = knowledgeBases,
            knowledgeFolders = knowledgeFolders,
            subagentThreads = subagentThreads,
            toolRounds = toolRounds,
            sessionBranchHeads = sessionBranchHeads,
            assistantRelationships = assistantRelationships,
            sessionTodos = sessionTodos,
            proactiveBacklogDispatches = proactiveBacklogDispatches,
            proactiveBacklogSchedule = proactiveBacklogSchedule,
            botBindings = botBindings,
            botTasks = botTasks,
            botTaskRuns = botTaskRuns,
            botTaskSteps = botTaskSteps,
            botEvents = botEvents,
            botApprovals = botApprovals,
            botPublications = botPublications,
            botAnnotations = botAnnotations,
            botMessageCards = botMessageCards,
            botRoutines = botRoutines,
            routineWorkflows = routineWorkflows,
            agentWatchers = agentWatchers,
            agentGoals = agentGoals,
            remoteComputeNodes = remoteComputeNodes,
            sessionTerms = sessionTerms,
            sessionProactivePreferences = sessionProactivePreferences,
            groupChatMemories = groupChatMemories,
            cardEntities = cardEntities,
            mediaGenTasks = mediaGenTasks,
            mediaGenAssets = mediaGenAssets,
            settingsSnapshot = settingsSnapshot,
            fileStores = fileStores,
            binaryFiles = binaryFiles,
            knowledgeV2Portable = knowledgeV2Portable,
        )
    }

    /**
     * 把 [Backup] 应用到所有 DB(供本地导入和云端恢复复用)。
     * v3: 恢复所有 MuseDb 用户数据表 + DataStore 设置快照。
     *
     * 问题7.1: 跨三个独立 DB 的事务中途失败会导致数据全丢。
     * 改造为"导入前快照 + 失败回滚":先 buildBackup() 拿当前数据快照,
     * 任一 DB 写入抛异常时用快照重新 apply 一次,尽力恢复导入前状态。
     * 问题7.2: 入口先调用 [migrateBackup] 做版本迁移(v1/v2 → v3)。
     * 问题7.3: 恢复 settingsSnapshot 时过滤掉设备相关 key。
     *
     * @return 导入的会话数 + 消息数
     */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    private suspend fun applyBackup(backup: Backup): Pair<Int, Int> {
        require(backup.hasAnyData()) { "空备份文件,已拒绝导入" }
        // 问题7.2: 版本迁移(v1/v2 → v3),Backup data class 字段都有默认值,补 version 即可
        val migrated = migrateBackup(backup)
        val journalEntry = restoreJournal.begin(
            restoreId = "restore-${UUID.randomUUID()}",
            sourceHash = backupHash(migrated),
            backupVersion = migrated.version,
        )
        var currentJournal = journalEntry
        return try {
            currentJournal = restoreJournal.advance(currentJournal, RestoreJournal.Phase.STAGING)
            // 先持久化目标与导入前恢复点；这样跨库提交中途进程被杀后仍能回滚。
            captureLocalRecoveryCredentials(currentJournal)
            val preImportSnapshot = buildBackup()
            restoreStagingStore.writeTarget(currentJournal, migrated)
            restoreStagingStore.writeRecoveryPoint(currentJournal, preImportSnapshot)
            currentJournal = restoreJournal.advance(currentJournal, RestoreJournal.Phase.VALIDATING)
            currentJournal = restoreJournal.advance(currentJournal, RestoreJournal.Phase.COMMITTING)
            val imageFilesBeforeRestore = messageImageStore.snapshotStoredFilePaths()
            val result = applyBackupInternal(migrated)
            currentJournal = restoreJournal.advance(
                currentJournal,
                RestoreJournal.Phase.REBUILDING,
                completedStores = setOf(
                    RestoreJournal.Store.MUSE_DB,
                    RestoreJournal.Store.MEMORY_DB,
                    RestoreJournal.Store.FACT_DB,
                    RestoreJournal.Store.SETTINGS,
                ),
            )
            try {
                sessionRepository.rebuildFtsIndex()
            } catch (error: Exception) {
                Logger.w("BackupService", "恢复后 FTS 重建失败，保留恢复账本: ${error.message}", error)
                throw error
            }
            invalidateRagAfterRestore()
            currentJournal = restoreJournal.advance(
                currentJournal,
                RestoreJournal.Phase.REBUILDING,
                completedStores = currentJournal.completedStores + RestoreJournal.Store.FTS,
            )
            restoreJournal.complete(currentJournal)
            restoreStagingStore.cleanup(currentJournal)
            pruneRestoredMessageImages(imageFilesBeforeRestore)
            result
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            if (!discardUncommittedRestore(currentJournal) && !rollbackAfterRestoreFailure(currentJournal, e)) {
                restoreJournal.fail(currentJournal, e)
            }
            throw e
        } catch (e: Exception) {
            if (!discardUncommittedRestore(currentJournal) && !rollbackAfterRestoreFailure(currentJournal, e)) {
                restoreJournal.fail(currentJournal, e)
            }
            throw e
        }
    }

    /**
     * 对恢复失败统一执行持久化 recovery point 回滚。
     *
     * 该路径覆盖目标 DB 写入失败和 FTS 重建失败；回滚本身使用 NonCancellable，
     * 避免用户停止或进程内取消把恢复点再次留在半提交状态。回滚失败时保留账本
     * 与副本，供下一次启动继续诊断/处理。
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun rollbackAfterRestoreFailure(entry: RestoreJournal.Entry, originalError: Throwable): Boolean =
        withContext(kotlinx.coroutines.NonCancellable) {
            val recovery = restoreStagingStore.readRecoveryPoint(entry)
            if (recovery == null) {
                Logger.e("BackupService", "恢复失败且找不到持久化 recovery point: ${originalError.message}", originalError)
                return@withContext false
            }
            try {
                Logger.w("BackupService", "恢复失败,回滚到持久化 recovery point: ${originalError.message}", originalError)
                val imageFilesBeforeRollback = messageImageStore.snapshotStoredFilePaths()
                var rollbackJournal = restoreJournal.advance(entry, RestoreJournal.Phase.ROLLING_BACK)
                applyJsonRecoveryPoint(entry, recovery)
                sessionRepository.rebuildFtsIndex()
                invalidateRagAfterRestore()
                rollbackJournal = restoreJournal.advance(
                    rollbackJournal,
                    RestoreJournal.Phase.ROLLING_BACK,
                    completedStores = setOf(
                        RestoreJournal.Store.MUSE_DB,
                        RestoreJournal.Store.MEMORY_DB,
                        RestoreJournal.Store.FACT_DB,
                        RestoreJournal.Store.SETTINGS,
                        RestoreJournal.Store.FTS,
                    ),
                )
                restoreJournal.complete(rollbackJournal)
                restoreStagingStore.cleanup(rollbackJournal)
                pruneRestoredMessageImages(imageFilesBeforeRollback)
                true
            } catch (rollbackError: Exception) {
                Logger.e("BackupService", "恢复点回滚失败,保留账本和副本: ${rollbackError.message}", rollbackError)
                false
            }
        }

    /**
     * 启动时恢复上次被进程终止的跨存储导入。
     *
     * 当前协议选择安全优先：任何未完成恢复都回滚到持久化 recovery point，
     * 而不是继续提交可能已经部分写入的 target。这样不会把半套数据误当成新状态。
     * @return 是否发现并处理了一条未完成恢复账本
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun recoverIncompleteRestore(gateAlreadyHeld: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        suspend fun restoreBody(): Boolean {
            val entry = restoreJournal.incompleteEntry() ?: return false
            if (discardUncommittedRestore(entry)) return true
            var current = entry
            return try {
                val imageFilesBeforeRollback = messageImageStore.snapshotStoredFilePaths()
                current = restoreJournal.advance(current, RestoreJournal.Phase.ROLLING_BACK)
                if (entry.recoveryFormat == RestoreJournal.RecoveryFormat.NDJSON) {
                    restoreNdJsonRecoveryPoint(entry)
                } else {
                    val recovery = restoreStagingStore.readRecoveryPoint(entry)
                        ?: error("恢复账本存在，但找不到持久化 recovery point")
                    applyJsonRecoveryPoint(entry, recovery)
                    sessionRepository.rebuildFtsIndex()
                    invalidateRagAfterRestore()
                }
                current = restoreJournal.advance(
                    current,
                    RestoreJournal.Phase.REBUILDING,
                    completedStores = setOf(
                        RestoreJournal.Store.MUSE_DB,
                        RestoreJournal.Store.MEMORY_DB,
                        RestoreJournal.Store.FACT_DB,
                        RestoreJournal.Store.SETTINGS,
                        RestoreJournal.Store.FTS,
                    ),
                )
                restoreJournal.complete(current)
                restoreStagingStore.cleanup(current)
                pruneRestoredMessageImages(imageFilesBeforeRollback)
                Logger.w("BackupService", "启动恢复检查已回滚未完成恢复: phase=${entry.phase}")
                true
            } catch (error: Exception) {
                restoreJournal.fail(current, error)
                Logger.e("BackupService", "启动恢复检查失败，保留恢复副本供诊断: ${error.message}", error)
                false
            }
        }
        if (gateAlreadyHeld) {
            require(io.zer0.common.ProcessWriteGate.restoring) { "恢复闸门未持有" }
            restoreBody()
        } else {
            withBackupImportWriteGate { restoreBody() }
        }
    }

    /**
     * 放弃一个无法回滚的恢复点。
     *
     * 启动自检发现未完成恢复时会尝试回滚；若回滚本身失败（副本缺失、数据库不一致等），
     * 账本会停在 FAILED。`incompleteEntry()` 并不排除 FAILED，因此下次启动会继续
     * 读到同一个坏点并再次失败 —— 用户每次开机都要经历一轮失败恢复。
     *
     * 这里把账本了结（推进到 COMPLETED 后删除），恢复副本文件保留在私有目录供诊断。
     */
    suspend fun abandonIncompleteRestore(cause: Throwable): Boolean = withContext(Dispatchers.IO) {
        val entry = restoreJournal.incompleteEntry() ?: return@withContext false
        resultOf {
            restoreJournal.advance(
                entry,
                RestoreJournal.Phase.FAILED,
                failureReason = "启动回滚失败已放弃: ${cause.message ?: cause::class.java.simpleName}",
            )
        }.onError { msg, t -> Logger.w("BackupService", "记录放弃原因失败: ${t?.message ?: msg}", t) }

        // complete() 会把相位推到 COMPLETED 并删除账本，使启动自检不再命中。
        restoreJournal.complete(restoreJournal.read() ?: entry)
        Logger.w("BackupService", "已放弃未完成恢复 restoreId=${entry.restoreId}，副本保留供诊断")
        true
    }

    /** 计算字节摘要；云端校验针对上传密文，避免泄露或混淆明文内容。 */
    private fun sha256Hex(bytes: ByteArray): String = Hashing.sha256Hex(bytes)

    /** 仅保存备份内容摘要，避免恢复账本持有用户数据或敏感设置。 */
    private fun backupHash(backup: Backup): String {
        val encoded = json.encodeToString(Backup.serializer(), backup)
        return MessageDigest.getInstance("SHA-256")
            .digest(encoded.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
    }

    /**
     * 问题7.2: 备份版本迁移钩子。
     *
     * - v5: 当前版本,无需迁移
     * - v3/v4: 新增文件与调度数据字段走默认空值
     * - v1/v2: 旧版备份仅含 sessions + messages + memory 数据(扩展表为空),
     *   Backup data class 新增字段都有默认值,补 version=5 即可
     * - 未知版本: 警告并按 v4 处理
     */
    private fun migrateBackup(backup: Backup): Backup = when (backup.version) {
        5 -> backup
        4, 3 -> backup.copy(version = 5)
        1, 2 -> {
            Logger.i("BackupService", "迁移备份 v${backup.version} → v5:补默认扩展表字段")
            backup.copy(version = 5)
        }
        else -> {
            Logger.w("BackupService", "未知备份版本 v${backup.version},按当前版本 v5 处理")
            backup.copy(version = 5)
        }
    }

    /**
     * 实际执行清空 + 插入的逻辑(供 [applyBackup] 与回滚复用,不再带回滚)。
     *
     * 注意:此方法跨三个独立 DB 各自开事务,无法做到原子性;调用方([applyBackup])负责回滚。
     */
    private suspend fun applyBackupInternal(backup: Backup): Pair<Int, Int> {
        val restoreAt = System.currentTimeMillis()
        val restoredBacklog = prepareBacklogForRestore(backup, restoreAt)
        val restoredRemoteComputeNodes = encryptRemoteComputeNodesForRestore(backup.remoteComputeNodes)
        // 1. 导入 MuseDb 主表(sessions + messages)
        db.withTransaction {
            clearConversationStateForRestore(db)
            // v2.x 导入预热:恢复的会话首轮以全量历史构建上下文一次
            // 旧小手机已下线:备份里残留的 isMiniPhone 会话与其消息在写入前就丢掉,
            // 不先写库再删(否则它们会以普通会话身份短暂出现在主列表)。
            val miniPhoneSessionIds = backup.sessions.filter { it.isMiniPhone }.map { it.id }.toSet()
            val miniPhoneMessageIds = if (miniPhoneSessionIds.isEmpty()) {
                emptySet()
            } else {
                backup.messages.filter { it.sessionId in miniPhoneSessionIds }.map { it.id }.toSet()
            }
            val miniPhoneTurnIds = if (miniPhoneSessionIds.isEmpty()) {
                emptySet()
            } else {
                backup.conversationTurns.filter { it.sessionId in miniPhoneSessionIds }.map { it.turnId }.toSet()
            }
            if (miniPhoneSessionIds.isNotEmpty()) {
                Logger.w(
                    "BackupService",
                    "跳过 ${miniPhoneSessionIds.size} 条旧小手机会话及其" +
                        " ${backup.messages.count { it.sessionId in miniPhoneSessionIds }} 条消息" +
                        "（该功能已下线，不再作为普通会话恢复）",
                )
            }
            backup.sessions.forEach {
                if (!it.isMiniPhone) db.sessionDao().insert(it.copy(warmupPending = true))
            }
            backup.messages.forEach {
                if (it.sessionId !in miniPhoneSessionIds) db.messageDao().upsert(rebaseMessageAssets(it))
            }

            // v3: 扩展表(在同一事务中清空 + 插入)
            db.assistantDao().deleteAll()
            db.lorebookDao().deleteAll()
            db.skillDao().deleteAll()
            db.artifactDao().deleteAll()
            db.quickMessageDao().deleteAll()
            db.promptInjectionDao().deleteAll()
            db.folderDao().deleteAll()
            db.groupChatMessageDao().deleteAll()
            db.groupChatDao().deleteAll()
            db.scheduledTaskExecutionDao().deleteAll()
            db.scheduledTaskDao().deleteAll()
            db.knowledgeChunkDao().deleteAll()
            db.knowledgeDocDao().deleteAll()
            db.experienceDao().deleteAll()
            db.milestoneDao().deleteAll()
            db.agentMessageDao().deleteAll()
            // P0-10: 此前缺失的实体
            db.quickNoteDao().deleteAll()
            db.worldBookDao().deleteAll()
            db.conversationEventDao().deleteAll()
            db.conversationTurnDao().deleteAll()
            db.conversationCommandReceiptDao().deleteAll()
            db.conversationSelectionDao().deleteAll()
            db.conversationDisplaySlotDao().deleteAll()
            db.messagePartDao().deleteAll()
            db.messageOutboxDao().deleteAll()
            db.translateHistoryDao().deleteAll()
            db.knowledgeBaseDao().deleteAll()
            db.knowledgeFolderDao().deleteAll()
            db.sessionTodoDao().deleteAll()
            db.pendingThoughtWriteDao().deleteAll()
            db.proactiveOutcomeDao().deleteAll()
            db.proactiveRelationDao().deleteAll()
            db.proactiveBacklogDao().deleteAll()
            db.proactiveBacklogScheduleDao().deleteAll()
            db.sessionProactivePreferenceDao().deleteAll()
            db.botRoutineDao().deleteAll()
            db.routineWorkflowRunDao().deleteAll()
            db.agentGoalDao().deleteAll()
            db.agentWatcherDao().deleteAll()
            db.remoteComputeNodeDao().deleteAll()
            // Media Studio 两张表也要清空：只导不恢复等于白备，只恢复不清空会与旧行混合。
            db.mediaGenDao().deleteAllAssets()
            db.mediaGenDao().deleteAllTasks()
            db.botMessageCardDao().deleteAll()
            db.botAnnotationDao().deleteAll()
            db.publicationOutboxDao().deleteAll()
            db.approvalRequestDao().deleteAll()
            db.botEventDao().deleteAll()
            db.taskStepDao().deleteAll()
            db.taskRunDao().deleteAll()
            db.botTaskDao().deleteAll()
            db.botBindingDao().deleteAll()
            db.sessionTermDao().deleteAll()
            db.assistantRelationshipDao().deleteAll()
            db.subagentThreadDao().deleteAll()
            db.toolRoundDao().deleteAll()
            db.sessionBranchHeadDao().deleteAll()
            db.groupChatMemoryDao().deleteAll()
            // v2.6.8: 卡片实体。DAO 已补 deleteAll（v2.6.9），与其它表同口径，
            // 同在 MuseDb 事务内，失败跟随整体回滚。
            db.cardEntityDao().deleteAll()

            backup.assistants.forEach { assistant ->
                db.assistantDao().upsert(
                    assistant.copy(
                        avatarImageUrl = BackupBinaryFiles.rebasePrivateFileReference(
                            assistant.avatarImageUrl,
                            context.filesDir,
                            context.packageName,
                        ),
                    ),
                )
            }
            backup.lorebooks.forEach { db.lorebookDao().upsert(it) }
            backup.skills.forEach { db.skillDao().upsert(it) }
            backup.artifacts.forEach {
                if (it.sessionId !in miniPhoneSessionIds) db.artifactDao().upsert(it.copy(content = rebasePrivatePath(it.content)))
            }
            backup.quickMessages.forEach { db.quickMessageDao().upsert(it) }
            backup.promptInjections.forEach { db.promptInjectionDao().upsert(it) }
            backup.folders.forEach { db.folderDao().insert(it) }
            backup.groupChats.forEach { db.groupChatDao().upsert(it) }
            backup.groupChatMessages.forEach { db.groupChatMessageDao().upsert(rebaseGroupMessageAssets(it)) }
            backup.scheduledTasks.forEach { db.scheduledTaskDao().upsert(it) }
            backup.scheduledTaskExecutions.forEach { db.scheduledTaskExecutionDao().insert(it) }
            backup.knowledgeDocs.forEach { db.knowledgeDocDao().upsert(it) }
            if (backup.knowledgeChunks.isNotEmpty()) db.knowledgeChunkDao().insertAll(backup.knowledgeChunks)
            backup.experiences.forEach { db.experienceDao().upsert(it) }
            backup.milestones.forEach { db.milestoneDao().upsert(it) }
            backup.agentMessages.forEach { db.agentMessageDao().upsert(it) }
            // P0-10: 此前缺失的实体
            backup.quickNotes.forEach { db.quickNoteDao().upsert(it) }
            backup.worldBookEntries.forEach { db.worldBookDao().upsert(it) }
            val filteredConversationEvents = backup.conversationEvents.filter { it.sessionId !in miniPhoneSessionIds }
            if (filteredConversationEvents.isNotEmpty()) {
                val insertedEventIds = db.conversationEventDao().insertAll(filteredConversationEvents)
                check(insertedEventIds.all { it != -1L }) {
                    "备份 conversation_events 存在 eventId/主键冲突，拒绝静默丢失事件"
                }
            }
            backup.conversationTurns.forEach { if (it.sessionId !in miniPhoneSessionIds) db.conversationTurnDao().upsert(it) }
            backup.conversationCommandReceipts.forEach { db.conversationCommandReceiptDao().insert(it) }
            backup.conversationSelections.forEach { db.conversationSelectionDao().insert(it) }
            backup.conversationDisplaySlots.forEach {
                if (it.sessionId !in miniPhoneSessionIds) db.conversationDisplaySlotDao().upsert(it)
            }
            val filteredMessageParts = backup.messageParts.filter { it.messageId !in miniPhoneMessageIds }
            if (filteredMessageParts.isNotEmpty()) db.messagePartDao().upsertAll(filteredMessageParts)
            backup.messageOutboxes.forEach { if (it.sessionId !in miniPhoneSessionIds) db.messageOutboxDao().upsert(it) }
            backup.translateHistories.forEach { db.translateHistoryDao().insert(it) }
            backup.knowledgeBases.forEach { db.knowledgeBaseDao().upsert(it) }
            backup.knowledgeFolders.forEach { db.knowledgeFolderDao().upsert(it) }
            // R9: 恢复知识库 V2 便携备份(完整 revision/目录/绑定/legacy chunks)。
            backup.knowledgeV2Portable?.let { portable ->
                val report = io.zer0.muse.knowledge.backup.KnowledgePortableBackupService(
                    v2Dao = db.knowledgeV2Dao(),
                    folderDao = db.knowledgeFolderV2Dao(),
                    jobDao = db.knowledgeJobDao(),
                ).restore(portable)
                check(report.success) { "知识库 V2 恢复失败: ${report.failureReason}" }
            }
            // v2.6.7: 待办随备份恢复 —— 只导出不恢复等于「备份了但没用」。
            backup.sessionTodos.forEach { db.sessionTodoDao().upsert(it) }
            // v2.6.9: 牵挂账本 / 结果账 / 关系
            backup.pendingThoughts.forEach { db.pendingThoughtDao().upsert(it) }
            backup.proactiveOutcomes.forEach { db.proactiveOutcomeDao().upsert(it) }
            backup.proactiveRelations.forEach { db.proactiveRelationDao().upsert(it) }
            if (restoredBacklog.dispatches.isNotEmpty()) {
                db.proactiveBacklogDao().upsertAll(restoredBacklog.dispatches)
            }
            restoredBacklog.schedule.forEach { db.proactiveBacklogScheduleDao().upsert(it) }
            backup.sessionProactivePreferences.forEach {
                if (it.sessionId !in miniPhoneSessionIds) db.sessionProactivePreferenceDao().upsert(it)
            }
            backup.botBindings.forEach { db.botBindingDao().upsert(it) }
            backup.botTasks.forEach { db.botTaskDao().upsert(normalizeBotTaskForRestore(it, restoreAt)) }
            if (backup.botTaskRuns.isNotEmpty()) {
                db.taskRunDao().upsertAll(backup.botTaskRuns.map { normalizeBotRunForRestore(it, restoreAt) })
            }
            if (backup.botTaskSteps.isNotEmpty()) db.taskStepDao().upsertAll(backup.botTaskSteps)
            if (backup.botEvents.isNotEmpty()) db.botEventDao().upsertAll(backup.botEvents)
            if (backup.botApprovals.isNotEmpty()) db.approvalRequestDao().upsertAll(backup.botApprovals)
            if (backup.botPublications.isNotEmpty()) db.publicationOutboxDao().upsertAll(backup.botPublications)
            if (backup.botAnnotations.isNotEmpty()) db.botAnnotationDao().upsertAll(backup.botAnnotations)
            if (backup.botMessageCards.isNotEmpty()) db.botMessageCardDao().upsertAll(backup.botMessageCards)
            if (backup.botRoutines.isNotEmpty()) db.botRoutineDao().upsertAll(backup.botRoutines)
            backup.routineWorkflows.forEach { db.routineWorkflowRunDao().upsert(normalizeRoutineWorkflowForRestore(it, restoreAt)) }
            if (backup.agentWatchers.isNotEmpty()) db.agentWatcherDao().upsertAll(backup.agentWatchers)
            if (backup.agentGoals.isNotEmpty()) db.agentGoalDao().upsertAll(backup.agentGoals)
            if (restoredRemoteComputeNodes.isNotEmpty()) db.remoteComputeNodeDao().upsertAll(restoredRemoteComputeNodes)
            // Media Studio：清空阶段已 deleteAll，此处必须回填，否则导出内容被丢弃。
            backup.mediaGenTasks.forEach { db.mediaGenDao().upsertTask(it) }
            backup.mediaGenAssets.forEach { db.mediaGenDao().insertAssets(listOf(rebaseMediaAsset(it))) }
            // v2.7.x(E2): 只导出不恢复等于"备份了但没用"。
            backup.sessionTerms.forEach { db.sessionTermDao().upsert(it) }
            // v2.6.7: 角色关系此前只导出不恢复（既有缺口），换机后亲密度/关系标签全丢。
            backup.assistantRelationships.forEach { db.assistantRelationshipDao().upsert(it) }
            backup.subagentThreads.forEach { db.subagentThreadDao().upsert(it) }
            backup.toolRounds.forEach { if (it.turnId !in miniPhoneTurnIds) db.toolRoundDao().upsertAll(listOf(it)) }
            backup.sessionBranchHeads.forEach {
                if (it.sessionId !in miniPhoneSessionIds) db.sessionBranchHeadDao().upsert(it)
            }
            backup.groupChatMemories.forEach { db.groupChatMemoryDao().insert(it) }
            // v2.6.8: 卡片按导出顺序逐条写回。停靠槽位有唯一索引，先校验重复再写，
            // 让坏数据报出可读原因而不是 "UNIQUE constraint failed"。
            // v2.6.9: 清空 + 写回收口到 CardEntityBackup.kt，读写全走 DAO。
            val restoredCardCount = db.replaceCardEntities(backup.cardEntities)
            // v2.6.8: 单 JSON 路径的对账（NDJSON 路径走 verifyInsertedCounts）。
            // 行数不足则抛错，跟其他实体一样 fail-fast 触发 recovery point 回滚。
            verifyCardEntitiesRestored(db, restoredCardCount)
        }

        // 2. 导入 memory 数据(MemoryDb — 5 张表)
        memoryDb.withTransaction {
            memoryDb.sessionSummaryDao().deleteAll()
            memoryDb.contextCheckpointDao().deleteAll()
            memoryDb.dailyStateDao().deleteAll()
            memoryDb.compiledSectionDao().deleteAll()
            memoryDb.scopedCompiledSectionDao().deleteAll()
            backup.sessionSummaries.forEach { memoryDb.sessionSummaryDao().upsert(it) }
            backup.contextCheckpoints.forEach { memoryDb.contextCheckpointDao().upsert(it) }
            backup.dailyStates.forEach { memoryDb.dailyStateDao().upsert(it) }
            backup.compiledSections.forEach { memoryDb.compiledSectionDao().upsert(it) }
            // 旧备份没有 provenance 字段：归一化后打上 legacy 基线，避免把「来路不明」
            // 当成「当前可信」；已知不可用（FAILED/STALE/ORPHANED）的行原样保留。
            backup.scopedCompiledSections.forEach {
                memoryDb.scopedCompiledSectionDao().upsert(
                    io.zer0.memory.runtime.MemoryCompiledProjection.normalizeRestored(it),
                )
            }
        }

        // 3. 导入 facts (FactDb)
        factDb.withTransaction {
            factDb.factDao().deleteAll()
            if (backup.facts.isNotEmpty()) {
                val reset = backup.facts.map { it.copy(id = 0) }
                factDb.factDao().insertAll(reset)
            }
        }

        // 3.5 P0-10: 恢复子助手分库(facts_<id>.db)— 逐库清空 + 写入
        replaceScopedFacts(backup.scopedFacts)

        // 4. 恢复 DataStore 设置快照
        // 问题7.3: 过滤掉设备相关 key(theme_mode 跟随系统、dynamic_color 依赖设备 Material You 等),
        // 避免覆盖目标设备的本地偏好。bool:/int:/long: 前缀也匹配,如 "bool:dynamic_color"。
        if (backup.settingsSnapshot.isNotEmpty()) {
            val filtered = backup.settingsSnapshot.filterKeys { it !in DEVICE_SPECIFIC_KEYS }
            if (filtered.isNotEmpty()) {
                settings.restoreSettingsSnapshot(
                    rewritePrivateSettingReferences(filtered),
                    includeSecrets = SettingsSnapshotPolicy.providerSecretsIncluded(filtered),
                )
            }
        }

        // 5. v4: 恢复文件型存储(渠道/连接器/批注/收件箱/插件)
        writeFileStores(backup.fileStores.filterKeys { it != "workspace_session_mounts.json" })
        io.zer0.muse.workspace.WorkspaceSessionBindingStore(context).restoreSnapshot(
            backup.fileStores["workspace_session_mounts.json"],
            db.sessionDao().observeAll().first().mapTo(mutableSetOf()) { it.id },
        )

        // 5.5 v4.1: 恢复目录型文件(笔记附件/头像)。写失败向上传播 ——
        // 文件型存储与三个 Room 库共享恢复账本,失败才能触发 recovery point 回滚。
        if (backup.binaryFiles.isNotEmpty()) writeBinaryFiles(backup.binaryFiles)

        return backup.sessions.size to backup.messages.size
    }

    private suspend fun pruneRestoredMessageImages(snapshot: Set<String>) {
        pruneMessageImageSnapshot(messageImageStore, snapshot) { readReferencedMessageImagePaths() }
    }

    private suspend fun readReferencedMessageImagePaths(): Set<String>? {
        val referenced = mutableSetOf<String>()
        val encodedPaths = resultOf { db.messageDao().getMessagesWithPersistedImagePaths() }
            .onError { message, error -> Logger.w("BackupService", "消息图片路径查询失败，跳过 sidecar 清理: $message", error) }
            .getOrNull()
        if (encodedPaths == null) return null
        var failedToParse = false
        for (encoded in encodedPaths) {
            val paths = resultOf {
                json.decodeFromString(ListSerializer(String.serializer()), encoded)
            }
                .onError { message, error -> Logger.w("BackupService", "消息图片路径读取失败，跳过 sidecar 清理: $message", error) }
                .getOrNull()
            if (paths == null) {
                failedToParse = true
            } else {
                referenced.addAll(paths)
            }
        }
        return if (failedToParse) null else referenced
    }

    /**
     * v2.6.0 (AUD-DATA-B34): 入库后对账 —— 核对“真实落库行数”而非仅解析行数。
     *
     * B-34 原实现在事务提交前只比对 meta 声明数与解析数；解析通过但缓冲 flush 的
     * upsert 若因约束冲突等丢记录，对账看不出来，结果是“导入成功但数据半缺失”。
     *
     * 这里对能直接取总量的核心表再核一次：声明数 > 实际入库数即视为导入失败
     * （事务尚未提交，抛出会让整个 MuseDb 事务回滚）。取数失败不阻断导入，
     * 只记日志——对账是增益，不能因为统计接口异常让合法备份无法恢复。
     */
    private suspend fun verifyInsertedCounts(expectedCounts: Map<String, Int>, skippedSessionCount: Int = 0) {
        expectedCounts.forEach { (key, expected) ->
            // 旧小手机会话在写入前就被跳过:对账基数要扣除它们,否则会把"按规则跳过"误判成"丢行"
            val base = if (key == "sessions") expected - skippedSessionCount else expected
            if (base <= 0) return@forEach
            val actual = resultOf {
                when (key) {
                    "sessions" -> db.sessionDao().observeAll().first().size
                    "assistants" -> db.assistantDao().getAll().size
                    "lorebooks" -> db.lorebookDao().getAll().size
                    "skills" -> db.skillDao().getAll().size
                    // 必须与导出侧（getAll()）同口径：observeAllUser() 会排除内建文档，
                    // 新装设备的知识文档全为内建，用它会得到 0，导致自导出的备份无法导回。
                    "knowledgeDocs" -> db.knowledgeDocDao().getAll().size
                    "folders" -> db.folderDao().getAll().size
                    "agentWatchers" -> db.agentWatcherDao().getAll().size
                    "agentGoals" -> db.agentGoalDao().getAll().size
                    "cardEntities" -> db.cardEntityDao().count()
                    // Media Studio 两表同样按 DAO 全量口径核对，与导出侧 getAllTasks/getAllAssets 一致。
                    "mediaGenTasks" -> db.mediaGenDao().getAllTasks().size
                    "mediaGenAssets" -> db.mediaGenDao().getAllAssets().size
                    else -> return@forEach
                }
            }.onError { msg, t ->
                Logger.w("BackupService", "入库对账取数失败($key): $msg", t)
            }.getOrNull() ?: return@forEach
            check(actual >= base) {
                "备份入库数不一致: $key 声明 $base, 实际入库 $actual"
            }
        }
    }
}
