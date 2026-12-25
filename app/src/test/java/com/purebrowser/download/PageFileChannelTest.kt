package com.purebrowser.download

import android.app.Application
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewOutcomeReceiver
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PageFileChannelTest {
    @Test fun queuedCancellationKeepsTheIdAndRunsOnlyOnTheWebViewThread() {
        val view = WebView(RuntimeEnvironment.getApplication())
        val source = PageFileDownload(view)
        val messages = mutableListOf<JSONObject>()
        val reply = object : JavaScriptReplyProxy() {
            override fun postMessage(message: String) {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                messages += JSONObject(message)
            }
            override fun postMessage(message: ByteArray) = error("Unexpected binary reply")
            override fun executeJavaScript(script: String,
                receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?) = error("Unexpected script")
        }
        // The real Chromium listener supplies these; keep the production start/cancel path intact.
        PageFileDownload::class.java.getDeclaredField("installed").apply { isAccessible = true }.set(source, true)
        PageFileDownload::class.java.getDeclaredField("reply").apply { isAccessible = true }.set(source, reply)
        val worker = Executors.newSingleThreadExecutor()
        try {
            assertTrue(source.start(1L, "blob:first", 1L) {})
            worker.submit { source.cancel(1L) }.get(5, TimeUnit.SECONDS)
            assertTrue("IO cancellation must wait for the WebView thread", source.isTransferring(1L))

            source.cancel(1L)
            assertTrue(source.start(2L, "blob:second", 1L) {})
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("the old queued cancellation cannot stop the next transfer", source.isTransferring(2L))
            assertNull(source.failureReason(2L))
            assertTrue(source.requestNext(2L, 0L))
            assertEquals(listOf(1L), messages.filter { it.getString("type") == "cancel" }.map { it.getLong("transfer") })

            worker.submit { source.cancel(2L) }.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(source.isTransferring(2L))
            assertEquals("cancelled", source.failureReason(2L))
            assertEquals(listOf(1L, 2L), messages.filter { it.getString("type") == "cancel" }.map { it.getLong("transfer") })
        } finally {
            worker.shutdownNow()
            source.close()
            view.destroy()
        }
    }

    @Test fun invalidBlobSizeNotifiesUnavailableOnceAndCancelsItsTimeout() {
        val view = WebView(RuntimeEnvironment.getApplication())
        val source = PageFileDownload(view)
        val unavailableCount = java.util.concurrent.atomic.AtomicInteger()
        val offers = mutableListOf<PageFileOffer>()
        source.listener = object : PageFileDownload.Listener {
            override fun onReady() = Unit
            override fun onOffer(offer: PageFileOffer) { offers += offer }
            override fun onUnavailable() { unavailableCount.incrementAndGet() }
            override fun onFailed(id: Long, reason: String) = Unit
        }
        val reply = object : JavaScriptReplyProxy() {
            override fun postMessage(message: String) = Unit
            override fun postMessage(message: ByteArray) = Unit
            override fun executeJavaScript(script: String,
                receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?) = Unit
        }
        PageFileDownload::class.java.getDeclaredField("installed").apply { isAccessible = true }.set(source, true)
        PageFileDownload::class.java.getDeclaredField("reply").apply { isAccessible = true }.set(source, reply)
        val acceptControl = PageFileDownload::class.java.getDeclaredMethod("acceptControl", String::class.java)
            .apply { isAccessible = true }
        try {
            assertTrue(source.inspect("blob:https://example.test/invalid", "https://example.test/", "text/plain"))
            val invalid = JSONObject().put("type", "info").put("probe", 1L).put("size", -1L).toString()
            acceptControl.invoke(source, invalid)
            assertEquals(1, unavailableCount.get())
            assertTrue(offers.isEmpty())

            // A replay cannot correlate again, and the resolved question has no live timeout.
            acceptControl.invoke(source, invalid)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
            assertEquals(1, unavailableCount.get())
        } finally {
            source.close()
            view.destroy()
        }
    }

    @Test fun ninthInspectEvictsOldestRemovesItsTimeoutAndNotifiesUnavailableOnce() {
        val view = WebView(RuntimeEnvironment.getApplication())
        val source = PageFileDownload(view)
        val unavailableCount = java.util.concurrent.atomic.AtomicInteger()
        val offers = mutableListOf<PageFileOffer>()
        source.listener = object : PageFileDownload.Listener {
            override fun onReady() = Unit
            override fun onOffer(offer: PageFileOffer) { offers += offer }
            override fun onUnavailable() { unavailableCount.incrementAndGet() }
            override fun onFailed(id: Long, reason: String) = Unit
        }
        val reply = object : JavaScriptReplyProxy() {
            override fun postMessage(message: String) = Unit
            override fun postMessage(message: ByteArray) = Unit
            override fun executeJavaScript(script: String,
                receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?) = Unit
        }
        PageFileDownload::class.java.getDeclaredField("installed").apply { isAccessible = true }.set(source, true)
        PageFileDownload::class.java.getDeclaredField("reply").apply { isAccessible = true }.set(source, reply)
        val acceptControl = PageFileDownload::class.java.getDeclaredMethod("acceptControl", String::class.java)
            .apply { isAccessible = true }
        val timeouts = PageFileDownload::class.java.getDeclaredField("inspectTimeouts")
            .apply { isAccessible = true }.get(source) as Map<*, *>
        try {
            repeat(PendingQuestions.MAX) { i ->
                assertTrue(source.inspect("blob:https://example.test/$i", "https://example.test/", "text/plain"))
            }
            assertEquals(0, unavailableCount.get())
            assertEquals(PendingQuestions.MAX, timeouts.size)

            // 9th question evicts probe 1, removes its timeout runnable, and notifies once immediately.
            assertTrue(source.inspect("blob:https://example.test/9", "https://example.test/", "text/plain"))
            assertEquals(1, unavailableCount.get())
            assertEquals(PendingQuestions.MAX, timeouts.size)
            assertFalse("evicted probe timeout must be removed", timeouts.containsKey(1L))

            // A late answer for probe 1 must not revive it.
            acceptControl.invoke(source, JSONObject().put("type", "info").put("probe", 1L).put("size", 10L).toString())
            assertTrue(offers.isEmpty())

            // Advancing past the timeout window triggers only the remaining 8 open questions (not 9).
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
            assertEquals(PendingQuestions.MAX + 1, unavailableCount.get())
            assertTrue(timeouts.isEmpty())

            // Navigating away cancels pending timeouts without firing stale unavailable callbacks.
            assertTrue(source.inspect("blob:https://example.test/next", "https://example.test/", "text/plain"))
            assertEquals(1, timeouts.size)
            source.onDocumentChanged()
            assertTrue(timeouts.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
            assertEquals(PendingQuestions.MAX + 1, unavailableCount.get())
        } finally {
            source.close()
            view.destroy()
        }
    }

    @Test fun emptyChunkWithRemainingBytesFailsWhileValidEmptyFileFinishesCleanly() {
        val view = WebView(RuntimeEnvironment.getApplication())
        val source = PageFileDownload(view)
        val failures = mutableListOf<Pair<Long, String>>()
        val written = mutableListOf<ByteArray>()
        source.listener = object : PageFileDownload.Listener {
            override fun onReady() = Unit
            override fun onOffer(offer: PageFileOffer) = Unit
            override fun onUnavailable() = Unit
            override fun onFailed(id: Long, reason: String) { failures += id to reason }
        }
        val reply = object : JavaScriptReplyProxy() {
            override fun postMessage(message: String) = Unit
            override fun postMessage(message: ByteArray) = Unit
            override fun executeJavaScript(script: String,
                receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?) = Unit
        }
        PageFileDownload::class.java.getDeclaredField("installed").apply { isAccessible = true }.set(source, true)
        PageFileDownload::class.java.getDeclaredField("reply").apply { isAccessible = true }.set(source, reply)
        val acceptControl = PageFileDownload::class.java.getDeclaredMethod("acceptControl", String::class.java)
            .apply { isAccessible = true }
        val acceptBytes = PageFileDownload::class.java.getDeclaredMethod("acceptBytes", ByteArray::class.java)
            .apply { isAccessible = true }
        try {
            // Non-empty file receiving a 0-byte chunk must fail with "empty".
            assertTrue(source.start(10L, "blob:https://example.test/nonempty", 5L) { written += it })
            acceptControl.invoke(source, JSONObject().put("type", "chunk").put("transfer", 10L).put("offset", 0L).toString())
            acceptBytes.invoke(source, ByteArray(0))
            assertFalse(source.isTransferring(10L))
            assertEquals("empty", source.failureReason(10L))
            assertEquals(listOf(10L to "empty"), failures)
            assertTrue(written.isEmpty())

            // Legitimate 0-byte file ending immediately without chunks must complete cleanly.
            assertTrue(source.start(11L, "blob:https://example.test/empty", 0L) { written += it })
            acceptControl.invoke(source, JSONObject().put("type", "end").put("transfer", 11L).toString())
            assertFalse(source.isTransferring(11L))
            assertNull(source.failureReason(11L))
            assertEquals(listOf(10L to "empty"), failures)
        } finally {
            source.close()
            view.destroy()
        }
    }
}
