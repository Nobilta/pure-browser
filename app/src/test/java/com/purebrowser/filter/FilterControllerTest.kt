package com.purebrowser.filter

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import android.content.Context
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FilterControllerTest {
    @Test fun previousDefaultRemainsEnabledAndAnExplicitOffChoiceIsPreserved() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("subscriptions_manifest", "[]").commit()
        val upgraded = FilterController(context)
        try {
            assertTrue(upgraded.enabled.value)
            upgraded.setEnabled(false)
            val reopened = FilterController(context)
            try { assertFalse(reopened.enabled.value) } finally { reopened.close() }
        } finally { upgraded.close() }
    }

    @Test fun theFirstBuildDoesNotWaitOutTheCoalescingWindow() = runBlocking {
        // Production passes 80 ms; a window this size proves the first build ignores it rather
        // than that the test happened to finish inside it.
        val controller = FilterController(RuntimeEnvironment.getApplication(), rebuildDebounceMs = 5_000)
        try {
            controller.replaceLists(listOf("||ads.example^\n"), listOf("test"))
            withTimeout(2_000) { controller.awaitReady() }
            assertTrue(controller.isReady)
        } finally {
            controller.close()
        }
    }

    @Test fun aRejectedSubscriptionSetStillCompletesFirstBuildReadiness() = runBlocking {
        val controller = FilterController(RuntimeEnvironment.getApplication())
        try {
            // One over the engine's list ceiling. No rebuild can be scheduled, but navigation
            // must not wait forever for a first build that will never run.
            controller.replaceLists(List(FilterListFormat.MAX_LISTS + 1) { "||ads.example^" })
            withTimeout(2_000) { controller.awaitReady() }
            assertTrue(controller.isReady)
        } finally {
            controller.close()
        }
    }

    @Test fun rebuildFailureRetainsPreviousEngineAndSourcesAndAllowsRetry() = runBlocking {
        org.junit.Assume.assumeTrue("host JNI library required", NativeFilter.isAvailable)
        var failNext = false
        val controller = FilterController(
            RuntimeEnvironment.getApplication(),
            rebuildDebounceMs = 0,
            engineFactory = { if (failNext) throw IllegalStateException("simulated build failure") else NativeFilter.createOrNull() },
        )
        try {
            controller.setEnabled(true)
            val initialSources = listOf("EasyList" to "||ads.example^\n")
            controller.replaceLists(initialSources.map { it.second }, initialSources.map { it.first })!!.join()
            assertTrue(controller.usesSnapshot(initialSources))
            assertEquals("||ads.example^", controller.explain("https://ads.example/a.js", "https://site.test/", com.purebrowser.core.ResourceType.SCRIPT).blocking?.second)

            // Subsequent non-empty rebuild fails -> previous working engine & activeSources remain intact.
            failNext = true
            val failedSources = listOf("Updated" to "||tracker.example^\n")
            controller.replaceLists(failedSources.map { it.second }, failedSources.map { it.first })!!.join()
            assertTrue("previous activeSources must be retained", controller.usesSnapshot(initialSources))
            assertFalse("failed snapshot must remain retryable", controller.usesSnapshot(failedSources))
            assertEquals("||ads.example^", controller.explain("https://ads.example/a.js", "https://site.test/", com.purebrowser.core.ResourceType.SCRIPT).blocking?.second)

            // Retrying once factory recovers replaces the engine cleanly.
            failNext = false
            controller.replaceLists(failedSources.map { it.second }, failedSources.map { it.first })!!.join()
            assertTrue(controller.usesSnapshot(failedSources))
            assertEquals("||tracker.example^", controller.explain("https://tracker.example/t.js", "https://site.test/", com.purebrowser.core.ResourceType.SCRIPT).blocking?.second)

            // User deliberately clears all lists -> engine and activeSources are cleared, never rolled back.
            controller.replaceLists(emptyList(), emptyList())!!.join()
            assertTrue(controller.usesSnapshot(emptyList()))
            assertNull(controller.explain("https://tracker.example/t.js", "https://site.test/", com.purebrowser.core.ResourceType.SCRIPT).blocking)
        } finally {
            controller.close()
        }
    }

    @Test fun redirectResourceNamesMatchTheImageAndXmlActuallyReturned() {
        val controller = FilterController(RuntimeEnvironment.getApplication())
        try {
            checkNotNull(NativeFilter.createOrNull()).use { engine ->
                fun response(name: String): ByteArray {
                    val url = "https://cdn.test/$name"
                    engine.addList("|$url|\$redirect=$name")
                    val action = engine.matchAction(url, "https://site.test/", com.purebrowser.core.ResourceType.OTHER)
                    return checkNotNull(controller.stubResponse(FilterController.FilterAction.fromCode(action))).data.use { it.readBytes() }
                }
                for ((name, width, height) in listOf(Triple("2x2.png", 2, 2), Triple("2x2-transparent.png", 2, 2),
                    Triple("3x2.png", 3, 2), Triple("32x32.png", 32, 32))) {
                    val image = javax.imageio.ImageIO.read(response(name).inputStream())
                    assertEquals(width, image.width)
                    assertEquals(height, image.height)
                    assertEquals(0, image.getRGB(0, 0))
                }
                for (version in listOf("2.0", "3.0", "4.0")) {
                    assertEquals("<VAST version=\"$version\"/>", response("noopvast-$version").decodeToString())
                }
                val vmap = response("noopvmap-1.0").decodeToString()
                assertTrue(vmap.startsWith("<vmap:VMAP ") && vmap.contains("version=\"1.0\""))
            }
        } finally { controller.close() }
    }

    @Test fun badfilterInAnotherSubscriptionIsHonouredByExplanation() = runBlocking {
        org.junit.Assume.assumeTrue("host JNI library required", NativeFilter.isAvailable)
        val controller = FilterController(RuntimeEnvironment.getApplication(), rebuildDebounceMs = 0)
        try {
            controller.setEnabled(true)
            val sources = listOf(
                "First" to "||ads.example/banner.png^${'$'}image",
                "Second" to "||ads.example/banner.png^${'$'}image,badfilter",
            )
            controller.replaceLists(sources.map { it.second }, sources.map { it.first })!!.join()
            val explanation = controller.explain(
                "https://ads.example/banner.png", "https://site.example/", com.purebrowser.core.ResourceType.IMAGE,
            )
            assertNull(explanation.blocking)
        } finally { controller.close() }
    }

    @Test fun firstBuildFailureCompletesReadinessAndStaleBuildCannotReplaceNewerEngine() = runBlocking {
        org.junit.Assume.assumeTrue("host JNI library required", NativeFilter.isAvailable)
        var calls = 0
        val firstEntered = java.util.concurrent.CountDownLatch(1)
        val releaseFirst = java.util.concurrent.CountDownLatch(1)
        val controller = FilterController(
            RuntimeEnvironment.getApplication(),
            rebuildDebounceMs = 0,
            engineFactory = {
                when (++calls) {
                    1 -> null // First build fails.
                    2 -> {
                        firstEntered.countDown()
                        releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        NativeFilter.createOrNull()
                    }
                    else -> NativeFilter.createOrNull()
                }
            },
        )
        try {
            controller.setEnabled(true)
            // First attempt fails -> still completes firstBuild so navigation never hangs.
            controller.replaceLists(listOf("||first.example^\n"), listOf("First"))!!.join()
            withTimeout(2_000) { controller.awaitReady() }
            assertTrue(controller.isReady)
            assertFalse(controller.usesSnapshot(listOf("First" to "||first.example^\n")))

            // Start slow build (gen 2), supersede with fast build (gen 3), then let gen 2 finish late.
            val slow = controller.replaceLists(listOf("||stale.example^\n"), listOf("Stale"))!!
            assertTrue(firstEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val newerSources = listOf("Fresh" to "||fresh.example^\n")
            controller.replaceLists(newerSources.map { it.second }, newerSources.map { it.first })!!.join()
            assertTrue(controller.usesSnapshot(newerSources))
            releaseFirst.countDown()
            slow.join()
            // Late stale build must be discarded without overwriting the newer engine.
            assertTrue(controller.usesSnapshot(newerSources))
            assertEquals("||fresh.example^", controller.explain("https://fresh.example/a.js", "https://site.test/", com.purebrowser.core.ResourceType.SCRIPT).blocking?.second)
        } finally {
            releaseFirst.countDown()
            controller.close()
        }
    }

    @Test fun addListNegativeReturnPreservesPreviousEngineAndStaysRetryable() = runBlocking {
        org.junit.Assume.assumeTrue("host JNI library required", NativeFilter.isAvailable)
        var closeNextCandidate = false
        val controller = FilterController(
            RuntimeEnvironment.getApplication(),
            rebuildDebounceMs = 0,
            engineFactory = {
                val engine = NativeFilter.createOrNull()
                if (closeNextCandidate) engine?.also { it.close() } else engine
            },
        )
        try {
            controller.setEnabled(true)
            val initialSources = listOf("EasyList" to "||ads.example^\n")
            controller.replaceLists(initialSources.map { it.second }, initialSources.map { it.first })!!.join()
            assertTrue(controller.usesSnapshot(initialSources))
            assertEquals("||ads.example^", controller.explain("https://ads.example/a.js", "https://site.test/", com.purebrowser.core.ResourceType.SCRIPT).blocking?.second)

            // Single-list failure (addList returns -1 on closed engine) must keep prior engine & sources.
            closeNextCandidate = true
            val failedSingle = listOf("Updated" to "||tracker.example^\n")
            controller.replaceLists(failedSingle.map { it.second }, failedSingle.map { it.first })!!.join()
            assertTrue("previous activeSources must remain active", controller.usesSnapshot(initialSources))
            assertFalse("failed single list must stay retryable", controller.usesSnapshot(failedSingle))
            assertEquals("||ads.example^", controller.explain("https://ads.example/a.js", "https://site.test/", com.purebrowser.core.ResourceType.SCRIPT).blocking?.second)

            // Multi-list partial failure (valid zero-rule comment list + failing list returning -1) also fails cleanly.
            val failedMulti = listOf("Comments" to "! comment only\n", "Broken" to "||evil.example^\n")
            controller.replaceLists(failedMulti.map { it.second }, failedMulti.map { it.first })!!.join()
            assertTrue(controller.usesSnapshot(initialSources))
            assertFalse(controller.usesSnapshot(failedMulti))

            // Once recovered, retrying the same sources succeeds cleanly (including a legitimate 0-rule comment list).
            closeNextCandidate = false
            controller.replaceLists(failedMulti.map { it.second }, failedMulti.map { it.first })!!.join()
            assertTrue(controller.usesSnapshot(failedMulti))
            assertEquals("||evil.example^", controller.explain("https://evil.example/x.js", "https://site.test/", com.purebrowser.core.ResourceType.SCRIPT).blocking?.second)

            // Explicit clear still clears cleanly.
            controller.replaceLists(emptyList(), emptyList())!!.join()
            assertTrue(controller.usesSnapshot(emptyList()))
            assertNull(controller.explain("https://evil.example/x.js", "https://site.test/", com.purebrowser.core.ResourceType.SCRIPT).blocking)
        } finally {
            controller.close()
        }
    }

    @Test fun cosmeticBridgeUpdatesTopDocumentImmediatelyForCrossSiteIframes() = runBlocking {
        org.junit.Assume.assumeTrue("host JNI library required", NativeFilter.isAvailable)
        val context = RuntimeEnvironment.getApplication()
        val controller = FilterController(context, rebuildDebounceMs = 0)
        val sites = com.purebrowser.site.SiteSettingsRepository(context)
        val view = android.webkit.WebView(context)
        val runtime = CosmeticFilterRuntime(view, controller, sites)
        try {
            controller.setEnabled(true)
            controller.replaceLists(listOf("##.ad-banner\n"), listOf("test"))!!.join()
            sites.update("https://disabled.example/") { it.copy(filtering = false) }
            sites.update("https://enabled.example/") { it.copy(filtering = true) }

            val cap = runtime.bridge.capability
            // Start on filtering-disabled top site A.
            runtime.onDocumentChanged("https://disabled.example/")
            assertEquals("", runtime.bridge.css(cap, "https://frame.example/ad", false))

            // Cross-site navigation to enabled site B: top-frame bridge runs before onDocumentChanged(B).
            assertTrue(runtime.bridge.css(cap, "https://enabled.example/", true).contains(".ad-banner"))
            assertTrue("child iframe on B must see B's enabled switch immediately",
                runtime.bridge.css(cap, "https://frame.example/ad", false).contains(".ad-banner"))

            // Cross-site navigation back to disabled site A: top-frame bridge clears filtering before onDocumentChanged(A).
            assertEquals("", runtime.bridge.css(cap, "https://disabled.example/", true))
            assertEquals("child iframe on A must respect A's disabled switch immediately",
                "", runtime.bridge.css(cap, "https://frame.example/ad", false))
        } finally {
            runtime.close()
            view.destroy()
            controller.close()
        }
    }
}
