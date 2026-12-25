package com.purebrowser.core

import android.app.Application
import com.purebrowser.core.webRequest as request
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NetworkLogStoreTest {
    @Test fun fragmentOnlyChangeSettlesThePageAndNextPageReleasesItsDetails() {
        val removed = mutableListOf<Long>()
        val store = NetworkLogStore(onEvicted = { removed.add(it.id) })
        store.beginPage("https://example.org/article")
        store.markPageFinished("https://example.org/article#part", 25L)
        val entry = store.snapshot().single()
        org.junit.Assert.assertEquals(25L, entry.pageLoadMs)
        store.beginPage("https://example.org/next")
        org.junit.Assert.assertEquals(listOf(entry.id), removed)
    }

    @Test fun errorDetailsFollowTheUpdatedRecordEvenWithTheSameUrlInDifferentFrames() {
        val store = NetworkLogStore()
        val url = "https://example.org/page"
        val main = request(url, mainFrame = true)
        val image = request(url)
        val pageId = store.recordRequest(main)
        val imageId = store.recordRequest(image)
        val blockedId = store.recordRequest(image)
        store.markBlocked(blockedId)

        assertEquals(pageId, store.markHttpError(main, 404, "Not found"))
        assertEquals(imageId, store.markResourceError(image, -2, "DNS failure"))
        assertNull(store.markMainFrameError(url, -2, "Late failure"))
        assertNull(store.markResourceError(image, -2, "Duplicate"))
        val entries = store.snapshot().associateBy { it.id }
        assertEquals(404, entries.getValue(pageId).statusCode)
        assertEquals(-2, entries.getValue(imageId).errorCode)
        assertNull(entries.getValue(blockedId).errorCode)
    }

    @Test fun resourceErrorBeforeMainFrameErrorStillEndsThePageTimeline() {
        val store = NetworkLogStore()
        val url = "https://example.com/"
        val request = request(url, mainFrame = true)
        val id = store.recordRequest(request)
        // BrowserWebViewClient reports the resource failure before the page failure,
        // including failures that arrive before onPageStarted.
        store.markResourceError(request, -2, "DNS failure")
        val failed = store.snapshot().single { it.id == id }
        store.markMainFrameError(url, -2, "DNS failure")
        assertEquals(failed, store.snapshot().single { it.id == id })
        val lateId = store.recordRequest(request("https://example.com/late.png"), url, ResourceType.IMAGE)
        assertTrue(store.snapshot().single { it.id == lateId }.settled)

        val nextUrl = "https://example.com/next"
        store.recordRequest(request(nextUrl, mainFrame = true))
        store.markMainFrameError(url, -2, "Late old error")
        val nextImage = store.recordRequest(request("https://example.com/next.png"), nextUrl, ResourceType.IMAGE)
        assertFalse(store.snapshot().single { it.id == nextImage }.settled)
    }

    @Test fun clearingDuringNavigationKeepsTheCurrentPagesFinishOwnership() {
        val store = NetworkLogStore()
        val url = "https://example.com/current"
        store.beginPage(url)
        store.clear()
        val imageId = store.recordRequest(request("https://example.com/image.png"), url, ResourceType.IMAGE)
        store.markPageFinished("https://example.com/previous")
        assertFalse(store.snapshot().single { it.id == imageId }.settled)
        store.markPageFinished(url)
        assertTrue(store.snapshot().single { it.id == imageId }.settled)
        val lateId = store.recordRequest(request("https://example.com/late.png"), url, ResourceType.IMAGE)
        assertTrue(store.snapshot().single { it.id == lateId }.settled)
    }

    @Test fun anOldPageFinishCannotSettleTheNewNavigation() {
        val store = NetworkLogStore()
        val oldUrl = "https://example.com/old"
        val newUrl = "https://example.com/new"
        store.beginPage(oldUrl)
        val mainId = store.recordRequest(request(newUrl, mainFrame = true))
        val imageId = store.recordRequest(request("https://example.com/image.png"), newUrl, ResourceType.IMAGE)
        store.markPageFinished(oldUrl, pageLoadMs = 100L)
        assertTrue(store.snapshot().none { it.settled || it.completed || it.pageLoadMs != null })
        val lateId = store.recordRequest(request("https://example.com/late.png"), newUrl, ResourceType.IMAGE)
        assertFalse(store.snapshot().single { it.id == lateId }.settled)
        store.beginPage(newUrl)
        assertEquals(setOf(mainId, imageId, lateId), store.snapshot().map { it.id }.toSet())
        store.markPageFinished(newUrl, pageLoadMs = 200L)
        assertTrue(store.snapshot().all { it.settled })
        assertEquals(200L, store.snapshot().single { it.id == mainId }.pageLoadMs)
    }

    @Test fun anOldMainFrameErrorCannotSettleTheNewNavigation() {
        val store = NetworkLogStore()
        val oldUrl = "https://example.com/old"
        val newUrl = "https://example.com/new"
        store.beginPage(oldUrl)
        // Chromium can intercept the next document before its onPageStarted callback arrives.
        val mainId = store.recordRequest(request(newUrl, mainFrame = true))
        store.markMainFrameError(oldUrl, -2, "Old navigation cancelled")
        val imageId = store.recordRequest(request("https://example.com/image.png"), newUrl, ResourceType.IMAGE)
        assertFalse(store.snapshot().single { it.id == imageId }.settled)
        store.beginPage(newUrl)
        assertEquals(setOf(mainId, imageId), store.snapshot().map { it.id }.toSet())
        assertTrue(store.snapshot().none { it.settled || it.failed || it.errorCode != null })

        store.markMainFrameError(newUrl, -2, "Current navigation failed")
        val main = store.snapshot().single { it.id == mainId }
        assertTrue(main.failed)
        assertTrue(main.completed)
        assertEquals(-2, main.errorCode)
        val lateId = store.recordRequest(request("https://example.com/late.png"), newUrl, ResourceType.IMAGE)
        assertTrue(store.snapshot().single { it.id == lateId }.settled)
    }

    @Test fun pageFinishedNeverInventsA200AndKeepsPageLoadSeparate() {
        val store = NetworkLogStore()
        store.beginPage("https://example.com/")
        store.markPageFinished("https://example.com/", pageLoadMs = 321)
        val main = store.snapshot().single { it.isForMainFrame }
        assertNull(main.statusCode)
        assertNull(main.errorCode)
        assertNull(main.durationMs)
        assertEquals(321L, main.pageLoadMs)
        assertTrue(main.completed)
        assertTrue(main.settled)
        assertFalse(main.blocked)
    }

    @Test fun nativeRequestStartedAfterPageFinishIsSettledAsUnknown() {
        val store = NetworkLogStore()
        store.beginPage("https://example.com/")
        store.markPageFinished("https://example.com/", pageLoadMs = 10)
        val request = request("https://example.com/late.png")
        val id = store.recordRequest(request, "https://example.com/", ResourceType.IMAGE)
        val late = store.snapshot().single { it.id == id }
        assertTrue(late.settled)
        assertTrue(late.durationMs == null)
        assertFalse(late.completed)
        assertNull(late.statusCode)
    }

    @Test fun clearingTheLogDoesNotTurnALateRequestBackIntoInProgress() {
        val store = NetworkLogStore()
        store.beginPage("https://example.com/")
        store.markPageFinished("https://example.com/", pageLoadMs = 10)
        store.clear()
        val request = request("https://example.com/late-after-clear.png")
        val id = store.recordRequest(request, "https://example.com/", ResourceType.IMAGE)
        val late = store.snapshot().single { it.id == id }
        assertTrue(late.settled)
        assertNull(late.durationMs)
    }

    @Test fun ringEvictionReportsTheRecordWhoseBodyMustBeReleased() {
        val evicted = mutableListOf<NetworkRequestLog>()
        val store = NetworkLogStore(maxEntries = 2, onEvicted = { evicted += it })
        store.beginPage("https://example.com/")
        store.markPageFinished("https://example.com/", pageLoadMs = 1)
        val first = store.snapshot().first()
        store.recordPageScript("c1", "GET", "https://example.com/a", ResourceType.XML_HTTP_REQUEST, false, "https://example.com/")
        store.recordPageScript("c2", "GET", "https://example.com/b", ResourceType.XML_HTTP_REQUEST, false, "https://example.com/")
        assertTrue(evicted.isNotEmpty())
        assertEquals(first.id, evicted.first().id)
    }
}
