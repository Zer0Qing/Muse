@file:Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")

package io.zer0.muse

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import io.zer0.common.Logger
import io.zer0.muse.crash.MuseCrashHandler
import io.zer0.muse.data.AppearanceSettingsStore
import io.zer0.muse.data.ChatPreferences
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.assistant.AssistantCardImportBridge
import io.zer0.muse.data.session.MigrationProgressBus
import io.zer0.muse.intent.ShareIntentHandler
import io.zer0.muse.ui.agentbot.RoutineWorkflowNotificationDialog
import io.zer0.muse.ui.assist.AssistScreenPreview
import io.zer0.muse.ui.assist.AssistTaskInsertResult
import io.zer0.muse.ui.chat.ChatViewModel
import io.zer0.muse.ui.common.animation.MuseFluidSharedHost
import io.zer0.muse.ui.common.feedback.MuseToastHost
import io.zer0.muse.ui.common.media.DesktopShortcuts
import io.zer0.muse.ui.common.media.rememberDesktopShortcutsEnabled
import io.zer0.muse.ui.navigation.AssistantsRoute
import io.zer0.muse.ui.navigation.ChatDetailRoute
import io.zer0.muse.ui.navigation.HomeRoute
import io.zer0.muse.ui.navigation.KnowledgeBaseManageRoute
import io.zer0.muse.ui.navigation.KnowledgeRoute
import io.zer0.muse.ui.navigation.MuseTransitions
import io.zer0.muse.ui.navigation.NativeChatNavigationHost
import io.zer0.muse.ui.navigation.QuickNoteRoute
import io.zer0.muse.ui.navigation.QuickNotesRoute
import io.zer0.muse.ui.navigation.ScheduledTaskRoute
import io.zer0.muse.ui.navigation.ScheduledTasksRoute
import io.zer0.muse.ui.navigation.SettingsAboutRoute
import io.zer0.muse.ui.navigation.SettingsAgentRoute
import io.zer0.muse.ui.navigation.SettingsAutomationRoute
import io.zer0.muse.ui.navigation.SettingsCloudBackupRoute
import io.zer0.muse.ui.navigation.SettingsDataRoute
import io.zer0.muse.ui.navigation.SettingsWebAccessRoute
import io.zer0.muse.ui.navigation.SettingsMemoryRoute
import io.zer0.muse.ui.navigation.SettingsModelRoute
import io.zer0.muse.ui.navigation.SettingsRoute
import io.zer0.muse.ui.navigation.TranslateRoute
import io.zer0.muse.ui.navigation.assistantNavGraph
import io.zer0.muse.ui.navigation.chatNavGraph
import io.zer0.muse.ui.navigation.settingsNavGraph
import io.zer0.muse.ui.navigation.toolsNavGraph
import io.zer0.muse.ui.onboarding.OnboardingScreen
import io.zer0.muse.ui.settings.CloudBackupPage
import io.zer0.muse.ui.settings.SettingsDataPage
import io.zer0.muse.ui.quicknotes.QuickCaptureEdgeOverlay
import io.zer0.muse.ui.quicknotes.QuickCaptureOverlayService
import io.zer0.muse.ui.quicknotes.QuickNotesViewModel
import io.zer0.muse.ui.screen.MuseRoutes
import io.zer0.muse.ui.screen.toSkillImportMessage
import io.zer0.muse.ui.settings.SafeModeScreen
import io.zer0.muse.ui.startup.MigrationProgressOverlay
import io.zer0.muse.ui.theme.MuseMotion
import io.zer0.muse.ui.theme.MuseTheme
import io.zer0.muse.ui.theme.loadCustomFontFamily
import io.zer0.muse.util.launchSafely
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject
import org.koin.core.context.GlobalContext

/**
 * 应用唯一 Activity。
 *
 * 职责:
 *  - 安装 SplashScreen(warm-paper 背景 + muse logo)
 *  - 申请运行时权限(POST_NOTIFICATIONS / 录音 / 存储)
 *  - 注册 NavHost,装配所有页面路由(见 [io.zer0.muse.ui.MuseRoutes])
 *  - 处理分享/Deep Link Intent(把外部文本/图片投递到 ChatViewModel)
 *  - 监听主题/字号变更,应用到 MuseTheme
 *
 * 页面过渡动画:首页 Tab 之间用 fade,详情页用右滑入/左滑出(滑动式 push 过渡)。
 */

/** M5b：运行环境升级提示只弹一次的 SharedPreferences key。 */
private const val RUNTIME_NOTICE_KEY = "runtime_upgrade_notice_shown"

class MainActivity : ComponentActivity() {

    private val themeScheduler: io.zer0.muse.ui.theme.ThemeScheduler by inject()

    /** Phase 8.10: 分享/Deep Link 处理器(SAF 解析需 Context)。 */
    private val shareIntentHandler: ShareIntentHandler by lazy {
        ShareIntentHandler(applicationContext)
    }

    /** Phase 8.10: 当前待消费的 Intent 处理结果(由 NavGraph 观察)。 */
    private var pendingShareResult by mutableStateOf<ShareIntentHandler.ShareResult>(
        ShareIntentHandler.ShareResult.None,
    )

