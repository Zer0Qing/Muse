package io.zer0.muse.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.ai.core.Model
import io.zer0.ai.core.ProviderConfig
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.HomeLayoutMode
import io.zer0.muse.data.OnboardingProgress
import io.zer0.muse.data.OnboardingResume
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.preset.PresetProviders
import io.zer0.muse.data.provider.ProviderModelFetcher
import io.zer0.muse.runtime.RuntimeInstallService
import io.zer0.muse.runtime.RuntimeInstallStatus
import io.zer0.muse.runtime.RuntimeState
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseSwitch
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.settings.HomeLayoutPreviewChoices
import io.zer0.muse.ui.settings.ModelAbilityChips
import io.zer0.muse.ui.theme.MuseAnimation
import io.zer0.muse.ui.theme.MuseMotion
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.PresetThemes
import io.zer0.muse.ui.theme.pill
import io.zer0.muse.ui.theme.semiLarge
import io.zer0.muse.util.AppLocales
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

// ── 测试连接状态 ──────────────────────────────────────────────
private sealed class TestStatus {
    data object Idle : TestStatus()
    data object Loading : TestStatus()
    data object Saving : TestStatus()
    data class Success(val models: List<Model>) : TestStatus()
    data class Error(val message: String) : TestStatus()
}

private data class InitialOnboardingSettings(
    val resume: OnboardingResume,
    val userName: String,
    val assistantName: String,
    val memoryEnabled: Boolean,
    val themeId: String,
    val homeLayoutMode: HomeLayoutMode,
)

/**
 * 开机引导页面 — 全屏 HorizontalPager,10 步完成初始配置:
 * 欢迎(多语言问候轮播) → 语言 → 首页布局 → 认识 → 记忆 → 接入 → 模型 → 外观 → 运行环境 → 出发。
 *
 * 数据流：OnboardingScreen 接收 [onComplete] 回调，内部用 koinInject 获取
 * [SettingsRepository] / [AssistantRepository] / [PresetProviders]，
 * 各步骤在选择后或进入下一步前写入 SettingsRepository。
 *
 * 设计令牌：使用 [MuseShapes]（圆角）与 [MusePaddings]（间距令牌），
 * 全程 Material Icons（无 emoji），Material 3 组件。
 */
// onOpenSection:引导关掉后由宿主导航 —— 老用户换机在完成页就有「从备份恢复」出口,
// 四张「接下来可以试试」卡片也各自直达。
@Composable
fun OnboardingScreen(onComplete: () -> Unit, onRestoreBackup: () -> Unit, onOpenSection: (String) -> Unit = {}) {
    val settings: SettingsRepository = koinInject()
    var initial by remember { mutableStateOf<InitialOnboardingSettings?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var loadAttempt by remember { mutableStateOf(0) }
    LaunchedEffect(settings, loadAttempt) {
        resultOf {
            val profile = settings.getUserProfile()
            InitialOnboardingSettings(
                resume = settings.readOnboardingResume(),
                userName = profile.userNickName.orEmpty(),
                assistantName = profile.assistantName.orEmpty().ifBlank { "Muse" },
                memoryEnabled = settings.memoryEnabledFlow.first(),
                themeId = settings.themeIdFlow.first(),
                homeLayoutMode = settings.homeLayoutModeFlow.first(),
            )
        }.onSuccess { initial = it }
            .onError { _, _ ->
                Logger.w("Onboarding", "Could not read setup progress")
                loadFailed = true
            }
    }
    val ready = initial
    if (ready == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (loadFailed) {
                Column(
                    modifier = Modifier.padding(MusePaddings.screen),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                ) {
                    Text(stringResource(R.string.onboarding_progress_load_failed))
                    MuseCapsuleButton(
                        text = stringResource(R.string.common_retry),
                        onClick = {
                            loadFailed = false
                            loadAttempt++
                        },
                    )
                }
            } else {
                MuseSpinner()
            }
        }
        return
    }
    OnboardingFlow(ready, settings, onComplete, onRestoreBackup, onOpenSection)
}

