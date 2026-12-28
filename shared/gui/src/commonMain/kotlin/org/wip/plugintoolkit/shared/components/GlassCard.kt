package org.wip.plugintoolkit.shared.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.tooling.preview.Preview
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.core.theme.AppTheme
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.features.settings.model.AppearanceSettings
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.preview_glasscard_subtitle
import plugintoolkit.composeapp.generated.resources.preview_glasscard_title

/**
 * @deprecated Glass styling is non-native in Material 3 Expressive. Use [ToolkitCard] instead.
 */
@Deprecated(
    message = "Glass styling is non-native in Material 3 Expressive. Use ToolkitCard instead.",
    replaceWith = ReplaceWith(
        "ToolkitCard(modifier, shape, border = border, onClick = onClick, interactionSource = interactionSource, content = content)",
        "org.wip.plugintoolkit.shared.components.ToolkitCard"
    )
)
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = ToolkitTheme.shapes.large,
    contentPadding: PaddingValues = PaddingValues(ToolkitTheme.spacing.md),
    border: BorderStroke? = BorderStroke(
        width = ToolkitTheme.dimensions.borderUnselected,
        color = androidx.compose.material3.MaterialTheme.colorScheme.outlineVariant
    ),
    onClick: (() -> Unit)? = null,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    content: @Composable ColumnScope.() -> Unit
) {
    ToolkitCard(
        modifier = modifier,
        shape = shape,
        contentPadding = contentPadding,
        border = border,
        onClick = onClick,
        interactionSource = interactionSource,
        content = content
    )
}

@Preview
@Composable
private fun GlassCardPreview() {
    AppTheme(appearance = AppearanceSettings()) {
        Box(modifier = Modifier.padding(ToolkitTheme.spacing.medium)) {
            ToolkitCard {
                Text(stringResource(Res.string.preview_glasscard_title), style = ToolkitTheme.typography.bodyLarge)
                Text(stringResource(Res.string.preview_glasscard_subtitle), style = ToolkitTheme.typography.bodySmall)
            }
        }
    }
}
