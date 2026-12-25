package com.purebrowser.devtools

import android.app.Application
import com.purebrowser.core.webRequest
import android.webkit.WebView
import com.purebrowser.core.ResourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImageRefererTest {
    @Test fun navigationWhileReadingHeadersCannotReinsertAnEvictedRequest() {
        val view = WebView(RuntimeEnvironment.getApplication())
        val session = DevToolsSession(view)
        val image = "https://cdn.example/image"
        val page = "https://page.example/"
        val request = object : android.webkit.WebResourceRequest by webRequest(image) {
            override fun getRequestHeaders(): Map<String, String> {
                session.onDocumentStarted("https://next.example/")
                return mapOf("Referer" to page)
            }
        }
        try {
            session.onDocumentStarted(page)
            session.recordNativeRequest(request, page, ResourceType.IMAGE)
            assertNull(session.observedImageReferer(image))
        } finally {
            session.close()
            view.destroy()
        }
    }

    @Test fun sharingUsesTheLatestImageRequestInTheCurrentDocument() {
        val view = WebView(RuntimeEnvironment.getApplication())
        val session = DevToolsSession(view)
        val image = "https://cdn.example/picture"
        val page = "https://page.example/"
        try {
            session.onDocumentStarted(page)
            assertNull(session.observedImageReferer(image))
            fun record(headers: Map<String, String>) {
                session.recordNativeRequest(webRequest(image, headers = headers), page, ResourceType.IMAGE)
            }
            record(mapOf("referer" to page))
            assertEquals(page, session.observedImageReferer("$image#part"))
            record(mapOf("referer" to page + "x".repeat(DevToolsBudgets.HEADER_VALUE_CHARS)))
            assertNull(session.observedImageReferer(image))
            record(emptyMap())
            assertEquals("", session.observedImageReferer(image))
            session.onDocumentStarted("https://next.example/")
            assertNull(session.observedImageReferer(image))
        } finally {
            session.close()
            view.destroy()
        }
    }
}
