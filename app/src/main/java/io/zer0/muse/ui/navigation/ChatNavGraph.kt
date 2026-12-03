package io.zer0.muse.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.zer0.muse.ui.chat.ChatListScreen
import io.zer0.muse.ui.chat.ChatScreen
import io.zer0.muse.ui.chat.ChatViewModel
import io.zer0.muse.ui.common.animation.LocalMuseAnimatedVisibilityScope
import io.zer0.muse.ui.common.media.WindowWidthClass
import io.zer0.muse.ui.common.media.rememberWindowWidthClass
import io.zer0.muse.ui.groupchat.ArchivedGroupChatsScreen
import io.zer0.muse.ui.groupchat.GroupChatViewModel
import io.zer0.muse.ui.quicknotes.QuickNotesScreen
import io.zer0.muse.ui.quicknotes.QuickNotesViewModel
import io.zer0.muse.ui.screen.ArchivedChatsScreen
import io.zer0.muse.ui.screen.FolderDetailScreen
import io.zer0.muse.ui.screen.HomeScreen
import io.zer0.muse.ui.screen.RecentlyDeletedScreen
import io.zer0.muse.ui.screen.SearchScreen
import io.zer0.muse.ui.settings.PromptTemplateManagerPage
import org.koin.androidx.compose.koinViewModel

/**
 * 聊天域 NavGraph — 包含首页、搜索、聊天详情、群聊详情、最近删除、快速记录、
 * 定时任务、Agent 私信、里程碑、表情包、翻译、HTML 预览共 12 个 composable。
 *
 * 从 MainActivity 抽取以解决后者过载问题(原 1804 行 → 目标 ≤ 800 行)。
 * 首页与所有二级页统一沿水平轴 push/pop，避免首页纵向退出与子页横向进入冲突。
 */
