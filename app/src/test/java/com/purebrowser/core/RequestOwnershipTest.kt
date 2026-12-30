package com.purebrowser.core

import android.app.Application
import android.webkit.WebView
import com.purebrowser.tabs.MediaNavigation
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RequestOwnershipTest {
    @Test fun workersSeeOneConsistentOwnershipSnapshotAcrossTabAndViewChanges() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val host = BrowserPageHost(activity.get()) {}
        val ownership = host.requests
        val first = host.acquire({}, { false })
        val second = host.acquire({}, { false })
        val firstDoc = WorkerDocument("https://first.example/", filtering = true)
        val secondDoc = WorkerDocument("https://second.example/", filtering = false)
        try {
            // Before any page is attached, nothing owns requests.
            assertNull(ownership.documentFor(first))
            assertFalse(ownership.owns(first))

            host.setForeground(first, "tab-1")
            host.publishDocument("tab-1", firstDoc)
            assertSame(firstDoc, ownership.documentFor(first)?.document)
            assertNull(ownership.documentFor(second))
            assertTrue(ownership.owns(first))
            assertTrue(ownership.isCurrent(first, firstDoc))
            assertFalse(ownership.isCurrent(first, secondDoc))

            // Switching tabs (same view, new owner) publishes both ownership and document at once.
            host.setForeground(first, "tab-2")
            assertNull(ownership.documentFor(first))
            host.publishDocument("tab-2", secondDoc)
            assertSame(secondDoc, ownership.documentFor(first)?.document)
            assertFalse(ownership.isCurrent(first, firstDoc))
            assertTrue(ownership.isCurrent(first, secondDoc))

            // A window that is behind the selected tab owns nothing until it catches up.
            host.setForeground(second, "tab-2")
            host.publishDocument("tab-1", secondDoc)
            assertNull(ownership.documentFor(second))
            assertNull(ownership.documentFor(first))
            assertFalse(ownership.owns(first))

            // Renderer replacement publishes the replacement instance atomically.
            host.setForeground(second, "tab-1")
            host.publishDocument("tab-1", firstDoc)
            assertSame(second, ownership.documentFor(second)?.view)
            assertNull(ownership.documentFor(first))
            assertTrue(ownership.isCurrent(second, firstDoc))
            // Rebuilding the same page's request context (new WorkerDocument for the same URL and
            // media load) keeps the page current instead of invalidating in-flight requests.
            assertTrue(ownership.isCurrent(second, firstDoc.copy(filtering = false)))
            assertFalse(ownership.isCurrent(second, firstDoc.copy(url = "https://other.example/")))
            val media = MediaNavigation.create("https://media.example/video.mp4", "https://page.example/")!!
            host.publishDocument("tab-1", firstDoc.copy(mediaNavigation = media))
            assertTrue(ownership.isCurrent(second, WorkerDocument(firstDoc.url, mediaNavigation = media)))
            assertFalse(ownership.isCurrent(second, firstDoc))

            // Closing/detaching clears ownership so late requests are blocked.
            host.discard(second)
            assertNull(ownership.documentFor(second))
            assertFalse(ownership.owns(second))
        } finally { host.close(); activity.pause().stop().destroy() }
    }

    @Test fun redirectedMediaResponseStaysReadableOnlyForTheSameActiveLoad() {
        val ownership = RequestOwnership()
        val view = WebView(RuntimeEnvironment.getApplication())
        val original = MediaNavigation.create("https://a.example/video.mp4", "https://page.example/")!!
        val source = WorkerDocument(original.url, mediaNavigation = original)
        val redirect = original.follow("https://b.example/login", isRedirect = true)!!
        val destination = WorkerDocument(redirect.url, mediaNavigation = redirect)
        try {
            ownership.publish(view, source)
            fun active() = ownership.isCurrentMediaLoad(view, original)
            assertTrue(active())
            ownership.publish(view, destination)
            assertFalse(ownership.isCurrent(view, source))
            assertTrue("The final document must be able to read the handed-off body", active())
            ownership.clear()
            assertFalse(active())
            ownership.publish(view, destination.copy(mediaNavigation = redirect.forLoad()))
            assertFalse(active())
            ownership.publish(view, destination)
            original.loadId.cancelled = true
            assertFalse(active())
        } finally { view.destroy() }
    }

    @Test fun concurrentWorkerReadsAndMainThreadPublicationsStayConsistent() {
        val ownership = RequestOwnership()
        val first = WebView(RuntimeEnvironment.getApplication())
        val second = WebView(RuntimeEnvironment.getApplication())
        val firstDoc = WorkerDocument("https://first.example/")
        val secondDoc = WorkerDocument("https://second.example/")
        val stop = AtomicBoolean(false)
        val observed = java.util.concurrent.ConcurrentHashMap<Boolean, Int>()
        val workers = Executors.newFixedThreadPool(4)
        val started = CountDownLatch(4)
        try {
            repeat(4) { index ->
                workers.execute {
                    started.countDown()
                    while (!stop.get()) {
                        val view = if ((index and 1) == 0) first else second
                        val snapshot = ownership.documentFor(view)
                        if (snapshot != null) {
                            // A worker's own view must never be paired with the other's document.
                            val expected = if (view === first) firstDoc else secondDoc
                            observed.merge(snapshot.document === expected, 1) { a, b -> a + b }
                        }
                    }
                }
            }
            started.await(5, TimeUnit.SECONDS)
            repeat(2_000) { round ->
                if (round % 3 == 0) ownership.clear()
                else if (round % 2 == 0) ownership.publish(first, firstDoc)
                else ownership.publish(second, secondDoc)
            }
            stop.set(true)
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(0, observed[false] ?: 0)
            assertTrue((observed[true] ?: 0) > 0)
        } finally {
            stop.set(true)
            workers.shutdownNow()
            first.destroy(); second.destroy()
        }
    }
}
