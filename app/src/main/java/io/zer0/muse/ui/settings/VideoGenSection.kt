@file:Suppress("FunctionNaming")

package io.zer0.muse.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.ai.core.Model
import io.zer0.ai.core.ProviderConfig
import io.zer0.muse.R
import io.zer0.muse.data.media.MediaGenerationRoute
import io.zer0.muse.data.media.MediaGenerationRouting
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.VideoGenConfig
import io.zer0.muse.ui.common.form.MuseChip
import io.zer0.muse.ui.common.form.MuseSelectionSheet
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.settings.ChevronRight
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.common.surface.CardGroup
import io.zer0.muse.ui.common.surface.MuseListItem
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import androidx.compose.foundation.lazy.items as lazyItems

/**
 * 视频生成默认参数设置。
 *
 * 用户可在此设置默认视频供应商、模型、时长和分辨率。
 * ChatViewModel.execGenerateVideo 在 LLM 未显式指定时优先使用此配置。
 */
@Composable
fun VideoGenSection(settings: SettingsRepository = koinInject(), scope: CoroutineScope) {
    val config by settings.videoGenConfigFlow.collectAsStateWithLifecycle(initialValue = VideoGenConfig())
    var localConfig by remember(config) { mutableStateOf(config) }
    var showModelSelector by remember { mutableStateOf(false) }
    val providers by settings.providersFlow.collectAsStateWithLifecycle(initialValue = null)

    // 只显示有视频输出模型的供应商
    val videoProviders = remember(providers) { providers.orEmpty().filter(MediaGenerationRouting::videoCandidate) }
    val route = remember(providers, localConfig.providerId, localConfig.modelId) {
        MediaGenerationRouting.resolveVideo(providers.orEmpty(), localConfig.providerId, localConfig.modelId)
    }
    val ready = route as? MediaGenerationRoute.Ready
    val selectedProvider = ready?.provider ?: providers?.firstOrNull { it.id == localConfig.providerId }
    val selectedModelName = ready?.let { current ->
        current.provider.models.firstOrNull { it.id == current.modelId }?.name ?: current.modelId
    }

    fun update(change: (VideoGenConfig) -> VideoGenConfig) {
        val updated = change(localConfig)
        localConfig = updated
        scope.launch { settings.saveVideoGenConfig(updated) }
    }


    CardGroup(title = { Text(stringResource(R.string.settings_video_gen_section)) }) {
        if (providers == null) {
            content(key = "video_gen_loading") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(MusePaddings.cardInner),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MuseSpinner(size = MuseIconSizes.iconMedium)
                }
            }
        } else {
            item(
                key = "video_gen_model",
                onClick = { showModelSelector = true },
                leadingContent = {
                    MediaProviderAvatar(
                        provider = selectedProvider,
                        fallbackIcon = MuseIcons.movie,
                    )
                },
                headlineContent = {
                    Text(
                        selectedModelName?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.settings_video_gen_select_model),
                    )
                },
                supportingContent = {
                    val status = when (route) {
                        is MediaGenerationRoute.Ready -> {
                            if (localConfig.modelId.isNotBlank() && localConfig.modelId != route.modelId) {
                                stringResource(R.string.media_creation_video_fallback, route.provider.displayName)
                            } else {
                                route.provider.displayName
                            }
                        }
                        is MediaGenerationRoute.Unavailable -> stringResource(route.issue.messageRes)
                    }
                    Text(status)
                },
                trailingContent = { ChevronRight() },
            )
        }
    }

    if (showModelSelector) {
        VideoModelSelectorDialog(
            providers = videoProviders,
            selectedProviderId = localConfig.providerId,
            selectedModelId = localConfig.modelId,
            onSelect = { providerId, modelId ->
                update { it.copy(providerId = providerId, modelId = modelId) }
                showModelSelector = false
            },
            onDismiss = { showModelSelector = false },
        )
    }
}

@Composable
private fun VideoModelSelectorDialog(
    providers: List<ProviderConfig>,
    selectedProviderId: String,
    selectedModelId: String,
    onSelect: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var currentProviderId by remember(selectedProviderId) { mutableStateOf(selectedProviderId) }

    LaunchedEffect(providers) {
        if (providers.isNotEmpty() && providers.none { it.id == currentProviderId }) {
            currentProviderId = providers.first().id
        }
    }

    val currentProvider = remember(currentProviderId, providers) {
        providers.firstOrNull { it.id == currentProviderId } ?: providers.firstOrNull()
    }

    MuseSelectionSheet(
        title = stringResource(R.string.settings_video_gen_select_model),
        onDismissRequest = onDismiss,
    ) {
        MuseListItem(
            onClick = { onSelect("", "") },
            headlineContent = { Text(stringResource(R.string.media_creation_auto_video)) },
        )
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val provider = currentProvider
            if (provider == null) {
                Text(
                    text = stringResource(R.string.settings_video_gen_no_provider),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = stringResource(R.string.common_provider),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 2.dp),
                ) {
                    lazyItems(providers, key = { it.id }) { p ->
                        MuseChip(
                            selected = p.id == currentProviderId,
                            onClick = { currentProviderId = p.id },
                            label = p.displayName,
                        )
                    }
                }

                val models = provider.models.filter { it.supportsVideoOutput() }
                Text(
                    text = stringResource(R.string.settings_video_gen_model_label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (models.isEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_video_gen_no_model),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(models, key = { "${it.providerId}:${it.id}" }) { model ->
                            val selected = model.id == selectedModelId && provider.id == selectedProviderId
                            VideoModelGridCard(
                                model = model,
                                selected = selected,
                                onClick = { onSelect(provider.id, model.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoModelGridCard(model: Model, selected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        shape = MuseShapes.medium,
        tonalElevation = if (selected) 2.dp else 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = model.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
                // LAYOUT-01: Row 内文本取宽 + 限行，防放大字号下被右侧选中图标挤成一列
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (selected) {
                Icon(
                    imageVector = MuseIcons.check,
                    contentDescription = stringResource(R.string.settings_video_gen_selected),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
