package org.wip.plugintoolkit.core.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.font.FontFamily
import org.junit.Rule
import org.wip.plugintoolkit.core.theme.AppTheme
import org.wip.plugintoolkit.features.settings.model.AppearanceSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MarkdownTextSecurityTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun sanitizeMarkdownUriAllowsOnlyHttpAndHttpsWithNonEmptyHost() {
        assertEquals(
            "https://github.com/Wip-Sama/plugin-toolkit/releases",
            sanitizeMarkdownUri("https://github.com/Wip-Sama/plugin-toolkit/releases")
        )
        assertEquals(
            "http://example.com:8080/changelog?v=1#top",
            sanitizeMarkdownUri("  http://example.com:8080/changelog?v=1#top  ")
        )
        assertEquals(
            "HTTPS://EXAMPLE.COM/docs",
            sanitizeMarkdownUri("HTTPS://EXAMPLE.COM/docs")
        )
        assertEquals(
            "https://[::1]:8443/docs",
            sanitizeMarkdownUri("https://[::1]:8443/docs")
        )
    }

    @Test
    fun sanitizeMarkdownUriRejectsFileUncOpaqueAndArbitraryProtocolHandlers() {
        val disallowedUris = listOf(
            "",
            "   ",
            "file:///C:/Windows/System32/calc.exe",
            "file:///etc/passwd",
            "file://attacker/share/payload.exe",
            "\\\\attacker\\share\\payload.exe",
            "//attacker/share/payload.exe",
            "javascript:alert(1)",
            "ms-msdt:/id%20PCWDiagnostic",
            "search-ms:query=passwords",
            "mailto:security@example.com",
            "cmd:calc.exe",
            "ftp://example.com/archive.zip",
            "https://",
            "http:///etc/passwd",
            "http:example.com",
            "https://user:pass@example.com/phish",
            "https://example.com\\evil",
            "https://example.com/path\nHeader: injected",
            "https://example.com/path\u0085control",
            "https://example.com:0/invalid-port",
            "https://example.com:99999/out-of-range-port",
            "https://example.com/with space"
        )
        for (uri in disallowedUris) {
            assertNull(sanitizeMarkdownUri(uri), "Expected unsafe URI to be rejected: '$uri'")
        }
    }

    @Test
    fun parseMarkdownEnforcesRecursionDepthLimitAndSurvivesDeepNesting() {
        val nested = "**_~~[link](https://example.com)~~_**"
        val normal = parseMarkdown(nested, Color.Gray, 0.2f, Color.Blue, FontFamily.Monospace)
        assertEquals("link", normal.text)
        assertEquals(
            listOf("https://example.com"),
            normal.getStringAnnotations("URL", 0, normal.length).map { it.item }
        )
        assertTrue(normal.spanStyles.isNotEmpty(), "Expected span styles below max depth")

        // At max depth, recursion stops and returns literal unparsed text
        val atLimit = parseMarkdown(
            text = "**_bold italic_** [link](https://example.com)",
            gray = Color.Gray,
            buttonBg = 0.2f,
            info = Color.Blue,
            codeFont = FontFamily.Monospace,
            depth = MAX_MARKDOWN_RECURSION_DEPTH
        )
        assertEquals("**_bold italic_** [link](https://example.com)", atLimit.text)
        assertTrue(atLimit.spanStyles.isEmpty(), "No recursive styles should apply at max depth")
        assertTrue(atLimit.getStringAnnotations("URL", 0, atLimit.length).isEmpty())

        // At maxDepth - 1, outer bold parses but inner italic stays literal
        val oneBelowLimit = parseMarkdown(
            text = "**_inner_**",
            gray = Color.Gray,
            buttonBg = 0.2f,
            info = Color.Blue,
            codeFont = FontFamily.Monospace,
            depth = MAX_MARKDOWN_RECURSION_DEPTH - 1
        )
        assertEquals("_inner_", oneBelowLimit.text)
        assertEquals(1, oneBelowLimit.spanStyles.size)

        // Pathological deeply nested / repeated delimiters must not trigger StackOverflowError
        val deepLinks = "[".repeat(4000) + "leaf" + "](https://example.com)".repeat(4000)
        val parsedDeepLinks = parseMarkdown(deepLinks, Color.Gray, 0.2f, Color.Blue, FontFamily.Monospace)
        assertNotNull(parsedDeepLinks)
        assertTrue(parsedDeepLinks.text.contains("leaf"))

        val deepFormatting = "**_~~".repeat(2000) + "leaf" + "~~_**".repeat(2000)
        val parsedDeepFormatting = parseMarkdown(deepFormatting, Color.Gray, 0.2f, Color.Blue, FontFamily.Monospace)
        assertNotNull(parsedDeepFormatting)
        assertTrue(parsedDeepFormatting.text.contains("leaf"))
    }

    @Test
    fun parseMarkdownStripsUnsafeLinkAnnotationsWhileKeepingLabelText() {
        val text = "Run [Calc](file:///C:/Windows/System32/calc.exe) or [Share](\\\\evil\\share\\a.exe)"
        val parsed = parseMarkdown(text, Color.Gray, 0.2f, Color.Blue, FontFamily.Monospace)
        assertEquals("Run Calc or Share", parsed.text)
        assertTrue(
            parsed.getStringAnnotations("URL", 0, parsed.length).isEmpty(),
            "Unsafe links must not produce URL annotations"
        )
    }

    @Test
    fun markdownTextClickOpensSafeHttpsLinkAndBlocksUnsafeSchemes() {
        val openedUris = mutableListOf<String>()
        val recordingHandler = object : UriHandler {
            override fun openUri(uri: String) {
                openedUris += uri
            }
        }

        composeTestRule.setContent {
            AppTheme(appearance = AppearanceSettings()) {
                CompositionLocalProvider(LocalUriHandler provides recordingHandler) {
                    Column {
                        MarkdownText(text = "[Safe Release](https://example.com/release)")
                        MarkdownText(text = "[Unsafe File](file:///C:/Windows/System32/calc.exe)")
                        MarkdownText(text = "[Unsafe Handler](ms-msdt:/id)")
                        MarkdownText(text = "[Unsafe UNC](\\\\attacker\\share\\evil.exe)")
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("Safe Release").performClick()
        composeTestRule.onNodeWithText("Unsafe File").performClick()
        composeTestRule.onNodeWithText("Unsafe Handler").performClick()
        composeTestRule.onNodeWithText("Unsafe UNC").performClick()
        composeTestRule.waitForIdle()

        assertEquals(
            listOf("https://example.com/release"),
            openedUris,
            "Only safe https/http links may be passed to UriHandler.openUri"
        )
    }
}
