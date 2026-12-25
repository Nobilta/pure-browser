package com.purebrowser.userscript

import android.app.Application
import android.net.Uri
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewOutcomeReceiver
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Document message admission: only storage writes share the pending-write budget, and frame
 * network concurrency stays a separate per-document limit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class,
    shadows = [UserScriptRuntimeQueueTest.Features::class, UserScriptRuntimeQueueTest.Compat::class])
class UserScriptRuntimeQueueTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class Features {
        companion object {
            var frameReplies = true
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) =
                feature in setOf(WebViewFeature.DOCUMENT_START_SCRIPT, WebViewFeature.WEB_MESSAGE_LISTENER) ||
                    (frameReplies && feature == WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)
        }
    }

    @Implements(WebViewCompat::class, isInAndroidSdk = false)
    class Compat {
        companion object {
            var listener: WebViewCompat.WebMessageListener? = null
            val removed = mutableListOf<String>()
            @JvmStatic @Implementation fun addWebMessageListener(view: WebView, name: String, origins: Set<String>,
                listener: WebViewCompat.WebMessageListener) { this.listener = listener; removed.clear() }
            @JvmStatic @Implementation fun removeWebMessageListener(view: WebView, name: String) { removed += name }
            @JvmStatic @Implementation fun addDocumentStartJavaScript(view: WebView, script: String,
                origins: Set<String>): ScriptHandler = ScriptHandler { }
        }
    }

    private class Proxy : JavaScriptReplyProxy() {
        val messages = mutableListOf<JSONObject>()
        val publicPosts = mutableListOf<JSONObject>()
        override fun postMessage(message: String) { publicPosts += JSONObject(message) }
        override fun postMessage(message: ByteArray) = error("Unexpected binary reply")
        override fun executeJavaScript(script: String, receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?) {
            val result = requireNotNull(receiver) { "Frame callbacks must accept asynchronous WebView results" }
            android.os.Handler(Looper.getMainLooper()).post { result.onResult("null") }
            val start = script.indexOf("?.(") + 3
            val payload = JSONObject("{\"v\":" + script.substring(start, script.lastIndexOf(");")) + "}").getString("v")
            messages += JSONObject(payload)
        }
    }

    private lateinit var context: Application
    private lateinit var view: WebView
    private lateinit var store: UserScriptStore
    private lateinit var scope: CoroutineScope
    private lateinit var runtime: UserScriptRuntime
    private lateinit var proxy: Proxy
    private lateinit var scriptId: String
    private lateinit var token: String
    private val document = "0123456789abcdef0123456789abcdef"
    private val requests = AtomicInteger()

    @Before fun setup() = kotlinx.coroutines.runBlocking {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "userscripts").deleteRecursively()
        store = UserScriptStore(context)
        store.initialize()
        scriptId = store.install(script(), null).metadata.id
        view = WebView(context)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        installRuntime()
    }

    private fun installRuntime() {
        runtime = UserScriptRuntime(view, store, scope) { false }
        runtime.install()
        @Suppress("UNCHECKED_CAST")
        token = (UserScriptRuntime::class.java.getDeclaredField("tokens").apply { isAccessible = true }
            .get(runtime) as Map<String, String>).getValue(scriptId)
        proxy = Proxy()
    }

    @After fun cleanup() {
        Features.frameReplies = true
        runtime.close()
        scope.cancel()
        view.destroy()
    }

    private fun script() = """
        // ==UserScript==
        // @name Queue fixture
        // @namespace pure.tests
        // @match http://127.0.0.1/*
        // @grant GM_getValue
        // @grant GM_setValue
        // @grant GM_deleteValue
        // @grant GM_setValues
        // @grant GM_deleteValues
        // @grant GM_xmlhttpRequest
        // @grant GM_registerMenuCommand
        // ==/UserScript==
        console.log('fixture');
    """.trimIndent()

    private fun encode(requestId: Int, operation: String, key: String = "", value: Any? = null,
        url: String = page, origin: String = page): Pair<String, String> =
        JSONObject().put("id", scriptId).put("token", token).put("requestId", requestId).put("document", document)
            .put("operation", operation).put("key", key).put("value", value ?: JSONObject.NULL).put("url", url).toString()
            .let { it to origin }

    private fun deliver(delivery: Pair<String, String>, mainFrame: Boolean = true) {
        val listener = Compat.listener ?: error("Runtime did not install a message listener")
        listener.onPostMessage(view, WebMessageCompat(delivery.first), Uri.parse(delivery.second), mainFrame, proxy)
    }

    /** Delivers one message from the main frame; returns the reply it produced, if any. */
    private fun send(requestId: Int, operation: String, key: String = "", value: Any? = null,
        url: String = page, origin: String = page, mainFrame: Boolean = true): JSONObject? {
        val before = proxy.messages.size
        deliver(encode(requestId, operation, key, value, url, origin), mainFrame)
        return proxy.messages.drop(before).firstOrNull()
    }

    private fun storeMutex(): Mutex = UserScriptStore::class.java.getDeclaredField("mutex").apply { isAccessible = true }
        .get(store) as Mutex

    private fun services(): UserScriptServices = UserScriptRuntime::class.java.getDeclaredField("services")
        .apply { isAccessible = true }.get(runtime) as UserScriptServices

    @Suppress("UNCHECKED_CAST")
    private fun frames(): List<UserScriptServices.Frame> = UserScriptServices::class.java.getDeclaredField("frames")
        .apply { isAccessible = true }.get(services()) as List<UserScriptServices.Frame>

    private fun inFlight(): Int = UserScriptRuntime::class.java.getDeclaredField("inFlight")
        .apply { isAccessible = true }.getInt(runtime)

    private fun pump(until: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (!until()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() >= deadline) throw AssertionError("Condition not reached")
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Waits for an IO/network thread while still letting main-looper callbacks run. */
    private fun awaitLatch(latch: CountDownLatch, timeoutMs: Long = 8_000, onTick: () -> Unit = {}) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (!latch.await(1, TimeUnit.MILLISECONDS)) {
            shadowOf(Looper.getMainLooper()).idle()
            onTick()
            if (System.nanoTime() >= deadline) throw AssertionError("Latch not released")
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private val page get() = "http://127.0.0.1:9/article"

    private fun hello(url: String = page) {
        val response = send(requests.incrementAndGet(), "hello", url = url, origin = url)
        assertTrue(response?.getBoolean("ok") == true)
    }

    @Test fun lateCallbacksCannotReopenALeftDocumentButPageshowRestoresServices() {
        hello()
        val menu = JSONObject().put("name", "Run")
        send(requests.incrementAndGet(), "menuSet", "cmd", menu)
        assertEquals("Run", runtime.commands.value.single().title)
        val first = frames().single()
        send(requests.incrementAndGet(), "leave")
        assertTrue(frames().isEmpty())
        assertTrue(runtime.commands.value.isEmpty())

        val replies = proxy.messages.size
        send(requests.incrementAndGet(), "menuSet", "late", menu)
        send(requests.incrementAndGet(), "set", "late", 1)
        send(requests.incrementAndGet(), "abort", "1")
        send(requests.incrementAndGet(), "leave")
        assertTrue(frames().isEmpty())
        assertTrue(runtime.commands.value.isEmpty())
        assertEquals(0, inFlight())
        assertEquals(replies, proxy.messages.size)
        assertTrue(proxy.publicPosts.isEmpty())

        val snapshot = send(requests.incrementAndGet(), "hello", "resume")
        assertEquals("snapshot", snapshot!!.getString("type"))
        assertFalse(snapshot.getJSONObject("values").has("late"))
        assertTrue(frames().single() !== first)
        assertTrue(send(requests.incrementAndGet(), "menuSet", "cmd", menu)!!.getBoolean("ok"))
        assertEquals("Run", runtime.commands.value.single().title)
    }

    @Test fun olderProvidersReopenTheMainPortAndKeepSubframeStorageWithoutAHandshake() {
        runtime.close()
        Features.frameReplies = false
        val storageOnly = script().lines().filterNot {
            it.contains("@grant GM_xmlhttpRequest") || it.contains("@grant GM_registerMenuCommand")
        }.joinToString("\n")
        kotlinx.coroutines.runBlocking { store.install(storageOnly, null) }
        installRuntime()
        assertFalse(services().frameReplies)
        send(requests.incrementAndGet(), "hello")
        val first = shadowOf(view).createdPorts.single()[0]
        assertTrue(frames().single().port === first)
        send(requests.incrementAndGet(), "leave")
        assertTrue(first.isClosed)
        send(requests.incrementAndGet(), "set", "late", 1)
        assertEquals(0, inFlight())
        assertTrue(frames().isEmpty())
        assertEquals(1, shadowOf(view).createdPorts.size)
        send(requests.incrementAndGet(), "hello", "resume")
        assertEquals(2, shadowOf(view).createdPorts.size)
        assertTrue(frames().single().port === shadowOf(view).createdPorts.last()[0])

        val id = requests.incrementAndGet()
        val subframe = JSONObject(encode(id, "set", "legacy", 7).first).put("document", "")
        deliver(subframe.toString() to page, mainFrame = false)
        pump { inFlight() == 0 && proxy.publicPosts.any { it.optInt("requestId") == id } }
        assertTrue(proxy.publicPosts.single().getBoolean("ok"))
        assertEquals(7, JSONObject(store.valuesFor(scriptId, false)).getInt("legacy"))
        assertEquals(1, frames().size)
    }

    @Test fun thirtyTwoPendingWritesFillOnlyTheWriteBudgetAndExplicitlyRefuseTheNextWrite() {
        hello()
        val mutex = storeMutex()
        kotlinx.coroutines.runBlocking { mutex.lock() }
        try {
            for (index in 1..32) {
                val response = send(requests.incrementAndGet(), "set", "k$index", index)
                assertNull("Pending write $index should not be answered yet", response)
            }
            assertEquals(32, inFlight())
            // The 33rd write is answered with an explicit failure instead of waiting for a timeout.
            val refused = send(requests.incrementAndGet(), "set", "overflow", 33)
            assertNotNull(refused)
            assertEquals(false, refused!!.getBoolean("ok"))
            assertEquals("Too many pending writes", refused.getString("error"))
            assertEquals(32, inFlight())

            // The other write operations share the same budget.
            for (operation in listOf("delete", "setMany", "deleteMany")) {
                val value: Any = when (operation) {
                    "setMany" -> JSONObject().put("m", 1)
                    "deleteMany" -> org.json.JSONArray().put("k1")
                    else -> JSONObject.NULL
                }
                val overflow = send(requests.incrementAndGet(), operation, "k1", value)
                assertNotNull(operation, overflow)
                assertEquals(operation, "Too many pending writes", overflow!!.optString("error"))
            }

            // Non-write operations keep working while the write queue is full.
            val hello = send(requests.incrementAndGet(), "hello", "resume")
            assertNotNull(hello)
            assertEquals("snapshot", hello!!.getString("type"))
            val menu = send(requests.incrementAndGet(), "menuSet", "menu-1", JSONObject().put("name", "Run"))
            assertNotNull(menu)
            assertEquals(true, menu!!.getBoolean("ok"))

            // Existing validations still apply while the queue is full.
            val foreignOrigin = send(requests.incrementAndGet(), "hello", origin = "http://evil.test/")
            assertNotNull(foreignOrigin)
            assertEquals(false, foreignOrigin!!.getBoolean("ok"))
            val unmatchedUrl = send(requests.incrementAndGet(), "hello", url = "http://other.test/")
            assertNotNull(unmatchedUrl)
            assertEquals(false, unmatchedUrl!!.getBoolean("ok"))
            // A foreign origin cannot receive the pending-write error either; it is just refused.
            val foreignWrite = send(requests.incrementAndGet(), "set", "k1", 1, origin = "http://evil.test/")
            assertNotNull(foreignWrite)
            assertEquals("", foreignWrite!!.optString("error"))
        } finally {
            mutex.unlock()
        }
        pump { inFlight() == 0 }
        assertTrue(JSONObject(store.valuesFor(scriptId, false)).has("k32"))
        assertFalse(JSONObject(store.valuesFor(scriptId, false)).has("overflow"))
        // Once the backlog drains, another write is accepted again.
        val lastWrite = requests.incrementAndGet()
        val after = send(lastWrite, "set", "after", 7)
        assertNull(after)
        pump { proxy.messages.any { it.has("ok") && it.optInt("requestId") == lastWrite } && inFlight() == 0 }
        assertEquals(7, JSONObject(store.valuesFor(scriptId, false)).getInt("after"))
    }

    @Test fun writeAcksAndValueBroadcastsCarryMatchingNativeCommitSequences() {
        hello()
        val id1 = requests.incrementAndGet()
        deliver(encode(id1, "set", "count", 9))
        pump { proxy.messages.any { it.has("ok") && it.optInt("requestId") == id1 } }

        val batchId = requests.incrementAndGet()
        deliver(encode(batchId, "setMany", "", JSONObject().put("batchA", 1).put("batchB", 2)))
        pump {
            proxy.messages.any { it.has("ok") && it.optInt("requestId") == batchId } &&
                proxy.messages.count { it.optString("type") == "value" } >= 3
        }

        val ack1 = proxy.messages.single { it.optInt("requestId") == id1 && it.has("ok") }
        val ackBatch = proxy.messages.single { it.optInt("requestId") == batchId && it.has("ok") }
        assertTrue(ack1.getBoolean("ok"))
        assertTrue(ackBatch.getBoolean("ok"))
        val seq1 = ack1.getLong("commitSeq")
        val batchSeq = ackBatch.getLong("commitSeq")
        assertTrue(seq1 > 0L)
        assertTrue(batchSeq > seq1)

        // A remote write from another document after local write 9 commits with a newer sequence
        // even if its broadcast reaches the page before local write 9's acknowledgement.
        runCatching { kotlinx.coroutines.runBlocking { store.changeValue(scriptId, "set", "count", 50) } }
            .onFailure { throw it }
        pump { proxy.messages.count { it.optString("type") == "value" } >= 4 }

        val events = proxy.messages.filter { it.optString("type") == "value" }
        val ownCount = events.single { it.getString("key") == "count" && it.getInt("value") == 9 }
        val remoteCount = events.single { it.getString("key") == "count" && it.getInt("value") == 50 }
        val batchA = events.single { it.getString("key") == "batchA" }
        val batchB = events.single { it.getString("key") == "batchB" }
        assertEquals(seq1, ownCount.getLong("commitSeq"))
        assertEquals(batchSeq, batchA.getLong("commitSeq"))
        assertEquals(batchSeq, batchB.getLong("commitSeq"))
        assertTrue(remoteCount.getLong("commitSeq") > seq1)
        assertFalse(ownCount.getBoolean("remote"))
        assertTrue(remoteCount.getBoolean("remote"))

        // Oversize writes rejected by the store fail without a commit sequence.
        val failId = requests.incrementAndGet()
        deliver(encode(failId, "set", "big", "x".repeat(UserScriptStore.MAX_VALUES_BYTES)))
        pump { proxy.messages.any { it.has("ok") && it.optInt("requestId") == failId } }
        val failed = proxy.messages.single { it.optInt("requestId") == failId && it.has("ok") }
        assertFalse(failed.getBoolean("ok"))
        assertFalse(failed.has("commitSeq"))
    }

    @Test fun legacyPublicSubframeReplyAckCarriesCommitSequence() {
        runtime.close()
        Features.frameReplies = false
        installRuntime()
        assertFalse(services().frameReplies)

        val id1 = requests.incrementAndGet()
        deliver(JSONObject(encode(id1, "set", "legacyA", 7).first).put("document", "").toString() to page, mainFrame = false)
        pump { proxy.publicPosts.any { it.optInt("requestId") == id1 } }
        val id2 = requests.incrementAndGet()
        deliver(JSONObject(encode(id2, "set", "legacyB", 8).first).put("document", "").toString() to page, mainFrame = false)
        pump { proxy.publicPosts.any { it.optInt("requestId") == id2 } }

        val ack1 = proxy.publicPosts.single { it.optInt("requestId") == id1 }
        val ack2 = proxy.publicPosts.single { it.optInt("requestId") == id2 }
        assertTrue(ack1.getBoolean("ok"))
        assertTrue(ack2.getBoolean("ok"))
        assertTrue(ack1.getLong("commitSeq") > 0L)
        assertTrue(ack2.getLong("commitSeq") > ack1.getLong("commitSeq"))

        kotlinx.coroutines.runBlocking { store.setEnabled(scriptId, false) }
        val failedId = requests.incrementAndGet()
        deliver(JSONObject(encode(failedId, "set", "legacyC", 9).first).put("document", "").toString() to page, mainFrame = false)
        pump { proxy.publicPosts.any { it.optInt("requestId") == failedId } }
        val failed = proxy.publicPosts.single { it.optInt("requestId") == failedId }
        assertFalse(failed.getBoolean("ok"))
        assertFalse(failed.has("commitSeq"))
    }

    @Test fun tokenOriginSizeDocumentOwnershipAndGrantChecksStillGuardEveryMessage() {
        // Wrong token stays silent and creates no document state.
        val badToken = JSONObject(encode(requests.incrementAndGet(), "hello", "resume").first)
            .put("token", "wrong-token").toString()
        val before = proxy.messages.size + proxy.publicPosts.size
        deliver(badToken to page)
        assertEquals(before, proxy.messages.size + proxy.publicPosts.size)
        // An invalid document id owns no frame: a service request is ignored and nothing is created.
        val invalidDocument = JSONObject(encode(requests.incrementAndGet(), "hello", "resume").first)
            .put("document", "not-a-document").toString()
        deliver(invalidDocument to page)
        assertEquals(before, proxy.messages.size + proxy.publicPosts.size)
        assertTrue(frames().isEmpty())

        // Oversize non-HTTP payloads keep the original 96 KiB bound and get a plain refusal.
        val oversized = JSONObject(encode(requests.incrementAndGet(), "set", "big", "x".repeat(100_000)).first).toString()
        deliver(oversized to page)
        val refused = proxy.publicPosts.last()
        assertTrue(oversized.length > 96 * 1024)
        assertEquals(false, refused.getBoolean("ok"))
        assertEquals("", refused.optString("error"))
        assertEquals(0, inFlight())

        // A service without its grant is refused with the specific reason, while granted ones work.
        hello()
        val clipboard = send(requests.incrementAndGet(), "clipboard", "", JSONObject().put("text", "secret"))
        assertNotNull(clipboard)
        assertEquals(false, clipboard!!.getBoolean("ok"))
        assertTrue(clipboard.getString("error").contains("GM_setClipboard"))

        // A disabled script's write is rejected by the store and answered explicitly.
        kotlinx.coroutines.runBlocking { store.setEnabled(scriptId, false) }
        val disabledId = requests.incrementAndGet()
        deliver(encode(disabledId, "set", "k", 1))
        pump { proxy.messages.any { it.optInt("requestId") == disabledId && it.has("ok") && it.optBoolean("ok") == false } }
        assertEquals(0, inFlight())
        assertFalse(JSONObject(store.valuesFor(scriptId, false)).has("k"))
        pump { inFlight() == 0 }
        kotlinx.coroutines.runBlocking { store.setEnabled(scriptId, true) }

        // A removed script token is no longer accepted.
        kotlinx.coroutines.runBlocking { store.remove(scriptId) }
        val afterRemoval = proxy.messages.size + proxy.publicPosts.size
        deliver(encode(requests.incrementAndGet(), "set", "k", 2))
        assertEquals(afterRemoval, proxy.messages.size + proxy.publicPosts.size)
        assertEquals(0, inFlight())
    }

    @Test fun pendingWritesDoNotBlockAbortingAnActiveRequestOrLeavingTheDocument() {
        val release = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        val secondArrived = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/stall") { exchange ->
            arrived.countDown()
            release.await(10, TimeUnit.SECONDS)
            exchange.close()
        }
        server.createContext("/stall2") { exchange ->
            secondArrived.countDown()
            release.await(10, TimeUnit.SECONDS)
            exchange.close()
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val stallPage = "$base/article"
        val mutex = storeMutex()
        try {
            hello(stallPage)
            val httpId = 900
            deliver(encode(httpId, "http", "", JSONObject().put("url", "$base/stall").put("method", "GET"), stallPage, stallPage))
            awaitLatch(arrived) { pump { frames().singleOrNull()?.jobs?.containsKey(httpId) == true } }
            pump { frames().singleOrNull()?.jobs?.containsKey(httpId) == true }
            val frame = frames().single()
            val job = frame.jobs.getValue(httpId)
            assertFalse(job.isCancelled)

            kotlinx.coroutines.runBlocking { mutex.lock() }
            try {
                for (index in 1..32) {
                    assertNull(send(requests.incrementAndGet(), "set", "b$index", index, url = stallPage, origin = stallPage))
                }
                assertEquals(32, inFlight())
                // An abort arriving with the write queue full is still dispatched to the document.
                val before = proxy.messages.size
                deliver(encode(901, "abort", "", null, stallPage, stallPage).let { (raw, origin) ->
                    JSONObject(raw).put("key", httpId).toString() to origin
                })
                assertTrue("abort must not be answered as a rejected message",
                    proxy.messages.drop(before).none { it.has("ok") && !it.getBoolean("ok") })
                assertFalse(frame.jobs.containsKey(httpId))
                pump { job.isCancelled }

                // Leaving also removes the document and reclaims its active network job.
                val secondId = 902
                deliver(encode(secondId, "http", "", JSONObject().put("url", "$base/stall2").put("method", "GET"), stallPage, stallPage))
                awaitLatch(secondArrived) { pump { frames().singleOrNull()?.jobs?.containsKey(secondId) == true } }
                pump { frames().singleOrNull()?.jobs?.containsKey(secondId) == true }
                val secondJob = frames().single().jobs.getValue(secondId)
                deliver(encode(903, "leave", "", null, stallPage, stallPage))
                assertTrue(frames().isEmpty())
                pump { secondJob.isCancelled }
            } finally {
                mutex.unlock()
            }
            pump { inFlight() == 0 }
        } finally {
            release.countDown()
            if (mutex.isLocked) mutex.unlock()
            server.stop(0)
        }
    }

    @Test fun documentNetworkRequestsEnforceEightConcurrentRequestsAndRejectTheNinth() {
        val arrived = CountDownLatch(8)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/hold") { exchange ->
            arrived.countDown()
            release.await(10, TimeUnit.SECONDS)
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val holdPage = "$base/article"
        fun raw(requestId: Int) = encode(requestId, "http", "",
            JSONObject().put("url", "$base/hold?id=$requestId").put("method", "GET"), holdPage, holdPage)
        try {
            hello(holdPage)
            for (id in 1..8) {
                val before = proxy.messages.size
                deliver(raw(id))
                assertTrue("Requests are accepted directly",
                    proxy.messages.drop(before).none { it.has("ok") })
            }
            awaitLatch(arrived) { pump { frames().singleOrNull()?.jobs?.size == 8 } }
            pump { frames().singleOrNull()?.jobs?.size == 8 }
            assertEquals(8, frames().single().jobs.size)
            // The ninth request is refused immediately with the concurrency reason.
            val before = proxy.messages.size
            deliver(raw(9))
            val failure = proxy.messages.drop(before).single()
            assertEquals(9, failure.getInt("requestId"))
            assertEquals(false, failure.getBoolean("ok"))
            assertEquals("Too many active requests", failure.getString("error"))
            assertEquals(8, frames().single().jobs.size)
            // A duplicate of an active request id is refused too.
            val duplicateBefore = proxy.messages.size
            deliver(raw(1))
            assertEquals("Too many active requests", proxy.messages.drop(duplicateBefore).single().optString("error"))
            assertEquals(8, frames().single().jobs.size)
            release.countDown()
            pump { frames().singleOrNull()?.jobs?.isEmpty() == true }
            deliver(raw(10))
            pump { frames().singleOrNull()?.jobs?.containsKey(10) == true }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }
}
