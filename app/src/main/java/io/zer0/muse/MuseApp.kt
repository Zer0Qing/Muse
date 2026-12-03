package io.zer0.muse

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.StrictMode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.decode.SvgDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.memory.ticker.MemoryTicker
import io.zer0.muse.boot.BootReceiver
import io.zer0.muse.crash.MuseCrashHandler
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.quicknote.QuickNoteDao
import io.zer0.muse.data.skill.SkillRepository
import io.zer0.muse.miniphone.work.MiniPhoneMomentScheduler
import io.zer0.muse.notification.MuseNotificationManager
import io.zer0.muse.tools.SkillExecutor
import io.zer0.muse.tools.quicknote.QuickNoteStore
import io.zer0.muse.ui.chat.ChatViewModel
import io.zer0.muse.ui.speech.TtsManager
import io.zer0.muse.util.GlobalCoroutineExceptionHandler
import io.zer0.muse.web.WebSearchService
import io.zer0.muse.web.WebServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用入口。初始化 Koin,装载全部模块,启动 memory ticker。
 *
 * Phase 8.2: 启动时确保默认 Assistant 存在(首次安装/老用户升级迁移)。
 * Phase 8.10: 安装全局 CrashHandler + 创建通知渠道。
 * Phase 8.11: 若 Web 服务器配置为 enabled,自动启动。
 * Phase 11.1.6: 实现 [ImageLoaderFactory] 注册 SVG + GIF 解码器
 *   (coil-svg / coil-gif 依赖需配合 ImageLoader.components 注册才生效)。
 */