fun NavGraphBuilder.chatNavGraph(navController: NavHostController, sharedViewModel: ChatViewModel) {
    // 首页继承 NavHost 统一的水平 push/pop 转场，进入子页与返回首页保持同一轴向。
    composable<HomeRoute> {
        CompositionLocalProvider(LocalMuseAnimatedVisibilityScope provides this) {
            HomeScreen(
                onOpenSettings = { navController.navigateSingleTop(SettingsRoute) },
                onOpenAssistants = { navController.navigateSingleTop(AssistantsRoute) },
                onOpenScheduledTasks = { navController.navigateSingleTop(ScheduledTasksRoute) },
                onOpenQuickNotes = { navController.navigateSingleTop(QuickNotesRoute) },
                onOpenQuickTranslate = { navController.navigateSingleTop(TranslateRoute) },
                onOpenKnowledgeBase = { navController.navigateSingleTop(KnowledgeRoute) },
                onOpenMiniPhone = { navController.navigateSingleTop(MiniPhoneRoute) },
                // v0.27: 点击任务项 / 新建任务 → push 到独立聊天详情页(右滑入场,滑动式 push 过渡)
                onOpenChat = { navController.navigateSingleTop(ChatDetailRoute) },
                // v0.45: 右上角搜索 → 独立全局搜索页
                onOpenSearch = { navController.navigateSingleTop(SearchRoute) },
                onOpenWorkspace = { path -> navController.navigateSingleTop(WorkspaceRoute(path)) },
                onOpenArtifactCenter = { navController.navigateSingleTop(ArtifactCenterRoute) },
                // v1.30: 群聊卡片点击 → 群聊详情页(右滑入场)
                onOpenCollaboration = { navController.navigateSingleTop(SettingsMultiAgentRoute) },
                onOpenAgentInbox = { navController.navigateSingleTop(AgentDmRoute) },
                onOpenGroupChat = { chatId ->
                    navController.navigateSingleTop(GroupChatDetailRoute(chatId))
                },
                onOpenRecentlyDeleted = { navController.navigateSingleTop(RecentlyDeletedRoute) },
                onOpenArchivedChats = { navController.navigateSingleTop(ArchivedChatsRoute) },
                onOpenArchivedGroupChats = { navController.navigateSingleTop(ArchivedGroupChatsRoute) },
                onOpenFolder = { id -> navController.navigateSingleTop(FolderDetailRoute(id)) },
                // HTML/SVG 代码块全屏预览:通过 HtmlPreviewStore 中转 ID 跳转，避免 SavedState 超限
                onHtmlPreview = { html ->
                    navController.navigateSingleTop(
                        HtmlPreviewRoute(io.zer0.muse.ui.screen.HtmlPreviewStore.put(navController.context, html)),
                    )
                },
                onOpenSkills = { navController.navigateSingleTop(SkillsRoute) },
                onOpenPromptTemplateManager = { navController.navigateSingleTop(PromptTemplateManagerRoute) },
                // 首页与 Agent Tab 的「未配置模型」横幅要靠它给出可点的自救出口。
                onOpenProviderSettings = { navController.navigateSingleTop(SettingsModelRoute) },
                onOpenMcpSettings = { navController.openMcpSettings(it) },
                onOpenRuntimeInstall = { navController.navigateSingleTop(SettingsRuntimeRoute) },
            )
        } // 关闭共享元素作用域注入（目的地级 AnimatedVisibilityScope，见 F2 基建）
    }
    // v0.45: 独立全局搜索页(从首页右上角搜索按钮进入)
    // 整屏覆盖滑动:进入页不透明满屏盖入,与其余二级页同一套语义(见 MuseTransitions 类注)。
    composable<SearchRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        SearchScreen(
            onBack = { navController.popBackStackSafe() },
            onOpenSession = { sessionId ->
                // 切换会话后回到首页(任务列表会高亮该会话)
                sharedViewModel.switchSession(sessionId)
                navController.popBackStack(HomeRoute, inclusive = false)
            },
            // v2.x: Tab=消息内容 点击消息项跳转 — 切换会话 + 设置目标消息,
            // 回到 HOME 后 ChatScreen 监听 targetMessageId 滚动定位 + 短暂高亮
            onOpenMessage = { sessionId, messageId, query ->
                // v2.x: 先切会话再定位(避免竞态丢定位),然后进入对话页
                sharedViewModel.openMessageFromSearch(sessionId, messageId, query)
                navController.popBackStack(HomeRoute, inclusive = false)
                navController.navigateSingleTop(ChatDetailRoute)
            },
        )
    }
    // v2.6.9: 常驻后台设置页
    composable<KeepAliveSettingsRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        io.zer0.muse.ui.settings.KeepAliveSettingsPage(
            onBack = { navController.popBackStackSafe() },
        )
    }

    // 小手机与它的子路由只受 [MINI_PHONE] 控制：模块在包里就注册；
    // 首页/设置入口另由 MINI_PHONE_ENTRY 与 browseVisible 决定。
    if (io.zer0.muse.feature.FeatureFlags.MINI_PHONE) {
        // 小手机入口：整页由 :miniphone 模块自绘，主 App 只提供路由。
        composable<MiniPhoneRoute> {
            io.zer0.muse.miniphone.ui.MiniPhoneRoot()
        }

        // v2.6.7（P0-3）: 小手机内聊天页 — 微信风格外壳，返回回到小手机而不是主 App
        composable<MiniPhoneChatRoute>(
            enterTransition = { MuseTransitions.horizontalPushEnter() },
            popExitTransition = { MuseTransitions.horizontalPushPopExit() },
        ) {
            ChatScreen(
                onOpenProviderSettings = { navController.navigateSingleTop(io.zer0.muse.ui.navigation.SettingsModelRoute) },
                onOpenMcpSettings = { navController.openMcpSettings(it) },
                onBack = { navController.popBackStackSafe() },
                surface = io.zer0.muse.ui.chat.ChatSurface.MINI_PHONE,
                viewModel = sharedViewModel,
                onHtmlPreview = { html ->
                    navController.navigateSingleTop(
                        HtmlPreviewRoute(io.zer0.muse.ui.screen.HtmlPreviewStore.put(navController.context, html)),
                    )
                },
            )
        }
    }
    // 归档聊天列表 — 从首页归档入口进入
    composable<ArchivedChatsRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        val state by sharedViewModel.state.collectAsStateWithLifecycle()
        ArchivedChatsScreen(
            sessions = state.archivedSessions,
            onBack = { navController.popBackStackSafe() },
            onUnarchive = { id -> sharedViewModel.setSessionArchived(id, false) },
            onOpenSession = { id ->
                sharedViewModel.switchSession(id)
                navController.popBackStack(HomeRoute, inclusive = false)
            },
            // ST-01: 归档会话加载失败错误态 + 重试
            error = state.archivedSessionsError,
            onRetry = { sharedViewModel.retryLoadArchivedSessions() },
            // ST-02: 取消归档可撤销 — 撤销 = 重新归档
            onUnarchiveUndo = { id -> sharedViewModel.setSessionArchived(id, true) },
        )
    }

    // 已归档群聊列表 — 2026-11-20 补齐(群聊归档后此前无任何恢复入口)
    composable<ArchivedGroupChatsRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        val groupChatViewModel: GroupChatViewModel = koinViewModel()
        val groupState by groupChatViewModel.state.collectAsStateWithLifecycle()
        ArchivedGroupChatsScreen(
            chats = groupState.archivedChats,
            onBack = { navController.popBackStackSafe() },
            onUnarchive = { id -> groupChatViewModel.toggleArchive(id, false) },
            onOpenChat = { id -> navController.navigateSingleTop(GroupChatDetailRoute(id)) },
            // 与 ArchivedChatsScreen 的 ST-02 一致:撤销 = 重新归档
            onUnarchiveUndo = { id -> groupChatViewModel.toggleArchive(id, true) },
        )
    }

    // 文件夹独立详情页：点文件夹进来就是里面的对话（新建到此文件夹 / 添加已有对话 / 移出）。
    composable<FolderDetailRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) { backStackEntry ->
        val folderId = backStackEntry.toRoute<FolderDetailRoute>().folderId
        val state by sharedViewModel.state.collectAsStateWithLifecycle()
        val folder = state.folders.firstOrNull { it.id == folderId }
        FolderDetailScreen(
            folderName = folder?.name.orEmpty(),
            sessions = state.sessions.filter { it.folderId == folderId },
            ungroupedSessions = state.sessions.filter { it.folderId == null },
            onBack = { navController.popBackStackSafe() },
            onOpenSession = { id ->
                sharedViewModel.switchSession(id)
                navController.navigateSingleTop(ChatDetailRoute)
            },
            onCreateInFolder = {
                sharedViewModel.createNewSession(folderId = folderId)
                navController.navigateSingleTop(ChatDetailRoute)
            },
            onAddSession = { id -> sharedViewModel.moveSessionToFolder(id, folderId) },
            onRemoveSession = { id -> sharedViewModel.moveSessionToFolder(id, null) },
        )
    }

    // v0.27: 聊天详情页 — 从首页 push 进入,右滑入场 + 左滑返回(滑动式 push 过渡)
    // P1-4 平板适配:Expanded 模式下双列布局(左 ChatListScreen 40% + 右 ChatScreen 60%),
    //               Compact/Medium 保持单列 push/pop
    composable<ChatDetailRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        CompositionLocalProvider(LocalMuseAnimatedVisibilityScope provides this) {
            val state by sharedViewModel.state.collectAsStateWithLifecycle()
            val widthClass = rememberWindowWidthClass()
            if (widthClass == WindowWidthClass.Expanded) {
                // P1-4: Expanded 双列布局 — 左列任务列表(40%) + 右列聊天(60%)
                Row(modifier = Modifier.fillMaxSize()) {
                    // 左列:任务列表(与 HomeScreen Tab 0 同源,共享 sharedViewModel.state)
                    Box(modifier = Modifier.weight(0.4f).fillMaxSize()) {
                        ChatListScreen(
                            sessions = state.sessions,
                            folders = state.folders,
                            currentSessionId = state.currentSessionId,
                            onSelect = { id -> sharedViewModel.switchSession(id) },
                            onCreate = { sharedViewModel.createNewSession() },
                            onDelete = sharedViewModel::deleteSession,
                            onRename = { session ->
                                sharedViewModel.renameSession(session.id, session.title)
                            },
                            onRenameTo = { session, newName ->
                                sharedViewModel.renameSession(session.id, newName)
                            },
                            onTogglePinned = sharedViewModel::togglePinned,
                            // 宽屏双栏遗漏修复:此前未传该回调,默认空 lambda 让置顶拖拽排序松手即失效。
                            onReorderPinned = sharedViewModel::reorderPinnedSessions,
                            onMoveSessionToFolder = sharedViewModel::moveSessionToFolder,
                            onCreateFolder = sharedViewModel::createFolder,
                            onRenameFolder = sharedViewModel::renameFolder,
                            onDeleteFolder = sharedViewModel::deleteFolder,
                            onToggleFolderExpanded = sharedViewModel::toggleFolderExpanded,
                            onOpenFolder = { id -> navController.navigateSingleTop(FolderDetailRoute(id)) },
                            assistants = state.assistants,
                            currentAssistant = state.currentAssistant,
                            archivedSessions = state.archivedSessions,
                            onArchive = { id -> sharedViewModel.setSessionArchived(id, true) },
                            onOpenArchivedChats = { navController.navigateSingleTop(ArchivedChatsRoute) },
                            onOpenScheduledTasks = { navController.navigateSingleTop(ScheduledTasksRoute) },
                            onOpenQuickNotes = { navController.navigateSingleTop(QuickNotesRoute) },
                            onOpenQuickTranslate = { navController.navigateSingleTop(TranslateRoute) },
                            onOpenKnowledgeBase = { navController.navigateSingleTop(KnowledgeRoute) },
                            onOpenRecentlyDeleted = { navController.navigateSingleTop(RecentlyDeletedRoute) },
                            onOpenAssistants = { navController.navigateSingleTop(AssistantsRoute) },
                            isSessionsLoading = state.isSessionsLoading,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    // 右列:聊天页(onBack=null,列表常驻无需返回按钮)
                    Box(modifier = Modifier.weight(0.6f).fillMaxSize()) {
                        ChatScreen(
                            onOpenProviderSettings = { navController.navigateSingleTop(io.zer0.muse.ui.navigation.SettingsModelRoute) },
                            onOpenMcpSettings = { navController.openMcpSettings(it) },
                            onOpenAssistants = { navController.navigateSingleTop(AssistantsRoute) },
                            onBack = null,
                            isAgentMode = state.isAgentMode,
                            viewModel = sharedViewModel,
                            onHtmlPreview = { html ->
                                navController.navigateSingleTop(
                                    HtmlPreviewRoute(io.zer0.muse.ui.screen.HtmlPreviewStore.put(navController.context, html)),
                                )
                            },
                            onOpenSkills = { navController.navigateSingleTop(SkillsRoute) },
                            onOpenWorkspace = { path -> navController.navigateSingleTop(WorkspaceRoute(path)) },
                            onOpenPromptTemplateManager = { navController.navigateSingleTop(PromptTemplateManagerRoute) },
                            onOpenMediaStudio = { navController.navigateSingleTop(MediaStudioRoute) },
                        )
                    }
                }
            } else {
                ChatScreen(
                    onOpenProviderSettings = { navController.navigateSingleTop(io.zer0.muse.ui.navigation.SettingsModelRoute) },
                    onOpenMcpSettings = { navController.openMcpSettings(it) },
                    onOpenAssistants = { navController.navigateSingleTop(AssistantsRoute) },
                    onBack = {
                        // 退出对话时触发 AI 摘要命名(仅当标题仍为默认值且有至少一轮完整对话)
                        val currentSessionId = sharedViewModel.state.value.currentSessionId
                        if (!sharedViewModel.state.value.isAgentMode && currentSessionId != null) {
                            sharedViewModel.autoTitleOnExit(currentSessionId)
                        }
                        if (sharedViewModel.state.value.isAgentMode) {
                            sharedViewModel.setAgentMode(false)
                        }
                        navController.popBackStackSafe()
                    },
                    isAgentMode = state.isAgentMode,
                    // HTML/SVG 代码块全屏预览:通过 HtmlPreviewStore 中转 ID 跳转，避免 SavedState 超限
                    onHtmlPreview = { html ->
                        navController.navigateSingleTop(
                            HtmlPreviewRoute(io.zer0.muse.ui.screen.HtmlPreviewStore.put(navController.context, html)),
                        )
                    },
                    onOpenSkills = { navController.navigateSingleTop(SkillsRoute) },
                    onOpenWorkspace = { path -> navController.navigateSingleTop(WorkspaceRoute(path)) },
                    onOpenPromptTemplateManager = { navController.navigateSingleTop(PromptTemplateManagerRoute) },
                    onOpenMediaStudio = { navController.navigateSingleTop(MediaStudioRoute) },
                )
            }
        } // 关闭共享元素作用域注入
    }
    // v1.30: 群聊详情页 — 从群聊列表 push 进入,右滑入场 + 左滑返回
    // B0-07: 提示词模板管理页(从聊天/群聊模板弹窗进入)
    composable<PromptTemplateManagerRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        PromptTemplateManagerPage(
            onBack = { navController.popBackStackSafe() },
        )
    }
    composable<GroupChatDetailRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) { backStackEntry ->
        val chatId = backStackEntry.arguments?.getString("chatId").orEmpty()
        io.zer0.muse.ui.groupchat.GroupChatDetailScreen(
            chatId = chatId,
            onBack = { navController.popBackStackSafe() },
            // HTML/SVG 代码块全屏预览:通过 HtmlPreviewStore 中转 ID 跳转，避免 SavedState 超限
            onHtmlPreview = { html ->
                navController.navigateSingleTop(
                    HtmlPreviewRoute(io.zer0.muse.ui.screen.HtmlPreviewStore.put(navController.context, html)),
                )
            },
            onOpenPromptTemplateManager = { navController.navigateSingleTop(PromptTemplateManagerRoute) },
            // v1.0.72: 编辑助手供应商 → 模型与服务设置页
            onEditAssistantProvider = { navController.navigateSingleTop(io.zer0.muse.ui.navigation.SettingsModelRoute) },
        )
    }
    // 定时任务(首页大方块入口)
    composable<ScheduledTasksRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        io.zer0.muse.ui.schedule.ScheduledTasksScreen(
            onBack = { navController.popBackStackSafe() },
        )
    }
    composable<ScheduledTaskRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) { backStackEntry ->
        val route = backStackEntry.toRoute<ScheduledTaskRoute>()
        io.zer0.muse.ui.schedule.ScheduledTasksScreen(
            onBack = { navController.popBackStackSafe() },
            initialTaskId = route.taskId,
            initialExecutionId = route.executionId,
        )
    }
    // v1.136: 快速记录(首页大方块入口替代原知识库)
    // v1.0.17: 改用 QuickNotesViewModel(Room 持久化 + 回收站),替代 QuickNoteStore
    composable<QuickNotesRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        val quickNotesViewModel: QuickNotesViewModel = koinViewModel()
        QuickNotesScreen(
            onBack = { navController.popBackStackSafe() },
            viewModel = quickNotesViewModel,
            onSendToNewChat = { text ->
                sharedViewModel.sendToNewChat(text)
                navController.navigateSingleTop(ChatDetailRoute)
            },
        )
    }
    // 通知点击:打开指定快速记录并展开正文。
    composable<QuickNoteRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) { backStackEntry ->
        val route = backStackEntry.toRoute<QuickNoteRoute>()
        val quickNotesViewModel: QuickNotesViewModel = koinViewModel()
        QuickNotesScreen(
            onBack = { navController.popBackStackSafe() },
            viewModel = quickNotesViewModel,
            initialNoteId = route.noteId,
            onSendToNewChat = { text ->
                sharedViewModel.sendToNewChat(text)
                navController.navigateSingleTop(ChatDetailRoute)
            },
        )
    }
    // v1.126: Agent 私信收件箱(从 Agent 设置页进入)
    composable<AgentDmRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        io.zer0.muse.ui.agentdm.AgentDmScreen(
            onBack = { navController.popBackStackSafe() },
        )
    }
    // v1.127: 表情包管理页
    // v1.97 gap8: 独立翻译页(设置 → 工具 → AI 翻译)
    composable<TranslateRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        io.zer0.muse.ui.translate.TranslateScreen(
            onBack = { navController.popBackStackSafe() },
            onSendToNewChat = { text ->
                // 先建会话再跳转。直接先跳再异步建会话，用户可能落到旧会话上，
                // 表现就是“点了发送但还停在翻译页、最近会话也没多东西”。
                sharedViewModel.sendToNewChat(text) {
                    navController.navigate(ChatDetailRoute) {
                        popUpTo(TranslateRoute) { inclusive = true }
                    }
                }
            },
        )
    }
    // v2.0: 最近删除页(从 ChatListScreen 进入)
    composable<RecentlyDeletedRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) {
        RecentlyDeletedScreen(
            onBack = { navController.popBackStackSafe() },
        )
    }
    // HTML 全屏预览页 — 从消息气泡内 HTML/SVG 代码块入口进入
    // 类型安全路由直接传递原始 HTML，无需 URL 编码
    composable<HtmlPreviewRoute>(
        enterTransition = { MuseTransitions.horizontalPushEnter() },
        popExitTransition = { MuseTransitions.horizontalPushPopExit() },
    ) { backStackEntry ->
        val previewId = backStackEntry.toRoute<HtmlPreviewRoute>().previewId
        io.zer0.muse.ui.screen.HtmlPreviewByIdScreen(
            previewId = previewId,
            onBack = { navController.popBackStackSafe() },
        )
    }
}

private fun androidx.navigation.NavHostController.openMcpSettings(serverId: String?) {
    if (serverId == null) {
        navigateSingleTop(SettingsMcpRoute)
    } else {
        navigateSingleTop(McpServerSettingsRoute(serverId))
    }
}
