package io.zer0.muse.ui.agentbot

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.zer0.ai.core.ProviderConfig
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.AgentModelRouter
import io.zer0.muse.ui.common.form.MuseSearchField
import io.zer0.muse.ui.common.form.MuseSelectionSheet
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.theme.MuseIconSizes

@Composable
internal fun AgentModelRouteRow(
    role: AgentModelRouter.Role,
    label: String,
    binding: AgentModelRouter.Binding,
    providers: List<ProviderConfig>,
    onSelect: (providerId: String, modelId: String) -> Unit,
    onReset: () -> Unit,
) {
    var expanded by rememberSaveable(role.name) { mutableStateOf(false) }
    val followDefault = stringResource(
        if (role == AgentModelRouter.Role.VISION) R.string.agent_route_follow_main_model else R.string.agent_hub_route_follow_default,
    )
    val route = remember(role, binding, providers) { AgentModelRouter.inspect(role, binding, providers) }
    val subtitle = when (route) {
        AgentModelRouter.Route.Inherited -> followDefault
        is AgentModelRouter.Route.Selected -> {
            val current = "${route.model.name} · ${route.provider.displayName}"
            if (role == AgentModelRouter.Role.BACKGROUND && !route.model.supportsToolCalling()) {
                "$current\n${stringResource(R.string.agent_route_tools_unspecified)}"
            } else {
                current
            }
        }
        is AgentModelRouter.Route.Unavailable -> {
            val reason = stringResource(route.issue.messageRes(role))
            val recovery = stringResource(
                if (role == AgentModelRouter.Role.VISION) R.string.agent_route_choose_vision else R.string.agent_route_using_default,
            )
            "${binding.modelId} · $reason\n$recovery"
        }
    }

    MuseListItem(
        onClick = { expanded = true },
        headlineContent = { Text(label, style = MaterialTheme.typography.bodyMedium) },
        supportingContent = { Text(subtitle, style = MaterialTheme.typography.labelSmall) },
        trailingContent = {
            Icon(
                imageVector = MuseIcons.chevronDown,
                contentDescription = null,
                modifier = Modifier.size(MuseIconSizes.iconSmallTiny),
            )
        },
    )
    if (expanded) {
        AgentRoutePicker(
            role = role,
            title = label,
            followDefault = followDefault,
            providers = providers,
            onSelect = { providerId, modelId ->
                expanded = false
                onSelect(providerId, modelId)
            },
            onReset = {
                expanded = false
                onReset()
            },
            onDismiss = { expanded = false },
        )
    }
}

@Composable
private fun AgentRoutePicker(
    role: AgentModelRouter.Role,
    title: String,
    followDefault: String,
    providers: List<ProviderConfig>,
    onSelect: (String, String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val choices = remember(role, providers) { AgentModelRouter.choices(role, providers) }
    val visible = remember(choices, query) {
        val term = query.trim()
        choices.filter { choice ->
            choice.model.name.contains(term, ignoreCase = true) || choice.model.id.contains(term, ignoreCase = true) ||
                choice.provider.displayName.contains(term, ignoreCase = true)
        }
    }
    MuseSelectionSheet(title = title, onDismissRequest = onDismiss) {
        MuseSearchField(
            query = query,
            onQueryChange = { query = it },
            placeholder = stringResource(R.string.model_switch_search_placeholder),
        )
        MuseListItem(onClick = onReset, headlineContent = { Text(followDefault) })
        if (visible.isEmpty()) {
            Text(
                stringResource(if (choices.isEmpty()) R.string.agent_route_no_models else R.string.search_no_result),
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(visible) { choice ->
                    MuseListItem(
                        onClick = { onSelect(choice.provider.id, choice.model.id) },
                        headlineContent = { Text(choice.model.name) },
                        supportingContent = {
                            val providerName = choice.provider.displayName
                            val detail = if (role == AgentModelRouter.Role.BACKGROUND && !choice.model.supportsToolCalling()) {
                                "$providerName · ${stringResource(R.string.agent_route_tools_unspecified)}"
                            } else {
                                providerName
                            }
                            Text(detail)
                        },
                    )
                }
            }
        }
    }
}

private fun AgentModelRouter.RouteIssue.messageRes(role: AgentModelRouter.Role): Int = when (this) {
    AgentModelRouter.RouteIssue.PROVIDER_MISSING -> R.string.agent_route_provider_missing
    AgentModelRouter.RouteIssue.PROVIDER_DISABLED -> R.string.agent_route_provider_disabled
    AgentModelRouter.RouteIssue.CREDENTIALS_MISSING -> R.string.agent_route_credentials_missing
    AgentModelRouter.RouteIssue.MODEL_MISSING -> R.string.agent_route_model_missing
    AgentModelRouter.RouteIssue.AMBIGUOUS_MODEL -> R.string.agent_route_model_ambiguous
    AgentModelRouter.RouteIssue.CAPABILITY -> if (role == AgentModelRouter.Role.VISION) {
        R.string.agent_route_image_text_required
    } else {
        R.string.agent_route_text_required
    }
}
