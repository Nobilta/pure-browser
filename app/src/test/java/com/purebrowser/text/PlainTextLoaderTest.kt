package com.purebrowser.text

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import com.purebrowser.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34], application = Application::class)
class PlainTextLoaderTest {
    @Test fun reportsProviderTypeFailureWithoutCrashingTheViewer() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://type-failure.test/sample.txt")
        ShadowContentResolver.registerProviderInternal(uri.authority, object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String = throw SecurityException("Metadata permission revoked")
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        })
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream("text".toByteArray()))
        assertEquals(TextContent.Failed(R.string.plain_text_open_failed), PlainTextLoader.load(context, uri))
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream("text".toByteArray()))
        assertEquals("text", (PlainTextLoader.load(context, uri, "text/plain") as TextContent.Ready).body)
    }

    @Test fun mixedCaseContentSchemeLoadsThroughTheCanonicalUri() {
        val context = RuntimeEnvironment.getApplication()
        val mixed = Uri.parse("CoNtEnT://text.test/mixed.txt")
        shadowOf(context.contentResolver).registerInputStream(mixed.normalizeScheme(),
            ByteArrayInputStream("mixed scheme".toByteArray()))
        val content = PlainTextLoader.load(context, mixed, "text/plain") as TextContent.Ready
        assertEquals("mixed scheme", content.body)
        assertEquals("mixed.txt", content.title)
    }

    private fun load(bytes: ByteArray): TextContent {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://text.test/sample.txt")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(bytes))
        return PlainTextLoader.load(context, uri)
    }

    @Test fun acceptsEmptyFilesAndExactlyFiveMiB() {
        assertEquals("", (load(byteArrayOf()) as TextContent.Ready).body)
        val text = "a".repeat(PlainTextLoader.MAX_BYTES - 6) + "中文"
        assertEquals(text, (load(text.toByteArray()) as TextContent.Ready).body)
    }

    @Test fun rejectsOneExtraByteInsteadOfDecodingAPartialChineseCharacter() {
        val bytes = ("a".repeat(PlainTextLoader.MAX_BYTES - 2) + "中").toByteArray()
        assertEquals(PlainTextLoader.MAX_BYTES + 1, bytes.size)
        assertEquals(TextContent.Failed(R.string.plain_text_too_large), load(bytes))
    }

    @Test fun readsOnlyTheBoundPlusOneAndClosesAnOversizedUnknownLengthStream() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://text.test/unknown.txt")
        val input = object : ByteArrayInputStream(ByteArray(PlainTextLoader.MAX_BYTES + 500) { 65 }) {
            var closed = false
            override fun close() { closed = true }
        }
        shadowOf(context.contentResolver).registerInputStream(uri, input)
        assertEquals(TextContent.Failed(R.string.plain_text_too_large), PlainTextLoader.load(context, uri))
        assertEquals(499, input.available())
        assertTrue(input.closed)
    }

    @Test fun rejectsBinaryAndFileScheme() {
        assertEquals(TextContent.Failed(R.string.plain_text_not_text), load(byteArrayOf(65, 0)))
        assertEquals(TextContent.Failed(R.string.plain_text_open_failed),
            PlainTextLoader.load(RuntimeEnvironment.getApplication(), Uri.parse("file:///sample.txt")))
        assertEquals(TextContent.Failed(R.string.plain_text_open_failed),
            PlainTextLoader.load(RuntimeEnvironment.getApplication(), Uri.parse("FiLe:///sample.txt")))
    }

    @Test fun longNamesRetainTheirExtensionForPreviewDetection() {
        val context = RuntimeEnvironment.getApplication()
        for ((extension, format) in listOf("md" to TextFormat.MARKDOWN, "json" to TextFormat.JSON, "xml" to TextFormat.XML)) {
            val name = "a".repeat(120) + "." + extension
            val uri = Uri.parse("content://text.test/$name")
            shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream("text".toByteArray()))
            val content = PlainTextLoader.load(context, uri, "text/plain") as TextContent.Ready
            assertEquals(format, content.format)
            assertEquals(name.take(120), content.title)
        }
    }
}
