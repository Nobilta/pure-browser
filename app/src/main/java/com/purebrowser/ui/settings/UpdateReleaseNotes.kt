package com.purebrowser.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purebrowser.ui.theme.BrowserColors
import org.commonmark.node.*
import org.commonmark.parser.Parser
import java.net.URI

/** Native text keeps the release notes in the dialog's existing scroll and font scaling. */
@Composable
internal fun UpdateReleaseNotes(notes: String, baseUrl: String, onOpenLink: (String) -> Unit) {
    val typography = MaterialTheme.typography
    val linkColor = BrowserColors.linkText
    val codeColor = BrowserColors.recessedWell
    val openLink by rememberUpdatedState(onOpenLink)
    val paragraphs = remember(notes, baseUrl, typography, linkColor, codeColor) {
        releaseNotesText(notes, baseUrl, typography, linkColor, codeColor) { openLink(it) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        paragraphs.forEachIndexed { index, paragraph ->
            Text(paragraph.text, style = typography.bodyMedium,
                modifier = Modifier.padding(top = if (index > 0 && paragraph.separated) 8.dp else 0.dp))
        }
    }
}

internal data class ReleaseNoteParagraph(val text: AnnotatedString, val separated: Boolean)

private val notesParser = Parser.builder().build()
// Inside presentation wrappers, preserve Markdown instead of treating its lines as raw HTML.
private val wrappedNotesParser = Parser.builder().enabledBlockTypes(setOf(
    BlockQuote::class.java, Heading::class.java, FencedCodeBlock::class.java,
    ThematicBreak::class.java, ListBlock::class.java, IndentedCodeBlock::class.java,
)).build()

internal fun releaseNotesText(
    notes: String, baseUrl: String, typography: Typography, linkColor: Color, codeColor: Color,
    onOpenLink: (String) -> Unit,
): List<ReleaseNoteParagraph> {
    val base = try { URI(baseUrl) } catch (_: java.net.URISyntaxException) { null }
    val paragraphs = mutableListOf<ReleaseNoteParagraph>()
    var output = AnnotatedString.Builder()
    val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace, background = codeColor)
    fun children(node: Node) = generateSequence(node.firstChild) { it.next }
    fun inline(node: Node) {
        val style = when (node) {
            is StrongEmphasis -> SpanStyle(fontWeight = FontWeight.Bold)
            is Emphasis -> SpanStyle(fontStyle = FontStyle.Italic)
            is Code -> codeStyle
            else -> null
        }
        val start = output.length
        when (node) {
            is org.commonmark.node.Text -> output.append(node.literal)
            is Code -> output.append(node.literal)
            is HtmlInline -> {
                val tag = node.literal.drop(1).takeWhile { it.isLetterOrDigit() || it == '/' || it == '-' }.trimEnd('/').lowercase()
                when (tag) {
                    "br" -> output.append('\n')
                    "/summary" -> if (output.length > 0) output.append('\n')
                    "script", "/script", "style", "/style" -> output.append(node.literal)
                    else -> Unit
                }
            }
            is SoftLineBreak -> if (output.length > 0) {
                val previousTag = (node.previous as? HtmlInline)?.literal.orEmpty()
                if (!previousTag.equals("</summary>", true) && !previousTag.startsWith("<br", true)) output.append(' ')
            }
            is HardLineBreak -> output.append('\n')
            else -> children(node).forEach(::inline)
        }
        if (style != null) output.addStyle(style, start, output.length)
        if (node is Link && node.destination.isNotBlank() && output.length > start) {
            // Release notes may use relative links; only web links are interactive.
            val target = try { base?.resolve(node.destination) ?: URI(node.destination) } catch (_: IllegalArgumentException) { null }
                catch (_: java.net.URISyntaxException) { null }
            if (target?.scheme?.lowercase() in listOf("http", "https") && !target?.host.isNullOrEmpty()) {
                val url = target.toString()
                output.addLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(
                    color = linkColor, textDecoration = TextDecoration.Underline,
                ))) { onOpenLink(url) }, start, output.length)
            }
        }
    }
    fun block(node: Node, depth: Int = 0, marker: String = "", quoted: Boolean = false) {
        when (node) {
            is BulletList, is OrderedList -> children(node).forEachIndexed { index, item ->
                val label = if (node is OrderedList) "${node.markerStartNumber + index}. " else "• "
                block(item, depth + 1, label, quoted)
            }
            is ListItem -> children(node).forEachIndexed { index, child ->
                block(child, depth, if (index == 0) marker else "", quoted)
            }
            is BlockQuote -> children(node).forEachIndexed { index, child -> block(child, depth, if (index == 0) marker else "", true) }
            is Document -> children(node).forEachIndexed { index, child ->
                block(child, depth, if (index == 0) marker else "", quoted)
            }
            else -> {
                if (node is HtmlBlock) {
                    val tag = node.literal.trimStart().drop(1).takeWhile { it.isLetter() }.lowercase()
                    if (tag !in setOf("script", "style", "pre")) {
                        block(wrappedNotesParser.parse(node.literal), depth, marker, quoted)
                        return
                    }
                }
                output = AnnotatedString.Builder()
                val heading = when ((node as? Heading)?.level) {
                    1 -> typography.titleLarge
                    2 -> typography.titleMedium
                    else -> typography.titleSmall
                }
                val paragraph = (if (node is Heading) heading else typography.bodyMedium).toParagraphStyle()
                output.append(if (quoted) "│ " else "")
                output.append(marker)
                val contentStart = output.length
                when (node) {
                    is FencedCodeBlock -> output.append(node.literal.trimEnd('\n'))
                    is IndentedCodeBlock -> output.append(node.literal.trimEnd('\n'))
                    is HtmlBlock -> output.append(node.literal.trimEnd('\n'))
                    is ThematicBreak -> output.append("────")
                    else -> children(node).forEach(::inline)
                }
                if (output.length == contentStart && node is Paragraph) return
                output.addStyle(paragraph.copy(textIndent = TextIndent(
                    firstLine = ((if (marker.isEmpty()) depth else maxOf(0, depth - 1)) * 16).sp,
                    restLine = (depth * 16).sp,
                )), 0, output.length)
                if (node is Heading) output.addStyle(heading.toSpanStyle(), 0, output.length)
                if (node is FencedCodeBlock || node is IndentedCodeBlock) output.addStyle(codeStyle, contentStart, output.length)
                if (quoted) output.addStyle(SpanStyle(fontStyle = FontStyle.Italic), 0, output.length)
                paragraphs += ReleaseNoteParagraph(output.toAnnotatedString(), depth == 0)
            }
        }
    }
    block(notesParser.parse(notes))
    return paragraphs
}
