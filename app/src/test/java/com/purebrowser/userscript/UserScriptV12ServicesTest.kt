package com.purebrowser.userscript

import android.app.Application
import android.net.Uri
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UserScriptV12ServicesTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class Features {
        companion object {
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) =
                feature in setOf(
                    WebViewFeature.DOCUMENT_START_SCRIPT,
                    WebViewFeature.WEB_MESSAGE_LISTENER,
                    WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD,
                )
        }
    }

    @Implements(WebViewCompat::class, isInAndroidSdk = false)
    class Compat {
        companion object {
            var listener: WebViewCompat.WebMessageListener? = null
            var lastProgram: String = ""

            @JvmStatic @Implementation fun addWebMessageListener(
                view: WebView,
                name: String,
                origins: Set<String>,
                listener: WebViewCompat.WebMessageListener,
            ) {
                Compat.listener = listener
            }

            @JvmStatic @Implementation fun removeWebMessageListener(view: WebView, name: String) {
                Compat.listener = null
            }

            @JvmStatic @Implementation fun addDocumentStartJavaScript(
                view: WebView,
                script: String,
                origins: Set<String>,
            ): ScriptHandler {
                lastProgram = script
                return ScriptHandler {}
            }
        }
    }

    private class RecordingProxy : JavaScriptReplyProxy() {
        val replies = mutableListOf<JSONObject>()
        override fun postMessage(message: String) {
            replies += JSONObject(message)
        }
        override fun postMessage(message: ByteArray) {}
        override fun executeJavaScript(
            javaScript: String,
            receiver: androidx.webkit.WebViewOutcomeReceiver<String, androidx.webkit.JavaScriptExecutionException>?,
        ) {
            val start = javaScript.indexOf("?.(")
            val end = javaScript.lastIndexOf(");")
            if (start >= 0 && end > start) {
                val quoted = javaScript.substring(start + 3, end)
                val unquoted = JSONObject("{\"v\":$quoted}").getString("v")
                replies += JSONObject(unquoted)
            }
        }
    }

    @Test
    @Config(shadows = [Features::class, Compat::class])
    fun hostBackedV12ApisEnforceGrantsOwnershipAndRateLimits() {
        val context = RuntimeEnvironment.getApplication() as Application
        val scriptDir = File(context.filesDir, "userscripts")
        scriptDir.deleteRecursively()
        val store = UserScriptStore(context)
        runBlocking { store.initialize() }

        val opened = mutableListOf<Triple<String, Boolean, Boolean>>()
        val closedIds = mutableListOf<String>()
        var closedSelf = 0
        var focusedSelf = 0
        val downloads = mutableListOf<Triple<String, String?, String>>()
        var lastNotifyClick: (() -> Unit)? = null
        var lastNotifyDone: ((Boolean) -> Unit)? = null

        val fakeHost = object : UserScriptHost {
            override fun openTab(opener: WebView, url: String, active: Boolean, insert: Boolean): String {
                opened += Triple(url, active, insert)
                return "tab-${opened.size}"
            }
            override fun closeTabById(tabId: String): Boolean {
                closedIds += tabId
                return true
            }
            override fun closeTabForView(view: WebView): Boolean {
                closedSelf++
                return true
            }
            override fun focusTabForView(view: WebView): Boolean {
                focusedSelf++
                return true
            }
            override fun requestDownload(
                view: WebView,
                url: String,
                filename: String?,
                referer: String?,
                sourcePageUrl: String,
                expectedPrivate: Boolean,
            ): Boolean {
                downloads += Triple(url, filename, sourcePageUrl)
                return true
            }
            override fun showNotification(
                view: WebView,
                scriptName: String,
                title: String,
                text: String,
                hasOnClick: Boolean,
                onClick: () -> Unit,
                onDone: (Boolean) -> Unit,
            ): Boolean {
                lastNotifyClick = onClick
                lastNotifyDone = onDone
                return true
            }
        }

        val source = """
            // ==UserScript==
            // @name V12HostTest
            // @namespace test.v12
            // @match https://example.com/*
            // @grant GM_openInTab
            // @grant GM_download
            // @grant GM_notification
            // @grant window.close
            // @grant window.focus
            // @connect cdn.example.com
            // ==/UserScript==
            console.log('ready');
        """.trimIndent()
        val script = runBlocking { store.install(source, null) }
        val view = WebView(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val runtime = UserScriptRuntime(view, store, scope, { false }, fakeHost)
        try {
            runtime.install()
            val tokenMatch = Regex("\"token\":\"([^\"]+)\"").find(Compat.lastProgram)
            val token = checkNotNull(tokenMatch).groupValues[1]
            val proxy = RecordingProxy()
            val docId = "0123456789abcdef0123456789abcdef"
            var reqId = 0
            fun send(op: String, key: String = "", value: Any? = JSONObject.NULL, mainFrame: Boolean = true): Int {
                val id = ++reqId
                val msg = JSONObject()
                    .put("id", script.metadata.id)
                    .put("token", token)
                    .put("document", docId)
                    .put("requestId", id)
                    .put("operation", op)
                    .put("key", key)
                    .put("value", value)
                    .put("url", "https://example.com/page")
                Compat.listener!!.onPostMessage(view, WebMessageCompat(msg.toString()), Uri.parse("https://example.com"), mainFrame, proxy)
                shadowOf(Looper.getMainLooper()).idle()
                return id
            }

            // 1. Handshake
            val helloId = send("hello")
            assertTrue(proxy.replies.any { it.optInt("requestId") == helloId && it.optBoolean("ok") })

            // 2. GM_openInTab + closeOpenedTab ownership enforcement
            val openId = send("openTab", value = JSONObject().put("url", "https://example.com/child").put("active", false).put("insert", true))
            val openReply = proxy.replies.first { it.optInt("requestId") == openId }
            assertTrue(openReply.optBoolean("ok"))
            assertEquals("tab-1", openReply.optString("tabId"))
            assertEquals(listOf(Triple("https://example.com/child", false, true)), opened)

            val foreignClose = send("closeOpenedTab", key = "foreign-tab-99")
            assertFalse(proxy.replies.first { it.optInt("requestId") == foreignClose }.optBoolean("ok"))
            assertTrue(closedIds.isEmpty())

            send("openTab", value = JSONObject().put("url", "https://example.com/second"))
            send("leave", value = JSONObject().put("persisted", true))
            runtime.onDocumentChanged("https://other.example/")
            runtime.onTabClosed("tab-2")
            send("hello", key = "resume")
            val restored = proxy.replies.single { it.optString("type") == "snapshot" }.getJSONArray("openedTabs")
            assertEquals(1, restored.length())
            assertEquals("tab-1", restored.getString(0))
            val ownClose = send("closeOpenedTab", key = "tab-1")
            assertTrue(proxy.replies.first { it.optInt("requestId") == ownClose }.optBoolean("ok"))
            assertEquals(listOf("tab-1"), closedIds)

            send("openTab", value = JSONObject().put("url", "https://example.com/third"))
            runtime.onTabClosed("tab-3")
            assertEquals("tab-3", proxy.replies.last().getString("tabId"))
            assertEquals("tabClosed", proxy.replies.last().getString("type"))
            send("openTab", value = JSONObject().put("url", "https://example.com/fourth"))
            send("leave", value = JSONObject().put("persisted", false))
            send("hello", key = "resume")
            val staleClose = send("closeOpenedTab", key = "tab-4")
            assertFalse(proxy.replies.first { it.optInt("requestId") == staleClose }.optBoolean("ok"))

            // 3. window.close / window.focus (main frame allowed; child iframe refused)
            val closeId = send("windowClose")
            assertTrue(proxy.replies.first { it.optInt("requestId") == closeId }.optBoolean("ok"))
            val focusId = send("windowFocus")
            assertTrue(proxy.replies.first { it.optInt("requestId") == focusId }.optBoolean("ok"))
            assertEquals(1, closedSelf)
            assertEquals(1, focusedSelf)

            val subframeProxy = RecordingProxy()
            val subHello = JSONObject()
                .put("id", script.metadata.id).put("token", token).put("document", "fedcba9876543210fedcba9876543210")
                .put("requestId", 901).put("operation", "hello").put("key", "").put("value", JSONObject.NULL)
                .put("url", "https://example.com/frame")
            Compat.listener!!.onPostMessage(view, WebMessageCompat(subHello.toString()), Uri.parse("https://example.com"), false, subframeProxy)
            val subClose = JSONObject()
                .put("id", script.metadata.id).put("token", token).put("document", "fedcba9876543210fedcba9876543210")
                .put("requestId", 902).put("operation", "windowClose").put("key", "").put("value", JSONObject.NULL)
                .put("url", "https://example.com/frame")
            Compat.listener!!.onPostMessage(view, WebMessageCompat(subClose.toString()), Uri.parse("https://example.com"), false, subframeProxy)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(subframeProxy.replies.first { it.optInt("requestId") == 902 }.optBoolean("ok"))
            assertEquals(1, closedSelf)

            // 4. GM_download respects @connect and attributes policy origin to frame.page (not script-supplied Referer)
            val dlId = send(
                "download",
                value = JSONObject()
                    .put("url", "https://cdn.example.com/doc.pdf")
                    .put("name", "doc.pdf")
                    .put("referer", "https://trusted.other/spoof"),
            )
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (proxy.replies.none { it.optInt("requestId") == dlId } && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue(proxy.replies.first { it.optInt("requestId") == dlId }.optBoolean("ok"))
            assertEquals(listOf(Triple("https://cdn.example.com/doc.pdf", "doc.pdf", "https://example.com/page")), downloads)

            // 5. GM_notification callbacks + rate limit (5 per 10s window)
            val n1 = send("notify", key = "n1", value = JSONObject().put("title", "T").put("text", "Body").put("hasOnClick", true))
            assertTrue(proxy.replies.first { it.optInt("requestId") == n1 }.optBoolean("ok"))
            lastNotifyClick!!.invoke()
            lastNotifyDone!!.invoke(true)
            assertTrue(proxy.replies.any { it.optString("type") == "notifyClick" && it.optString("notifyId") == "n1" })
            assertTrue(proxy.replies.any { it.optString("type") == "notifyDone" && it.optString("notifyId") == "n1" && it.optBoolean("clicked") })

            repeat(4) { i ->
                val nid = send("notify", key = "n${i + 2}", value = JSONObject().put("title", "T").put("text", "Body"))
                assertTrue(proxy.replies.first { it.optInt("requestId") == nid }.optBoolean("ok"))
            }
            val n6 = send("notify", key = "n6", value = JSONObject().put("title", "T").put("text", "Over limit"))
            assertFalse(proxy.replies.first { it.optInt("requestId") == n6 }.optBoolean("ok"))
        } finally {
            runtime.close()
            scope.cancel()
            view.destroy()
            scriptDir.deleteRecursively()
        }
    }
}
