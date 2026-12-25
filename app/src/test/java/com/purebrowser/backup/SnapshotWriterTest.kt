package com.purebrowser.backup

import android.util.JsonWriter
import java.io.StringWriter
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Direct byte-for-byte check of the hand-written SnapshotWriter against android.util.JsonWriter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SnapshotWriterTest {
    private val tricky = "quote \" backslash \\ slash / tab\t line\n crlf\r\b\u000C ctrl\u0001 " +
        "separators\u2028\u2029 emoji 😀 中文"

    private fun writeWithSnapshotWriter(text: String): String {
        val out = ChunkedOutput(chunkSize = 7) // force escapes and UTF-8 sequences across chunk borders
        SnapshotWriter(out).use { writer ->
            writer.beginObject()
            writer.name("s"); writer.value(text)
            writer.name("long"); writer.value(-42L)
            writer.name("double"); writer.value(1.5)
            writer.name("bool"); writer.value(true)
            writer.name("nil"); writer.nullValue()
            writer.name("list"); writer.beginArray(); writer.value("x"); writer.endArray()
            writer.endObject()
        }
        return out.toSnapshot().toString()
    }

    private fun writeWithJsonWriter(text: String): String {
        val out = StringWriter()
        JsonWriter(out).use { writer ->
            writer.beginObject()
            writer.name("s"); writer.value(text)
            writer.name("long"); writer.value(-42L)
            writer.name("double"); writer.value(1.5)
            writer.name("bool"); writer.value(true)
            writer.name("nil"); writer.nullValue()
            writer.name("list"); writer.beginArray(); writer.value("x"); writer.endArray()
            writer.endObject()
        }
        return out.toString()
    }

    @Test fun specialCharactersAndNumbersMatchAndroidJsonWriter() {
        assertEquals(writeWithJsonWriter(tricky), writeWithSnapshotWriter(tricky))
    }

    @Test fun loneSurrogateIsUtf8ReplacementLikeJavaEncoder() {
        val out = ChunkedOutput(chunkSize = 2)
        SnapshotWriter(out).use { writer -> writer.value("a\uD83Db") }
        assertEquals("\"a?b\"", out.toSnapshot().toString())
    }
}
