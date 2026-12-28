package org.wip.plugintoolkit.shared.components.plugin

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JobTerminalViewTest {

    @Test
    fun testShiftToggleStylesPrecomputedSpansWithoutReParsing() {
        val line = "See https://example.com/docs for info"
        val spans = listOf(TerminalLinkSpan(start = 4, end = 28, target = "https://example.com/docs", isUrl = true))

        val normal = buildTerminalLineAnnotatedString(
            logLine = line,
            lineSpans = spans,
            isShiftPressed = false,
            defaultColor = Color.Gray,
            linkColor = Color.Blue,
            errorColor = Color.Red,
            warnColor = Color.Yellow
        )
        assertEquals(line, normal.text)
        assertTrue(normal.spanStyles.all { it.item.textDecoration == null })
        assertTrue(normal.spanStyles.all { it.item.color == Color.Gray })

        val shifted = buildTerminalLineAnnotatedString(
            logLine = line,
            lineSpans = spans,
            isShiftPressed = true,
            defaultColor = Color.Gray,
            linkColor = Color.Blue,
            errorColor = Color.Red,
            warnColor = Color.Yellow
        )
        assertEquals(line, shifted.text)
        val linkStyle = shifted.spanStyles.firstOrNull { it.start == 4 && it.end == 28 }?.item
        assertEquals(Color.Blue, linkStyle?.color)
        assertEquals(TextDecoration.Underline, linkStyle?.textDecoration)
        assertEquals(FontWeight.SemiBold, linkStyle?.fontWeight)
    }

    @Test
    fun testErrorAndWarnBaseColors() {
        val errorLine = buildTerminalLineAnnotatedString(
            logLine = "[ERROR] Boom",
            lineSpans = emptyList(),
            isShiftPressed = false,
            defaultColor = Color.Gray,
            linkColor = Color.Blue,
            errorColor = Color.Red,
            warnColor = Color.Yellow
        )
        assertEquals(Color.Red, errorLine.spanStyles.first().item.color)

        val warnLine = buildTerminalLineAnnotatedString(
            logLine = "WARN: Heads up",
            lineSpans = emptyList(),
            isShiftPressed = false,
            defaultColor = Color.Gray,
            linkColor = Color.Blue,
            errorColor = Color.Red,
            warnColor = Color.Yellow
        )
        assertEquals(Color.Yellow, warnLine.spanStyles.first().item.color)
    }
}
