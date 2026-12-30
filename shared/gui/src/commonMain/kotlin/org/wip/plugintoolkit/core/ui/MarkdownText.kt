package org.wip.plugintoolkit.core.ui

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import co.touchlab.kermit.Logger
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import java.net.URI

internal const val MAX_MARKDOWN_RECURSION_DEPTH: Int = 16
private const val URL_ANNOTATION_TAG: String = "URL"
private val ALLOWED_MARKDOWN_URI_SCHEMES: Set<String> = setOf("http", "https")

/**
 * Validates a Markdown link URI via [URI], allowing only absolute `http` or `https` URLs
 * with a non-empty host and no userinfo, backslashes, whitespace, or control characters.
 * Rejects `file://`, UNC paths, and arbitrary OS protocol handlers.
 */
internal fun sanitizeMarkdownUri(rawUri: String): String? {
    val trimmed = rawUri.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.any { ch -> ch.isWhitespace() || ch == '\\' || ch.isISOControl() }) {
        return null
    }
    val parsed = try {
        URI(trimmed)
    } catch (_: Exception) {
        return null
    }
    if (!parsed.isAbsolute || parsed.isOpaque) return null
    val scheme = parsed.scheme?.lowercase() ?: return null
    if (scheme !in ALLOWED_MARKDOWN_URI_SCHEMES) return null
    if (parsed.rawUserInfo != null) return null
    if (parsed.port != -1 && parsed.port !in 1..65535) return null
    val host = parsed.host?.trim()
    if (host.isNullOrEmpty()) return null
    return trimmed
}

/**
 * A simple Markdown text component that supports:
 * **bold**, _italic_, ~strikethrough~, `monospace`, [link](url)
 * and escaping with \
 *
 * Links are restricted to safe `http`/`https` URIs with a non-empty host, and recursive
 * formatting is bounded by [MAX_MARKDOWN_RECURSION_DEPTH].
 */
@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified
) {
    val uriHandler = LocalUriHandler.current
    val gray = MaterialTheme.colorScheme.outline
    val buttonBg = ToolkitTheme.opacity.buttonBackground
    val info = ToolkitTheme.colors.info
    val codeFont = ToolkitTheme.codeFontFamily
    val annotatedString = remember(text, gray, buttonBg, info, codeFont, uriHandler) {
        parseMarkdown(
            text = text,
            gray = gray,
            buttonBg = buttonBg,
            info = info,
            codeFont = codeFont,
            onLinkClick = { raw ->
                val safeUri = sanitizeMarkdownUri(raw)
                if (safeUri != null) {
                    runCatching { uriHandler.openUri(safeUri) }
                        .onFailure { err -> Logger.w(err) { "MarkdownText: Failed to open URI '$safeUri'" } }
                } else {
                    Logger.w { "MarkdownText: Blocked unsafe URI on click" }
                }
            }
        )
    }

    Text(
        text = annotatedString,
        modifier = modifier,
        style = style.copy(color = if (color == Color.Unspecified) style.color else color)
    )
}

internal fun parseMarkdown(
    text: String,
    gray: Color,
    buttonBg: Float,
    info: Color,
    codeFont: FontFamily,
    depth: Int = 0,
    onLinkClick: ((String) -> Unit)? = null
): AnnotatedString {
    if (depth >= MAX_MARKDOWN_RECURSION_DEPTH) {
        return AnnotatedString(text)
    }
    return buildAnnotatedString {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' && i + 1 < text.length -> {
                    append(text[i + 1])
                    i += 2
                }

                text.startsWith("**", i) -> {
                    val end = findClosing(text, i + 2, "**")
                    if (end != -1) {
                        val start = length
                        append(parseMarkdown(text.substring(i + 2, end), gray, buttonBg, info, codeFont, depth + 1, onLinkClick))
                        addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, length)
                        i = end + 2
                    } else {
                        append("**")
                        i += 2
                    }
                }

                c == '_' -> {
                    val end = findClosing(text, i + 1, "_")
                    if (end != -1) {
                        val start = length
                        append(parseMarkdown(text.substring(i + 1, end), gray, buttonBg, info, codeFont, depth + 1, onLinkClick))
                        addStyle(SpanStyle(fontStyle = FontStyle.Italic), start, length)
                        i = end + 1
                    } else {
                        append("_")
                        i += 1
                    }
                }

                text.startsWith("~~", i) -> {
                    val end = findClosing(text, i + 2, "~~")
                    if (end != -1) {
                        val start = length
                        append(parseMarkdown(text.substring(i + 2, end), gray, buttonBg, info, codeFont, depth + 1, onLinkClick))
                        addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), start, length)
                        i = end + 2
                    } else {
                        append("~~")
                        i += 2
                    }
                }

                c == '`' -> {
                    val end = findClosing(text, i + 1, "`")
                    if (end != -1) {
                        val start = length
                        append(text.substring(i + 1, end))
                        addStyle(
                            SpanStyle(
                                fontFamily = codeFont,
                                background = gray.copy(alpha = buttonBg)
                            ), start, length
                        )
                        i = end + 1
                    } else {
                        append("`")
                        i += 1
                    }
                }

                c == '[' -> {
                    val linkEnd = findClosing(text, i + 1, "]")
                    if (linkEnd != -1 && linkEnd + 1 < text.length && text[linkEnd + 1] == '(') {
                        val urlEnd = findClosing(text, linkEnd + 2, ")")
                        if (urlEnd != -1) {
                            val linkText = text.substring(i + 1, linkEnd)
                            val rawUrl = text.substring(linkEnd + 2, urlEnd)
                            val safeUrl = sanitizeMarkdownUri(rawUrl)
                            val start = length
                            val linkContent = parseMarkdown(linkText, gray, buttonBg, info, codeFont, depth + 1, onLinkClick)
                            if (safeUrl != null) {
                                withLink(
                                    LinkAnnotation.Clickable(
                                        tag = safeUrl,
                                        styles = TextLinkStyles(
                                            style = SpanStyle(
                                                color = info,
                                                textDecoration = TextDecoration.Underline
                                            )
                                        ),
                                        linkInteractionListener = { onLinkClick?.invoke(safeUrl) }
                                    )
                                ) {
                                    append(linkContent)
                                }
                                addStringAnnotation(URL_ANNOTATION_TAG, safeUrl, start, length)
                            } else {
                                append(linkContent)
                                Logger.w { "MarkdownText: Stripped link annotation for disallowed URI scheme" }
                            }
                            i = urlEnd + 1
                        } else {
                            append("[")
                            i += 1
                        }
                    } else {
                        append("[")
                        i += 1
                    }
                }

                else -> {
                    append(c)
                    i++
                }
            }
        }
    }
}

private fun findClosing(text: String, start: Int, delimiter: String): Int {
    var i = start
    while (i < text.length) {
        if (text.startsWith("\\", i)) {
            i += 2
            continue
        }
        if (text.startsWith(delimiter, i)) {
            return i
        }
        i++
    }
    return -1
}
