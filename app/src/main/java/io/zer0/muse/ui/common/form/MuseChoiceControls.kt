package io.zer0.muse.ui.common.form

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.theme.MuseAlpha
import io.zer0.muse.ui.theme.MuseBorderWidth
import io.zer0.muse.ui.theme.MuseButtonSize
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing

@Composable
fun MuseTextAction(text: String, onClick: () -> Unit, enabled: Boolean = true, destructive: Boolean = false) {
    MuseCapsuleButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        destructive = destructive,
        variant = IosCapsuleButtonVariant.Text,
        fillWidth = false,
        size = MuseButtonSize.Compact,
    )
}

@Composable
fun MuseCheckbox(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val accent = if (checked) colors.primary else colors.outline
    val tint = if (enabled) accent else accent.copy(alpha = MuseAlpha.disabledContent)
    val target = if (onCheckedChange == null) {
        Modifier
    } else {
        Modifier.size(MuseIconSizes.touchTarget)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange)
    }
    Box(modifier = target, contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier.size(MuseIconSizes.iconMedium)
                .background(if (checked) tint else Color.Transparent, MuseShapes.small)
                .border(MuseBorderWidth.thin, tint, MuseShapes.small),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                Icon(
                    imageVector = MuseIcons.check,
                    contentDescription = null,
                    tint = colors.onPrimary,
                    modifier = Modifier.size(MuseIconSizes.iconTiny),
                )
            }
        }
    }
}

/** The selectable row owns the action and touch target. */
@Composable
fun MuseRadioIndicator(selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    val tint = if (selected) colors.primary else colors.outline
    Box(
        modifier = Modifier.size(MuseIconSizes.iconMedium)
            .border(MuseBorderWidth.medium, tint, CircleShape)
            .semantics { this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Box(Modifier.size(MuseSpacing.sm).background(tint, CircleShape))
        }
    }
}
