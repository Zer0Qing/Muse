package io.zer0.muse

import io.zer0.ai.ProviderConfigStore
import io.zer0.ai.aiModule
import io.zer0.memory.llm.MemoryLlmClient
import io.zer0.memory.memoryModule
import io.zer0.muse.data.MemoryLlmClientImpl
import io.zer0.muse.data.media.MediaGenerationRoute
import io.zer0.muse.data.media.resolveImageToolDefaults
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.audit.AuditLogger
import io.zer0.muse.data.lorebook.LorebookRepository
import io.zer0.muse.data.preset.PresetProviders
import io.zer0.muse.data.promptinjection.PromptInjectionRepository
import io.zer0.muse.data.quickmsg.QuickMessageRepository
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.session.SessionRepository
import io.zer0.muse.doc.DocumentParser
import io.zer0.muse.ui.chat.ChatViewModel
import io.zer0.muse.web.WebSearchService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.viewmodel.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.util.concurrent.TimeUnit

/**
 * app 模块的 Koin 装配。
 *
 * 注册顺序约定:
 *  1. appModule: SettingsRepository / ProviderConfigStore / MemoryLlmClient / AppScope /
 *                MuseDb / SessionRepository / OkHttpClient / DocumentParser / ToolRegistry / BackupService 等基础组件
 *  2. aiModule: ChatService + ImageService(依赖 ProviderConfigStore + OkHttpClient)
 *  3. memoryModule: Room + 核心服务 + MemoryTicker(依赖 MemoryLlmClient + AppScope)
 *
 * [SettingsRepository] 同时注册为自身和 [ProviderConfigStore] 实现,
 * 这样 ai 模块的 ChatService / ImageService 能通过接口注入。
 * [ChatViewModel] 用 viewModel DSL 注册,UI 用 koinViewModel() 取用。
 */
