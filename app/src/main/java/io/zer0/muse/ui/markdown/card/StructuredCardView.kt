package io.zer0.muse.ui.markdown.card

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.muse.R
import io.zer0.muse.data.card.CardDataStore
import io.zer0.muse.data.card.CardTemplate
import io.zer0.muse.data.card.ChecklistStateStore
import io.zer0.muse.data.card.StructuredCard
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.navigation.MuseTopBar
import io.zer0.muse.ui.common.surface.MuseDialogWindowEffect
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Composable
internal fun StructuredCardView(
    template: CardTemplate,
    initialData: String?,
    cardId: String?,
    stateOwnerId: String?,
    dataStore: CardDataStore?,
    checklistStore: ChecklistStateStore?,
    expanded: Boolean,
    showPreviewButton: Boolean,
    onPinToSpaces: (() -> Unit)?,
    onRefineInChat: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val initial = remember(template, initialData) { StructuredCard.supportedData(template, initialData) }
    val liveData = if (dataStore != null && cardId != null) {
        val live by remember(dataStore, cardId) { dataStore.data.map { it[cardId] }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = dataStore.get(cardId))
        live
    } else {
        null
    }
    // A malformed refresh must not replace the last renderable card.
    var lastGood by remember(cardId, template, initial) { mutableStateOf(initial) }
    val validLive = remember(template, liveData, initial?.title) {
        StructuredCard.supportedData(template, liveData, initial?.title)
    }
    LaunchedEffect(validLive) {
        if (validLive != null) lastGood = validLive
    }
    val card = validLive ?: lastGood
    if (card == null) {
        Text(
            text = stringResource(R.string.structured_card_unavailable),
            style = MaterialTheme.typography.bodyMedium,
            modifier = modifier.padding(MuseSpacing.sm),
        )
        return
    }

    val items by rememberUpdatedState(card.itemIds)
    val checked = if (template == CardTemplate.CHECKLIST && stateOwnerId != null && checklistStore != null) {
        val state by remember(checklistStore, stateOwnerId) { checklistStore.observe(stateOwnerId) }
            .collectAsStateWithLifecycle(initialValue = null)
        state
    } else {
        null
    }
    val change = remember(template, checklistStore, stateOwnerId) {
        if (template == CardTemplate.CHECKLIST && checklistStore != null && stateOwnerId != null) {
            { id: String, value: Boolean ->
                id in items && checklistStore.setChecked(stateOwnerId, id, value)
            }
        } else {
            null
        }
    }
    val progress = stringResource(R.string.structured_card_progress, "{done}", "{total}")
    val saveError = stringResource(R.string.structured_card_save_failed)
    val payload = remember(card, checked, progress, saveError) {
        buildJsonObject {
            put("data", card.data)
            put("checked", JsonArray(card.itemIds.filter { it in checked.orEmpty() }.map(::JsonPrimitive)))
            put("editable", checked != null)
            put("progress", progress)
            put("saveError", saveError)
        }.toString()
    }
    val currentPayload by rememberUpdatedState(payload)
    val runtimeId = cardId ?: "structured-card-preview"
    val readData = remember(runtimeId) { { id: String -> currentPayload.takeIf { id == runtimeId } } }
    val host = CardHost(
        readData = readData,
        cardId = runtimeId,
        pushToken = remember(payload) { CardPushToken(payload) },
        onChecklistChange = change,
    )
    var fullscreen by rememberSaveable(cardId, template) { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
        shape = MuseShapes.medium,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(MuseSpacing.sm)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MuseSpacing.xs),
            ) {
                Text(
                    text = card.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (showPreviewButton) {
                    MuseTactileButton(
                        icon = MuseIcons.expand,
                        onClick = { fullscreen = true },
                        contentDescription = stringResource(R.string.html_preview_button_cd),
                        size = MuseIconSizes.touchTarget,
                        iconSize = MuseIconSizes.iconSmall,
                    )
                }
                if (onPinToSpaces != null) {
                    MuseTactileButton(
                        icon = MuseIcons.pin,
                        onClick = onPinToSpaces,
                        contentDescription = stringResource(R.string.agent_space_pin_card_cd),
                        size = MuseIconSizes.touchTarget,
                        iconSize = MuseIconSizes.iconSmall,
                    )
                }
                if (onRefineInChat != null) {
                    MuseTactileButton(
                        icon = MuseIcons.edit,
                        onClick = onRefineInChat,
                        contentDescription = stringResource(R.string.agent_space_refine_card_cd),
                        size = MuseIconSizes.touchTarget,
                        iconSize = MuseIconSizes.iconSmall,
                    )
                }
            }
            TemplateBody(expanded, host)
        }
    }
    if (fullscreen) {
        Dialog(
            onDismissRequest = { fullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            MuseDialogWindowEffect(forceFullScreen = true)
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(modifier = Modifier.fillMaxSize().navigationBarsPadding()) {
                    MuseTopBar(title = card.title, onBack = { fullscreen = false })
                    Column(
                        modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                            .padding(horizontal = MusePaddings.screen),
                    ) {
                        TemplateBody(expanded = true, host = host)
                    }
                }
            }
        }
    }
}

@Composable
private fun TemplateBody(expanded: Boolean, host: CardHost) {
    val spec = remember(expanded) {
        CardSpec(language = CardLanguage.HTML, code = StructuredCardMarkup.html(expanded), allowFocusOverflow = false)
    }
    key(host.cardId, host.onChecklistChange) {
        CardRuntime(spec = spec, host = host)
    }
}