class MuseApp : Application(), ImageLoaderFactory {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        try {
            io.zer0.muse.backup.AutoBackupDatabaseRecovery.recoverPending(base)
        } catch (error: Exception) {
            Logger.e("MuseApp", "本机快照恢复未完成，保留恢复副本并进入安全模式", error)
            MuseCrashHandler.markSafeMode(base, "本机快照恢复未完成，恢复副本已保留。请联系支持人员处理。")
        }
    }
    private val memoryTicker: MemoryTicker by inject()
    private val memoryBackfillMigration: io.zer0.muse.data.MemoryBackfillMigration by inject()
    private val notificationMemoryScheduler: io.zer0.muse.data.NotificationMemoryScheduler by inject()
    private val memoryHousekeepingScheduler: io.zer0.muse.data.MemoryHousekeepingScheduler by inject()

    // v1.0.52 P2-2: 记忆空间仓库,启动时确保默认 Space 存在
    private val memorySpaceRepository: io.zer0.memory.space.MemorySpaceRepository by inject()

    /** 文件夹冗余计数校准（`folders.sessionCount` 双写漂移修复）。 */
    private val folderRepository: io.zer0.muse.data.session.FolderRepository by inject()
    private val subagentThreadStore: io.zer0.muse.data.subagent.SubagentThreadStore by inject()

    private val assistantRepository: AssistantRepository by inject()
    private val skillRepository: SkillRepository by inject()
    private val builtInKnowledgeDocSeeder: io.zer0.muse.data.knowledge.BuiltInKnowledgeDocSeeder by inject()

    /** 默认知识库兜底（文档挂在 kb_id="default" 下但库里没有该行时补建）。 */
    private val knowledgeDefaultKbEnsurer: io.zer0.muse.data.knowledge.KnowledgeDefaultKbEnsurer by inject()

    /** 经验库统一数据源：旧表一次性导入。 */
    private val experienceLegacyImporter: io.zer0.muse.data.experience.ExperienceLegacyImporter by inject()
    private val notificationManager: MuseNotificationManager by inject()
    private val workspaceManager: io.zer0.muse.workspace.WorkspaceManager by inject()

    /** 插件定时任务的检查间隔：一分钟一次足够（任务间隔下限是 15 分钟）。 */
    private val scheduleTickMs = 60_000L
    private val webServer: WebServer by inject()
    private val settings: SettingsRepository by inject()
    private val scheduledTaskRunner: io.zer0.muse.schedule.ScheduledTaskRunner by inject()
    private val channelAutoReply: io.zer0.muse.channel.ChannelAutoReply by inject()
    private val weClawReceiver: io.zer0.muse.channel.WeClawReceiver by inject()
    private val telegramReceiver: io.zer0.muse.channel.TelegramReceiver by inject()
    private val dingtalkReceiver: io.zer0.muse.channel.DingtalkReceiver by inject()
    private val qqReceiver: io.zer0.muse.channel.QqReceiver by inject()
    private val feishuReceiver: io.zer0.muse.channel.FeishuReceiver by inject()

    /** v2.6.9: 主动消息重建版调度器（牵挂账本模型）。 */
    private val proactiveScheduler: io.zer0.muse.proactive.ProactiveScheduler by inject()
    private val proactiveBacklogRepository: io.zer0.muse.data.proactive.ProactiveBacklogRepository by inject()
    private val proactiveBacklogWorkScheduler: io.zer0.muse.proactive.ProactiveBacklogWorkScheduler by inject()
    private val proactiveNotificationRecovery: io.zer0.muse.proactive.ProactiveNotificationRecovery by inject()
    private val themeScheduler: io.zer0.muse.ui.theme.ThemeScheduler by inject()
    private val modelCatalogRepository: io.zer0.muse.data.catalog.ModelCatalogRepository by inject()

    /** B14-4: 本地模型目录（内置 + 用户 + 远端三层）—— 远端层默认关闭，仅当装配处传入 URL 时才拉取。 */
    private val modelCatalogStore: io.zer0.muse.data.preset.ModelCatalogStore by inject()

    // v1.98: 云备份自动定时上传调度器
    private val cloudBackupScheduler: io.zer0.muse.schedule.CloudBackupScheduler by inject()
    private val ttsManager: TtsManager by inject()
    private val webSearchService: WebSearchService by inject()

    /** v1.133: GitHub Release 更新通知器(应用启动后异步检查)。 */
    private val updateNotifier: io.zer0.muse.update.UpdateNotifier by inject()

    /** P2-4: 审计日志记录器(启动时清理过期日志)。 */
    private val auditLogger: io.zer0.muse.data.audit.AuditLogger by inject()

    /** v1.92: ChatViewModel 为 single 单例,onCleared 永不调用,需在 ON_STOP 时手动释放资源。 */
    private val chatViewModel: ChatViewModel by inject()

    /** P1-1: Hook 注册表 — 在应用生命周期事件中调用 AppLifecycleHook。 */
    private val hookRegistry: io.zer0.muse.hook.HookRegistry by inject()
    private val pluginManager: io.zer0.muse.data.plugin.PluginManager by inject()

    /** P1-2: Worldbook 仓库 — 启动时注册 WorldBookHook。 */
    private val worldBookRepository: io.zer0.muse.worldbook.WorldBookRepository by inject()

    /** v1.0.12: RAG 服务 — 启动时异步加载持久化的 HNSW 索引(若已落盘)。 */
    private val ragService: io.zer0.muse.rag.RagService by inject()

    /** 会话附件索引服务 — 启动时清理上个进程遗留的孤儿附件索引。 */
    private val sessionAttachmentService: io.zer0.muse.rag.SessionAttachmentService by inject()

    /**
     * v1.0.47: 系统提示组装器 — 启动时异步预热 buildStaticSnapshot,
     * 让 DataStore(chatPreferences/userProfile) + buildToolManifestSection 子缓存提前加载,
     * 把用户首次进会话的 system prompt 构建从 ~690ms 降到 ~200ms。
     */
    private val systemPromptAssembler: io.zer0.muse.transformer.SystemPromptAssembler by inject()

    /** v1.0.17: 快速记录 Room 迁移 — 注入旧 JSON 存储 + Room DAO,启动时一次性迁移。 */
    private val quickNoteStore: QuickNoteStore by inject()
    private val quickNoteDao: QuickNoteDao by inject()

    // B5-01: 启动时恢复被强杀的中断生成(生成检查点)
    private val sessionRepository: io.zer0.muse.data.session.SessionRepository by inject()

    // B5-02: 启动时恢复被强杀中断的群聊生成账本
    private val groupChatScheduler: io.zer0.muse.schedule.GroupChatScheduler by inject()
    private val chatGenerationManager: io.zer0.muse.schedule.ChatGenerationManager by inject()

    /** 备份恢复账本；启动时检查上次是否停在跨存储恢复中间。 */
    private val restoreJournal: io.zer0.muse.backup.RestoreJournal by inject()

    /** 恢复服务；启动时优先回滚未完成的跨存储恢复。 */
    private val backupService: io.zer0.muse.backup.BackupService by inject()

    // 工具注册器启动引导:强制实例化全部 lazy single,让 100+ 工具可用
    private val toolRegistrarBootstrapper: io.zer0.muse.tools.ToolRegistrarBootstrapper by inject()

    // MCP 注册表必须在应用启动时实例化,否则只打开过 MCP 设置页的进程才会连接 server,
    // 主聊天页首次进入时看不到动态注册的 mcp_* 工具。
    private val mcpRegistry: io.zer0.muse.mcp.McpRegistry by inject()

    /** Agent 中枢：重启后对账租约过期的在途 run，并把它们标成 UNKNOWN。 */
    private val botTaskScheduler: io.zer0.muse.data.agentbot.BotTaskScheduler by inject()
    private val botBackgroundDriver: io.zer0.muse.data.agentbot.AgentBotBackgroundDriver by inject()

    /** Agent 中枢：关闭再启用时的对账（与重启对账语义不同，见类 KDoc）。 */
    private val botModeReconciler: io.zer0.muse.data.agentbot.AgentBotModeReconciler by inject()

    /** 应用级 scope:启动一次性任务用,独立于 Koin 注册的 IO scope。 */
    // v0.53: 加 GlobalCoroutineExceptionHandler,防止协程内未捕获异常导致应用崩溃(企业级容错)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + GlobalCoroutineExceptionHandler)

    /** MainActivity waits for an interrupted restore rollback before creating DB-backed screens. */
    private val _startupReady = MutableStateFlow(false)
    val startupReady: StateFlow<Boolean> = _startupReady.asStateFlow()

    /** 恢复隔离状态：UI 可据此显示可重试提示，且不写入持久安全模式。 */
    private val _restoreStartupState = MutableStateFlow<io.zer0.muse.backup.RestoreStartupCoordinator.StartupState>(
        io.zer0.muse.backup.RestoreStartupCoordinator.StartupState.Ready,
    )
    val restoreStartupState: StateFlow<io.zer0.muse.backup.RestoreStartupCoordinator.StartupState> =
        _restoreStartupState.asStateFlow()

    /** 同一进程只触发一次 app_resume 巡检，避免 HomeScreen 重组重复调用决策 LLM。 */
    private val resumePatrolTriggered = AtomicBoolean(false)

    /** v0.32: keepAwake 设置开启时持有的 PARTIAL_WAKE_LOCK,null 表示未持有。 */
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        // Phase 8.10: CrashHandler 必须最先安装(在 startKoin 之前,避免 Koin 初始化崩溃漏捕获)
        MuseCrashHandler.install(this)
        // v2.5.3 (P1-2): 暴露 Application Context 给 DataStore 损坏备份逻辑,
        // 使 muse_settings 文件损坏时能在重建前备份现场。
        io.zer0.muse.data.SettingsStoreContextHolder.applicationContext = applicationContext
        // 本地离线语音:给 asr 包注入 Application Context,小手机的整段转写据此判断模型是否就绪
        io.zer0.muse.asr.local.LocalModelStoreBridge.init(applicationContext)
        // 工具调用断点续传的落盘位置。不初始化的话所有读写都静默跳过,
        // 日志里只剩一串 "fileRef 未初始化",重启后也恢复不出中断的调用。
        io.zer0.muse.chat.PendingToolCallStore.init(applicationContext)
        // Phase 11.3: 文件日志(便于真机验证后回捞,cacheDir 卸载自动清理)
        Logger.initFileLog(this)
        appScope.launch { io.zer0.muse.backup.BackupPreviewFiles.removeInterrupted(cacheDir) }
        // v2.6.23(S4): 主线程卡顿计数(诊断卡数据源)。Printer 只做时间戳差值,
        // 不在消息路径上分配对象;安装必须在首帧之前,否则窗口统计缺头部消息。
        io.zer0.muse.diagnostics.MainThreadJankTracker.install()
        val displayMetrics = resources.displayMetrics
        val configuration = resources.configuration
        Logger.i(
            "MuseApp",
            "device=${Build.MANUFACTURER}/${Build.MODEL}, api=${Build.VERSION.SDK_INT}, " +
                "display=${displayMetrics.widthPixels}x${displayMetrics.heightPixels}, " +
                "densityDpi=${displayMetrics.densityDpi}, density=${displayMetrics.density}, " +
                "scaledDensity=${displayMetrics.scaledDensity}, fontScale=${configuration.fontScale}, " +
                "windowDp=${configuration.screenWidthDp}x${configuration.screenHeightDp}, " +
                "smallestWidthDp=${configuration.smallestScreenWidthDp}",
        )
        // 调试日志内存存储 + Logger sink 注册(DebugScreen 通过此 sink 接收所有日志)
        io.zer0.muse.debug.DebugLogStore.init(this)
        Logger.sink = { level, tag, msg, t ->
            io.zer0.muse.debug.DebugLogStore.log(level, tag, msg, t)
        }
        Logger.i("MuseApp", "onCreate: muse 启动")
        // H1: Safe Mode 检查 — 上次崩溃后跳过全部服务启动,仅保留 CrashHandler + Logger。
        // MainActivity.onCreate 会再次检查并展示 SafeModeScreen,这里提前 return 防止
        // Koin/后台 Runner 再次触发同一崩溃,导致用户无法抵达 SafeModeScreen
        if (MuseCrashHandler.checkSafeMode(this)) {
            Logger.w("MuseApp", "Safe mode active — 跳过服务初始化")
            // v2.6.0: 安全模式同样安装 Activity 追踪(OAuth 等仍可用)
            io.zer0.muse.ui.common.CurrentActivityTracker.install(this)
            super.onCreate()
            return
        }
        super.onCreate()
        // v2.6.0: 安装应用级 Activity 追踪 —— OAuth Auth Code Flow 需真实 Activity
        // 启动浏览器 Intent,部分 Compose 容器下 findActivity() 可能拿不到上下文。
        io.zer0.muse.ui.common.CurrentActivityTracker.install(this)
        // StrictMode:仅 debug 构建,检测主线程磁盘读写/网络访问违规并 penaltyLog。
        // 必须在服务初始化前启用,以便捕获 Koin/Runner 初始化期间的违规;release 不启用避免性能开销。
        if (BuildConfig.DEBUG) {
            configureStrictMode()
        }
        // v1.91-hotfix: startKoin 包裹 resultOf,失败时标记 Safe Mode 并跳过服务初始化。
        // 若 startKoin 抛异常(模块加载失败/循环依赖等)且不被捕获,会直接崩溃;
        // 更糟的是 GlobalContext 可能处于未注册状态,后续 MainActivity by inject() 会
        // 崩溃 "KoinApplication has not been started" — 那是二次崩溃,真正原因被掩盖。
        // 这里捕获后标记 Safe Mode,下次启动 MainActivity 会走 SafeModeScreen 路径。
        val koinResult =
            resultOf {
                startKoin {
                    androidContext(this@MuseApp)
                    modules(allKoinModules)
                }
            }
        if (koinResult.getOrNull() == null) {
            koinResult.onError { msg, t ->
                Logger.e("MuseApp", "startKoin 失败 — 标记 Safe Mode 并跳过服务初始化: $msg", t)
            }
            MuseCrashHandler.markSafeMode(this)
            return
        }
        val incompleteRestore = restoreJournal.incompleteEntry()
        val initializeRuntime: MuseApp.() -> Unit = {
            // 强制实例化全部工具注册器，让 100+ 工具在启动后即可用
            toolRegistrarBootstrapper
            // v2.6.7: 待办落库出口 —— 此前只写进程内存，切会话即丢。
            // 用全局容器取仓储（工具注册器是同步初始化的，不方便再插一个构造参数），
            // 取不到时保持纯内存行为，不影响启动。
            runCatching {
                val repo =
                    org.koin.core.context.GlobalContext.get()
                        .get<io.zer0.muse.data.todo.SessionTodoRepository>()
                io.zer0.muse.tools.TodoTool.installPersistence { sessionId, list ->
                    repo.save(sessionId, list)
                }
            }.onFailure { Logger.w("MuseApp", "待办持久化注入失败，退化为纯内存: ${it.message}") }
            // 断点续传与核心路由依赖：同步保留。AutomationInitializer / MCP 启动等非首帧工作延后到 IO。
            // 快速记录系统悬浮窗默认关闭:清理旧版本可能遗留的默认开启状态。
            appScope.launch {
                try {
                    settings.migrateQuickCaptureOverlayDefaultOffIfNeeded()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w("MuseApp", "快速记录悬浮窗默认值迁移失败: ${e.message}", e)
                }
            }
            appScope.launch {
                try {
                    settings.migrateUserAvatarToPrivateStorageIfNeeded()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w("MuseApp", "用户头像私有存储迁移失败: ${e.message}", e)
                }
            }
            // v1.0.53: RAG embedding 来源一次性迁移。读路径不再改写配置,必须启动时迁移一次,
            // 否则 pre-v1.0.53 存下的云端配置会被静默降级成关键词检索。
            appScope.launch {
                try {
                    settings.migrateRagEmbeddingSourceIfNeeded()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w("MuseApp", "RAG embedding 来源迁移失败: ${e.message}", e)
                }
            }
            // Phase 8.10: 创建通知渠道(幂等,Android 8.0+ 必需)
            notificationManager.ensureChannels()
            // 非首帧初始化任务（ANR 监控 / MCP 连接 / 通知监听 / 记忆调度）全部异步到 IO，缩短冷启动阻塞。
            appScope.launch(Dispatchers.IO) {
                resultOf { io.zer0.muse.crash.AnrWatcher(this@MuseApp, settings, auditLogger).start() }
                    .onError { msg, t -> Logger.w("MuseApp", "AnrWatcher 启动失败: $msg", t) }
                resultOf { mcpRegistry.startAll() }
                    .onError { msg, t -> Logger.w("MuseApp", "mcpRegistry.startAll 失败: $msg", t) }
                resultOf { io.zer0.muse.notification.MuseNotificationListenerService.initialize(this@MuseApp) }
                    .onError { msg, t -> Logger.w("MuseApp", "通知监听历史恢复失败: $msg", t) }
                resultOf { memoryTicker.start() }
                    .onError { msg, t -> Logger.w("MuseApp", "memoryTicker.start 失败: $msg", t) }
                // v2.6.2（用户反馈）: 启动通知 → 记忆后台梳理调度。
                // 默认关（notificationMemoryEnabledFlow=false），未开启时调度器空转不调 LLM。
                resultOf { notificationMemoryScheduler.start() }
                    .onError { msg, t -> Logger.w("MuseApp", "notificationMemoryScheduler.start 失败: $msg", t) }
                // v2.6.2（记忆审计）: 启动记忆辅助数据清理调度（群聊记忆 / Agent 私信）
                resultOf { memoryHousekeepingScheduler.start() }
                    .onError { msg, t -> Logger.w("MuseApp", "memoryHousekeepingScheduler.start 失败: $msg", t) }
            }
            // v1.0.51: 存量记忆迁移 — 升级后首次启动补跑历史 session 的 rollingSummary
            // 三道守卫保证幂等:DataStore 标志位 + AtomicBoolean + 记忆开关
            // 通过 backfillProgressFlow 实时报告进度,MemoryScreen 顶部显示进度条
            appScope.launch {
                resultOf { memoryBackfillMigration.migrateIfNeeded() }
                    .onError { msg, t -> Logger.w("MuseApp", "memory backfill 迁移失败: $msg", t) }
                    .onSuccess { ran -> if (ran) Logger.i("MuseApp", "memory backfill 迁移已执行") }
            }
            // v1.0.52 P2-2: 确保默认记忆 Space 存在(防止数据库迁移异常导致默认 Space 缺失)
            appScope.launch {
                resultOf { memorySpaceRepository.ensureDefaultSpaceExists() }
                    .onError { msg, t -> Logger.w("MuseApp", "ensureDefaultSpaceExists 失败: $msg", t) }
            }
            // 文件夹会话计数校准：`folders.sessionCount` 是冗余字段，删除会话的路径
            // 长期没有递减，存量数据里会留下 -1 之类的漂移值。这里按真实行数校正一次，
            // 幂等且只在发现不一致时写库（正常情况零写入），失败不影响启动。
            appScope.launch {
                resultOf { folderRepository.reconcileSessionCounts() }
                    .onError { msg, t -> Logger.w("MuseApp", "文件夹计数校准失败: $msg", t) }
            }
            // B5-01: 启动时恢复被强杀的中断生成(已产出内容 + [已中断] 标记)
            appScope.launch {
                resultOf { sessionRepository.recoverInterruptedGenerations() }
                    .onError { msg, t -> Logger.w("MuseApp", "恢复中断生成失败: $msg", t) }
            }
            // A9: B5-01 只处理 generation_checkpoints,回合账本里的悬挂行需要单独收敛 ——
            // 上一次进程被杀时 turn 行没机会写 finishedAt,既不标失败也不被接管。
            // 只处理超过保守窗口的行,重复启动幂等,失败不影响启动。
            appScope.launch {
                resultOf { sessionRepository.closeStaleOpenTurns() }
                    .onSuccess { if (it > 0) Logger.i("MuseApp", "已收敛悬挂生成回合: $it 条") }
                    .onError { msg, t -> Logger.w("MuseApp", "收敛悬挂生成回合失败: $msg", t) }
            }

            // v1.0.74: 启动清理孤儿子 agent 线程(进程被杀遗留的 open 线程 → closed,
            // 避免"后台子 agent 任务"跨版本残留显示)
            appScope.launch {
                resultOf { subagentThreadStore.cleanupOrphanThreads() }
                    .onError { msg, t -> Logger.w("MuseApp", "清理孤儿子 agent 线程失败: ${t?.message ?: msg}") }
            }

            // 从已恢复的会话取引用后再清理，给正在派发的媒体和历史附件正确的保留优先级。
            appScope.launch {
                resultOf {
                    io.zer0.muse.channel.ChannelInbox.attach(this@MuseApp)
                    io.zer0.muse.channel.ChannelConversationStore.attach(this@MuseApp)
                    val inbound = io.zer0.muse.channel.ChannelInbox.journal.snapshot()
                    io.zer0.muse.channel.ChannelConversationStore.recoverAttachmentReferences(inbound)
                    val conversations = io.zer0.muse.channel.ChannelConversationStore.conversations.value.values
                    val protectedMedia = buildSet {
                        inbound.mapNotNullTo(this) { it.mediaPath.takeIf(String::isNotBlank) }
                        conversations
                            .flatMap { it.turns }
                            .mapNotNullTo(this) { it.mediaPath.takeIf(String::isNotBlank) }
                    }
                    io.zer0.muse.channel.ChannelMediaCleaner.cleanup(
                        java.io.File(filesDir, io.zer0.muse.channel.CHANNEL_MEDIA_DIRECTORY),
                        protectedPaths = protectedMedia,
                        archivedPaths = conversations.asSequence().flatMap { it.archivedAttachments.asSequence() }
                            .map { it.path }.toSet(),
                    )
                }.onError { msg, t -> Logger.w("MuseApp", "channel_media 清理失败: $msg", t) }
            }

            // B5-02: 启动时恢复被强杀中断的群聊生成账本(从断点续跑)
            appScope.launch {
                resultOf { groupChatScheduler.recoverInterruptedGenerations() }
                    .onError { msg, t -> Logger.w("MuseApp", "恢复群聊账本失败: $msg", t) }
            }
            // 中枢的驱动循环与关开对账都只在开关打开时跑。
            //
            // 之前 start() 写在这个 if 外面：开关关着时它也照样每 5 秒醒一次
            // （tick / sweepOverdue / expireApprovals / sweepOrphanTemps / pruneEvents），
            // 一个整功能都没启用的用户平白承担一份常驻轮询开销。
            // 与下面这句注释说的"关着的时候中枢不该有任何后台动作"直接冲突。
            if (io.zer0.muse.feature.FeatureFlags.AGENT_BOT) {
                // 重启对账只在中枢启用时运行，关闭功能时保持该子系统静止。
                appScope.launch {
                    resultOf { botTaskScheduler.reconcileAfterRestart() }
                        .onError { msg, t -> Logger.w("MuseApp", "中枢任务对账失败: ${t?.message ?: msg}", t) }
                    resultOf { botModeReconciler.reconcileOnEnable("default") }
                        .onError { msg, t -> Logger.w("MuseApp", "中枢审批对账失败: ${t?.message ?: msg}", t) }
                    resultOf { botTaskScheduler.resumeRuntimeMissingTasks() }
                        .onError { msg, t -> Logger.w("MuseApp", "运行环境任务续跑失败: ${t?.message ?: msg}", t) }
                    botTaskScheduler.start()
                }
                // 后台收件箱消费者：用户离开 Agent 页后，任务结果照样要发出来。
                // 只写进对话还不够——应用在后台时也要有一条通知。
                botBackgroundDriver.start(appScope)
                // 冷启动消费云端电脑事件，并按用户真实配置按需注册夜间整理与持续跟进/小应用巡检。
                appScope.launch {
                    val koin = org.koin.java.KoinJavaComponent.getKoin()
                    resultOf {
                        koin.get<io.zer0.muse.data.agentbot.ComputeNodeEventBridge>().start(appScope)
                    }.onError { msg, t ->
                        Logger.w("MuseApp", "云电脑事件桥启动失败: ${t?.message ?: msg}", t)
                    }
                    resultOf {
                        if (io.zer0.muse.data.agentbot.AgentDreamStore(this@MuseApp).isEnabled()) {
                            io.zer0.muse.data.agentbot.AgentDreamScheduler.scheduleNightly(this@MuseApp)
                        }
                    }.onError { msg, t ->
                        Logger.w("MuseApp", "夜间整理调度注册失败: ${t?.message ?: msg}", t)
                    }
                    resultOf {
                        val db = koin.get<io.zer0.muse.data.session.MuseDb>()
                        if (db.agentWatcherDao().listActive().isNotEmpty()) {
                            koin.get<io.zer0.muse.data.agentbot.AgentWatcherEngine>()
                        }
                        if (db.cardEntityDao().observePinnedSpaces().first().isNotEmpty()) {
                            koin.get<io.zer0.muse.data.agentbot.AgentSpaceEngine>()
                        }
                    }.onError { msg, t ->
                        Logger.w("MuseApp", "后台跟进与小应用引擎按需预热失败: ${t?.message ?: msg}", t)
                    }
                }
            } // v1.92: ChatViewModel 为 single 单例,onCleared 永不调用。
            // 注册 ProcessLifecycleOwner 观察者,在 ON_STOP 时释放 TTS/ASR 资源并停止 memory ticker,
            // 在 ON_START 时重启 memory ticker。
            // P2-23: 启动期强制实例化 ChatViewModel — 其 init 会注册媒体工具
            // (generate_image / generate_video / generate_qr_code)到 ToolRegistry;
            // 原为 lazy inject,仅 UI/前台流程首次访问,后台启动流(定时任务、自动化、
            // 无 UI 的场景)不触发 → 媒体工具缺失。启动即解析保证所有入口可用。
            runCatching { chatViewModel.toString() }
                .onFailure { t -> Logger.w("MuseApp", "ChatViewModel Early-init 失败: ${t.message}", t) }
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_STOP -> {
                            Logger.i("MuseApp", "Process ON_STOP: 释放 ChatViewModel 资源 + 停止 MemoryTicker")
                            // v1.0.29: 切后台时如果正在生成,启动前台服务保活。必须同步执行。
                            resultOf { chatViewModel.onAppBackground() }
                                .onError { msg, t -> Logger.w("MuseApp", "chatViewModel.onAppBackground 失败: $msg", t) }
                            // ChatGenerationManager 在任务登记时立即启动前台服务；这里不再重复启动。
                            // 这样单聊、群聊以及工具计划都由同一个 activeGenerations 快照保活。
                            resultOf { chatViewModel.releaseForBackground() }
                                .onError { msg, t -> Logger.w("MuseApp", "chatViewModel.release 失败: $msg", t) }
                            // v1.0.30: memoryTicker.stop 含 30s 超时等待，移入协程
                            appScope.launch {
                                resultOf { memoryTicker.stop() }
                                    .onError { msg, t -> Logger.w("MuseApp", "memoryTicker.stop 失败: $msg", t) }
                                // P1-1: AppLifecycleHook.onAppBackground
                                resultOf {
                                    hookRegistry.executeNoResult(
                                        io.zer0.muse.hook.AppLifecycleHook::class,
                                    ) { it.onAppBackground() }
                                }
                                    .onError { msg, t -> Logger.w("MuseApp", "AppLifecycleHook.onAppBackground 失败: $msg", t) }
                                resumePatrolTriggered.set(false)
                            }
                        }
                        Lifecycle.Event.ON_START -> {
                            // 生成任务可能仍在执行，不能因为页面回到前台就停止保活服务。
                            // ChatGenerationService 会在 activeGenerations 变空后自行退出。
                            resultOf { chatViewModel.onAppForeground() }
                                .onError { msg, t -> Logger.w("MuseApp", "chatViewModel.onAppForeground 失败: $msg", t) }
                            // 回前台时重启 memory ticker
                            resultOf { memoryTicker.start() }
                                .onError { msg, t -> Logger.w("MuseApp", "memoryTicker.start 失败: $msg", t) }
                            if (resumePatrolTriggered.compareAndSet(false, true)) {
                                appScope.launch {
                                    resultOf {
                                        proactiveScheduler.runCycle(
                                            io.zer0.muse.proactive.ProactiveScheduler.TRIGGER_RESUME,
                                        )
                                    }.onError { msg, t -> Logger.w("MuseApp", "app_resume 主动消息巡检失败: $msg", t) }
                                }
                            }
                            // v1.0.16: 回前台清理 OkHttp 空闲连接，移入协程
                            appScope.launch {
                                resultOf { io.zer0.ai.core.ProviderHttpSupport.evictIdleConnections() }
                                    .onError { msg, t -> Logger.w("MuseApp", "evictIdleConnections 失败: $msg", t) }
                                // P1-1: AppLifecycleHook.onAppForeground
                                resultOf {
                                    hookRegistry.executeNoResult(
                                        io.zer0.muse.hook.AppLifecycleHook::class,
                                    ) { it.onAppForeground() }
                                }
                                    .onError { msg, t -> Logger.w("MuseApp", "AppLifecycleHook.onAppForeground 失败: $msg", t) }
                            }
                        }
                        else -> {}
                    }
                },
            )
            // Phase 8.2: 确保默认 Assistant 存在(fire-and-forget,失败不阻塞启动)
            appScope.launch {
                // v2.x（用户反馈）: 优先使用用户设置的默认助手指针（删除默认助手后会指向另一个助手）
                resultOf {
                    val preferred = settings.getDefaultAssistantId()
                    assistantRepository.ensureDefaultExists(preferred)
                }
                    .onError { msg, t -> Logger.w("MuseApp", "ensureDefaultExists 失败", t) }
                // P1-4: 注册楼层式上下文限制 Hook
                resultOf {
                    hookRegistry.register(io.zer0.muse.hook.FloorContextLimiterHook(settings))
                }.onError { msg, t -> Logger.w("MuseApp", "FloorContextLimiterHook 注册失败: $msg", t) }
                // P2-03: 工具阶段投到系统通知（切走应用也能看到"在做什么"；通知被关时管理器内部降级）
                resultOf {
                    hookRegistry.register(
                        io.zer0.muse.hook.TaskStageNotificationHook(notificationManager),
                    )
                }.onError { msg, t -> Logger.w("MuseApp", "TaskStageNotificationHook 注册失败: $msg", t) }
                // P1-2: 注册 Worldbook 动态提示注入 Hook(常驻 + 关键词触发 + 深度注入)
                resultOf {
                    hookRegistry.register(io.zer0.muse.worldbook.WorldBookHook(worldBookRepository))
                }.onError { msg, t -> Logger.w("MuseApp", "WorldBookHook 注册失败: $msg", t) }
                // v2.x（插件 Hook 体系 MVP）: 把已启用插件声明的 prompt_finalize hook 挂进注册表。
                resultOf {
                    io.zer0.muse.data.plugin.PluginHookBridge(
                        context = applicationContext,
                        pluginManager = pluginManager,
                        hookRegistry = hookRegistry,
                        appScope = appScope,
                        settings = settings,
                    ).start()
                }.onError { msg, t -> Logger.w("MuseApp", "PluginHookBridge 启动失败: $msg", t) }
                // 插件激活会在启动时评估插件脚本，而 JsSandbox 原先只在工具被调用时才 init，
                // 导致所有带 JS 入口的插件在开机第一次激活时必然报「JsSandbox 未初始化」。
                // 在派发激活事件之前先把 sandbox 就绪（init 幂等）。
                resultOf { io.zer0.muse.tools.JsSandbox.init(applicationContext) }
                    .onError { msg, t -> Logger.w("MuseApp", "JsSandbox init 失败: $msg", t) }
                // v2.6.13: 插件激活事件（activationEvents）派发。
                // 之前这个字段只被展示、从不派发，作者写了 onStartup 也不会被叫到。
                resultOf {
                    // 从 Koin 取单例：PluginScheduleRunner 的同一依赖也从这里解析，
                    // 两边手工各造一座桥会让激活去重状态分叉。
                    val bridge = org.koin.java.KoinJavaComponent.get<
                        io.zer0.muse.data.plugin.PluginActivationBridge,
                        >(io.zer0.muse.data.plugin.PluginActivationBridge::class.java)
                    bridge.start()
                    // 发送链路通过这个持有者投 onMessage（加构造参数会撞 LongParameterList）
                    io.zer0.muse.data.plugin.PluginActivationBridge.install(bridge)
                    // 插件写消息通道（app.messages）：同样走进程级持有，
                    // 避免给 SkillMediaToolsImpl 再加构造参数（那会连带 detekt 基线失配）
                    io.zer0.muse.data.plugin.PluginMessageChannels.install(
                        org.koin.java.KoinJavaComponent.get(
                            io.zer0.muse.data.plugin.PluginMessageBridge::class.java,
                        ),
                    )
                    // 插件改外观通道（app.theme）：同样走进程级持有
                    io.zer0.muse.data.plugin.PluginAppearanceChannels.install(
                        org.koin.java.KoinJavaComponent.get(
                            io.zer0.muse.data.plugin.PluginAppearanceBridge::class.java,
                        ),
                    )

                    // 前台服务型插件（runtime.service）：有符合条件的才拉起服务宿主，
                    // 一个服务承载所有服务型插件，一条常驻通知说清有几个在跑
                    appScope.launch {
                        val ledger = io.zer0.muse.data.plugin.PluginCapabilityLedgers.shared(applicationContext)
                        val eligible = io.zer0.muse.data.plugin.PluginServiceEligibility.select(
                            pluginManager.list(),
                        ) { pluginId ->
                            ledger.isApproved(
                                pluginId,
                                io.zer0.muse.data.plugin.PluginCapabilityGateway.RUNTIME_SERVICE,
                            )
                        }
                        if (eligible.isNotEmpty()) {
                            io.zer0.muse.data.plugin.PluginServiceHostService.start(this@MuseApp)
                        }
                    }
                    // P3b: 工具调用事件转给插件（观察型，按能力授权；默认关闭）
                    hookRegistry.register(io.zer0.muse.hook.PluginEventHook(bridge))
                    // P3b: 决策型钩子（只能收窄；默认关闭，需 hook.toolCallBefore 授权）
                    hookRegistry.register(io.zer0.muse.hook.PluginToolDecisionHook(bridge))
                    // P3b: 插件追加系统提示词（默认关闭；追加内容一律带来源标记）
                    hookRegistry.register(io.zer0.muse.hook.PluginSystemPromptHook(bridge))
                    // provider 并入：kind=provider 的插件把包内 provider.json 同步进供应商注册表
                    val providerSync = io.zer0.muse.data.plugin.PluginProviderSync(
                        pluginManager,
                        org.koin.java.KoinJavaComponent.get(
                            io.zer0.ai.plugin.ProviderPluginRegistry::class.java,
                        ),
                    )
                    appScope.launch { providerSync.sync() }
                    appScope.launch { pluginManager.revisionFlow.collect { providerSync.sync() } }
                    // 定时任务：只在应用进程存活时按间隔触发（不假装支持后台唤醒）
                    // 从 Koin 取（带落盘存储的实例），与后台唤醒用的是同一个
                    val scheduleRunner = org.koin.java.KoinJavaComponent.get<
                        io.zer0.muse.data.plugin.PluginScheduleRunner,
                        >(io.zer0.muse.data.plugin.PluginScheduleRunner::class.java)
                    appScope.launch {
                        while (true) {
                            runCatching { scheduleRunner.tick() }
                                .onFailure { Logger.w("MuseApp", "插件定时任务 tick 失败: ${it.message}") }
                            kotlinx.coroutines.delay(scheduleTickMs)
                        }
                    }
                }.onError { msg, t -> Logger.w("MuseApp", "PluginActivationBridge 启动失败: $msg", t) }
                // v2.x（诊断导出项目 A）: 生成链路轨迹记录仪初始化（纯观察者，异常内部吞）
                resultOf { io.zer0.muse.diagnostic.GenerationTrace.init(applicationContext) }
                    .onError { msg, t -> Logger.w("MuseApp", "GenerationTrace init 失败: $msg", t) }
                // v2.x Agent 化: 异步初始化自动化模块，再注册设备能力档案 Hook。
                resultOf {
                    val toolRegistry =
                        org.koin.java.KoinJavaComponent.get<io.zer0.muse.tools.ToolRegistry>(
                            io.zer0.muse.tools.ToolRegistry::class.java,
                        )
                    io.zer0.muse.automation.AutomationInitializer.initialize(applicationContext, toolRegistry)
                    if (io.zer0.muse.automation.AutomationInitializer.isInitialized) {
                        hookRegistry.register(
                            io.zer0.muse.automation.capability.DeviceCapabilityHook(
                                automationManager = io.zer0.muse.automation.AutomationInitializer.manager,
                                // 虚拟屏的权限门与 ShellExecutor 同源:有 Shizuku 或 Root 即可建屏
                                // (见 VirtualDisplayServerManager.channelState 的同款判定)。
                                virtualDisplayProbe = {
                                    val st = io.zer0.muse.automation.AutomationInitializer.manager.permissionState.value
                                    st.shellEnabled || st.rootEnabled
                                },
                                // 注意:此处在 appScope.launch 内,`this` 是 CoroutineScope,
                                // 必须显式传 Application context。
                                nodeRuntimeProbe = {
                                    io.zer0.muse.runtime.MuseRuntime.isReady(applicationContext)
                                },
                                // 自动化总闸：关掉时让档案第一句就说明，避免模型白试。
                                automationEnabledProbe = {
                                    runCatching {
                                        org.koin.java.KoinJavaComponent.get<io.zer0.muse.data.SettingsRepository>(
                                            io.zer0.muse.data.SettingsRepository::class.java,
                                        ).automationEnabled()
                                    }.getOrDefault(true)
                                },
                            ),
                        )
                    }
                }.onError { msg, t -> Logger.w("MuseApp", "DeviceCapabilityHook 注册失败: $msg", t) }
            }
            // Phase 8.8: 初始化内置 Skills(缺失则插入;已存在仅刷新定义字段,保留用户启停)
            // P0-11: 不用 upsert(REPLACE)——避免用 seed 的 enabled 覆盖用户关闭的选择。
            // v2.x: 改 seedOrRefreshBuiltIn——纯 IGNORE 会导致老库 schema 永不更新
            // (模型看不到内置技能新增/变更的参数,如 knowledge_search.threshold)。
            appScope.launch {
                resultOf {
                    SkillExecutor.BUILT_IN_SKILLS.forEach { skillRepository.seedOrRefreshBuiltIn(it) }
                }.onError { msg, t -> Logger.w("MuseApp", "内置 Skills 初始化失败", t) }
            }
            // 默认知识库兜底：文档写的是 kb_id="default"，但没有任何路径建过这一行
            // （MIGRATION_38_39 只建表不插数据）。缺了它，知识库页面顶层列不出 KB，
            // 直接显示「知识库为空」，而首页计数仍能数到文档 —— 表现为「导入进去不显示」。
            // 必须在 seedDevDocs 之前跑：内置文档也要有可归属的库。
            appScope.launch {
                resultOf { knowledgeDefaultKbEnsurer.ensureExists() }
                    .onError { msg, t -> Logger.w("MuseApp", "默认知识库兜底失败", t) }
            }
            // v0.43: seed 内置开发文档到知识库(用稳定 id,升级时内容更新但不重复;fileType="devdoc" 用于 UI 过滤)
            // v2.4.x: seed 后追加内部文档向量索引(增量、后台;embedding 不可用时保留关键词兜底)
            appScope.launch {
                resultOf { seedDevDocs() }
                    .onError { msg, t -> Logger.w("MuseApp", "seedDevDocs 失败", t) }
                resultOf { indexDevDocs() }
                    .onError { msg, t -> Logger.w("MuseApp", "indexDevDocs 失败", t) }
            }
            // v1.0.17: 快速记录 JSON → Room 一次性迁移
            // 通过 SharedPreferences 标志 quick_notes_migrated 保证仅执行一次:
            //  - 首次升级用户:标志 false → 迁移 → 置 true
            //  - 已迁移/新装用户:标志 true 或 JSON 无数据 → 空跑后置 true
            // fire-and-forget,失败不阻塞启动(下次启动重试,upsert REPLACE 幂等)
            appScope.launch {
                resultOf { migrateQuickNotesIfNeeded() }
                    .onError { msg, t -> Logger.w("MuseApp", "快速记录迁移失败: ${t?.message ?: msg}", t) }
            }
            // 经验库统一数据源：旧 Room 表一次性导入到文件存储，此后生产链路只读经验库。
            // fire-and-forget：失败不阻塞启动，且不写完成标志，下次启动继续补剩下的行。
            appScope.launch {
                resultOf { experienceLegacyImporter.importOnce() }
                    .onError { msg, t -> Logger.w("MuseApp", "经验库导入失败: $msg", t) }
            }
            // v1.0.12: 启动时从 filesDir/rag/hnsw_index.bin 异步加载 HNSW 索引
            // (startKoin 之后、RagService 首次使用之前)。加载失败时首次检索走暴力遍历
            // (向后兼容,<5000 chunk 的库本就走暴力遍历),索引会在后续 indexDocument 累计
            // SAVE_INTERVAL 个 chunk 后自动重建并保存。fire-and-forget,不阻塞启动。
            appScope.launch {
                resultOf { ragService.loadVectorIndexIfNeeded(settings.getRagConfig()) }
                    .onError { msg, t -> Logger.w("MuseApp", "HNSW 索引加载失败: $msg", t) }
            }
            // 会话附件索引的内存状态不落库,进程重启后内存列表必为空。
            // 上一个进程留下的附件文档/分块若不清,会永远占着检索库并被当成普通文档命中。
            // 与 HNSW 加载并行无妨:deleteDocIndex 内部会自己确保索引已加载。
            appScope.launch {
                resultOf { sessionAttachmentService.cleanupOrphanedAttachments() }
                    .onError { msg, t -> Logger.w("MuseApp", "孤儿会话附件清理失败: $msg", t) }
            }
            // v1.0.14 P0-1: 订阅 ChatPreferences.hapticFeedback,同步到 MuseHaptics 总开关。
            // 用户在「设置 → 聊天行为 → 触感反馈」切换后,所有 MuseHaptics.light/medium/heavy/soft
            // 调用立即生效(无需重启)。MuseHaptics.enabled 是 @Volatile,UI 线程读取无并发风险。
            appScope.launch {
                settings.chatPreferencesFlow.collect { prefs ->
                    io.zer0.muse.ui.theme.MuseHaptics.setEnabled(prefs.hapticFeedback)
                }
            }
            // Phase 8.11: 若 Web 服务器已启用,自动启动(fire-and-forget,失败不阻塞启动)
            appScope.launch {
                resultOf {
                    if (settings.webServerConfigFlow.first().enabled) {
                        val started = webServer.start()
                        if (!started) {
                            Logger.w(
                                "MuseApp",
                                "WebServer 启动未完成: ${webServer.lastError.value ?: "unknown error"}",
                            )
                        }
                    }
                }.onError { msg, t -> Logger.w("MuseApp", "WebServer 启动失败: $msg", t) }
            }
            // v0.23: 启动定时任务轮询(后台协程,每 60s 检查到期任务并通知)
            // 真正崩溃已在 v0.22 修复(SettingsRepository init 块顺序),可安全恢复 Runner
            // M1: 统一用 resultOf{} 替代 runCatching{}(项目 Result 约定)
            resultOf { scheduledTaskRunner.start() }
                .onError { msg, t -> Logger.w("MuseApp", "ScheduledTaskRunner 启动失败", t) }
            // v2.6.9: 开机/进程重启后恢复常驻保活（用户开过才恢复）
            // 注意：从后台启动前台服务在 Android 12+ 有限制，失败不影响主流程。
            resultOf {
                appScope.launch {
                    if (settings.keepAliveEnabledFlow.first()) {
                        io.zer0.muse.schedule.KeepAliveService.start(this@MuseApp)
                        Logger.i("MuseApp", "已恢复常驻保活服务")
                    }
                }
            }.onError { msg, t -> Logger.w("MuseApp", "恢复常驻保活失败: $msg", t) }
            // v2.0: 渠道自动回复监听(webhook 入站 → 自动跑一轮 → 回发到来源)
            resultOf {
                io.zer0.muse.channel.ChannelContactMetaStore.attach(applicationContext)
                channelAutoReply.start()
            }
                .onError { msg, t -> Logger.w("MuseApp", "ChannelAutoReply 启动失败", t) }
            // v2.0: ClawBot 长轮询接收 — 只存在启用中的 WECLAW 渠道时才起接收循环。
            // 判定要读 ChannelManager 的持久化配置(启动时为空的 StateFlow),所以放在
            // 启动协程里先 refresh 再判;之后渠道增删/启停由接收器自己跟随起停。
            appScope.launch {
                resultOf { weClawReceiver.startForEnabledChannels() }
                    .onError { msg, t -> Logger.w("MuseApp", "WeClawReceiver 启动失败", t) }
            }
            // v2.0: Telegram 长轮询接收
            resultOf { telegramReceiver.restart() }
                .onError { msg, t -> Logger.w("MuseApp", "TelegramReceiver 启动失败", t) }
            // v2.0: 钉钉 Stream 接收
            resultOf { dingtalkReceiver.restart() }
                .onError { msg, t -> Logger.w("MuseApp", "DingtalkReceiver 启动失败", t) }
            // v2.0.1: QQ 机器人 WebSocket Gateway 接收(免公网)
            resultOf { qqReceiver.restart() }
                .onError { msg, t -> Logger.w("MuseApp", "QqReceiver 启动失败", t) }
            // v2.0.1: 飞书长连接接收(免公网)
            resultOf { feishuReceiver.restart() }
                .onError { msg, t -> Logger.w("MuseApp", "FeishuReceiver 启动失败", t) }
            // v1.104 P3: WorkManager 兜底 — App 被杀后由系统每 15 分钟拉起一次执行到期定时任务
            // KEEP 策略:已存在则保留旧 schedule(避免重复注册)
            // 不设 setExpedited / 网络约束:符合"省电"目标,无网时 executeTask 内部已记录 failed
            resultOf {
                val request =
                    PeriodicWorkRequestBuilder<io.zer0.muse.schedule.ScheduledTaskWorker>(
                        15,
                        TimeUnit.MINUTES,
                    ).setConstraints(Constraints.Builder().build()).build()
                WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                    io.zer0.muse.schedule.ScheduledTaskWorker.UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }.onError { msg, t -> Logger.w("MuseApp", "ScheduledTaskWorker 注册失败", t) }
            // 正常主动消息 lane 保持原有调度；积压消息由独立的唯一 WorkManager lane 逐条处理。
            resultOf { proactiveScheduler.start() }
                .onError { msg, t -> Logger.w("MuseApp", "ProactiveScheduler 启动失败", t) }
            startProactiveBacklogRecovery()
            appScope.launch {
                combine(
                    settings.scheduleWorkEnabledFlow,
                    settings.proactiveMessageConfigFlow,
                ) { workEnabled, config -> workEnabled && config.enabled }
                    .distinctUntilChanged()
                    .collect { enabled ->
                        if (enabled) {
                            resultOf { proactiveBacklogWorkScheduler.enqueueIfNeeded() }
                                .onError { msg, t -> Logger.w("MuseApp", "主动 backlog 排期失败: ${t?.message ?: msg}", t) }
                        }
                    }
            }
            // 模型能力目录:先注入现有目录(缓存/内置)保证立即可用,再静默刷新一次;
            // 刷新成功后重新注入(拉取失败绝不动现有缓存)。
            appScope.launch {
                io.zer0.ai.registry.ModelRegistry.installCatalog(modelCatalogRepository.current())
                resultOf { modelCatalogRepository.refresh() }
                    .onSuccess { io.zer0.ai.registry.ModelRegistry.installCatalog(modelCatalogRepository.current()) }
                    .onError { msg, t -> Logger.w("MuseApp", "模型目录刷新失败", t) }
                // B14-4: 本地模型目录（ModelCatalogStore）远端层。
                // 默认关闭：remoteUrl 为空时 refreshRemote 立即返回、不发任何请求；
                // 失败静默回退到已有缓存/内置目录（仅记日志）。
                resultOf { modelCatalogStore.refreshRemote() }
                    .onSuccess { r ->
                        if (r.updated) Logger.i("MuseApp", "本地模型目录远端层: ${r.message}")
                    }
                    .onError { msg, t -> Logger.w("MuseApp", "本地模型目录远端层刷新失败", t) }
            }
            // 旧朋友圈调度已下线：进程内 Runner 已删，periodic Worker 当初用 KEEP 注册，
            // 光删代码不会取消已排队的任务，升级上来的设备必须显式 cancel 一次。
            resultOf { WorkManager.getInstance(this).cancelUniqueWork(LEGACY_MOMENT_WORK_NAME) }
                .onError { msg, t -> Logger.w("MuseApp", "取消旧朋友圈 Worker 失败: ${t?.message ?: msg}", t) }
            // P3: 小手机后台自动发朋友圈 — 每 3 小时唤醒一次,四道判定(安静时段/90 分钟防抖/概率/有无角色)
            // 全在 :miniphone 模块内;KEEP 策略:已存在则保留旧排期,开关关掉时 Worker 每轮空转退出
            // 2.6.24: 小手机整体收起 —— 已经排期的周期任务不会因「不再注册」而消失,必须显式取消。
            if (io.zer0.muse.feature.FeatureFlags.MINI_PHONE) {
                resultOf { MiniPhoneMomentScheduler.start(this) }
                    .onError { msg, t -> Logger.w("MuseApp", "MiniPhoneMomentScheduler 注册失败: ${t?.message ?: msg}", t) }
            } else {
                MiniPhoneMomentScheduler.stop(this)
            }
            // v1.134 P0-1: 主动消息 WorkManager 兜底 — App 被杀后由系统每 15 分钟拉起一次检查
            // KEEP 策略:已存在则保留旧 schedule(避免重复注册);与 ScheduledTaskWorker 兜底对齐
            // P2-2: Worker 路径带冷启动防打扰(长时间未触发时仅更新 lastTriggeredAt,不立即发送)
            resultOf {
                // 旧的 Runner 版 Worker 已下线。它当初用 KEEP 策略注册，
                // 光删代码不会取消已排队的周期任务，必须显式 cancel，
                // 否则升级后两套调度会同时发主动消息。
                // 旧调度器的周期任务键。它当初用 KEEP 策略注册，
                // 光删代码不会取消已排队的任务 —— 升级上来的设备必须显式 cancel 一次，
                // 否则旧任务会一直把用户拉起来做无用的巡检。
                WorkManager.getInstance(this).cancelUniqueWork(LEGACY_PROACTIVE_WORK_NAME)
                val request =
                    PeriodicWorkRequestBuilder<io.zer0.muse.proactive.ProactiveWorker>(
                        15,
                        TimeUnit.MINUTES,
                    ).setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build(),
                    ).build()
                WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                    io.zer0.muse.proactive.ProactiveWorker.UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }.onError { msg, t -> Logger.w("MuseApp", "ProactiveWorker 注册失败", t) }
            // 插件定时任务的后台唤醒（schedule.background）：15 分钟系统下限，
            // 到期的任务由 PluginScheduleDue 判定后补跑；没授权的插件不会因此被唤醒
            resultOf {
                val request = PeriodicWorkRequestBuilder<io.zer0.muse.data.plugin.PluginScheduleWorker>(
                    15,
                    TimeUnit.MINUTES,
                ).setConstraints(Constraints.Builder().build()).build()
                WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                    io.zer0.muse.data.plugin.PluginScheduleWorker.UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }.onError { msg, t -> Logger.w("MuseApp", "PluginScheduleWorker 注册失败", t) }
            // v1.0.84: 每日总结 — 09:00 / 12:00 / 21:00 / 00:00 四个独立时点。
            // WorkManager 负责进程被杀后的兜底，进程内触发器负责进程存活时准点投递。
            // B-10: scheduleNext 需读配置时段(DataStore),放入 appScope 异步执行
            appScope.launch(io.zer0.muse.util.GlobalCoroutineExceptionHandler) {
                try {
                    io.zer0.muse.schedule.DailySummaryWorker.scheduleNext(this@MuseApp)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w("MuseApp", "DailySummaryWorker 调度失败: ${e.message}", e)
                }
            }
            resultOf {
                io.zer0.muse.schedule.DailySummaryWorker.startInProcess(this, appScope)
            }.onError { msg, t -> Logger.w("MuseApp", "DailySummary 进程内调度失败", t) }
            // v1.98: 云备份自动定时上传(每 10 分钟检查是否到期)
            resultOf { cloudBackupScheduler.start() }
                .onError { msg, t -> Logger.w("MuseApp", "CloudBackupScheduler 启动失败", t) }
            // v1.132: 云备份 WorkManager 兜底 — App 被杀后由系统每 15 分钟拉起一次检查到期备份
            // KEEP 策略:已存在则保留旧 schedule(避免重复注册);与 ScheduledTaskWorker 兜底对齐
            resultOf { cloudBackupScheduler.registerWorkManagerFallback(this) }
                .onError { msg, t -> Logger.w("MuseApp", "CloudBackupWorker 注册失败", t) }
            // v1.134 P1-1: 自动本地备份 Worker — 每日 1 次 WAL checkpoint + 复制 muse.db 到 backups/
            // 接入原 v1.107 孤儿组件 AutoBackupHelper,App 被杀后由 WorkManager 拉起
            resultOf {
                val request =
                    PeriodicWorkRequestBuilder<io.zer0.muse.schedule.AutoBackupWorker>(
                        1,
                        TimeUnit.DAYS,
                    ).build()
                WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                    io.zer0.muse.schedule.AutoBackupWorker.UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }.onError { msg, t -> Logger.w("MuseApp", "AutoBackupWorker 注册失败", t) }
            // v1.134 P1-2: 统计缓存刷新 Worker — 每日 1 次全量刷新 stats_cache 表
            // 接入原 v1.107 孤儿组件 StatsCacheManager,避免统计页每次打开都全表 GROUP BY
            resultOf {
                val request =
                    PeriodicWorkRequestBuilder<io.zer0.muse.schedule.StatsCacheWorker>(
                        1,
                        TimeUnit.DAYS,
                    ).build()
                WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                    io.zer0.muse.schedule.StatsCacheWorker.UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }.onError { msg, t -> Logger.w("MuseApp", "StatsCacheWorker 注册失败", t) }
            // R-SVC-05: 仅生成任务期间且 keepAwake 开启时持锁;低电量未充电时不主动保活
            appScope.launch {
                combine(
                    settings.keepAwakeFlow,
                    chatGenerationManager.activeGenerations,
                    groupChatScheduler.activeGroupGeneration,
                ) { keepAwake, chat, group ->
                    keepAwake && (chat.isNotEmpty() || group?.isResponding == true)
                }.collect { active -> updateWakeLock(active) }
            }
            startThemeScheduler()
            // v0.32: autoLaunch — 订阅开机自启开关,启用/禁用 BootReceiver 组件
            // (manifest 默认 enabled=false,这里根据用户设置切换)
            appScope.launch {
                settings.autoLaunchFlow.collect { autoLaunch -> updateBootReceiverEnabled(autoLaunch) }
            }
            // v0.33: 媒体配置 — 订阅 MediaConfig,把 TTS 语速/音高/语言 + 音频输出方式应用到实际服务
            appScope.launch {
                settings.mediaConfigFlow.collect { cfg ->
                    ttsManager.applyConfig(cfg)
                }
            }
            // TTS「跟随供应商配置」— 供应商列表变化时刷新,供云端合成解析 baseUrl / apiKey
            appScope.launch {
                settings.providersFlow.collect { providers ->
                    ttsManager.applyProviders(providers)
                }
            }
            // v1.133: 应用启动后异步检查 GitHub Release 更新(24h 间隔,fire-and-forget)
            // 复用 appScope(IO + SupervisorJob + GlobalCoroutineExceptionHandler),
            // 任何异常都不会影响应用启动
            appScope.launch {
                resultOf { updateNotifier.checkAndNotify(this@MuseApp, forceCheck = false) }
                    .onError { msg, t -> Logger.w("MuseApp", "UpdateNotifier 启动检查失败: ${t?.message ?: msg}", t) }
            }
            // P2-4: 启动时清理 30 天前的审计日志(fire-and-forget,失败不影响应用启动)
            appScope.launch {
                resultOf { auditLogger.cleanupOldLogs() }
                    .onError { msg, t -> Logger.w("MuseApp", "审计日志清理失败: ${t?.message ?: msg}", t) }
            }
            // 启动时重排提醒闹钟：设备重启 / 进程被杀后 AlarmManager 里的闹钟会丢失，
            // ReminderStore 里却仍有「未触发」条目。冷启动补一次重排，未来提醒重新排期、
            // 错过的提醒补发一次，避免用户以为还在、实际永远不响。fire-and-forget。
            appScope.launch {
                resultOf { io.zer0.muse.tools.reminder.ReminderStore(this@MuseApp).rescheduleAll() }
                    .onSuccess { s ->
                        Logger.i(
                            "MuseApp",
                            "启动重排提醒: 成功=${s.rescheduled}, 补发=${s.catchUpNotified}, 失败=${s.failed}",
                        )
                    }
                    .onError { msg, t -> Logger.w("MuseApp", "启动重排提醒失败: ${t?.message ?: msg}", t) }
            }
            // v1.x: 启动时清理超过 24 小时的工具输出文件(fire-and-forget,失败不影响应用启动)。
            // 超出上下文窗口的完整结果保存在 filesDir/tool_outputs/ 并由 read_file 分页读取。
            appScope.launch {
                resultOf { io.zer0.muse.tools.cleanupOldToolOutputs(this@MuseApp) }
                    .onError { msg, t -> Logger.w("MuseApp", "工具输出文件清理失败: ${t?.message ?: msg}", t) }
            }
            // v2.6.7 fix (AUDIT F23): 清理过期的 workflow 断点日志。
            // WorkflowJournal.cleanup 实现完整但全仓零调用 —— 每次带 runId 的
            // automation_workflow 都写一份 jsonl，长期使用无限增长。
            appScope.launch {
                resultOf {
                    org.koin.core.context.GlobalContext.get()
                        .get<io.zer0.muse.tools.WorkflowJournal>()
                        .cleanup()
                }.onError { msg, t ->
                    Logger.w("MuseApp", "工作流断点日志清理失败: ${t?.message ?: msg}", t)
                }
            }
            // v1.0.47: 预热 system prompt 静态快照 — 异步触发一次 buildStaticSnapshot(default 助手),
            // 让 DataStore(chatPreferences/userProfile 首次读取约 50-100ms) + buildToolManifestSection
            // (工具清单构建约 100-200ms) 的子缓存提前加载。用户首次进会话时 refreshContextInfo 调用
            // buildStaticSnapshot 会命中这些子缓存,把首次构建从 ~690ms 降到 ~200ms。
            // fire-and-forget:结果丢弃,仅利用副作用(子缓存填充);失败不影响启动。
            // v1.0.52: 延后 3 秒执行 — 避免与 ChatViewModel 初始化 + memoryBackfillMigration
            // 竞争 IO 线程池(日志显示预热 117s,疑似与 backfill LLM 调用竞争数据库/IO 资源)。
            // 延后让 ChatViewModel 的 refreshContextInfo 先跑完(用户更快看到界面),预热仅填充子缓存。
            appScope.launch {
                kotlinx.coroutines.delay(3000)
                resultOf {
                    val defaultAssistant = assistantRepository.getById("default")
                    systemPromptAssembler.buildStaticSnapshot(
                        assistant = defaultAssistant,
                        memoryEnabled = true,
                    )
                }.onError { msg, t ->
                    Logger.w("MuseApp", "system prompt 预热失败: ${t?.message ?: msg}", t)
                }.onSuccess {
                    Logger.d("MuseApp", "system prompt 预热完成 (${it.length} chars)")
                }
                // P1-1: AppLifecycleHook.onAppCreate(延迟执行,避免阻塞启动)
                resultOf { hookRegistry.executeNoResult(io.zer0.muse.hook.AppLifecycleHook::class) { it.onAppCreate() } }
                    .onError { msg, t -> Logger.w("MuseApp", "AppLifecycleHook.onAppCreate 失败: $msg", t) }
            }
        } // initializeRuntime

        if (incompleteRestore == null) {
            // 正常路径同样必须兜底。initializeRuntime() 里有工具注册器、MCP startAll、
            // AutomationInitializer 等同步调用,任一抛错都会让异常逃出 Application.onCreate
            // —— 用户看到的是"打开就闪退",而且不会进 SafeMode(标记只在 uncaughtException 写)。
            // 与下方恢复分支保持同一等级:任何错误都不阻塞启动,失败降级成 SafeMode。
            when (val state = io.zer0.muse.backup.RestoreStartupCoordinator.runNormalInit { initializeRuntime() }) {
                is io.zer0.muse.backup.RestoreStartupCoordinator.StartupState.NormalInitFailed -> {
                    _restoreStartupState.value = state
                    Logger.e("MuseApp", "启动初始化失败，标记 Safe Mode 并继续启动", state.cause)
                    resultOf { MuseCrashHandler.markSafeMode(applicationContext) }
                        .onError { msg, t -> Logger.w("MuseApp", "标记 Safe Mode 失败: ${t?.message ?: msg}", t) }
                }
                else -> _restoreStartupState.value = io.zer0.muse.backup.RestoreStartupCoordinator.StartupState.Ready
            }
            markRuntimeStartupReady()
        } else {
            Logger.w(
                "MuseApp",
                "检测到未完成的备份恢复: restoreId=${incompleteRestore.restoreId}, " +
                    "phase=${incompleteRestore.phase}, completedStores=${incompleteRestore.completedStores}",
            )
            appScope.launch {
                var claimed = false
                val acquired = kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                    while (!claimed) {
                        claimed = io.zer0.common.ProcessWriteGate.begin()
                        if (!claimed) kotlinx.coroutines.delay(100)
                    }
                    true
                } == true
                val state = io.zer0.muse.backup.RestoreStartupCoordinator.runRestore(
                    acquireGate = { acquired },
                    recoverAndInitialize = {
                        backupService.recoverIncompleteRestore(gateAlreadyHeld = true)
                        this@MuseApp.initializeRuntime()
                    },
                    lockWrites = { io.zer0.common.ProcessWriteGate.lockAfterFailedRecovery() },
                )
                _restoreStartupState.value = state
                when (state) {
                    is io.zer0.muse.backup.RestoreStartupCoordinator.StartupState.RestoreGateTimeout ->
                        Logger.e("MuseApp", "启动恢复等待写入闸门超时，下次启动重试")
                    is io.zer0.muse.backup.RestoreStartupCoordinator.StartupState.RestoreIsolated ->
                        Logger.e("MuseApp", "启动恢复失败，保留副本并隔离本进程；下次启动重试", state.cause)
                    else -> Unit
                }
                io.zer0.common.ProcessWriteGate.end()
                // 无论恢复成功与否，都必须让启动界面退场，由可重试的恢复提示承接。
                markRuntimeStartupReady()
            }
        }
    }

    private fun markRuntimeStartupReady() {
        _startupReady.value = true
        if (_restoreStartupState.value == io.zer0.muse.backup.RestoreStartupCoordinator.StartupState.Ready) {
            appScope.launch(Dispatchers.IO) {
                resultOf { workspaceManager.recoverFileReferences() }
                    .onError { _, error -> Logger.w("MuseApp", "无法恢复工作区产物引用", error) }
            }
        }
    }

    private fun startThemeScheduler() {
        appScope.launch(GlobalCoroutineExceptionHandler) {
            var firstReconcile = true
            combine(settings.baseThemeModeFlow, settings.themeScheduleFlow) { baseMode, schedule ->
                baseMode to schedule
            }.distinctUntilChanged().collect { (baseMode, schedule) ->
                val reason = if (firstReconcile) {
                    firstReconcile = false
                    io.zer0.muse.ui.theme.ThemeReconcileReason.APP_START
                } else {
                    io.zer0.muse.ui.theme.ThemeReconcileReason.SETTINGS_CHANGED
                }
                Logger.i("MuseApp", "应用主题策略: base=$baseMode, policy=${schedule.autoPolicy}")
                try {
                    themeScheduler.reconcile(reason)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Logger.w("MuseApp", "主题策略对账失败: ${error.message}", error)
                }
            }
        }
    }

    private fun startProactiveBacklogRecovery() {
        proactiveBacklogWorkScheduler.start()
        appScope.launch(GlobalCoroutineExceptionHandler) {
            if (io.zer0.common.ProcessWriteGate.restoring) return@launch
            try {
                val now = System.currentTimeMillis()
                proactiveBacklogRepository.releaseExpiredClaims(now)
                proactiveNotificationRecovery.recover(now)
                val cfg = settings.proactiveMessageConfigFlow.first()
                if (cfg.enabled) {
                    val activeAssistantId = cfg.agentId.takeIf { it.isNotBlank() }
                        ?: assistantRepository.getAll().firstOrNull()?.id.orEmpty()
                    if (activeAssistantId.isNotBlank()) {
                        proactiveBacklogRepository.reconcile(now, activeAssistantId, "")
                    }
                    proactiveBacklogWorkScheduler.enqueueIfNeeded()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Logger.w("MuseApp", "主动 backlog 启动恢复失败: ${error.message}", error)
            }
        }
    }

    /**
     * 配置 StrictMode(仅 debug 构建,由 [onCreate] 在 [BuildConfig.DEBUG] 为 true 时调用)。
     *
     * 检测主线程磁盘读写与网络访问违规,通过 penaltyLog 输出到 logcat,
     * 帮助开发期发现主线程 IO/网络等阻塞操作(潜在 ANR 根因)。
     * release 构建不启用([BuildConfig.DEBUG] == false),避免性能开销与日志泄露。
     *
     * 同时配置 VmPolicy penaltyLog,捕获资源泄漏等 VM 级违规。
     */
    private fun configureStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .penaltyLog()
                .build(),
        )
        Logger.d("MuseApp", "StrictMode 已启用(debug): detectDiskReads/detectDiskWrites/detectNetwork + penaltyLog")
    }

    /**
     * R-SVC-05: 仅生成任务活跃期间申请/释放 PARTIAL_WAKE_LOCK。
     *
     * 用于在长时间运行的生成任务中保持 CPU 唤醒,防止设备休眠打断。
     * 仅持 CPU 锁,不影响屏幕亮度;低电量且未充电时不主动保活。
     */
    private fun updateWakeLock(activeGeneration: Boolean) {
        if (activeGeneration && !isLowBattery()) {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock =
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Muse:KeepAwake").also {
                    it.setReferenceCounted(false)
                    // 长任务（视频生成/RAG索引）可能超过10分钟，设30分钟兜底
                    it.acquire(30 * 60 * 1000L)
                }
            Logger.i("MuseApp", "keepAwake: WAKE_LOCK acquired")
        } else {
            wakeLock?.let { if (it.isHeld) resultOf { it.release() } }
            wakeLock = null
            Logger.i("MuseApp", "keepAwake: WAKE_LOCK released")
        }
    }

    /** R-SVC-05: 低电量且未充电时不主动保活。 */
    private fun isLowBattery(): Boolean {
        val battery = getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager ?: return false
        val level = battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return level in 1..15 && !battery.isCharging
    }

    /**
     * v0.32: 根据 autoLaunch 开关启用/禁用 [BootReceiver] 组件。
     *
     * 用 [PackageManager.setComponentEnabledSetting] 切换:
     *  - ENABLED:系统能向 BootReceiver 投递 BOOT_COMPLETED
     *  - DISABLED:系统跳过该 receiver,开机不启动 muse
     *
     * manifest 默认 enabled=false,首次启动后由用户设置决定。
     */
    private fun updateBootReceiverEnabled(autoLaunch: Boolean) {
        val component = ComponentName(this, BootReceiver::class.java)
        val newState =
            if (autoLaunch) {
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
        // M1: 统一用 resultOf{} 替代 runCatching{}(项目 Result 约定)
        resultOf {
            packageManager.setComponentEnabledSetting(
                component,
                newState,
                android.content.pm.PackageManager.DONT_KILL_APP,
            )
        }.onError { msg, t ->
            Logger.w("MuseApp", "setComponentEnabledSetting failed: ${t?.message ?: msg}")
        }
        Logger.i("MuseApp", "autoLaunch: BootReceiver enabled=$autoLaunch")
    }

    /**
     * v0.43: 把 assets/devdocs/ 下的 markdown 开发文档 seed 到知识库。
     *
     * 设计目的: 让 LLM 通过 knowledge_search 工具能查到项目自身的开发文档(功能说明/
     * Skill 系统/记忆系统/助手配置/聊天特性/主动消息/Web 搜索实现等),从而在用户问
     * "你能做什么""长期记忆怎么生效"等问题时能据实回答,而不是凭记忆编造。
     *
     * 这些文档不向用户展示: KnowledgeScreen 会过滤 fileType="devdoc" 的条目。
     *
     * 幂等性: 用稳定 id `devdoc-<filenameWithoutExt>`,REPLACE 策略保证升级时内容更新但不重复。
     *
     * 失败容忍: 目录不存在或读取异常时静默跳过(记一条 Logger.w),不阻塞启动。
     */
    private suspend fun seedDevDocs() {
        builtInKnowledgeDocSeeder.ensureSeeded()
    }

    /** v2.4.x: 内部文档向量索引(增量;embedding 不可用时静默跳过,检索仍有 LIKE 兜底)。 */
    private suspend fun indexDevDocs() {
        builtInKnowledgeDocSeeder.ensureIndexed()
    }

    /**
     * v1.0.17: 快速记录 JSON → Room 一次性迁移。
     *
     * 通过 SharedPreferences 标志 `quick_notes_migrated` 保证仅执行一次:
     *  - 首次升级到 v1.0.17 的用户:标志为 false → 执行迁移 → 置 true
     *  - 已迁移过的用户:标志为 true → 跳过
     *  - 新装用户:JSON 文件不存在,[QuickNoteStore.migrateToRoom] 返回 0,仍置 true
     *
     * 幂等性:[QuickNoteDao.upsert] 用 OnConflictStrategy.REPLACE,即使标志丢失
     * 重复调用也不会产生重复记录。但为避免每次启动都遍历 JSON 文件,仍用标志保证只执行一次。
     *
     * 迁移完成后不删除 JSON 文件,作为本地备份保留(用户可手动清理)。
     */
    private suspend fun migrateQuickNotesIfNeeded() {
        val prefs = getSharedPreferences("muse_migration", Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_QUICK_NOTES_MIGRATED, false)) {
            return
        }
        val count = quickNoteStore.migrateToRoom(quickNoteDao)
        prefs.edit().putBoolean(KEY_QUICK_NOTES_MIGRATED, true).apply()
        Logger.i("MuseApp", "快速记录迁移完成: $count 条记录已导入 Room")
    }

    /**
     * Phase 11.1.6: 全局 Coil ImageLoader 工厂。
     *
     * 注册 [SvgDecoder] 和 [GifDecoder] 后,所有 [coil.compose.AsyncImage] 调用
     * 都能正确解码 SVG 矢量图与 GIF 动图(依赖已引入 coil-svg / coil-gif,
     * 但解码器必须通过 ImageLoader.components 注册才会生效)。
     *
     * - SVG: 用于 Markdown 内嵌矢量图 / 远程助手图标(若 future 支持)
     * - GIF: 用于动图表情 / 动态贴纸(minSdk 26 ≥ api19,GifDecoder 可用;
     *   api28+ 系统会自动走 ImageDecoderDecoder,性能更优)
     */
    /**
     * 内存压力回调：只释放“可重建”的图片缓存。
     *
     * 本应用有三套独立的图片内存缓存：Coil 全局缓存（堆的 25%）、data-URI 位图缓存
     * （[io.zer0.muse.perf.DataUriImageCache]，min(48MB, 堆/8)）、消息图片的 base64 字符串
     * 缓存（[io.zer0.muse.data.session.MessageImageStore]，单实例 64MB）。三者各自按比例定容，
     * 在 256MB 堆的设备上可占到大半；此前没有任何 trim 入口，系统已逼近上限时也不让出。
     *
     * 只响应 RUNNING_LOW / RUNNING_CRITICAL / COMPLETE，**不处理 UI_HIDDEN**：
     * 切后台就清空会让每次回来重新解码所有图片，观感退化成“图一直闪”。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val tight = level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        if (tight) releaseImageCaches("onTrimMemory($level)")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        releaseImageCaches("onLowMemory")
    }

    /** 清空图片内存缓存（位图与 data-URI 缓存），下一次组合会从磁盘/网络重建。 */
    private fun releaseImageCaches(reason: String) {
        val bitmapHits = runCatching {
            val size = io.zer0.muse.perf.DataUriImageCache.size()
            io.zer0.muse.perf.DataUriImageCache.clear()
            size
        }.getOrDefault(0)
        runCatching { coil.Coil.imageLoader(this).memoryCache?.clear() }
            .onFailure { Logger.w("MuseApp", "清空 Coil 内存缓存失败: ${it.message}") }
        Logger.i("MuseApp", "内存压力($reason)：已释放图片缓存，data-URI 条目 $bitmapHits 个")
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .components {
            add(SvgDecoder.Factory())
            // v1.112 (F3): GIF 动图解码器 — 根据API级别选择最优实现。
            // - API 28+ (Android 9+):用 ImageDecoderDecoder(基于 ImageDecoder API),
            //   性能更好,内存占用更低,且 Movie 在部分 OEM ROM(OPPO/MIUI 高版本)上渲染异常,
            //   导致 GIF 只显示第一帧变静态图。
            // - API < 28:用 GifDecoder(基于 Movie),兼容旧设备。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                add(ImageDecoderDecoder.Factory())
            } else {
                add(GifDecoder.Factory())
            }
        }
        // 内存预算由 [MemoryBudget] 统一分配。
        // 本应用有三套图片缓存：Coil（本处）、data-URI 位图（DataUriImageCache）、
        // 消息 base64 字符串（MessageImageStore）。此前三者各自按堆比例定容、互不知情，
        // 在 256MB 堆的机型上合计可占到 95MB 以上，留给 Compose、请求体、渲染缓冲的
        // 空间不够，表现为随机位置的 OOM。现在三套都从同一个总预算切分。
        .memoryCache {
            MemoryCache.Builder(this)
                .maxSizeBytes(io.zer0.muse.perf.MemoryBudget.coilBytes.toInt())
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(this.cacheDir.resolve("image_cache"))
                .maxSizeBytes(256L * 1024 * 1024) // 256 MB
                .build()
        }
        .crossfade(true)
        .build()

    companion object {

        /** 已下线的旧朋友圈排程键。仅用于升级时清理残留任务，不要再用于注册。 */
        private const val LEGACY_MOMENT_WORK_NAME = "muse_moment_worker"

        /** 已下线的旧主动消息排程键。仅用于升级时清理残留任务，不要再用于注册。 */
        private const val LEGACY_PROACTIVE_WORK_NAME = "proactive_message_check"

        /** v1.0.17: 快速记录迁移标志的 SharedPreferences key(文件 muse_migration)。 */
        private const val KEY_QUICK_NOTES_MIGRATED = "quick_notes_migrated"
    }
}
