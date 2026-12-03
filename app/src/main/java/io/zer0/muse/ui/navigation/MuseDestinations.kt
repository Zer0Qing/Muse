package io.zer0.muse.ui.navigation

import io.zer0.muse.ui.chat.ChatScreen
import io.zer0.muse.ui.screen.MuseRoutes
import io.zer0.muse.ui.settings.SettingsGroupKind
import kotlinx.serialization.Serializable

/**
 * 类型安全路由目的地。
 *
 * 从 [MuseRoutes] 字符串路由逐步迁移；每迁移一个域就在此定义对应
 * @Serializable 目的地，并同步更新 NavGraph 与 navigate 调用。
 */
@Serializable
data object ToolsScreenRoute

@Serializable
data object MediaStudioRoute

@Deprecated("Use MediaStudioRoute", replaceWith = ReplaceWith("MediaStudioRoute"))
typealias VideoGenerationRoute = MediaStudioRoute

@Serializable
data object VoiceCloningRoute

@Serializable
data object StatsRoute

@Serializable
data object NotificationListenerRoute

/** v1.0.92: 消息渠道配置页(外部 IM 桥接)。 */
@Serializable
data object ChannelSettingsRoute

/** v2.0.1: 渠道对话页(按渠道查看联系人对话与上下文)。 */
@Serializable
data class ChannelConversationsRoute(val channelId: String)

/**
 * v2.6.10: 单个联系人的会话流页。
 *
 * 从「所有联系人平铺、每条消息一行」改成点进去看一整段对话，
 * 气泡形式才能看出谁说了什么、上下文怎么接的。
 */
@Serializable
data class ChannelChatRoute(val channelId: String, val from: String)

/** v1.0.92: OAuth 连接器页(通用 OAuth2 接入)。 */
@Serializable
data object ConnectorSettingsRoute

@Serializable
data object DataManagementRoute

@Serializable
data object KnowledgeRoute

@Serializable
data object CoverManagerRoute

@Serializable
data object SettingsRoute

/**
 * 设置一级分类页。
 *
 * 首页只列 14 个分类，点进来才是该类的条目；分类由 [SettingsGroupKind] 标识，
 * 页面内容仍从设置清单里取，路由只负责记住「进了哪一类」。
 *
 * 分类用 **字符串 id** 而不是枚举：类型安全导航会按类名反查序列化器，
 * 枚举一旦被 R8 改名，构造路由就会撑 `Cannot find class with name …`（启动即崩）。
 * 字符串 id 不依赖类名，目标页里再自己映射回枚举。
 */
@Serializable
data class SettingsGroupRoute(
    val kind: String,
    /** 搜索命中开关时直达的条目行 id;空串表示普通进组。 */
    val focusEntry: String = "",
)

@Serializable
data object AccountRoute

@Serializable
data object SettingsModelRoute

@Serializable
data object SettingsWebSearchRoute

/** 联网搜索单个供应商的配置详情页。 */
@Serializable
data class SettingsWebSearchProviderRoute(val providerKey: String)

/** 联网搜索供应商选择列表页。 */
@Serializable
data object SettingsWebSearchProviderListRoute

@Serializable
data object SettingsAsrRoute

/** 语音识别 →「模型下载」三级页（本地离线模型的后台下载与状态管理）。 */
@Serializable
data object SettingsMcpRoute

@Serializable
data object McpMarketRoute

@Serializable
data class McpServerSettingsRoute(val serverId: String)

@Serializable
data object SettingsAssistantResourcesRoute

@Serializable
data object UserProfileEditRoute

// v2.7.x(E2): 助手术语页(候选确认 / 提升助手级 / 删除)
@Serializable
data object SettingsSessionTermsRoute

// v2.6.23(S4): 运行诊断子页(存储/卡顿/WebHost/后台任务 + 脱敏 JSON 导出)
@Serializable
data object SettingsDiagnosticsRoute

@Serializable
data object SettingsDataRoute

/** 运行环境安装与状态（设置 → 数据与备份上方）。 */
@Serializable
data object SettingsRuntimeRoute

@Serializable
data class SettingsCloudBackupRoute(val includeSecrets: Boolean = false)

@Serializable
data object SettingsAppearanceRoute

@Serializable
data object SettingsAboutRoute

@Serializable
data object SettingsChatRoute

/** v2.6.0: 消息快捷按钮自定义（Via 式全量动作池 + 有序启用列表），从聊天设置进入。 */
@Serializable
data object SettingsQuickActionsRoute

@Serializable
data object ToolsSettingsRoute

@Serializable
data object SettingsAutomationRoute

@Serializable
data object SettingsMemoryRoute

@Serializable
data object SettingsMemoryConfigRoute

@Serializable
data object SettingsMemorySpaceRoute

/**
 * v2.6.10: 表情包库独立页。
 *
 * 原先只在「媒体」页最底部有一段，而「媒体」的副标题只提语音与 TTS，
 * 用户找不到表情包在哪。功能没被删，是被埋了。
 */
@Serializable
data object StickerSettingsRoute