val appModule = module {
// 插件读会话的唯一通道：会话身份由宿主随调用注入，这里只提供读写入口。
    single { io.zer0.muse.data.plugin.PluginChatBridge(get()) }
    // 插件写消息通道（app.messages）。与只读的 chat 通道分开：写错了是「用户看到假消息」。
    single { io.zer0.muse.data.plugin.PluginMessageBridge(get()) }
    // 插件改外观通道（app.theme）。只开放明暗模式，具体皮肤留给用户自己挑。
    single { io.zer0.muse.data.plugin.PluginAppearanceBridge(get()) }
    // 插件激活桥：启动装配与 PluginScheduleRunner 共用同一个单例。
    // 此前只在 MuseApp 里手工构造，Koin 里没有定义 —— PluginScheduleRunner 解析时直接
    // NoDefinitionFound，启动期整段插件装配失败、后台唤醒也跳过（见真机日志）。
    single {
        io.zer0.muse.data.plugin.PluginActivationBridge(
            context = androidContext(),
            pluginManager = get(),
            appScope = get(),
            settings = get(),
        )
    }
    // 插件定时任务：上次执行时间落盘，进程被杀之后仍能算出"该不该补跑"
    single {
        io.zer0.muse.data.plugin.PluginScheduleRunner(
            pluginManager = get(),
            bridge = get(),
            ledger = io.zer0.muse.data.plugin.PluginCapabilityLedgers.shared(androidContext()),
            settings = get(),
            store = io.zer0.muse.data.plugin.PluginScheduleRunner.PersistentStore(
                io.zer0.muse.data.plugin.PluginScheduleStore.forContext(androidContext()),
            ),
        )
    }
    // 插件调模型：走既有辅助模型路由与 UTILITY 通道；拿不到 SettingsRepository 时回落主对话模型。
    single { io.zer0.muse.data.plugin.PluginModelBridge(get(), getOrNull()) }
    // 启动期一次性写盘在这里触发（而不是在 SettingsRepository.init 里自动跑）：
    // 生产时序不变，但直接构造仓库的单元测试不会再多一个并发后台写手 ——
    // 那正是「跑全量偶发挂一条、单跑必过、每轮换受害者」那族 flaky 的真实成因。
    single { SettingsRepository(androidContext(), get(), get()).also { it.startStartupWork() } }
    single<ProviderConfigStore> { get<SettingsRepository>() }
    single<MemoryLlmClient> { MemoryLlmClientImpl(get(), get(), androidContext()) }
    // v12: LLM 事实去重判定器 — 算法层无法确定的同实体模糊候选交给大模型判断
    single<io.zer0.memory.fact.FactDedupJudge> { io.zer0.muse.data.LlmFactDedupJudge(get()) }

    // 应用级 CoroutineScope: memory ticker 等后台任务用
    single<CoroutineScope> {
        CoroutineScope(SupervisorJob() + Dispatchers.IO + io.zer0.muse.util.GlobalCoroutineExceptionHandler)
    }

    // Phase 5: 统一 OkHttpClient(ai 模块的 ChatService/ImageService 复用)
    // Phase 8.5 修复:加 qualifier 与 Web 搜索 client 区分,避免后者覆盖前者导致图片生成超时
    // v1.39: 用 @Volatile 缓存而非 runBlocking,消除主线程 ANR
    //
    // v2.6.9: client 本身仍是 Koin 单例（只构造一次），但它装的代理不再是 build 时
    // 固定的 proxy()，而是 io.zer0.ai.core.ProxyProvider 的**动态 ProxySelector**。
    // OkHttp 每次建立新连接都会询问 selector，因此用户改代理后新连接立即走新配置，
    // 不需要重启、也不需要重建 client（11 处注入点全部不用改）。
    //
    // 这一改动正是为了解决“浏览器能登、应用连不上”与 Codex 报
    // Invalid content-type: null 的一类成因：旧实现下 client 可能固定在启动时的
    // 直连配置上，用户后配的代理永远不生效。
    single(named("chat")) {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            // v1.114 修复: 思考模型(如 Claude 3.5 thinking)首字延迟可能超过 2 分钟,
            //   readTimeout 120s 会导致思考阶段未输出即超时;此处为 300s(5分钟),足够长思考。
            // C-02: 代码与注释统一(此前注释写 300s 但代码是 120s)。
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            // v2.6.9: 改用动态 ProxyProvider —— 改代理后下一次建连即生效，不用重启
            .also { io.zer0.ai.core.ProxyProvider.applyTo(it) }
            .build()
    }

    // Phase 5: app 的 Room 数据库(会话 + 消息持久化 + Assistant)
    single { MuseDb.get(androidContext()) }
    single { get<MuseDb>().sessionDao() }
    single { get<MuseDb>().messageDao() }
    single { get<MuseDb>().artifactDao() } // v1.43: 会话产物
    single { get<MuseDb>().assistantDao() } // Phase 8.2
    single { get<MuseDb>().lorebookDao() } // Phase 8.5
    single { get<MuseDb>().worldBookDao() } // P1-2: Worldbook 动态世界书
    single { get<MuseDb>().quickMessageDao() } // Phase 8.5
    single { get<MuseDb>().promptInjectionDao() } // Phase 8.5
    single { get<MuseDb>().skillDao() } // Phase 8.8
    single { get<MuseDb>().folderDao() } // Phase 9.1 (M13)
    single { get<MuseDb>().scheduledTaskDao() } // 定时任务
    single { get<MuseDb>().knowledgeDocDao() } // 知识库
    single {
        io.zer0.muse.data.knowledge.BuiltInKnowledgeDocSeeder(
            androidContext(),
            get(),
            ragService = get(),
            ragConfigProvider = { get<io.zer0.muse.data.SettingsRepository>().getRagConfig() },
        )
    }
    single {
        val factProvider = get<io.zer0.memory.fact.FactDbProvider>()
        io.zer0.muse.data.profile.ProfileShardRepository(
            storageDir = java.io.File(androidContext().filesDir, "profile_shards"),
            legacyKnowledgeDocDao = get<MuseDb>().knowledgeDocDao(),
            legacyRagService = getOrNull(),
            currentFacts = { scope ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    factProvider.getFactStore(scope.assistantId)
                        .getByScopeAndSpace(scope.scope, scope.spaceId, includeSuppressed = false)
                        .filter { it.mergedIntoId == null }
                        .map { fact ->
                            io.zer0.muse.data.profile.ProfileShardEngine.ProfileFactInput(
                                id = fact.id,
                                content = fact.fact,
                                category = fact.category,
                                tags = fact.tags,
                                importance = fact.importance.toFloat(),
                                pinned = fact.pinnedAt != null,
                            )
                        }
                }
            },
        )
    }
    single { get<MuseDb>().knowledgeChunkDao() } // v1.54: 知识库分块(RAG)
    single { get<MuseDb>().scheduledTaskExecutionDao() } // P1-7: 定时任务执行历史
    single { get<MuseDb>().groupChatDao() } // v1.30: 群聊
    single { get<MuseDb>().groupChatMessageDao() } // v1.30: 群聊消息
    single { get<MuseDb>().groupChatMemoryDao() } // v2.x: 群聊记忆隔离(独立 fact store)
    single { get<MuseDb>().milestoneDao() } // Phase 2 2B: milestone
    single { get<MuseDb>().agentMessageDao() } // 既有工具系统 port: agent DM
    single { get<MuseDb>().auditLogDao() } // P2-4: 审计日志
    single { get<MuseDb>().quickNoteDao() } // v1.0.17: 快速记录
    // v1.134 P1-1/P1-2: 孤儿组件接入所需的 DAO(AutoBackupHelper / StatsCacheManager 依赖)
    single { get<MuseDb>().autoBackupLogDao() } // 自动备份日志
    single { get<MuseDb>().statsCacheDao() } // 统计缓存
    single { get<MuseDb>().integrityLogDao() } // P3-3: 数据库完整性日志
    single { get<MuseDb>().translateHistoryDao() } // v1.0.17: 翻译历史
    single { get<MuseDb>().patrolLogDao() }
    single { get<MuseDb>().remoteComputeNodeDao() } // v2.7.x: Linux 轻量云电脑节点
    single { get<MuseDb>().mediaGenDao() } // M4: 媒体创作台后台任务与作品库
    single {
        io.zer0.muse.data.media.MediaAssetStorage(
            context = androidContext(),
            httpClient = get(named("chat")),
        )
    }
    single {
        io.zer0.muse.data.media.MediaGenerationManager(
            context = androidContext(),
            dao = get(),
            storage = get(),
            settings = get(),
            imageService = get(),
            videoGenerationService = get(),
        )
    }
    single { get<MuseDb>().agentWatcherDao() } // v2.7.x: 帮你跟进（Watcher）
    // v2.7.x: SSH 自举引擎与本地端口转发（两者共享应用级 CoroutineScope）
    single { io.zer0.muse.computenode.SshBootstrapEngine(androidContext()) }
    single { io.zer0.muse.computenode.SshTunnelManager(get()) }
    // v2.7.x: muse-node 控制面客户端与云电脑生命周期管理（心跳、掉线重连卡、outbox 拉取）
    single {
        io.zer0.muse.computenode.MuseNodeClient(
            baseClient = get<OkHttpClient>(named("chat")),
            tunnelManager = get<io.zer0.muse.computenode.SshTunnelManager>(),
        )
    }
    single {
        io.zer0.muse.computenode.ComputeNodeManager(
            dao = get<io.zer0.muse.data.computenode.RemoteComputeNodeDao>(),
            client = get<io.zer0.muse.computenode.MuseNodeClient>(),
            scope = get<CoroutineScope>(),
        ).also { it.start() }
    }
    // v2.7.x: 统一算力路由（本机 proot / 在线云端节点）
    single {
        io.zer0.muse.computenode.ComputeTargetRouter(
            nodeProvider = { get<io.zer0.muse.data.computenode.RemoteComputeNodeDao>().getAll() },
            snapshotProvider = { get<io.zer0.muse.computenode.ComputeNodeManager>().snapshots.value },
        )
    }
    // v2.7.x: 云端 exec 聚合入口（流式输出同步到工作台终端）
    single {
        io.zer0.muse.computenode.RemoteComputeRuntime(
            router = get<io.zer0.muse.computenode.ComputeTargetRouter>(),
            client = get<io.zer0.muse.computenode.MuseNodeClient>(),
            progressBus = getOrNull(),
        )
    }
    // v2.6.7（P0-1）: 旁路生成上下文构建器 — 让小手机私信走完整生成链路
    // （世界书 / 记忆 / 用户画像 / 提示词注入都生效），不再只做三段字符串拼接。
    single {
        io.zer0.muse.data.moment.MiniContextBuilder(
            systemPromptAssembler = get(),
            lorebookRepository = get(),
            promptInjectionRepository = get(),
            settingsRepository = get(),
            // 动态世界书的关键词触发段；与主对话注册进 hookRegistry 的是同一个类、同一份仓库
            worldBookHook = io.zer0.muse.worldbook.WorldBookHook(get()),
        )
    }
    single { AuditLogger(get()) } // P2-4: 审计日志记录器
    // P3-3: 数据库完整性校验器(供 DebugScreen 触发检查 + 展示最近一次结果)
    single {
        io.zer0.muse.data.stats.IntegrityChecker(
            integrityLogDao = get(),
            dbProvider = { get<MuseDb>().openHelper.writableDatabase },
        )
    }
    single { io.zer0.muse.data.milestone.MilestoneChecker(get(), get(), get()) } // Phase 2 2B: milestone checker
    // Dream 计划生成器：memory 模块只认接口，实现放在 app 层（要调 ChatService）。
    single<io.zer0.memory.dream.MemoryDreamPlanner> {
        io.zer0.muse.memory.LlmMemoryDreamPlanner(get())
    }
    // 统一经验数据源：旧 Room 表只作为一次性导入来源，生产读取全部走 memory 侧的经验库。
    // 标志放这里而不是 importer 里，是为了让导入逻辑能在纯 JVM 测试里跑（不依赖 Android Context）。
    single {
        val migrationPrefs = androidContext().getSharedPreferences("muse_migration", android.content.Context.MODE_PRIVATE)
        io.zer0.muse.data.experience.ExperienceLegacyImporter(
            legacy = get<MuseDb>().experienceDao(),
            target = get(),
            hasRun = { migrationPrefs.getBoolean("experience_legacy_imported", false) },
            markRun = { migrationPrefs.edit().putBoolean("experience_legacy_imported", true).apply() },
        )
    }
    single { io.zer0.muse.data.agentdm.AgentDmRepository(get()) } // 既有工具系统 port: agent DM
    // v1.134 P1-2: 消息图片存储服务,负责 base64 ↔ 文件路径转换,
    // 让大图片落盘到 filesDir/muse_images/,DB 只存路径,避免 messages 表行体积膨胀
    single {
        io.zer0.muse.data.session.MessageImageStore(
            storageDir = java.io.File(androidContext().filesDir, "muse_images"),
        )
    }
    // +MuseDb: 跨表事务(H-SESS1); +SessionMemoryCleanup: 删会话连带清记忆
    // 末尾多注入一个 FolderDao：删除会话时要递减 folders.sessionCount（冗余字段双写）。
    // 默认知识库兜底：普通文件导入写 kb_id="default"，但没有任何路径建过这一行。
    // 缺了它，知识库页面顶层列不出 KB，直接显示「知识库为空」而文档其实都在。
    single { io.zer0.muse.data.knowledge.KnowledgeDefaultKbEnsurer(get()) }
    single { SessionRepository(get(), get(), get(), androidContext(), get(), get(), get(), get(), get(), get()) }
    single { io.zer0.muse.data.artifact.ArtifactRepository(get()) } // v1.43: 会话产物仓库
    single {
        AssistantRepository(get(), androidContext(), get(), get(), get(), get())
    } // Phase 8.2 + v1.0.51 注入 SettingsRepository;P0-10 注入 FactDbProvider(删助手清分库);删除时连带清记忆
    single { LorebookRepository(get()) } // Phase 8.5
    single { io.zer0.muse.worldbook.WorldBookRepository(get()) } // P1-2: Worldbook 动态世界书
    single { QuickMessageRepository(get()) } // Phase 8.5
    single { PromptInjectionRepository(get(), androidContext()) } // Phase 8.5
    single { io.zer0.muse.data.skill.SkillRepository(get(), get<MuseDb>().scopedSkillDao()) }
    single {
        io.zer0.muse.data.session.FolderRepository(get(), get(), get(), androidContext())
    } // Phase 9.1 (M13) +MuseDb: deleteFolder 事务(M-SESS8)
    single {
        io.zer0.muse.data.groupchat.GroupChatRepository(get(), get(), get(), get(), get())
    } // v1.30: 群聊仓库(含 MuseDb 用于跨表事务)+ v2.x 遗留收尾 MessageImageStore
    // v2.x: 群聊记忆隔离仓库(独立 fact store,不污染主记忆)
    single { io.zer0.muse.data.groupchat.GroupChatMemoryRepository(get()) }
    // v2.6.7（P1-1）: 角色关系状态（亲密度 / 意愿档位 / 最近互动）
    single { get<MuseDb>().assistantRelationshipDao() }
    single { io.zer0.muse.data.relationship.AssistantRelationshipRepository(get()) }
    // v2.6.7: 用户偏好学习（硬约束沉淀）
    single { io.zer0.muse.data.PreferenceStore(androidContext()) }
    // v2.6.7: 会话待办持久化（跨会话台账）
    single { get<MuseDb>().sessionTodoDao() }
    single { io.zer0.muse.data.todo.SessionTodoRepository(get()) }
    // v1.95: 表情包库仓库(文件存储,不碰 MuseDb)
    single { io.zer0.muse.data.sticker.StickerLibraryRepository(androidContext()) }

    // v1.120: 开源许可数据加载器(从 assets/licenses/manifest.json 读取依赖清单)
    single { io.zer0.muse.license.LicenseRepository(androidContext()) }

    // PresetProviders 预设供应商
    // v2.6.0: 模型清单以云端目录为准 —— ModelCatalogStore 接入 ModelCatalogRepository
    // 的目录（assets/model-catalog.json + 远端缓存），Codex 等“目录权威”供应商的模型
    // 不再在代码内预置。远端目录刷新后 publishedAt 变化会自动重算。
    single {
        val catalogRepo: io.zer0.muse.data.catalog.ModelCatalogRepository = get()
        io.zer0.muse.data.preset.ModelCatalogStore(
            androidContext(),
            cloudCatalog = { catalogRepo.current() },
        )
    }
    single { PresetProviders(androidContext(), get()) }

    // P2-11: OAuth 凭证隔离 — 独立加密 SP(Keystore AES-256-GCM),
    // 与普通 API Key(SettingsRepository.providers Flow)物理隔离,
    // 仅 OAuthManager + UI(撤销访问)访问
    single { io.zer0.muse.auth.SecureCredentialStore(androidContext()) }

    // P2-10: Provider 插件注册中心(JSON 配置驱动的自定义供应商)
    // v1.134 P1-3: 注入 filesDir/muse_plugins/ 作为持久化目录,App 重启后自动恢复
    single {
        io.zer0.ai.plugin.ProviderPluginRegistry(
            storageDir = java.io.File(androidContext().filesDir, "muse_plugins"),
        )
    }

    // v0.23: 定时任务执行器(后台轮询,每 60s 检查到期任务并执行:调 AI + 写会话 + 通知)
    // H-SC1: executionDao 已移除 — 执行历史+next_run_at 通过 ScheduledTaskDao.@Transaction 原子写入
    // 真正执行改为注入 ChatService / SessionRepository / AssistantRepository(同 ProactiveMessageRunner)
    single {
        io.zer0.muse.schedule.ScheduledTaskRunner(
            get(), get(), get(), get(), androidContext(), get(), get(), get(), get(), get(), toolConfigStore = get(),
        )
    }

    // 主动消息调度(陪伴助手定时主动给用户发消息 + 弹通知)
    // ── v2.6.9 重建：牵挂账本模型 ──
    // 旧 ProactiveMessageRunner 仍在注册（设置页的旧入口与期间共存需要），
    // 新链路走 io.zer0.muse.proactive.ProactiveScheduler，两者不共享调度状态。
    // v2.6.9: 牵挂账本三表 DAO（MuseDb 已建，Koin 侧需要逐个登记）
    single { get<MuseDb>().pendingThoughtDao() }
    single { get<MuseDb>().pendingThoughtWriteDao() }
    single { get<MuseDb>().proactiveOutcomeDao() }
    single { get<MuseDb>().proactiveRelationDao() }
    single { get<MuseDb>().proactiveBacklogDao() }
    single { get<MuseDb>().proactiveBacklogScheduleDao() }
    // 三张表各自的读写口（读写分离：读在巡检热路径，写在记账冷路径）
    single { io.zer0.muse.data.proactive.ProactiveRelationRepository(get()) }
    single {
        io.zer0.muse.data.proactive.ProactiveThoughtRepository(
            readDao = get(),
            writeDao = get(),
        )
    }
    single {
        io.zer0.muse.data.proactive.ProactiveOutcomeRepository(
            dao = get(),
            relations = get(),
        )
    }
    single {
        io.zer0.muse.proactive.ProactiveStores(
            thoughts = get(),
            relations = get(),
            outcomes = get(),
        )
    }
    single { get<MuseDb>().sessionProactivePreferenceDao() }
    single { io.zer0.muse.proactive.ProactiveSessionPreferenceRepository(get()) }
    single {
        io.zer0.muse.proactive.ProactiveSources(
            factStore = get(),
            milestoneDao = get(),
        )
    }
    single {
        io.zer0.muse.proactive.ProactiveRuntime(
            settings = get(),
            sessions = get(),
            assistants = get(),
            notifier = get(),
            generations = get(),
            proactiveSessionPreferences = get(),
        )
    }
    single { io.zer0.muse.data.proactive.ProactiveBacklogRepository(get(), get(), get()) }
    single {
        io.zer0.muse.data.proactive.ProactiveBacklogPublisher(
            database = get<MuseDb>(),
            sessions = get(),
            relations = get(),
            schedule = get(),
        )
    }
    single {
        io.zer0.muse.proactive.ProactiveBacklogDispatcher(
            backlog = get(),
            stores = get(),
            runtime = get(),
            loader = get(),
            composer = get(),
            publisher = get(),
            onCuePublished = { assistantId, sessionId, title, content ->
                if (io.zer0.muse.feature.FeatureFlags.AGENT_BOT) {
                    val repo = get<io.zer0.muse.data.agentbot.AgentBotRepository>()
                    val targetSession = repo.getBindingForAssistant(assistantId)
                        ?.canonicalAgentSessionId
                        ?.takeIf { it.isNotBlank() }
                        ?: sessionId
                    val actions = listOf(
                        io.zer0.muse.data.agentbot.AgentStreamCoordinator.ChoiceOption(
                            id = "cue_follow_up",
                            label = "展开处理这件事",
                            prompt = "继续跟进你刚才提到的「$title」，给我一个可直接执行的方案。",
                        ),
                    )
                    repo.upsertMessageCard(
                        io.zer0.muse.data.agentbot.BotMessageCardEntity(
                            cardId = "cue:${java.util.UUID.randomUUID()}",
                            botId = assistantId,
                            originSessionId = targetSession,
                            cardKind = io.zer0.muse.data.agentbot.BotCardKind.CUE_BRIEFING,
                            title = title,
                            subtitle = content.take(220),
                            payloadJson = io.zer0.common.AppJson.encodeToString(
                                kotlinx.serialization.builtins.ListSerializer(
                                    io.zer0.muse.data.agentbot.AgentStreamCoordinator.ChoiceOption.serializer(),
                                ),
                                actions,
                            ),
                        ),
                    )
                }
            },
        )
    }
    single { io.zer0.muse.proactive.ProactiveNotificationRecovery(get(), get()) }
    single {
        io.zer0.muse.proactive.ProactiveBacklogWorkScheduler(
            context = androidContext(),
            dispatcher = get(),
            notifications = get(),
            scope = get(),
        )
    }
    single { io.zer0.muse.ui.theme.ThemeScheduler.create(androidContext(), get<SettingsRepository>()) }
    single { io.zer0.muse.data.assistant.AgentDirectiveStore.of(androidContext()) }
    single {
        io.zer0.muse.proactive.ProactiveComposer(
            chatService = get(),
            promptAssembler = get(),
            // 传取用器而不是实例：装配时才算，避免这里把读盘提前到 Koin 建图阶段。
            directiveStoreProvider = { get() },
        )
    }
    // 四路触发源(定时 / Worker / 回前台 / 手动)共用这一份单飞闸。
    // 必须是单例：各拿一份就等于各有一道闸,等于没有闸。
    single { io.zer0.muse.proactive.ProactiveCycleGuard() }
    single {
        io.zer0.muse.proactive.ProactiveContextLoader(
            stores = get(),
            runtime = get(),
            sources = get(),
        )
    }
    single {
        io.zer0.muse.proactive.ProactiveCycleRunner(
            stores = get(),
            runtime = get(),
            loader = get(),
            composer = get(),
            guard = get(),
            backlog = get(),
            backlogWorkScheduler = get(),
        )
    }
    single {
        io.zer0.muse.proactive.ProactiveScheduler(
            stores = get(),
            cycle = get(),
            appScope = get(),
            appContext = androidContext(),
            settings = get(),
        )
    }
    // 依赖顺序:SettingsRepository / ChatService(ai 模块) / SessionRepository / AssistantRepository /
    //         MuseNotificationManager / ProactiveScoreEngine / ExperienceRepository / MilestoneDao /
    //         LorebookRepository / FactStore(memory 模块) / UserActivityProfile / Context / AppScope 等运行时依赖
    // v2.0 重构:接入 ExperienceRepository / MilestoneDao / LorebookRepository / FactStore,
    //           用于巡检上下文构造(5.3/5.10)与新记忆/里程碑/经验差量检测
    // v2.1: 接入 UserActivityProfile,用活跃度/对话连续性/情绪三因子自适应调度替换随机偏移
    single { io.zer0.muse.schedule.UserActivityProfile(androidContext()) }

    // v1.x: 问候语个性化提醒生成器(LLM 生成,失败回退规则版)
    single { io.zer0.muse.schedule.GreetingHintGenerator(get()) }
    // v1.x: 每日总结唯一生成入口：首页前台补偿与 WorkManager 共用同一服务。
    single {
        io.zer0.muse.schedule.DailySummaryService(
            settings = get(),
            sessionRepository = get(),
            factStore = get(),
            chatService = runCatching { get<io.zer0.ai.ChatService>() }.getOrNull(),
            notificationManager = runCatching {
                get<io.zer0.muse.notification.MuseNotificationManager>()
            }.getOrNull(),
            appContext = androidContext(),
        )
    }

    // v1.30: 群聊调度(用户发消息后串行触发各 Agent 轮转发言)
    // v1.111: 接 appScope/appContext/chatGenerationManager,群聊轮转运行于 appScope,切页/后台不中断
    // 改造 1: 接 SkillExecutor,群聊关联团队且有 workflow 时委托 TeamWorkflowExecutor
    // ActivityHub: 接 GroupChatActivityHub,轮转各阶段 upsert agent 状态(UI 实时展示活动 chip)
    // v1.202: 接 DelegationChainTracker,invokeAgent 中同步链路状态(主会话 UI 可见群聊执行过程)
    single { io.zer0.muse.ui.groupchat.GroupChatActivityHub() }
    // v2.x: 末尾追加 GroupChatMemoryRepository,用于群聊记忆隔离(agent 回复摘要写入独立 fact store)
    // v1.0.53: 追加 SystemPromptAssembler,用于在群聊 system prompt 中注入长期记忆和群聊记忆
    single {
        io.zer0.muse.schedule.GroupChatScheduler(
            get(),
            get(),
            get(),
            get(),
            get(),
            androidContext(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
        )
    }

    // v1.43: 应用级聊天生成管理器(切页/后台保持生成不中断)
    single { io.zer0.muse.schedule.ChatGenerationManager(get(), get(), androidContext()) }

    // v1.x: 会话级资源管理器(引用计数 + idle 清理),依赖应用级 appScope(Koin 注册的 CoroutineScope)
    single { io.zer0.muse.session.ConversationSessionManager(get()) }
    // v1.x: 统一登记 LLM/工具/审批/浏览器/子 Agent 等执行资源，供取消和 late-result fencing 使用。
    single { io.zer0.muse.session.SessionExecutionRegistry() }

    // v1.0.15: 网络状态监听器(StreamInterrupted 自动重连 + UI 网络状态显示依赖)
    single { io.zer0.muse.network.NetworkMonitor(androidContext()) }

    // 对话压缩器(分块并行 LLM 摘要 + 独立便宜模型,供 ContextCompressTransformer 使用)
    // 依赖 ChatService + SettingsRepository,通过 compressModelId 配置独立便宜模型
    single { io.zer0.muse.transformer.ConversationCompressor(get(), get()) }

    // v1.98: 云备份自动定时上传调度器(每 10 分钟检查是否到期)
    single { io.zer0.muse.schedule.CloudBackupScheduler(get(), get(), get(), get()) }

    // Phase 3 3E: 定时消息管理器
    single { io.zer0.muse.data.schedule.PendingMessageManager(androidContext()) }

    // Phase 4 4A: 账户系统管理器
    // v1.134 P1-3: 移除 CloudSyncManager(原 Phase 4 4B 孤儿组件,TODO 空实现,
    // 真正的云备份由 CloudBackupScheduler + BackupService.exportToCloud 承担)
    // Phase 4 4C: API 配额管理器

    // v1.134 P1-1: 自动备份助手(原 v1.107 孤儿组件,本次接入 Koin + WorkManager 调度)
    // 依赖 AutoBackupLogDao + Context + MessageDao + SettingsRepository,由 AutoBackupWorker 每日拉起
    single {
        io.zer0.muse.data.stats.AutoBackupHelper(
            autoBackupLogDao = get(),
            context = androidContext(),
            messageDao = get(),
            settings = get(),
            museDb = get(),
            memoryDb = get(),
            factDb = get(),
        )
    }
    // v1.134 P1-2: 统计缓存管理器(原 v1.107 孤儿组件,本次接入 Koin + WorkManager 调度)
    // 依赖 StatsCacheDao + MessageDao + SessionDao,由 StatsCacheWorker 每日拉起
    single {
        io.zer0.muse.data.stats.StatsCacheManager(
            statsCacheDao = get(),
            messageDao = get(),
            sessionDao = get(),
        )
    }
    // Phase 4 4D: 主动消息评分引擎

    // v1.0.47 P9: 移除 McpExtensionRegistry(原 Phase 5 5E 孤儿组件,三个扩展均为 stub,
    // isAvailable=false 永不启用,execute 永远返回 Error,无任何外部调用方)

    // Phase 6 6E: 本地分析追踪器
    single { io.zer0.muse.data.analytics.LocalAnalyticsTracker(androidContext()) }
    // 模型能力目录仓库(内置 asset / 本地缓存 / 远程 museai.ltd 三层 + 降级链)
    single { io.zer0.muse.data.catalog.ModelCatalogRepository(androidContext()) }

    // 既有工具系统实现:会话文件管理器
    single { io.zer0.muse.data.session.SessionFileManager(androidContext()) }
    // v2.0: 卡片数据存储(show_card / update_card_data 的数据绑定)
    single { io.zer0.muse.data.card.CardDataStore(androidContext()) }
    single { io.zer0.muse.data.card.ChecklistStateStore(androidContext().filesDir) }
    single {
        io.zer0.muse.data.card.CardSilentAiCoordinator(
            chatService = getOrNull(),
            assistantRepository = getOrNull(),
            cardDataStore = getOrNull(),
            cardEntityDao = getOrNull<MuseDb>()?.cardEntityDao(),
        )
    }
    // 既有工具系统实现:工具注册器(注册 pin/experience/search_memory/todo/card/notify/status 工具)
    // v1.202: 注入 SkillExecutor / SubagentThreadStore / DeferredResultStore / appScope,
    //         供 SubagentTool(launch/reply/close 三件套)使用
    single {
        // v2.x: token 用量自查需要会话维度的用量（usage_records 没有会话列）。
        val sessionRepository = get<SessionRepository>()
        io.zer0.muse.tools.AgentToolsRegistrar(
            toolRegistry = get(),
            experienceRepository = get(),
            settings = get(),
            notificationManager = get(),
            context = androidContext(),
            skillExecutor = get(),
            subagentThreadStore = get(),
            deferredResultStore = get(),
            appScope = get(),
            subagentRunner = get(),
            cardDataStore = get(),
            // v2.6.7: tool_status 需要读三层通道就绪状态。
            // 用 getOrNull：测试环境/未装配自动化模块的宿主不应因为缺这一个依赖就整体崩，
            // 而 ToolStatusTool 在拿不到 manager 时本来就不注册（宁可不提供也不给假状态）。
            automationManager = getOrNull(),
            // v2.6.9: 牵挂账本，供 note_thought 写入。
            proactiveThoughtStore = getOrNull(),
            // v2.x: token 用量自查。用量流水与消息表都在 MuseDb 里；上下文占用由
            // ChatViewModel 绑定的探针提供，未打开对话时自动省略该行。
            usageRecordDao = get<MuseDb>().usageRecordDao(),
            sessionUsageReader = { sessionId ->
                sessionRepository.getUsageTotalsBySession(sessionId).let { row ->
                    io.zer0.muse.tools.TokenUsageTool.SessionUsage(
                        requests = row.requests,
                        promptTokens = row.promptTokens,
                        completionTokens = row.completionTokens,
                    )
                }
            },
            contextOccupancy = { io.zer0.muse.ui.chat.ContextOccupancyProbe.current() },
            // facts 表查不到时回落到编译摘要（注入提示词的 TODAY/WEEK/LONGTERM 散文）。
            // 用 getOrNull：没有装配记忆编译的单测/宿主里不回落，而不是启动就崩。
            compiledSummarySearch = getOrNull<io.zer0.memory.compile.MemoryCompiler>()?.let { compiler ->
                io.zer0.muse.tools.SearchMemoryTool.CompiledSummarySearch { query, scope, spaceId, limit ->
                    compiler.searchCompiledSections(query, scope, spaceId, limit)
                }
            },
            // 记忆读写只有一条生产入口；缺它就该启动失败，而不是悄悄退回直接 store。
            memoryUseCases = get<io.zer0.memory.runtime.MemoryUseCases>(),
        )
    }
    // v2.x: current-session original conversation recall, scoped by host context.
    single {
        io.zer0.muse.tools.ConversationSearchToolsRegistrar(
            toolRegistry = get(),
            sessionRepository = get(),
            settings = get(),
        )
    }
    // v1.0.52 P2-1: Passive Subagent 运行器(同步阻塞式独立子 agent,完整工具循环)
    // B2-04: 子代理审批路由(主会话注册 delegate,子代理复用同一审批链路)
    single { io.zer0.muse.tools.ToolApprovalRouter() }

    // ── Agent 中枢（Task 1 账本 + Task 2 执行器）────────────────────────
    // 仓储是唯一写入口：状态转移、事件生成、审批 CAS 全在这里。
    single {
        val database = get<io.zer0.muse.data.session.MuseDb>()
        val settings = get<io.zer0.muse.data.SettingsRepository>()
        val connections = io.zer0.muse.web.a2a.A2aConnectionStore.forApplication(androidContext())
        val channels = get<io.zer0.muse.channel.ChannelManager>()
        val channelWorkflows = get<io.zer0.muse.channel.ChannelWorkflowTickets>()
        io.zer0.muse.data.agentbot.AgentBotRepository(
            daos = io.zer0.muse.data.agentbot.AgentBotRepositoryDaos(
                task = database.botTaskDao(),
                run = database.taskRunDao(),
                step = database.taskStepDao(),
                event = database.botEventDao(),
                approval = database.approvalRequestDao(),
                publication = database.publicationOutboxDao(),
                binding = database.botBindingDao(),
                annotation = database.botAnnotationDao(),
                card = database.botMessageCardDao(),
                routine = database.botRoutineDao(),
            ),
            runtime = io.zer0.muse.data.agentbot.AgentBotRepositoryRuntime(
                database = database,
                isRemoteRoutineAllowed = { access ->
                    if (access.owner == io.zer0.muse.channel.CHANNEL_WORKFLOW_OWNER) {
                        channels.refresh()
                        channelWorkflows.authorizes(access, channels.channels.value)
                    } else {
                        val config = settings.webServerConfigFlow.first()
                        config.enabled && io.zer0.muse.web.a2a.a2aIdentityDigest(config.jwtSecret) == access.signingScope &&
                            connections.getActive(access.owner, access.signingScope)?.workflowRunGrant == access.grant
                    }
                },
            ),
        )
    }

    single {
        io.zer0.muse.data.agentbot.BotAnnotationService(
            dao = get<io.zer0.muse.data.session.MuseDb>().botAnnotationDao(),
        )
    }

    single { io.zer0.muse.data.agentbot.LiveMissionProgressBus() }
    single { io.zer0.muse.data.agentbot.AgentModelRouter(androidContext()) }
    single { io.zer0.muse.data.agentbot.AgentSquadIdentityStore(androidContext()) }
    single { io.zer0.muse.data.agentbot.AgentTeachRecorder() }

    single {
        io.zer0.muse.data.agentbot.AgentCapabilityPromptBuilder(
            runtimeReadyProvider = { io.zer0.muse.runtime.RuntimeBridge.isReady(androidContext()) },
            deviceProfileProvider = {
                runCatching {
                    val perm = getOrNull<io.zer0.muse.automation.core.AutomationManager>()?.permissionState?.value
                    val runtimeReady = io.zer0.muse.runtime.RuntimeBridge.isReady(androidContext())
                    val vdActive = io.zer0.muse.automation.vdisplay.VirtualDisplayHandoffRegistry
                        .list(System.currentTimeMillis()).isNotEmpty()
                    io.zer0.muse.automation.capability.DeviceCapabilityProfile.fromFlags(
                        accessibility = perm?.accessibilityEnabled == true,
                        shizuku = perm?.shellEnabled == true,
                        root = perm?.rootEnabled == true,
                        virtualDisplay = vdActive || perm?.shellEnabled == true || perm?.rootEnabled == true,
                        nodeRuntime = runtimeReady,
                        sandboxAvailable = runtimeReady,
                    )
                }.getOrNull()
            },
            activeChannelsProvider = {
                getOrNull<io.zer0.muse.channel.ChannelManager>()?.channels?.value
                    ?.filter { it.enabled }
                    ?.map { it.name.ifBlank { it.platform.name } }
                    .orEmpty()
            },
            squadRosterProvider = {
                val identities = get<io.zer0.muse.data.agentbot.AgentSquadIdentityStore>()
                getOrNull<io.zer0.muse.data.assistant.AssistantRepository>()?.getAll().orEmpty().map { a ->
                    io.zer0.muse.data.agentbot.AgentCapabilityPromptBuilder.SquadMemberSummary(
                        id = a.id,
                        name = a.name,
                        roleHint = identities.specialtyOf(a.id),
                    )
                }
            },
            cloudComputersProvider = {
                get<io.zer0.muse.computenode.ComputeTargetRouter>().summaries()
            },
            promptLoader = getOrNull(),
            settingsRepository = getOrNull(),
        )
    }

    single {
        io.zer0.muse.data.agentbot.AgentStreamCoordinator(
            streamingClient = io.zer0.muse.data.agentbot.AgentStreamCoordinator.fromChatService(
                get<io.zer0.ai.ChatService>(),
            ),
            publication = get(),
            governor = get(),
            dependencies = io.zer0.muse.data.agentbot.AgentStreamCoordinatorDependencies(
                toolRegistry = get(),
                skillRepository = get(),
                skillExecutorProvider = { get<io.zer0.muse.tools.SkillExecutor>() },
                toolConfigStore = get(),
                settings = get(),
                ragService = get(),
                assistantRepository = get(),
                agentBotRepository = get(),
            ),
        )
    }

    single {
        io.zer0.muse.data.agentbot.AgentRoutineEngine(
            repository = get(),
            scheduler = get(),
            scheduledTaskDao = get<io.zer0.muse.data.session.MuseDb>().scheduledTaskDao(),
            teachAppVersions = io.zer0.muse.data.agentbot.TeachAppVersionReader.installed(androidContext()),
        )
    }

    // 帮你跟进（Watcher）：采集脚本走本机 proot，变化播报走一次轻量模型，云电脑在线时下沉托管。
    single<io.zer0.muse.data.agentbot.WatcherOutputCollector> {
        io.zer0.muse.data.agentbot.LocalScriptWatcherCollector(androidContext())
    }
    single<io.zer0.muse.data.agentbot.WatcherAnnouncer> {
        io.zer0.muse.data.agentbot.LlmWatcherAnnouncer(get<io.zer0.ai.ChatService>())
    }
    single<io.zer0.muse.data.agentbot.WatcherNotificationSink> {
        io.zer0.muse.data.agentbot.MuseWatcherNotificationSink(androidContext())
    }
    single {
        val publication = get<io.zer0.muse.data.agentbot.PublicationService>()
        val bots = get<io.zer0.muse.data.agentbot.AgentBotRepository>()
        val sessions = get<io.zer0.muse.data.session.SessionRepository>()
        val settings = get<io.zer0.muse.data.SettingsRepository>()
        io.zer0.muse.data.agentbot.AgentWatcherEngine(
            dao = get(),
            collector = get(),
            announcer = get(),
            notifier = get(),
            cloudHost = io.zer0.muse.data.agentbot.MuseNodeWatcherCloudHost(
                router = get(),
                client = get(),
            ),
            githubScheduleEnabled = { settings.scheduleWorkEnabledFlow.first() },
            publishGitHubChange = publish@{ watcher, deliveryKey, text ->
                val binding = bots.getBinding(watcher.botId)
                val session = sessions.getSessionById(watcher.originSessionId)
                if (binding == null || !binding.enabled || session == null || session.deletedAt != null ||
                    !session.isAgentSession || session.assistantId != binding.assistantId
                ) {
                    return@publish io.zer0.muse.data.agentbot.GitHubChangePublication.OUT_OF_SCOPE
                }
                val result = publication.publishIdempotent(
                    publicationKey = "github-pr:${watcher.botId}:${watcher.originSessionId}:${watcher.watcherId}:$deliveryKey",
                    scope = io.zer0.muse.data.agentbot.PublicationService.PublicationScope(
                        botId = watcher.botId,
                        originSessionId = watcher.originSessionId,
                    ),
                    content = io.zer0.muse.data.agentbot.PublicationService.PublishedContent(text = text),
                )
                check(result.allCommitted) { "GitHub PR change has not been delivered" }
                io.zer0.muse.data.agentbot.GitHubChangePublication.COMMITTED
            },
        ).also { it.start(get<CoroutineScope>()) }
    }

    // Spaces 常驻小应用：钉入/刷新统一走 CardEntity + CardDataStore，后台按卡片自己的周期静默更新。
    single<io.zer0.muse.data.agentbot.SpaceCardDataWriter> {
        io.zer0.muse.data.agentbot.CardDataStoreSpaceWriter(get<io.zer0.muse.data.card.CardDataStore>())
    }
    single<io.zer0.muse.data.agentbot.SpaceCardRefresher> {
        io.zer0.muse.data.agentbot.LlmSpaceCardRefresher(get<io.zer0.ai.ChatService>())
    }
    single {
        io.zer0.muse.data.agentbot.AgentSpaceEngine(
            dao = get<io.zer0.muse.data.session.MuseDb>().cardEntityDao(),
            dataWriter = get(),
            refresher = get(),
        ).also { it.start(get<CoroutineScope>()) }
    }

    // Agent 侧记忆桥：作用域换算（助手 id / Space）、读闸门、前台注入与管线通知只在这一处。
    // 先前的实现把这几条规则分别写在 ViewModel、流式协调器和工具执行上下文里，
    // 同一个助手在三条路径上读到了不同的库。
    single {
        io.zer0.muse.data.agentbot.AgentMemoryBridge(
            dependencies = io.zer0.muse.data.agentbot.AgentMemoryBridgeDependencies(
                runtime = io.zer0.muse.data.agentbot.AgentMemoryBridgeDependencies.Runtime(
                    memoryRuntime = get<io.zer0.memory.runtime.MemoryRuntime>(),
                    memoryUseCases = get<io.zer0.memory.runtime.MemoryUseCases>(),
                    factDbProvider = get<io.zer0.memory.fact.FactDbProvider>(),
                    memoryTicker = getOrNull<io.zer0.memory.ticker.MemoryTicker>(),
                    autoSaveScheduler = getOrNull<io.zer0.memory.ai.MemoryAutoSaveScheduler>(),
                ),
                policy = io.zer0.muse.data.agentbot.AgentMemoryBridgeDependencies.Policy(
                    settings = get<io.zer0.muse.data.SettingsRepository>(),
                ),
                lifecycle = io.zer0.muse.data.agentbot.AgentMemoryBridgeDependencies.Lifecycle(
                    appScope = get<CoroutineScope>(),
                    assistantRepository = get(),
                    profileShardRepository = getOrNull<io.zer0.muse.data.profile.ProfileShardRepository>(),
                ),
            ),
        )
    }

    // 中枢页面 ViewModel。分片状态 + 原生流式双轨 + 气泡角标 + 实时工作台。
    viewModel {
        io.zer0.muse.ui.agentbot.AgentBotViewModel(
            repository = get(),
            facade = get(),
            inbox = get(),
            scheduler = get(),
            publication = get(),
            approvals = get(),
            allowances = get(),
            coordinator = get(),
            sessions = get(),
            resultApplier = get(),
            restorer = get(),
            results = get(),
            streamCoordinator = get(),
            promptBuilder = get(),
            annotationService = get(),
            progressBus = get(),
            modelRouter = get(),
            configStore = get(),
            routineEngine = get(),
            watcherEngine = get(),
            squadIdentities = get(),
            teachRecorder = get(),
            assistantRepository = getOrNull(),
            channelManager = getOrNull(),
            artifactRepository = getOrNull(),
            settingsRepository = getOrNull(),
            knowledgeDocDao = getOrNull<MuseDb>()?.knowledgeDocDao(),
            appContext = androidContext(),
            memoryBridge = get(),
            mcpRegistry = getOrNull(),
        )
    }
    // 候选产物暂存区。任务产出先落这里，审核通过且版本最新才应用到目标 ——
    // "先写再校验"有个致命问题：写坏了就已经坏了。
    single {
        io.zer0.muse.data.agentbot.StagedArtifactStore(
            stagingDir = java.io.File(androidContext().cacheDir, "agentbot-staging"),
        )
    }

    // 工作区文件读写。所有路径都被限制在工作区内 —— 这是"可改动范围"的最后一道闸。
    single {
        io.zer0.muse.data.agentbot.WorkspaceArtifactIO(
            root = io.zer0.muse.workspace.WorkspaceLocation.resolve(androidContext()),
        )
    }

    // 审核 → 应用。候选先暂存，审核通过且版本最新才写目标。
    single {
        io.zer0.muse.data.agentbot.BotResultApplier(
            repository = get(),
            staging = get(),
            reviewer = get(),
            workspaceManager = get(),
        )
    }
    // 初始化审批与状态汇总，避免重复处理调度器持有的运行。
    single {
        io.zer0.muse.data.agentbot.AgentBotModeReconciler(
            repository = get(),
            approvalService = get(),
        )
    }

    // 对话流重建器。规则多（两段读 / 会话切换 / 内存合并 / 稳定排序），
    // 抽成独立组件才能逐条断言。
    single { io.zer0.muse.data.agentbot.TranscriptRestorer(sessions = get()) }

    // 主 Bot 前台回合决策器。一次 completeText，不挂工具不循环 ——
    // 回合必须有界，否则"做事时还能聊天"就成了空话。
    single {
        io.zer0.muse.data.agentbot.ForegroundCoordinator(
            // 生产环境把 ChatService 包成 ModelCaller：一次 completeText，
            // 带 bot_say / task_dispatch 两个控制工具，toolChoice 强制 required。
            modelCaller = io.zer0.muse.data.agentbot.ForegroundCoordinator.ModelCaller { messages ->
                get<io.zer0.ai.ChatService>().completeText(
                    messages = messages,
                    temperature = 0.4f,
                    maxTokens = 600,
                    tools = io.zer0.muse.data.agentbot.ForegroundCoordinator.CONTROL_TOOLS,
                    // 必须 required：模型没有"直接说话"的退路，
                    // 否则它会回到纯文本，宿主拿不到结构化动作。
                    toolChoice = "required",
                )
            },
            publication = get(),
            governor = get(),
        )
    }
    // 后台任务配额。并发满 → 排队；触小时上限 → 拒绝（两句话不一样）。
    single { io.zer0.muse.data.agentbot.BotResourceGovernor() }
    // 审批服务。CAS 只结算一次；过期不等于用户拒绝；参数漂移使旧批准失效。
    single {
        io.zer0.muse.data.agentbot.ApprovalService(
            repository = get(),
            onSettled = { taskId, approvalId, status ->
                val repo = get<io.zer0.muse.data.agentbot.AgentBotRepository>()
                val scheduler = runCatching { get<io.zer0.muse.data.agentbot.BotTaskScheduler>() }.getOrNull()
                // 若该任务协程仍在内存中原地挂起等待此张审批卡，则由挂起协程自行恢复为 RUNNING 继续执行同一轮；
                // 仅在进程曾重启、内存中已无该任务协程时才走离线恢复转移。
                if (scheduler?.isTaskActiveInMemory(taskId) != true) {
                    val event = if (status == io.zer0.muse.data.agentbot.ApprovalStatus.APPROVED) {
                        io.zer0.muse.data.agentbot.BotTaskStatusMachine.Event.RESUME_FROM_APPROVAL
                    } else {
                        io.zer0.muse.data.agentbot.BotTaskStatusMachine.Event.REVIEW_NEEDS_USER
                    }
                    repo.transition(taskId, event)
                }
                repo.appendEvent(
                    botId = repo.getTask(taskId)?.botId.orEmpty(),
                    originSessionId = repo.getTask(taskId)?.originSessionId.orEmpty(),
                    taskId = taskId,
                    runId = "",
                    kind = io.zer0.muse.data.agentbot.BotEventKind.APPROVAL_RESOLVED,
                    dedupeKey = "approval-settled:" + approvalId,
                    payloadRef = status.lowercase(),
                )
            },
        )
    }

    // 「本对话内允许」的持久化存储。旧实现是内存态，切会话即失效 ——
    // 用户会以为按钮坏了，转而点更危险的"始终允许"。
    single { io.zer0.muse.data.agentbot.ConversationToolAllowanceStore(androidContext()) }
    // 对外发布出口。outbox 与 messages 同事务提交 —— 只写一边会导致
    // "用户看不到"或"发两次"二选一。
    single {
        io.zer0.muse.data.agentbot.PublicationService(
            db = get(),
            repository = get(),
            sessionRepository = get(),
        )
    }

    // 内部审核器。判断是纯函数，无依赖。
    single { io.zer0.muse.data.agentbot.BotReviewWorker() }
    // 中枢输入接纳与短回合。facade 只负责"先落盘再 ACK"，
    // inbox 保证同一 Bot 单写者 —— 两个回合同时说话会让主 Bot 自相矛盾。
    single { io.zer0.muse.data.agentbot.AgentConversationFacade(repository = get()) }
    single { io.zer0.muse.data.agentbot.BotInboxProcessor(repository = get()) }
    // 结果事件 → 对话正文。页面与后台共用同一个发布器，保证两边说的话一致。
    single {
        io.zer0.muse.data.agentbot.AgentBotResultPublisher(
            context = androidContext(),
            publication = get(),
            settings = get(),
        )
    }
    // 后台收件箱消费者：页面不可见时也把结果发出去，并在后台时补一条通知。
    single {
        io.zer0.muse.data.agentbot.RoutineWorkflowDelivery.forApp(androidContext(), get(), get(), get())
    }
    single {
        io.zer0.muse.data.agentbot.AgentBotBackgroundDriver(
            context = androidContext(),
            repository = get(),
            inbox = get(),
            results = get(),
            settings = get(),
            workflowDelivery = get(),
            channelWorkflowNotices = get(),
        )
    }
    // 云端电脑事件桥接器：消费重连、上线消卡与离机 outbox 结果。
    single {
        io.zer0.muse.data.agentbot.ComputeNodeOutboxOwnerResolver(
            watcherDao = get<io.zer0.muse.data.session.MuseDb>().agentWatcherDao(),
            repository = get(),
        )
    }
    single {
        val outboxOwnerResolver = get<io.zer0.muse.data.agentbot.ComputeNodeOutboxOwnerResolver>()
        io.zer0.muse.data.agentbot.ComputeNodeEventBridge(
            context = androidContext(),
            computeNodeManager = get(),
            nodeDao = get(),
            repository = get(),
            publication = get(),
            settings = get(),
            outboxOwnerResolver = { nodeId, event -> outboxOwnerResolver.resolve(nodeId, event) },
            outboxOwnerAcknowledged = { nodeId, event ->
                outboxOwnerResolver.acknowledged(nodeId, event)
            },
        )
    }
    // 隐藏任务执行器。独立 scope 与独立 Job 登记：中枢的 Job 与
    // "用户正在看哪个会话"无关，不能挂到旧 SessionRuntime 上。
    single {
        io.zer0.muse.data.agentbot.BotTaskScheduler(
            repository = get(),
            runner = get(),
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() +
                    kotlinx.coroutines.Dispatchers.IO +
                    io.zer0.muse.util.GlobalCoroutineExceptionHandler,
            ),
            dependencies = io.zer0.muse.data.agentbot.BotTaskSchedulerDependencies(
                execution = io.zer0.muse.data.agentbot.BotTaskSchedulerDependencies.Execution(
                    keepAlive = { ctx -> io.zer0.muse.data.agentbot.AgentBotKeepAliveService.start(ctx) },
                    context = androidContext(),
                ),
                artifacts = io.zer0.muse.data.agentbot.BotTaskSchedulerDependencies.Artifacts(
                    staging = get(),
                    applier = get(),
                    workspaceIO = get(),
                    workspaceManager = get(),
                ),
                integrations = io.zer0.muse.data.agentbot.BotTaskSchedulerDependencies.Integrations(
                    toolRegistry = get(),
                    approvalService = get(),
                    progressBus = get(),
                    annotationService = get(),
                    deviceWorkflowRecovery = get(),
                ),
                models = io.zer0.muse.data.agentbot.BotTaskSchedulerDependencies.Models(
                    modelRouter = get(),
                    configStore = get(),
                    settings = get(),
                    assistantRepository = get(),
                    toolConfigStore = get(),
                    skillRepository = get(),
                ),
            ),
        )
    }

    // v1.0.53 Phase 1: 加 threadStore(持久化续接)+ concurrencyLimiter(全局并发限流)
    // v1.0.53 Phase 4: 加 toolConfigStore(deny_on_prompt 审批策略)
    single {
        io.zer0.muse.tools.SubagentRunner(
            chatService = get(),
            toolRegistry = get(),
            threadStore = get(),
            concurrencyLimiter = get(),
            toolConfigStore = get(),
            toolApprovalRouter = get(),
            settings = get(),
            // 角色目录：工作区下的 agents/。读不到就返回空，不影响委派本身。
            profileResolver = { name ->
                io.zer0.muse.tools.AgentProfileCatalog
                    .load(io.zer0.muse.workspace.WorkspaceLocation.resolve(androidContext()))
                    .firstOrNull { it.name == name }
            },
            skillRepository = get(),
            skillExecutorProvider = { get<io.zer0.muse.tools.SkillExecutor>() },
        )
    }

    // P2-7: 工作区目录管理器(根目录 /data/data/io.zer0.muse/files/workspace/,
    // 提供路径安全校验的 listDir/readFile/writeFile/delete/mkdir/move/copy)
    single { io.zer0.muse.workspace.WorkspaceManager(androidContext(), get<io.zer0.muse.data.artifact.ArtifactRepository>()) }
    // P2-7: 工作区工具注册器(把 workspace_list/read/write/delete/mkdir/move 注册到 ToolRegistry)
    // 依赖 ToolRegistry + WorkspaceManager,init 块自动完成注册
    single { io.zer0.muse.tools.WorkspaceToolsRegistrar(get(), get(), get()) }
    // v1.0.47 P2: 文件与链接工具注册器(read_file/create_download/parse_link)
    single {
        io.zer0.muse.tools.FileToolsRegistrar(
            get(),
            androidContext(),
            io.zer0.muse.workspace.WorkspaceManager(androidContext()).rootDir,
        )
    }
    // v1.0.52 P2-4: PDF 视觉解析(PdfRenderer + 4 路并发 + 视觉模型 OCR)
    // 依赖 ChatService + ProviderConfigStore(检查视觉模型可用性)+ Context
    single<io.zer0.muse.tools.VisionOcrClient> {
        io.zer0.muse.tools.DefaultVisionOcrClient(
            chatService = get(),
            configStore = get(),
            settings = get(),
        )
    }
    single {
        io.zer0.muse.tools.PdfVisionParser(
            context = androidContext(),
            ocrClient = get(),
        )
    }
    // P2-4: parse_pdf 工具注册器(init 块自动注册到 ToolRegistry)
    single {
        io.zer0.muse.tools.PdfVisionToolsRegistrar(
            toolRegistry = get(),
            parser = get(),
            context = androidContext(),
            workspaceRoot = io.zer0.muse.workspace.WorkspaceManager(androidContext()).rootDir,
        )
    }
    // v1.0.47 P2-6: Shell 沙箱工具注册器(execute_shell,仅 Agent Mode + 审批可用)
    single {
        io.zer0.muse.tools.ShellSandboxToolRegistrar(
            get(),
            androidContext().filesDir,
            get<io.zer0.muse.computenode.RemoteComputeRuntime>(),
        )
    }

    // v2.x 扩展运行时(P0):内置 Node 沙盒自检注册器(runtime_selfcheck,只读)
    single {
        io.zer0.muse.tools.RuntimeSelfCheckToolRegistrar(
            get(),
            androidContext(),
            // v2.6.7: 自检一并上报三层通道状态；拿不到就跳过该段。
            getOrNull(),
        )
    }

    // v2.7 扩展运行时(Python):Python 脚本执行注册器(execute_python_script,高风险)
    single {
        io.zer0.muse.tools.PythonScriptToolRegistrar(
            get(),
            androidContext(),
            get<io.zer0.muse.computenode.RemoteComputeRuntime>(),
        )
    }

    // v2.7.x: 云端电脑依赖安装（pip/npm 直接安装，apt 返回 APPROVAL_REQUIRED 等待流内审批）
    single {
        io.zer0.muse.tools.RemoteEnvEnsureTool(
            router = get<io.zer0.muse.computenode.ComputeTargetRouter>(),
            client = get<io.zer0.muse.computenode.MuseNodeClient>(),
            progressBus = getOrNull(),
        )
    }
    single(createdAtStart = true) {
        io.zer0.muse.tools.RemoteEnvEnsureToolRegistrar(
            toolRegistry = get(),
            tool = get<io.zer0.muse.tools.RemoteEnvEnsureTool>(),
        )
    }

    // v2.x 平台自检注册器(platform_selfcheck,只读):覆盖 Node 运行时 + 各工具通道状态
    single {
        io.zer0.muse.tools.PlatformSelfCheckToolRegistrar(
            get(),
            androidContext(),
        )
    }

    // P3-3: 无障碍 + Shizuku + Root 三通道路由 — UI 自动化能力底座
    // AccessibilityClient: bindService 绑定无障碍服务,提供 UI 操作 AIDL 代理
    single { io.zer0.muse.tools.system.AccessibilityClient(androidContext()) }
    // ShizukuAuthorizer: Shizuku SDK 集成,以 shell 权限执行命令(无需 root)
    single { io.zer0.muse.tools.system.ShizukuAuthorizer(androidContext()) }
    // RootAuthorizer: libsu 门面(被动授权缓存 + 持久 shell + 管理器检测,降级通道)
    single { io.zer0.muse.tools.system.RootAuthorizer(androidContext()) }
    // 安装器(引导启用/安装)
    single { io.zer0.muse.tools.system.AccessibilityProviderInstaller(androidContext()) }
    single { io.zer0.muse.tools.system.ShizukuInstaller(androidContext()) }
    // 权限体系重设计: 统一权限协调层(四通道单一事实源 + 事件驱动刷新),向导与管理器同源消费
    single {
        io.zer0.muse.permission.PermissionCoordinator(
            shizukuAuthorizer = get(),
            shizukuInstaller = get(),
            rootAuthorizer = get(),
            a11yInstaller = get(),
            termuxChannel = io.zer0.muse.terminal.TermuxChannel.get(androidContext()),
        )
    }
    // P3-3: UI 工具注册器(init 块自动注册 10 个 ui_* 工具到 ToolRegistry,均为 HIGH 风险)
    single {
        io.zer0.muse.tools.defaultTool.UIToolsRegistrar(
            toolRegistry = get(),
            accessibilityClient = get(),
            context = androidContext(),
        )
    }

    // P2-23: 媒体生成工具(generate_image / generate_video / generate_qr_code)。
    // 实现与 ViewModel 无关,只依赖持久化配置 + ImageService / VideoGenerationService;
    // 无 UI 链路(定时任务/群聊/子代理)不安装投递宿主,结果以文件路径/URL 返回。
    single {
        // v2.x: 发语音消息 —— 合成走 TtsManager，落盘走 VoiceMessageStore。
        // TtsManager 不实现 VoiceSynthesizer（给它加父类型会让 detekt 基线的类级豁免失效），
        // 这里用 SAM 适配一次性接上。
        val tts = get<io.zer0.muse.ui.speech.TtsManager>()
        io.zer0.muse.tools.MediaGenToolsImpl(
            context = androidContext(),
            settings = get(),
            imageService = get(),
            videoGenerationService = get(),
            voiceSynthesizer = object : io.zer0.muse.ui.speech.VoiceSynthesizer {
                override suspend fun synthesizeTo(text: String, file: java.io.File, emotion: String?) =
                    tts.synthesizeTo(text, file, emotion)

                override suspend fun synthesizeToWithVoice(text: String, file: java.io.File, emotion: String?, voiceId: String) =
                    tts.synthesizeToWithClonedVoice(text, file, emotion, voiceId)
            },
            voiceMessageStore = get<io.zer0.muse.ui.speech.VoiceMessageStore>(),
            mediaGenerationManager = get<io.zer0.muse.data.media.MediaGenerationManager>(),
            workspace = get(),
        )
    }
    // P2-23: 媒体生成工具注册器(init 块自动注册到 ToolRegistry)。
    // 与 ChatViewModel.installHost 安装投递宿主的是同一 MediaGenToolsImpl 实例。
    single {
        io.zer0.muse.tools.MediaGenToolsRegistrar(
            toolRegistry = get(),
            impl = get(),
            voiceCloningService = get(),
        )
    }

    // 工具注册器启动引导:强制实例化全部 lazy single,让 100+ 工具真正进入 ToolRegistry
    single {
        io.zer0.muse.tools.ToolRegistrarBootstrapper(
            toolRegistry = get(),
            encodingToolsRegistrar = get(),
            coreToolsRegistrar = get(),
            weatherToolsRegistrar = get(),
            clipboardToolsRegistrar = get(),
            networkTextToolsRegistrar = get(),
            reminderToolsRegistrar = get(),
            calendarToolsRegistrar = get(),
            phoneToolsRegistrar = get(),
            systemToolsRegistrar = get(),
            resourceToolsRegistrar = get(),
            quickNoteToolsRegistrar = get(),
            scheduledTaskToolsRegistrar = get(),
            translateToolsRegistrar = get(),
            ttsToolsRegistrar = get(),
            agentToolsRegistrar = get(),
            conversationSearchToolsRegistrar = get(),
            workspaceToolsRegistrar = get(),
            fileToolsRegistrar = get(),
            pdfVisionToolsRegistrar = get(),
            shellSandboxToolRegistrar = get(),
            uiToolsRegistrar = get(),
            // P2-23: 媒体生成工具(图片/视频/二维码)
            mediaGenToolsRegistrar = get(),
            // v1.0.92: 消息渠道工具(外部 IM 发送)
            channelToolsRegistrar = get(),
            connectorToolsRegistrar = get(),
            // v2.0.1: 插件市场工具(检索 / 审批安装)
            pluginMarketToolsRegistrar = get(),
            // v2.x 扩展运行时(P0):内置 Node 沙盒自检
            runtimeSelfCheckToolRegistrar = get(),
            // v2.7 扩展运行时(Python):Python 脚本执行
            pythonScriptToolRegistrar = get(),
            // v2.6.2: 知识库管理 + 会话管理（写操作走审批）
            knowledgeManageToolsRegistrar = get(),
            knowledgeReadToolRegistrar = get(),
            sessionManageToolsRegistrar = get(),
            skillManageToolsRegistrar = get(),
            assistantManageToolsRegistrar = get(),
        )
    }

    // 知识库级联写操作的唯一实现：UI 与工具共用同一套删库/目录语义。
    single {
        io.zer0.muse.tools.KnowledgeCascade(
            docDao = get(),
            chunkDao = get(),
            kbDao = get(),
            folderDao = get(),
            ragService = get(),
            assistantRepository = get(),
            db = get<MuseDb>(),
        )
    }
    // v2.6.2: 知识库管理工具集（删文档/删库/建库/列清单）
    single {
        io.zer0.muse.tools.KnowledgeManageToolsRegistrar(
            toolRegistry = get(),
            tools = io.zer0.muse.tools.KnowledgeManageTools(
                docDao = get(),
                kbDao = get(),
                ragService = get(),
                cascade = get(),
            ),
        )
    }
    // v2.6.2: 知识库全文读取（分段）
    single {
        io.zer0.muse.tools.KnowledgeReadToolRegistrar(
            toolRegistry = get(),
            docDao = get(),
        )
    }
    // v2.6.2: 会话管理工具集（删/改标题/移文件夹/归档）
    single {
        io.zer0.muse.tools.SessionManageToolsRegistrar(
            toolRegistry = get(),
            tools = io.zer0.muse.tools.SessionManageTools(
                sessionRepository = get(),
                folderRepository = get(),
            ),
        )
    }
    // v2.6.2: 技能管理工具集（列表/启停/删除）
    single {
        io.zer0.muse.tools.SkillManageToolsRegistrar(
            toolRegistry = get(),
            tools = io.zer0.muse.tools.SkillManageTools(
                skillRepository = get(),
            ),
        )
    }
    // v2.6.2: 助手自管理工具集（限权：只改人设，不改绑定/模型）
    single {
        io.zer0.muse.tools.AssistantManageToolsRegistrar(
            toolRegistry = get(),
            tools = io.zer0.muse.tools.AssistantManageTools(
                assistantRepository = get(),
            ),
        )
    }

    // Phase 8.8: Skill 执行器(Kotlin 直实现,不用 QuickJS)
    // v0.24: 注入 WebSearchService / KnowledgeDocDao / SkillRepository 用于搜索类 + install_skill
    // v0.46: 注入 ChatService / AssistantRepository 用于 delegate_agent(多 Agent 协作)
    // v1.30: 注入 GroupChatRepository 用于群聊工具(channel_reply / channel_pass / channel_read_context)
    // P1-3b 拆域: Skill 文件工具实现(被 SkillExecutor 委托调用)
    single { io.zer0.muse.tools.SkillFileToolsImpl(androidContext(), get(named("chat"))) }
    // P1-3b 拆域: Skill 媒体/JS/插件工具实现(被 SkillExecutor 委托调用)
    single {
        io.zer0.muse.tools.SkillMediaToolsImpl(
            androidContext(),
            get(),
            get(),
            {
                val settings = get<io.zer0.muse.data.SettingsRepository>()
                when (val route = settings.resolveImageToolDefaults()) {
                    is MediaGenerationRoute.Ready -> route.provider to route.modelId
                    is MediaGenerationRoute.Unavailable -> error(androidContext().getString(route.issue.messageRes))
                }
            },
            get(),
            // 插件总开关：执行热路径读一次，不开订阅。
            // 安全模式的总闸（文件标志）并进来：它是"关掉一切"的最后一道，
            // 读文件失败按未关闭处理，不能让读不到就当成关了。
            {
                val appContext = get<android.content.Context>()
                !io.zer0.muse.data.plugin.PluginKillSwitch.isDisabled(appContext) &&
                    get<io.zer0.muse.data.SettingsRepository>().arePluginsGloballyEnabled()
            },
            // 插件调工具（tool_invoke）的通道。审批判定与主会话、子代理共用同一个 ToolCallGate：
            // 三处各留一份判定的话，最先松动的就是绕过审批的入口。缺这条通道时动作直接拒绝，
            // 不静默降级成"这个动作不存在"。
            io.zer0.muse.data.plugin.PluginToolInvokeBridge(
                gateCall = io.zer0.muse.data.plugin.PluginToolInvokeBridge.of(
                    io.zer0.muse.tools.ToolCallGate(
                        approvalRouter = get<io.zer0.muse.tools.ToolApprovalRouter>(),
                        toolRegistry = get<io.zer0.muse.tools.ToolRegistry>(),
                        toolConfigStore = get<io.zer0.muse.tools.ToolConfigStore>(),
                        settings = getOrNull<io.zer0.muse.data.SettingsRepository>(),
                    ),
                ),
                executeTool = { name, args -> get<io.zer0.muse.tools.ToolRegistry>().executeFromJson(name, args) },
            ),
            // model_call 的模型通道：复用既有路由与 UTILITY 请求通道，不建第二条出口。
            modelBridge = getOrNull(),
            // chat_read 的会话通道；缺它时该动作一律拒绝。
            // 命名参数必须排在所有位置参数之后，所以放在 toolBridge 后面。
            chatBridge = getOrNull(),
        )
    }
    // P1-3b 拆域: Skill 管理工具实现(被 SkillExecutor 委托调用)
    single { io.zer0.muse.tools.SkillManagementToolsImpl(androidContext(), get()) }
    // 助手自写插件工具实现(被 SkillExecutor 委托调用):只产出未签名草稿
    single { io.zer0.muse.tools.PluginAuthoringToolsImpl(androidContext(), get()) }
    // P1-3b 拆域: Skill 搜索/HTTP 工具实现(被 SkillExecutor 委托调用)
    single { io.zer0.muse.web.WebSearchCoordinator(get<WebSearchService>()) }
    single {
        io.zer0.muse.tools.SkillSearchToolsImpl(
            androidContext(),
            get(named("chat")),
            get<WebSearchService>(),
            get(),
            get(),
            { get<io.zer0.muse.data.SettingsRepository>().getRagConfig() },
            get<io.zer0.muse.web.WebSearchCoordinator>(),
            {
                get<io.zer0.muse.data.SettingsRepository>().webSearchConfigFlow.first().let { cfg ->
                    io.zer0.muse.web.WebSearchPolicy(
                        maxSearchesPerTurn = cfg.maxSearchesPerTurn.coerceIn(1, 100),
                        maxResults = cfg.maxResults.coerceIn(1, 10),
                    )
                }
            },
            builtInKnowledgeDocSeeder = get(),
        )
    }
    // P1-3e 拆域: Skill Agent 工作流/群聊工具实现(被 SkillExecutor 委托调用)
    single {
        io.zer0.muse.tools.SkillAgentToolsImpl(
            androidContext(),
            get(),
            get(),
            { runCatching { get<io.zer0.muse.schedule.GroupChatScheduler>() }.getOrNull() },
        )
    }

    // P1-3e 拆域: 翻译工具实现(被 SkillExecutor 委托调用)
    single { io.zer0.muse.tools.TranslateToolsImpl() }

    // P1-3e 拆域: delegateAgent 实现(被 SkillExecutor 委托调用)
    single {
        io.zer0.muse.tools.SkillDelegateAgentImpl(
            androidContext(),
            get(),
            get(),
            { get<io.zer0.muse.data.SettingsRepository>().multiAgentConfigCache },
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
        )
    }

    single {
        io.zer0.muse.tools.SkillExecutor(
            androidContext(),
            get(named("chat")),
            webSearchService = get<WebSearchService>(),
            knowledgeDocDao = get(),
            skillRepository = get(),
            chatService = get(),
            assistantRepository = get(),
            groupChatRepository = get(),
            ragService = get(),
            ragConfigProvider = { get<io.zer0.muse.data.SettingsRepository>().getRagConfig() },
            stickerLibraryRepository = get(),
            imageService = get(),
            imageDrawConfigProvider = suspend {
                val settings = get<io.zer0.muse.data.SettingsRepository>()
                when (val route = settings.resolveImageToolDefaults()) {
                    is MediaGenerationRoute.Ready -> route.provider to route.modelId
                    is MediaGenerationRoute.Unavailable -> error(androidContext().getString(route.issue.messageRes))
                }
            },
            multiAgentConfigProvider = { get<io.zer0.muse.data.SettingsRepository>().multiAgentConfigCache },
            llmAggregator = get(),
            pauseManager = get(),
            delegationChainTracker = get(),
            agentDmRepository = get(),
            // v1.202 改造 2: 非阻塞委派所需基础设施(已在下方注册为单例)
            deferredResultStore = get(),
            subagentThreadStore = get(),
            // v1.0.53: 子 agent 全局并发限流器(所有委派入口共享)
            agentConcurrencyLimiter = get(),
            // v1.0.53 Phase 2: 工作流断点恢复日志
            journal = get(),
            // v1.0.53 Phase 5: GroupChatScheduler 懒加载 provider(agent_phone 工具用)。
            // 用 lambda 延迟解析:SkillExecutor 在此注册(下方 single 块),GroupChatScheduler 在
            // line 192 注册(已先于 SkillExecutor 注册),但 lambda 体内 get() 在工具实际执行时才解析,
            // 此时两者均已初始化完成,避免循环依赖。
            // 用 runCatching 兜底:测试环境或 Koin 未启动时返回 null,agent_phone 工具降级为"未配置"。
            pluginManager = get(),
            fileTools = get(),
            searchTools = get(),
            managementTools = get(),
            mediaTools = get(),
            translateTools = get(),
            pluginAuthoringTools = get(),
            agentTools = get(),
            delegateTools = get(),
            groupChatSchedulerProvider = {
                // 降级行为不变（取不到就返回 null，工具报「未配置」），
                // 但**失败原因必须留在日志里**：以前这句是裸 runCatching，
                // 生产上装配出错也一声不响，排查时只知道"没配上"、不知道为什么。
                io.zer0.muse.util.lookupOrNull("GroupChatScheduler") {
                    get<io.zer0.muse.schedule.GroupChatScheduler>()
                }
            },
        )
    }

    // B6-01: 外部插件管理器(导入/卸载/启停/工具注册)
    single { io.zer0.muse.data.plugin.PluginManager(androidContext(), get()) }
    // Phase 4: 皮肤渲染只依赖窄接口,UI 不直接持有插件管理器实现。
    single<io.zer0.muse.ui.theme.PluginSkinSource> { get<io.zer0.muse.data.plugin.PluginManager>() }
    // v2.0.1: 插件市场共享组件 — 插件管理页(UI)与后台工具(plugin_market_search/install)
    // 共用同一实例：目录缓存/已接受 sequence 只有一份状态,多实例会让回退防护出现分叉。
    single { io.zer0.muse.data.plugin.market.PluginMarketSettings(androidContext()) }
    single { io.zer0.muse.data.plugin.market.PluginMarketTrustRoots(get()) }
    single {
        val trustRoots = get<io.zer0.muse.data.plugin.market.PluginMarketTrustRoots>()
        io.zer0.muse.data.plugin.market.PluginCatalogRepository(
            client = io.zer0.muse.data.plugin.market.PluginCatalogClient(),
            cacheDir = java.io.File(androidContext().filesDir, "plugin_market"),
            trustRootKeys = { trustRoots.current() },
        )
    }
    // v1.201: 委派暂停管理器(全局单例,ChatViewModel 与 SkillExecutor 共享)
    single { io.zer0.muse.tools.DelegationPauseManager() }
    // v1.201: 委派链路追踪器(全局单例,ChatViewModel 与 SkillExecutor 共享)
    single { io.zer0.muse.tools.DelegationChainTracker() }
    // v1.201: LLM 综合评审聚合器(用于 TeamWorkflow LLM_REVIEW 策略)
    single { io.zer0.muse.tools.LlmAggregator(get(), get()) }
    // v1.200: Agent 自动路由(根据任务文本 + 能力标签推荐最佳助手/团队)
    // v2.x: 注入 ChatService 支持 LLM 语义路由(开关默认关闭,见 MultiAgentConfig.llmRoutingEnabled)
    single { io.zer0.muse.tools.AgentRouter(get(), get(), get()) }
    // v1.0.53 Phase 1: 子 agent 线程账本(持久化版,替代旧 tools.SubagentThreadStore 内存版)
    //  - Room 表 subagent_threads(MIGRATION_58_59 创建):线程元数据 + 状态 + runCount
    //  - JSONL 子会话历史(filesDir/subagent_sessions/<threadId>.jsonl):每轮 LLM + 工具结果增量追加
    //  - 两条 subagent 路径共享:路径 A(SubagentTool + delegateAgent nonBlocking)+ 路径 B(SubagentRunner)
    single {
        io.zer0.muse.data.subagent.SubagentSessionStore(
            sessionsDir = java.io.File(androidContext().filesDir, "subagent_sessions").apply { mkdirs() },
            tokenEstimator = io.zer0.muse.util.TokenEstimator,
        )
    }
    single {
        io.zer0.muse.data.subagent.SubagentThreadStore(
            dao = get<io.zer0.muse.data.session.MuseDb>().subagentThreadDao(),
            sessionStore = get(),
        )
    }
    // v1.0.53: 子 agent 全局并发限流器(所有委派入口共享同一配额)
    single { io.zer0.muse.tools.AgentConcurrencyLimiter() }
    // v1.0.53 Phase 2: 工作流断点恢复日志
    //  - 文件: filesDir/workflow_journals/<runId>.jsonl
    //  - TeamWorkflowExecutor resume 时命中缓存的节点秒回,首个未缓存节点起重跑
    single {
        io.zer0.muse.tools.WorkflowJournal(
            journalDir = java.io.File(androidContext().filesDir, "workflow_journals").apply { mkdirs() },
            resultCipher = io.zer0.muse.data.SecureKeyStore,
        )
    }
    single { io.zer0.muse.automation.tools.DeviceWorkflowRecovery(get()) }
    // v1.202: 异步委派任务结果回灌(非阻塞委派核心基础设施,主 agent 立即返回 taskId)
    single { io.zer0.muse.tools.DeferredResultStore() }

    // Phase 5-E: 文档解析器
    single { DocumentParser(get(named("chat"))) }

    // v0.30-a: 系统提示组装器(6 步工作流,连 1 到 9 个 section 集中拼装)
    // v0.32 实验性:透传 getExperiments 闭包,让设置页的实验开关
    //         (forceMoodBlock / selfReflection)真正影响 system prompt
    //         闭包每次都读 settings.experimentsCache(@Volatile,零阻塞),
    //         而不是在构造时缓存,保证用户改完设置页立即生效(按 memoryConfigCache 写法)。
    // v1.25: 同时透传 getMultiAgentConfig,供 Agent 协作提示读取 settings.multiAgentConfigCache。
    // v1.97: 透传 assistantRepository,供 delegate_agent 提示注入可用助手 id 清单。
}

