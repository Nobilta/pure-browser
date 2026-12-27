package com.purebrowser.filter

import android.app.Application
import com.purebrowser.core.ResourceType
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NativeContextTest {
    @Test fun cachedDocumentsMatchUncachedUnderConcurrentEviction() {
        val rules = "||cdn.example.co.uk^\$third-party\n||cdn.example.com^\$~third-party\n||bob.github.io^\$third-party\n"
        checkNotNull(NativeFilter.createOrNull()).use { engine ->
            engine.addList(rules)
            val pool = Executors.newFixedThreadPool(8)
            try {
                pool.invokeAll((0 until 8).map { worker -> Callable {
                    repeat(512) { index ->
                        val page = listOf("https://www.example.co.uk/", "https://www.example.com/", "https://alice.github.io/")[index % 3] + "?doc=$worker-$index"
                        for (url in listOf("https://cdn.example.co.uk/a.js", "https://cdn.example.com/a.js", "https://bob.github.io/a.js")) {
                            val expected = NativeFilter.explainList(rules, url, page, ResourceType.SCRIPT)
                                .let { (block, allow) -> block != null && allow == null }
                            assertEquals(expected, engine.shouldBlock(url, page, ResourceType.SCRIPT))
                        }
                    }
                } }).forEach { it.get() }
            } finally { pool.shutdownNow() }
        }
    }

    @Test fun documentWhitelistAlsoDisablesCosmeticInjection() {
        checkNotNull(NativeFilter.createOrNull()).use { engine ->
            engine.addList("||ads.example^\nexample.com##.ad\n@@||example.com^\$document")
            assertEquals("", engine.cosmeticCss("https://example.com/page"))
            assertFalse(engine.shouldBlock("https://ads.example/a.js", "https://example.com/page", ResourceType.SCRIPT))
        }
    }

    @Test fun diagnosticReportsBlockingAndExceptionWithoutCountingCosmeticsAsUnsupportedNetworkRules() {
        checkNotNull(NativeFilter.createOrNull()).use { engine ->
            val text = "||ads.example^\$script\n@@||ads.example/safe.js\$script\nexample.com##.ad\n||ads.example^\$csp=script-src 'none'"
            engine.addList(text)
            assertEquals(1, engine.unsupportedRuleCount)
            val hit = NativeFilter.explainList(text, "https://ads.example/safe.js", "https://example.com", ResourceType.SCRIPT)
            assertEquals("||ads.example^\$script", hit.first)
            assertEquals("@@||ads.example/safe.js\$script", hit.second)
            assertFalse(engine.shouldBlock("https://ads.example/safe.js", "https://example.com", ResourceType.SCRIPT))
        }
    }

    @Test fun extendedAdblockFeaturesWorkThroughNativeJni() {
        checkNotNull(NativeFilter.createOrNull()).use { engine ->
            engine.addList(
                """
                ||tracker.example/sdk.js${'$'}script,redirect=noopjs
                ||pixel.example/beacon.gif${'$'}image
                ||pixel.example/beacon.gif${'$'}image,redirect-rule=1x1.gif
                ||shop.example^${'$'}removeparam=utm_source
                @@||shop.example/keep^${'$'}removeparam=utm_source
                news.example##.banner:style(opacity:0!important;pointer-events:none)
                news.example##+js(set-constant, canRunAds, true)
                news.example##+js(abort-on-property-read, adblockDetect)
                news.example##.card:has-text(Sponsored)
                """.trimIndent(),
            )
            assertEquals(0, engine.unsupportedRuleCount)
            // $redirect=noopjs -> 2 (NOOP_JS)
            assertEquals(2, engine.matchAction("https://tracker.example/sdk.js", "https://news.example/", ResourceType.SCRIPT))
            // $redirect-rule=1x1.gif attaches to plain block -> 6 (PIXEL_GIF)
            assertEquals(6, engine.matchAction("https://pixel.example/beacon.gif", "https://news.example/", ResourceType.IMAGE))
            // $removeparam strips tracking param, preserves order & honors exception
            assertEquals(
                "https://shop.example/item?id=42#top",
                engine.cleanUrl("https://shop.example/item?utm_source=ads&id=42#top", "https://shop.example/", ResourceType.DOCUMENT),
            )
            assertNull(engine.cleanUrl("https://shop.example/keep?utm_source=ads", "https://shop.example/", ResourceType.DOCUMENT))
            // :style(...), +js(...), :has-text(...)
            assertEquals(
                ".banner{opacity:0!important;pointer-events:none}",
                engine.cosmeticCss("https://news.example/article"),
            )
            val scriptlets = engine.cosmeticScriptlets("https://news.example/article")
            assertTrue(scriptlets.contains("\"set-constant\"") && scriptlets.contains("\"canRunAds\""))
            assertTrue(scriptlets.contains("\"abort-on-property-read\""))
            val procedural = engine.cosmeticProcedural("https://news.example/article")
            assertTrue(procedural.contains("\"selector\":\".card\"") && procedural.contains("\"text\":\"Sponsored\""))
        }
    }
}