    /** 通知权限申请 launcher(Android 13+ 必需 POST_NOTIFICATIONS 运行时权限)。 */
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Logger.i("MainActivity", "POST_NOTIFICATIONS granted=$granted")
        }

    /**
     * v1.102: 在 attachBaseContext 中用存储的 language 偏好包装 Context。
     *
     * Compose 的 [androidx.compose.ui.res.stringResource] 读的是 Activity 的 Resources,
     * 其 Configuration 由 baseContext 决定。[androidx.appcompat.app.AppCompatDelegate.setApplicationLocales]
     * 在 ComponentActivity(非 AppCompatActivity)上 Android 12 及以下的 backport 不生效,
     * 因此这里手动用 [android.content.Context.createConfigurationContext] 覆盖 Configuration。
     *
     * [recreate] 会创建新的 Activity 实例并重新调用 attachBaseContext,
     * 自动读取最新的 language 偏好,无需在 Compose 里处理(避免之前的死循环)。
     *
     * runBlocking 读 DataStore:仅启动/recreate 时各一次,DataStore 有内存缓存,< 2ms。
     */
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(wrapWithLanguage(newBase))
    }

    private fun wrapWithLanguage(base: android.content.Context): android.content.Context {
        // Koin 在 Application.onCreate 启动,attachBaseContext 在其后执行,此时已可用。
        val settings = GlobalContext.getOrNull()?.get<SettingsRepository>() ?: return base
        // v1.131: 改用 SharedPreferences 同步缓存,消除主线程 runBlocking 读 DataStore 的 ANR 风险。
        // 历史 DataStore 值会在 SettingsRepository.init 中异步迁移到 SP,首次冷启动可能短暂返回默认值,
        // 但下次启动即正确,可接受(用户感知不到语言切换的差异)。
        val lang = settings.getLanguageSync()
        // I4: 语言解析收敛到 AppLocales,system/未知返回 null(跟随系统)。
        val locale = io.zer0.muse.util.AppLocales.parse(lang) ?: return base
        // v1.133: 复制当前 Configuration 并覆盖 locale,避免修改全局 Configuration。
        // 同时显式设置 layoutDirection,避免某些 RTL/LTR 边界场景。
        val config = android.content.res.Configuration(base.resources.configuration)
        config.setLocale(locale)
        // v1.133: setLayoutDirection 兜底,部分 ROM 上 setLocale 不联动 layoutDirection
        config.setLayoutDirection(locale)
        // v1.133: 用 createConfigurationContext 创建新 Context。
        // 额外调用 resources.updateConfiguration 兜底,部分国产 ROM(MIUI/EMUI)对
        // createConfigurationContext 的 locale 应用不稳定,需要 updateConfiguration 强制刷新。
        val newContext = base.createConfigurationContext(config)
        try {
            val wrappedResources = newContext.resources
            wrappedResources.updateConfiguration(config, wrappedResources.displayMetrics)
        } catch (e: Exception) {
            // updateConfiguration 在部分新版本被标记 deprecated 但仍可用,容错忽略
        }
        return newContext
    }

    // v2.6.2 fix（用户反馈）: 系统深浅色即时跟随。
    // 注意：不能读 LocalConfiguration.current.uiMode —— RuntimeLocaleProvider 会用
    // `LocalConfiguration provides config` 盖掉它（那份 config 是语言快照，
    // 只在 lang 变化时重建，系统切深浅色不会更新）。
    // 这里直接监听系统 uiMode 变化，与 Compose 配置层解耦。
    //
    // v2.6.2 hotfix（用户反馈「打开就崩」）: 必须 by lazy —— 普通属性初始化器会在
    // Activity 构造期执行，那时 attachBaseContext 可能尚未完成，
    // applicationContext 可能不可用，导致 onCreate 之前就崩。
    private val systemDarkState by lazy {
        androidx.compose.runtime.mutableStateOf(isSystemNightMode(this))
    }

    // v2.6.2 fix: uiMode 变化（系统深浅色/夜间模式）时刷新状态。
    // Manifest 的 configChanges 含 uiMode，Activity 不重建，必须手动通知 Compose。
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        systemDarkState.value =
            (newConfig.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        if (GlobalContext.getOrNull() != null) {
            lifecycleScope.launch {
                try {
                    themeScheduler.reconcile(io.zer0.muse.ui.theme.ThemeReconcileReason.TIME_CHANGED)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Logger.w("MainActivity", "主题系统模式刷新失败: ${error.message}", error)
                }
            }
        }
    }

    // Activity 启动初始化(系统栏/安全模式/通知权限/字体/主题等)为屏幕级固有聚合结构,
    // 行数恰超 detekt LongMethod 阈值 1,拆分反损可读性
    @Suppress("LongMethod")
    override fun onCreate(savedInstanceState: Bundle?) {
        // v1.7: 必须在 super.onCreate 之前安装系统 SplashScreen
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // 全局关闭系统自动填充：聊天输入岛会被 autofill 误判为可填充字段，
        // 于是系统在输入区上方画一排填充建议，并弹出气泡遮挡消息正文。
        // 本应用没有任何账号/密码/地址表单语义，关闭后无功能损失。
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            window.decorView.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }

        // v1.7: 控制 SplashScreen 显示时长,应用初始化完成后保持 1.2s 再退出
        var splashReady by mutableStateOf(false)
        // S3:迁移在跑时让开屏继续停留 —— 数据库是在首次访问时同步迁移的,
        // 那一刻用户看到的正是「没有解释的启动等待」。真正的步骤/进度由
        // MigrationProgressOverlay 负责,这里只是不让开屏先跳走遮住它。
        splashScreen.setKeepOnScreenCondition { !splashReady || MigrationProgressBus.progress.value.visible }

        // 通知权限不在启动第一帧就要:那只会换来条件反射的拒绝。
        // 改为"真的投递通知时被系统拦下"之后再提 —— 那时用户已经知道少了什么。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            lifecycleScope.launch {
                io.zer0.muse.notification.NotificationPermissionBus.needed.collect { needed ->
                    // 取走信号:同一次被拦只提一次,用户拒绝后不反复骚扰。
                    if (!io.zer0.muse.notification.NotificationPermissionBus.consume()) return@collect
                    if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermissionLauncher.launchSafely(
                            android.Manifest.permission.POST_NOTIFICATIONS,
                            this@MainActivity,
                        )
                    }
                }
            }
        }
        // 插件跳转（app.navigate）：在 Activity 作用域订阅，复用同一条深链处理链。
        // 放在这里而不是某个 composable 里，是因为 pendingShareResult / shareIntentHandler
        // 都是 Activity 自己的字段；在 composable 里拿到的可能是参数副本，赋值不会生效。
        lifecycleScope.launch {
            io.zer0.muse.data.plugin.AppNavigationBus.requests.collect { uri ->
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri))
                    .setPackage(packageName)
                pendingShareResult = shareIntentHandler.handle(intent)
            }
        }

        // Phase 8.10: 处理 Safe Mode(上次崩溃)→ 跳过完整启动,仅显示崩溃提示
        if (MuseCrashHandler.checkSafeMode(applicationContext)) {
            Logger.w("MainActivity", "Safe mode active — last crash detected")
            splashReady = true
            setContent {
                MuseTheme(darkTheme = isSystemInDarkTheme()) {
                    SafeModeScreen()
                }
            }
            return
        }
        // Phase 8.10: 处理启动 Intent(分享/Deep Link/桌面小部件)
        // Phase 12: 桌面小部件快捷启动优先于分享/Deep Link 解析
        // M4: shareIntentHandler.handle() 已改为 suspend,在协程中异步处理,避免阻塞主线程
        // Launcher 快捷方式优先级最高:与 widget/share 不冲突(基于 action,而非 extra/data)
        val shortcutResult = shortcutActionResult(intent)
        val widgetResult = widgetActionResult(intent)
        when {
            shortcutResult != null -> pendingShareResult = shortcutResult
            widgetResult != null -> pendingShareResult = widgetResult
            else -> lifecycleScope.launch {
                pendingShareResult = shareIntentHandler.handle(intent)
            }
        }
        // v1.91-hotfix: 防御性检查 — Koin 可能因进程未重启(例如 SafeModeScreen 清除 flag
        // 后仅 finishAffinity 未杀进程,或 startKoin 本身失败)而未初始化。
        // 此时 by inject() 会触发 SynchronizedLazyImpl.getValue → GlobalContext.get()
        // → 崩溃 "KoinApplication has not been started"。
        // 检测到 Koin 未启动时走 Safe Mode 路径,避免崩溃并引导用户恢复。
        if (GlobalContext.getOrNull() == null) {
            Logger.e("MainActivity", "Koin not started — showing SafeModeScreen (process not restarted or startKoin failed)")
            splashReady = true
            setContent {
                MuseTheme(darkTheme = isSystemInDarkTheme()) {
                    SafeModeScreen()
                }
            }
            return
        }
        val settings: SettingsRepository by inject()
        // v1.102: locale 应用由 attachBaseContext + wrapWithLanguage 处理(覆盖所有 Android 版本),
        // 不再在 onCreate 里调用 applyLanguage(setApplicationLocales 在 ComponentActivity 上
        // Android 12 及以下 backport 不生效)。

        setContent {
            val startupReady by (application as MuseApp).startupReady.collectAsStateWithLifecycle()
            if (!startupReady) {
                MuseTheme(darkTheme = isSystemInDarkTheme()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }
            } else {
                val restoreState by (application as MuseApp).restoreStartupState.collectAsStateWithLifecycle()
                if (restoreState is io.zer0.muse.backup.RestoreStartupCoordinator.StartupState.RestoreIsolated ||
                    restoreState is io.zer0.muse.backup.RestoreStartupCoordinator.StartupState.RestoreGateTimeout
                ) {
                    AlertDialog(
                        onDismissRequest = {},
                        title = { Text(stringResource(R.string.restore_isolation_title)) },
                        text = { Text(stringResource(R.string.restore_isolation_message)) },
                        confirmButton = {
                            TextButton(onClick = {}) { Text(stringResource(R.string.restore_isolation_restart_hint)) }
                        },
                    )
                }
                // I4: 语言热切换 — 收集语言流,经 RuntimeLocaleProvider 覆盖 Compose 资源,
                // 切换语言仅重组 UI,不重建 Activity(冷启动初始语言仍由 attachBaseContext 保证)。
                val language by settings.languageFlow.collectAsStateWithLifecycle(initialValue = "system")
                RuntimeLocaleProvider(lang = language) {
                    // v2.6.2 fix（用户反馈）: 系统深浅色 —— 不读 LocalConfiguration
                    // （会被 RuntimeLocaleProvider 的语言快照覆盖），改用 Activity 层
                    // 监听 onConfigurationChanged 的 systemDarkState。
                    val systemDark = systemDarkState.value
                    val themeMode by settings.themeModeFlow.collectAsStateWithLifecycle(initialValue = "system")
                    val themeDecision by themeScheduler.decisionFlow.collectAsStateWithLifecycle(initialValue = null)
                    val darkTheme = themeDecision?.isDark ?: when (themeMode) {
                        "light" -> false
                        "dark" -> true
                        else -> systemDark
                    }
                    // 修复:initialValue 改为 "mono" 与 SettingsRepository.themeIdFlow 默认值一致,
                    // 避免冷启动时首帧渲染 warm_paper 主题、随后切换到 mono 造成主题闪烁。
                    val themeId by settings.themeIdFlow.collectAsStateWithLifecycle(initialValue = AppearanceSettingsStore.DEFAULT_THEME_ID)
                    // v1.0.92: 深色模式独立主题已下线 — 固定空串(跟随亮色主题的暗色版),不再读存量值
                    // v1.65: 动态取色开关(Android 12+,代码早已就绪,此前未传参导致永远不可用)
                    val dynamicColor by settings.dynamicColorFlow.collectAsStateWithLifecycle(initialValue = false)
                    val fontSizeScale by settings.fontSizeScaleFlow.collectAsStateWithLifecycle(initialValue = "medium")
                    // v1.97 gap7: 用户自定义主题列表 — 基于种子色生成 ColorScheme,
                    // 在 MuseTheme 中作为动态色与预设主题之间的回退层
                    val customThemes by settings.customThemesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
                    // H5: 高对比主题开关(增强前景/背景对比,面向弱视用户)
                    val highContrast by settings.highContrastFlow.collectAsStateWithLifecycle(initialValue = false)
                    // E2: 自定义正文字体 — 路径→FontFamily 加载在 remember 中缓存(同步磁盘 IO 避免重复)
                    val customFontPath by settings.customFontPathFlow.collectAsStateWithLifecycle(initialValue = null)
                    val bodyFontFamily by remember(customFontPath) { mutableStateOf(loadCustomFontFamily(customFontPath)) }
                    // I4: 语言热切换后 Compose 资源已由 RuntimeLocaleProvider 覆盖,
                    // 不再需要 recreate;冷启动初始语言仍由 attachBaseContext 保证。
                    // v2.5.0: 液态玻璃配置全局快照 —— 全应用悬浮表面(顶栏岛/输入岛/按钮/气泡)消费。
                    val glassModeRaw by settings.liquidGlassModeFlow.collectAsStateWithLifecycle(initialValue = "off")
                    val glassStrength by settings.liquidGlassStrengthFlow.collectAsStateWithLifecycle(initialValue = 55)
                    val glassConfig = io.zer0.muse.ui.theme.LiquidGlassConfig(
                        style = io.zer0.muse.ui.theme.LiquidGlassConfig.styleFrom(glassModeRaw),
                        strength = glassStrength / 100f,
                        mode = io.zer0.muse.ui.theme.LiquidGlassConfig.modeFrom(glassModeRaw),
                    )
                    // v2.6: 玻璃背景源下放到各页面内部(见 ChatScreen 只包背景图/渐变),
                    // 全局只下发配置。若全局层包住整个 NavGraph,会与内部玻璃组件形成
                    // 渲染递归 → RenderThread 栈溢出(SIGSEGV)。
                    androidx.compose.runtime.CompositionLocalProvider(
                        io.zer0.muse.ui.theme.LocalLiquidGlass provides glassConfig,
                        io.zer0.muse.ui.theme.LocalLayerBackdrop provides null,
                        io.zer0.muse.ui.theme.LocalWaterGlassState provides null,
                    ) {
                        MuseTheme(
                            darkTheme = darkTheme,
                            themeId = themeId,
                            darkThemeId = "",
                            fontSizeScale = fontSizeScale,
                            dynamicColor = dynamicColor,
                            customThemes = customThemes,
                            bodyFontFamily = bodyFontFamily,
                            highContrast = highContrast,
                        ) {
                            // v1.56: Compose 渲染异常由 MuseCrashHandler(Thread.UncaughtExceptionHandler)兜底,
                            // logComposeException 方法已就绪,待未来 Compose 版本提供 RuntimeExceptionHandler API 后接入。
                            Box(modifier = Modifier.fillMaxSize()) {
                                // v2.6: 玻璃背景层已下放到各页面内部(如 ChatScreen 只包背景图/渐变),
                                // 全局层不再注册 backdrop。
                                // 原因:若全局层包住整个 NavGraph,会与内部玻璃组件形成渲染递归 → 栈溢出。
                                MuseNavGraph(
                                    pendingShareResult = pendingShareResult,
                                    onPendingIntentConsumed = {
                                        pendingShareResult = ShareIntentHandler.ShareResult.None
                                    },
                                    onSplashReady = { splashReady = true },
                                )
                                MuseToastHost()
                                // S3:迁移进度层。平时不生成任何节点,只有总线报告 RUNNING/FAILED 才覆盖全屏。
                                MigrationProgressOverlay()
                            }
                        }
                    } // CompositionLocalProvider(液态玻璃开关)
                } // RuntimeLocaleProvider
            }
        }
    }

    /** Phase 8.10: 处理 onNewIntent(应用已在后台,新分享/Deep Link 到达)。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // P2-10（审计报告）: 旧实现未调 setIntent()，导致 getIntent() 永远返回启动时的旧 intent。
        // 深链进入页面后「点添加 Provider 无响应」就是这个原因 —— 后续读 intent 拿到的是旧数据。
        setIntent(intent)
        // M5: shareIntentHandler.handle() 已改为 suspend,在协程中异步处理,避免阻塞主线程
        // Launcher 快捷方式优先级最高:与 widget/share 不冲突
        val shortcutResult = shortcutActionResult(intent)
        val widgetResult = widgetActionResult(intent)
        when {
            shortcutResult != null -> pendingShareResult = shortcutResult
            widgetResult != null -> pendingShareResult = widgetResult
            else -> lifecycleScope.launch {
                pendingShareResult = shareIntentHandler.handle(intent)
            }
        }
    }

    /**
     * Launcher 长按快捷方式:根据 Intent.action 判断是否来自 shortcuts.xml。
     *
     * shortcuts.xml 中的静态快捷方式点击后,系统会用 intent 中声明的 action 启动 MainActivity。
     * 这里把 action 映射到 [ShareIntentHandler.ShareResult],复用既有 pendingShareResult 流水线,
     * 由 MuseNavGraph 中的 LaunchedEffect 消费并导航到对应页面。
     */
    private fun shortcutActionResult(intent: Intent?): ShareIntentHandler.ShareResult? {
        val action = intent?.action ?: return null
        return when (action) {
            ShareIntentHandler.ACTION_NEW_CHAT -> ShareIntentHandler.ShareResult.NewSession()
            ShareIntentHandler.ACTION_TRANSLATE -> ShareIntentHandler.ShareResult.OpenTranslate
            ShareIntentHandler.ACTION_VOICE_INPUT -> ShareIntentHandler.ShareResult.StartVoiceInput
            ShareIntentHandler.ACTION_SETTINGS -> ShareIntentHandler.ShareResult.OpenSettings
            // v1.0.18: 快速记录快捷方式
            ShareIntentHandler.ACTION_QUICK_NOTES -> ShareIntentHandler.ShareResult.OpenQuickNotes
            else -> null
        }
    }

    /** Phase 12: 桌面小部件快捷启动 — 检查 widget_action extra。 */
    private fun widgetActionResult(intent: Intent?): ShareIntentHandler.ShareResult? = ShareIntentHandler.parseWidgetAction(intent)
}

