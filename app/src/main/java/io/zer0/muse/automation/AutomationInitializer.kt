package io.zer0.muse.automation

import android.content.Context
import io.zer0.common.Logger
import io.zer0.muse.automation.core.AutomationManager
import io.zer0.muse.automation.localadb.LocalWirelessDebugging
import io.zer0.muse.automation.localadb.registerLocalAdbUiTool
import io.zer0.muse.automation.tools.AutomationTools
import io.zer0.muse.terminal.TermuxChannel
import io.zer0.muse.tools.ToolPermissionStatus
import io.zer0.muse.tools.ToolRegistry
import io.zer0.muse.tools.system.ShizukuAuthorizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * UI 自动化模块初始化入口。
 *
 * 主 App 在 [android.app.Application.onCreate] 中调用 [initialize] 完成:
 * 1. 创建 [AutomationManager] 单例
 * 2. 注册 [AutomationTools] 到 [ToolRegistry],让 AI 可以调用
 * 3. 异步刷新三层权限状态
 *
 * 使用方式:
 * ```
 * class MuseApp : Application() {
 *     override fun onCreate() {
 *         super.onCreate()
 *         AutomationInitializer.initialize(this, toolRegistry)
 *     }
 * }
 * ```
 */
object AutomationInitializer {
    private const val TAG = "AutomationInit"

    /**
     * P3-2: 模块级作用域（替代 GlobalScope）。
     *
     * SupervisorJob 保证单个子任务失败不影响其他；
     * 仍随进程存活，但可取消、可测试，不再使用无约束的 GlobalScope。
     */
    private val appScope = kotlinx.coroutines.CoroutineScope(
        // 必须带处理器：没有它，子任务里的异常会走线程默认处理器，
        // 在测试环境里会被下一个 runTest 判成"测试开始前就有未捕获异常"（那族 flake 的形态）。
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO +
            io.zer0.muse.util.GlobalCoroutineExceptionHandler,
    )

    @Volatile
    private var _manager: AutomationManager? = null

    internal var localWirelessDebugging: LocalWirelessDebugging? = null
        private set

    /** 全局 AutomationManager 单例。未初始化时抛异常。 */
    val manager: AutomationManager
        get() = _manager ?: error("AutomationInitializer not initialized. Call initialize() first.")

    /**
     * 安全访问器：未初始化时返回 null，而不是抛。
     * UI（权限向导 / Root 授权入口）用它，避免初始化未完成时打开页面直接崩；
     * 调用方须自行处理 null（禁用该动作并给可读提示），不能假设一定就绪。
     */
    val managerOrNull: AutomationManager?
        get() = _manager

    /** 是否已初始化。 */
    val isInitialized: Boolean get() = _manager != null

