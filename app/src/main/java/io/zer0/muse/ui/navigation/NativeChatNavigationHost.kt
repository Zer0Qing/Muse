package io.zer0.muse.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.AgentBotRepository
import io.zer0.muse.data.artifact.ArtifactEntity
import io.zer0.muse.data.artifact.ArtifactRepository
import io.zer0.muse.data.session.MessageEntity
import io.zer0.muse.data.session.SessionEntity
import io.zer0.muse.data.session.SessionRepository
import io.zer0.muse.tools.NativeChatDestination
import io.zer0.muse.ui.artifact.ArtifactOpenHost
import io.zer0.muse.ui.chat.ChatViewModel
import io.zer0.muse.ui.common.feedback.MuseToast
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

internal data class NativeChatLinkSource(
    val messageId: String,
    val openTask: ((taskId: String, sessionId: String) -> Boolean)? = null,
)

internal val LocalNativeChatLinkSource = staticCompositionLocalOf<NativeChatLinkSource?> { null }
internal val LocalNativeChatLinkOpener =
    staticCompositionLocalOf<((NativeChatLinkSource, NativeChatDestination) -> Unit)?> { null }

private data class ScopedArtifactLink(
    val artifact: ArtifactEntity,
    val entry: NavBackStackEntry?,
    val generation: Long,
)

internal fun isNativeChatLinkSource(
    message: MessageEntity,
    session: SessionEntity,
    visibleSessionId: String?,
    destination: NativeChatDestination,
): Boolean = message.sessionId == session.id && session.id == visibleSessionId &&
    session.deletedAt == null && !session.isMiniPhone && !session.externalA2aSession &&
    message.deletedAt == null && message.role.equals("assistant", ignoreCase = true) &&
    message.content.contains("](${destination.url})")

@Composable
internal fun NativeChatNavigationHost(
    navController: NavHostController,
    viewModel: ChatViewModel,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val sessionRepository: SessionRepository = koinInject()
    val artifactRepository: ArtifactRepository = koinInject()
    val taskRepository: AgentBotRepository = koinInject()
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf<Job?>(null) }
    var artifactLink by remember { mutableStateOf<ScopedArtifactLink?>(null) }

    fun visibleSessionId(agent: Boolean): String? = viewModel.state.value.let { state ->
        when {
            state.isAgentMode != agent -> null
            agent -> state.agentSessionId
            else -> state.currentSessionId
        }
    }

    fun unavailable() = MuseToast.show(context.getString(R.string.chat_native_link_unavailable))

    val open: (NativeChatLinkSource, NativeChatDestination) -> Unit = { linkSource, destination ->
        opening?.cancel()
        val originalEntry = navController.currentBackStackEntry
        val originalDestination = originalEntry?.destination
        val generation = ProcessWriteGate.generation
        opening = scope.launch {
            if (originalDestination?.hasRoute<HomeRoute>() != true &&
                originalDestination?.hasRoute<ChatDetailRoute>() != true
            ) return@launch
            if (ProcessWriteGate.restoring) {
                unavailable()
                return@launch
            }
            val applied = resultOf {
                val message = sessionRepository.getMessageById(linkSource.messageId) ?: return@resultOf false
                val session = sessionRepository.getSessionById(message.sessionId) ?: return@resultOf false
                val artifact = (destination as? NativeChatDestination.Artifact)?.let { artifactRepository.getById(it.id) }
                val task = (destination as? NativeChatDestination.Task)?.let { taskRepository.getTask(it.id) }
                currentCoroutineContext().ensureActive()
                if (navController.currentBackStackEntry !== originalEntry || ProcessWriteGate.restoring ||
                    ProcessWriteGate.generation != generation ||
                    !isNativeChatLinkSource(message, session, visibleSessionId(session.isAgentSession), destination)
                ) return@resultOf false
                when (destination) {
                    NativeChatDestination.Page.DIAGNOSTICS -> navController.navigateSingleTop(SettingsDiagnosticsRoute)
                    NativeChatDestination.Page.MODEL_SETTINGS -> navController.navigateSingleTop(SettingsModelRoute)
                    NativeChatDestination.Page.AGENT_SETTINGS -> navController.navigateSingleTop(SettingsAgentRoute)
                    NativeChatDestination.Page.SCHEDULED_TASKS -> navController.navigateSingleTop(ScheduledTasksRoute)
                    NativeChatDestination.Page.ARTIFACTS -> navController.navigateSingleTop(ArtifactCenterRoute)
                    is NativeChatDestination.Artifact -> {
                        if (artifact == null || artifact.sessionId != session.id) return@resultOf false
                        artifactLink = ScopedArtifactLink(artifact, originalEntry, generation)
                    }
                    is NativeChatDestination.Task -> {
                        val openTask = linkSource.openTask ?: return@resultOf false
                        if (!session.isAgentSession || task?.originSessionId != session.id) return@resultOf false
                        return@resultOf openTask(destination.id, session.id)
                    }
                }
                true
            }.onError { _, _ -> Logger.w("NativeChatNavigation", "Could not open the requested app page") }
            if (applied.getOrNull() != true) unavailable()
        }
    }
    CompositionLocalProvider(LocalNativeChatLinkOpener provides open) { content() }

    artifactLink?.let { selected ->
        val observedEntry by navController.currentBackStackEntryAsState()
        val currentEntry = observedEntry ?: navController.currentBackStackEntry
        val activeSessionFlow = remember(viewModel) {
            viewModel.state.map { state ->
                if (state.isAgentMode) state.agentSessionId else state.currentSessionId
            }.distinctUntilChanged()
        }
        val activeSession by activeSessionFlow.collectAsStateWithLifecycle(initialValue = selected.artifact.sessionId)
        val artifactFlow = remember(selected, artifactRepository) { artifactRepository.observeById(selected.artifact.id) }
        val artifact by artifactFlow.collectAsStateWithLifecycle(initialValue = selected.artifact)
        val valid = currentEntry === selected.entry && activeSession == selected.artifact.sessionId &&
            selected.generation == ProcessWriteGate.generation && !ProcessWriteGate.restoring &&
            artifact?.sessionId == selected.artifact.sessionId
        LaunchedEffect(selected, valid) {
            if (!valid && artifactLink === selected) artifactLink = null
        }
        ArtifactOpenHost(
            artifact = artifact?.takeIf { valid && it.id == selected.artifact.id },
            onDismiss = { artifactLink = null },
        )
    }
}
