package com.purebrowser.reader

import android.app.Application
import com.purebrowser.MainActivity
import com.purebrowser.media.BrowserMediaSession
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReaderSpeechLifecycleTest {
    @Test fun closingReaderKeepsArticleWhileEndingSourceDropsIt() {
        val context = RuntimeEnvironment.getApplication()
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val speech = ReaderSpeechController(context, BrowserMediaSession(context))
        MainActivity::class.java.getDeclaredField("readerSpeech").apply { isAccessible = true }.set(activity, speech)
        for (incognito in listOf(false, true)) {
            speech.prepare("tab", ReaderArticle("Article", "en", listOf("First paragraph", "Second paragraph")), incognito)
            speech.skip(1)
            MainActivity::class.java.getDeclaredMethod("closeReader").apply { isAccessible = true }.invoke(activity)
            assertEquals("tab", speech.state.value.documentId)
            assertEquals(1, speech.state.value.paragraph)
            MainActivity::class.java.getDeclaredMethod("endArticle").apply { isAccessible = true }.invoke(activity)
            assertNull(speech.state.value.documentId)
            assertEquals("", speech.state.value.preview)
        }
    }
}
