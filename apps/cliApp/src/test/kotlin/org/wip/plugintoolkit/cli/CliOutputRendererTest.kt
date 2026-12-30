package org.wip.plugintoolkit.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import org.wip.plugintoolkit.cli.core.CliGlobalConfig
import org.wip.plugintoolkit.cli.core.CliOutputRenderer
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CliOutputRendererTest {

    @Test
    fun testNonUtf8TableUsesAsciiAndPreservesColumns() {
        val out = mutableListOf<String>()
        val renderer = CliOutputRenderer(
            config = CliGlobalConfig(stdoutWriter = { out.add(it) }),
            terminal = Terminal(ansiLevel = AnsiLevel.NONE, width = 180),
            utf8Output = false
        )

        renderer.emitTable(
            headers = listOf("Package", "Name", "Version", "Enabled", "Loaded", "Status", "Update"),
            rows = listOf(
                listOf("com.wip.manhwa_translator", "WOM Translator", "1.8.3", "true", "true", "VALIDATED", "—")
            )
        )

        val rendered = out.joinToString("\n")
        assertTrue(rendered.contains("Version"))
        assertTrue(rendered.contains("Enabled"))
        assertTrue(rendered.contains("Loaded"))
        assertTrue(rendered.contains("VALIDATED"))
        assertTrue(rendered.contains("com.wip.manhwa_translator"))
        assertFalse(rendered.contains("\u2014"), "Em-dash should be sanitized to ASCII hyphen on non-UTF-8 output")
        assertFalse(rendered.any { it.code > 127 }, "Non-UTF-8 table output must remain pure ASCII")
    }

    @Test
    fun testUtf8TableKeepsCleanUnicodeBorders() {
        val out = mutableListOf<String>()
        val renderer = CliOutputRenderer(
            config = CliGlobalConfig(stdoutWriter = { out.add(it) }),
            terminal = Terminal(ansiLevel = AnsiLevel.NONE, width = 180),
            utf8Output = true
        )

        renderer.emitTable(
            headers = listOf("Package", "Status"),
            rows = listOf(listOf("org.wip.minimal", "—"))
        )

        val rendered = out.joinToString("\n")
        assertTrue(rendered.contains("org.wip.minimal"))
        assertTrue(rendered.contains("\u2014"))
        assertFalse(rendered.contains("╞"), "Should not use mixed double-section separator characters")
    }
}
