package com.purebrowser.media

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Regression tests for active-stream matching and candidate ordering. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaCandidateStoreTest {

    private fun candidate(url: String, label: String = url) = MediaSniffer.Candidate(
        url = url,
        kind = MediaSniffer.Kind.HLS,
        label = label,
        pageUrl = "https://example.com/watch",
    )

    @Test fun fullscreenUsesTheCurrentSourceWhilePausedAndNeverFallsBackToAnotherResource() {
        val store = MediaCandidateStore()
        val unrelated = candidate("https://cdn.example/first.m3u8")
        store.add(unrelated)
        val url = "https://cdn.example/movie.mp4?source=main"
        val paused = MediaPlaybackTracker.Signal(
            hasVideo = true, isFullscreen = true, sourceUrl = url, urls = listOf(url, unrelated.url),
        )
        store.updatePlayback(paused)
        assertTrue(store.state.value.playingCandidateUrls.isEmpty())
        assertEquals(url, store.state.value.fullscreenCandidate?.url)
        store.updatePlayback(paused.copy(isPlaying = true, sourceUrl = "blob:https://example.com/id"))
        assertNull(store.state.value.fullscreenCandidate)
        store.updatePlayback(paused.copy(isFullscreen = false))
        assertNull(store.state.value.fullscreenCandidate)
    }

    @Test fun extensionlessHlsFromAcceptStillDownloadsAsAPlaylist() {
        val url = "https://cdn.example/watch?index=123"
        val item = requireNotNull(MediaSniffer.inspect(url, headers = mapOf("Accept" to "application/vnd.apple.mpegurl")))
        assertTrue(com.purebrowser.download.HlsDownloadEngine.handles(url, requireNotNull(item.downloadMimeType)))
    }

    @Test fun nativeObservationEnrichesADomHintWithoutBeingErasedByLaterHints() {
        val store = MediaCandidateStore()
        val hint = candidate("https://cdn.example/movie.mp4")
        store.add(hint)
        store.add(hint.copy(requestReferer = "https://example.com/"))
        store.add(hint)
        assertEquals("https://example.com/", store.candidates.single().requestReferer)
        store.add(hint.copy(requestReferer = ""))
        store.add(hint)
        assertEquals("", store.candidates.single().requestReferer)
        assertEquals(1, store.count)
    }

    @Test
    fun `old page request completing after navigation cannot contaminate new candidates`() {
        val store = MediaCandidateStore()
        val oldGeneration = store.pageGeneration
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        var accepted = true
        val worker = thread {
            started.countDown()
            if (finish.await(5, TimeUnit.SECONDS)) {
                accepted = store.add(candidate("https://old.example/live.m3u8"), oldGeneration)
            }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        // Even an empty page has in-flight requests that clear() must invalidate.
        store.clear()
        store.clear()
        val current = candidate("https://new.example/current.m3u8")
        assertTrue(store.add(current, store.pageGeneration))
        finish.countDown()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertFalse(accepted)
        assertEquals(listOf(current), store.candidates)
    }

    @Test
    fun `loaded video recovers a missed candidate with its full signed URL`() {
        val source = "https://cdn.example/movie.mp4?signature=keep%2Bthis&expires=123"
        val signal = MediaPlaybackTracker.decodeSignal(
            JSONObject().put("frameId", "frame").put("videoId", "v1")
                .put("frameUrl", "https://example.com/watch").put("hasVideo", true)
                .put("playing", true).put("sourceUrl", source).put("urls", JSONArray(listOf(source))),
        )!!
        val store = MediaCandidateStore()
        store.updatePlayback(signal)
        assertEquals(source, store.preferredCandidate?.url)
        assertEquals("https://example.com/watch", store.preferredCandidate?.pageUrl)
        assertEquals(setOf(source), store.state.value.playingCandidateUrls)
        store.updatePlayback(signal.copy(isPlaying = false))
        assertEquals(1, store.count)
        assertTrue(store.state.value.playingCandidateUrls.isEmpty())
        store.clear()
        store.updatePlayback(signal.copy(isPlaying = false))
        assertEquals(source, store.preferredCandidate?.url)
    }

    @Test
    fun `blob sources and resource hints do not create direct candidates`() {
        val store = MediaCandidateStore()
        val signal = MediaPlaybackTracker.Signal(
            hasVideo = true, isPlaying = true, sourceUrl = "blob:https://example.com/video",
            urls = listOf("https://cdn.example/unrelated.mp4"),
        )
        store.updatePlayback(signal)
        store.updatePlayback(signal.copy(sourceUrl = null))
        store.updatePlayback(signal.copy(sourceUrl = "https://cdn.example/video.m4s"))
        store.updatePlayback(signal.copy(hasVideo = false, sourceUrl = "https://cdn.example/movie.mp4"))
        assertEquals(0, store.count)
    }

    @Test
    fun `active manifest is marked and preferred`() {
        val first = candidate("https://cdn.example/first.m3u8")
        val second = candidate("https://cdn.example/second.m3u8")
        val store = MediaCandidateStore()
        store.add(first)
        store.add(second)

        store.updatePlayback(MediaPlaybackTracker.Signal(
            isPlaying = true, urls = listOf("https://cdn.example/second.m3u8", "blob:https://example.com/id")))

        assertEquals(second, store.preferredCandidate)
        assertTrue(second.url in store.state.value.playingCandidateUrls)
        assertFalse(first.url in store.state.value.playingCandidateUrls)
        assertEquals(setOf(second.url), store.state.value.playingCandidateUrls)
        assertEquals(second, store.candidates.first())
    }

    @Test
    fun `only the first matching stream is marked when a page exposes several hints`() {
        val first = candidate("https://cdn.example/first.m3u8")
        val second = candidate("https://cdn.example/second.m3u8")
        val store = MediaCandidateStore()
        store.add(first)
        store.add(second)

        // The probe may report the active video's URL followed by other recent resources.
        store.updatePlayback(MediaPlaybackTracker.Signal(isPlaying = true, urls = listOf(first.url, second.url)))

        assertEquals(setOf(first.url), store.state.value.playingCandidateUrls)
        assertTrue(first.url in store.state.value.playingCandidateUrls)
        assertFalse(second.url in store.state.value.playingCandidateUrls)
    }

    @Test
    fun `an exact URL wins over an earlier signed path fallback`() {
        val signed = candidate("https://cdn.example/live.m3u8?token=old")
        val exact = candidate("https://cdn.example/live.m3u8?token=new")
        val store = MediaCandidateStore()
        store.add(signed)
        store.add(exact)

        store.updatePlayback(MediaPlaybackTracker.Signal(
            isPlaying = true,
            urls = listOf(
                "https://cdn.example/live.m3u8?token=rotated",
                exact.url,
            ),
        ))

        // The path-only hint is ambiguous and cannot be selected; the later exact URL is
        // unambiguous and should be the only marked stream.
        assertEquals(setOf(exact.url), store.state.value.playingCandidateUrls)
    }

    @Test
    fun `rotating auth query matches a unique manifest path`() {
        val manifest = candidate("https://cdn.example/live/channel.m3u8?auth=old")
        val other = candidate("https://cdn.example/live/other.m3u8?auth=old")
        val store = MediaCandidateStore()
        store.add(manifest)
        store.add(other)

        store.updatePlayback(MediaPlaybackTracker.Signal(
            isPlaying = true, urls = listOf("https://cdn.example/live/channel.m3u8?auth=new")))

        assertTrue(manifest.url in store.state.value.playingCandidateUrls)
        assertEquals(manifest, store.preferredCandidate)
    }

    @Test
    fun `ambiguous path does not mark every signed variant`() {
        val first = candidate("https://cdn.example/live/channel.m3u8?auth=one")
        val second = candidate("https://cdn.example/live/channel.m3u8?auth=two")
        val store = MediaCandidateStore()
        store.add(first)
        store.add(second)

        store.updatePlayback(MediaPlaybackTracker.Signal(
            isPlaying = true, urls = listOf("https://cdn.example/live/channel.m3u8?auth=unknown")))

        assertTrue(store.state.value.playingCandidateUrls.isEmpty())
        assertEquals(first, store.preferredCandidate)
    }

    @Test
    fun `encoded separators identify different streams`() {
        val encoded = candidate("https://cdn.example/live%2Fchannel.m3u8?token=a%26b")
        val decoded = candidate("https://cdn.example/live/channel.m3u8?token=a&b")
        val store = MediaCandidateStore()
        store.add(encoded)
        store.add(decoded)
        store.updatePlayback(MediaPlaybackTracker.Signal(isPlaying = true, urls = listOf(decoded.url)))
        assertEquals(setOf(decoded.url), store.state.value.playingCandidateUrls)
        store.updatePlayback(MediaPlaybackTracker.Signal(
            isPlaying = true, urls = listOf("https://cdn.example/live%2Fchannel.m3u8?token=new")))
        assertEquals(setOf(encoded.url), store.state.value.playingCandidateUrls)
    }

    @Test
    fun `default ports and fragments do not change the media endpoint`() {
        val stream = candidate("https://cdn.example/live.m3u8?token=abc")
        val store = MediaCandidateStore()
        store.add(stream)
        store.updatePlayback(MediaPlaybackTracker.Signal(
            isPlaying = true, urls = listOf("https://CDN.example:443/live.m3u8?token=abc#video")))
        assertEquals(setOf(stream.url), store.state.value.playingCandidateUrls)
    }

    @Test
    fun `repeated playback hints retain an immutable snapshot until candidates change`() {
        val store = MediaCandidateStore()
        val stream = candidate("https://cdn.example/live.m3u8?token=one")
        store.add(stream)
        val hint = MediaPlaybackTracker.Signal(isPlaying = true, urls = listOf("https://cdn.example/live.m3u8?token=rotated"))
        store.updatePlayback(hint)
        val before = store.state.value
        repeat(10) { store.updatePlayback(hint) }
        org.junit.Assert.assertSame(before, store.state.value)
        store.add(candidate("https://cdn.example/live.m3u8?token=two"))
        assertTrue(store.state.value.playingCandidateUrls.isEmpty())
    }
    @Test
    fun `active candidate survives the picker cap`() {
        val store = MediaCandidateStore()
        val candidates = (0 until 30).map { index ->
            candidate("https://cdn.example/channel-$index.m3u8")
        }
        val active = candidates.last()
        // The document-start signal can arrive before the network interceptor sees the
        // manifest. Keep that hint pending while the bounded candidate list fills.
        store.updatePlayback(MediaPlaybackTracker.Signal(isPlaying = true, urls = listOf(active.url)))
        candidates.forEach(store::add)

        assertEquals(24, store.candidates.size)
        assertTrue(store.candidates.any { it.url == active.url })
        assertTrue(active.url in store.state.value.playingCandidateUrls)
        assertEquals(active, store.candidates.first())
    }

    @Test
    fun `blob fullscreen source without exact candidate keeps matched playing item at cap`() {
        for (isFullscreen in listOf(false, true)) {
            for (size in listOf(24, 25)) {
                for (signalFirst in listOf(true, false)) {
                    val store = MediaCandidateStore()
                    val blobSource = "blob:https://example.com/fullscreen"
                    // Labels sort the playing item last among equal-kind candidates, so only
                    // correct priority keeps it inside MAX_CANDIDATES = 24.
                    val items = (0 until size).map { index ->
                        if (index == size - 1) candidate("https://cdn.example/playing.m3u8", "zzz-playing")
                        else candidate("https://cdn.example/channel-$index.m3u8", "a-channel-$index")
                    }
                    val active = items.last().url
                    val signal = MediaPlaybackTracker.Signal(
                        hasVideo = true,
                        isFullscreen = isFullscreen,
                        isPlaying = true,
                        sourceUrl = blobSource,
                        urls = listOf(active),
                    )
                    if (signalFirst) {
                        store.updatePlayback(signal)
                        items.forEach(store::add)
                    } else {
                        // Seed 24 candidates (active included), then deliver the fullscreen
                        // signal and the overflowing 25th candidate afterwards.
                        items.take(24).forEach(store::add)
                        store.updatePlayback(signal)
                        items.drop(24).forEach(store::add)
                    }

                    assertEquals(24, store.candidates.size)
                    assertTrue(store.candidates.any { it.url == active })
                    assertEquals(active, store.state.value.playingCandidateUrl)
                    assertEquals(active, store.preferredCandidate?.url)
                    assertEquals(setOf(active), store.state.value.playingCandidateUrls)
                    if (isFullscreen) assertNull(store.state.value.fullscreenCandidate)
                }
            }
        }
    }

    @Test
    fun `fullscreen preference only applies to an exact candidate and playing url never dangles`() {
        val store = MediaCandidateStore()
        val signedVariant = candidate("https://cdn.example/video.m4s?token=other")
        store.add(signedVariant)
        // .m4s segments are not recovered into candidates by updatePlayback.
        val fullscreenUrl = "https://cdn.example/video.m4s?token=fs"
        store.updatePlayback(MediaPlaybackTracker.Signal(
            hasVideo = true, isFullscreen = true, isPlaying = false, sourceUrl = fullscreenUrl,
        ))
        // Same path with a different query is not an exact source match.
        assertNull(store.state.value.fullscreenCandidate)

        val exactFullscreen = candidate(fullscreenUrl, "a-exact-fullscreen")
        store.add(exactFullscreen)
        assertEquals(exactFullscreen, store.state.value.fullscreenCandidate)
        assertEquals(exactFullscreen, store.preferredCandidate)

        // Non-fullscreen update with no hints leaves playingCandidateUrl empty and prefers the list head.
        store.updatePlayback(MediaPlaybackTracker.Signal(
            hasVideo = true, isFullscreen = false, isPlaying = false,
        ))
        assertNull(store.state.value.fullscreenCandidate)
        assertNull(store.state.value.playingCandidateUrl)
    }
}