/**
 * v0.22 重写: 主导航 — 顶部 Tab 架构。
 *
 * 架构变更:
 *  - 移除 Drawer(侧边栏全是 bug)
 *  - 首页改为 [HomeScreen](startDestination = HOME)
 *  - HomeScreen 顶部胶囊 Tab: 会话 / Agent
 *  - 左上角头像 → 设置中心
 *  - 设置/助手/记忆等通过路由跳转(slide-in 动画,滑动式 push 过渡)
 *
 * 路由列表:
 *  - HOME (首页): 顶部 Tab 导航(会话列表 + Agent 聊天)
 *  - CHAT_DETAIL: 聊天详情页(保留,可通过路由直接访问)
 *  - SETTINGS: 设置页
 *  - ASSISTANTS: 助手管理
 *  - MEMORY: 记忆系统
 *  - FAVORITES / LOREBOOKS / QUICK_MESSAGES / PROMPT_INJECTIONS / SKILLS: 子页面
 */
@Composable
private fun MuseNavGraph(
    pendingShareResult: ShareIntentHandler.ShareResult = ShareIntentHandler.ShareResult.None,
    onPendingIntentConsumed: () -> Unit = {},
    /** v1.7: 由外部传入的 SplashScreen 就绪回调,NavGraph 初始化完成后延迟触发。 */
    onSplashReady: () -> Unit = {},
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val sharedViewModel: ChatViewModel = koinInject()
    val quickNotesViewModel: QuickNotesViewModel = koinInject()
    val settings: SettingsRepository = koinInject()
    val scope = rememberCoroutineScope()
    var workflowResultSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var workflowResultRunId by rememberSaveable { mutableStateOf<String?>(null) }

    // P2-17: SYSTEM(默认)ASR 走系统语音识别 Intent 的 launcher。
    // 语音快捷方式在 SYSTEM 下此前调用流式 API 路径为空实现,静默无响应;
    // 这里负责弹出系统识别对话框,并把识别文本回填到输入框。
    val systemSpeechLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val text = io.zer0.muse.ui.speech.SpeechInput.parseResult(result.resultCode, result.data?.extras)
        if (!text.isNullOrBlank()) {
            sharedViewModel.updateInput(text)
        }
    }

    // v1.7: Provider 列表(原用于判断首次引导,v1.131 引导已移除,保留用于其他用途)
    val providers by settings.providersFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val chatPreferences by settings.chatPreferencesFlow.collectAsStateWithLifecycle(
        initialValue = ChatPreferences(),
    )

    // H2: settings 加载门控 — 等 providersFlow 首次 emit 后再组合 NavHost,
    // 避免首帧空列表导致 NavHost 用错误状态组合。NavHost 仅在首次组合读取 startDestination
    var providersLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        settings.providersFlow.first()
        providersLoaded = true
    }
    val settingsReady = providersLoaded

    // 开机引导:首次启动时显示引导页,完成后进入主界面
    // 老用户兼容:已有 Provider 配置的跳过完整引导
    val onboardingShown by settings.onboardingShownFlow.collectAsStateWithLifecycle(initialValue = true)
    var onboardingCompleted by rememberSaveable { mutableStateOf(false) }
    var onboardingRestoreOpen by rememberSaveable { mutableStateOf(false) }
    var onboardingCloudBackup by rememberSaveable { mutableStateOf<Boolean?>(null) }
    // 引导覆盖层阶段还没有 NavHost,完成页的跳转只能记一笔,等主导航出现后再走。
    var pendingOnboardingRoute by rememberSaveable { mutableStateOf<String?>(null) }
    val showOnboarding = settingsReady && !onboardingShown && !onboardingCompleted

    // M5b：老用户升级一次强提示 —— 只对「升级安装」（lastUpdateTime > firstInstallTime）
    // 且运行环境未安装的设备显示，避免新装用户刚走完引导又被弹一次。
    val runtimeNoticePrefs = remember {
        context.getSharedPreferences("muse_runtime_migration", android.content.Context.MODE_PRIVATE)
    }
    var showRuntimeUpgradeNotice by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(settingsReady, onboardingShown, showOnboarding) {
        val isUpgradeInstall = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.lastUpdateTime > info.firstInstallTime + 60_000L
        }.getOrDefault(false)
        if (
            settingsReady &&
            !showOnboarding &&
            isUpgradeInstall &&
            !runtimeNoticePrefs.getBoolean(RUNTIME_NOTICE_KEY, false) &&
            !io.zer0.muse.runtime.RuntimeBridge.isReady(context)
        ) {
            showRuntimeUpgradeNotice = true
        }
    }
    val quickCaptureEnabled by settings.quickCaptureEnabledFlow.collectAsStateWithLifecycle(initialValue = false)
    val quickCaptureOverlayEnabled by settings.quickCaptureOverlayEnabledFlow.collectAsStateWithLifecycle(initialValue = false)

    // v1.7: 系统 SplashScreen 由 MainActivity 的 keepOnScreenCondition 控制,
    // 这里只负责在 NavHost 初始化 1.2s 后把条件放开。
    var splashDelayDone by remember { mutableStateOf(false) }
    val splashDelayMillis = MuseMotion.duration(1200)
    LaunchedEffect(splashDelayMillis) {
        delay(splashDelayMillis.toLong())
        splashDelayDone = true
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // P2-13: 桌面端全局快捷键 — Ctrl+, 打开设置,Esc 退出当前页(popBackStack)
        // 仅在物理键盘 + Expanded 窗口下生效;Esc 在根页(HOME)上 popBackStack 返回 false,
        // 不会退出 App,系统返回键语义一致
        val desktopShortcutsEnabled = rememberDesktopShortcutsEnabled()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onKeyEvent { event ->
                    if (!desktopShortcutsEnabled) return@onKeyEvent false
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when {
                        // Ctrl+,: 打开设置(对齐 VS Code / Slack 等桌面应用习惯)
                        event.key == DesktopShortcuts.OPEN_SETTINGS && event.isCtrlPressed -> {
                            navController.navigate(SettingsRoute)
                            true
                        }
                        // Esc: 退出当前页(等价于系统返回键)
                        event.key == DesktopShortcuts.CLOSE -> {
                            navController.popBackStack()
                            true
                        }
                        else -> false
                    }
                },
        ) {
            // v1.x: 应用锁功能已移除(产品决策),不再订阅 appPin/biometric 设置
            LaunchedEffect(splashDelayDone, settingsReady) {
                if (splashDelayDone && settingsReady) {
                    onSplashReady()
                }
            }

            LaunchedEffect(
                settingsReady,
                showOnboarding,
                quickCaptureEnabled,
                quickCaptureOverlayEnabled,
            ) {
                val shouldRunOverlay = settingsReady &&
                    !showOnboarding &&
                    quickCaptureEnabled &&
                    quickCaptureOverlayEnabled &&
                    android.provider.Settings.canDrawOverlays(context)
                if (shouldRunOverlay) {
                    QuickCaptureOverlayService.start(context)
                } else if (!quickCaptureEnabled || !quickCaptureOverlayEnabled || showOnboarding) {
                    QuickCaptureOverlayService.stop(context)
                }
            }

            // v1.27: 不再依赖登录态重建 NavHost,直接使用固定导航图
            // H2: settings 加载完成后再组合 NavHost,确保 startDestination 用真实 providers/onboardingShown
            if (settingsReady) {
                // 开机引导页:首次启动且未完成引导时,全屏覆盖显示引导
                if (showOnboarding) {
                    val cloudSecrets = onboardingCloudBackup
                    when {
                        cloudSecrets != null -> {
                            BackHandler { onboardingCloudBackup = null }
                            CloudBackupPage(includeSecrets = cloudSecrets, onBack = { onboardingCloudBackup = null })
                        }
                        onboardingRestoreOpen -> {
                            BackHandler { onboardingRestoreOpen = false }
                            SettingsDataPage(
                                onBack = { onboardingRestoreOpen = false },
                                onOpenCloudBackup = { onboardingCloudBackup = it },
                            )
                        }
                        else -> OnboardingScreen(
                            onComplete = { onboardingCompleted = true },
                            onRestoreBackup = { onboardingRestoreOpen = true },
                            onOpenSection = { route ->
                                pendingOnboardingRoute = route
                                onboardingCompleted = true
                            },
                        )
                    }
                } else {
                    fun taskDestinationAvailable(): Boolean = navController.currentDestination?.let {
                        it.hasRoute<HomeRoute>() || it.hasRoute<ChatDetailRoute>()
                    } == true
                    AssistScreenPreview(
                        currentTask = { if (taskDestinationAvailable()) sharedViewModel.currentAssistTask() else null },
                        onInsertInTask = { draft, input ->
                            val result = if (taskDestinationAvailable()) {
                                sharedViewModel.insertScreenContentInTask(draft, input)
                            } else {
                                AssistTaskInsertResult.TASK_UNAVAILABLE
                            }
                            if (result == AssistTaskInsertResult.INSERTED && navController.currentDestination?.hasRoute<ChatDetailRoute>() != true) {
                                navController.navigate(ChatDetailRoute) { launchSingleTop = true }
                            }
                            result
                        },
                        onInsertInNewChat = { input ->
                            sharedViewModel.createAssistChatDraft(input) {
                                navController.navigate(ChatDetailRoute) {
                                    popUpTo(HomeRoute) { inclusive = false }
                                    launchSingleTop = true
                                }
                            }
                        },
                    )
                    // Phase 8.10: 消费分享/Deep Link 结果
                    LaunchedEffect(pendingShareResult) {
                        val result = pendingShareResult
                        if (result != ShareIntentHandler.ShareResult.None) {
                            workflowResultSessionId = null
                            workflowResultRunId = null
                        }

                        // v2.6.7: 语音输入的统一入口 —— Launcher 快捷方式与桌面小组件
                        // 「快速语音输入」共用这一条，避免两处各写一份、行为漂移。
                        fun launchVoiceInput() {
                            // P2-17: SYSTEM(默认)/文件模式无流式 ASR 实现,直接调用会静默无响应;
                            // 改走系统语音识别 Intent(SpeechInput),识别文本回填输入框。
                            if (sharedViewModel.shouldUseApiRecording()) {
                                sharedViewModel.startStreamingAsr()
                            } else if (io.zer0.muse.ui.speech.SpeechInput.isAvailable(context)) {
                                val launched = systemSpeechLauncher.launchSafely(
                                    io.zer0.muse.ui.speech.SpeechInput.createIntent(
                                        context.getString(R.string.settings_asr_provider_system),
                                    ),
                                    context,
                                    fallbackMessage = context.getString(R.string.asr_system_unavailable),
                                )
                                if (!launched) {
                                    io.zer0.common.Logger.w("MainActivity", "系统语音识别调起失败")
                                }
                            } else {
                                // 无可用语音识别器时给明确提示,不再静默
                                io.zer0.muse.ui.common.feedback.MuseToast.show(
                                    context.getString(R.string.asr_system_unavailable),
                                )
                            }
                        }
                        when (result) {
                            is ShareIntentHandler.ShareResult.InstallPlugin -> {
                                // P5: 深链安装 —— 复用 GitHub 安装链路，结果用 Toast 反馈
                                val importer = io.zer0.muse.data.skill.SkillPackageImporter(
                                    context,
                                    org.koin.java.KoinJavaComponent.get(
                                        io.zer0.muse.data.skill.SkillRepository::class.java,
                                    ),
                                )
                                val message = importer.importUrl(result.url).toSkillImportMessage(context)
                                io.zer0.muse.ui.common.feedback.MuseToast.show(message)
                            }
                            is ShareIntentHandler.ShareResult.PrefillText -> {
                                sharedViewModel.updateInput(result.text)
                                navController.navigate(HomeRoute) {
                                    popUpTo(HomeRoute) { inclusive = false }
                                    launchSingleTop = true
                                }
                            }
                            is ShareIntentHandler.ShareResult.PrefillFiles -> {
                                val draft = sharedViewModel.importSharedChatDraft(result.text, result.uris)
                                if (draft.failedFiles > 0) {
                                    io.zer0.muse.ui.common.feedback.MuseToast.show(
                                        context.resources.getQuantityString(
                                            R.plurals.chat_shared_attachments_failed, draft.failedFiles, draft.failedFiles,
                                        ),
                                    )
                                }
                                if (draft.input.hasContent) {
                                    sharedViewModel.createChatDraft(draft.input) {
                                        navController.navigate(ChatDetailRoute) { launchSingleTop = true }
                                    }
                                }
                            }
                            is ShareIntentHandler.ShareResult.OpenSession -> {
                                val runId = result.routineWorkflowRunId
                                val isAgent = if (runId != null) sharedViewModel.localWorkflowNotificationSession(result.sessionId)?.isAgentSession
                                else sharedViewModel.isAgentSession(result.sessionId)
                                if (isAgent == true) {
                                    navController.navigate(HomeRoute) {
                                        popUpTo(HomeRoute) { inclusive = false }
                                        launchSingleTop = true
                                    }
                                } else if (isAgent == false) {
                                    navController.navigate(ChatDetailRoute) {
                                        popUpTo(HomeRoute) { inclusive = false }
                                        launchSingleTop = true
                                    }
                                }
                                if (isAgent != null) {
                                    sharedViewModel.openSessionFromNotification(
                                        result.sessionId,
                                        result.proactiveOutcomeId.takeIf { runId == null },
                                        result.agentDecisionTaskId.takeIf { runId == null },
                                    )
                                }
                                if (runId != null) {
                                    workflowResultSessionId = result.sessionId
                                    workflowResultRunId = runId
                                }
                            }
                            is ShareIntentHandler.ShareResult.NewSession -> {
                                // 小组件带了助手就用它,否则走设置里的默认助手。
                                sharedViewModel.createNewSession(assistantIdOverride = result.assistantId)
                                navController.navigate(HomeRoute) {
                                    popUpTo(HomeRoute) { inclusive = false }
                                    launchSingleTop = true
                                }
                                // v2.6.7: 「快速语音输入」小组件新建会话后立即开麦。
                                // 此前它和「新对话」按钮发的是同一个 action，点了只开会话、
                                // 根本不开语音 —— 名不副实。
                                if (result.startVoice) launchVoiceInput()
                            }
                            is ShareIntentHandler.ShareResult.OpenAssistants -> {
                                navController.navigate(AssistantsRoute)
                            }
                            is ShareIntentHandler.ShareResult.ImportAssistantCard -> {
                                // v2.x: 角色包导入 — URI 交给助手页的导入预览对话框消费
                                AssistantCardImportBridge.offer(result.uri)
                                navController.navigate(AssistantsRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenSettings -> {
                                navController.navigate(SettingsRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenChats -> {
                                navController.navigate(HomeRoute) {
                                    popUpTo(HomeRoute) {
                                        inclusive = true
                                    }
                                    launchSingleTop = true
                                }
                            }
                            is ShareIntentHandler.ShareResult.OpenScheduledTasks -> {
                                navController.navigate(ScheduledTasksRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenScheduledTask -> {
                                navController.navigate(ScheduledTaskRoute(result.taskId, result.executionId))
                            }
                            is ShareIntentHandler.ShareResult.OpenQuickNote -> {
                                navController.navigate(QuickNoteRoute(result.noteId))
                            }
                            is ShareIntentHandler.ShareResult.OpenChat -> {
                                navController.navigate(ChatDetailRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenHome -> {
                                navController.navigate(HomeRoute) {
                                    popUpTo(HomeRoute) { inclusive = false }
                                    launchSingleTop = true
                                }
                            }
                            is ShareIntentHandler.ShareResult.OpenSettingsData -> {
                                navController.navigate(SettingsDataRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenConnectionService -> {
                                navController.navigate(SettingsWebAccessRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenCloudBackup -> {
                                navController.navigate(SettingsCloudBackupRoute())
                            }
                            is ShareIntentHandler.ShareResult.OpenSettingsAbout -> {
                                navController.navigate(SettingsAboutRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenSettingsAgent -> {
                                navController.navigate(SettingsAgentRoute)
                            }
                            ShareIntentHandler.ShareResult.OpenSettingsAutomation -> {
                                navController.navigate(SettingsAutomationRoute) { launchSingleTop = true }
                            }
                            is ShareIntentHandler.ShareResult.OpenSettingsModel -> {
                                navController.navigate(SettingsModelRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenMemory -> {
                                navController.navigate(SettingsMemoryRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenKnowledge -> {
                                navController.navigate(KnowledgeRoute)
                            }
                            is ShareIntentHandler.ShareResult.OpenKnowledgeBases -> {
                                navController.navigate(KnowledgeBaseManageRoute)
                            }
                            // Launcher 快捷方式:打开翻译页
                            is ShareIntentHandler.ShareResult.OpenTranslate -> {
                                navController.navigate(TranslateRoute)
                            }
                            // Launcher 快捷方式:进入主页并触发语音输入
                            is ShareIntentHandler.ShareResult.StartVoiceInput -> {
                                navController.navigate(HomeRoute) {
                                    popUpTo(HomeRoute) { inclusive = false }
                                    launchSingleTop = true
                                }
                                launchVoiceInput()
                            }
                            // v1.0.18: Launcher 快捷方式:打开快速记录页
                            is ShareIntentHandler.ShareResult.OpenQuickNotes -> {
                                navController.navigate(QuickNotesRoute)
                            }
                            ShareIntentHandler.ShareResult.None -> Unit
                        }
                        // 一次性消费通知/Deep Link 事件，确保连续点击同类通知也能重新导航。
                        if (result != ShareIntentHandler.ShareResult.None) {
                            onPendingIntentConsumed()
                        }
                    }

                    // v1.131: 首次启动引导已移除,直接进入主页
                    val startDestination = HomeRoute

                    // 返回交给 NavHost 自带的 Navigation Compose 回调：
                    // 子页面由导航栈回退，根页面没有可回退栈时交给 Activity 默认行为退出。
                    // 页面级 BackHandler、Dialog 和 Popup 仍按 Compose 的内层优先级先消费。
                    // 不在 NavHost 上挂载基于 visibleEntries 的全屏 Initial-pass 触摸吞噬门控：
                    // 快速导航/共享元素或重组中断过渡时 visibleEntries 可能滞留在 >1，
                    // 导致新页面所有触摸被永久锁死，只能靠系统返回键解除。
                    MuseFluidSharedHost {
                        NativeChatNavigationHost(navController, sharedViewModel) {
                            NavHost(
                                navController = navController,
                                startDestination = startDestination,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(MaterialTheme.colorScheme.background),
                                // 默认过渡与各子 NavGraph 复用同一套 helper，避免根图和二级图的
                                // 时长/位移/淡入淡出语义漂移。
                                enterTransition = { MuseTransitions.horizontalPushEnter() },
                                exitTransition = { MuseTransitions.horizontalPushExit() },
                                popEnterTransition = { MuseTransitions.horizontalPopEnter() },
                                popExitTransition = { MuseTransitions.horizontalPushPopExit() },
                            ) {
                                // P0-3: NavGraph 子图抽取 — 66 个 composable 拆分到 4 个域文件
                                chatNavGraph(
                                    navController = navController,
                                    sharedViewModel = sharedViewModel,
                                )
                                assistantNavGraph(
                                    navController = navController,
                                    sharedViewModel = sharedViewModel,
                                )
                                settingsNavGraph(
                                    navController = navController,
                                    sharedViewModel = sharedViewModel,
                                )
                                toolsNavGraph(
                                    navController = navController,
                                    sharedViewModel = sharedViewModel,
                                )
                            }
                        }
                    } // 关闭共享元素宿主（全应用唯一 SharedTransitionLayout）
                    val resultSessionId = workflowResultSessionId
                    val resultRunId = workflowResultRunId
                    if (resultSessionId != null && resultRunId != null) {
                        RoutineWorkflowNotificationDialog(resultSessionId, resultRunId, onDismiss = {
                            workflowResultSessionId = null
                            workflowResultRunId = null
                        })
                    }
                    // 引导页里点「从备份恢复数据」:覆盖层先退场,这一帧之后再进云端备份页。
                    LaunchedEffect(pendingOnboardingRoute) {
                        when (pendingOnboardingRoute) {
                            // "chat" 不必再跳:引导关掉后首页就是聊天入口。
                            "assistants" -> navController.navigate(io.zer0.muse.ui.navigation.AssistantsRoute)
                            "tools" -> navController.navigate(io.zer0.muse.ui.navigation.ToolsScreenRoute)
                            "backup" -> navController.navigate(SettingsCloudBackupRoute())
                            else -> Unit
                        }
                        pendingOnboardingRoute = null
                    }
                } // 关闭 else(showOnboarding) 分支
            }

            if (showRuntimeUpgradeNotice) {
                io.zer0.muse.ui.common.feedback.MuseDialog(
                    onDismissRequest = {
                        runtimeNoticePrefs.edit().putBoolean(RUNTIME_NOTICE_KEY, true).apply()
                        showRuntimeUpgradeNotice = false
                    },
                    title = stringResource(R.string.runtime_upgrade_title),
                    content = {
                        Text(
                            text = stringResource(R.string.runtime_upgrade_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    confirmText = stringResource(R.string.runtime_card_install),
                    onConfirm = {
                        runtimeNoticePrefs.edit().putBoolean(RUNTIME_NOTICE_KEY, true).apply()
                        showRuntimeUpgradeNotice = false
                        io.zer0.muse.runtime.RuntimeInstallService.start(context)
                    },
                    dismissText = stringResource(R.string.runtime_card_later),
                    onDismiss = {
                        runtimeNoticePrefs.edit().putBoolean(RUNTIME_NOTICE_KEY, true).apply()
                        showRuntimeUpgradeNotice = false
                    },
                )
            }

            // 高频入口:在 Muse 内任何页面从右侧边缘左滑,唤起快速记录侧滑面板。
            // 不申请悬浮窗权限,也不覆盖引导页,避免与系统手势冲突。
            QuickCaptureEdgeOverlay(
                enabled = settingsReady &&
                    !showOnboarding &&
                    quickCaptureEnabled &&
                    !quickCaptureOverlayEnabled,
                viewModel = quickNotesViewModel,
            )
        } // 关闭 P2-13 内层 onKeyEvent Box
    }
}

/**
 * v2.6.2: 读取当前系统是否处于夜间模式。
 *
 * 用 Application 的 resources（系统配置），不依赖 Activity 或 Compose 的
 * LocalConfiguration（后者会被语言热切换的覆盖层替换）。
 */
private fun isSystemNightMode(context: android.content.Context): Boolean {
    // v2.6.2 hotfix: 防御 applicationContext 在 Activity 极早期不可用的情况，
    // 读不到就当作浅色，绝不抛异常（否则启动即崩且看不到崩溃页）。
    val appContext = runCatching { context.applicationContext }.getOrNull() ?: context
    val uiMode = runCatching { appContext.resources.configuration.uiMode }.getOrNull()
        ?: return false
    return (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
}

/**
 * I4: 运行时语言热切换 — 覆盖 Compose 的 [LocalContext]/[LocalConfiguration],
 * 语言变化时仅重组 UI,不重建 Activity。
 *
 * 以 Application 级系统配置为基准(attachBaseContext 只包 Activity 基资源,
 * applicationContext 始终是系统配置),因此无论从哪种语言切回 "system" 都能正确恢复。
 * stringResource 在 Compose 1.7 直接读 LocalContext.current.resources,故覆盖 LocalContext
 * 为新 locale 的 ContextWrapper(applicationContext 透传,系统服务/launcher 均不受影响;
 * 依赖 Activity 身份的 as? Activity 调用点数量有限且均有兜底)。
 * ROM 兜底: 与 wrapWithLanguage 一致,额外 updateConfiguration 强制刷新 locale。
 */
@Composable
private fun RuntimeLocaleProvider(lang: String, content: @Composable () -> Unit) {
    val context = LocalContext.current
    // 覆盖 LocalContext 时显式透传 Activity Result 宿主,否则聊天页的
    // rememberLauncherForActivityResult 在进入 ChatScreen 时会直接崩溃。
    val activityResultRegistryOwner = checkNotNull(LocalActivityResultRegistryOwner.current) {
        "MainActivity requires an ActivityResultRegistryOwner"
    }
    val appContext = context.applicationContext
    val locale = remember(lang) { io.zer0.muse.util.AppLocales.parse(lang) }
    val config = remember(lang) {
        val base = Configuration(appContext.resources.configuration)
        if (locale != null) {
            base.setLocale(locale)
            base.setLayoutDirection(locale)
        }
        base
    }
    val localizedContext = remember(lang) {
        val wrapped = appContext.createConfigurationContext(config)
        try {
            wrapped.resources.updateConfiguration(config, wrapped.resources.displayMetrics)
        } catch (e: Exception) {
            // updateConfiguration 在部分新版本被标记 deprecated 但仍可用,容错忽略
        }
        // v2.7: 包一层，使这个非 Activity context 启动 Activity 时自动补 NEW_TASK。
        //   否则 Compose 文本选择菜单的「处理文字」项（以及其它从 LocalContext 启动
        //   Activity 的调用点）会抛 AndroidRuntimeException 崩溃（用户实测）。
        //   语言行为不变（base 仍带目标 locale）。
        io.zer0.muse.util.LocaleContextWrapper.wrap(wrapped)
    }
    CompositionLocalProvider(
        LocalActivityResultRegistryOwner provides activityResultRegistryOwner,
        LocalConfiguration provides config,
        LocalContext provides localizedContext,
        content = content,
    )
}
