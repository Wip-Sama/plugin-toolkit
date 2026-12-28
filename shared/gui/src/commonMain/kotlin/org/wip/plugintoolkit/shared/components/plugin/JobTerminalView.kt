package org.wip.plugintoolkit.shared.components.plugin

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformVerticalScrollbar
import org.wip.plugintoolkit.shared.components.DEFAULT_TOOLTIP_DELAY
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.terminal_link_click_to_open_path
import plugintoolkit.composeapp.generated.resources.terminal_link_click_to_open_url
import plugintoolkit.composeapp.generated.resources.terminal_link_shift_click_to_open_path
import plugintoolkit.composeapp.generated.resources.terminal_link_shift_click_to_open_url

private const val TERMINAL_LOG_LINE_CONTENT_TYPE = "terminal_log_line"
private const val TOOLTIP_VERTICAL_OFFSET_PX = 20f

/**
 * Styles a single terminal log line using pre-computed [lineSpans].
 * Separating styling from span extraction ensures toggling Shift never re-runs regexes
 * or filesystem probes.
 */
internal fun buildTerminalLineAnnotatedString(
    logLine: String,
    lineSpans: List<TerminalLinkSpan>,
    isShiftPressed: Boolean,
    defaultColor: Color,
    linkColor: Color,
    errorColor: Color,
    warnColor: Color
): AnnotatedString {
    val baseColor = when {
        logLine.contains("[ERROR]", ignoreCase = true) || logLine.startsWith("ERROR:") -> errorColor
        logLine.contains("[WARN]", ignoreCase = true) || logLine.startsWith("WARN:") -> warnColor
        else -> defaultColor
    }

    if (lineSpans.isEmpty()) {
        return buildAnnotatedString {
            withStyle(SpanStyle(color = baseColor)) {
                append(logLine)
            }
        }
    }

    return buildAnnotatedString {
        var currentIndex = 0
        for (span in lineSpans) {
            val safeStart = span.start.coerceIn(0, logLine.length)
            val safeEnd = span.end.coerceIn(safeStart, logLine.length)
            if (safeStart < currentIndex) continue
            if (safeStart > currentIndex) {
                withStyle(SpanStyle(color = baseColor)) {
                    append(logLine.substring(currentIndex, safeStart))
                }
            }
            val style = if (isShiftPressed) {
                SpanStyle(
                    color = linkColor,
                    textDecoration = TextDecoration.Underline,
                    fontWeight = FontWeight.SemiBold
                )
            } else {
                SpanStyle(color = baseColor)
            }
            withStyle(style) {
                append(logLine.substring(safeStart, safeEnd))
            }
            currentIndex = safeEnd
        }
        if (currentIndex < logLine.length) {
            withStyle(SpanStyle(color = baseColor)) {
                append(logLine.substring(currentIndex))
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun TerminalView(
    logs: List<String>,
    listState: LazyListState,
    onOpenUrl: (String) -> Unit,
    onOpenFolder: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val errorColor = MaterialTheme.colorScheme.error
    val warnColor = MaterialTheme.colorScheme.tertiary
    val defaultColor = MaterialTheme.colorScheme.onSurfaceVariant
    val linkColor = MaterialTheme.colorScheme.primary

    var isShiftHeld by remember { mutableStateOf(false) }

    val canScroll by remember(listState) {
        derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
    }
    val scrollbarReserve = if (canScroll) {
        ToolkitTheme.dimensions.sduiScrollbarEndPadding
    } else {
        ToolkitTheme.spacing.none
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onPointerEvent(PointerEventType.Move) { event ->
                isShiftHeld = event.keyboardModifiers.isShiftPressed
            }
            .onPointerEvent(PointerEventType.Exit) {
                isShiftHeld = false
            }
    ) {
        SelectionContainer {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(end = scrollbarReserve)
            ) {
                itemsIndexed(
                    items = logs,
                    key = { index, _ -> index },
                    contentType = { _, _ -> TERMINAL_LOG_LINE_CONTENT_TYPE }
                ) { _, logLine ->
                    TerminalLogLineRow(
                        logLine = logLine,
                        isShiftHeld = isShiftHeld,
                        defaultColor = defaultColor,
                        linkColor = linkColor,
                        errorColor = errorColor,
                        warnColor = warnColor,
                        onShiftStateChanged = { isShiftHeld = it },
                        onOpenUrl = onOpenUrl,
                        onOpenFolder = onOpenFolder
                    )
                }
            }
        }

        PlatformVerticalScrollbar(
            lazyListState = listState,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TerminalLogLineRow(
    logLine: String,
    isShiftHeld: Boolean,
    defaultColor: Color,
    linkColor: Color,
    errorColor: Color,
    warnColor: Color,
    onShiftStateChanged: (Boolean) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenFolder: (String) -> Unit
) {
    val currentOnOpenUrl by rememberUpdatedState(onOpenUrl)
    val currentOnOpenFolder by rememberUpdatedState(onOpenFolder)

    val cachedSpans = remember(logLine) { TerminalLinkHelper.getCachedLinkSpans(logLine) }
    val lineSpans by produceState(
        initialValue = cachedSpans.orEmpty(),
        key1 = logLine
    ) {
        if (cachedSpans == null) {
            value = withContext(Dispatchers.IO) {
                TerminalLinkHelper.findLinkSpansCached(logLine)
            }
        }
    }

    val annotatedLine = remember(
        logLine,
        lineSpans,
        isShiftHeld,
        defaultColor,
        linkColor,
        errorColor,
        warnColor
    ) {
        buildTerminalLineAnnotatedString(
            logLine = logLine,
            lineSpans = lineSpans,
            isShiftPressed = isShiftHeld,
            defaultColor = defaultColor,
            linkColor = linkColor,
            errorColor = errorColor,
            warnColor = warnColor
        )
    }

    var layoutResult by remember(logLine) { mutableStateOf<TextLayoutResult?>(null) }
    var hoveredSpan by remember(logLine) { mutableStateOf<TerminalLinkSpan?>(null) }
    var visibleTooltipSpan by remember(logLine) { mutableStateOf<TerminalLinkSpan?>(null) }
    var pointerPosition by remember(logLine) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(hoveredSpan) {
        visibleTooltipSpan = null
        val span = hoveredSpan
        if (span != null) {
            delay(DEFAULT_TOOLTIP_DELAY)
            visibleTooltipSpan = span
        }
    }

    Box(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = annotatedLine,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = ToolkitTheme.codeFontFamily,
            onTextLayout = { layoutResult = it },
            modifier = Modifier
                .fillMaxWidth()
                .pointerHoverIcon(if (hoveredSpan != null) PointerIcon.Hand else PointerIcon.Default)
                .onPointerEvent(PointerEventType.Move) { event ->
                    onShiftStateChanged(event.keyboardModifiers.isShiftPressed)
                    if (event.buttons.isPrimaryPressed) {
                        hoveredSpan = null
                        return@onPointerEvent
                    }
                    val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                    pointerPosition = pos
                    val layout = layoutResult
                    if (layout != null && lineSpans.isNotEmpty()) {
                        val offset = layout.getOffsetForPosition(pos)
                        hoveredSpan = lineSpans.firstOrNull { offset in it.start until it.end }
                    } else {
                        hoveredSpan = null
                    }
                }
                .onPointerEvent(PointerEventType.Exit) {
                    hoveredSpan = null
                }
                .pointerInput(lineSpans) {
                    if (lineSpans.isEmpty()) return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.type == PointerEventType.Press && event.keyboardModifiers.isShiftPressed) {
                                val change = event.changes.firstOrNull() ?: continue
                                val pos = change.position
                                val layout = layoutResult ?: continue
                                val charOffset = layout.getOffsetForPosition(pos)
                                val clickedSpan = lineSpans.firstOrNull { charOffset in it.start until it.end }
                                if (clickedSpan != null) {
                                    change.consume()
                                    if (clickedSpan.isUrl) {
                                        currentOnOpenUrl(clickedSpan.target)
                                    } else {
                                        currentOnOpenFolder(clickedSpan.target)
                                    }
                                }
                            }
                        }
                    }
                }
        )

        visibleTooltipSpan?.let { span ->
            val tooltipText = if (isShiftHeld) {
                if (span.isUrl) stringResource(Res.string.terminal_link_click_to_open_url, span.target)
                else stringResource(Res.string.terminal_link_click_to_open_path, span.target)
            } else {
                if (span.isUrl) stringResource(Res.string.terminal_link_shift_click_to_open_url, span.target)
                else stringResource(Res.string.terminal_link_shift_click_to_open_path, span.target)
            }

            DisableSelection {
                Popup(
                    offset = IntOffset(
                        pointerPosition.x.toInt(),
                        (pointerPosition.y + TOOLTIP_VERTICAL_OFFSET_PX).toInt()
                    ),
                    properties = PopupProperties(focusable = false)
                ) {
                    Surface(
                        shape = ToolkitTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shadowElevation = ToolkitTheme.spacing.small
                    ) {
                        Text(
                            text = tooltipText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(
                                horizontal = ToolkitTheme.spacing.small,
                                vertical = ToolkitTheme.spacing.extraSmall
                            )
                        )
                    }
                }
            }
        }
    }
}
