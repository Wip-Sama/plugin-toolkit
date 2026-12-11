package org.wip.plugintoolkit.ui.titlebar

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.shared.components.LONG_TOOLTIP_DELAY
import org.wip.plugintoolkit.shared.components.ToolkitTooltipBox
import org.wip.plugintoolkit.shared.components.ToolkitTooltipPosition
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.action_close
import plugintoolkit.composeapp.generated.resources.action_maximize
import plugintoolkit.composeapp.generated.resources.action_minimize
import plugintoolkit.composeapp.generated.resources.action_restore

private val MAC_CLOSE_COLOR = Color(0xFFFF5F56)
private val MAC_MINIMIZE_COLOR = Color(0xFFFFBD2E)
private val MAC_MAXIMIZE_COLOR = Color(0xFF27C93F)
private val MAC_BORDER_COLOR = Color(0x33000000)
private val WINDOWS_CLOSE_HOVER = Color(0xFFE81123)
private val WINDOWS_CLOSE_PRESSED = Color(0xFFC4101F)

private const val WINDOW_ICON_VIEWPORT = 16f
private const val WINDOW_ICON_STROKE_WIDTH = 1f

private val WindowMinimizeIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "WindowMinimize",
        defaultWidth = WINDOW_ICON_VIEWPORT.dp,
        defaultHeight = WINDOW_ICON_VIEWPORT.dp,
        viewportWidth = WINDOW_ICON_VIEWPORT,
        viewportHeight = WINDOW_ICON_VIEWPORT
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = WINDOW_ICON_STROKE_WIDTH,
            strokeLineCap = StrokeCap.Square
        ) {
            moveTo(3f, 8.5f)
            horizontalLineTo(13f)
        }
    }.build()
}

private val WindowMaximizeIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "WindowMaximize",
        defaultWidth = WINDOW_ICON_VIEWPORT.dp,
        defaultHeight = WINDOW_ICON_VIEWPORT.dp,
        viewportWidth = WINDOW_ICON_VIEWPORT,
        viewportHeight = WINDOW_ICON_VIEWPORT
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = WINDOW_ICON_STROKE_WIDTH
        ) {
            moveTo(5f, 3.5f)
            horizontalLineTo(11f)
            arcTo(1.5f, 1.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 12.5f, 5f)
            verticalLineTo(11f)
            arcTo(1.5f, 1.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 11f, 12.5f)
            horizontalLineTo(5f)
            arcTo(1.5f, 1.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 3.5f, 11f)
            verticalLineTo(5f)
            arcTo(1.5f, 1.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 5f, 3.5f)
            close()
        }
    }.build()
}

private val WindowUnmaximizeIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "WindowUnmaximize",
        defaultWidth = WINDOW_ICON_VIEWPORT.dp,
        defaultHeight = WINDOW_ICON_VIEWPORT.dp,
        viewportWidth = WINDOW_ICON_VIEWPORT,
        viewportHeight = WINDOW_ICON_VIEWPORT
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = WINDOW_ICON_STROKE_WIDTH
        ) {
            moveTo(4.75f, 5.5f)
            horizontalLineTo(9.25f)
            arcTo(1.25f, 1.25f, 0f, isMoreThanHalf = false, isPositiveArc = true, 10.5f, 6.75f)
            verticalLineTo(11.25f)
            arcTo(1.25f, 1.25f, 0f, isMoreThanHalf = false, isPositiveArc = true, 9.25f, 12.5f)
            horizontalLineTo(4.75f)
            arcTo(1.25f, 1.25f, 0f, isMoreThanHalf = false, isPositiveArc = true, 3.5f, 11.25f)
            verticalLineTo(6.75f)
            arcTo(1.25f, 1.25f, 0f, isMoreThanHalf = false, isPositiveArc = true, 4.75f, 5.5f)
            close()
        }
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = WINDOW_ICON_STROKE_WIDTH
        ) {
            moveTo(5.5f, 5.5f)
            verticalLineTo(4.75f)
            curveTo(5.5f, 4.05964f, 6.05964f, 3.5f, 6.75f, 3.5f)
            horizontalLineTo(11.25f)
            curveTo(11.9404f, 3.5f, 12.5f, 4.05964f, 12.5f, 4.75f)
            verticalLineTo(9.25f)
            curveTo(12.5f, 9.94036f, 11.9404f, 10.5f, 11.25f, 10.5f)
            horizontalLineTo(10.5f)
        }
    }.build()
}