    /**
     * 初始化自动化模块。
     * @param context Application context
     * @param toolRegistry 全局工具注册器(AI 工具调用入口)
     */
    fun initialize(context: Context, toolRegistry: ToolRegistry) {
        if (_manager != null) return
        synchronized(this) {
            if (_manager != null) return
            val appContext = context.applicationContext
            // 与主 Shell 路由共用同一 ShizukuAuthorizer，避免“状态检查”和“实际执行”各走一套。
            val authorizer =
                runCatching {
                    org.koin.java.KoinJavaComponent.get<ShizukuAuthorizer>(ShizukuAuthorizer::class.java)
                }.getOrElse { ShizukuAuthorizer(appContext) }
            // 权限体系重设计: 统一协调层（单一事实源 + 事件驱动）。Koin 缺失时退回管理器自探测。
            val coordinator =
                runCatching {
                    org.koin.java.KoinJavaComponent.get<io.zer0.muse.permission.PermissionCoordinator>(
                        io.zer0.muse.permission.PermissionCoordinator::class.java,
                    )
                }.getOrNull()
            val mgr =
                AutomationManager(
                    context = appContext,
                    shizukuAuthorizer = authorizer,
                    coordinator = coordinator,
                )
            _manager = mgr
            // 接线 Shizuku binder + 无障碍连接事件 → 同源刷新（协调层与管理工作器缓存一起更新）。
            coordinator?.start { mgr.refreshPermissions() }

            // v2.x: 工具权限分层 — 注入运行环境授权状态提供器(find_tools 状态展示 + 执行前预检)
            toolRegistry.permissionStatusProvider = {
                // v2.7: 用实时快照（每次预检重新探测无障碍）—— 无障碍服务异步连接，
                // 缓存快照会停在启动时的 false，导致工具误判“未授权”。
                val state = mgr.liveSnapshot()
                ToolPermissionStatus(
                    accessibility = state.accessibilityEnabled,
                    shellTier = state.shellEnabled || state.rootEnabled,
                    termux = TermuxChannel.get(appContext).availability() is TermuxChannel.Availability.Ready,
                )
            }

            // 注册 UI 自动化工具集
            val workflowJournal = runCatching {
                org.koin.java.KoinJavaComponent.get<io.zer0.muse.tools.WorkflowJournal>(
                    io.zer0.muse.tools.WorkflowJournal::class.java,
                )
            }.getOrNull()
            val virtualDisplayManager = runCatching {
                io.zer0.muse.automation.vdisplay.VirtualDisplayServerManager(appContext, mgr)
            }.onFailure { Logger.w(TAG, "VirtualDisplay manager init failed: ${it.message}") }
                .getOrNull()
            val virtualDisplayClient = virtualDisplayManager?.let { manager ->
                io.zer0.muse.automation.vdisplay.VirtualDisplayClient(appContext, manager)
            }
            // 把"截图 / 注入点击 / 销毁"三个动作暴露给界面（预览与触摸接管用）。
            // 只暴露动作、不暴露整条构造链：界面不需要知道虚拟屏服务是怎么起来的。
            if (virtualDisplayClient != null && virtualDisplayManager != null) {
                suspend fun execValidatedInput(displayId: Int, action: String, args: Map<String, String>): Boolean {
                    val command = io.zer0.muse.automation.vdisplay.VirtualDisplayInputCommand.build(
                        displayId,
                        action,
                        args,
                    ) ?: return false
                    // 注入命令同样过白名单校验：界面触发的输入不因为"是用户点的"就少一道闸。
                    val check = io.zer0.muse.automation.core.DeviceCommandPolicy.validate(command.shellCommand)
                    return if (check is io.zer0.muse.automation.core.DeviceCommandPolicy.Check.Invalid) {
                        false
                    } else {
                        virtualDisplayManager.exec(command.shellCommand).exitCode == 0
                    }
                }
                io.zer0.muse.automation.AutomationRuntime.install(
                    screenshot = { displayId -> virtualDisplayClient.screenshot(displayId) },
                    tap = { displayId, x, y ->
                        execValidatedInput(displayId, "tap", mapOf("x" to x.toString(), "y" to y.toString()))
                    },
                    destroy = { displayId -> virtualDisplayClient.destroy(displayId) },
                    // "交回主屏"：launchApp 本来就作用在默认显示屏上
                    launchOnMain = { packageName -> mgr.launchApp(packageName) },
                    swipe = { displayId, x1, y1, x2, y2 ->
                        execValidatedInput(
                            displayId,
                            "swipe",
                            mapOf(
                                "x1" to x1.toString(),
                                "y1" to y1.toString(),
                                "x2" to x2.toString(),
                                "y2" to y2.toString(),
                            ),
                        )
                    },
                    keyEvent = { displayId, key ->
                        execValidatedInput(displayId, "key", mapOf("key" to key))
                    },
                    inputText = { displayId, text ->
                        if (io.zer0.muse.automation.vdisplay.VirtualDisplayInputCommand.textRejectionReason(text) != null) {
                            false
                        } else {
                            execValidatedInput(displayId, "text", mapOf("text" to text))
                        }
                    },
                )
            }
            val nodeScriptExecutor: suspend (String, Long, String?) -> io.zer0.muse.tools.script.SkillEngineResult = { code, timeoutMs, sessionId ->
                io.zer0.muse.tools.NodeScriptTool.evaluate(appContext, code, timeoutMs, sessionId)
            }
            // 自动化总闸：从设置里读，工具执行前判断（设置缺失时按开处理）。
            val settingsRepository = runCatching {
                org.koin.java.KoinJavaComponent.get<io.zer0.muse.data.SettingsRepository>(
                    io.zer0.muse.data.SettingsRepository::class.java,
                )
            }.getOrNull()
            val tools = AutomationTools(
                mgr,
                workflowJournal,
                virtualDisplayClient,
                virtualDisplayManager,
                nodeScriptExecutor,
                automationEnabled = {
                    settingsRepository?.automationEnabled() ?: true
                },
                recognizeScreenText = org.koin.core.context.GlobalContext.getOrNull()
                    ?.getOrNull<io.zer0.muse.doc.OcrManager>()
                    ?.let { ocr -> ocr::recognizePng },
                workflowRecovery = org.koin.core.context.GlobalContext.getOrNull()
                    ?.getOrNull<io.zer0.muse.automation.tools.DeviceWorkflowRecovery>()
                    ?: workflowJournal?.let { io.zer0.muse.automation.tools.DeviceWorkflowRecovery(it) },
            )
            tools.register(toolRegistry)
            if (LocalWirelessDebugging.supported) {
                val localDebugging = LocalWirelessDebugging(appContext, appScope)
                localWirelessDebugging = localDebugging
                registerLocalAdbUiTool(toolRegistry, localDebugging) {
                    settingsRepository?.automationEnabled() == true
                }
            }

            // 注册 Root 级别工具(分层执行:Shizuku 优先、Root 兜底,注册本身无副作用)
            try {
                io.zer0.muse.tools.RootToolsRegistrar(toolRegistry, mgr, appContext)
            } catch (e: Exception) {
                Logger.w(TAG, "RootToolsRegistrar failed: ${e.message}")
            }

            // v2.2.1: GUI Agent 环工具(视觉驱动多步操作;VisionBridge 由 Koin 提供,缺失则跳过注册)
            try {
                val visionBridge =
                    org.koin.java.KoinJavaComponent.get<io.zer0.muse.vision.VisionBridge>(
                        io.zer0.muse.vision.VisionBridge::class.java,
                    )
                io.zer0.muse.automation.agent.UiAgentTool(
                    io.zer0.muse.automation.agent.UiAgentRunner(mgr, visionBridge, virtualDisplayClient, virtualDisplayManager),
                ).register(toolRegistry)
            } catch (e: Exception) {
                Logger.w(TAG, "UiAgent tool registration failed: ${e.message}")
            }

            // v2.2.1: 虚拟屏工具(后台隐藏屏;Shizuku 或 Root 通道,注册本身无副作用)
            if (virtualDisplayManager != null && virtualDisplayClient != null) {
                try {
                    io.zer0.muse.automation.vdisplay.VirtualDisplayTool(
                        appContext,
                        virtualDisplayClient,
                        virtualDisplayManager,
                        mgr,
                    ).register(toolRegistry)
                } catch (e: Exception) {
                    Logger.w(TAG, "VirtualDisplay tool registration failed: ${e.message}")
                }
            }

            // v2.x Agent 化: 应用控制工具集(app_list/launch/settings/force_stop/clear_data/uninstall)。
            // "列出/启动/打开设置页"只需应用自身权限(无自动化授权也能用),破坏性动作统一走
            // execTiered(Shizuku 优先、Root 兜底);缺通道时如实回报需要哪一项能力。
            try {
                io.zer0.muse.automation.appcontrol.AppControlTools(
                    context = appContext,
                    controller = io.zer0.muse.automation.appcontrol.AndroidAppController(appContext, mgr),
                ).register(toolRegistry)
            } catch (e: Exception) {
                Logger.w(TAG, "AppControl tools registration failed: ${e.message}")
            }

            // 异步刷新权限状态(不阻塞 App 启动)
            // P3-2（审计报告）: 改用应用级作用域，不再用 GlobalScope。
            // GlobalScope 不受生命周期约束，无法取消、难以测试，且容易在进程退出时
            // 夹着未完成的任务。SupervisorJob 保证单个失败不连带其他子任务。
            appScope.launch {
                runCatching {
                    tools.initialize()
                }.onFailure { Logger.w(TAG, "permission refresh failed: ${it.message}") }
            }

            // v2.7: 无障碍服务连接/断开时主动刷新权限快照。
            // 无障碍是异步连接的：用户开启开关后服务才 onServiceConnected；
            // 若不刷新，启动时探测的缓存会一直停在 false，
            // 导致工具预检误判“未授权”（向导读系统设置却能正确显示已开启）。
            // 权限体系重设计: 有协调层时由 coordinator.start 统一接线（含 Shizuku binder 事件），
            // 这里仅在退回管理器自探测时兜底注册，避免重复刷新。
            if (coordinator == null) {
                io.zer0.muse.accessibility.MuseAccessibilityService.addConnectionListener { connected ->
                    appScope.launch {
                        runCatching { mgr.refreshPermissions() }
                            .onFailure { Logger.w(TAG, "a11y 连接($connected)后刷新权限失败: ${it.message}") }
                    }
                }
            }

            Logger.i(TAG, "UI automation module initialized (3-tier: a11y/shell/root)")
        }
    }
}
