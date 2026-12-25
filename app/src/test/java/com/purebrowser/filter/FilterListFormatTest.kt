package com.purebrowser.filter

import android.app.Application
import org.robolectric.annotation.Config
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FilterListFormatTest {
    @Test fun mixedLineEndingsCountOnceAndBareCarriageReturnsCannotBypassTheLimit() {
        assertEquals(3, FilterListFormat.validate("||a.example^\r||b.example^\r\n||c.example^"))
        val prefix = "\r".repeat(FilterListFormat.MAX_LINES - 2)
        assertEquals(1, FilterListFormat.validate(prefix + "\r\n||ads.example^"))
        assertThrows(IOException::class.java) { FilterListFormat.validate(prefix + "\r\r||ads.example^") }
    }

    @Test fun `HTML in a comment is accepted but an HTML response after a header is refused`() {
        assertEquals(1, FilterListFormat.validate("[Adblock Plus 2.0]\n  ! Hide the banner in <body>\n||ads.example^"))
        assertThrows(IOException::class.java) {
            FilterListFormat.validate("[Adblock Plus 2.0]\n! metadata\n<html>service.example</html>")
        }
        assertThrows(IOException::class.java) {
            FilterListFormat.validate("[Adblock Plus 2.0]\n<!doctype\nhtml>\n||ads.example^")
        }
    }

    @Test
    fun `plain HTTP error pages are not filter rules`() {
        for (body in listOf("Service Unavailable", "Access denied", "Not Found", "Forbidden", "ads")) {
            assertThrows(body, IOException::class.java) { FilterListFormat.validate(body) }
        }
        assertThrows(IOException::class.java) {
            FilterListFormat.validate("||ads^" + "a".repeat(16 * 1024))
        }
        assertThrows(IOException::class.java) {
            FilterListFormat.validate("example.com#?#div:-abp-has(.ad)")
        }
    }
    @Test
    fun `validation accepts scoped keyword and wildcard rules`() {
        assertTrue("Use the same native sandbox as the engine integration tests", NativeFilter.isAvailable)
        for (rule in listOf("ads\$script,domain=example.com", "*\$image,domain=example.com", "@@*\$document,domain=example.com")) {
            assertEquals(rule, 1, FilterListFormat.validate(rule))
        }
    }

    @Test
    fun `native validation counts 16,384-byte lines and skips 16,385-byte lines`() {
        assertTrue("host JNI library must be loaded", NativeFilter.isAvailable)
        val prefix = "||example.com/"
        val cnTail = 15_013 - prefix.toByteArray().size
        val cn15013 = prefix + "中".repeat(cnTail / 3) + "a".repeat(cnTail % 3)
        assertEquals(15_013, cn15013.toByteArray().size)
        val at = prefix + "中".repeat((16_384 - prefix.toByteArray().size) / 3) +
            "a".repeat((16_384 - prefix.toByteArray().size) % 3)
        val over = at + "a"
        assertEquals(16_384, at.toByteArray(Charsets.UTF_8).size)
        assertEquals(16_385, over.toByteArray(Charsets.UTF_8).size)
        assertEquals(1, FilterListFormat.validate(cn15013))
        assertEquals(1, FilterListFormat.validate(at))
        assertThrows(IOException::class.java) { FilterListFormat.validate(over) }
        // A list with one valid rule and one oversized line still validates (native skips the line).
        assertEquals(1, FilterListFormat.validate(at + "\n" + over))
    }
}