private val WindowCloseIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "WindowClose",
        defaultWidth = WINDOW_ICON_VIEWPORT.dp,
        defaultHeight = WINDOW_ICON_VIEWPORT.dp,
        viewportWidth = WINDOW_ICON_VIEWPORT,
        viewportHeight = WINDOW_ICON_VIEWPORT
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = WINDOW_ICON_STROKE_WIDTH,
            strokeLineCap = StrokeCap.Round
        ) {
            moveTo(3.5f, 3.5f)
            lineTo(12.5f, 12.5f)
            moveTo(12.5f, 3.5f)
            lineTo(3.5f, 12.5f)
        }
    }.build()
}

/**
 * Window control buttons (Minimize, Maximize/Restore, Close).
 * Adapts to host operating system style (macOS traffic lights vs Windows/Linux caption buttons).
 */
@Composable
fun WindowControls(
    controller: WindowController,
    modifier: Modifier = Modifier,
    isMac: Boolean = PlatformUtils.isMac
) {
    if (isMac) {
        MacWindowControls(controller = controller, modifier = modifier)
    } else {
        WindowsWindowControls(controller = controller, modifier = modifier)
    }
}

/**
 * macOS style traffic light window controls.
 */
@Composable
fun MacWindowControls(
    controller: WindowController,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isRowHovered by interactionSource.collectIsHoveredAsState()
    val controlSize = ToolkitTheme.dimensions.windowControlMacSize
    val gap = ToolkitTheme.dimensions.windowControlMacGap

    Row(
        modifier = modifier.hoverable(interactionSource),
        horizontalArrangement = Arrangement.spacedBy(gap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Close (Red)
        ToolkitTooltipBox(
            tooltip = stringResource(Res.string.action_close),
            position = ToolkitTooltipPosition.Below,
            delay = LONG_TOOLTIP_DELAY
        ) {
            Box(
                modifier = Modifier
                    .size(controlSize)
                    .clip(CircleShape)
                    .background(MAC_CLOSE_COLOR)
                    .border(ToolkitTheme.dimensions.borderThin, MAC_BORDER_COLOR, CircleShape)
                    .clickable(onClick = controller.onClose),
                contentAlignment = Alignment.Center
            ) {
                if (isRowHovered) {
                    Canvas(modifier = Modifier.size(6.dp)) {
                        drawLine(
                            color = Color(0xFF4C0000),
                            start = Offset.Zero,
                            end = Offset(size.width, size.height),
                            strokeWidth = 1.2f,
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            color = Color(0xFF4C0000),
                            start = Offset(size.width, 0f),
                            end = Offset(0f, size.height),
                            strokeWidth = 1.2f,
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
        }

        // Minimize (Yellow)
        ToolkitTooltipBox(
            tooltip = stringResource(Res.string.action_minimize),
            position = ToolkitTooltipPosition.Below,
            delay = LONG_TOOLTIP_DELAY
        ) {
            Box(
                modifier = Modifier
                    .size(controlSize)
                    .clip(CircleShape)
                    .background(MAC_MINIMIZE_COLOR)
                    .border(ToolkitTheme.dimensions.borderThin, MAC_BORDER_COLOR, CircleShape)
                    .clickable(onClick = controller.onMinimize),
                contentAlignment = Alignment.Center
            ) {
                if (isRowHovered) {
                    Canvas(modifier = Modifier.size(6.dp)) {
                        drawLine(
                            color = Color(0xFF5A3E00),
                            start = Offset(0f, size.height / 2),
                            end = Offset(size.width, size.height / 2),
                            strokeWidth = 1.2f,
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
        }

        // Maximize (Green)
        val maxTooltip = if (controller.isMaximized) {
            Res.string.action_restore
        } else {
            Res.string.action_maximize
        }
        ToolkitTooltipBox(
            tooltip = stringResource(maxTooltip),
            position = ToolkitTooltipPosition.Below,
            delay = LONG_TOOLTIP_DELAY
        ) {
            Box(
                modifier = Modifier
                    .size(controlSize)
                    .clip(CircleShape)
                    .background(MAC_MAXIMIZE_COLOR)
                    .border(ToolkitTheme.dimensions.borderThin, MAC_BORDER_COLOR, CircleShape)
                    .clickable(onClick = controller.onMaximizeToggle),
                contentAlignment = Alignment.Center
            ) {
                if (isRowHovered) {
                    Canvas(modifier = Modifier.size(6.dp)) {
                        drawLine(
                            color = Color(0xFF0D5316),
                            start = Offset.Zero,
                            end = Offset(size.width, size.height),
                            strokeWidth = 1.2f,
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
        }
    }
}

/**
 * Windows / Linux style caption buttons.
 */
@Composable
fun WindowsWindowControls(
    controller: WindowController,
    modifier: Modifier = Modifier
) {
    val buttonWidth = ToolkitTheme.dimensions.windowControlWidth
    val buttonHeight = ToolkitTheme.dimensions.titleBarHeight

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.Top
    ) {
        // Minimize Button
        StandardWindowControlButton(
            tooltip = Res.string.action_minimize,
            width = buttonWidth,
            height = buttonHeight,
            onClick = controller.onMinimize
        ) { iconColor ->
            Icon(
                imageVector = WindowMinimizeIcon,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
            )
        }

        // Maximize / Restore Button
        val maxTooltip = if (controller.isMaximized) {
            Res.string.action_restore
        } else {
            Res.string.action_maximize
        }
        StandardWindowControlButton(
            tooltip = maxTooltip,
            width = buttonWidth,
            height = buttonHeight,
            onClick = controller.onMaximizeToggle,
            showTooltip = !supportsNativeSnapLayouts(),
            modifier = Modifier.maximizeButtonHitTarget()
        ) { iconColor ->
            Icon(
                imageVector = if (controller.isMaximized) WindowUnmaximizeIcon else WindowMaximizeIcon,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
            )
        }

        // Close Button (Special Windows Red hover)
        CloseWindowControlButton(
            tooltip = Res.string.action_close,
            width = buttonWidth,
            height = buttonHeight,
            onClick = controller.onClose
        )
    }
}

@Composable
private fun StandardWindowControlButton(
    tooltip: StringResource,
    width: Dp,
    height: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    showTooltip: Boolean = true,
    content: @Composable (iconColor: Color) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()

    val defaultBg = Color.Transparent
    val hoverBg = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val pressedBg = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)

    val bgColor by animateColorAsState(
        targetValue = when {
            isPressed -> pressedBg
            isHovered -> hoverBg
            else -> defaultBg
        },
        animationSpec = tween(durationMillis = 100)
    )

    val iconColor = MaterialTheme.colorScheme.onSurface

    val buttonContent: @Composable () -> Unit = {
        Box(
            modifier = modifier
                .width(width)
                .height(height)
                .background(bgColor)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick
                ),
            contentAlignment = Alignment.Center
        ) {
            content(iconColor)
        }
    }

    if (showTooltip) {
        ToolkitTooltipBox(
            tooltip = stringResource(tooltip),
            position = ToolkitTooltipPosition.Below,
            delay = LONG_TOOLTIP_DELAY
        ) {
            buttonContent()
        }
    } else {
        buttonContent()
    }
}

@Composable
private fun CloseWindowControlButton(
    tooltip: StringResource,
    width: Dp,
    height: Dp,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()

    val bgColor by animateColorAsState(
        targetValue = when {
            isPressed -> WINDOWS_CLOSE_PRESSED
            isHovered -> WINDOWS_CLOSE_HOVER
            else -> Color.Transparent
        },
        animationSpec = tween(durationMillis = 100)
    )

    val iconColor = if (isHovered || isPressed) {
        Color.White
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    ToolkitTooltipBox(
        tooltip = stringResource(tooltip),
        position = ToolkitTooltipPosition.Below,
        delay = LONG_TOOLTIP_DELAY
    ) {
        Box(
            modifier = Modifier
                .width(width)
                .height(height)
                .background(bgColor)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = WindowCloseIcon,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
            )
        }
    }
}
