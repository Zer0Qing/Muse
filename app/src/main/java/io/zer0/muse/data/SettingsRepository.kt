package io.zer0.muse.data

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.zer0.ai.ProviderConfigStore
import io.zer0.ai.core.Model
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderSpecMerger
import io.zer0.ai.registry.ModelRegistry
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.asr.AsrConfig
import io.zer0.muse.backup.CloudBackupConfig
import io.zer0.muse.data.audit.AuditLogger
import io.zer0.muse.data.preset.ModelCatalogStore
import io.zer0.muse.data.preset.PresetProviders
import io.zer0.muse.data.preset.SiliconFlowFreeModels
import io.zer0.muse.data.prompttemplate.PromptTemplate
import io.zer0.muse.data.routing.UtilityModelBinding
import io.zer0.muse.rag.RagConfig
import io.zer0.muse.tools.SessionPermissionMode
import io.zer0.muse.ui.theme.BaseThemeMode
import io.zer0.muse.ui.theme.CustomTheme
import io.zer0.muse.ui.theme.SolarSchedule
import io.zer0.muse.ui.theme.ThemeDecision
import io.zer0.muse.ui.theme.ThemeDecisionCalculator
import io.zer0.muse.ui.theme.toSolarScheduleOrNull
import io.zer0.muse.util.GlobalCoroutineExceptionHandler
import io.zer0.muse.web.WebSearchConfig
import io.zer0.muse.web.WebServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** 最近一次成功生成的每日助手总结,供首页问候语复用。 */
data class DailySummarySnapshot(
    val date: String,
    val text: String,
)

/** 派生配置流去重：DataStore.data 只对整份 Preferences 去重，map 后各自去重以抑制无关 key 触发的相同值重复发射。 */
private fun <T> Flow<Preferences>.mapDistinct(transform: suspend (Preferences) -> T): Flow<T> = map(transform).distinctUntilChanged()

/**
 * 应用全局配置仓库 — 基于 Jetpack DataStore (Preferences)。
 *
 * 职责:
 *  - Provider 列表 / 活跃 Provider / 模型 / API Key 的持久化
 *  - Assistant 配置 / 用户画像的存取(具体实体走 Room,这里只存激活态等)
 *  - 主题模式 / 字号 / keepAwake / autoLaunch 等外观与行为开关
 *  - 主动消息配置(开关 + 间隔 + 上次触发时间)
 *  - WebServer 配置 / Web 搜索配置 / ASR 配置 / 媒体配置 / 代理配置
 *  - 账户状态(登录态 / 游客模式)
 *  - 首次引导是否已展示
 *  - MCP OAuth token 存储(按 serverId)
 *
 * 同时实现 [ProviderConfigStore] 接口,供 ai 模块的 ChatService/ImageService 注入。
 *
 * 缓存策略:hot path 字段用 AtomicBoolean 缓存(如 memoryEnabled),避免每次都走 DataStore。
 */
