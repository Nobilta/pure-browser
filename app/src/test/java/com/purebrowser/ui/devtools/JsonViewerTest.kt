package com.purebrowser.ui.devtools

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.json.JSONTokener

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JsonViewerTest {
    @Implements(JSONTokener::class)
    class OverflowingParser {
        @Implementation fun nextValue(): Any = throw StackOverflowError("parser recursion")
    }

    @Test
    @Config(shadows = [OverflowingParser::class])
    fun parserStackOverflowFallsBackToRawText() {
        assertEquals(null, JsonDocument.parse("[1]"))
    }

    @Test fun deeplyNestedResponseDoesNotCrash() {
        val body = "[".repeat(20_000) + "0" + "]".repeat(20_000)
        // Host stack sizes differ: both a parsed tree and the raw-text fallback are valid.
        JsonDocument.parse(body)?.let { document ->
            assertEquals("[1]", document.rows(emptySet()).single().summary)
        }
        assertEquals(1, JsonDocument.parse("[1]")!!.rows(setOf("$"))[1].value.toInt())
    }

    @Test fun aTreeMustAccountForTheWholeBody() {
        assertEquals(null, JsonDocument.parse("{\"one\":1}\n{\"two\":2}"))
        assertEquals(null, JsonDocument.parse("[] garbage"))
        assertEquals(null, JsonDocument.parse(""))
        assertEquals(1, JsonDocument.parse("[] \n")!!.rows(emptySet()).size)
    }

    @Test fun trailingWhitespaceIsAcceptedButCommentsOrExtraValuesFallBackToRawText() {
        // Trailing whitespace: formatted view is available and matches StorageTab.formatJson.
        val whitespace = "{\"a\": [1, 2]} \t\r\n\u000B"
        assertTrue(formatJson(whitespace) != null)
        assertTrue(JsonDocument.parse(whitespace) != null)

        val rejected = listOf(
            "{\"a\":1} // trailing line comment",
            "{\"a\":1}//comment-without-space",
            "{\"a\":1} /* trailing block comment */",
            "{\"a\":1} /* multi\nline */",
            "{\"a\":1} # hash comment",
            "{\"a\":1} ordinary trailing text",
            "{\"a\":1}{\"b\":2}",
            "[1] [2]",
            "[1] // []",
        )
        for (body in rejected) {
            assertEquals("formatJson and JsonDocument must agree for: $body", null, formatJson(body))
            assertEquals("JsonDocument must reject non-whitespace tail: $body", null, JsonDocument.parse(body))
        }
    }

    @Test fun keysContainingSlashesGetDistinctPaths() {
        val rows = JsonDocument.parse("""{"a":{"b":1},"a/b":2}""")!!.rows(setOf("$", jsonChildPath("$", "a"), jsonChildPath("$", "a/b")))
        val keys = rows.map { it.path }
        assertEquals(keys.size, keys.distinct().size)
        assertTrue(keys.any { it.endsWith(":b") })
        assertTrue(keys.any { it.endsWith(":a/b") })
    }

    @Test fun lengthPrefixSeparatesSegmentsWithColons() {
        val rows = JsonDocument.parse("""{"a:b":1,"a":{"b":2}}""")!!.rows(setOf("$"))
        val paths = rows.map { it.path }
        assertEquals(paths.size, paths.distinct().size)
        assertTrue(jsonChildPath("$", "a/b") != jsonChildPath(jsonChildPath("$", "a"), "b"))
    }
    @Test fun expandingAndCollapsingReusesTheDocumentWithoutChangingItsValues() {
        val document = JsonDocument.parse("""{"nested":{"value":"kept"},"array":[true,null]}""")!!
        val expanded = document.initialExpanded()
        val rows = document.rows(expanded)
        assertEquals(listOf("\"kept\"", "true", "null"), rows.filterNot { it.expandable }.map { it.value })
        assertEquals(1, document.rows(emptySet()).size)
        assertEquals(rows, document.rows(expanded))
    }

    @Test fun parsingAndExpansionKeepTheExistingDisplayBudgets() {
        assertEquals(null, JsonDocument.parse("{broken"))
        assertEquals(null, JsonDocument.parse("42"))
        assertEquals(null, JsonDocument.parse(" ".repeat(512 * 1024 + 1)))
        val array = JsonDocument.parse((0..600).joinToString(prefix = "[", postfix = "]"))!!
        assertEquals(101, array.initialExpanded().size)
        val rows = array.rows(setOf("$"))
        assertEquals(501, rows.size)
        assertTrue(rows.first().truncated)
        val longString = JsonDocument.parse("[\"${"x".repeat(1100)}\"]")!!
        assertEquals("\"${"x".repeat(1024)}…\"", longString.rows(setOf("$"))[1].value)
    }

}