@Serializable
data object SettingsMediaRoute

/** 生图与生视频模型供应商配置页（从供应商页折叠区拆出，与创作台分离）。 */
@Serializable
data object SettingsMediaGenRoute

@Serializable
data object SettingsExperimentsRoute

@Serializable
data object SettingsRagRoute

@Serializable
data object SettingsVisionRoute

@Serializable
data object SettingsDataImportRoute

@Serializable
data object SettingsCrashReportRoute

@Serializable
data object SettingsTutorialRoute

/** v2.6.7 fix (AUDIT F9): 用户偏好管理页（助手记住的长期要求）。 */
@Serializable
data object SettingsPreferenceRoute

@Serializable
data object SettingsSecurityRoute

@Serializable
data object SettingsProxyRoute

@Serializable
data object SettingsMultiAgentRoute

@Serializable
data object SettingsAgentRoute

@Serializable
data object SettingsProactiveRoute

@Serializable
data object SettingsAgentDirectivesRoute

@Serializable
data object LicensesRoute

@Serializable
data object DebugRoute

@Serializable
data object TerminalRoute

@Serializable
data object ComponentGalleryRoute

@Serializable
data object AuditLogRoute

/**
 * 工作区页。[initialPath] 是相对路径（与 `WorkspaceManager.listDir` 同口径），
 * 供对话顶栏「更多 → 工作区」的下钻选择器直接打开某个挂载或子目录；
 * 从设置进入时不传（保持原来的行为：留在上次浏览的位置）。
 */
@Serializable
data class WorkspaceRoute(val initialPath: String? = null)

@Serializable
data object ArtifactCenterRoute

@Serializable
data object ConnectionCenterRoute

/** 网页版访问：地址 / PIN / 二维码一屏给出，从设置 → 连接进入。 */
@Serializable
data object SettingsWebAccessRoute

@Serializable
data object SettingsBrowserRoute

@Serializable
data object PluginManageRoute

@Serializable
data object KnowledgeBaseManageRoute

@Serializable
data object SettingsTaskRoutingRoute

@Serializable
data object SettingsPermissionWizardRoute

@Serializable
data object AssistantsRoute

@Serializable
data object MemoryRoute

@Serializable
data object FavoritesRoute

@Serializable
data object LorebooksRoute

@Serializable
data object WorldbookRoute

@Serializable
data object QuickMessagesRoute

@Serializable
data object PromptInjectionsRoute

@Serializable
data object SkillsRoute

@Serializable
data class AssistantDetailRoute(val assistantId: String)

@Serializable
data class AssistantBasicRoute(val assistantId: String)

@Serializable
data class AssistantPromptRoute(val assistantId: String)

@Serializable
data class AssistantExtensionsRoute(val assistantId: String)

@Serializable
data class AssistantMemoryRoute(val assistantId: String)

@Serializable
data class AssistantAdvancedRoute(val assistantId: String)

@Serializable
data object HomeRoute

@Serializable
data object SearchRoute

/** v2.6.9: 常驻后台设置页。 */
@Serializable
data object KeepAliveSettingsRoute

/**
 * 小手机入口页（受 `FeatureFlags.MINI_PHONE` 控制）。
 *
 * 页面内容由 `:miniphone` 模块自绘，主 App 只提供路由与角色/资料；
 * 该模块自带数据库与聊天链路，不再复用主 App 的会话表。
 */
@Serializable
data object MiniPhoneRoute

/**
 * v2.6.7（P0-3）: 小手机内聊天页。
 *
 * 与 [ChatDetailRoute] 分开：从「消息」Tab 点会话进这里，外壳是微信风格，
 * 返回回到小手机；[ChatDetailRoute] 仍是主 App 的完整对话页。
 * 复用同一个 [ChatScreen]（传 ChatSurface.MINI_PHONE），
 * 不另写一份聊天页，避免与主线长期分叉。
 */
@Serializable
data object MiniPhoneChatRoute

@Serializable
data object ChatDetailRoute

@Serializable
data object PromptTemplateManagerRoute

@Serializable
data class GroupChatDetailRoute(val chatId: String)

@Serializable
data object ScheduledTasksRoute

@Serializable
data class ScheduledTaskRoute(val taskId: String, val executionId: String? = null)

@Serializable
data object QuickNotesRoute

/** 通知点击后打开指定快速记录并自动展开正文。 */
@Serializable
data class QuickNoteRoute(val noteId: String)

@Serializable
data object AgentDmRoute

@Serializable
data object TranslateRoute

@Serializable
data object RecentlyDeletedRoute

@Serializable
data object ArchivedChatsRoute

/** 已归档群聊列表页（2026-11-20: 群聊归档后此前无任何恢复入口）。 */
@Serializable
data object ArchivedGroupChatsRoute

/** 文件夹独立详情页：点文件夹进来，列出其中的对话，可新建到此文件夹 / 添加已有对话。 */
@Serializable
data class FolderDetailRoute(val folderId: String)

@Serializable
data class HtmlPreviewRoute(val previewId: String)
