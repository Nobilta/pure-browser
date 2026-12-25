package com.purebrowser.devtools

import android.app.Application
import android.net.Uri
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.purebrowser.R
import com.purebrowser.core.ResourceType
import com.purebrowser.core.webRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import com.purebrowser.ui.devtools.networkDetailStatusText
import com.purebrowser.ui.devtools.shouldShowNetworkCaptureProgress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class,
    shadows = [DevToolsCaptureStopTest.Features::class, DevToolsCaptureStopTest.Compat::class])
class DevToolsCaptureStopTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class Features {
        companion object {
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) =
                feature in setOf(WebViewFeature.DOCUMENT_START_SCRIPT, WebViewFeature.WEB_MESSAGE_LISTENER)
        }
    }

    @Implements(WebViewCompat::class, isInAndroidSdk = false)
    class Compat {
        companion object {
            var addedScripts = 0
            @JvmStatic @Implementation fun addWebMessageListener(view: WebView, name: String,
                origins: Set<String>, listener: WebViewCompat.WebMessageListener) = Unit
            @JvmStatic @Implementation fun removeWebMessageListener(view: WebView, name: String) = Unit
            @JvmStatic @Implementation fun addDocumentStartJavaScript(view: WebView, script: String,
                origins: Set<String>): ScriptHandler {
                addedScripts++
                return ScriptHandler { }
            }
        }
    }

    private class PageView : WebView(RuntimeEnvironment.getApplication()) {
        override fun getUrl(): String = "https://example.test/page"
        override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
            resultCallback?.onReceiveValue("null")
        }
    }

    private fun fixture(): Pair<DevToolsSession, PageView> {
        Compat.addedScripts = 0
        val page = PageView()
        val session = DevToolsSession(page)
        assertTrue(session.enable())
        val origin = Uri.parse("https://example.test")
        session.onBridgeMessage(JSONObject()
            .put("type", "init").put("token", privateField(session, "secret"))
            .put("doc", "doc-1").put("url", page.url.toString()).toString(), origin, true)
        assertEquals(1L, session.documentId)
        return session to page
    }

    private fun DevToolsSession.send(type: String, id: String, doc: String = "doc-1", extra: JSONObject.() -> Unit = {}) {
        val json = JSONObject().put("type", type).put("token", privateField(this, "secret"))
            .put("doc", doc).put("id", id)
        extra(json)
        onBridgeMessage(json.toString(), Uri.parse("https://example.test"), true)
    }

    private fun DevToolsSession.idFor(captureId: String): Long =
        network.snapshot().first { it.captureId == captureId }.id

    private fun assertListAndDetailAgree(session: DevToolsSession, id: Long) {
        val resources = RuntimeEnvironment.getApplication().resources
        val entry = session.network.snapshot().first { it.id == id }
        val detail = requireNotNull(session.details.get(id))
        assertEquals(entry.statusText(resources), networkDetailStatusText(detail, entry, resources))
        assertEquals(!entry.settled && !entry.completed, shouldShowNetworkCaptureProgress(detail))
        assertEquals(entry.completed, detail.completed)
        assertEquals(entry.durationMs, detail.durationMs)
        assertEquals(entry.sizeBytes, detail.sizeBytes)
        assertFalse(shouldShowNetworkCaptureProgress(detail))
    }

    @Test fun overlappingNativeRequestsKeepErrorsAndDetailsOnTheSameRecords() {
        val (session, page) = fixture()
        try {
            val url = "https://example.test/image.png"
            fun start() = session.recordNativeRequest(webRequest(url), page.url, ResourceType.IMAGE)
            val first = start()
            val second = start()
            assertNotEquals(first, second)
            session.recordNativeHttpError(webRequest(url), 404, "Not found", null)
            session.recordNativeResourceError(webRequest(url), -2, "DNS failure")
            val entries = session.network.snapshot().associateBy { it.id }
            assertEquals(404, entries.getValue(second).statusCode)
            assertEquals(-2, entries.getValue(first).errorCode)
            for (id in listOf(first, second)) {
                val detail = requireNotNull(session.details.get(id))
                assertEquals(entries.getValue(id).statusCode, detail.statusCode)
                assertEquals(entries.getValue(id).errorCode, detail.errorCode)
            }
        } finally { session.close(); page.destroy() }
    }

    @Test fun lateNativeCallbackBeforeRetryDoesNotRecreateAnEvictedRequest() {
        val (session, page) = fixture()
        try {
            val url = "https://example.test/image.png"
            val old = session.recordNativeRequest(webRequest(url), page.url, ResourceType.IMAGE)
            val next = "https://example.test/next"
            session.onDocumentStarted(next)
            session.recordNativeResourceError(webRequest(url), -2, "Previous document")
            assertNull(session.details.get(old))
            assertTrue(session.network.snapshot().none { it.id == old || it.failed })

            val retried = session.recordNativeRequest(webRequest(url), next, ResourceType.IMAGE)
            session.recordNativeHttpError(webRequest(url), 503, "Unavailable", null)
            val detail = requireNotNull(session.details.get(retried))
            assertEquals(session.documentId, detail.documentId)
            assertEquals(503, detail.statusCode)
            assertNull(detail.errorCode)
            assertNull(session.details.get(old))
        } finally { session.close(); page.destroy() }
    }

    @Test fun stopBeforeResponseHeadersSettlesListAndDetailWithoutCancellingPageRequest() {
        val (session, page) = fixture()
        try {
            session.send("net-start", "a") { put("method", "GET").put("url", "https://example.test/a") }
            session.send("body-meta", "a") { put("phase", "request").put("state", "COLLECTED").put("bytes", 0).put("chars", 0) }
            val id = session.idFor("a")
            assertTrue(shouldShowNetworkCaptureProgress(session.details.get(id)!!))
            assertFalse(session.network.snapshot().first { it.id == id }.settled)

            session.disable()

            val detail = session.details.get(id)!!
            val entry = session.network.snapshot().first { it.id == id }
            assertTrue(entry.completed && entry.settled)
            assertFalse(entry.failed || entry.cancelled || detail.failed || detail.cancelled)
            assertTrue(detail.completed && detail.captureStopped)
            assertNull(detail.failure)
            assertEquals(BodyState.NOT_COLLECTED, detail.responseBody.state)
            assertEquals(BodyReason.CAPTURE_STOPPED, detail.responseBody.reason)
            assertEquals(contextString(R.string.dev_enhanced_stopped),
                contextString(detail.responseBody.reason.label))
            assertNotEquals(contextString(R.string.dev_reason_aborted),
                contextString(detail.responseBody.reason.label))
            val context = RuntimeEnvironment.getApplication()
            assertEquals(context.getString(R.string.dev_network_status_unknown), networkDetailStatusText(detail, entry, context.resources))
            assertNotEquals(context.getString(R.string.dev_network_failed), networkDetailStatusText(detail, entry, context.resources))
            assertNotEquals(context.getString(R.string.dev_network_cancelled), networkDetailStatusText(detail, entry, context.resources))
            assertListAndDetailAgree(session, id)
        } finally { session.close(); page.destroy() }
    }

    @Test fun stopDuringBodyCollectionKeepsPartialTextAndIgnoresLateMessagesUntilReenabled() {
        val (session, page) = fixture()
        try {
            session.send("net-start", "b") { put("method", "GET").put("url", "https://example.test/b") }
            session.send("net-response", "b") {
                val headers = org.json.JSONArray(listOf(listOf("X-Test", "1")))
                put("status", 200).put("statusText", "OK").put("contentLength", 100)
                    .put("headers", headers)
            }
            session.send("body-meta", "b") {
                put("phase", "response").put("state", "COLLECTING").put("bytes", 0).put("chars", 0)
            }
            session.send("body-chunk", "b") { put("phase", "response").put("text", "partial-body") }
            val id = session.idFor("b")
            assertEquals(BodyState.COLLECTING, session.details.get(id)!!.responseBody.state)

            session.disable()

            val detail = session.details.get(id)!!
            val entry = session.network.snapshot().first { it.id == id }
            assertTrue(detail.completed && detail.captureStopped)
            assertEquals(200, detail.statusCode)
            assertEquals(BodyState.TRUNCATED, detail.responseBody.state)
            assertEquals(BodyReason.CAPTURE_STOPPED, detail.responseBody.reason)
            assertEquals("partial-body", detail.responseBody.text)
            assertEquals(detail.statusCode, entry.statusCode)
            assertListAndDetailAgree(session, id)

            // Messages still queued by Chromium after disable must not overwrite the terminal state.
            session.send("body-chunk", "b") { put("phase", "response").put("text", "LATE") }
            session.send("net-end", "b") { put("outcome", "failed").put("reason", "network").put("error", "late failure") }
            val unchanged = session.details.get(id)!!
            assertEquals("partial-body", unchanged.responseBody.text)
            assertFalse(unchanged.failed)
            assertEquals(detail, unchanged)

            // Re-enabling installs fresh capture state and accepts new documents/requests cleanly.
            assertTrue(session.enable())
            assertEquals(2, Compat.addedScripts)
            val origin = Uri.parse("https://example.test")
            session.onBridgeMessage(JSONObject()
                .put("type", "init").put("token", privateField(session, "secret"))
                .put("doc", "doc-2").put("url", page.url.toString()).toString(), origin, true)
            assertEquals(2L, session.documentId)
            session.send("net-start", "b2", doc = "doc-2") { put("method", "GET").put("url", "https://example.test/b2") }
            val newId = session.idFor("b2")
            assertTrue(shouldShowNetworkCaptureProgress(session.details.get(newId)!!))
            // The new document has its own detail namespace; the stopped old record is not resurrected.
            assertNull(session.details.get(id))
        } finally { session.close(); page.destroy() }
    }

    @Test fun completedFailureReadErrorAndTimeoutDetailsAreUnchangedByStop() {
        val (session, page) = fixture()
        try {
            // Fully collected response.
            session.send("net-start", "ok") { put("method", "GET").put("url", "https://example.test/ok") }
            session.send("net-response", "ok") { put("status", 200) }
            session.send("body-meta", "ok") { put("phase", "response").put("state", "COLLECTED") }
            session.send("body-chunk", "ok") { put("phase", "response").put("text", "done") }
            session.send("body-end", "ok") { put("phase", "response").put("state", "COLLECTED").put("bytes", 4).put("chars", 4) }
            session.send("net-end", "ok") { put("outcome", "completed").put("durationMs", 42).put("sizeBytes", 4) }

            // Real page network failure.
            session.send("net-start", "netfail") { put("method", "GET").put("url", "https://example.test/netfail") }
            session.send("net-end", "netfail") { put("outcome", "failed").put("reason", "network").put("error", "net::ERR_FAILED").put("durationMs", 12) }

            // Preview copy read failure (network itself may have completed).
            session.send("net-start", "readfail") { put("method", "GET").put("url", "https://example.test/readfail") }
            session.send("body-meta", "readfail") { put("phase", "response").put("state", "FAILED").put("reason", "read_error") }
            session.send("body-end", "readfail") { put("phase", "response").put("state", "FAILED").put("reason", "read_error") }
            session.send("net-end", "readfail") { put("outcome", "completed").put("durationMs", 20) }

            // Preview read timeout while body was collecting.
            session.send("net-start", "timeout") { put("method", "GET").put("url", "https://example.test/timeout") }
            session.send("body-meta", "timeout") { put("phase", "response").put("state", "COLLECTING") }
            session.send("body-chunk", "timeout") { put("phase", "response").put("text", "some") }
            session.send("body-end", "timeout") { put("phase", "response").put("state", "TRUNCATED").put("reason", "time_limit").put("chars", 4) }
            session.send("net-end", "timeout") { put("outcome", "completed").put("durationMs", 8000) }

            val before = listOf("ok", "netfail", "readfail", "timeout").associate { id ->
                session.idFor(id).let { it to session.details.get(it) }
            }
            assertFalse(session.details.get(session.idFor("netfail"))!!.captureStopped)
            assertEquals(BodyReason.NETWORK, session.details.get(session.idFor("netfail"))!!.failureReason)
            assertEquals(BodyReason.READ_ERROR, session.details.get(session.idFor("readfail"))!!.responseBody.reason)
            assertEquals(BodyState.FAILED, session.details.get(session.idFor("readfail"))!!.responseBody.state)
            assertEquals(BodyReason.TIME_LIMIT, session.details.get(session.idFor("timeout"))!!.responseBody.reason)
            assertEquals("some", session.details.get(session.idFor("timeout"))!!.responseBody.text)

            session.disable()

            for ((id, detail) in before) {
                assertEquals("Detail for id=$id must stay unchanged", detail, session.details.get(id))
            }
            val context = RuntimeEnvironment.getApplication()
            val netEntry = session.network.snapshot().first { it.captureId == "netfail" }
            assertTrue(netEntry.failed)
            assertEquals(context.getString(R.string.dev_network_failed), netEntry.statusText(context.resources))
        } finally { session.close(); page.destroy() }
    }

    private fun contextString(res: Int): String = RuntimeEnvironment.getApplication().getString(res)

    private fun privateField(target: Any, name: String): String =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as String
}