class SettingsRepository(
    private val appContext: Context,
    /** P2-4: 审计日志记录器,用于记录关键用户操作(如删除 Provider)。 */
    private val auditLogger: AuditLogger,
    /** 模型能力目录；可选以保持纯数据层测试和旧调用方兼容。 */
    private val modelCatalogStore: ModelCatalogStore? = null,
) : ProviderConfigStore {
    /** P2-2: 外观/主题子仓库(共用 muse_settings DataStore)。 */
    val appearance = AppearanceSettingsStore(appContext)

    /** P2-2: 应用级设置子仓库(语言等)。 */
    val appSettings = AppSettingsStore(appContext)

    /** P2-2: 安全/行为开关子仓库。 */
    val security = SecuritySettingsStore(appContext)

    /** P2-2: 聊天行为设置子仓库。 */
    val chatSettings = ChatSettingsStore(appContext)

    private val store get() = appContext.museSettingsDataStore
    private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + GlobalCoroutineExceptionHandler)

    /**
     * 启动期一次性写盘任务（顺序执行）。
     *
     * 暴露出来不是给生产代码用的，而是让**测试能确定性地等它跑完**：
     * 不然任何对配置快照的断言都在和它赛跑，症状就是"偶发挂一条、单跑必过"。
     */
    @Volatile
    var startupJob: Job? = null
        private set

    /** 等启动期写盘全部落定（测试用；已被取消或从未启动时立即返回）。 */
    suspend fun awaitStartupWork() {
        startupJob?.join()
    }
    private val memoryEnabledCache = AtomicBoolean(true)

    // M-SR5: 防止 migrateLegacyProviderIfNeeded 在并发首调时重复执行(读旧 JSON + addProvider + remove 之间存在竞态)
    private val migrationDone = AtomicBoolean(false)

    /** v1.0.51: 防止 memory backfill 迁移在并发首调时重复执行(读标志位 + 跑 backfill + 写标志位之间存在竞态)。 */
    private val memoryBackfillMigrationDone = AtomicBoolean(false)

    /** v2.x: 防止辅助模型旧键绑定迁移重复执行。 */
    private val utilityBindingMigrationDone = AtomicBoolean(false)

    /**
     * v1.0.7: 内置供应商规格声明。
     * lazy 初始化,供 [providersFlow] 合并 spec 默认模型 + 用户 overlay。
     */
    private val presetProviders by lazy { PresetProviders(appContext, modelCatalogStore) }

    /**
     * v0.32: 当前 MemoryConfig 的内存缓存(供 MemoryTicker 的 getConfig 闭包同步读取)。
     *
     * MemoryConfig 是用户在设置页可实时调整的(写入 DataStore),但调度器每次 tick /
     * 每轮对话都要读它,不适合每次都跑 suspend 的 [getMemoryConfig]。这里仿照
     * [memoryEnabledCache] 的模式:后台协程订阅 [memoryConfigFlow],把最新值落到
     * 这个 @Volatile 字段;MemoryTicker 用 `getConfig = { settings.memoryConfigCache }`
     * 即可零阻塞拿到当前配置。
     */
    @Volatile
    var memoryConfigCache: io.zer0.memory.ticker.MemoryConfig = io.zer0.memory.ticker.MemoryConfig()

    /**
     * v2.6.2: 记忆星座配置的内存缓存（供补边层同步读 LLM 深化开关）。
     * 仿照 [memoryConfigCache] 模式：init 时订阅 flow 落缓存。
     */
    @Volatile
    var memoryGraphConfigCache: io.zer0.muse.data.MemoryGraphConfig = io.zer0.muse.data.MemoryGraphConfig()
        private set

    /**
     * v0.32: 当前 ExperimentsConfig 的内存缓存(供 SystemPromptAssembler / ChatViewModel 等
     * 同步读取实验性开关)。
     *
     * 仿照 [memoryConfigCache] 模式:后台协程订阅 [experimentsFlow],把最新值落到这个
     * @Volatile 字段;调用方(`getExperiments = { settings.experimentsCache }`)零阻塞读取。
     *
     * 副作用:当 [ExperimentsConfig.longMemoryCompression] = true 时,会让 [memoryConfigCache]
     * 的 compileThreshold 降到 3.0(更激进编译)。两个缓存通过 combine 流联动更新,
     * 保证用户切换开关后立即生效。
     */
    @Volatile
    var experimentsCache: ExperimentsConfig = ExperimentsConfig()
        private set

    /**
     * v1.25: 当前 MultiAgentConfig 的内存缓存,供 SystemPromptAssembler 零阻塞读取。
     */
    @Volatile
    var multiAgentConfigCache: MultiAgentConfig = MultiAgentConfig()
        private set

    /**
     * v1.98: 当前经验库开关的内存缓存,供 SystemPromptAssembler 零阻塞读取。
     * 仿照 [experimentsCache] 模式:后台协程订阅 [experienceEnabledFlow],把最新值落到 @Volatile 字段。
     */
    @Volatile
    var experienceEnabledCache: Boolean = false
        private set

    /**
     * v1.116: 表情包开关与发送概率的内存缓存,供 ChatViewModel 零阻塞读取。
     * 仿照 [experimentsCache] 模式:后台协程订阅对应 Flow,把最新值落到 @Volatile 字段。
     * ChatViewModel 在构造 tools 列表时读取这两个缓存,按概率决定是否向 LLM 暴露 sticker 工具。
     */
    @Volatile
    var stickerEnabledCache: Boolean = false
        private set

    @Volatile
    var stickerSendProbabilityCache: Int = 30
        private set

    /**
     * v2.x: 表情包发送频率档位缓存(occasionally/normal/frequent)。
     * 标记链路下由 SystemPromptAssembler 读取,生成"使用频率"提示。
     */
    @Volatile
    var stickerFrequencyCache: String = STICKER_FREQ_NORMAL
        private set

    /** v2.x: 会话内存缓存上限(高级设置,默认 5;范围 2..12)。 */
    @Volatile
    var sessionCacheSizeCache: Int = 5
        private set

    /**
     * PII Guard 开关的内存缓存,供 ChatViewModel 在发送消息前零阻塞读取。
     * 仿照 [stickerEnabledCache] 模式:后台协程订阅 [piiGuardEnabledFlow],把最新值落到 @Volatile 字段。
     * 默认 true(开启),用户在"数据与隐私"设置页可关闭。
     */
    @Volatile
    var piiGuardEnabledCache: Boolean = true
        private set

    /**
     * ANR 检测开关的内存缓存,供 AnrWatcher 零阻塞同步读取。
     * 仿照 [piiGuardEnabledCache] 模式:后台协程订阅 [anrDetectionFlow] 落缓存,默认 true。
     */
    @Volatile
    var anrDetectionCache: Boolean = true
        private set

    /**
     * v1.39: 当前 ProxyConfig 的内存缓存,供 AppKoinModule 创建 OkHttpClient 时零阻塞读取。
     *
     * 仿照 [memoryConfigCache] 模式:init 时后台协程订阅 [proxyConfigFlow] 落缓存。
     * 缓存未就绪时返回默认 [ProxyConfig](无代理),用户改完代理设置后下次创建 client 生效。
     * 这消除了 AppKoinModule 中的 2 处 `runBlocking`(主线程 ANR 根因)。
     */
    @Volatile
    var proxyConfigCache: ProxyConfig = ProxyConfig()
        private set

    /**
     * v1.74: 从 DataStore 原始 JSON 解析配置,解析失败时记录日志(不再静默吞异常)。
     *
     * 消除 13+ 处 `prefs[KEY]?.let { runCatching { decodeFromString(...) }.getOrNull() } ?: default`
     * 重复样板。当持久化数据因 schema 变更或损坏解析失败时,Logger.w 留下诊断线索,
     * 避免用户感到"配置突然丢了"却无任何日志可查。
     *
     * @param raw DataStore 中的原始 JSON 字符串(null 表示未设置)
     * @param serializer 对应类型的序列化器
     * @param keyName 配置项名称(仅用于日志标识)
     * @return 解析成功返回配置对象,raw 为 null 或解析失败返回 null
     */
    private fun <T> decodePrefsOrNull(raw: String?, serializer: KSerializer<T>, keyName: String): T? {
        if (raw == null) return null
        return runCatching { AppJson.decodeFromString(serializer, raw) }.getOrElse {
            Logger.w("SettingsRepository", "$keyName 解析失败,回退默认值", it)
            null
        }
    }

    // ── Flows (必须在 init 块之前声明,Kotlin 按声明顺序初始化;
    // 否则 init 里启动的协程异步访问 providersFlow 时会是 null) ──
    val providersFlow: Flow<List<ProviderConfig>> =
        store.data.mapDistinct { prefs ->
            // v1.53-A2: 读取后解密 apiKey(旧明文数据透传,加密数据解密)
            val raw = prefs[KEY_PROVIDERS]?.let { json -> decodeProviders(json) } ?: emptyList()
            // v1.0.7: 三层合并 — specId 非空时,把 spec 默认模型列表与用户 overlay 合并
            raw.map { config ->
                // 免费额度上游从 SiliconFlow 迁到 agnes 网关：老配置里存的是旧域名与旧模型，
                // 只改代码不动数据，这些用户会一直拿着旧地址打不通。
                // 判定不再依赖具体模型 id（模型会随平台变动），只认「可空 key + 旧免费域名 + 免费字样」。
                val isLegacyFreeProvider =
                    config.allowMissingApiKey &&
                        config.baseUrl.contains("siliconflow.cn", ignoreCase = true) &&
                        (
                            config.displayName.contains("免费", ignoreCase = true) ||
                                config.displayName.contains("free", ignoreCase = true)
                            )
                val isFreeSlot =
                    config.id == SiliconFlowFreeModels.PROVIDER_ID ||
                        config.id in io.zer0.ai.core.FreeModelConfig.LEGACY_FREE_PROVIDER_IDS ||
                        isLegacyFreeProvider
                val internalized =
                    if (isFreeSlot) {
                        config.copy(
                            displayName = appContext.getString(R.string.preset_siliconflow_free),
                            baseUrl = SiliconFlowFreeModels.BASE_URL,
                            models = SiliconFlowFreeModels.MODELS,
                            allowMissingApiKey = true,
                            hiddenFromSettings = true,
                        )
                    } else {
                        config
                    }
                val enriched = enrichWithSpecDefaults(internalized)
                // 用户模型目录先合并进 Provider，
                // 再由统一能力注册表增强，保证设置页、模型选择器和实际请求看到同一份元数据。
                // v2.6.0: 目录 providerId 映射 —— 预设 specId 与云端目录 key 不完全一致时
                // 需要转换，否则目录层（如 Codex 的最新模型）匹配不到、只显示预设硬编码的旧清单。
                val rawSpecId = enriched.specId ?: enriched.id.removePrefix("preset_")
                val catalogProviderId = io.zer0.muse.data.preset.CatalogProviderIds.toCatalogId(rawSpecId)
                val projectedModels =
                    modelCatalogStore?.mergeIntoModels(
                        providerId = catalogProviderId,
                        models = enriched.models,
                        runtimeProviderId = enriched.id,
                    ) ?: enriched.models
                enriched.copy(models = projectedModels.map(ModelRegistry::enhanceModel))
            }
        }.catch {
            // M-SR3: 上游异常(DataStore IO / 解密失败)不应让 Flow 永久失效,回退空列表并记日志
            Logger.w("SettingsRepository", "providersFlow 异常,回退空列表", it)
            emit(emptyList())
        }
    val activeProviderIdFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_ACTIVE_PROVIDER_ID] }
    val providerConfigFlow: Flow<ProviderConfig?> =
        store.data.mapDistinct { activeProviderFromPrefs(it) }
            .catch {
                // M-SR3: 上游异常回退 null,避免 UI 持续崩溃
                Logger.w("SettingsRepository", "providerConfigFlow 异常,回退 null", it)
                emit(null)
            }
    val selectedModelIdFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_SELECTED_MODEL] }

    /** 当前会话的模型覆盖，键为 sessionId；不参与全局默认模型设置。 */
    private val sessionModelOverrideSerializer = MapSerializer(String.serializer(), String.serializer())
    val sessionModelOverridesFlow: Flow<Map<String, String>> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(
                prefs[KEY_SESSION_MODEL_OVERRIDES],
                sessionModelOverrideSerializer,
                "SessionModelOverrides",
            ) ?: emptyMap()
        }

    /** 当前会话的 Provider 覆盖，和模型覆盖一起保证聊天页切换不污染全局默认。 */
    val sessionProviderOverridesFlow: Flow<Map<String, String>> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(
                prefs[KEY_SESSION_PROVIDER_OVERRIDES],
                sessionModelOverrideSerializer,
                "SessionProviderOverrides",
            ) ?: emptyMap()
        }

    /** v1.60-A: 工具模型 id(用于工具调用轮次的轻量模型,null 表示沿用主对话模型)。 */
    val toolModelIdFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_TOOL_MODEL_ID] }

    /**
     * v2.0: 子代理模型 id（已废弃）。
     *
     * v2.6.7 fix (AUDIT F19): 子代理模型已改走 `UtilityModelRouter.resolve(UtilityTier.LARGE)`
     * （见 `SubagentRunner.resolveSubagentModel`）。本 Flow 全仓**无读取者**，
     * 仅剩 `ProviderReferenceCleanup` 与删 Provider 清理路径在搬值 ——
     * 保留只为兼容旧备份里的 key 与清理逻辑，不要在新代码里使用。
     */
    @Deprecated("子代理模型已改走 UtilityTier.LARGE，本 Flow 无读取者")
    val subagentModelIdFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_SUBAGENT_MODEL_ID] }

    /**
     * v2.x: 小工具模型绑定(辅助任务档位路由,带 provider;优先于旧 [toolModelIdFlow])。
     * 用于标题生成、轻量分类、意图路由、封面 prompt、渠道摘要等短任务。
     */
    val utilityModelBindingFlow: Flow<UtilityModelBinding?> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_UTILITY_MODEL_BINDING], UtilityModelBinding.serializer(), "UtilityModelBinding")
        }

    /** v2.x: 大工具模型绑定(压缩/记忆提取/活动摘要/任务拆解/子代理;留空级联复用 [utilityModelBindingFlow])。 */
    val utilityLargeModelBindingFlow: Flow<UtilityModelBinding?> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_UTILITY_LARGE_MODEL_BINDING], UtilityModelBinding.serializer(), "UtilityLargeModelBinding")
        }

    /**
     * 压缩模型 id(用于 ConversationCompressor 的分块并行摘要压缩)。
     * null 表示沿用当前主对话模型([selectedModelIdFlow] / 激活 Provider 首个模型)。
     * 用户可在此设置一个便宜的模型(如 SiliconFlow 免费模型)专做摘要压缩,避免主模型阻塞。
     */
    val compressModelIdFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_COMPRESS_MODEL_ID] }

    /**
     * v1.0.52: 自定义压缩 prompt(用户可覆盖默认压缩指令)。
     * null 或空串表示用 ConversationCompressor 内置默认 prompt。
     * 用户可在设置中覆盖,实现自定义压缩风格(如更简短/更详细/特定格式)。
     */
    val customCompressPromptFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_CUSTOM_COMPRESS_PROMPT] }

    /**
     * v1.0.52: 自定义对话命名 prompt(用户可覆盖默认命名指令)。
     * null 或空串表示用 ChatViewModel.autoTitleSession 内置默认 prompt。
     * 用户可在设置中覆盖,实现自定义命名风格(如英文标题/带日期/带前缀)。
     */
    val customTitlePromptFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_CUSTOM_TITLE_PROMPT] }

    /** v1.0.47: Token 估算开关(默认关闭,用户显式开启以避免性能开销)。 */
    val tokenEstimateEnabledFlow: Flow<Boolean> get() = chatSettings.tokenEstimateEnabledFlow

    /** v1.0.47 P5-2: 长文本粘贴转文件开关(默认开启,粘贴超阈值文本时提示转为 txt 附件)。 */
    val pasteAsFileEnabledFlow: Flow<Boolean> get() = chatSettings.pasteAsFileEnabledFlow

    /** v1.0.47 P5-2: 长文本粘贴转文件阈值(字符数,超过则提示转文件)。 */
    val pasteAsFileThresholdFlow: Flow<Int> get() = chatSettings.pasteAsFileThresholdFlow

    /** P1-4: 楼层式上下文限制开关(以 USER 消息为楼层,保留最近 N 层完整对话)。 */
    val floorLimiterEnabledFlow: Flow<Boolean> get() = chatSettings.floorLimiterEnabledFlow

    /** P1-4: 楼层式上下文限制楼层数(8/16/32,默认 16)。 */
    val floorLimitFlow: Flow<Int> get() = chatSettings.floorLimitFlow

    /** v2.x: 工具轮次上限(0=无限制;1..N 为用户设定值)。 */
    val toolLoopMaxRoundsFlow: Flow<Int> get() = chatSettings.toolLoopMaxRoundsFlow

    /** C3: 最近浏览会话 id 列表(最近优先,去重置顶,最多 10 条,误退可快速找回)。 */
    val recentSessionsFlow: Flow<List<String>> get() = chatSettings.recentSessionsFlow
    val memoryEnabledFlow: Flow<Boolean> = store.data.mapDistinct { prefs -> prefs[KEY_MEMORY_ENABLED] ?: true }

    /** v1.0.51: 存量记忆迁移是否已完成(升级后首次启动补跑历史 session 摘要)。 */
    val memoryBackfillMigrationDoneFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs -> prefs[KEY_MEMORY_MIGRATION_V1_0_51_DONE] ?: false }

    /**
     * v1.0.52 P2-2: 当前选中的记忆空间 id(默认 "default")。
     * 用户在记忆页切换 Space 时写入,MemoryViewModel 读取后按 spaceId 过滤事实列表。
     */
    val currentSpaceIdFlow: Flow<String> = store.data.mapDistinct { prefs -> prefs[KEY_CURRENT_SPACE_ID] ?: "default" }
    val themeModeFlow: Flow<String> get() = appearance.themeModeFlow
    val baseThemeModeFlow: Flow<BaseThemeMode> get() = appearance.baseThemeModeFlow

    /** H5: 高对比主题开关(增强前景/背景对比,面向弱视用户)。 */
    val highContrastFlow: Flow<Boolean> get() = appearance.highContrastFlow

    /** v2.5.0: 液态玻璃模式(off/water/frost)与强度(0..100)。 */
    val liquidGlassModeFlow: Flow<String> get() = appearance.liquidGlassModeFlow
    val liquidGlassStrengthFlow: Flow<Int> get() = appearance.liquidGlassStrengthFlow

    /** v1.60-C: 应用界面语言(system=跟随系统 / zh=中文 / en=英文 / ja=日语 / ko=韩语 / ru=俄语)。 */
    val languageFlow: Flow<String> get() = appSettings.languageFlow
    val themeIdFlow: Flow<String> get() = appearance.themeIdFlow

    /** 深色模式独立主题 id(空字符串表示跟随亮色主题的暗色版)。 */
    val darkThemeIdFlow: Flow<String> get() = appearance.darkThemeIdFlow

    /** 主题定时切换配置。 */
    val themeScheduleFlow: Flow<ThemeScheduleConfig> get() = appearance.themeScheduleFlow
    val themeScheduleDiagnosticFlow: Flow<String?> get() = appearance.themeScheduleDiagnosticFlow

    /** Effective theme decisions use the saved base mode without mutating it. */
    fun themeDecisionFlow(
        systemIsDark: Flow<Boolean>,
        nowMillis: Flow<Long>,
        solarSchedule: Flow<SolarSchedule?>,
        zoneId: () -> ZoneId = ZoneId::systemDefault,
    ): Flow<ThemeDecision> = combine(
        baseThemeModeFlow,
        themeScheduleFlow,
        systemIsDark,
        nowMillis,
        solarSchedule,
    ) { baseMode, schedule, systemDark, now, solar ->
        ThemeDecisionCalculator.evaluate(
            baseMode = baseMode,
            autoPolicy = schedule.autoPolicy,
            schedule = schedule,
            now = Instant.ofEpochMilli(now),
            systemIsDark = systemDark,
            solar = solar ?: schedule.solarCache?.toSolarScheduleOrNull(),
            zoneId = zoneId(),
        )
    }

    /** v1.65: Material You 动态取色开关(Android 12+)。 */
    val dynamicColorFlow: Flow<Boolean> get() = appearance.dynamicColorFlow

    /**
     * v1.97 gap7: 用户自定义主题列表 — 基于种子色生成 ColorScheme。
     *
     * 持久化为 JSON 数组,首次安装时返回空列表(未创建任何自定义主题)。
     * 解析失败时回退空列表,避免单个主题损坏导致 Flow 永久失效。
     */
    val customThemesFlow: Flow<List<CustomTheme>> get() = appearance.customThemesFlow

    val fontSizeScaleFlow: Flow<String> get() = appearance.fontSizeScaleFlow

    /** E2: 自定义正文字体文件路径(filesDir/fonts/ 下);null 表示系统默认。 */
    val customFontPathFlow: Flow<String?> get() = appearance.customFontPathFlow

    /** v1.95: 启动默认页(0=任务, 1=Agent, 2=群聊)。 */
    val defaultHomePageFlow: Flow<Int> get() = appearance.defaultHomePageFlow
    val homeLayoutModeFlow: Flow<HomeLayoutMode> get() = appearance.homeLayoutModeFlow
    val onboardingShownFlow: Flow<Boolean> get() = appearance.onboardingShownFlow

    // v1.95: 系统语音识别首次提示是否已展示(仅首次使用时弹提示,后续直接调起 Intent)
    val asrTipShownFlow: Flow<Boolean> get() = appearance.asrTipShownFlow

    // v1.95: 表情包库开关(默认关闭);开启后模型可在回复时发送表情包
    val stickerEnabledFlow: Flow<Boolean> = store.data.mapDistinct { prefs -> prefs[KEY_STICKER_ENABLED] ?: false }

    // v1.95: 表情包发送概率(0-100,默认 30);模型每次回复时有此概率调用 send_sticker
    val stickerSendProbabilityFlow: Flow<Int> = store.data.mapDistinct { prefs -> prefs[KEY_STICKER_SEND_PROBABILITY] ?: 30 }

    // v2.x: 表情包发送频率档位(occasionally/normal/frequent,默认 normal);标记链路 system prompt 注入用
    val stickerFrequencyFlow: Flow<String> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_STICKER_FREQUENCY] ?: STICKER_FREQ_NORMAL
        }

    // v2.x: 会话内存缓存上限(高级,默认 5;2..12)
    val sessionCacheSizeFlow: Flow<Int> = store.data.mapDistinct { prefs -> prefs[KEY_SESSION_CACHE_SIZE] ?: 5 }

    // v1.135: 调用 WebSearchConfig.decrypted() 统一解密 apiKey + apiKeys,并同步旧版单 key 到 apiKeys 映射
    val webSearchConfigFlow: Flow<WebSearchConfig> =
        store.data.mapDistinct { prefs ->
            val config =
                decodePrefsOrNull(
                    prefs[KEY_WEB_SEARCH_CONFIG],
                    WebSearchConfig.serializer(),
                    "WebSearchConfig",
                )?.decrypted() ?: WebSearchConfig()
            // 策略迁移（顺序执行，幂等）：
            //  v1 时代旧配置无版本号,可能保存旧默认预算 2;
            //  v2:预算放开 —— 历史上默认被夹在 5(且 Koin 侧 coerceIn(1,5)),
            //   导致模型“搜不上”。未到 v2 的配置一律提升到新默认 50(用户可再调)。
            //  v3:旧的单 key / 单 endpoint / 每家一把 key 归并为 providerEntries。
            //   必须显式迁移,不能依赖 AppJson 的宽容解码 —— 那只会给新字段默认值,
            //   旧值会静默留在旧字段里,用户升级后 Key 与自定义端点凭空消失。
            val withBudget = if (config.policyVersion < 2) {
                config.copy(maxSearchesPerTurn = 50, policyVersion = 2)
            } else {
                config
            }
            WebSearchConfig.migrateToV3(withBudget)
        }.catch {
            // M-SR3: 解密/解析异常回退默认值,避免 Flow 永久失效
            Logger.w("SettingsRepository", "webSearchConfigFlow 异常,回退默认值", it)
            emit(WebSearchConfig())
        }

    // H-SR2: CloudBackupConfig 含 s3SecretKey / webdavPassword 等敏感凭据,读写均走 SecureKeyStore
    val cloudBackupConfigFlow: Flow<CloudBackupConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_CLOUD_BACKUP_CONFIG], CloudBackupConfig.serializer(), "CloudBackupConfig")
                ?.decrypted()
                ?: CloudBackupConfig()
        }.catch {
            Logger.w("SettingsRepository", "cloudBackupConfigFlow 异常,回退默认值", it)
            emit(CloudBackupConfig())
        }

    // ── v1.132: 云备份细粒度配置流(供 CloudBackupPage 表单双向绑定) ──
    // H8: WebServerConfig 含 password/pin 敏感凭据,读写均走 SecureKeyStore
    val webServerConfigFlow: Flow<WebServerConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_WEB_SERVER_CONFIG], WebServerConfig.serializer(), "WebServerConfig")
                ?.decrypted()
                ?: WebServerConfig()
        }
    val asrConfigFlow: Flow<AsrConfig> =
        store.data.mapDistinct {
                prefs ->
            decodePrefsOrNull(prefs[KEY_ASR_CONFIG], AsrConfig.serializer(), "AsrConfig")?.let {
                    c ->
                c.copy(apiKey = SecureKeyStore.decrypt(c.apiKey))
            } ?: AsrConfig()
        }
            .catch {
                Logger.w("SettingsRepository", "asrConfigFlow 异常,回退默认值", it)
                emit(AsrConfig())
            }

    /** v1.54: RAG 配置(embedding 来源 + 检索参数)。 */
    val ragConfigFlow: Flow<RagConfig> =
        store.data.mapDistinct { prefs ->
            // 读路径只解码、不改写配置。v1.0.53 的旧用户迁移已收敛到
            // migrateRagEmbeddingSourceIfNeeded()(启动时一次性执行);在此改写会导致
            // 用户选了「本地关键词」后每次读取都被抬回 CLOUD。
            decodePrefsOrNull(prefs[KEY_RAG_CONFIG], RagConfig.serializer(), "RagConfig") ?: RagConfig()
        }

    // H-SR2: MCP 静态 token 与飞书 App ID/App Secret 均走 SecureKeyStore。
    val mcpServersFlow: Flow<List<io.zer0.muse.mcp.McpServerConfig>> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_MCP_SERVERS], ListSerializer(io.zer0.muse.mcp.McpServerConfig.serializer()), "McpServers")
                ?.map { it.decrypted() }
                ?: emptyList()
        }.catch {
            Logger.w("SettingsRepository", "mcpServersFlow 异常,回退空列表", it)
            emit(emptyList())
        }

    /** v1.58: Prompt 模板列表(首次读取返回内置模板,用户修改后整体持久化)。 */
    val promptTemplatesFlow: Flow<List<PromptTemplate>> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(
                prefs[KEY_PROMPT_TEMPLATES],
                ListSerializer(PromptTemplate.serializer()),
                "PromptTemplates",
            ) ?: PromptTemplate.getBuiltInPromptTemplates(appContext)
        }

    // v0.30-a: 用户画像(6 步工作流第 1 步的用户画像 section 用)
    val userProfileFlow: Flow<UserProfile> =
        store.data.mapDistinct { prefs ->
            val profile = decodePrefsOrNull(prefs[KEY_USER_PROFILE], UserProfile.serializer(), "UserProfile") ?: UserProfile()
            // B0-09: 合并旧账户键,保证首次升级后旧昵称/头像不丢
            profile.copy(
                userNickName = profile.userNickName ?: prefs[KEY_ACCOUNT_USER_NAME],
                avatarUri = prefs[KEY_ACCOUNT_AVATAR_URI] ?: profile.avatarUri,
            )
        }

    // v0.31: 聊天行为偏好(打包存储,一次序列化)
    // v0.31: 聊天行为偏好(打包存储,一次序列化)
    val chatPreferencesFlow: Flow<ChatPreferences> get() = chatSettings.chatPreferencesFlow

    // v0.32: 记忆系统高级配置
    val memoryConfigFlow: Flow<io.zer0.memory.ticker.MemoryConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(
                prefs[KEY_MEMORY_CONFIG],
                io.zer0.memory.ticker.MemoryConfig.serializer(),
                "MemoryConfig",
            ) ?: io.zer0.memory.ticker.MemoryConfig()
        }

    // v0.32: 通知策略(never / when_unfocused / always)
    val notificationPolicyFlow: Flow<String> get() = security.notificationPolicyFlow

    // v0.32: 经验库开关(默认关闭)
    val experienceEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_EXPERIENCE_ENABLED] ?: false
        }

    // PII Guard:发送消息给 LLM 前自动遮蔽敏感信息(身份证/手机/邮箱等),默认开启。

    // v1.0.63: 新任务默认助手(每次开启新任务时绑定)
    val defaultAssistantIdFlow: Flow<String> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_DEFAULT_ASSISTANT_ID] ?: "default"
        }

    val piiGuardEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_PII_GUARD_ENABLED] ?: true
        }

    // ANR 检测开关(默认 true),供 AnrWatcher 运行时同步读取。
    val anrDetectionFlow: Flow<Boolean> get() = security.anrDetectionFlow

    // v0.32: 保持唤醒(默认关闭)
    val keepAwakeFlow: Flow<Boolean> get() = security.keepAwakeFlow

    // v0.32: 开机自启动(默认关闭)
    val autoLaunchFlow: Flow<Boolean> get() = security.autoLaunchFlow

    // v0.32: 实验性功能开关(打包存储)
    val experimentsFlow: Flow<ExperimentsConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_EXPERIMENTS], ExperimentsConfig.serializer(), "ExperimentsConfig") ?: ExperimentsConfig()
        }

    // v0.32: 分享模板配置
    val shareTemplateFlow: Flow<ShareTemplateConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_SHARE_TEMPLATE], ShareTemplateConfig.serializer(), "ShareTemplateConfig") ?: ShareTemplateConfig()
        }

    // v0.32: 媒体配置(语音录制/音频输出)
    // P0-2: MediaConfig 含 ttsApiKey,读出后解密(旧版明文由 decrypt 透传兼容)
    val mediaConfigFlow: Flow<MediaConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_MEDIA_CONFIG], MediaConfig.serializer(), "MediaConfig")?.decrypted() ?: MediaConfig()
        }

    // 全局网络代理配置
    // H-SR2: ProxyConfig.password 是敏感凭据,通过 ProxyConfig.decrypted() 在读出后解密
    // (旧版明文 password 由 decrypt 透传兼容),写入时由 saveProxyConfig 调 encrypted() 加密
    val proxyConfigFlow: Flow<ProxyConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_PROXY_CONFIG], ProxyConfig.serializer(), "ProxyConfig")?.let { c -> c.decrypted() } ?: ProxyConfig()
        }.catch {
            Logger.w("SettingsRepository", "proxyConfigFlow 异常,回退默认值(无代理)", it)
            emit(ProxyConfig())
        }

    // 主动消息配置(助手像真人一样定时主动给用户发消息)
    val proactiveMessageConfigFlow: Flow<ProactiveMessageConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(
                prefs[KEY_PROACTIVE_MESSAGE],
                ProactiveMessageConfig.serializer(),
                "ProactiveMessageConfig",
            ) ?: ProactiveMessageConfig()
        }

    // v0.34: 图片生成默认参数配置(尺寸/质量/风格/数量)
    val imageGenConfigFlow: Flow<ImageGenConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_IMAGE_GEN_CONFIG], ImageGenConfig.serializer(), "ImageGenConfig") ?: ImageGenConfig()
        }

    /** 视频生成默认参数配置流(用户在设置页配置)。 */
    val videoGenConfigFlow: Flow<VideoGenConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_VIDEO_GEN_CONFIG], VideoGenConfig.serializer(), "VideoGenConfig") ?: VideoGenConfig()
        }

    // v1.25: 多 Agent 协作配置(团队列表与总开关)
    // v1.201: 合并独立 DataStore key(multi_agent_review_model / multi_agent_llm_review_enabled)
    //         到 MultiAgentConfig —— 这两个字段为 @Transient,不随 JSON 序列化,
    //         由独立 key 单独读写,避免 updateMultiAgentConfig 与独立 save 方法双写竞态。
    val multiAgentConfigFlow: Flow<MultiAgentConfig> =
        store.data.mapDistinct { prefs ->
            val base =
                decodePrefsOrNull(
                    prefs[KEY_MULTI_AGENT_CONFIG],
                    MultiAgentConfig.serializer(),
                    "MultiAgentConfig",
                ) ?: MultiAgentConfig()
            base.copy(
                reviewModelId = prefs[KEY_MULTI_AGENT_REVIEW_MODEL],
                llmReviewEnabled = prefs[KEY_MULTI_AGENT_LLM_REVIEW_ENABLED] ?: false,
            )
        }

    // v1.25: 视觉辅助开关(默认关闭)
    val visionEnabledFlow: Flow<Boolean> = store.data.mapDistinct { prefs -> prefs[KEY_VISION_ENABLED] ?: false }

    // v1.25: 视觉辅助使用的模型 ID
    val visionModelIdFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_VISION_MODEL_ID] }

    // v1.25: 视觉辅助使用的供应商 ID
    val visionProviderIdFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_VISION_PROVIDER_ID] }

    // ── Account state ──
    val accountStateFlow: Flow<AccountState> =
        store.data.mapDistinct { prefs ->
            val storedProfile =
                decodePrefsOrNull(
                    prefs[KEY_USER_PROFILE],
                    UserProfile.serializer(),
                    "UserProfile(accountState)",
                )
            AccountState(
                isLoggedIn = prefs[KEY_ACCOUNT_LOGGED_IN] ?: false,
                userName = prefs[KEY_ACCOUNT_USER_NAME] ?: "",
                loginAt = prefs[KEY_ACCOUNT_LOGIN_AT] ?: 0L,
                loginMethod = prefs[KEY_ACCOUNT_LOGIN_METHOD] ?: "",
                isGuestMode = prefs[KEY_ACCOUNT_GUEST_MODE] ?: false,
                // 专用账户键是头像主来源;画像 JSON 作为旧数据/异常写回后的恢复兜底。
                avatarUri = prefs[KEY_ACCOUNT_AVATAR_URI] ?: storedProfile?.avatarUri,
            )
        }

    /** 是否已登录(本地标记)。 */

    // v2.3: 任务路由配置 Flow + 缓存(必须在 init 块之前声明,否则 init 中协程访问到 null)
    val taskRoutingConfigFlow: Flow<TaskRoutingConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_TASK_ROUTING_CONFIG], TaskRoutingConfig.serializer(), "TaskRoutingConfig")
                ?: TaskRoutingConfig()
        }

    @Volatile
    var taskRoutingConfigCache: TaskRoutingConfig = TaskRoutingConfig()
        private set

    // ── v1.133: 应用更新检查配置 ───────────────────────────────────
    /** 上次更新检查时间戳(毫秒)。0L 表示从未检查过。 */
    val lastUpdateCheckTimeFlow: Flow<Long> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_LAST_UPDATE_CHECK_TIME] ?: 0L
        }

    /**
     * 最新版本信息 JSON 缓存(序列化的 UpdateChecker.ReleaseInfo)。
     * null 表示当前无新版本(或未检查)。UI Banner 订阅此流来决定是否展示。
     */
    val latestReleaseInfoFlow: Flow<String?> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_LATEST_RELEASE_INFO]
        }

    /** 是否启用自动更新检查(默认 true;用户在设置中可关闭)。 */
    val updateCheckEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_UPDATE_CHECK_ENABLED] ?: true
        }

    /**
     * v1.0.72: 用户主动忽略的更新版本号(tagName,如 "v1.0.71")。
     * Banner 对该版本不再展示,直到更新到该版本后由 UpdateNotifier 清空缓存。
     */
    val ignoredUpdateVersionFlow: Flow<String?> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_IGNORED_UPDATE_VERSION]
        }

    /** v1.0.72: 保存用户忽略的更新版本号。 */
    suspend fun saveIgnoredUpdateVersion(version: String?) {
        store.edit {
            if (version == null) it.remove(KEY_IGNORED_UPDATE_VERSION) else it[KEY_IGNORED_UPDATE_VERSION] = version
        }
    }

    /**
     * v1.0.72: 每日总结推送开关(默认关闭)。
     * 每天 09:00、12:00、21:00、00:00 生成当天/前一天对话小结;关闭时仍保留首页总结生成。
     */
    val dailySummaryEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            // v1.0.74: 默认改为关闭 — 新用户不应被定时通知打扰
            prefs[KEY_DAILY_SUMMARY_ENABLED] ?: false
        }

    /** v1.0.72: 保存每日总结推送开关。 */
    suspend fun saveDailySummaryEnabled(enabled: Boolean) {
        store.edit { it[KEY_DAILY_SUMMARY_ENABLED] = enabled }
    }

    /**
     * v1.xxx: 每日总结时段(24 小时制整点小时,逗号分隔存储)。
     * 未配置时回退默认时段 [DEFAULT_DAILY_SUMMARY_SLOTS](09/12/21/00),保证旧用户升级后行为不变。
     * Worker 在执行时按此时段判断当前时点是否触发。
     */
    val dailySummarySlotsFlow: Flow<List<Int>> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_DAILY_SUMMARY_SLOTS]
                ?.split(",")
                ?.mapNotNull { it.trim().toIntOrNull() }
                ?.filter { it in 0..23 }
                ?.distinct()
                ?.sorted()
                ?: DEFAULT_DAILY_SUMMARY_SLOTS
        }

    /** v1.xxx: 保存每日总结时段(自动去重、排序并过滤非法小时;为空时回退默认)。 */
    suspend fun saveDailySummarySlots(slots: List<Int>) {
        val normalized =
            slots
                .mapNotNull { it }
                .filter { it in 0..23 }
                .distinct()
                .sorted()
        store.edit {
            if (normalized.isEmpty()) {
                // 用户清空输入视为恢复默认,避免出现"全部时段被禁用"的无人值守状态
                it.remove(KEY_DAILY_SUMMARY_SLOTS)
            } else {
                it[KEY_DAILY_SUMMARY_SLOTS] = normalized.joinToString(",")
            }
        }
    }

    /**
     * 最近一次成功生成的每日总结。
     *
     * Worker 即使因为应用正在前台而跳过通知,也会先写入这里,
     * 让首页问候语仍然可以展示总结内容。
     */
    val dailySummaryFlow: Flow<DailySummarySnapshot?> =
        store.data.mapDistinct { prefs ->
            val date = prefs[KEY_DAILY_SUMMARY_DATE]
            val text = prefs[KEY_DAILY_SUMMARY_TEXT]?.trim()
            if (date.isNullOrBlank() || text.isNullOrBlank()) {
                null
            } else {
                DailySummarySnapshot(date = date, text = text)
            }
        }

    /**
     * 抢占一个每日总结时点。
     *
     * 同一个时点可能同时由 WorkManager 和进程内调度触发，DataStore.edit 的单次事务
     * 保证只有一个执行者通过。只保留最近 16 个标识，避免长期增长。
     */
    suspend fun claimDailySummarySlot(slotKey: String): Boolean {
        val cleanKey = slotKey.trim()
        if (cleanKey.isBlank()) return false
        var claimed = false
        store.edit { prefs ->
            val keys = (prefs[KEY_DAILY_SUMMARY_CLAIMED_SLOTS] ?: emptySet()).toMutableSet()
            if (cleanKey !in keys) {
                keys += cleanKey
                if (keys.size > 16) {
                    val retained = keys.toList().sorted().takeLast(16).toSet()
                    prefs[KEY_DAILY_SUMMARY_CLAIMED_SLOTS] = retained
                } else {
                    prefs[KEY_DAILY_SUMMARY_CLAIMED_SLOTS] = keys
                }
                claimed = true
            }
        }
        return claimed
    }

    /** 标记每日总结时点已成功保存，进程重启后可区分“抢占但中途崩溃”和“已完成”。 */
    suspend fun completeDailySummarySlot(slotKey: String) {
        val cleanKey = slotKey.trim()
        if (cleanKey.isBlank()) return
        store.edit { prefs ->
            val keys = (prefs[KEY_DAILY_SUMMARY_COMPLETED_SLOTS] ?: emptySet()).toMutableSet()
            keys += cleanKey
            prefs[KEY_DAILY_SUMMARY_COMPLETED_SLOTS] =
                if (keys.size > DAILY_SUMMARY_SLOT_HISTORY_LIMIT) {
                    keys.toList().sorted().takeLast(DAILY_SUMMARY_SLOT_HISTORY_LIMIT).toSet()
                } else {
                    keys
                }
        }
    }

    /** 查询每日总结时点是否已成功保存。 */
    suspend fun isDailySummarySlotCompleted(slotKey: String): Boolean {
        val cleanKey = slotKey.trim()
        if (cleanKey.isBlank()) return false
        return store.data.first()[KEY_DAILY_SUMMARY_COMPLETED_SLOTS]?.contains(cleanKey) == true
    }

    /** 生成失败时释放时点占位，让下一次 WorkManager/进程内触发可以重试。 */
    suspend fun releaseDailySummarySlot(slotKey: String) {
        val cleanKey = slotKey.trim()
        if (cleanKey.isBlank()) return
        store.edit { prefs ->
            val keys = prefs[KEY_DAILY_SUMMARY_CLAIMED_SLOTS]?.toMutableSet() ?: return@edit
            if (keys.remove(cleanKey)) {
                prefs[KEY_DAILY_SUMMARY_CLAIMED_SLOTS] = keys
            }
        }
    }

    /** 查询某个每日总结时点是否已经成功抢占,供前台补触发避免反复唤醒 Worker。 */
    suspend fun isDailySummarySlotClaimed(slotKey: String): Boolean {
        val cleanKey = slotKey.trim()
        if (cleanKey.isBlank()) return false
        return store.data.first()[KEY_DAILY_SUMMARY_CLAIMED_SLOTS]?.contains(cleanKey) == true
    }

    /** 保存每日总结,单独存日期和正文,避免正文中的分隔符破坏解析。 */
    suspend fun saveDailySummary(date: String, summary: String) {
        val cleanDate = date.trim()
        val cleanSummary = summary.trim().take(200)
        if (cleanDate.isBlank() || cleanSummary.isBlank()) return
        store.edit {
            it[KEY_DAILY_SUMMARY_DATE] = cleanDate
            it[KEY_DAILY_SUMMARY_TEXT] = cleanSummary
        }
    }

    /**
     * v1.0.72: AI 朋友圈每日动态条数(0-10,默认 2;0 = 关闭)。
     * 用户自由选择频率,调度器按条数把一天切段投放。
     */
    val dailyMomentCountFlow: Flow<Int> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_DAILY_MOMENT_COUNT] ?: 2
        }

    /** v1.0.72: 保存朋友圈每日条数。 */
    suspend fun saveDailyMomentCount(count: Int) {
        store.edit { it[KEY_DAILY_MOMENT_COUNT] = count.coerceIn(0, 10) }
    }

    /**
     * v2.6.7（P0-1）: 朋友圈内容模式。
     *
     * 真实系 / 角色系两档，由用户按自己的玩法选择。默认真实系（更保守，
     * 不会冒出用户没经历过的内容）。决定朋友圈动态、AI 评论、日记的生成视角。
     */
    val momentContentModeFlow: Flow<io.zer0.muse.data.moment.MomentContentMode> =
        store.data.mapDistinct { prefs ->
            io.zer0.muse.data.moment.MomentContentMode.fromStorage(prefs[KEY_MOMENT_CONTENT_MODE])
        }

    /** 一次性读取当前内容模式（旁路生成用，不做持续收集）。 */
    suspend fun momentContentMode(): io.zer0.muse.data.moment.MomentContentMode = momentContentModeFlow.first()

    /** 保存朋友圈内容模式。 */
    suspend fun saveMomentContentMode(mode: io.zer0.muse.data.moment.MomentContentMode) {
        store.edit { it[KEY_MOMENT_CONTENT_MODE] = mode.toStorage() }
    }

    // ── v2.6.9: 常驻保活 ─────────────────────────────────────────────

    /** 常驻保活开关（默认关）。开启后启动 KeepAliveService 把进程钉在前台。 */
    val keepAliveEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs -> prefs[KEY_KEEP_ALIVE_ENABLED] ?: false }

    suspend fun saveKeepAliveEnabled(enabled: Boolean) {
        store.edit { it[KEY_KEEP_ALIVE_ENABLED] = enabled }
    }

    /** 常驻时是否持有 WakeLock（默认关）。开启后屏幕关闭也保持 CPU 醒着，更耗电。 */
    val keepAliveWakeLockFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs -> prefs[KEY_KEEP_ALIVE_WAKELOCK] ?: false }

    suspend fun saveKeepAliveWakeLock(enabled: Boolean) {
        store.edit { it[KEY_KEEP_ALIVE_WAKELOCK] = enabled }
    }

    /** 一次性读取 WakeLock 开关（服务内部用，不做持续收集）。 */
    suspend fun keepAliveWakeLockFlowSnapshot(): Boolean = keepAliveWakeLockFlow.first()

    /** v2.6.9: 常驻通知标题（空串 = 用默认文案）。 */
    val keepAliveNotificationTitleFlow: Flow<String> =
        store.data.mapDistinct { prefs -> prefs[KEY_KEEP_ALIVE_NOTIFICATION_TITLE] ?: "" }

    /** v2.6.9: 常驻通知正文（空串 = 用默认文案）。 */
    val keepAliveNotificationTextFlow: Flow<String> =
        store.data.mapDistinct { prefs -> prefs[KEY_KEEP_ALIVE_NOTIFICATION_TEXT] ?: "" }

    suspend fun saveKeepAliveNotification(title: String, text: String) {
        store.edit {
            it[KEY_KEEP_ALIVE_NOTIFICATION_TITLE] = title.trim()
            it[KEY_KEEP_ALIVE_NOTIFICATION_TEXT] = text.trim()
        }
    }

    /** 一次性读取通知文案（服务构建通知时用）。 */
    suspend fun keepAliveNotificationSnapshot(): Pair<String, String> =
        keepAliveNotificationTitleFlow.first() to keepAliveNotificationTextFlow.first()

    // ── v1.xxx: 后台调度总控(周期 Worker 全局暂停/恢复) ─────────────────

    /**
     * 后台调度总控开关(默认开启)。
     * 关闭后各 WorkManager 周期 Worker(定时任务/主动消息/自动备份/统计/云备份)在
     * doWork 入口检查该值,关闭则跳过执行体直接返回 success。周期调度本身仍保留,
     * 重新打开后立即恢复执行(与"跳过执行体"而非"取消任务"的语义一致)。
     */
    val scheduleWorkEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_SCHEDULE_WORK_ENABLED] ?: true
        }

    /** v1.xxx: 保存后台调度总控开关。 */
    suspend fun saveScheduleWorkEnabled(enabled: Boolean) {
        store.edit { it[KEY_SCHEDULE_WORK_ENABLED] = enabled }
    }

    /**
     * 插件总开关（默认开启）。
     *
     * 关闭后所有插件的工具、Hook、启动激活全部不执行 —— 但**不卸载**任何东西：
     * 文件、配置、启用状态都原样保留，重新打开即恢复。
     *
     * 为什么需要它：插件出问题时的现有手段只有「逐个禁用」和「全部卸载」，
     * 前者在装了十几个插件时不可用，后者会丢掉配置。
     */
    val pluginsGloballyEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_PLUGINS_ENABLED] ?: true
        }

    /** 保存插件总开关。 */
    suspend fun savePluginsGloballyEnabled(enabled: Boolean) {
        store.edit { it[KEY_PLUGINS_ENABLED] = enabled }
    }

    /** 一次性读取插件总开关（执行热路径用，不必开订阅）。 */
    suspend fun arePluginsGloballyEnabled(): Boolean = pluginsGloballyEnabledFlow.first()

    // ── v1.0.74: 深夜自主行动(时段外写日记不推送) ─────────────────

    /** 深夜自主行动开关(默认开启:时段外巡检自动写日记,不推送)。 */
    val nightPatrolEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_NIGHT_PATROL_ENABLED] ?: true
        }

    /** v1.0.74: 保存深夜自主行动开关。 */
    suspend fun saveNightPatrolEnabled(enabled: Boolean) {
        store.edit { it[KEY_NIGHT_PATROL_ENABLED] = enabled }
    }

    // ── v2.6.2（用户反馈）: 通知 → 记忆 梳理开关 ─────────────────────

    /**
     * 通知记忆开关（默认关）。
     *
     * 开启后，助手会定期梳理收到的通知（走大工具模型），把值得记的（快递/日程/
     * 账单/约定等）写入记忆，并在主动消息中自然提起。默认关闭 —— 通知含大量私人
     * 信息，由用户显式开启。
     */
    val notificationMemoryEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_NOTIFICATION_MEMORY_ENABLED] ?: false
        }

    /** v2.6.2: 保存通知记忆开关。 */
    suspend fun saveNotificationMemoryEnabled(enabled: Boolean) {
        store.edit { it[KEY_NOTIFICATION_MEMORY_ENABLED] = enabled }
    }

    // ── v2.6.2（用户反馈）: 记忆星座配置 ────────────────────────────

    /** 记忆星座配置（AI 深化开关 + 补边频率）。 */
    val memoryGraphConfigFlow: Flow<io.zer0.muse.data.MemoryGraphConfig> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(
                prefs[KEY_MEMORY_GRAPH_CONFIG],
                io.zer0.muse.data.MemoryGraphConfig.serializer(),
                "MemoryGraphConfig",
            ) ?: io.zer0.muse.data.MemoryGraphConfig()
        }

    /** 保存记忆星座配置。 */
    suspend fun saveMemoryGraphConfig(config: io.zer0.muse.data.MemoryGraphConfig) {
        store.edit {
            it[KEY_MEMORY_GRAPH_CONFIG] = AppJson.encodeToString(io.zer0.muse.data.MemoryGraphConfig.serializer(), config)
        }
    }

    // ── v1.0.74: 小手机总开关(控制首页小手机图标显隐) ─────────────────
    // v1.0.86: 默认关闭 — 用户反馈"安装应用后小手机默认打开",改为新装不默认启用;
    // 已手动开启的用户保留选择(其 key 已持久化 true)。

    /** 小手机功能开关(默认关闭)。 */
    val miniPhoneEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_MINIPHONE_ENABLED] ?: false
        }

    /** v1.0.74: 保存小手机开关。 */
    suspend fun saveMiniPhoneEnabled(enabled: Boolean) {
        store.edit { it[KEY_MINIPHONE_ENABLED] = enabled }
    }

    /** 快速记录胶囊总开关(默认关闭,用户去设置开启后才显示侧滑把手)。 */
    val quickCaptureEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_QUICK_CAPTURE_ENABLED] ?: false
        }

    /** 保存快速记录胶囊总开关。 */
    suspend fun saveQuickCaptureEnabled(enabled: Boolean) {
        store.edit { it[KEY_QUICK_CAPTURE_ENABLED] = enabled }
    }

    /**
     * AUD-20261011-TASKER-ABUSE: Tasker/外部自动化广播联动总开关(默认关闭)。
     *
     * TaskerTriggerReceiver 是 exported 且无 permission 的入口,任意应用都能发;
     * 默认关闭可确保"用户从未启用过"时完全不响应(避免成本滥用与通知垃圾)。
     */
    /**
     * 自动化总闸。关掉后所有屏幕自动化工具（screen_* / ui_agent / automation_workflow）
     * 一律快速失败并提示去设置页打开 —— 用户需要一个「一次停掉所有动手能力」的刹车。
     *
     * 默认 **开**：默认关会让已经授过权的用户以为功能坏了。
     */
    val automationEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs -> prefs[KEY_AUTOMATION_ENABLED] ?: true }

    /** 读一次总闸（工具执行前用；读不到按开处理，保持既有行为）。 */
    suspend fun automationEnabled(): Boolean = runCatching {
        automationEnabledFlow.first()
    }.getOrDefault(true)

    suspend fun saveAutomationEnabled(enabled: Boolean) {
        store.edit { it[KEY_AUTOMATION_ENABLED] = enabled }
    }

    val taskerTriggerEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_TASKER_TRIGGER_ENABLED] ?: false
        }

    /** 保存 Tasker 广播联动总开关。 */
    suspend fun saveTaskerTriggerEnabled(enabled: Boolean) {
        store.edit { it[KEY_TASKER_TRIGGER_ENABLED] = enabled }
    }

    /**
     * 是否启用系统悬浮窗快速记录(默认关闭,需要用户授予悬浮窗权限)。
     *
     * 未完成一次性默认值迁移前强制返回 false,避免旧版本曾写入 true
     * 的用户在升级后瞬间重新启动系统悬浮窗。
     */
    val quickCaptureOverlayEnabledFlow: Flow<Boolean> =
        store.data.mapDistinct { prefs ->
            if (prefs[KEY_QUICK_CAPTURE_OVERLAY_DEFAULT_MIGRATED] == true) {
                prefs[KEY_QUICK_CAPTURE_OVERLAY_ENABLED] ?: DEFAULT_QUICK_CAPTURE_OVERLAY_ENABLED
            } else {
                DEFAULT_QUICK_CAPTURE_OVERLAY_ENABLED
            }
        }

    /** 保存系统悬浮窗快速记录开关。 */
    suspend fun saveQuickCaptureOverlayEnabled(enabled: Boolean) {
        store.edit {
            it[KEY_QUICK_CAPTURE_OVERLAY_ENABLED] = enabled
            it[KEY_QUICK_CAPTURE_OVERLAY_DEFAULT_MIGRATED] = true
        }
    }

    /**
     * 一次性清理旧版本可能留下的“默认开启”状态。
     *
     * 用户之后手动开启会正常持久化,不会被后续启动再次清除。
     */
    suspend fun migrateQuickCaptureOverlayDefaultOffIfNeeded() {
        store.edit { prefs ->
            if (prefs[KEY_QUICK_CAPTURE_OVERLAY_DEFAULT_MIGRATED] != true) {
                prefs.remove(KEY_QUICK_CAPTURE_OVERLAY_ENABLED)
                prefs[KEY_QUICK_CAPTURE_OVERLAY_DEFAULT_MIGRATED] = true
            }
        }
    }

    /**
     * 系统悬浮窗侧边条的垂直位置,使用 0..1 归一化比例保存。
     *
     * 保存比例而不是像素,避免换屏幕分辨率、横竖屏或 MuMu 窗口尺寸后位置跳回中间。
     */
    val quickCaptureOverlayVerticalPositionFractionFlow: Flow<Float> =
        store.data.mapDistinct { prefs ->
            (prefs[KEY_QUICK_CAPTURE_OVERLAY_VERTICAL_POSITION] ?: DEFAULT_QUICK_CAPTURE_OVERLAY_VERTICAL_POSITION)
                .coerceIn(0f, 1f)
        }

    /** 保存系统悬浮窗侧边条的垂直位置。 */
    suspend fun saveQuickCaptureOverlayVerticalPositionFraction(position: Float) {
        store.edit {
            it[KEY_QUICK_CAPTURE_OVERLAY_VERTICAL_POSITION] = position.coerceIn(0f, 1f)
        }
    }

    /** AI 相册中被用户隐藏的图片 id。 */
    val miniAlbumHiddenImageIdsFlow: Flow<Set<String>> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_MINI_ALBUM_HIDDEN_IMAGE_IDS] ?: emptySet()
        }

    /** AI 相册中被用户收藏的图片 id。 */
    val miniAlbumFavoriteImageIdsFlow: Flow<Set<String>> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_MINI_ALBUM_FAVORITE_IMAGE_IDS] ?: emptySet()
        }

    /** 切换 AI 相册图片收藏状态。 */
    suspend fun toggleMiniAlbumFavoriteImage(imageId: String) {
        store.edit { prefs ->
            val current = prefs[KEY_MINI_ALBUM_FAVORITE_IMAGE_IDS] ?: emptySet()
            prefs[KEY_MINI_ALBUM_FAVORITE_IMAGE_IDS] =
                if (imageId in current) current - imageId else current + imageId
        }
    }

    /** 隐藏 AI 相册图片,不删除对应聊天消息。 */
    suspend fun hideMiniAlbumImage(imageId: String) {
        store.edit { prefs ->
            val current = prefs[KEY_MINI_ALBUM_HIDDEN_IMAGE_IDS] ?: emptySet()
            prefs[KEY_MINI_ALBUM_HIDDEN_IMAGE_IDS] = current + imageId
        }
    }

    /** 恢复显示 AI 相册图片。 */
    suspend fun unhideMiniAlbumImage(imageId: String) {
        store.edit { prefs ->
            val current = prefs[KEY_MINI_ALBUM_HIDDEN_IMAGE_IDS] ?: emptySet()
            prefs[KEY_MINI_ALBUM_HIDDEN_IMAGE_IDS] = current - imageId
        }
    }

    // ── v1.0.74: 聊天背景(聊天/Agent/群聊共用) ──────────────────────

    /** 聊天背景图(data URI 或 URL;null = 默认背景色)。 */
    val chatBackgroundFlow: Flow<String?> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_CHAT_BACKGROUND]
        }

    /**
     * v2.6.2（用户反馈）: 深色模式专用背景（可选）。
     *
     * 用户开着「随系统/定时切换明暗」时，希望背景也跟着换。这里只做一个可选的
     * 深色覆盖：未设置时深色模式仍用 [chatBackgroundFlow] 的主背景，保持旧行为。
     */
    val chatBackgroundDarkFlow: Flow<String?> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_CHAT_BACKGROUND_DARK]
        }

    /** 保存深色模式专用背景（null = 不区分深浅，深色也走主背景）。 */
    suspend fun saveChatBackgroundDark(uri: String?) {
        store.edit { prefs ->
            if (uri.isNullOrBlank()) prefs.remove(KEY_CHAT_BACKGROUND_DARK) else prefs[KEY_CHAT_BACKGROUND_DARK] = uri
        }
    }

    /** v1.0.74: 保存聊天背景图。 */
    suspend fun saveChatBackground(uri: String?) {
        store.edit { prefs ->
            if (uri.isNullOrBlank()) prefs.remove(KEY_CHAT_BACKGROUND) else prefs[KEY_CHAT_BACKGROUND] = uri
        }
    }

    // ── v2.6.2（用户反馈）: 三层聊天背景（会话级 > 助手级 > 全局默认） ──

    /** 助手级背景配置（assistantId → 图片路径）。 */
    val assistantChatBackgroundFlow: Flow<Map<String, String>> =
        store.data.mapDistinct { prefs ->
            prefs.asMap().mapNotNull { (key, value) ->
                val name = key.name
                if (name.startsWith(KEY_CHAT_BACKGROUND_ASSISTANT_PREFIX) && value is String) {
                    name.removePrefix(KEY_CHAT_BACKGROUND_ASSISTANT_PREFIX) to value
                } else {
                    null
                }
            }.toMap()
        }

    /** 会话级背景配置（sessionId → 图片路径）。 */
    val sessionChatBackgroundFlow: Flow<Map<String, String>> =
        store.data.mapDistinct { prefs ->
            prefs.asMap().mapNotNull { (key, value) ->
                val name = key.name
                if (name.startsWith(KEY_CHAT_BACKGROUND_SESSION_PREFIX) && value is String) {
                    name.removePrefix(KEY_CHAT_BACKGROUND_SESSION_PREFIX) to value
                } else {
                    null
                }
            }.toMap()
        }

    /** 保存助手级背景（null = 清除该助手的覆盖，回落全局）。 */
    suspend fun saveAssistantChatBackground(assistantId: String, path: String?) {
        if (assistantId.isBlank()) return
        val key = stringPreferencesKey("$KEY_CHAT_BACKGROUND_ASSISTANT_PREFIX$assistantId")
        store.edit { prefs ->
            if (path.isNullOrBlank()) prefs.remove(key) else prefs[key] = path
        }
    }

    /** 保存会话级背景（null = 清除该会话的覆盖，回落助手/全局）。 */
    suspend fun saveSessionChatBackground(sessionId: String, path: String?) {
        if (sessionId.isBlank()) return
        val key = stringPreferencesKey("$KEY_CHAT_BACKGROUND_SESSION_PREFIX$sessionId")
        store.edit { prefs ->
            if (path.isNullOrBlank()) prefs.remove(key) else prefs[key] = path
        }
    }

    // ── E3: 聊天动态渐变背景(背景图优先;两者皆无时用主题默认背景色) ──

    /** 聊天渐变背景(双色线性渐变;null = 不使用)。 */
    val chatGradientFlow: Flow<ChatGradient?> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_CHAT_GRADIENT]?.let { raw ->
                runCatching { AppJson.decodeFromString(ChatGradient.serializer(), raw) }
                    .onFailure { android.util.Log.w("SettingsRepository", "ChatGradient 解析失败", it) }
                    .getOrNull()
            }
        }

    /** E3: 保存/清除聊天渐变背景(null 清除)。 */
    suspend fun saveChatGradient(gradient: ChatGradient?) {
        store.edit { prefs ->
            if (gradient == null) {
                prefs.remove(KEY_CHAT_GRADIENT)
            } else {
                prefs[KEY_CHAT_GRADIENT] = AppJson.encodeToString(ChatGradient.serializer(), gradient)
            }
        }
    }

    // ── v1.0.73: 朋友圈封面背景 ──────────────────────────────────────

    /** 朋友圈封面背景图(data URI 或 URL;null = 默认渐变)。 */
    val momentsCoverImageFlow: Flow<String?> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_MOMENTS_COVER_IMAGE]
        }

    /**
     * v1.0.73: 保存朋友圈封面背景图。
     * P3-7: base64 data URI 不再直存 DataStore(会话级数据膨胀 + 备份白名单外流风险),
     * 解码落文件后只存路径;URL/既有 file 路径原样保存。返回实际落库的值供 UI 立即使用。
     */
    suspend fun saveMomentsCoverImage(uri: String?): String? = persistImageAsset("moments", COVER_IMAGE_SLOT, uri) { resolved ->
        store.edit { prefs ->
            if (resolved == null) prefs.remove(KEY_MOMENTS_COVER_IMAGE) else prefs[KEY_MOMENTS_COVER_IMAGE] = resolved
        }
    }

    // ── v1.0.73: 小手机桌面壁纸 ─────────────────────────────────────

    /** 小手机桌面壁纸(data URI 或 URL;null = 默认渐变)。 */
    val miniPhoneWallpaperFlow: Flow<String?> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_MINIPHONE_WALLPAPER]
        }

    /** v1.0.73: 保存小手机桌面壁纸。 */
    suspend fun saveMiniPhoneWallpaper(uri: String?): String? = persistImageAsset("moments", WALLPAPER_SLOT, uri) { resolved ->
        store.edit { prefs ->
            if (resolved == null) prefs.remove(KEY_MINIPHONE_WALLPAPER) else prefs[KEY_MINIPHONE_WALLPAPER] = resolved
        }
    }

    /**
     * P3-7: 图片资源落文件辅助 — data URI 解码写入 filesDir/<dir>/<slot>.img,
     * 返回文件路径(或原样传入的 URL/file)。null 清除:删除文件并落 null。
     */
    private suspend fun persistImageAsset(dirName: String, slot: String, uri: String?, persist: suspend (String?) -> Unit): String? {
        val resolved =
            if (uri.isNullOrBlank()) {
                null
            } else if (uri.startsWith("data:", ignoreCase = true)) {
                val bytes = decodeDataUri(uri) ?: return null
                val file = java.io.File(java.io.File(appContext.filesDir, dirName), "$slot.img")
                withContext(Dispatchers.IO) {
                    file.parentFile?.mkdirs()
                    file.writeBytes(bytes)
                }
                file.absolutePath
            } else {
                // URL 或既有路径:原样存储
                uri
            }
        persist(resolved)
        return resolved
    }

    /** P3-7: 解析 data:<mime>;base64,<payload> → 字节;失败返回 null。 */
    private fun decodeDataUri(uri: String): ByteArray? = runCatching {
        val comma = uri.indexOf(',')
        if (comma <= 0) return@runCatching null
        val base64 = uri.substring(comma + 1)
        android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
    }.getOrNull()

    // ── v1.0.73: 朋友圈未读状态 ─────────────────────────────────────

    /** 朋友圈列表最后浏览时间(未读红点 = 新动态计数)。 */
    val momentsLastReadAtFlow: Flow<Long> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_MOMENTS_LAST_READ_AT] ?: 0L
        }

    /** v1.0.73: 记录朋友圈浏览时间。 */
    suspend fun markMomentsRead() {
        store.edit { it[KEY_MOMENTS_LAST_READ_AT] = System.currentTimeMillis() }
    }

    /** 消息中心最后浏览时间(未读消息 = 新赞/评计数)。 */
    val momentMessagesLastReadAtFlow: Flow<Long> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_MOMENT_MESSAGES_LAST_READ_AT] ?: 0L
        }

    /** v1.0.73: 记录消息中心浏览时间。 */
    suspend fun markMomentMessagesRead() {
        store.edit { it[KEY_MOMENT_MESSAGES_LAST_READ_AT] = System.currentTimeMillis() }
    }

    /** 用户收藏的朋友圈动态 id 集合。 */
    val momentFavoriteIdsFlow: Flow<Set<String>> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_MOMENT_FAVORITE_IDS] ?: emptySet()
        }

    /** 保存用户收藏的朋友圈动态 id 集合。 */
    suspend fun saveMomentFavoriteIds(ids: Set<String>) {
        store.edit { it[KEY_MOMENT_FAVORITE_IDS] = ids }
    }

    // ── v2.0+: 崩溃上报 ───────────────────────────────────────────────
    //
    // v2.6.13: 上报出口已固定（开发者服务器 → 失败退回开发者邮箱），
    // 用户不再配置「上报方式 / 收件邮箱 / Webhook URL」。旧的三个 Flow 与
    // 对应的 save* 方法一并下线 —— 让终端用户填开发者的基础设施本身就是错的设计。
    // 上报实现见 [io.zer0.muse.crash.CrashReporterFactory]。

    /** 保存上次更新检查时间戳。 */
    suspend fun saveLastUpdateCheckTime(timestamp: Long) {
        store.edit { it[KEY_LAST_UPDATE_CHECK_TIME] = timestamp }
    }

    /**
     * 保存最新版本信息 JSON(null 表示清除缓存)。
     * [json] 为序列化后的 ReleaseInfo;null 表示当前已是最新版本,清空 Banner。
     */
    suspend fun saveLatestReleaseInfo(json: String?) {
        store.edit {
            if (json == null) it.remove(KEY_LATEST_RELEASE_INFO) else it[KEY_LATEST_RELEASE_INFO] = json
        }
    }

    /** 保存"启用自动更新检查"开关。 */
    suspend fun saveUpdateCheckEnabled(enabled: Boolean) {
        store.edit { it[KEY_UPDATE_CHECK_ENABLED] = enabled }
    }

    // ── v1.0.20: 全局默认会话权限模式(工具批准开关) ───────────────────────────

    /**
     * 全局默认会话权限模式 — 控制工具调用是否需要用户审批。
     *
     * 三档:
     *  - [SessionPermissionMode.TRUSTED]:完全放权,所有工具直接调用,不需逐次批准
     *    (显式禁用/参数硬拒绝与工具自身沙箱仍生效)
     *  - [SessionPermissionMode.ASK](默认):SAFE 工具自动放行,NORMAL/HIGH 需批准
     *  - [SessionPermissionMode.STRICT]:严格模式,仅白名单工具可用,其余全部禁止
     *
     * 用户在"设置 → 聊天 → 工具调用批准"中切换。
     * 新建会话时由 [io.zer0.muse.data.session.SessionRepository] 读取此值作为会话初始模式。
     */
    val defaultSessionPermissionModeFlow: Flow<SessionPermissionMode> =
        store.data.mapDistinct { prefs ->
            prefs[KEY_DEFAULT_SESSION_PERMISSION_MODE]?.let { name ->
                runCatching { SessionPermissionMode.valueOf(name) }.getOrNull()
            } ?: SessionPermissionMode.ASK
        }

    /** 保存全局默认会话权限模式。 */
    suspend fun setDefaultSessionPermissionMode(mode: SessionPermissionMode) {
        store.edit { it[KEY_DEFAULT_SESSION_PERMISSION_MODE] = mode.name }
    }

    /**
     * 启动期单步执行：一步失败不阻断后续步骤，但**取消必须原样上抛**
     * （否则作用域关停会被伪装成"这一步失败了"）。
     */
    private suspend fun runStartupStep(name: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Logger.w("SettingsRepository", "$name 失败: ${e.message}", e)
        }
    }

    /**
     * 自动注入 SiliconFlow 免费供应商（免登录即可试用）。
     *
     * 只注入、不激活：免费兜底的价值是"列表里有个能点的"，不需要替用户做选择。
     * 旧逻辑在"用户没有任何供应商"时顺手把它设为激活，实际有两个后果：
     *  1. 用户删光供应商（为了重新配自己的），下次启动它又回来并占着激活位；
     *  2. 引导流程里用户刚填完自己的供应商但还没写激活位，也可能被它抢到。
     */
    private suspend fun injectFreeProviderIfAbsent() {
        releaseAutoActivatedFreeProvider()
        val providers = providersFlow.first()
        if (providers.any { it.id == SiliconFlowFreeModels.PROVIDER_ID }) return
        val freePreset = presetProviders.byId(SiliconFlowFreeModels.PROVIDER_ID) ?: return
        // 使用原子 addProviderIfAbsent 防止与引导流程并发写入导致重复供应商
        if (addProviderIfAbsent(freePreset)) {
            Logger.i("SettingsRepository", "已自动注入 SiliconFlow 免费供应商(不自动激活)")
        }
    }

    /**
     * v1.114: 关闭 cacheScope,释放协程资源。
     * SettingsRepository 是 Koin 单例,App 退出时调用。
     */
    fun shutdown() {
        cacheScope.cancel()
        Logger.i("SettingsRepository", "cacheScope cancelled")
    }

    init {
        cacheScope.launch { store.data.collect { prefs -> memoryEnabledCache.set(prefs[KEY_MEMORY_ENABLED] ?: true) } }
        // v0.32: 订阅 memoryConfigFlow + experimentsFlow,把最新 MemoryConfig 落到内存缓存,
        // 供 MemoryTicker 的 getConfig 闭包零阻塞读取(见 [memoryConfigCache])。
        // v0.32 实验性 longMemoryCompression 接入:开关打开时把 compileThreshold 从默认 4.5 降到 3.0,
        // 让 fact 更激进地进入 memory.md。combine 让两个流任一变化都重算,保证用户切开关立即生效。
        cacheScope.launch {
            combine(memoryConfigFlow, experimentsFlow) { memCfg, expCfg ->
                if (expCfg.longMemoryCompression) {
                    memCfg.copy(compileThreshold = 3.0f)
                } else {
                    memCfg
                }
            }.collect { combined ->
                memoryConfigCache = combined
            }
        }
        // v0.32: 订阅 experimentsFlow,把最新 ExperimentsConfig 落到内存缓存,
        // 供 SystemPromptAssembler / ChatViewModel 等零阻塞读取(见 [experimentsCache])。
        cacheScope.launch { experimentsFlow.collect { experimentsCache = it } }
        // v1.98: 订阅 experienceEnabledFlow,把最新开关值落到内存缓存,
        // 供 SystemPromptAssembler 零阻塞读取(见 [experienceEnabledCache])。
        cacheScope.launch { experienceEnabledFlow.collect { experienceEnabledCache = it } }
        // v1.25: 订阅 multiAgentConfigFlow,把最新 MultiAgentConfig 落到内存缓存,
        // 供 SystemPromptAssembler 零阻塞读取(见 [multiAgentConfigCache])。
        cacheScope.launch { multiAgentConfigFlow.collect { multiAgentConfigCache = it } }
        // v2.6.2: 订阅 memoryGraphConfigFlow,供补边层零阻塞读取 LLM 深化开关。
        cacheScope.launch { memoryGraphConfigFlow.collect { memoryGraphConfigCache = it } }
        // v1.39: 订阅 proxyConfigFlow,把最新 ProxyConfig 落到内存缓存,
        // 供 AppKoinModule 创建 OkHttpClient 时零阻塞读取(见 [proxyConfigCache]),消除 runBlocking。
        cacheScope.launch { proxyConfigFlow.collect { proxyConfigCache = it } }
        // v1.116: 订阅表情包开关与概率 Flow,供 ChatViewModel 零阻塞读取。
        cacheScope.launch { stickerEnabledFlow.collect { stickerEnabledCache = it } }
        cacheScope.launch { stickerSendProbabilityFlow.collect { stickerSendProbabilityCache = it } }
        // v2.x: 订阅表情包频率档位,供 system prompt 注入零阻塞读取。
        cacheScope.launch { stickerFrequencyFlow.collect { stickerFrequencyCache = it } }
        // v2.x: 订阅会话内存缓存上限(SessionMemoryCache 热读)。
        cacheScope.launch { sessionCacheSizeFlow.collect { sessionCacheSizeCache = it } }
        // PII Guard:订阅开关 Flow,供 ChatViewModel 在 launchStream 内零阻塞读取。
        cacheScope.launch { piiGuardEnabledFlow.collect { piiGuardEnabledCache = it } }
        // ANR 检测开关:订阅 Flow 落缓存,供 AnrWatcher 同步读取(支持运行时切换)。
        cacheScope.launch { anrDetectionFlow.collect { anrDetectionCache = it } }
        // v2.3: 订阅任务路由配置到内存缓存(taskRoutingConfigFlow 已在 init 前声明,安全)
        cacheScope.launch { taskRoutingConfigFlow.collect { taskRoutingConfigCache = it } }
    }

    /**
     * 启动期一次性写盘：供应商结构迁移、辅助模型绑定迁移、卡片输出开关收口、
     * 免费供应商注入、连接测试缓存恢复。
     *
     * **为什么不在 init 里自动跑**：原先它们是 init 里的 5 个并发 launch，
     * 任何「读一遍配置、做点事、再读一遍比对」的测试都会偶发看到 `providers_json`
     * 在两次快照之间凭空冒出来 —— 这正是本仓库那族
     * 「跑全量偶发挂一条、单跑必过、每轮换受害者」flaky 的真实成因
     * （与未捕获异常无关：先加协程异常处理器那一笔并没有修掉它，`handlerHits=0` 就是证据）。
     *
     * 挪成显式调用之后：生产在 DI 工厂里触发（时序与原来完全一致），
     * 而直接构造本仓库的测试天生没有这个后台写手，断言因此是确定的 ——
     * 不需要每个用例各自记得 delay 或 join 去躲竞态。
     *
     * 幂等：重复调用返回同一个 Job（迁移本身也各自带「只跑一次」守卫）。
     */
    fun startStartupWork(): Job {
        startupJob?.let { existing -> return existing }
        val job = cacheScope.launch {
            runStartupStep("迁移旧供应商") { migrateLegacyProviderIfNeeded() }
            // v2.x: 旧「工具模型/子代理模型」单 id 键迁移为带 provider 的辅助模型绑定(幂等,只跑一次)
            runStartupStep("迁移辅助模型绑定") { migrateLegacyUtilityBindingsIfNeeded() }
            // 「偏好卡片输出」一次性关闭（旧版默认开关，存量用户 JSON 里已经是 true）。
            // 卡片渲染链路还在重做，默认开着会把不可靠的东西摆到用户第一眼。
            runStartupStep("卡片输出一次性关闭") { chatSettings.migrateCardOutputOnOnce() }
            // 注入与「让位」必须串行：先让位再注入，否则两者并发时谁先跑不确定。
            // 免费档端点/密钥/模型由服务端不定期轮换：启动时刷新一次，失败静默回退缓存/内置默认。
            runStartupStep("刷新免费模型配置") {
                io.zer0.ai.core.FreeModelConfig.installCacheDirectory(appContext.filesDir)
                io.zer0.ai.core.FreeModelConfig.refresh(force = true)
            }
            runStartupStep("注入免费供应商") { injectFreeProviderIfAbsent() }
            runStartupStep("清理旧连接检查缓存") {
                if (store.data.first()[KEY_LEGACY_CONNECTION_TEST_CACHE] != null) {
                    store.edit { it.remove(KEY_LEGACY_CONNECTION_TEST_CACHE) }
                }
            }
        }
        startupJob = job
        return job
    }

    suspend fun mockLogin(userName: String, method: String = "phone") {
        store.edit {
                prefs ->
            prefs[KEY_ACCOUNT_LOGGED_IN] = true
            prefs[KEY_ACCOUNT_USER_NAME] = userName.ifBlank { appContext.getString(R.string.settings_repo_default_user_name) }
            prefs[KEY_ACCOUNT_LOGIN_AT] = System.currentTimeMillis()
            prefs[KEY_ACCOUNT_LOGIN_METHOD] = method
            prefs[KEY_ACCOUNT_GUEST_MODE] = false
        }
    }

    /** 进入游客(离线体验)模式 — 跳过登录直接进入主界面。 */
    suspend fun enterGuestMode() {
        // 保留引导页/个人资料里已填写的昵称,只有完全没填时才回退为“游客”
        val profile = getUserProfile()
        val displayName =
            profile.userNickName?.takeIf { it.isNotBlank() }
                ?: appContext.getString(R.string.settings_repo_guest_name)
        store.edit { prefs ->
            prefs[KEY_ACCOUNT_GUEST_MODE] = true
            prefs[KEY_ACCOUNT_LOGGED_IN] = false
            prefs[KEY_ACCOUNT_USER_NAME] = displayName
            prefs[KEY_ACCOUNT_LOGIN_AT] = 0L
            prefs[KEY_ACCOUNT_LOGIN_METHOD] = "guest"
        }
    }

    suspend fun logout() {
        store.edit {
                prefs ->
            prefs[KEY_ACCOUNT_LOGGED_IN] = false
            prefs[KEY_ACCOUNT_USER_NAME] = ""
            prefs[KEY_ACCOUNT_LOGIN_AT] = 0L
            prefs[KEY_ACCOUNT_LOGIN_METHOD] = ""
            prefs[KEY_ACCOUNT_GUEST_MODE] = false
        }
    }

    // ── Model profiles ──
    // 以 JSON 存储 Map<modelId, ModelProfile>,避免旧版 `;`/`,` 分隔格式在 avatarUrl 含分隔符时截断。
    private val modelProfileSerializer = MapSerializer(String.serializer(), ModelProfile.serializer())

    val modelProfilesFlow: Flow<Map<String, ModelProfile>> =
        store.data.mapDistinct { prefs ->
            decodePrefsOrNull(prefs[KEY_MODEL_PROFILES], modelProfileSerializer, "ModelProfiles") ?: emptyMap()
        }

    suspend fun saveModelProfile(modelId: String, profile: ModelProfile) {
        store.edit {
            val current = decodePrefsOrNull(it[KEY_MODEL_PROFILES], modelProfileSerializer, "ModelProfiles(save)") ?: emptyMap()
            val updated = current.toMutableMap().apply { put(modelId, profile) }
            it[KEY_MODEL_PROFILES] = AppJson.encodeToString(modelProfileSerializer, updated)
        }
    }

    fun isMemoryEnabled(): Boolean = memoryEnabledCache.get()

    suspend fun saveMemoryEnabled(enabled: Boolean) {
        store.edit { it[KEY_MEMORY_ENABLED] = enabled }
    }

    /** v1.0.51: 存量记忆迁移并发守卫 — compareAndSet 保证只跑一次,即使两个协程同时读到 false。 */
    fun tryStartMemoryBackfillMigration(): Boolean = memoryBackfillMigrationDone.compareAndSet(false, true)

    suspend fun saveMemoryBackfillMigrationDone(done: Boolean) {
        store.edit { it[KEY_MEMORY_MIGRATION_V1_0_51_DONE] = done }
    }

    /** v1.0.52 P2-2: 保存当前选中的记忆空间 id。 */
    suspend fun saveCurrentSpaceId(spaceId: String) {
        store.edit { it[KEY_CURRENT_SPACE_ID] = spaceId }
    }

    suspend fun saveThemeMode(mode: String) = appearance.saveThemeMode(mode)

    /** H5: 保存高对比主题开关。 */
    suspend fun saveHighContrast(enabled: Boolean) = appearance.saveHighContrast(enabled)

    /** v2.5.0: 保存液态玻璃模式与强度。 */
    suspend fun saveLiquidGlassMode(mode: String) = appearance.saveLiquidGlassMode(mode)
    suspend fun saveLiquidGlassStrength(strength: Int) = appearance.saveLiquidGlassStrength(strength)

    suspend fun saveThemeId(id: String) = appearance.saveThemeId(id)

    /** 保存深色模式独立主题 id(空字符串表示跟随亮色主题的暗色版)。 */
    suspend fun saveDarkThemeId(id: String) = appearance.saveDarkThemeId(id)

    /** 保存主题定时切换配置。 */
    suspend fun saveThemeSchedule(config: ThemeScheduleConfig) = appearance.saveThemeSchedule(config)

    /** v1.65: 保存动态取色开关。 */
    suspend fun saveDynamicColor(enabled: Boolean) = appearance.saveDynamicColor(enabled)
    /**
     * v1.97 gap7: 保存自定义主题列表(整体替换)。
     *
     * @param themes 完整的自定义主题列表;空列表表示清空所有自定义主题
     */

    /**
     * v1.97 gap7: 新增或更新单个自定义主题(按 id 去重)。
     *
     * 若 [theme.id] 已存在则替换,否则追加到列表末尾。
     *
     * M-SR: 原子读-改-写 — 在单个 [store.edit] 事务内读取当前列表、应用变换、写回,
     * 避免并发调用时基于 [customThemesFlow.first()] 的快照互相覆盖而丢失更新
     * (与 [saveModelProfile] / [addProvider] / [updateMultiAgentConfig] 同模式)。
     */
    suspend fun upsertCustomTheme(theme: CustomTheme) = appearance.upsertCustomTheme(theme)

    /**
     * v1.97 gap7: 按 id 删除自定义主题。
     *
     * 若删除后当前 themeId 指向被删主题,调用方需自行回退到预设主题(如 warm_paper)。
     *
     * M-SR: 原子读-改-写 — 在单个 [store.edit] 事务内读取当前列表、过滤后写回,
     * 避免并发调用时基于 [customThemesFlow.first()] 的快照互相覆盖而丢失更新
     * (与 [deleteProvider] / [saveModelProfile] 同模式)。
     */
    suspend fun deleteCustomTheme(id: String) = appearance.deleteCustomTheme(id)

    suspend fun saveFontSizeScale(scale: String) = appearance.saveFontSizeScale(scale)

    /** E2: 保存/清除自定义正文字体路径(null 清除,恢复系统默认)。 */
    suspend fun setCustomFontPath(path: String?) = appearance.saveCustomFontPath(path)

    /** v1.95: 保存启动默认页(0=任务, 1=Agent, 2=群聊)。 */
    suspend fun saveDefaultHomePage(page: Int) = appearance.saveDefaultHomePage(page)

    /** 保存首页布局形态（classic=经典三页 / drawer=极简抽屉）。 */
    suspend fun saveHomeLayoutMode(mode: HomeLayoutMode) = appearance.saveHomeLayoutMode(mode)

    // v1.135: 调用 WebSearchConfig.encrypted() 统一加密 apiKey + apiKeys
    suspend fun saveWebSearchConfig(config: WebSearchConfig) {
        store.edit {
            it[KEY_WEB_SEARCH_CONFIG] =
                AppJson.encodeToString(
                    WebSearchConfig.serializer(),
                    config.encrypted(),
                )
        }
    }

    // H-SR2: CloudBackupConfig 含 s3SecretKey / webdavPassword 敏感凭据,写入前加密(空值原样保留)
    suspend fun saveCloudBackupConfig(config: CloudBackupConfig) {
        // B-9/P0-1: backupPasswordSet 只在密码非空时置 true(用户新设密码);密码为空时保留既有标志。
        // 不能重算为 backupPassword.isNotEmpty() —— Keystore 密钥丢失后 decrypt 读回空串,
        // 任何无关保存(如切 autoSync 开关)都会把标志清 false,导致云端/本地导出守卫失效、
        // 备份被静默降级为明文。只有用户显式清除密码(UI 层置 backupPasswordSet=false)才复位。
        val withFlag = config.copy(backupPasswordSet = config.backupPassword.isNotEmpty() || config.backupPasswordSet)
        val encrypted = withFlag.encrypted()
        store.edit { it[KEY_CLOUD_BACKUP_CONFIG] = AppJson.encodeToString(CloudBackupConfig.serializer(), encrypted) }
    }

    // H8: WebServerConfig 含 password/pin 敏感凭据,写入前加密
    suspend fun saveWebServerConfig(config: WebServerConfig) {
        val encrypted = config.encrypted()
        store.edit { it[KEY_WEB_SERVER_CONFIG] = AppJson.encodeToString(WebServerConfig.serializer(), encrypted) }
    }

    suspend fun saveAsrConfig(config: AsrConfig) {
        store.edit {
            it[KEY_ASR_CONFIG] = AppJson.encodeToString(AsrConfig.serializer(), config.copy(apiKey = SecureKeyStore.encrypt(config.apiKey)))
        }
    }

    /** v1.54: RAG 配置读写。 */
    suspend fun getRagConfig(): RagConfig = ragConfigFlow.first()

    suspend fun saveRagConfig(config: RagConfig) {
        store.edit { it[KEY_RAG_CONFIG] = AppJson.encodeToString(RagConfig.serializer(), config) }
    }

    /**
     * v1.0.53: embedding 来源的一次性迁移(从读路径收敛到这里,启动时执行一次)。
     *
     * 旧用户 RagConfig 缺 embeddingSource 字段,反序列化后默认为 LOCAL_KEYWORD;
     * 若其曾显式配置过云端 embedding(cloudProviderId 或 cloudModel 非空),说明升级前就在用云端,
     * 这里把 source 写回 CLOUD 并置位标志,避免破坏可用配置。
     *
     * 标志位与配置在同一次 edit 内写入:要么一起生效,要么都不生效,中途崩溃不会漏迁移;
     * 迁移完成后读路径不再改写配置,用户显式选「本地关键词」能真正生效。
     */
    suspend fun migrateRagEmbeddingSourceIfNeeded() {
        if (store.data.first()[KEY_RAG_EMBEDDING_SOURCE_MIGRATED] == true) return
        store.edit { prefs ->
            if (prefs[KEY_RAG_EMBEDDING_SOURCE_MIGRATED] == true) return@edit
            val config = decodePrefsOrNull(prefs[KEY_RAG_CONFIG], RagConfig.serializer(), "RagConfig")
            if (config != null &&
                config.embeddingSource == RagConfig.EmbeddingSource.LOCAL_KEYWORD &&
                (config.cloudProviderId.isNotBlank() || config.cloudModel.isNotBlank())
            ) {
                prefs[KEY_RAG_CONFIG] =
                    AppJson.encodeToString(
                        RagConfig.serializer(),
                        config.copy(embeddingSource = RagConfig.EmbeddingSource.CLOUD),
                    )
            }
            prefs[KEY_RAG_EMBEDDING_SOURCE_MIGRATED] = true
        }
    }

    // ── F-33: 最近一次索引所用的 embedding 配置标识 ──

    /**
     * F-33: 最近一次成功索引所用 embedding 配置 key(由 [io.zer0.muse.rag.RagConfig.embeddingModelKey] 生成)。
     * null 表示从未索引过;与当前 [ragConfigFlow] 计算出的 key 不一致时,知识库页提示"建议重新索引"。
     */
    val lastEmbeddingModelKeyFlow: Flow<String?> = store.data.mapDistinct { prefs -> prefs[KEY_LAST_EMBEDDING_MODEL] }

    /** F-33: 记录最近一次成功索引所用的 embedding 配置 key。 */
    suspend fun saveLastEmbeddingModelKey(key: String?) {
        store.edit {
            if (key.isNullOrBlank()) it.remove(KEY_LAST_EMBEDDING_MODEL) else it[KEY_LAST_EMBEDDING_MODEL] = key
        }
    }

    // H-SR2: MCP 静态 token 与飞书 App ID/App Secret 写入前加密。
    suspend fun saveMcpServers(servers: List<io.zer0.muse.mcp.McpServerConfig>) {
        store.edit {
            it[KEY_MCP_SERVERS] =
                AppJson.encodeToString(
                    ListSerializer(io.zer0.muse.mcp.McpServerConfig.serializer()),
                    servers.map { server -> server.encrypted() },
                )
        }
    }

    /** v1.58: 保存 Prompt 模板列表(整体替换)。 */
    suspend fun savePromptTemplates(templates: List<PromptTemplate>) {
        store.edit { it[KEY_PROMPT_TEMPLATES] = AppJson.encodeToString(ListSerializer(PromptTemplate.serializer()), templates) }
    }

    // v0.30-a: 用户画像读写(SystemPromptAssembler 用)
    suspend fun getUserProfile(): UserProfile = userProfileFlow.first()

    suspend fun saveUserProfile(profile: UserProfile) {
        store.edit { prefs ->
            prefs[KEY_USER_PROFILE] = AppJson.encodeToString(UserProfile.serializer(), profile)
            // B0-09: 同步账户键,旧 AccountScreen / AccountState 读取方无需迁移
            prefs[KEY_ACCOUNT_USER_NAME] = profile.userNickName?.takeIf { it.isNotBlank() }
                ?: appContext.getString(R.string.settings_repo_default_user_name)
            // 头像由账户页的专用流程负责写入。画像页的防抖保存可能拿到
            // 尚未加载完成的 null,不能因为保存昵称/偏好而误删已持久化头像。
            if (!profile.avatarUri.isNullOrBlank()) {
                prefs[KEY_ACCOUNT_AVATAR_URI] = profile.avatarUri
            }
        }
    }

    /** 启动时把仍可读取的旧头像 content URI 迁移到应用私有目录。 */
    suspend fun migrateUserAvatarToPrivateStorageIfNeeded() {
        val profile = getUserProfile()
        val currentUri = profile.avatarUri?.takeIf { it.isNotBlank() } ?: return
        val persistentUri = AvatarStorage.persist(appContext, currentUri) ?: return
        if (persistentUri != currentUri) {
            saveUserProfile(profile.copy(avatarUri = persistentUri))
            Logger.i("SettingsRepository", "用户头像已迁移到应用私有目录")
        }
    }

    // v0.31: 聊天行为偏好读写
    // v0.31: 聊天行为偏好读写
    suspend fun getChatPreferences(): ChatPreferences = chatSettings.getChatPreferences()

    /** v2.5.3 (P1-1): 推荐入口 —— 原子函数式更新聊天偏好。 */
    suspend fun updateChatPreferences(block: (ChatPreferences) -> ChatPreferences) = chatSettings.updateChatPreferences(block)

    @Deprecated("改用 updateChatPreferences(block) 做原子函数式更新，避免整份回写覆盖并发修改")
    @Suppress("DEPRECATION")
    suspend fun saveChatPreferences(prefs: ChatPreferences) = chatSettings.saveChatPreferences(prefs)

    // v0.32: 记忆系统高级配置
    suspend fun getMemoryConfig(): io.zer0.memory.ticker.MemoryConfig = memoryConfigFlow.first()

    suspend fun saveMemoryConfig(config: io.zer0.memory.ticker.MemoryConfig) {
        store.edit { it[KEY_MEMORY_CONFIG] = AppJson.encodeToString(io.zer0.memory.ticker.MemoryConfig.serializer(), config) }
    }

    // v0.32: 通知策略
    suspend fun saveNotificationPolicy(policy: String) = security.saveNotificationPolicy(policy)

    // v0.32: 经验库开关
    suspend fun saveExperienceEnabled(enabled: Boolean) {
        store.edit { it[KEY_EXPERIENCE_ENABLED] = enabled }
    }

    // v1.0.63: 新任务默认助手
    suspend fun saveDefaultAssistantId(assistantId: String) {
        store.edit { it[KEY_DEFAULT_ASSISTANT_ID] = assistantId }
    }

    /** v2.x（用户反馈）: 单次读取默认助手指针（启动时 ensureDefaultExists 用）。 */
    suspend fun getDefaultAssistantId(): String = store.data.mapDistinct { it[KEY_DEFAULT_ASSISTANT_ID] ?: "default" }.first()

    // PII Guard 开关(默认开启)
    suspend fun savePiiGuardEnabled(enabled: Boolean) {
        store.edit { it[KEY_PII_GUARD_ENABLED] = enabled }
    }

    // ANR 检测开关
    suspend fun saveAnrDetection(enabled: Boolean) = security.saveAnrDetection(enabled)

    // 性能数据上报开关

    // v0.32: 保持唤醒
    suspend fun saveKeepAwake(enabled: Boolean) = security.saveKeepAwake(enabled)

    // v0.32: 开机自启动
    suspend fun saveAutoLaunch(enabled: Boolean) = security.saveAutoLaunch(enabled)

    // v0.32: 实验性功能
    suspend fun saveExperiments(config: ExperimentsConfig) {
        store.edit { it[KEY_EXPERIMENTS] = AppJson.encodeToString(ExperimentsConfig.serializer(), config) }
    }

    // v0.32: 分享模板
    suspend fun saveShareTemplate(config: ShareTemplateConfig) {
        store.edit { it[KEY_SHARE_TEMPLATE] = AppJson.encodeToString(ShareTemplateConfig.serializer(), config) }
    }

    // v0.32: 媒体配置
    // P0-2: MediaConfig 含 ttsApiKey 敏感凭据,写入前加密(与 WebSearchConfig 同模式)
    suspend fun saveMediaConfig(config: MediaConfig) {
        store.edit { it[KEY_MEDIA_CONFIG] = AppJson.encodeToString(MediaConfig.serializer(), config.encrypted()) }
    }

    suspend fun updateMediaConfig(transform: (MediaConfig) -> MediaConfig) {
        store.edit { prefs ->
            val current = decodePrefsOrNull(prefs[KEY_MEDIA_CONFIG], MediaConfig.serializer(), "MediaConfig")
                ?.decrypted() ?: MediaConfig()
            prefs[KEY_MEDIA_CONFIG] = AppJson.encodeToString(MediaConfig.serializer(), transform(current).encrypted())
        }
    }

    // 全局网络代理配置读写
    // H-SR2: 写入前用 ProxyConfig.encrypted() 加密 password(空密码原样保留)
    suspend fun saveProxyConfig(config: ProxyConfig) {
        store.edit { it[KEY_PROXY_CONFIG] = AppJson.encodeToString(ProxyConfig.serializer(), config.encrypted()) }
    }

    // 主动消息配置读写
    suspend fun saveProactiveMessageConfig(config: ProactiveMessageConfig) {
        store.edit { it[KEY_PROACTIVE_MESSAGE] = AppJson.encodeToString(ProactiveMessageConfig.serializer(), config) }
    }

    // v0.34: 图片生成默认参数配置读写
    suspend fun saveImageGenConfig(config: ImageGenConfig) {
        store.edit { it[KEY_IMAGE_GEN_CONFIG] = AppJson.encodeToString(ImageGenConfig.serializer(), config) }
    }

    /** 保存视频生成默认参数配置。 */
    suspend fun saveVideoGenConfig(config: VideoGenConfig) {
        store.edit { it[KEY_VIDEO_GEN_CONFIG] = AppJson.encodeToString(VideoGenConfig.serializer(), config) }
    }

    // v1.25: 视觉辅助开关
    suspend fun saveVisionEnabled(enabled: Boolean) {
        store.edit { it[KEY_VISION_ENABLED] = enabled }
    }

    // v1.25: 视觉辅助模型 ID
    suspend fun saveVisionModelId(modelId: String?) {
        store.edit { if (modelId != null) it[KEY_VISION_MODEL_ID] = modelId else it.remove(KEY_VISION_MODEL_ID) }
    }

    // v1.25: 视觉辅助供应商 ID
    suspend fun saveVisionProviderId(providerId: String?) {
        store.edit { if (providerId != null) it[KEY_VISION_PROVIDER_ID] = providerId else it.remove(KEY_VISION_PROVIDER_ID) }
    }

    /**
     * M3: 原子更新多 Agent 配置,避免读-改-写竞态。
     * 在 DataStore edit 事务内读取当前值、应用变换、写回。
     *
     * 注意:[MultiAgentConfig.reviewModelId] 与 [MultiAgentConfig.llmReviewEnabled] 为 @Transient,
     * 不随 JSON 序列化 —— 修改这两个字段需用 [saveReviewModelId] / [saveLlmReviewEnabled],
     * 而非本方法(本方法的 block 中对它们的修改不会持久化)。
     */
    suspend fun updateMultiAgentConfig(block: (MultiAgentConfig) -> MultiAgentConfig) {
        store.edit { prefs ->
            val current =
                decodePrefsOrNull(prefs[KEY_MULTI_AGENT_CONFIG], MultiAgentConfig.serializer(), "MultiAgentConfig")
                    ?: MultiAgentConfig()
            prefs[KEY_MULTI_AGENT_CONFIG] = AppJson.encodeToString(MultiAgentConfig.serializer(), block(current))
        }
    }

    /**
     * v1.201: 保存 LLM 综合评审使用的模型 id。
     * @param modelId 模型 id;null 清除设置,回退到 active provider 的默认模型
     */
    suspend fun saveReviewModelId(modelId: String?) {
        store.edit { if (modelId != null) it[KEY_MULTI_AGENT_REVIEW_MODEL] = modelId else it.remove(KEY_MULTI_AGENT_REVIEW_MODEL) }
    }

    /**
     * v1.201: 保存全局 LLM 综合评审开关。
     * 关闭时 LLM_REVIEW 聚合策略自动降级为 EXPERT_REVIEW。
     */
    suspend fun saveLlmReviewEnabled(enabled: Boolean) {
        store.edit { it[KEY_MULTI_AGENT_LLM_REVIEW_ENABLED] = enabled }
    }

    suspend fun saveMcpToken(serverId: String, token: io.zer0.muse.mcp.McpTokenInfo) {
        store.edit {
            it[stringPreferencesKey("mcp_token_$serverId")] =
                AppJson.encodeToString(
                    io.zer0.muse.mcp.McpTokenInfo.serializer(),
                    token.copy(
                        accessToken = SecureKeyStore.encrypt(token.accessToken),
                        refreshToken = SecureKeyStore.encrypt(token.refreshToken),
                    ),
                )
        }
    }

    suspend fun getMcpToken(serverId: String): io.zer0.muse.mcp.McpTokenInfo? {
        return decodePrefsOrNull(
            store.data.first()[stringPreferencesKey("mcp_token_$serverId")],
            io.zer0.muse.mcp.McpTokenInfo.serializer(),
            "McpToken($serverId)",
        )?.let {
                t ->
            t.copy(accessToken = SecureKeyStore.decrypt(t.accessToken), refreshToken = SecureKeyStore.decrypt(t.refreshToken))
        }
    }

    suspend fun clearMcpToken(serverId: String) {
        store.edit { it.remove(stringPreferencesKey("mcp_token_$serverId")) }
    }

    suspend fun saveOnboardingShown() {
        store.edit {
            it[KEY_ONBOARDING_SHOWN] = true
            it.remove(KEY_ONBOARDING_PAGE)
            it.remove(KEY_ONBOARDING_PROVIDER_SKIPPED)
            it.remove(KEY_ONBOARDING_VERIFIED_PROVIDER)
        }
    }

    internal suspend fun readOnboardingResume(): OnboardingResume {
        val prefs = store.data.first()
        val id = prefs[KEY_ONBOARDING_VERIFIED_PROVIDER]
        val modelId = prefs[KEY_SELECTED_MODEL]
        val connection = if (id != null && id == prefs[KEY_ACTIVE_PROVIDER_ID] && modelId != null) {
            prefs[KEY_PROVIDERS]?.let { decodeProviders(it) }
                ?.firstOrNull { it.id == id && it.enabled && (it.allowMissingApiKey || it.apiKey.isNotBlank()) }
                ?.takeIf { provider -> provider.models.any { it.id == modelId } }
                ?.let { VerifiedOnboardingConnection(it, modelId) }
        } else {
            null
        }
        return OnboardingResume(
            progress = OnboardingProgress(
                page = prefs[KEY_ONBOARDING_PAGE] ?: OnboardingProgress.WELCOME,
                providerSkipped = prefs[KEY_ONBOARDING_PROVIDER_SKIPPED] == true,
            ),
            connection = connection,
        )
    }

    internal suspend fun saveOnboardingProgress(progress: OnboardingProgress) {
        store.edit { prefs ->
            if (prefs[KEY_ONBOARDING_SHOWN] == true) return@edit
            prefs[KEY_ONBOARDING_PAGE] = progress.page
            prefs[KEY_ONBOARDING_PROVIDER_SKIPPED] = progress.providerSkipped
        }
    }

    internal suspend fun saveVerifiedOnboardingConnection(config: ProviderConfig, modelId: String) {
        require(config.models.any { it.id == modelId })
        store.edit { prefs ->
            check(prefs[KEY_ONBOARDING_SHOWN] != true)
            upsertProviderIn(prefs, config)
            prefs[KEY_ACTIVE_PROVIDER_ID] = config.id
            prefs[KEY_SELECTED_MODEL] = modelId
            prefs[KEY_ONBOARDING_VERIFIED_PROVIDER] = config.id
            prefs.remove(KEY_ONBOARDING_PROVIDER_SKIPPED)
        }
        io.zer0.ai.core.ModelListCache.invalidate(config.id)
        ProviderConfigChangeBus.notifyChanged()
    }

    // v1.95: 保存系统语音识别首次提示是否已展示
    suspend fun saveAsrTipShown(shown: Boolean) = appearance.saveAsrTipShown(shown)

    // v1.95: 保存表情包库开关
    suspend fun saveStickerEnabled(enabled: Boolean) {
        store.edit { it[KEY_STICKER_ENABLED] = enabled }
    }

    // v2.x: 保存表情包发送频率档位(occasionally/normal/frequent;其他值收束为 normal)
    suspend fun saveStickerFrequency(frequency: String) {
        val normalized =
            when (frequency) {
                STICKER_FREQ_OCCASIONALLY, STICKER_FREQ_FREQUENT -> frequency
                else -> STICKER_FREQ_NORMAL
            }
        store.edit { it[KEY_STICKER_FREQUENCY] = normalized }
    }

    // v2.x: 保存会话内存缓存上限(2..12 收束)
    suspend fun saveSessionCacheSize(size: Int) {
        store.edit { it[KEY_SESSION_CACHE_SIZE] = size.coerceIn(2, 12) }
    }

    suspend fun addProvider(config: ProviderConfig) {
        store.edit {
                prefs ->
            val list = decodePrefsOrNull(prefs[KEY_PROVIDERS], ListSerializer(ProviderConfig.serializer()), "Providers(add)") ?: emptyList()
            prefs[KEY_PROVIDERS] = encodeProviders(list + config)
        }
        auditLogger.log(
            category = "user_action",
            action = "add_provider",
            target = config.id,
            detail = mapOf("display_name" to config.displayName),
        )
    }

    /**
     * v2.0: 幂等保存供应商 — 同 id 已存在则整体替换,不存在则追加。
     *
     * 已有 id 需要沿用，避免旧会话的供应商引用断开。
     */
    suspend fun upsertProvider(config: ProviderConfig) {
        store.edit { prefs -> upsertProviderIn(prefs, config) }
    }

    private suspend fun upsertProviderIn(prefs: MutablePreferences, config: ProviderConfig) {
        val list = decodePrefsOrNull(
            prefs[KEY_PROVIDERS],
            ListSerializer(ProviderConfig.serializer()),
            "Providers(upsert)",
        ) ?: emptyList()
        val updated = if (list.any { it.id == config.id }) {
            list.map { if (it.id == config.id) config else it }
        } else {
            list + config
        }
        prefs[KEY_PROVIDERS] = encodeProviders(updated)
    }

    /**
     * v1.0.18: 原子「不存在才添加」— 同 id 已存在则跳过,避免自动注入与引导页保存竞态产生重复。
     *
     * 与 [addProvider] 区别:在单个 [store.edit] 事务内读-检查-写,保证幂等。
     * 供 SiliconFlow 免费供应商自动注入使用。
     *
     * @return true 表示新添加;false 表示同 id 已存在,跳过
     */
    private suspend fun addProviderIfAbsent(config: ProviderConfig): Boolean {
        var added = false
        store.edit { prefs ->
            val list =
                decodePrefsOrNull(
                    prefs[KEY_PROVIDERS],
                    ListSerializer(ProviderConfig.serializer()),
                    "Providers(addIfAbsent)",
                ) ?: emptyList()
            if (list.none { it.id == config.id }) {
                prefs[KEY_PROVIDERS] = encodeProviders(list + config)
                added = true
            }
        }
        return added
    }

    suspend fun updateProvider(config: ProviderConfig) {
        store.edit { prefs ->
            val list =
                decodePrefsOrNull(
                    prefs[KEY_PROVIDERS],
                    ListSerializer(ProviderConfig.serializer()),
                    "Providers(update)",
                ) ?: emptyList()
            val previous = list.firstOrNull { it.id == config.id }
            prefs[KEY_PROVIDERS] = encodeProviders(list.map { if (it.id == config.id) config else it })
            cleanupReferencesToRemovedModels(prefs, config, previous, list)
        }
        // v1.132: 失效模型列表缓存(baseUrl/apiKey 可能已变更)
        io.zer0.ai.core.ModelListCache.invalidate(config.id)
        // 供应商端点/密钥/模型列表已变:让由配置派生的缓存(如 embedding Provider)自行失效
        ProviderConfigChangeBus.notifyChanged()
        // P2-4: 审计日志 — 修改 Provider(含密钥/端点)
        auditLogger.log(
            category = "user_action",
            action = "update_provider",
            target = config.id,
            detail = mapOf("display_name" to config.displayName),
        )
    }

    /**
     * 保存 Provider 后,清掉指向「本次被删除的模型」的引用。
     *
     * 被删模型 id = 旧模型列表 - 新模型列表;同名模型仍存在于其他 Provider 时不算被删
     * (中转站与官方共用模型 id 很常见,直接置空会把本来可用的选择误删)。
     */
    private suspend fun cleanupReferencesToRemovedModels(
        prefs: MutablePreferences,
        config: ProviderConfig,
        previous: ProviderConfig?,
        allProviders: List<ProviderConfig>,
    ) {
        val previousModelIds = previous?.models?.map { it.id }.orEmpty()
        val currentModelIds = config.models.map { it.id }.toSet()
        val removedModelIds = previousModelIds.filterNot { it in currentModelIds }.toSet()
        if (removedModelIds.isEmpty()) return
        val retainedModelIds = allProviders
            .filterNot { it.id == config.id }
            .flatMap { provider -> provider.models.map { it.id } }
            .toSet()
        val references = readModelReferences(prefs)
        val cleaned = cleanupRemovedModelReferences(
            providerId = config.id,
            removedModelIds = removedModelIds,
            retainedModelIds = retainedModelIds,
            references = references,
        )
        if (cleaned == references) return
        writeModelReferences(prefs, cleaned)
        Logger.i(
            "SettingsRepository",
            "Provider ${config.id} 删除模型 ${removedModelIds.joinToString(",")},已清理指向它们的引用",
        )
    }

    /** 读出所有「引用具体模型 ID」的配置(删模型后需要整体回写)。 */
    private fun readModelReferences(prefs: MutablePreferences): ModelReferences = ModelReferences(
        imageGenConfig =
        decodePrefsOrNull(prefs[KEY_IMAGE_GEN_CONFIG], ImageGenConfig.serializer(), "ImageGenConfig(updateProvider)")
            ?: ImageGenConfig(),
        videoGenConfig =
        decodePrefsOrNull(prefs[KEY_VIDEO_GEN_CONFIG], VideoGenConfig.serializer(), "VideoGenConfig(updateProvider)")
            ?: VideoGenConfig(),
        taskRoutingConfig =
        decodePrefsOrNull(
            prefs[KEY_TASK_ROUTING_CONFIG],
            TaskRoutingConfig.serializer(),
            "TaskRoutingConfig(updateProvider)",
        ) ?: TaskRoutingConfig(),
        utilityModelBinding =
        decodePrefsOrNull(
            prefs[KEY_UTILITY_MODEL_BINDING],
            UtilityModelBinding.serializer(),
            "UtilityModelBinding(updateProvider)",
        ),
        utilityLargeModelBinding =
        decodePrefsOrNull(
            prefs[KEY_UTILITY_LARGE_MODEL_BINDING],
            UtilityModelBinding.serializer(),
            "UtilityLargeModelBinding(updateProvider)",
        ),
        ragConfig =
        decodePrefsOrNull(prefs[KEY_RAG_CONFIG], RagConfig.serializer(), "RagConfig(updateProvider)")
            ?: RagConfig(),
        visionModelId = prefs[KEY_VISION_MODEL_ID],
    )

    /** 回写 [readModelReferences] 读出的配置(只写给有变化的实现,避免无意义写入)。 */
    private fun writeModelReferences(prefs: MutablePreferences, references: ModelReferences) {
        prefs[KEY_IMAGE_GEN_CONFIG] =
            AppJson.encodeToString(ImageGenConfig.serializer(), references.imageGenConfig)
        prefs[KEY_VIDEO_GEN_CONFIG] =
            AppJson.encodeToString(VideoGenConfig.serializer(), references.videoGenConfig)
        prefs[KEY_TASK_ROUTING_CONFIG] =
            AppJson.encodeToString(TaskRoutingConfig.serializer(), references.taskRoutingConfig)
        writeModelBinding(prefs, KEY_UTILITY_MODEL_BINDING, references.utilityModelBinding)
        writeModelBinding(prefs, KEY_UTILITY_LARGE_MODEL_BINDING, references.utilityLargeModelBinding)
        prefs[KEY_RAG_CONFIG] =
            AppJson.encodeToString(RagConfig.serializer(), references.ragConfig)
        writeNullablePreference(prefs, KEY_VISION_MODEL_ID, references.visionModelId)
    }

    private fun writeModelBinding(prefs: MutablePreferences, key: Preferences.Key<String>, binding: UtilityModelBinding?) {
        if (binding == null) {
            prefs.remove(key)
        } else {
            prefs[key] = AppJson.encodeToString(UtilityModelBinding.serializer(), binding)
        }
    }

    suspend fun deleteProvider(id: String) {
        require(id.isNotBlank()) { "provider id must not be blank" }
        store.edit { prefs ->
            val providers =
                decodePrefsOrNull(
                    prefs[KEY_PROVIDERS],
                    ListSerializer(ProviderConfig.serializer()),
                    "Providers(delete)",
                ) ?: emptyList()
            val result =
                cleanupProviderReferences(
                    providers = providers,
                    deletedProviderId = id,
                    activeProviderId = prefs[KEY_ACTIVE_PROVIDER_ID],
                    selectedModelId = prefs[KEY_SELECTED_MODEL],
                    toolModelId = prefs[KEY_TOOL_MODEL_ID],
                    subagentModelId = prefs[KEY_SUBAGENT_MODEL_ID],
                    compressModelId = prefs[KEY_COMPRESS_MODEL_ID],
                    visionModelId = prefs[KEY_VISION_MODEL_ID],
                    visionProviderId = prefs[KEY_VISION_PROVIDER_ID],
                    utilityModelBinding =
                    decodePrefsOrNull(
                        prefs[KEY_UTILITY_MODEL_BINDING],
                        UtilityModelBinding.serializer(),
                        "UtilityModelBinding(deleteProvider)",
                    ),
                    utilityLargeModelBinding =
                    decodePrefsOrNull(
                        prefs[KEY_UTILITY_LARGE_MODEL_BINDING],
                        UtilityModelBinding.serializer(),
                        "UtilityLargeModelBinding(deleteProvider)",
                    ),
                    sessionModelOverrides =
                    decodePrefsOrNull(
                        prefs[KEY_SESSION_MODEL_OVERRIDES],
                        sessionModelOverrideSerializer,
                        "SessionModelOverrides(deleteProvider)",
                    ) ?: emptyMap(),
                    sessionProviderOverrides =
                    decodePrefsOrNull(
                        prefs[KEY_SESSION_PROVIDER_OVERRIDES],
                        sessionModelOverrideSerializer,
                        "SessionProviderOverrides(deleteProvider)",
                    ) ?: emptyMap(),
                    imageGenConfig =
                    decodePrefsOrNull(
                        prefs[KEY_IMAGE_GEN_CONFIG],
                        ImageGenConfig.serializer(),
                        "ImageGenConfig(deleteProvider)",
                    ) ?: ImageGenConfig(),
                    videoGenConfig =
                    decodePrefsOrNull(
                        prefs[KEY_VIDEO_GEN_CONFIG],
                        VideoGenConfig.serializer(),
                        "VideoGenConfig(deleteProvider)",
                    ) ?: VideoGenConfig(),
                    taskRoutingConfig =
                    decodePrefsOrNull(
                        prefs[KEY_TASK_ROUTING_CONFIG],
                        TaskRoutingConfig.serializer(),
                        "TaskRoutingConfig(deleteProvider)",
                    ) ?: TaskRoutingConfig(),
                    ragConfig =
                    decodePrefsOrNull(
                        prefs[KEY_RAG_CONFIG],
                        RagConfig.serializer(),
                        "RagConfig(deleteProvider)",
                    ) ?: RagConfig(),
                )
            prefs[KEY_PROVIDERS] = encodeProviders(result.providers)
            writeNullablePreference(prefs, KEY_ACTIVE_PROVIDER_ID, result.activeProviderId)
            writeNullablePreference(prefs, KEY_SELECTED_MODEL, result.selectedModelId)
            writeNullablePreference(prefs, KEY_TOOL_MODEL_ID, result.toolModelId)
            writeNullablePreference(prefs, KEY_SUBAGENT_MODEL_ID, result.subagentModelId)
            writeNullablePreference(prefs, KEY_COMPRESS_MODEL_ID, result.compressModelId)
            writeNullablePreference(prefs, KEY_VISION_MODEL_ID, result.visionModelId)
            writeNullablePreference(prefs, KEY_VISION_PROVIDER_ID, result.visionProviderId)
            // v2.x: 辅助模型绑定(被删 Provider 的绑定置空)
            if (result.utilityModelBinding != null) {
                prefs[KEY_UTILITY_MODEL_BINDING] = AppJson.encodeToString(UtilityModelBinding.serializer(), result.utilityModelBinding)
            } else {
                prefs.remove(KEY_UTILITY_MODEL_BINDING)
            }
            if (result.utilityLargeModelBinding != null) {
                prefs[KEY_UTILITY_LARGE_MODEL_BINDING] =
                    AppJson.encodeToString(
                        UtilityModelBinding.serializer(),
                        result.utilityLargeModelBinding,
                    )
            } else {
                prefs.remove(KEY_UTILITY_LARGE_MODEL_BINDING)
            }
            writeMapPreference(prefs, KEY_SESSION_MODEL_OVERRIDES, result.sessionModelOverrides)
            writeMapPreference(prefs, KEY_SESSION_PROVIDER_OVERRIDES, result.sessionProviderOverrides)
            prefs[KEY_IMAGE_GEN_CONFIG] =
                AppJson.encodeToString(
                    ImageGenConfig.serializer(),
                    result.imageGenConfig,
                )
            prefs[KEY_VIDEO_GEN_CONFIG] =
                AppJson.encodeToString(
                    VideoGenConfig.serializer(),
                    result.videoGenConfig,
                )
            prefs[KEY_TASK_ROUTING_CONFIG] =
                AppJson.encodeToString(
                    TaskRoutingConfig.serializer(),
                    result.taskRoutingConfig,
                )
            // RAG 的云端 embedding 引用同步清理:此前 cloudProviderId 会永久指向已删供应商
            prefs[KEY_RAG_CONFIG] =
                AppJson.encodeToString(
                    RagConfig.serializer(),
                    result.ragConfig,
                )
        }
        // v1.132: 失效模型列表缓存
        io.zer0.ai.core.ModelListCache.invalidate(id)
        // 供应商列表/模型已变:让由配置派生的缓存(如 embedding Provider)自行失效
        ProviderConfigChangeBus.notifyChanged()
        // P2-4: 审计日志 — 用户删除 Provider(fire-and-forget,失败不影响业务)
        auditLogger.log(
            category = "user_action",
            action = "delete_provider",
            target = id,
        )
    }

    suspend fun setActiveProvider(id: String) {
        store.edit { it[KEY_ACTIVE_PROVIDER_ID] = id }
    }

    suspend fun saveSelectedModel(modelId: String?) {
        store.edit { if (modelId != null) it[KEY_SELECTED_MODEL] = modelId else it.remove(KEY_SELECTED_MODEL) }
    }

    /** 保存单个会话的模型覆盖；传 null 清除覆盖并回退全局默认模型。 */
    suspend fun saveSessionModelOverride(sessionId: String, modelId: String?) {
        saveSessionOverride(KEY_SESSION_MODEL_OVERRIDES, "SessionModelOverrides(save)", sessionId, modelId)
    }

    /** 保存单个会话的 Provider 覆盖；传 null 清除覆盖并回退全局默认 Provider。 */
    suspend fun saveSessionProviderOverride(sessionId: String, providerId: String?) {
        saveSessionOverride(KEY_SESSION_PROVIDER_OVERRIDES, "SessionProviderOverrides(save)", sessionId, providerId)
    }

    private fun writeNullablePreference(
        prefs: androidx.datastore.preferences.core.MutablePreferences,
        key: Preferences.Key<String>,
        value: String?,
    ) {
        if (value.isNullOrBlank()) prefs.remove(key) else prefs[key] = value
    }

    private fun writeMapPreference(
        prefs: androidx.datastore.preferences.core.MutablePreferences,
        key: Preferences.Key<String>,
        value: Map<String, String>,
    ) {
        if (value.isEmpty()) {
            prefs.remove(key)
        } else {
            prefs[key] = AppJson.encodeToString(sessionModelOverrideSerializer, value)
        }
    }

    private suspend fun saveSessionOverride(key: Preferences.Key<String>, keyName: String, sessionId: String, value: String?) {
        store.edit { prefs ->
            val overrides =
                decodePrefsOrNull(prefs[key], sessionModelOverrideSerializer, keyName)
                    ?.toMutableMap() ?: mutableMapOf()
            if (value.isNullOrBlank()) overrides.remove(sessionId) else overrides[sessionId] = value
            if (overrides.isEmpty()) {
                prefs.remove(key)
            } else {
                prefs[key] = AppJson.encodeToString(sessionModelOverrideSerializer, overrides)
            }
        }
    }

    /** v1.60-A: 保存工具模型 id(null 表示清除,沿用主对话模型)。 */
    suspend fun saveToolModel(modelId: String?) {
        store.edit { if (modelId != null) it[KEY_TOOL_MODEL_ID] = modelId else it.remove(KEY_TOOL_MODEL_ID) }
    }

    /** v2.x: 保存小工具模型绑定(null 表示清除,沿用主对话模型)。 */
    suspend fun saveUtilityModelBinding(binding: UtilityModelBinding?) {
        store.edit { prefs ->
            if (binding != null) {
                prefs[KEY_UTILITY_MODEL_BINDING] = AppJson.encodeToString(UtilityModelBinding.serializer(), binding)
            } else {
                prefs.remove(KEY_UTILITY_MODEL_BINDING)
            }
        }
    }

    /** v2.x: 保存大工具模型绑定(null 表示清除,级联复用小工具模型)。 */
    suspend fun saveUtilityLargeModelBinding(binding: UtilityModelBinding?) {
        store.edit { prefs ->
            if (binding != null) {
                prefs[KEY_UTILITY_LARGE_MODEL_BINDING] = AppJson.encodeToString(UtilityModelBinding.serializer(), binding)
            } else {
                prefs.remove(KEY_UTILITY_LARGE_MODEL_BINDING)
            }
        }
    }

    /** v1.0.52: 保存自定义压缩 prompt(null 或空串表示恢复默认)。 */
    suspend fun saveCustomCompressPrompt(prompt: String?) {
        store.edit { if (!prompt.isNullOrBlank()) it[KEY_CUSTOM_COMPRESS_PROMPT] = prompt else it.remove(KEY_CUSTOM_COMPRESS_PROMPT) }
    }

    /** v1.0.52: 保存自定义对话命名 prompt(null 或空串表示恢复默认)。 */
    suspend fun saveCustomTitlePrompt(prompt: String?) {
        store.edit { if (!prompt.isNullOrBlank()) it[KEY_CUSTOM_TITLE_PROMPT] = prompt else it.remove(KEY_CUSTOM_TITLE_PROMPT) }
    }

    /** v1.0.47: 保存 Token 估算开关。 */
    suspend fun saveTokenEstimateEnabled(enabled: Boolean) = chatSettings.saveTokenEstimateEnabled(enabled)

    /** v1.0.47 P5-2: 保存长文本粘贴转文件开关。 */
    suspend fun savePasteAsFileEnabled(enabled: Boolean) = chatSettings.savePasteAsFileEnabled(enabled)

    /** v1.0.47 P5-2: 保存长文本粘贴转文件阈值(字符数)。 */
    suspend fun savePasteAsFileThreshold(threshold: Int) = chatSettings.savePasteAsFileThreshold(threshold)

    /** P1-4: 保存楼层式上下文限制开关。 */
    suspend fun saveFloorLimiterEnabled(enabled: Boolean) = chatSettings.saveFloorLimiterEnabled(enabled)

    /** P1-4: 保存楼层式上下文限制楼层数。 */
    suspend fun saveFloorLimit(limit: Int) = chatSettings.saveFloorLimit(limit)

    /** v2.x: 工具轮次上限(0=无限制)。 */
    suspend fun saveToolLoopMaxRounds(limit: Int) = chatSettings.saveToolLoopMaxRounds(limit)

    /** v2.x: 读取工具轮次上限(0=无限制),工具循环构建前调用。 */
    suspend fun getToolLoopMaxRounds(): Int = toolLoopMaxRoundsFlow.first()

    /** C3: 记录一次会话浏览(去重置顶,超容量裁剪,供"最近浏览"快速找回)。 */
    suspend fun recordSessionViewed(sessionId: String) = chatSettings.recordSessionViewed(sessionId)

    /**
     * v1.60-C: 保存应用界面语言(system / zh / en)。
     *
     * v1.131: 同步写入 [languageSyncCache],确保 [getLanguageSync] 立即返回最新值,
     * 避免下次冷启动 attachBaseContext 时主线程 runBlocking 读 DataStore 的 ANR 风险。
     */
    suspend fun saveLanguage(lang: String) = appSettings.saveLanguage(lang)

    /**
     * v1.131: 同步读取语言设置(从 SharedPreferences 快速缓存)。
     *
     * 用于 [io.zer0.muse.MainActivity.attachBaseContext] 等必须在主线程同步拿到语言值的场景,
     * 替代旧 `runBlocking { languageFlow.first() }` — 后者在 DataStore 首次冷启动读盘时
     * 可能产生 50-200ms 主线程阻塞,极端情况下触发 ANR。
     *
     * 缓存策略:
     *  - 写入:[saveLanguage] 同步写 SP + DataStore(DataStore 为 source of truth)
     *  - 读取:本方法直接读 SP,无 IO 阻塞
     *  - 迁移:首次构造时若 SP 为空,异步从 DataStore 同步一次到 SP(见 init 块)
     */
    fun getLanguageSync(): String = appSettings.getLanguageSync()

    /** 功能2: 读取指定会话的输入草稿(无草稿返回空串)。 */
    suspend fun loadChatDraft(sessionId: String): String {
        return store.data.first().let { prefs ->
            val drafts =
                decodePrefsOrNull(
                    prefs[KEY_CHAT_DRAFTS],
                    MapSerializer(String.serializer(), String.serializer()),
                    "ChatDrafts",
                ) ?: emptyMap()
            drafts[sessionId] ?: ""
        }
    }

    /** R-UI-02: 读取上次用户正在查看的任务会话 id(可能为 null)。 */
    suspend fun getViewedSessionId(): String? = store.data.first()[KEY_VIEWED_SESSION_ID]

    /**
     * v2.6.7 修复（用户反馈：杀后台后回不到原位置）:
     * 读取某会话上次停留的消息索引与偏移。
     *
     * 原实现只把滚动位置缓存在 ViewModel 内存里（`ChatUiState.listFirstVisibleItemIndex`），
     * 进程一旦被杀就归零，重建后落到列表首条。这里改为随会话 id 一起落盘。
     *
     * @return index to offset，未记录时返回 null
     */
    suspend fun getChatScrollPosition(sessionId: String): Pair<Int, Int>? {
        if (sessionId.isBlank()) return null
        val prefs = store.data.first()
        // 两个键必须同时存在才算有效记录，单边缺失当作未记录。
        return prefs[chatScrollIndexKey(sessionId)]?.let { idx ->
            idx to (prefs[chatScrollOffsetKey(sessionId)] ?: 0)
        }
    }

    /** v2.6.7: 持久化某会话的滚动位置。index<0 时清除。 */
    suspend fun saveChatScrollPosition(sessionId: String, index: Int, offset: Int) {
        if (sessionId.isBlank()) return
        store.edit { prefs ->
            if (index < 0) {
                prefs.remove(chatScrollIndexKey(sessionId))
                prefs.remove(chatScrollOffsetKey(sessionId))
            } else {
                prefs[chatScrollIndexKey(sessionId)] = index
                prefs[chatScrollOffsetKey(sessionId)] = offset.coerceAtLeast(0)
            }
        }
    }

    private fun chatScrollIndexKey(sessionId: String) = intPreferencesKey("chat_scroll_index_$sessionId")

    private fun chatScrollOffsetKey(sessionId: String) = intPreferencesKey("chat_scroll_offset_$sessionId")

    /** R-UI-02: 持久化当前查看的会话 id;null/空串时清除。 */
    suspend fun saveViewedSessionId(id: String?) {
        store.edit { prefs ->
            if (id.isNullOrBlank()) prefs.remove(KEY_VIEWED_SESSION_ID) else prefs[KEY_VIEWED_SESSION_ID] = id
        }
    }

    /** R-UI-02: 读取正在生成的会话 id(用于恢复时不改写查看焦点)。 */
    suspend fun getGeneratingSessionId(): String? = store.data.first()[KEY_GENERATING_SESSION_ID]

    /** R-UI-02: 持久化正在生成的会话 id;null/空串时清除。 */
    suspend fun saveGeneratingSessionId(id: String?) {
        store.edit { prefs ->
            if (id.isNullOrBlank()) prefs.remove(KEY_GENERATING_SESSION_ID) else prefs[KEY_GENERATING_SESSION_ID] = id
        }
    }

    /** v1.x: 读取上次问候语个性化提醒通知的日期(YYYY-MM-DD,无则 null)。 */
    suspend fun getLastGreetingNotifyDate(): String? = store.data.first()[KEY_LAST_GREETING_NOTIFY_DATE]

    /** v1.x: 记录问候语个性化提醒通知日期。 */
    suspend fun saveLastGreetingNotifyDate(date: String) {
        store.edit { prefs -> prefs[KEY_LAST_GREETING_NOTIFY_DATE] = date }
    }

    /** v1.x: 读取问候语 LLM 生成结果缓存(格式 "date|hint",无则 null)。 */
    suspend fun getGreetingHintCache(): String? = store.data.first()[KEY_GREETING_HINT_CACHE]

    /** v1.x: 保存问候语 LLM 生成结果缓存。 */
    suspend fun saveGreetingHintCache(value: String) {
        store.edit { prefs -> prefs[KEY_GREETING_HINT_CACHE] = value }
    }

    /**
     * 获取当前选中的 [Model](从激活 Provider 的 models 中按 selectedModelId 查找)。
     * selectedModelId 为空时回退到激活 Provider 的首个模型。
     * 无激活 Provider 或模型列表为空时返回 null。
     */
    suspend fun getSelectedModel(): Model? {
        val config = get() ?: return null
        val modelId = selectedModelIdFlow.first()
        return config.models.firstOrNull { it.id == modelId } ?: config.models.firstOrNull()
    }

    /**
     * 按 ID 查找已配置且启用的供应商。
     *
     * 停用的供应商等同于不存在:调用方拿到 null 后走各自的"未配置"分支,
     * 而不是拿一份用户已经关掉的配置继续发请求。
     */
    suspend fun getProviderById(id: String): ProviderConfig? = providersFlow.first().firstOrNull { it.id == id && it.enabled }

    suspend fun markOnboardingShown() = saveOnboardingShown()

    /**
     * 当前生效的供应商:激活项优先,其次第一个启用的供应商。
     *
     * 全部停用或根本未配置时返回 null —— 不硬取第一个,让调用方显式处理"没有可用供应商"。
     */
    override suspend fun get(): ProviderConfig? {
        val enabledProviders = providersFlow.first().filter { it.enabled }
        if (enabledProviders.isEmpty()) return null
        val activeId = activeProviderIdFlow.first()
        return enabledProviders.firstOrNull { it.id == activeId } ?: enabledProviders.first()
    }

    /**
     * v2.2.1: [ProviderConfigStore] 首选回退 — 后台任务用"当前选中模型"而非激活 Provider 首个模型。
     */
    override suspend fun getPreferredModel(): Model? = getSelectedModel()

    override suspend fun getOutputGuidance(): String =
        io.zer0.muse.data.assistant.SpeechGuidePolicy.instruction(
            io.zer0.muse.data.assistant.SpeechGuideStore.of(appContext).style(),
        )

    /** v1.54: 全部 Provider 列表(用于 embedding provider 选择)。 */
    override suspend fun getAllProviders(): List<ProviderConfig> = providersFlow.first()

    /**
     * v2.6.2（Codex 登录修复）: 存量 Codex 供应商自愈。
     *
     * 背景:旧版从 id_token 顶层读 `chatgpt_account_id`（实际嵌套在
     * `https://api.openai.com/auth` 命名空间下），恒为 null，导致已登录用户的
     * provider 的 customHeaders 里从未写入 `ChatGPT-Account-ID`。本方法在启动时
     * 扫描已存 OAuth token 的 provider，从加密存储的 id_token 现解析并补写该头，
     * 让老用户无需重新登录即可恢复。
     *
     * 幂等:仅当 headers 缺 ChatGPT-Account-ID 且能解析出 account-id 时写回；
     * 无 OAuth 存储 / 解析失败 / 已有该头时不动。
     *
     * @return 实际修复的 provider 数量
     */
    suspend fun healCodexAccountHeadersIfNeeded(): Int {
        val store = io.zer0.muse.auth.OAuthManager.secureStoreOrNull() ?: return 0
        var healed = 0
        providersFlow.first().forEach { provider ->
            // 仅处理配置了 OAuth 的 OpenAI 系供应商（Codex 预设 type=OPENAI）
            if (provider.oauthConfig == null) return@forEach
            if (provider.type != io.zer0.ai.core.ProviderType.OPENAI) return@forEach
            val bundle = runCatching { store.getOAuthToken(provider.id) }.getOrNull() ?: return@forEach
            // id_token 优先（标准来源）；缺失时回退 access_token ——
            // Codex 的 access_token 同样是 JWT，内含同一个命名空间 claim。
            val accountId = io.zer0.muse.auth.parseChatGptAccountId(bundle.idToken)
                ?: io.zer0.muse.auth.parseChatGptAccountId(bundle.accessToken)
            if (accountId.isNullOrBlank()) return@forEach
            val specific = provider.resolvedSpecific() as? io.zer0.ai.core.ProviderSpecificConfig.OpenAI
                ?: return@forEach
            if (specific.customHeaders["ChatGPT-Account-ID"] == accountId) return@forEach
            val updated = specific.copy(
                customHeaders = specific.customHeaders +
                    mapOf("ChatGPT-Account-ID" to accountId, "originator" to "muse"),
            )
            try {
                updateProvider(provider.copy(specific = updated))
                healed++
                Logger.i(
                    "SettingsRepository",
                    "Codex 账号头自愈: provider=${provider.id} account=${accountId.take(8)}…",
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w("SettingsRepository", "Codex 账号头自愈写入失败: ${e.message}", e)
            }
        }
        return healed
    }

    private suspend fun migrateLegacyProviderIfNeeded() {
        // M-SR5: AtomicBoolean 保证迁移只执行一次,避免并发首调时
        // 两个协程同时观察到 providers 为空而重复 addProvider(旧 JSON 会被解析两次)
        if (!migrationDone.compareAndSet(false, true)) return
        if (providersFlow.first().isNotEmpty()) return
        val legacy = store.data.first()[KEY_PROVIDER_LEGACY]
        if (legacy != null) {
            runCatching { AppJson.decodeFromString(ProviderConfig.serializer(), legacy) }.onSuccess { config ->
                addProvider(config)
                store.edit { it.remove(KEY_PROVIDER_LEGACY) }
            }
        }
    }

    /**
     * v2.x: 辅助模型绑定迁移 — 旧单 id 键(工具模型/子代理模型) → 带 provider 的绑定。
     *
     * 背景:v1.60-A 工具模型与 v2.0 子代理模型只存 model id,跨 Provider 按 id 匹配
     * 可能命中无关渠道的同名小模型(v1.0.62 压缩模型弃用的根因)。新绑定存
     * {providerId, modelId},迁移时从现有 providers 反查归属。
     *
     * 幂等:AtomicBoolean 只跑一次;新键已存在时不覆盖;旧键保留不删(支持回滚)。
     * 反查不到归属(Provider 已删)时跳过该条,不阻断启动。
     */
    /**
     * 把被旧版自动设为激活的免费供应商激活位让回去。
     *
     * 只在两个条件同时成立时动手：
     *  1. 当前激活位指向免费供应商；
     *  2. 列表里存在其他供应商（用户自己配的）。
     *
     * 没有其他供应商时不动 —— 那时候免费版是唯一能用的，让位只会把用户搞成“无模型可用”。
     * 幂等：让位一次后激活位不再指向免费版，下次调用直接返回。
     */
    private suspend fun releaseAutoActivatedFreeProvider() {
        runCatching {
            val providers = providersFlow.first()
            val activeId = activeProviderIdFlow.first()
            if (activeId != SiliconFlowFreeModels.PROVIDER_ID) return@runCatching
            val replacement = providers.firstOrNull { it.id != SiliconFlowFreeModels.PROVIDER_ID } ?: return@runCatching
            setActiveProvider(replacement.id)
            Logger.i("SettingsRepository", "激活位已从免费供应商让回用户配置的 ${replacement.id}")
        }.onFailure { Logger.w("SettingsRepository", "释放免费供应商激活位失败: ${it.message}") }
    }

    private suspend fun migrateLegacyUtilityBindingsIfNeeded() {
        if (!utilityBindingMigrationDone.compareAndSet(false, true)) return
        val prefs = store.data.first()
        val legacyTool = prefs[KEY_TOOL_MODEL_ID]
        val legacySubagent = prefs[KEY_SUBAGENT_MODEL_ID]
        val needSmall = prefs[KEY_UTILITY_MODEL_BINDING] == null && !legacyTool.isNullOrBlank()
        val needLarge = prefs[KEY_UTILITY_LARGE_MODEL_BINDING] == null && !legacySubagent.isNullOrBlank()
        if (!needSmall && !needLarge) return
        val providers = providersFlow.first()

        fun bind(modelId: String?): UtilityModelBinding? {
            if (modelId.isNullOrBlank()) return null
            val owner = providers.firstOrNull { p -> p.models.any { it.id == modelId } } ?: return null
            return UtilityModelBinding(providerId = owner.id, modelId = modelId)
        }
        val small = if (needSmall) bind(legacyTool) else null
        val large = if (needLarge) bind(legacySubagent) else null
        if (small == null && large == null) return
        store.edit { e ->
            if (small != null) e[KEY_UTILITY_MODEL_BINDING] = AppJson.encodeToString(UtilityModelBinding.serializer(), small)
            if (large != null) e[KEY_UTILITY_LARGE_MODEL_BINDING] = AppJson.encodeToString(UtilityModelBinding.serializer(), large)
        }
        Logger.i(
            "SettingsRepository",
            "legacy utility bindings migrated: small=${small?.providerId}/${small?.modelId}, large=${large?.providerId}/${large?.modelId}",
        )
    }

    private suspend fun activeProviderFromPrefs(prefs: Preferences): ProviderConfig? {
        // 停用供应商不参与运行时选择;全部停用等价于未配置(返回 null,不硬取第一个)
        val providers = prefs[KEY_PROVIDERS]?.let { decodeProviders(it) }?.filter { it.enabled } ?: return null
        if (providers.isEmpty()) return null
        val activeId = prefs[KEY_ACTIVE_PROVIDER_ID]
        val active = if (activeId == null) {
            providers.firstOrNull()
        } else {
            providers.firstOrNull { it.id == activeId } ?: providers.firstOrNull()
        }
        return active?.let { enrichWithSpecDefaults(it) }
    }

    /**
     * v1.0.7: 三层合并 — 用 spec 默认模型列表丰富用户配置。
     *
     * specId 非空时,从 [presetProviders]
     * 查找 spec,把 spec 默认模型 + 用户 overlay 模型合并(同 id 用户优先)。
     * specId 为 null(纯自定义供应商)或 spec 未找到时原样返回。
     */
    private fun enrichWithSpecDefaults(config: ProviderConfig): ProviderConfig {
        val specId = config.specId ?: return config
        val spec = presetProviders.bySpecId(specId) ?: return config
        return ProviderSpecMerger.enrichConfig(config, spec)
    }

    /**
     * v1.0.7: 数据迁移 — 给已有 "preset_" 前缀 id 的配置推断 specId(幂等)。
     *
     * 旧数据(v1.0.6 及之前)反序列化后 specId=null,这里按 id 前缀补全:
     *  "preset_openai" → specId="openai"
     *  "preset_deepseek" → specId="deepseek"
     *
     * 幂等:已有 specId 的配置不受影响。纯自定义供应商(id 不以 "preset_" 开头)不受影响。
     * 下次 [updateProvider] 写入时 specId 自然持久化,后续读取不再需要推断。
     */
    private fun migrateSpecId(config: ProviderConfig): ProviderConfig {
        if (config.specId != null) return config
        if (!config.id.startsWith("preset_")) return config
        val inferred = config.id.removePrefix("preset_").ifBlank { null } ?: return config
        return config.copy(specId = inferred)
    }

    // ── v1.53-A2: 敏感字段(apiKey)透明加解密 ──────────────────────────
    // 写入 DataStore 前加密,读取后解密。ai 模块和 UI 无感知。
    // 旧版明文数据 decrypt 透传,下次写入时 encrypt 自动加密(无需显式迁移)。

    /** 加密每个 Provider 的 apiKey 后序列化为 JSON。 */
    private suspend fun encodeProviders(list: List<ProviderConfig>): String = AppJson.encodeToString(
        ListSerializer(ProviderConfig.serializer()),
        list.map { it.copy(apiKey = SecureKeyStore.encrypt(it.apiKey)) },
    )

    /**
     * 反序列化 JSON 后解密每个 Provider 的 apiKey。
     *
     * M-SR1: 解析失败不再静默吞异常 — 记录 Logger.w 便于诊断"配置突然丢失"问题,
     * 返回 null 让上游回退空列表(与 decodePrefsOrNull 行为一致)。
     *
     * 用 [resultOf] 而非 runCatching: block 内含 suspend 调用(SecureKeyStore.decrypt),
     * runCatching 会吞掉 CancellationException 破坏结构化并发,resultOf 会重抛。
     */
    private suspend fun decodeProviders(json: String): List<ProviderConfig>? = resultOf {
        AppJson.decodeFromString(ListSerializer(ProviderConfig.serializer()), json)
            .map { it.copy(apiKey = SecureKeyStore.decrypt(it.apiKey)) }
            // v1.0.7: 幂等迁移 — 给旧数据(v1.0.6 及之前,无 specId 字段)推断 specId
            .map { migrateSpecId(it) }
    }.onError { msg, t ->
        Logger.w("SettingsRepository", "Providers JSON 解析失败,回退 null: $msg", t)
    }.getOrNull()

    // ── 备份: 设置快照导出/导入 ─────────────────────────────────────

    /**
     * 备份用: 导出所有非敏感 DataStore 设置为 Map<String, String>。
     *
     * 敏感 key(PIN/MCP token/云备份凭据/代理密码等)被跳过,因为加密依赖设备级
     * SecureKeyStore,跨设备解密会失败。用户在恢复后需重新输入这些敏感配置。
     *
     * 供应商结构始终导出；默认移除凭据，[includeSecrets] 为 true 时才保留凭据，
     * 且 **必须解密后再写出**：盘上的 `providers_json` 里 apiKey 是 `enc_v1:` 密文，
     * 靠本机 Keystore 才能解开。
     * 直接把密文塞进备份，换机后 [decodeProviders] 解不开 → 供应商列表整体消失，
     * 用户看到的就是"勾了包含密钥却什么也没有"。这里逐条解密后重新序列化，
     * 才让"包含密钥"真正可用（代价：备份文件里是明文，UI 必须警示）。
     */
    suspend fun exportSettingsSnapshot(includeSecrets: Boolean = false): Map<String, String> {
        val prefs = store.data.first()
        val result = mutableMapOf<String, String>()
        // 安全的 string 类型 key
        val safeStringKeys = SettingsSnapshotPolicy.safeStringKeys
        val safeBooleanKeys = SettingsSnapshotPolicy.safeBooleanKeys
        val safeIntKeys = SettingsSnapshotPolicy.safeIntKeys
        val safeLongKeys = SettingsSnapshotPolicy.safeLongKeys
        val safeStringSetKeys = SettingsSnapshotPolicy.safeStringSetKeys
        for (name in safeStringKeys) {
            prefs[stringPreferencesKey(name)]?.let { result[name] = it }
        }
        prefs.asMap().forEach { (key, value) ->
            if (value !is String) return@forEach
            if (!key.name.startsWith(KEY_CHAT_BACKGROUND_ASSISTANT_PREFIX) &&
                !key.name.startsWith(KEY_CHAT_BACKGROUND_SESSION_PREFIX)
            ) {
                return@forEach
            }
            if (SettingsSnapshotPolicy.isSafeKey(key.name)) result[key.name] = value
        }
        for (name in safeBooleanKeys) {
            prefs[booleanPreferencesKey(name)]?.let { result["bool:$name"] = it.toString() }
        }
        for (name in safeIntKeys) {
            prefs[intPreferencesKey(name)]?.let { result["int:$name"] = it.toString() }
        }
        for (name in safeLongKeys) {
            prefs[longPreferencesKey(name)]?.let { result["long:$name"] = it.toString() }
        }
        // v2.6.9 fix (AUDIT §11.3-7): stringSet 类型此前完全没有导出循环，
        // 朋友圈收藏 / 相册收藏 永远进不了备份。编码见 [encodeStringSet]。
        for (name in safeStringSetKeys) {
            prefs[stringSetPreferencesKey(name)]?.let { set ->
                result[SettingsSnapshotPolicy.STRING_SET_PREFIX + name] = encodeStringSet(set)
            }
        }
        // 供应商结构始终进入快照；默认清除凭据，显式选择后才解密并保留密钥。
        prefs[KEY_PROVIDERS]?.let { raw ->
            val providers = ProviderBackupPolicy.decode(raw)
            if (providers == null) {
                Logger.w("SettingsRepository", "供应商配置解析失败;备份将省略该组配置")
            } else {
                val exported = if (includeSecrets) {
                    providers.map { it.copy(apiKey = SecureKeyStore.decrypt(it.apiKey)) }
                } else {
                    providers.map(ProviderBackupPolicy::redact)
                }
                result[KEY_PROVIDERS.name] = AppJson.encodeToString(
                    ListSerializer(ProviderConfig.serializer()),
                    exported,
                )
                result[SettingsSnapshotPolicy.PROVIDER_SECRETS_INCLUDED_KEY] = includeSecrets.toString()
            }
        }
        val mcpServers = mcpServersFlow.first()
        if (mcpServers.isNotEmpty()) {
            result[SettingsSnapshotPolicy.MCP_SERVERS_KEY] = AppJson.encodeToString(
                ListSerializer(io.zer0.muse.mcp.McpServerConfig.serializer()),
                mcpServers.map(SettingsSnapshotPolicy::portableMcpConfig),
            )
            result[SettingsSnapshotPolicy.MCP_CREDENTIALS_OMITTED_KEY] = "true"
        }
        return result
    }

    /**
     * 备份恢复用: 把设置快照写回 DataStore。
     *
     * 仅覆盖快照中包含的 key,不影响其他 key(如敏感 key)。
     * 四类标量(string/bool/int/long)与 stringSet 语义一致:快照里有该 key 就是**覆盖**,
     * 快照里没有该 key 则目标设备上的原值保持不动 —— 不做集合合并,也不在缺失时清空。
     * 与其它类型对齐的理由:合并会让“旧备份 + 新设备已有收藏”得到两份并集，
     * 用户看不出哪些是恢复来的;而覆盖至少是可预测的。
     */
    suspend fun restoreSettingsSnapshot(snapshot: Map<String, String>, includeSecrets: Boolean = false) {
        if (snapshot.isEmpty()) return
        val providersRaw = snapshot[KEY_PROVIDERS.name]
        val portableMcpRaw = snapshot[SettingsSnapshotPolicy.MCP_SERVERS_KEY]
        val providersIncludeSecrets = when (snapshot[SettingsSnapshotPolicy.PROVIDER_SECRETS_INCLUDED_KEY]) {
            "true" -> includeSecrets
            "false" -> false
            null -> includeSecrets && providersRaw != null
            else -> false
        }
        // B-22: 恢复侧二次过滤安全键。
        // 导出侧(exportSettingsSnapshot)已按 SettingsSnapshotPolicy 白名单导出,
        // 但恢复数据本身可能来自外部伪造/篡改的备份(直接注入任意 DataStore key,
        // 如覆盖敏感配置)。此处复用同一 SettingsSnapshotPolicy.isSafeKey 白名单做最终防线,
        // 与导出侧语义保持一致,避免恢复时写入不安全的 key。
        // v2.6.0: includeSecrets 时放行 providers_json（与导出侧含密钥白名单对称）。
        val safeFilter: (String) -> Boolean =
            if (includeSecrets) SettingsSnapshotPolicy::isSafeKeyWithSecrets else SettingsSnapshotPolicy::isSafeKey
        val safe = snapshot.filterKeys(safeFilter)
            .filterKeys {
                it != KEY_PROVIDERS.name &&
                    it != SettingsSnapshotPolicy.PROVIDER_SECRETS_INCLUDED_KEY &&
                    it != SettingsSnapshotPolicy.MCP_SERVERS_KEY
            }
        val encodedProviders = providersRaw?.let { raw ->
            prepareProvidersForRestore(raw, providersIncludeSecrets)
        }
        val restoredMcp = portableMcpRaw?.let { raw ->
            resultOf {
                AppJson.decodeFromString(
                    ListSerializer(io.zer0.muse.mcp.McpServerConfig.serializer()),
                    raw,
                )
            }.onError { message, error ->
                Logger.w("SettingsRepository", "备份中的 MCP 配置解析失败;保留设备现有配置: $message", error)
            }.getOrNull()?.let { imported ->
                val local = mcpServersFlow.first()
                val localById = local.associateBy { it.id }
                val restoredById = imported.associate { incoming ->
                    val portable = SettingsSnapshotPolicy.portableMcpConfig(incoming)
                    val existing = localById[incoming.id]
                    incoming.id to when {
                        existing == null -> portable
                        incoming.transportType == io.zer0.muse.mcp.McpTransportType.STDIO &&
                            existing.transportType == io.zer0.muse.mcp.McpTransportType.STDIO ->
                            portable.copy(
                                command = existing.command,
                                enabled = existing.enabled,
                                headers = existing.headers,
                                authToken = existing.authToken,
                                feishuAuth = existing.feishuAuth,
                                environment = existing.environment,
                            )
                        SettingsSnapshotPolicy.sameMcpConnectionIdentity(existing, incoming) ->
                            portable.copy(
                                headers = existing.headers,
                                authToken = existing.authToken,
                                feishuAuth = existing.feishuAuth,
                                environment = existing.environment,
                            )
                        else -> portable
                    }
                }
                local.map { current -> restoredById[current.id] ?: current } +
                    imported.filter { it.id !in localById }.map { restoredById.getValue(it.id) }
            }
        }
        val replacedMcpConnectionIds = if (restoredMcp == null) {
            emptySet()
        } else {
            val incomingById = AppJson.decodeFromString(
                ListSerializer(io.zer0.muse.mcp.McpServerConfig.serializer()),
                portableMcpRaw.orEmpty(),
            ).associateBy { it.id }
            mcpServersFlow.first().filter { current ->
                val incoming = incomingById[current.id] ?: return@filter false
                current.transportType != incoming.transportType ||
                    current.url != incoming.url ||
                    current.oauthConfig.clientId != incoming.oauthConfig.clientId ||
                    current.oauthConfig.authorizationEndpoint != incoming.oauthConfig.authorizationEndpoint ||
                    current.oauthConfig.tokenEndpoint != incoming.oauthConfig.tokenEndpoint ||
                    current.oauthConfig.resource != incoming.oauthConfig.resource
            }.map { it.id }.toSet()
        }
        val encodedMcpServers = restoredMcp?.let { servers ->
            AppJson.encodeToString(
                ListSerializer(io.zer0.muse.mcp.McpServerConfig.serializer()),
                servers.map { it.encrypted() },
            )
        }
        if (safe.isEmpty() && encodedProviders == null && encodedMcpServers == null) return
        store.edit { prefs ->
            if (encodedProviders != null) prefs[KEY_PROVIDERS] = encodedProviders
            if (encodedMcpServers != null) prefs[KEY_MCP_SERVERS] = encodedMcpServers
            replacedMcpConnectionIds.forEach { serverId ->
                prefs.remove(stringPreferencesKey("mcp_token_$serverId"))
            }
            for ((rawKey, value) in safe) prefs.writeSnapshotEntry(rawKey, value)
        }
    }

    internal suspend fun rawProvidersForLocalRecovery(): String? = store.data.first()[KEY_PROVIDERS]

    internal suspend fun <T> withExclusiveLocalWrites(block: suspend () -> T): T = store.withExclusiveWrites(block)

    internal suspend fun captureLocalPreferencesForRecovery(capture: (Preferences) -> Unit) {
        store.updateData { preferences ->
            capture(preferences)
            preferences
        }
    }

    internal suspend fun restoreLocalPreferencesForRecovery(preferences: Preferences) {
        store.updateData { preferences }
    }

    internal suspend fun restoreLocalProviders(raw: String?) {
        store.edit { prefs ->
            if (raw == null) prefs.remove(KEY_PROVIDERS) else prefs[KEY_PROVIDERS] = raw
        }
    }

    private suspend fun prepareProvidersForRestore(raw: String, includeSecrets: Boolean): String? {
        val imported = ProviderBackupPolicy.decode(raw)
        if (imported == null) {
            Logger.w("SettingsRepository", "备份中的供应商配置解析失败;保留设备现有配置")
            return null
        }
        val restored = if (includeSecrets) {
            imported
        } else {
            val localRaw = store.data.first()[KEY_PROVIDERS]
            val local = localRaw?.let { decodeProviders(it) }.orEmpty()
            imported.map { incoming ->
                val redacted = ProviderBackupPolicy.redact(incoming)
                val sameIdLocal = local.firstOrNull { it.id == incoming.id }
                if (sameIdLocal == null) redacted else ProviderBackupPolicy.mergeLocalCredentials(redacted, sameIdLocal)
            }
        }
        return encodeProviders(restored)
    }

    /**
     * 按快照键的类型前缀写回一个条目。
     *
     * 拆出来不是为了“减少行数”,而是让 [restoreSettingsSnapshot] 只负责过滤与事务:
     * 类型分派本身是一张五分支表,早晚还会加类型,和“安全过滤 + 事务”混在一个函数里,
     * 以后每加一类都要重新算一次圈复杂度。
     *
     * 解析失败(坏数据)一律 `continue`(即跳过该 key,不写):写空集合或写默认值
     * 会静默销毁用户数据,比不恢复更糟。
     */
    private fun MutablePreferences.writeSnapshotEntry(rawKey: String, value: String) {
        when {
            rawKey.startsWith("bool:") -> {
                this[booleanPreferencesKey(rawKey.removePrefix("bool:"))] = value.toBoolean()
            }
            rawKey.startsWith("int:") -> value.toIntOrNull()?.let { parsed ->
                this[intPreferencesKey(rawKey.removePrefix("int:"))] = parsed
            }
            rawKey.startsWith("long:") -> value.toLongOrNull()?.let { parsed ->
                this[longPreferencesKey(rawKey.removePrefix("long:"))] = parsed
            }
            rawKey.startsWith(SettingsSnapshotPolicy.STRING_SET_PREFIX) -> decodeStringSet(value)?.let { parsed ->
                this[stringSetPreferencesKey(rawKey.removePrefix(SettingsSnapshotPolicy.STRING_SET_PREFIX))] = parsed
            }
            else -> this[stringPreferencesKey(rawKey)] = value
        }
    }

    companion object {
        /**
         * stringSet 的快照编码:JSON 数组字符串。
         *
         * 不用 `joinToString(",")`:值本身就是图片 uri 的 hashCode 或动态 id,
         * 虽然当前不含逗号,但没有约定禁止;JSON 数组不会因为值里出现分隔符而歧义,
         * 也能把空集合("[]")与“没有这个 key”区分开。排序后输出,保证同一个集合
         * 两次导出的文本一致(便于备份比对)。
         */
        internal fun encodeStringSet(values: Set<String>): String =
            AppJson.encodeToString(ListSerializer(String.serializer()), values.sorted())

        /** 解码 [encodeStringSet] 的产物;格式不对返回 null(调用方跳过该 key)。 */
        internal fun decodeStringSet(raw: String): Set<String>? = resultOf {
            AppJson.decodeFromString(ListSerializer(String.serializer()), raw).toSet()
        }.getOrNull()

        private val KEY_PROVIDERS = stringPreferencesKey("providers_json")
        private val KEY_ACTIVE_PROVIDER_ID = stringPreferencesKey("active_provider_id")
        private val KEY_SELECTED_MODEL = stringPreferencesKey("selected_model_id")
        private val KEY_SESSION_MODEL_OVERRIDES = stringPreferencesKey("session_model_overrides_json")
        private val KEY_SESSION_PROVIDER_OVERRIDES = stringPreferencesKey("session_provider_overrides_json")
        private val KEY_TOOL_MODEL_ID = stringPreferencesKey("tool_model_id")

        /** v2.0: 子代理模型 id(后台子 agent 使用的轻量模型)。 */
        private val KEY_SUBAGENT_MODEL_ID = stringPreferencesKey("subagent_model_id")

        /** v2.x: 小工具模型绑定(JSON {providerId, modelId};优先于旧 tool_model_id)。 */
        private val KEY_UTILITY_MODEL_BINDING = stringPreferencesKey("utility_model_binding")

        /** v2.x: 大工具模型绑定(JSON {providerId, modelId};优先于旧 subagent_model_id)。 */
        private val KEY_UTILITY_LARGE_MODEL_BINDING = stringPreferencesKey("utility_large_model_binding")

        /** 压缩模型 id(独立便宜模型,供 ConversationCompressor 使用)。 */
        private val KEY_COMPRESS_MODEL_ID = stringPreferencesKey("compress_model_id")

        /** v1.0.52: 自定义压缩 prompt(用户可覆盖默认压缩指令,null 表示用默认)。 */
        private val KEY_CUSTOM_COMPRESS_PROMPT = stringPreferencesKey("custom_compress_prompt")

        /** v1.0.52: 自定义对话命名 prompt(用户可覆盖默认命名指令,null 表示用默认)。 */
        private val KEY_CUSTOM_TITLE_PROMPT = stringPreferencesKey("custom_title_prompt")
        /** v1.0.47: Token 估算开关。 */
        /** P1-4: 楼层式上下文限制 */
        private val KEY_MEMORY_ENABLED = booleanPreferencesKey("memory_enabled")

        /** v1.0.51: 一次性存量记忆迁移标志位 — 升级后首次启动补跑历史 session 的 rollingSummary。 */
        private val KEY_MEMORY_MIGRATION_V1_0_51_DONE = booleanPreferencesKey("memory_migration_v1_0_51_done")

        /** v1.0.52 P2-2: 当前选中的记忆空间 id(默认 "default")。 */
        private val KEY_CURRENT_SPACE_ID = stringPreferencesKey("current_space_id")
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_THEME_ID = stringPreferencesKey("theme_id")
        private val KEY_DARK_THEME_ID = stringPreferencesKey("dark_theme_id")
        private val KEY_THEME_SCHEDULE = stringPreferencesKey("theme_schedule_json")
        private val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")

        /** v1.97 gap7: 自定义主题列表 JSON(数组序列化,空数组=未创建)。 */
        private val KEY_CUSTOM_THEMES = stringPreferencesKey("custom_themes_json")
        private val KEY_FONT_SIZE_SCALE = stringPreferencesKey("font_size_scale")

        /** v1.95: 启动默认页(0=任务, 1=Agent, 2=群聊)。 */
        private val KEY_DEFAULT_HOME_PAGE = intPreferencesKey("default_home_page")
        private val KEY_ONBOARDING_SHOWN = booleanPreferencesKey("onboarding_shown")
        private val KEY_ONBOARDING_PAGE = intPreferencesKey("onboarding_page_local")
        private val KEY_ONBOARDING_PROVIDER_SKIPPED = booleanPreferencesKey("onboarding_provider_skipped_local")
        private val KEY_ONBOARDING_VERIFIED_PROVIDER = stringPreferencesKey("onboarding_verified_provider_local")

        // v1.95: 系统语音识别首次提示是否已展示
        private val KEY_ASR_TIP_SHOWN = booleanPreferencesKey("asr_tip_shown")

        // v1.95: 表情包库开关(默认关闭)
        private val KEY_STICKER_ENABLED = booleanPreferencesKey("sticker_enabled")

        // v1.95: 表情包发送概率(0-100,默认 30)
        private val KEY_STICKER_SEND_PROBABILITY = intPreferencesKey("sticker_send_probability")

        // v2.x: 表情包发送频率档位(occasionally/normal/frequent,默认 normal)
        private val KEY_STICKER_FREQUENCY = stringPreferencesKey("sticker_frequency")

        // v2.x: 会话内存缓存上限(2..12,默认 5)
        private val KEY_SESSION_CACHE_SIZE = intPreferencesKey("session_cache_size")
        private val KEY_WEB_SEARCH_CONFIG = stringPreferencesKey("web_search_config_json")
        private val KEY_CLOUD_BACKUP_CONFIG = stringPreferencesKey("cloud_backup_config_json")
        private val KEY_WEB_SERVER_CONFIG = stringPreferencesKey("web_server_config_json")
        private val KEY_ASR_CONFIG = stringPreferencesKey("asr_config_json")
        private val KEY_MCP_SERVERS = stringPreferencesKey("mcp_servers_json")
        private val KEY_QUICK_CAPTURE_ENABLED = booleanPreferencesKey("quick_capture_enabled")

        /** AUD-20261011-TASKER-ABUSE: Tasker 广播联动开关(默认关闭)。 */
        private val KEY_TASKER_TRIGGER_ENABLED = booleanPreferencesKey("tasker_trigger_enabled")

        private val KEY_AUTOMATION_ENABLED = booleanPreferencesKey("automation_enabled")
        private val KEY_QUICK_CAPTURE_OVERLAY_ENABLED = booleanPreferencesKey("quick_capture_overlay_enabled")
        private val KEY_QUICK_CAPTURE_OVERLAY_DEFAULT_MIGRATED =
            booleanPreferencesKey("quick_capture_overlay_default_migrated")
        private val KEY_QUICK_CAPTURE_OVERLAY_VERTICAL_POSITION =
            floatPreferencesKey("quick_capture_overlay_vertical_position")
        private const val DEFAULT_QUICK_CAPTURE_OVERLAY_ENABLED = false
        private const val DEFAULT_QUICK_CAPTURE_OVERLAY_VERTICAL_POSITION = 0.5f
        private val KEY_PROMPT_TEMPLATES = stringPreferencesKey("prompt_templates_json")
        private val KEY_PROVIDER_LEGACY = stringPreferencesKey("provider_config_json")
        private val KEY_ACCOUNT_LOGGED_IN = booleanPreferencesKey("account_logged_in")
        private val KEY_ACCOUNT_USER_NAME = stringPreferencesKey("account_user_name")
        private val KEY_ACCOUNT_LOGIN_AT = longPreferencesKey("account_login_at")
        private val KEY_ACCOUNT_LOGIN_METHOD = stringPreferencesKey("account_login_method")
        private val KEY_ACCOUNT_GUEST_MODE = booleanPreferencesKey("account_guest_mode")
        private val KEY_ACCOUNT_AVATAR_URI = stringPreferencesKey("account_avatar_uri")
        private val KEY_MODEL_PROFILES = stringPreferencesKey("model_profiles_json")

        // v0.30-a: 用户画像
        private val KEY_USER_PROFILE = stringPreferencesKey("user_profile_json")

        // v0.31: 聊天行为偏好
        // v0.32: 记忆系统高级配置
        private val KEY_MEMORY_CONFIG = stringPreferencesKey("memory_config_json")
        private val KEY_EXPERIENCE_ENABLED = booleanPreferencesKey("experience_enabled")
        private val KEY_DEFAULT_ASSISTANT_ID = stringPreferencesKey("default_assistant_id")

        // PII Guard 开关(默认开启)
        private val KEY_PII_GUARD_ENABLED = booleanPreferencesKey("pii_guard_enabled")
        /** ANR 检测开关(默认 true)。 */
        /** 性能数据上报开关(默认 false,隐私优先)。 */
        // v1.104: PIN 锁暴力破解防护持久化(之前用 rememberSaveable,杀进程即重置)
        private val KEY_EXPERIMENTS = stringPreferencesKey("experiments_json")
        private val KEY_SHARE_TEMPLATE = stringPreferencesKey("share_template_json")
        private val KEY_MEDIA_CONFIG = stringPreferencesKey("media_config_json")
        private val KEY_PROXY_CONFIG = stringPreferencesKey("proxy_config_v1")
        private val KEY_PROACTIVE_MESSAGE = stringPreferencesKey("proactive_message_json")
        private val KEY_IMAGE_GEN_CONFIG = stringPreferencesKey("image_gen_config_json")

        /** 视频生成默认参数配置。 */
        private val KEY_VIDEO_GEN_CONFIG = stringPreferencesKey("video_gen_config_json")

        /** v1.25: 多 Agent 协作配置（团队列表与总开关）。 */
        private val KEY_MULTI_AGENT_CONFIG = stringPreferencesKey("multi_agent_config_json")

        /** v1.201: LLM 综合评审使用的模型 id(独立 key,不随 MultiAgentConfig JSON 序列化)。 */
        private val KEY_MULTI_AGENT_REVIEW_MODEL = stringPreferencesKey("multi_agent_review_model")

        /** v1.201: 全局 LLM 综合评审开关(独立 key,不随 MultiAgentConfig JSON 序列化)。 */
        private val KEY_MULTI_AGENT_LLM_REVIEW_ENABLED = booleanPreferencesKey("multi_agent_llm_review_enabled")

        /** v1.25: 视觉辅助开关（让纯文本模型通过视觉模型"看到"图片）。 */
        private val KEY_VISION_ENABLED = booleanPreferencesKey("vision_enabled")

        /** P2-12: 富文本输入开关(开启后 InputBar 替换为 RichInputBar)。 */
        /** v1.25: 视觉辅助使用的模型 ID。 */
        private val KEY_VISION_MODEL_ID = stringPreferencesKey("vision_model_id")

        /** v1.25: 视觉辅助使用的供应商 ID。 */
        private val KEY_VISION_PROVIDER_ID = stringPreferencesKey("vision_provider_id")

        /** v1.54: RAG 配置(embedding 来源 + 检索参数)。 */
        private val KEY_RAG_CONFIG = stringPreferencesKey("rag_config_json")

        /** v1.0.53: RAG embedding 来源一次性迁移完成标志(见 migrateRagEmbeddingSourceIfNeeded)。 */
        private val KEY_RAG_EMBEDDING_SOURCE_MIGRATED =
            booleanPreferencesKey("rag_embedding_source_migrated")

        /** F-33: 最近一次成功索引所用的 embedding 配置 key。 */
        private val KEY_LAST_EMBEDDING_MODEL = stringPreferencesKey("last_embedding_model_key")
        private val KEY_CHAT_DRAFTS = stringPreferencesKey("chat_drafts_json")

        // v2.3: 连接测试缓存 JSON(providerId → result,带 TTL)
        private val KEY_LEGACY_CONNECTION_TEST_CACHE = stringPreferencesKey("connection_test_cache_json")

        // v2.3: 任务模型路由配置
        private val KEY_TASK_ROUTING_CONFIG = stringPreferencesKey("task_routing_config_json")

        // v1.133: GitHub Release 更新检查相关键
        private val KEY_LAST_UPDATE_CHECK_TIME = longPreferencesKey("last_update_check_time")
        private val KEY_LATEST_RELEASE_INFO = stringPreferencesKey("latest_release_info_json")
        private val KEY_UPDATE_CHECK_ENABLED = booleanPreferencesKey("update_check_enabled")

        // v1.0.72: 用户主动忽略的更新版本号(tagName),该版本不再弹 Banner
        private val KEY_IGNORED_UPDATE_VERSION = stringPreferencesKey("ignored_update_version")

        // v1.0.72: 每日总结推送开关(默认关闭)
        private val KEY_DAILY_SUMMARY_ENABLED = booleanPreferencesKey("daily_summary_enabled")

        /** v1.xxx: 每日总结时段(24 小时制整点小时,逗号分隔;未配置回退默认时段)。 */
        private val KEY_DAILY_SUMMARY_SLOTS = stringPreferencesKey("daily_summary_slots")

        /** v1.xxx: 后台调度总控开关(默认开启;关闭后各周期 Worker 跳过执行体)。 */
        private val KEY_SCHEDULE_WORK_ENABLED = booleanPreferencesKey("schedule_work_enabled")

        /** v2.6.13: 插件总开关(默认开启;关闭后插件工具/Hook/激活全部不执行)。 */
        private val KEY_PLUGINS_ENABLED = booleanPreferencesKey("plugins_globally_enabled")

        // v1.x: 最近一次每日总结,供首页问候语展示
        private val KEY_DAILY_SUMMARY_DATE = stringPreferencesKey("daily_summary_date")
        private val KEY_DAILY_SUMMARY_TEXT = stringPreferencesKey("daily_summary_text")

        // 每日总结已抢占时点，格式为 yyyy-MM-dd#HHmm；用于进程内与 WorkManager 去重。
        private val KEY_DAILY_SUMMARY_CLAIMED_SLOTS = stringSetPreferencesKey("daily_summary_claimed_slots")

        // 已成功保存的时点，与 claimed 分离，进程在生成中途退出后允许前台重试。
        private val KEY_DAILY_SUMMARY_COMPLETED_SLOTS = stringSetPreferencesKey("daily_summary_completed_slots")
        private const val DAILY_SUMMARY_SLOT_HISTORY_LIMIT = 16

        /** v1.xxx: 每日总结默认时段(09/12/21/00),与历史硬编码行为保持一致。 */
        val DEFAULT_DAILY_SUMMARY_SLOTS: List<Int> = listOf(0, 9, 12, 21)

        // v1.0.72: AI 朋友圈每日动态条数(0-10,默认 2)
        private val KEY_DAILY_MOMENT_COUNT = intPreferencesKey("daily_moment_count")

        /** v2.6.7（P0-1）: 朋友圈内容模式（real / character）字符串。 */
        private val KEY_MOMENT_CONTENT_MODE = stringPreferencesKey("moment_content_mode")

        // v2.6.9: 常驻保活
        private val KEY_KEEP_ALIVE_ENABLED = booleanPreferencesKey("keep_alive_enabled")
        private val KEY_KEEP_ALIVE_WAKELOCK = booleanPreferencesKey("keep_alive_wakelock")
        private val KEY_KEEP_ALIVE_NOTIFICATION_TITLE = stringPreferencesKey("keep_alive_notification_title")
        private val KEY_KEEP_ALIVE_NOTIFICATION_TEXT = stringPreferencesKey("keep_alive_notification_text")
        private val KEY_MOMENTS_COVER_IMAGE = stringPreferencesKey("moments_cover_image")
        private val KEY_MINIPHONE_WALLPAPER = stringPreferencesKey("miniphone_wallpaper")

        // P3-7: 封面/壁纸落文件时的固定文件名槽位(filesDir/moments/)
        private const val COVER_IMAGE_SLOT = "cover"
        private const val WALLPAPER_SLOT = "wallpaper"
        private val KEY_MOMENTS_LAST_READ_AT = longPreferencesKey("moments_last_read_at")
        private val KEY_MOMENT_MESSAGES_LAST_READ_AT = longPreferencesKey("moment_messages_last_read_at")
        private val KEY_MOMENT_FAVORITE_IDS = stringSetPreferencesKey("moment_favorite_ids")
        private val KEY_CHAT_BACKGROUND = stringPreferencesKey("chat_background")

        // v2.6.2（用户反馈）: 深色模式专用背景（可选；未设置时深色仍用主背景）
        private val KEY_CHAT_BACKGROUND_DARK = stringPreferencesKey("chat_background_dark")

        // v2.6.2（用户反馈）: 三层聊天背景 —— 会话级 > 助手级 > 全局默认。
        // 值均为图片文件路径（file:// 开头）或 null。动态前缀，拼接 id 后作为 key。
        private const val KEY_CHAT_BACKGROUND_ASSISTANT_PREFIX = "chat_background_assistant_"
        private const val KEY_CHAT_BACKGROUND_SESSION_PREFIX = "chat_background_session_"
        private val KEY_CHAT_GRADIENT = stringPreferencesKey("chat_gradient_json")
        private val KEY_MINIPHONE_ENABLED = booleanPreferencesKey("miniphone_enabled")
        private val KEY_MINI_ALBUM_HIDDEN_IMAGE_IDS = stringSetPreferencesKey("mini_album_hidden_image_ids")
        private val KEY_MINI_ALBUM_FAVORITE_IMAGE_IDS = stringSetPreferencesKey("mini_album_favorite_image_ids")
        private val KEY_NIGHT_PATROL_ENABLED = booleanPreferencesKey("night_patrol_enabled")
        private val KEY_NOTIFICATION_MEMORY_ENABLED = booleanPreferencesKey("notification_memory_enabled")
        private val KEY_MEMORY_GRAPH_CONFIG = stringPreferencesKey("memory_graph_config")

        // v1.0.20: 全局默认会话权限模式(TRUSTED / ASK / STRICT,默认 ASK)
        private val KEY_DEFAULT_SESSION_PERMISSION_MODE = stringPreferencesKey("default_session_permission_mode")

        // v2.6.13: 崩溃上报不再有用户配置项。
        //
        // 旧版的 crash_report_method / crash_report_email / crash_report_webhook_url 三个
        // DataStore 键已随设置项下线：上报出口固定在 [io.zer0.muse.crash.CrashReporterFactory]。
        // 存量数据留在 DataStore 里无害（读不到），不写迁移去清。

        // R-UI-02: 会话焦点恢复 — 用户当前查看的会话与正在生成的会话分离持久化
        private val KEY_VIEWED_SESSION_ID = stringPreferencesKey("viewed_session_id")
        private val KEY_GENERATING_SESSION_ID = stringPreferencesKey("generating_session_id")

        // v1.x: 问候语个性化提醒通知 — 上次通知日期(YYYY-MM-DD),每天最多一次
        private val KEY_LAST_GREETING_NOTIFY_DATE = stringPreferencesKey("last_greeting_notify_date")

        // v1.x: 问候语 LLM 生成结果缓存(格式 "date|hint",当天命中不重复调 LLM)
        private val KEY_GREETING_HINT_CACHE = stringPreferencesKey("greeting_hint_cache")
    }

    // ── v2.3: 任务模型路由 ─────────────────────────────────────────

    /** 任务类型枚举。 */
    enum class TaskType(val displayName: String, val description: String) {
        CHAT("闲聊", "日常对话与快速问答"),
        REASONING("推理", "复杂逻辑推理与数学"),
        CODE("编程", "代码生成与调试"),
        CREATIVE("创作", "写作与创意生成"),
        ANALYSIS("分析", "数据分析与报告"),
    }

    /** 任务路由配置——每种任务类型绑定默认模型,以及总开关。 */
    @kotlinx.serialization.Serializable
    data class TaskRoutingConfig(
        val enabled: Boolean = false,
        val chatModelId: String? = null,
        val reasoningModelId: String? = null,
        val codeModelId: String? = null,
        val creativeModelId: String? = null,
        val analysisModelId: String? = null,
        /** 每种任务类型的模型所属 Provider,避免相同模型 id 跨 Provider 路由错误。 */
        val chatProviderId: String? = null,
        val reasoningProviderId: String? = null,
        val codeProviderId: String? = null,
        val creativeProviderId: String? = null,
        val analysisProviderId: String? = null,
    )

    /** 任务路由最终选择,同时携带模型与 Provider。 */
    data class TaskRouteSelection(
        val modelId: String?,
        val providerId: String?,
    )

    /** 根据输入文本自动检测任务类型。 */
    fun detectTaskType(input: String): TaskType {
        val text = input.trim().lowercase()
        return when {
            // 代码优先于创作:「写代码/写一个函数」不能被 startsWith("写") 误判为 CREATIVE。
            text.startsWith("写代码") || text.startsWith("编程") || text.startsWith("实现") ||
                text.startsWith("debug") || text.startsWith("调试") || text.startsWith("函数") ||
                text.contains("代码") || text.contains("bug") || text.contains("算法") -> TaskType.CODE
            text.startsWith("分析") || text.startsWith("总结") || text.startsWith("统计") ||
                text.startsWith("比较") || text.startsWith("对比") || text.startsWith("报告") ||
                text.contains("数据分析") -> TaskType.ANALYSIS
            text.startsWith("为什么") || text.startsWith("如何") || text.startsWith("推理") ||
                text.startsWith("证明") || text.startsWith("推导") || text.startsWith("解释") ||
                text.contains("逻辑") || text.contains("数学") || text.contains("原因") -> TaskType.REASONING
            text.startsWith("写") || text.startsWith("创作") || text.startsWith("作诗") ||
                text.startsWith("诗歌") || text.startsWith("故事") || text.startsWith("小说") ||
                text.contains("写一") || text.contains("创作一") -> TaskType.CREATIVE
            else -> TaskType.CHAT
        }
    }

    /** 根据任务类型推荐模型 id(路由开启时返回绑定模型,否则 null)。非 suspend,基于内存缓存。 */
    fun recommendModelForTask(input: String, fallbackModelId: String?): String? {
        return recommendTaskRoute(input, fallbackModelId, null)?.modelId ?: fallbackModelId
    }

    /**
     * 根据输入检测任务类型并返回模型 + Provider 选择。
     * 未配置对应类型时返回 null,调用方继续使用当前会话/全局选择。
     */
    fun recommendTaskRoute(input: String, fallbackModelId: String?, fallbackProviderId: String?): TaskRouteSelection? {
        val config = taskRoutingConfigCache
        if (!config.enabled) return null
        val type = detectTaskType(input)
        val selection =
            when (type) {
                TaskType.CHAT -> TaskRouteSelection(config.chatModelId, config.chatProviderId)
                TaskType.REASONING -> TaskRouteSelection(config.reasoningModelId, config.reasoningProviderId)
                TaskType.CODE -> TaskRouteSelection(config.codeModelId, config.codeProviderId)
                TaskType.CREATIVE -> TaskRouteSelection(config.creativeModelId, config.creativeProviderId)
                TaskType.ANALYSIS -> TaskRouteSelection(config.analysisModelId, config.analysisProviderId)
            }
        if (selection.modelId.isNullOrBlank() && selection.providerId.isNullOrBlank()) return null
        return TaskRouteSelection(
            modelId = selection.modelId ?: fallbackModelId,
            providerId = selection.providerId ?: fallbackProviderId,
        )
    }
}

/** v2.x: 表情包发送频率档位(标记链路;off 档由总开关 stickerEnabled 表达)。 */
const val STICKER_FREQ_OCCASIONALLY = "occasionally"
const val STICKER_FREQ_NORMAL = "normal"
const val STICKER_FREQ_FREQUENT = "frequent"