/**
 * 小手机宿主实现注入。
 *
 * Koin 4.0 没有 `override<T>` DSL：同 key 定义以「模块加载顺序靠后者胜」表达覆盖
 * （`KoinApplication` 默认 allowOverride = true，后加载的定义替换先加载的同 key 定义）。
 * 所以本模块必须排在 [io.zer0.muse.miniphone.di.miniPhoneModule] 之后，
 * 由这里覆盖该模块内的占位 MiniPhoneHost —— 见 [allKoinModules]。
 */
val miniPhoneHostModule = module {
    // 私信里的一轮工具生成:工具面在 runner 内部收窄,这里只给入口与注册表
    single {
        io.zer0.muse.data.miniphone.MiniPhoneToolTurnRunner(
            chatService = get<io.zer0.ai.ChatService>(),
            toolRegistry = get<io.zer0.muse.tools.ToolRegistry>(),
        )
    }
    single<io.zer0.muse.miniphone.api.MiniPhoneHost> {
        val tts = get<io.zer0.muse.ui.speech.TtsManager>()
        io.zer0.muse.data.miniphone.AppMiniPhoneHost(
            assistantRepository = get(),
            settingsRepository = get(),
            textGenerator = get(),
            contextBuilder = get(),
            toolTurnRunner = get(),
            // TtsManager 不实现 VoiceSynthesizer（给它加父类型会破 detekt 类级豁免），
            // 与 AppMediaModule 的 send_voice 接法一致：SAM 适配一次
            voiceSynthesizer = object : io.zer0.muse.ui.speech.VoiceSynthesizer {
                override suspend fun synthesizeTo(text: String, file: java.io.File, emotion: String?) =
                    tts.synthesizeTo(text, file, emotion)

                override suspend fun synthesizeToWithVoice(text: String, file: java.io.File, emotion: String?, voiceId: String) =
                    tts.synthesizeToWithClonedVoice(text, file, emotion, voiceId)
            },
            voiceStore = get<io.zer0.muse.ui.speech.VoiceMessageStore>(),
            cacheDir = androidContext().cacheDir,
            libraryBridge = io.zer0.muse.data.miniphone.MiniPhoneLibraryBridge(
                stickers = get(),
            ),
        )
    }
    single<io.zer0.muse.data.miniphone.MiniPhoneTextGenerator> {
        io.zer0.muse.data.miniphone.MomentChainTextGenerator(
            chatService = get(),
            contextBuilder = get(),
            settings = get(),
        )
    }
}

/**
 * 应用启动时加载的全部 Koin 模块。
 */
val allKoinModules = listOf(
    appModule,
    appChatModule,
    appInfraModule,
    appPromptModule,
    appToolModule,
    appMediaModule,
    appRagModule,
    appViewModelModule,
    // G4: 参考图 SSRF 校验桥接 — 注册 RefImageUrlValidator(SsrfGuard.refImageUrlValidator),
    // 供 aiModule 的 AgnesImageProvider 注入(必须在 aiModule 前注册)
    SsrfBridgeModule,
    aiModule,
    memoryModule,
    // P0: 小手机模块（自带 Room 库 + 占位 MiniPhoneHost）
    io.zer0.muse.miniphone.di.miniPhoneModule,
    // 必须排在上面之后：同 key 定义以后加载者为准，这里覆盖占位实现
    miniPhoneHostModule,
)
