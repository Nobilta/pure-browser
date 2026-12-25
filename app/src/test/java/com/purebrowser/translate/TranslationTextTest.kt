package com.purebrowser.translate

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TranslationTextTest {
    @Test fun decodingEntitiesPreservesLiteralMarkupAndWhitespace() {
        val source = "List<String>\n  a < b && c > d &amp; &#65; &lt;b&gt; &unknown;"
        assertEquals("List<String>\n  a < b && c > d & A <b> &unknown;", decodeTranslationEntities(source))
    }
    @Test fun numericEntitiesPreserveWhitespaceAndRejectNonScalarValues() {
        assertEquals("a b\n\t\r😀", decodeTranslationEntities("a&#32;b&#10;&#9;&#13;&#x1F600;"))
        assertEquals("\uFFFD\uFFFD\uFFFD", decodeTranslationEntities("&#x110000;&#55296;&#0;"))
    }
    @Test fun stringAndNestedErrorsRemainVisible() {
        val client = TranslationClient(TranslationSettings())
        assertEquals("unavailable", client.errorMessage("{\"error\":\"unavailable\"}"))
        assertEquals("nested", client.errorMessage("{\"error\":{\"message\":\"nested\"}}"))
        assertEquals("{}", client.errorMessage("{}"))
    }
}