@Composable
private fun OnboardingFlow(
    initial: InitialOnboardingSettings,
    settings: SettingsRepository,
    onComplete: () -> Unit,
    onRestoreBackup: () -> Unit,
    onOpenSection: (String) -> Unit,
) {
    val assistantRepo: AssistantRepository = koinInject()
    val presetProviders: PresetProviders = koinInject()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val connection = initial.resume.connection
    val initialPage = initial.resume.progress.resumablePage(connection != null)
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { OnboardingProgress.FINISH + 1 })
    LaunchedEffect(initialPage) {
        if (pagerState.currentPage != initialPage) pagerState.scrollToPage(initialPage)
    }

    val keyboardController = LocalSoftwareKeyboardController.current

    // ── 各步骤状态 ──
    // 勾选态必须从真实语言设置推导：写死 "zh" 会让英文系统用户看到「已选简体中文」
    // 却仍是英文界面。跟随系统时按生效 Locale 归到候选项，但不落库，
    // 只有用户主动点选才 saveLanguage，保持「跟随系统」语义不变。
    var selectedLanguage by rememberSaveable {
        mutableStateOf(
            AppLocales.resolveDisplayLanguageCode(
                stored = settings.getLanguageSync(),
                locale = context.resources.configuration.locales[0],
            ),
        )
    }
    var languageChoice by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedThemeId by rememberSaveable { mutableStateOf(initial.themeId) }
    var userName by rememberSaveable { mutableStateOf(initial.userName) }
    var agentName by rememberSaveable { mutableStateOf(initial.assistantName) }
    var selectedPresetId by remember { mutableStateOf(connection?.provider?.id.orEmpty()) }
    // 未确认的端点也可能包含凭据，与密钥一样只保留在当前进程。
    var apiKey by remember { mutableStateOf("") }
    var customBaseUrl by remember { mutableStateOf(connection?.provider?.baseUrl.orEmpty()) }
    var apiKeyVisible by remember { mutableStateOf(false) }
    var testStatus by remember {
        mutableStateOf<TestStatus>(connection?.let { TestStatus.Success(it.provider.models) } ?: TestStatus.Idle)
    }
    var selectedModelId by remember { mutableStateOf(connection?.modelId.orEmpty()) }
    var modelSearchQuery by rememberSaveable { mutableStateOf("") }
    var providerSkipped by remember { mutableStateOf(initial.resume.progress.providerSkipped && connection == null) }
    var memoryEnabled by rememberSaveable { mutableStateOf(initial.memoryEnabled) }
    var providerCheck by remember { mutableStateOf<Job?>(null) }
    var transitioning by remember { mutableStateOf(false) }
    var transitionFailed by remember { mutableStateOf(false) }
    val savedHomeLayoutMode by settings.homeLayoutModeFlow.collectAsStateWithLifecycle(
        initialValue = initial.homeLayoutMode,
    )
    var selectedHomeLayoutModeWire by rememberSaveable { mutableStateOf(initial.homeLayoutMode.wireValue) }
    var homeLayoutTouched by rememberSaveable { mutableStateOf(false) }
    var homeLayoutSaveFailed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(savedHomeLayoutMode, homeLayoutTouched) {
        if (!homeLayoutTouched) selectedHomeLayoutModeWire = savedHomeLayoutMode.wireValue
    }
    val selectedHomeLayoutMode = HomeLayoutMode.fromWire(selectedHomeLayoutModeWire)

    suspend fun persistHomeLayout(): Boolean {
        val saved = resultOf {
            settings.saveHomeLayoutMode(selectedHomeLayoutMode)
            true
        }.onError { _, error ->
            Logger.w("Onboarding", "首页布局保存失败", error)
        }.getOrNull() == true
        homeLayoutSaveFailed = !saved
        return saved
    }

    LaunchedEffect(pagerState.currentPage) {
        keyboardController?.hide()
    }

    // 当前选中的预设供应商（自定义时注入用户填写的 baseUrl）
    val selectedPreset: ProviderConfig? = remember(selectedPresetId, customBaseUrl) {
        presetProviders.all.firstOrNull { it.id == selectedPresetId }?.let { preset ->
            if (preset.id == "preset_custom_openai" && customBaseUrl.isNotBlank()) {
                preset.copy(baseUrl = customBaseUrl)
            } else {
                preset
            }
        }
    }

    val pageCount = pagerState.pageCount
    val currentPage = pagerState.currentPage

    fun invalidateProviderCheck() {
        providerCheck?.cancel()
        providerCheck = null
        testStatus = TestStatus.Idle
        selectedModelId = ""
    }

    fun providerFormEditable(): Boolean = !transitioning && testStatus !is TestStatus.Saving

    fun canAdvanceFrom(page: Int): Boolean = when (page) {
        OnboardingProgress.PROVIDER -> testStatus is TestStatus.Success
        OnboardingProgress.MODEL -> (testStatus as? TestStatus.Success)?.models?.any { it.id == selectedModelId } == true
        else -> true
    }

    fun runStepTransition(action: suspend () -> Unit) {
        if (transitioning || testStatus is TestStatus.Saving) return
        transitioning = true
        transitionFailed = false
        scope.launch {
            try {
                resultOf { action() }.onError { _, _ ->
                    Logger.w("Onboarding", "Could not save setup step")
                    transitionFailed = true
                }
            } finally {
                transitioning = false
            }
        }
    }

    suspend fun openStep(page: Int, skipped: Boolean = providerSkipped) {
        settings.saveOnboardingProgress(OnboardingProgress(page, skipped))
        providerSkipped = skipped
        pagerState.animateScrollToPage(page)
    }

    fun goBack() = runStepTransition {
        if (testStatus is TestStatus.Loading) invalidateProviderCheck()
        val page = OnboardingProgress(currentPage, providerSkipped)
            .previousPage(testStatus is TestStatus.Success)
        openStep(page)
    }

    fun finishOnboarding(done: () -> Unit) = runStepTransition {
        if (currentPage == 2 && !persistHomeLayout()) return@runStepTransition
        // 完成标记会撤下引导，同一次操作还要将完成后的入口交给宿主。
        withContext(NonCancellable) {
            settings.saveOnboardingShown()
            done()
        }
    }

    BackHandler(enabled = currentPage > 0) { goBack() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            // 键盘弹起时把底部按钮顶到输入法上方，否则命名页的 Previous/Next 被完全遮挡。
            .imePadding(),
    ) {
        // 顶部进度圆点
        ProgressDots(
            currentPage = currentPage,
            pageCount = pageCount,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = MusePaddings.sectionGap),
        )

        // 内容区域
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.weight(1f),
            userScrollEnabled = false,
        ) { page ->
            when (page) {
                0 -> StepWelcome(onRestore = onRestoreBackup)
                1 -> StepLanguage(
                    selectedLanguage = selectedLanguage,
                    onLanguageSelected = { lang ->
                        if (!transitioning) {
                            selectedLanguage = lang
                            languageChoice = lang
                            runStepTransition { settings.saveLanguage(lang) }
                        }
                    },
                )
                2 -> StepHomeLayout(
                    selectedMode = selectedHomeLayoutMode,
                    saveFailed = homeLayoutSaveFailed,
                    onSelectMode = { mode ->
                        if (!transitioning) {
                            selectedHomeLayoutModeWire = mode.wireValue
                            homeLayoutTouched = true
                            homeLayoutSaveFailed = false
                        }
                    },
                )
                3 -> StepNames(
                    userName = userName,
                    onUserNameChange = { if (!transitioning) userName = it },
                    agentName = agentName,
                    onAgentNameChange = { if (!transitioning) agentName = it },
                )
                4 -> StepMemory(
                    memoryEnabled = memoryEnabled,
                    onMemoryEnabledChange = { v ->
                        if (!transitioning) {
                            memoryEnabled = v
                            runStepTransition { settings.saveMemoryEnabled(v) }
                        }
                    },
                )
                5 -> StepProviderConfig(
                    presetProviders = presetProviders,
                    selectedPresetId = selectedPresetId,
                    onPresetSelected = { id ->
                        if (providerFormEditable() && id != selectedPresetId) {
                            invalidateProviderCheck()
                            selectedPresetId = id
                            apiKey = ""
                            apiKeyVisible = false
                        }
                    },
                    apiKey = apiKey,
                    onApiKeyChange = {
                        if (providerFormEditable()) {
                            invalidateProviderCheck()
                            apiKey = it
                        }
                    },
                    customBaseUrl = customBaseUrl,
                    onCustomBaseUrlChange = {
                        if (providerFormEditable()) {
                            invalidateProviderCheck()
                            customBaseUrl = it
                        }
                    },
                    apiKeyVisible = apiKeyVisible,
                    onToggleApiKeyVisible = { apiKeyVisible = !apiKeyVisible },
                    formEditable = providerFormEditable(),
                    testStatus = testStatus,
                    onTestConnection = {
                        val preset = selectedPreset ?: return@StepProviderConfig
                        if (transitioning || testStatus is TestStatus.Loading || testStatus is TestStatus.Saving ||
                            (apiKey.isBlank() && !preset.allowMissingApiKey)
                        ) return@StepProviderConfig
                        val config = preset.copy(apiKey = apiKey)
                        testStatus = TestStatus.Loading
                        providerCheck = scope.launch {
                            resultOf {
                                val outcome = ProviderModelFetcher.verify(config)
                                currentCoroutineContext().ensureActive()
                                when (outcome) {
                                    is ProviderModelFetcher.VerifyOutcome.Ready -> {
                                        testStatus = TestStatus.Saving
                                        val models = outcome.models.ifEmpty {
                                            listOf(Model(id = outcome.modelId, providerId = outcome.usedConfig.id))
                                        }
                                        val bound = outcome.usedConfig.copy(models = models)
                                        settings.saveVerifiedOnboardingConnection(bound, outcome.modelId)
                                        selectedModelId = outcome.modelId
                                        providerSkipped = false
                                        if (selectedPresetId == "preset_custom_openai") customBaseUrl = bound.baseUrl
                                        testStatus = TestStatus.Success(models)
                                    }
                                    is ProviderModelFetcher.VerifyOutcome.NotReady -> {
                                        Logger.w("Onboarding", "Provider verification failed: ${outcome.kind}")
                                        testStatus = TestStatus.Error(
                                            context.getString(
                                                R.string.settings_provider_test_error_failed,
                                                friendlyConnectError(raw = outcome.reason, context = context),
                                            ),
                                        )
                                    }
                                }
                            }.onError { _, _ ->
                                currentCoroutineContext().ensureActive()
                                Logger.w("Onboarding", "Could not verify or save setup provider")
                                testStatus = TestStatus.Error(context.getString(R.string.onboarding_progress_save_failed))
                            }
                        }
                    },
                    onSkip = {
                        runStepTransition {
                            if (testStatus is TestStatus.Loading) invalidateProviderCheck()
                            openStep(OnboardingProgress.THEME, skipped = testStatus !is TestStatus.Success)
                        }
                    },
                )
                6 -> StepSelectModel(
                    models = (testStatus as? TestStatus.Success)?.models.orEmpty(),
                    selectedModelId = selectedModelId,
                    onSelectModel = { id -> if (!transitioning) selectedModelId = id },
                    searchQuery = modelSearchQuery,
                    onSearchQueryChange = { modelSearchQuery = it },
                    providerSkipped = providerSkipped,
                )
                7 -> StepTheme(
                    selectedThemeId = selectedThemeId,
                    onThemeSelected = { id ->
                        if (!transitioning) {
                            selectedThemeId = id
                            runStepTransition { settings.saveThemeId(id) }
                        }
                    },
                )
                8 -> StepRuntime()
                9 -> StepComplete(
                    onOpenSection = { route -> finishOnboarding { onOpenSection(route) } },
                )
            }
        }

        if (transitionFailed) {
            Text(
                text = stringResource(R.string.onboarding_progress_save_failed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = MusePaddings.screen)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        val canNavigate = !transitioning && testStatus !is TestStatus.Saving
        if (currentPage == 2) {
            MuseCapsuleButton(
                text = stringResource(R.string.onboarding_button_open_home),
                onClick = { finishOnboarding(onComplete) },
                enabled = canNavigate,
                variant = IosCapsuleButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = MusePaddings.screen),
            )
        }

        BottomButtons(
            currentPage = currentPage,
            enabled = canNavigate,
            canGoNext = canAdvanceFrom(currentPage),
            onPrevious = ::goBack,
            onNext = {
                runStepTransition {
                    if (!canAdvanceFrom(currentPage)) return@runStepTransition
                    when (currentPage) {
                        0, 5, 8 -> Unit
                        1 -> languageChoice?.let { settings.saveLanguage(it) }
                        2 -> if (!persistHomeLayout()) return@runStepTransition
                        3 -> saveNames(settings, assistantRepo, userName, agentName)
                        4 -> settings.saveMemoryEnabled(memoryEnabled)
                        6 -> settings.saveSelectedModel(selectedModelId)
                        7 -> settings.saveThemeId(selectedThemeId)
                        else -> error("Unknown onboarding transition")
                    }
                    openStep(currentPage + 1)
                }
            },
            onComplete = { finishOnboarding(onComplete) },
        )
    }
}

