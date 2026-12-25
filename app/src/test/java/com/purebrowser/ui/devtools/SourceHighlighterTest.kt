package com.purebrowser.ui.devtools

import android.app.Application
import com.purebrowser.text.textPreview
import com.purebrowser.text.TextFormat
import com.purebrowser.text.escapeText
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Use the same sandbox as the other url_utils JNI tests: a native library cannot be
// loaded by both Gradle's test classloader and Robolectric's sandbox in one JVM.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SourceHighlighterTest {
    @Test fun xmlIsHighlightedWithoutChangingOrExecutingTheSource() {
        val original = "\n<?xml version=\"1.0\"?><root a=\"中文\"><script>alert(1)</script>&amp;</root>"
        val html = textPreview(original, TextFormat.XML).html
        assertTrue(html.contains("class=\"t0\""))
        assertFalse(html.contains("<script>"))
        val source = html.removePrefix("<pre>\n").removeSuffix("</pre>")
            .replace(Regex("</?span[^>]*>"), "")
        assertEquals(escapeText(original), source)
        val large = "<item/>\n".repeat(150_000) + "END"
        assertTrue(textPreview(large, TextFormat.XML).html.endsWith("END</pre>"))
    }


    @Test fun nativeTokensUseUtf16OffsetsAndKeepTheOriginalText() {
        val source = "😀<p title='广告😀'>text</p><script>const x=23;/*note*/</script><style>.x{color:#fff}</style>"
        val document = SourceHighlighter.parse(source)
        assertEquals(source, document.blocks.joinToString("") { it.text })
        val painted = document.blocks.flatMap { block -> block.spans.map { block.text.substring(it.start, it.end) to it.token } }
        assertTrue(painted.contains("'广告😀'" to SourceToken.STRING))
        assertTrue(painted.contains("const" to SourceToken.KEYWORD))
        assertTrue(painted.contains("/*note*/" to SourceToken.COMMENT))
        assertTrue(painted.contains("color" to SourceToken.ATTRIBUTE))
        assertFalse(document.truncated)
    }

    @Test fun blockAndDocumentLimitsNeverSplitSurrogatePairsOrProduceEmptyBlocks() {
        for (input in listOf("x".repeat(767) + "😀tail", "x".repeat(SourceHighlighter.MAX_SOURCE_CHARS - 1) + "😀tail")) {
            val document = SourceHighlighter.parse(input)
            assertTrue(document.blocks.all { it.text.isNotEmpty() && it.text.length <= SourceHighlighter.MAX_BLOCK_CHARS })
            assertTrue(document.blocks.none { it.text.last().isHighSurrogate() || it.text.first().isLowSurrogate() })
            assertEquals(input.take(document.characters), document.blocks.joinToString("") { it.text })
        }
    }

    @Test fun commentsSpanBlocksAndPunctuationHasABoundedStyleCount() {
        val comment = "<!--" + "x".repeat(1600) + "-->"
        val document = SourceHighlighter.parse(comment)
        assertTrue(document.blocks.all { b -> b.spans.single().let { it.start == 0 && it.end == b.text.length && it.token == SourceToken.COMMENT } })
        val code = SourceHighlighter.parse("<script>" + ";".repeat(5000) + "</script>")
        assertTrue(code.blocks.all { it.spans.size <= 384 })
        val lines = SourceHighlighter.parse("a\n".repeat(100_000))
        assertTrue(lines.truncated)
        assertEquals(4096, lines.blocks.size)
        assertEquals(13, lines.blocks[1].line)
    }

    @Test fun cancellationIsObservedAndEmptyInputIsValid() {
        assertTrue(SourceHighlighter.parse("").blocks.isEmpty())
        val cancelled = java.util.concurrent.CancellationException()
        try { SourceHighlighter.parse("<p>hello</p>") { throw cancelled }; fail() }
        catch (error: java.util.concurrent.CancellationException) { assertSame(cancelled, error) }
    }

    @Test fun editorHighlightsTheTailBeyondBothOldDocumentLimits() {
        val prefix = "// padding\n".repeat(100_000)
        val source = prefix + "const tail = '完整😀';"
        val spans = SourceHighlighter.javascriptSpans(source, prefix.length, source.length)
        assertTrue(spans.all { it.start >= prefix.length && it.end <= source.length })
        assertTrue(spans.any { source.substring(it.start, it.end) == "const" && it.token == SourceToken.KEYWORD })
        assertTrue(spans.any { source.substring(it.start, it.end) == "'完整😀'" && it.token == SourceToken.STRING })
    }

    @Test fun editorViewportKeepsMultilineContextWithoutRetainingOffscreenStyles() {
        for ((open, close, token) in listOf(Triple("/*", "*/", SourceToken.COMMENT), Triple("`", "`", SourceToken.STRING))) {
            val prefix = open + "word\n".repeat(220_000)
            val source = prefix + "inside" + close + "; const outside = 1;"
            val spans = SourceHighlighter.javascriptSpans(source, prefix.length, source.length)
            assertTrue(spans.size < 20)
            assertTrue(spans.all { it.start >= prefix.length })
            assertTrue(spans.first().token == token)
            assertEquals("inside$close", source.substring(spans.first().start, spans.first().end))
            assertTrue(spans.any { source.substring(it.start, it.end) == "const" && it.token == SourceToken.KEYWORD })
        }
    }

    @Test fun editorHighlightsLargeScriptViewportsAtStartMiddleAndEnd() {
        val line = "/* comment */ const value = 'hello 😀 world'; return value.length + 123;\n"
        val script = line.repeat(3_000)
        val windowSize = 4_000
        for (start in listOf(0, script.length / 2, script.length - windowSize)) {
            val end = (start + windowSize).coerceAtMost(script.length)
            val spans = SourceHighlighter.javascriptSpans(script, start, end)
            assertTrue("Expected browser_native highlighting in viewport [$start, $end)", spans.isNotEmpty())
            assertTrue(spans.all { it.start >= start - 1 && it.end <= end && it.start < it.end })
            assertTrue(spans.any { it.token == SourceToken.KEYWORD })
            assertTrue(spans.any { it.token == SourceToken.STRING })
        }
    }

    @Test fun editorCancellationDiscardsNativeResultsBeforeApplyingStyles() {
        var checks = 0
        val cancelled = java.util.concurrent.CancellationException()
        try {
            SourceHighlighter.javascriptSpans("const x = 1;", 0, 12) { if (++checks == 2) throw cancelled }
            fail()
        } catch (error: java.util.concurrent.CancellationException) { assertSame(cancelled, error) }
    }

    private fun numbers(source: String) = tokens(source).filter { it.second == SourceToken.NUMBER }.map { it.first }
    private fun keywords(source: String) = tokens(source).filter { it.second == SourceToken.KEYWORD }.map { it.first }
    private fun attributes(source: String) = tokens(source).filter { it.second == SourceToken.ATTRIBUTE }.map { it.first }

    private fun tokens(source: String) =
        SourceHighlighter.parse(source).blocks.flatMap { block -> block.spans.map { block.text.substring(it.start, it.end) to it.token } }

    @Test fun unicodeClassificationMatchesTheLegacyKotlinLexer() {
        // No/Nl numbers never join a NUMBER token; Nd digits like \u0663 still do.
        assertEquals(listOf("1"), numbers("<script>1\u00BD</script>"))
        assertEquals(listOf("2"), numbers("<script>2\u00B2</script>"))
        assertEquals(listOf("1.5e3"), numbers("<script>1.5e3\u00B2</script>"))
        assertEquals(listOf("1"), numbers("<script>1\u2160</script>"))
        assertEquals(listOf("\u0663"), numbers("<script>\u0663</script>"))
        assertTrue(numbers("<style>width:1\u00B2px{color:#fff}</style>").contains("1"))
        assertTrue(keywords("<style>width:1\u00B2px{color:#fff}</style>").contains("px"))
        // A combining mark is not a letter: `const` keeps KEYWORD highlighting.
        assertTrue(keywords("<script>const\u05B0 x=1;</script>").contains("const"))
        // U+0085 is not whitespace (KEYWORD); U+001C..U+001F are (ATTRIBUTE); NBSP is.
        assertTrue(keywords("<style>width\u0085:1px</style>").contains("width"))
        for (unit in listOf('\u001C', '\u001D', '\u001E', '\u001F')) {
            assertTrue("U+%04X".format(unit.code), attributes("<style>width$unit:1px</style>").contains("width"))
        }
        assertTrue(attributes("<style>width\u00A0:1px</style>").contains("width"))
        assertTrue(attributes("<style>width\u2007:1px</style>").contains("width"))
        // Script-closing tag edge keeps the intended fix: </scriptx> does not end the block.
        assertEquals(2, keywords("<script>const x=1;</scriptx>const y=2;</script>").count { it == "const" })
    }
}
