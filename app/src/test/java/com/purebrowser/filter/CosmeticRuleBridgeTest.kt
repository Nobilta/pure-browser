package com.purebrowser.filter

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CosmeticRuleBridgeTest {
    @Test fun untrustedCallsAndClosedViewsNeverReachTheRuleEngine() {
        val queries = mutableListOf<String>()
        val bridge = CosmeticRuleBridge(
            lookupCss = { url, _ -> queries += url; ".ad{display:none!important}" },
            lookupScriptlets = { _, _ -> "[{\"name\":\"set-constant\",\"args\":[\"ad\",\"false\"]}]" },
            lookupProcedural = { _, _ -> "[{\"selector\":\"div\",\"text\":\"Sponsored\"}]" },
        )
        assertEquals("", bridge.css("page-supplied", "https://example.com/"))
        assertEquals("", bridge.css(null, "https://example.com/"))
        assertEquals("", bridge.scriptlets("page-supplied", "https://example.com/"))
        assertEquals("", bridge.procedural("page-supplied", "https://example.com/"))
        for (url in listOf("file:///data/private", "about:blank", "https://", "https://example.com/" + "a".repeat(8192))) {
            assertEquals("", bridge.css(bridge.capability, url))
            assertEquals("", bridge.scriptlets(bridge.capability, url))
            assertEquals("", bridge.procedural(bridge.capability, url))
        }
        assertTrue(queries.isEmpty())
        assertTrue(bridge.css(bridge.capability, "https://example.com/redirected").contains("display:none"))
        assertTrue(bridge.scriptlets(bridge.capability, "https://example.com/redirected").contains("set-constant"))
        assertTrue(bridge.procedural(bridge.capability, "https://example.com/redirected").contains("Sponsored"))
        assertEquals(listOf("https://example.com/redirected"), queries)
        bridge.close()
        assertEquals("", bridge.css(bridge.capability, "https://example.com/"))
        assertEquals("", bridge.scriptlets(bridge.capability, "https://example.com/"))
        assertEquals("", bridge.procedural(bridge.capability, "https://example.com/"))
        assertEquals(1, queries.size)
    }

    @Test fun capabilitiesArePerViewAndLookupFailuresDoNotAbortPageLoading() {
        val first = CosmeticRuleBridge(lookupCss = { _, _ -> "css" })
        val second = CosmeticRuleBridge(lookupCss = { _, _ -> error("engine unavailable") })
        assertNotEquals(first.capability, second.capability)
        assertEquals("", first.css(second.capability, "https://example.com/"))
        assertEquals("", second.css(second.capability, "https://example.com/"))
    }
}