// ── 顶部进度圆点 ──────────────────────────────────────────────
@Composable
private fun ProgressDots(currentPage: Int, pageCount: Int, modifier: Modifier = Modifier) {
    // 圆点只能表达「大概还有多少」，读不出具体位置。右侧补一个「N / M」
    // 让用户直接知道自己在第几步、总共几步。
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(pageCount) { index ->
            val isCurrent = index == currentPage
            val isCompleted = index < currentPage
            val size by animateDpAsState(
                targetValue = if (isCurrent) 10.dp else 6.dp,
                animationSpec = MuseMotion.tween(MuseAnimation.FAST_NORMAL_MS),
                label = "dot_size",
            )
            val color = when {
                isCurrent -> MaterialTheme.colorScheme.onSurface
                isCompleted -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                else -> MaterialTheme.colorScheme.surfaceVariant
            }
            Box(
                modifier = Modifier
                    .padding(horizontal = MusePaddings.tightGap)
                    .size(size)
                    .clip(CircleShape)
                    .background(color),
            )
        }
        Spacer(Modifier.width(MusePaddings.contentGap))
        Text(
            text = stringResource(R.string.onboarding_step_progress, currentPage + 1, pageCount),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StepHomeLayout(selectedMode: HomeLayoutMode, saveFailed: Boolean, onSelectMode: (HomeLayoutMode) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MusePaddings.screen),
        verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
    ) {
        Text(
            text = stringResource(R.string.settings_home_layout_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(R.string.onboarding_home_layout_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HomeLayoutPreviewChoices(selectedMode, onSelectMode)
        Text(
            text = stringResource(
                if (selectedMode == HomeLayoutMode.CLASSIC) {
                    R.string.settings_home_layout_classic_desc
                } else {
                    R.string.settings_home_layout_drawer_desc
                },
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (saveFailed) {
            Text(
                text = stringResource(R.string.onboarding_home_layout_save_failed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

// ── 步骤 0：欢迎页 ──────────────────────────────────────────────
/**
 * 问候语轮播表 — 跟随支持的语言逐条切换(中文优先,其次英文,其余顺序轮转)。
 * 每条本身就是对应语言的原文,不走资源本地化。
 */
private val WELCOME_GREETINGS = listOf(
    "嗨，终于见面了。",
    "Hi, nice to meet you.",
    "はじめまして。",
    "반가워요.",
    "Hola, encantado.",
    "Olá, prazer.",
    "Привет, рады знакомству.",
)

@Composable
private fun StepWelcome(onRestore: () -> Unit) {
    // v2.x: 首屏重构 — 大 logo 单放(无底框),名字在下,问候语从 logo 处"展开"入场。
    // 不再有副标题与特性磁贴:首屏只留 logo / 名字 / 一句问候。
    var entered by remember { mutableStateOf(false) }
    var nameVisible by remember { mutableStateOf(false) }
    var greetingVisible by remember { mutableStateOf(false) }
    var greetingIndex by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        // 入场时序:logo → 名字 → 问候"展开";之后进入多语言轮播(2.6s/条)
        entered = true
        delay(260)
        nameVisible = true
        delay(390)
        greetingVisible = true
        while (true) {
            delay(2600)
            greetingIndex = (greetingIndex + 1) % WELCOME_GREETINGS.size
        }
    }

    val logoAlpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = MuseMotion.tween(700),
        label = "welcomeLogoAlpha",
    )
    val logoScale by animateFloatAsState(
        targetValue = if (entered) 1f else 0.86f,
        animationSpec = MuseMotion.tween(900),
        label = "welcomeLogoScale",
    )
    val nameAlpha by animateFloatAsState(
        targetValue = if (nameVisible) 1f else 0f,
        animationSpec = MuseMotion.tween(520),
        label = "welcomeNameAlpha",
    )
    val nameOffset by animateDpAsState(
        targetValue = if (nameVisible) 0.dp else 10.dp,
        animationSpec = MuseMotion.tween(560),
        label = "welcomeNameOffset",
    )
    val greetingAlpha by animateFloatAsState(
        targetValue = if (greetingVisible) 1f else 0f,
        animationSpec = MuseMotion.tween(560),
        label = "welcomeGreetingAlpha",
    )
    val greetingScale by animateFloatAsState(
        targetValue = if (greetingVisible) 1f else 0.5f,
        animationSpec = MuseMotion.tween(680, easing = MuseAnimation.EaseOutCubic),
        label = "welcomeGreetingScale",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MusePaddings.screen),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // 大 logo — 单放,不加底框
        Image(
            painter = painterResource(R.drawable.ic_muse_logo),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(176.dp)
                .graphicsLayer {
                    alpha = logoAlpha
                    scaleX = logoScale
                    scaleY = logoScale
                },
        )
        Spacer(modifier = Modifier.height(MusePaddings.sectionGap))
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineMedium.copy(
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .graphicsLayer { alpha = nameAlpha }
                .offset(y = nameOffset),
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        // 问候语:从 logo 方向"展开"出场(顶端为缩放原点),之后多语言轮播交叉淡入
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .graphicsLayer {
                    alpha = greetingAlpha
                    scaleX = greetingScale
                    scaleY = greetingScale
                    transformOrigin = TransformOrigin(0.5f, 0f)
                },
            contentAlignment = Alignment.Center,
        ) {
            Crossfade(
                targetState = greetingIndex,
                animationSpec = MuseMotion.tween(MuseAnimation.NORMAL_MS),
                // 用 Crossfade 而不是 AnimatedContent：后者默认带 SizeTransform，
                // 两条不同高度的问候语会同时参与布局并叠在同一位置，
                // 视觉上是两句话压在一起。Crossfade 只在同一槽位内做淡入淡出。
                label = "welcomeGreeting",
            ) { index ->
                Text(
                    text = WELCOME_GREETINGS[index],
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
            }
        }
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        MuseCapsuleButton(
            text = stringResource(R.string.onboarding_restore_from_backup),
            onClick = onRestore,
            variant = IosCapsuleButtonVariant.Secondary,
            fillWidth = false,
        )
    }
}

private data class FeatureItem(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val title: String,
    val description: String,
    /** 卡片点进去的去处:引导关掉后由宿主导航。 */
    val route: String,
)

// ── 步骤 1：语言 ────────────────────────────────────────────────
@Composable
private fun StepLanguage(selectedLanguage: String, onLanguageSelected: (String) -> Unit) {
    // 与 AppLocales.parse / values-* 一一对应的 7 种语言。原先列了 zh-TW 却没有繁体资源,
    // 选中它等于没选(映射返回 null,悄悄回落系统语言);而西/葡/俄已有全量文案却没进选项,
    // 用户在欢迎页问候轮播里看到自己的语言,到了设置语言这一步却选不到。
    val languages = AppLocales.Language.entries.map { it.code to stringResource(it.labelRes) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MusePaddings.screen),
    ) {
        Text(
            text = stringResource(R.string.onboarding_language_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.itemGap))
        // 「界面文字会用它，随时可改」已删：标题「先选个语言」+ 下面 8 个语言卡，
        // 说明的是同一件事。四个步骤原本都挂一句「随时可改」，那是同一句承诺说四遍。
        languages.forEach { (code, label) ->
            LanguageCard(
                label = label,
                selected = selectedLanguage == code,
                onClick = { onLanguageSelected(code) },
            )
            Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        }
    }
}

// ── 步骤 6：外观 ────────────────────────────────────────────────
@Composable
private fun StepTheme(selectedThemeId: String, onThemeSelected: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MusePaddings.screen),
    ) {
        Text(
            text = stringResource(R.string.onboarding_theme_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.itemGap))
        // 12 套主题网格（3 列 x 4 行）
        PresetThemes.chunked(3).forEach { rowThemes ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
            ) {
                rowThemes.forEach { theme ->
                    ThemeColorBlock(
                        theme = theme,
                        selected = selectedThemeId == theme.id,
                        onClick = { onThemeSelected(theme.id) },
                        modifier = Modifier.weight(1f),
                    )
                }
                // 不足 3 个时补齐占位，保持网格对齐
                repeat(3 - rowThemes.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
            Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        }
    }
}

@Composable
private fun LanguageCard(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val containerColor = MaterialTheme.colorScheme.surfaceContainer
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    }
    val borderWidth = if (selected) 1.5.dp else 1.dp
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        shape = MuseShapes.medium,
        color = containerColor,
        border = BorderStroke(borderWidth, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MusePaddings.cardInner),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (selected) {
                Icon(
                    imageVector = MuseIcons.circleCheck,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun ThemeColorBlock(
    theme: io.zer0.muse.ui.theme.PresetTheme,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
    }
    val borderWidth = if (selected) 1.5.dp else 1.dp
    val label = stringResource(theme.nameResId)
    Surface(
        modifier = modifier
            .heightIn(min = 72.dp)
            .clickable(onClick = onClick),
        shape = MuseShapes.semiLarge,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(borderWidth, borderColor),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = theme.lightScheme.primary,
                modifier = Modifier.size(28.dp),
            ) {}
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = if (selected) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ── 步骤 2：你的名字 ──────────────────────────────────────────
@Composable
private fun StepNames(userName: String, onUserNameChange: (String) -> Unit, agentName: String, onAgentNameChange: (String) -> Unit) {
    val keyboardController = LocalSoftwareKeyboardController.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MusePaddings.screen),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.onboarding_names_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.sectionGap))
        // v1.0.28: label 放到输入框上方,避免 OutlinedTextField 内部 label 的白色背景块
        Text(
            text = stringResource(R.string.onboarding_names_user_label),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.tightGap))
        MuseTextField(
            value = userName,
            onValueChange = onUserNameChange,
            // 提示语不再重复上方标签,改为给一个示例:用户看到的是"这里该填什么形态的内容"。
            placeholder = { Text(stringResource(R.string.onboarding_names_user_placeholder)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        Text(
            text = stringResource(R.string.onboarding_names_agent_label),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.tightGap))
        MuseTextField(
            value = agentName,
            onValueChange = onAgentNameChange,
            placeholder = { Text(stringResource(R.string.onboarding_names_agent_placeholder)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { keyboardController?.hide() }),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        Text(
            text = stringResource(R.string.onboarding_names_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ── 步骤 3：记忆 ────────────────────────────────────────────────
@Composable
private fun StepMemory(memoryEnabled: Boolean, onMemoryEnabledChange: (Boolean) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MusePaddings.screen),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.onboarding_memory_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        Text(
            text = stringResource(R.string.onboarding_memory_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(MusePaddings.itemGap))
        // 记忆开关卡片:标题 + 一行说明 + 右侧 Switch
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MuseShapes.semiLarge,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(MusePaddings.cardInner),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    // 记忆功能的图形统一为 brain(助手详情/数据管理/进程列表同一口径),不再借 atom。
                    imageVector = MuseIcons.brain,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.width(MusePaddings.iconPadding))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.onboarding_memory_switch_title),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(MusePaddings.tightGap))
                    Text(
                        text = stringResource(R.string.onboarding_memory_switch_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(MusePaddings.contentGap))
                MuseSwitch(
                    checked = memoryEnabled,
                    onCheckedChange = onMemoryEnabledChange,
                )
            }
        }
    }
}

// ── 步骤 4：配置供应商 ──────────────────────────────────────────
/** 引导页供应商预设列表的最大可视高度（约 5 行），超出后列表内部滚动。 */
private val ONBOARDING_PRESET_LIST_MAX_HEIGHT = 320.dp

/**
 * 把上游/内部错误翻译成用户能行动的一句话。
 *
 * 上游返回的原文（如 `HTTP 500 [server error]: Model ...`）留在日志里，
 * 界面上先给出「该去改什么」，再附一小段原始信息供求助时复制。
 */
private fun friendlyConnectError(raw: String, context: android.content.Context): String {
    val lower = raw.lowercase()
    // 规则表：按顺序匹配，命中即返回。
    // 用表而非长 when，避免单函数圈复杂度超标。
    val rules = listOf(
        listOf("401", "unauthorized", "invalid api key") to
            context.getString(R.string.onboarding_connect_error_unauthorized),
        listOf("403", "forbidden") to context.getString(R.string.onboarding_connect_error_forbidden),
        listOf("404", "model_not_found", "no such model") to
            context.getString(R.string.onboarding_connect_error_not_found),
        listOf("429", "rate limit") to context.getString(R.string.onboarding_connect_error_rate_limit),
        listOf("timeout", "timed out") to context.getString(R.string.onboarding_connect_error_timeout),
        listOf("500", "502", "503", "server error") to
            context.getString(R.string.onboarding_connect_error_server),
        listOf("no model") to context.getString(R.string.onboarding_connect_error_no_model),
    )
    val hit = rules.firstOrNull { (keys, _) -> keys.any { it in lower } }
    return hit?.second ?: raw
}

@Composable
private fun StepProviderConfig(
    presetProviders: PresetProviders,
    selectedPresetId: String,
    onPresetSelected: (String) -> Unit,
    apiKey: String,
    onApiKeyChange: (String) -> Unit,
    customBaseUrl: String,
    onCustomBaseUrlChange: (String) -> Unit,
    apiKeyVisible: Boolean,
    onToggleApiKeyVisible: () -> Unit,
    formEditable: Boolean,
    testStatus: TestStatus,
    onTestConnection: () -> Unit,
    onSkip: () -> Unit,
) {
    val isCustomSelected = selectedPresetId == "preset_custom_openai"
    val selectedPreset = presetProviders.all.firstOrNull { it.id == selectedPresetId }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MusePaddings.screen),
    ) {
        Text(
            text = stringResource(R.string.onboarding_provider_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        Text(
            text = stringResource(R.string.onboarding_provider_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(MusePaddings.itemGap))

        // 供应商选择列表（精选：海外/国产/中转各约 1/3 + 自定义）
        Text(
            text = stringResource(R.string.onboarding_provider_select_label),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        // 预设列表独立滚动并限高：此前 20+ 项平铺，把下方的 Key 输入框与
        // 「测试连接」按钮推到屏幕外，用户选完供应商却找不到继续的办法。
        // 底部渐隐提示「还有内容可滚」，避免最后一行被整齐切断成半张残缺卡片。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = ONBOARDING_PRESET_LIST_MAX_HEIGHT),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                presetProviders.onboardingPresets.forEach { preset ->
                    LanguageCard(
                        label = preset.displayName,
                        selected = selectedPresetId == preset.id,
                        enabled = formEditable,
                        onClick = { onPresetSelected(preset.id) },
                    )
                    Spacer(modifier = Modifier.height(MusePaddings.contentGap))
                }
            }
            // 底部渐隐遮罩：不拦截触摸，仅做视觉提示。
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(36.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.background.copy(alpha = 0f),
                                MaterialTheme.colorScheme.background,
                            ),
                        ),
                    ),
            )
        }

        // 自定义供应商：baseUrl 输入
        androidx.compose.animation.AnimatedVisibility(
            visible = isCustomSelected,
            enter = MuseMotion.expandFadeEnter(),
            exit = MuseMotion.expandFadeExit(),
        ) {
            Column {
                Text(
                    text = stringResource(R.string.onboarding_provider_custom_baseurl_label),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(MusePaddings.contentGap))
                MuseTextField(
                    value = customBaseUrl,
                    onValueChange = onCustomBaseUrlChange,
                    enabled = formEditable,
                    label = { Text(stringResource(R.string.onboarding_provider_custom_baseurl_input)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(MusePaddings.contentGap))
            }
        }

        // API Key 输入
        Text(
            text = stringResource(R.string.onboarding_provider_apikey_label),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        MuseTextField(
            value = apiKey,
            onValueChange = onApiKeyChange,
            enabled = formEditable,
            label = { Text(stringResource(R.string.onboarding_provider_apikey_input)) },
            singleLine = true,
            visualTransformation = if (apiKeyVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                MuseTactileButton(
                    icon = if (apiKeyVisible) {
                        MuseIcons.eyeOff
                    } else {
                        MuseIcons.eye
                    },
                    onClick = onToggleApiKeyVisible,
                    enabled = formEditable,
                    contentDescription = stringResource(
                        if (apiKeyVisible) {
                            R.string.onboarding_provider_apikey_hide
                        } else {
                            R.string.onboarding_provider_apikey_show
                        },
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(MusePaddings.itemGap))

        // 测试连接按钮（自定义供应商还需 baseUrl）
        // v1.0.18: allowMissingApiKey 供应商(如 SiliconFlow 免费)允许不填 key 测试连接
        val canTest = selectedPresetId.isNotBlank() &&
            (apiKey.isNotBlank() || selectedPreset?.allowMissingApiKey == true) &&
            (!isCustomSelected || customBaseUrl.isNotBlank())
        val checking = testStatus is TestStatus.Loading || testStatus is TestStatus.Saving
        val testEnabled = formEditable && canTest && !checking
        Surface(
            onClick = onTestConnection,
            enabled = testEnabled,
            shape = MuseShapes.pill,
            color = if (testEnabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
            },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                if (checking) {
                    MuseSpinner(
                        size = 20.dp,
                        color = MaterialTheme.colorScheme.surface,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.onboarding_provider_test_button),
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (testEnabled) {
                            MaterialTheme.colorScheme.surface
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        },
                    )
                }
            }
        }

        // 测试结果展示
        when (testStatus) {
            is TestStatus.Success -> {
                Spacer(modifier = Modifier.height(MusePaddings.contentGap))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = MuseIcons.circleCheck,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.width(MusePaddings.iconPadding))
                    Text(
                        text = pluralStringResource(
                            R.plurals.onboarding_provider_test_success,
                            testStatus.models.size,
                            testStatus.models.size,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                // v2.x: 能力匹配摘要 — 证明"拉取到的清单已经带上能力信息"(视觉/推理/工具)
                val visionCount = testStatus.models.count { it.supportsVisionInput() }
                val reasoningCount = testStatus.models.count { it.supportsReasoning() }
                val toolCount = testStatus.models.count { it.supportsToolCalling() }
                Spacer(modifier = Modifier.height(MusePaddings.tightGap))
                Text(
                    text = stringResource(R.string.onboarding_provider_caps, visionCount, reasoningCount, toolCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is TestStatus.Error -> {
                Spacer(modifier = Modifier.height(MusePaddings.contentGap))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = MuseIcons.alertCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Spacer(modifier = Modifier.width(MusePaddings.iconPadding))
                    Text(
                        text = testStatus.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            else -> {
                // 置灰的"下一步"必须说清为什么灰:此前用户只看到按钮点不动,
            }
        }

        Spacer(modifier = Modifier.height(MusePaddings.sectionGap))
        // 跳过配置
        MuseCapsuleButton(
            text = stringResource(
                if (testStatus is TestStatus.Success) {
                    R.string.onboarding_provider_keep_model
                } else {
                    R.string.onboarding_provider_skip
                },
            ),
            onClick = onSkip,
            enabled = formEditable,
            variant = IosCapsuleButtonVariant.Text,
            fillWidth = false,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

// ── 步骤 4：选择模型 ──────────────────────────────────────────
@Composable
private fun StepSelectModel(
    models: List<Model>,
    selectedModelId: String,
    onSelectModel: (String) -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    providerSkipped: Boolean,
) {
    if (providerSkipped || models.isEmpty()) {
        // 步骤 3 被跳过或无模型时，提示用户
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = MusePaddings.screen),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = stringResource(R.string.onboarding_model_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(MusePaddings.contentGap))
            Text(
                text = stringResource(R.string.onboarding_model_empty_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val filteredModels = remember(searchQuery, models) {
        if (searchQuery.isBlank()) {
            models
        } else {
            models.filter { model ->
                model.id.contains(searchQuery, ignoreCase = true) ||
                    model.name.contains(searchQuery, ignoreCase = true)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = MusePaddings.screen),
    ) {
        Text(
            text = stringResource(R.string.onboarding_model_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        MuseTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            label = { Text(stringResource(R.string.onboarding_model_search_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
        ) {
            items(filteredModels, key = { "${it.providerId}:${it.id}" }) { model ->
                ModelItem(
                    model = model,
                    selected = selectedModelId == model.id,
                    onClick = { onSelectModel(model.id) },
                )
            }
        }
    }
}

@Composable
private fun ModelItem(model: Model, selected: Boolean, onClick: () -> Unit) {
    val containerColor = MaterialTheme.colorScheme.surfaceContainer
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    }
    val borderWidth = if (selected) 1.5.dp else 1.dp
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = MuseShapes.medium,
        color = containerColor,
        border = BorderStroke(borderWidth, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MusePaddings.cardInner),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = model.name,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                // 拉取的模型清单里 name 常与 id 相同(自定义兼容端点尤其如此)，
                // 此时再画一行 id 只是把同一个字符串重复一遍，白占一行。
                if (model.name != model.id) {
                    Spacer(modifier = Modifier.height(MusePaddings.tightGap))
                    Text(
                        text = model.id,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.height(MusePaddings.tightGap))
                // v2.x: 能力徽章 — 与供应商编辑页同口径(复用同一组件)
                ModelAbilityChips(model = model)
            }
            if (selected) {
                Icon(
                    imageVector = MuseIcons.circleCheck,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

// ── 步骤 6：运行环境预装页 ──────────────────────────────────────────────

/**
 * 运行环境预装页（绑模型之后、收尾之前）。
 *
 * 只做说明与一个可选安装按钮：选「跳过」也不阻塞引导，直接用底部下一步继续。
 * 安装进度来自 [RuntimeInstallStatus]，与聊天安装卡和设置页同源。
 */
@Composable
private fun StepRuntime() {
    val context = LocalContext.current
    val state by RuntimeInstallStatus.state.collectAsStateWithLifecycle()
    val progress by RuntimeInstallStatus.progress.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { RuntimeInstallStatus.refresh(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MusePaddings.screen),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.size(80.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = MuseIcons.terminal,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(36.dp),
                )
            }
        }
        Spacer(modifier = Modifier.height(MusePaddings.sectionGap))
        Text(
            text = stringResource(R.string.runtime_card_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        Text(
            text = stringResource(R.string.runtime_card_desc),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MusePaddings.sectionGap))
        when {
            state is RuntimeState.Ready -> Text(
                text = stringResource(R.string.runtime_notif_done),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            progress != null -> Text(
                text = stringResource(R.string.runtime_notif_installing),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> MuseCapsuleButton(
                text = stringResource(R.string.runtime_card_install),
                onClick = { RuntimeInstallService.start(context) },
                variant = IosCapsuleButtonVariant.Secondary,
                fillWidth = false,
            )
        }
    }
}

// ── 步骤 7：完成页 ──────────────────────────────────────────────
@Composable
private fun StepComplete(onOpenSection: (String) -> Unit) {
    val tutorials = listOf(
        FeatureItem(
            MuseIcons.chat,
            stringResource(R.string.onboarding_tutorial_chat_title),
            stringResource(R.string.onboarding_tutorial_chat_desc),
            route = "chat",
        ),
        FeatureItem(
            MuseIcons.user,
            stringResource(R.string.onboarding_tutorial_assistant_title),
            stringResource(R.string.onboarding_tutorial_assistant_desc),
            route = "assistants",
        ),
        FeatureItem(
            MuseIcons.wrench,
            stringResource(R.string.onboarding_tutorial_tools_title),
            stringResource(R.string.onboarding_tutorial_tools_desc),
            route = "tools",
        ),
        FeatureItem(
            MuseIcons.cloudUpload,
            stringResource(R.string.onboarding_tutorial_backup_title),
            stringResource(R.string.onboarding_tutorial_backup_desc),
            route = "backup",
        ),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MusePaddings.screen),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // 完成图标:使用默认助手头像
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.size(80.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.default_assistant_avatar),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(modifier = Modifier.height(MusePaddings.sectionGap))
        Text(
            text = stringResource(R.string.onboarding_complete_title),
            style = MaterialTheme.typography.headlineMedium.copy(
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MusePaddings.contentGap))
        Text(
            text = stringResource(R.string.onboarding_complete_subtitle),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MusePaddings.sectionGap))
        tutorials.forEach { item ->
            TutorialCard(item = item, onClick = { onOpenSection(item.route) })
            Spacer(modifier = Modifier.height(MusePaddings.itemGap))
        }
        MuseCapsuleButton(
            text = stringResource(R.string.onboarding_restore_from_backup),
            onClick = { onOpenSection("backup") },
            variant = IosCapsuleButtonVariant.Secondary,
            fillWidth = false,
        )
    }
}

@Composable
private fun TutorialCard(item: FeatureItem, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MuseShapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
        ),
    ) {
        Row(
            modifier = Modifier.padding(MusePaddings.cardInner),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(MusePaddings.cardInner.calculateTopPadding()))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(MusePaddings.tightGap))
                Text(
                    text = item.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// / ── 底部按钮 ──────────────────────────────────────────────────

@Composable
private fun BottomButtons(
    currentPage: Int,
    enabled: Boolean,
    canGoNext: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onComplete: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        when (currentPage) {
            // 步骤 0：只有"开始设置"按钮（居中）
            0 -> {
                MuseCapsuleButton(
                    text = stringResource(R.string.onboarding_button_start),
                    onClick = onNext,
                    enabled = enabled,
                    variant = IosCapsuleButtonVariant.Primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(MusePaddings.screen),
                )
            }
            // 步骤 9：只有"开始使用"按钮（居中）
            9 -> {
                // v2.0 修复: Surface 内部为 Box,两个按钮直接并列会叠画导致文字重叠 —
                // 改为垂直排列(主按钮在上、游客入口在下)。
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    MuseCapsuleButton(
                        text = stringResource(R.string.onboarding_button_finish),
                        onClick = onComplete,
                        enabled = enabled,
                        variant = IosCapsuleButtonVariant.Primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MusePaddings.screen)
                            .padding(top = MusePaddings.screen),
                    )
                }
            }
            // 步骤 1-6：左边"上一步"，右边"下一步"
            else -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(MusePaddings.screen),
                    horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                ) {
                    MuseCapsuleButton(
                        text = stringResource(R.string.onboarding_button_previous),
                        leadingIcon = MuseIcons.arrowLeft,
                        onClick = onPrevious,
                        enabled = enabled,
                        variant = IosCapsuleButtonVariant.Secondary,
                        modifier = Modifier.weight(1f),
                    )
                    MuseCapsuleButton(
                        text = stringResource(R.string.onboarding_button_next),
                        trailingIcon = MuseIcons.arrowRight,
                        onClick = onNext,
                        enabled = enabled && canGoNext,
                        variant = IosCapsuleButtonVariant.Primary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private suspend fun saveNames(
    settings: SettingsRepository,
    assistantRepo: AssistantRepository,
    userName: String,
    agentName: String,
) {
    if (userName.isNotBlank()) settings.mockLogin(userName)
    val defaultAssistant = assistantRepo.getById("default")
    if (defaultAssistant != null && agentName.isNotBlank() && agentName != defaultAssistant.name) {
        assistantRepo.upsert(defaultAssistant.copy(name = agentName))
    }
    val profile = settings.getUserProfile()
    settings.saveUserProfile(
        profile.copy(
            userNickName = userName.ifBlank { profile.userNickName },
            assistantName = agentName.ifBlank { profile.assistantName },
        ),
    )
}
