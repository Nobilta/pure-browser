package com.purebrowser.userscript

import org.junit.Assert.*
import org.junit.Test

class UserScriptMetadataTest {
    @Test fun metadataWindowKeepsItsBoundaryWithALargeBody() {
        val header = "// preamble\n".repeat(20) + "// ==UserScript==\n" +
            "// @name Large\n// @match *://*/*\n" + "//\n".repeat(509) + "// ==/UserScript==\n"
        val body = "// code\n".repeat(200_000)
        assertEquals("Large", UserScriptMetadata.parse(header + body).name)
        assertThrows(IllegalArgumentException::class.java) { UserScriptMetadata.parse("//\n" + header + body) }
        assertThrows(IllegalArgumentException::class.java) {
            UserScriptMetadata.parse(header.replace("// ==/UserScript==", "//\n// ==/UserScript==") + body)
        }
        assertThrows(IllegalArgumentException::class.java) { UserScriptMetadata.parse(header + body + '\u0000') }
    }

    private fun script(metadata: String) = UserScriptMetadata.parse(
        "// ==UserScript==\n// @name Example\n// @namespace test\n" + metadata + "\n// ==/UserScript==\nconsole.log('ok');")

    @Test fun matchHostBoundariesSchemesPortsQueriesAndExclusions() {
        val value = script("// @match *://*.example.com/path*\n// @exclude *private*\n// @exclude-match https://secret.example.com/*")
        assertTrue(value.matchesUrl("https://example.com/path?x=1#fragment"))
        assertTrue(value.matchesUrl("http://a.example.com:8875/path"))
        assertFalse(value.matchesUrl("https://notexample.com/path"))
        assertFalse(value.matchesUrl("https://example.com.evil.test/path"))
        assertFalse(value.matchesUrl("https://example.com/path/private"))
        assertFalse(value.matchesUrl("https://secret.example.com/path"))
        assertFalse(value.matchesUrl("file://example.com/path"))
    }

    @Test fun includeGlobsHonorExclusionsAndRejectLocalSchemes() {
        val value = script("// @include https://site.test/*\n// @exclude *logout*")
        assertTrue(value.matchesUrl("https://site.test/page"))
        assertFalse(value.matchesUrl("https://site.test/logout"))
        assertFalse(value.matchesUrl("https://other.test/page"))
        assertFalse(script("// @include *").matchesUrl("content://site.test/page"))
    }

    @Test fun allUrlsMeansOnlyWebDocuments() {
        val value = script("// @match <all_urls>")
        assertTrue(value.matchesUrl("https://localhost/"))
        assertFalse(value.matchesUrl("data:text/html,hello"))
        assertFalse(value.matchesUrl("about:blank"))
    }

    @Test fun unsupportedGrantCannotBeEnabledAlongsideResources() {
        val value = script("// @match https://example.com/*\n// @grant GM_download\n// @resource icon https://site.test/i.png")
        assertFalse(value.supported)
        assertTrue(value.unsupported.contains("@grant GM_download"))
        assertEquals("https://site.test/i.png", value.resources["icon"])
    }

    @Test fun networkAliasesAndConnectsRequireThePrivateBridge() {
        for (grant in listOf("GM_xmlhttpRequest", "GM.xmlHttpRequest", "GM_xmlHttpRequest")) {
            val value = script("// @match *://*/*\n// @grant $grant\n// @connect api.example.com\n// @connect self")
            assertTrue(value.supported)
            assertTrue(value.needsBridge)
            assertTrue(value.needsModernBridge)
            assertTrue(value.grants("GM_xmlhttpRequest"))
            assertEquals(listOf("api.example.com", "self"), value.connects)
        }
    }

    @Test fun executionWorldAndSessionDirectivesAreNotSilentlyIgnored() {
        for (directive in listOf("sandbox JavaScript", "run-in incognito-tabs", "webRequest {}")) {
            assertFalse(script("// @match *://*/*\n// @$directive").supported)
        }
    }

    @Test fun resourceNamesAndGrantsAreBoundedAndValidated() {
        assertTrue(script("// @match *://*/*\n// @resource theme https://site.test/a.css\n// @grant GM_getResourceText\n// @grant GM.getResourceUrl").supported)
        assertFalse(script("// @match *://*/*\n// @resource ../theme https://site.test/a.css").supported)
        assertFalse(script("// @match *://*/*\n// @resource icon file:///etc/private").supported)
        assertFalse(script("// @match *://*/*\n// @resource icon https://site.test/a\n// @resource icon https://site.test/b").supported)
    }

    @Test fun missingMatchesRegexIncludesAndMalformedPatternsAreExplicit() {
        assertFalse(script("// @grant none").supported)
        assertFalse(script("// @include /https:.*/").supported)
        assertFalse(script("// @match https://*example.com/*").supported)
        assertFalse(script("// @match https://example.com").supported)
    }

    @Test fun timingNoframesRequiresAndModernGrantsAreParsed() {
        val value = script("// @match *://*/*\n// @run-at document-start\n// @noframes\n// @grant GM.getValue\n// @grant GM.setValue\n// @require https://cdn.test/lib.js")
        assertTrue(value.supported)
        assertTrue(value.noframes)
        assertTrue(value.needsStorage)
        assertTrue(value.grants("GM_setValue"))
        assertEquals("document-start", value.runAt)
        assertEquals(listOf("https://cdn.test/lib.js"), value.requires)
    }

    @Test fun unsafeRequiresAndInconsistentGrantsAreRefused() {
        assertFalse(script("// @match *://*/*\n// @require file:///tmp/code.js").supported)
        assertFalse(script("// @match *://*/*\n// @grant none\n// @grant GM_getValue").supported)
        assertFalse(script("// @match *://*/*\n// @run-at document-body").supported)
    }

    @Test fun identitySurvivesVersionsButSeparatesNamespaces() {
        val first = script("// @match *://*/*\n// @version 1")
        val second = script("// @match *://*/*\n// @version 2")
        assertEquals(first.id, second.id)
        assertNotEquals(first.id, first.copy(namespace = "another").id)
    }

    @Test fun arbitraryJavascriptAndCodeBeforeHeadersAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { UserScriptMetadata.parse("alert(1)") }
        assertThrows(IllegalArgumentException::class.java) {
            UserScriptMetadata.parse("alert(1);\n// ==UserScript==\n// @name Unsafe\n// ==/UserScript==")
        }
    }

    @Test fun literalAsterisksInUrlsDoNotConsumeWildcards() {
        val url = "https://www.example.com/*asset"
        val pattern = "https://www.example.com/*"
        assertTrue(script("// @match $pattern").matchesUrl(url))
        assertTrue(script("// @include $pattern").matchesUrl(url))
        assertFalse(script("// @match <all_urls>\n// @exclude $pattern").matchesUrl(url))
        assertFalse(script("// @match <all_urls>\n// @exclude-match $pattern").matchesUrl(url))
        assertTrue(UserScriptMetadata.glob("*asset", "**asset"))
        assertTrue(UserScriptMetadata.glob("a*b*c", "a*b*c"))
        assertFalse(UserScriptMetadata.glob("*asset", "*asset-other"))
    }

    @Test fun globsTreatRegexPunctuationLiterally() {
        assertTrue(UserScriptMetadata.glob("*a[1].js*", "https://site/a[1].js?x"))
        assertFalse(UserScriptMetadata.glob("*a[1].js*", "https://site/a1xjs"))
        assertTrue(UserScriptMetadata.glob("a**b*c", "axybzc"))
        assertFalse(UserScriptMetadata.glob("a*b*c", "abx"))
    }

    @Test fun matchesUrlAcceptsUnencodedBracketsPipesAndBracesInPathAndQuery() {
        val value = script("// @match https://example.com/search*")
        assertTrue(value.matchesUrl("https://example.com/search?q=a|b&filter[0]={x}^2"))
        assertTrue(script("// @match <all_urls>").matchesUrl("https://example.com/path[1]?a={b}|c"))
    }

    @Test fun resourceUrlGrantAliasesMatchBothModernAndLegacySpellings() {
        val modern = script("// @match *://*/*\n// @grant GM.getResourceUrl")
        assertTrue(modern.grants("GM.getResourceUrl"))
        assertTrue(modern.grants("GM_getResourceURL"))
        assertTrue(modern.grants("GM.getResourceURL"))
        val legacy = script("// @match *://*/*\n// @grant GM_getResourceURL")
        assertTrue(legacy.grants("GM.getResourceUrl"))
        assertTrue(legacy.grants("GM_getResourceURL"))
        assertTrue(legacy.grants("GM.getResourceURL"))
    }

    @Test fun grantsResolveTheSameApiFromEitherSpellingInBothDirections() {
        // A script that declared the legacy spelling must still be granted the modern name the
        // runtime asks about, and the other way round.
        val legacy = script("// @match *://*/*\n// @grant GM_setValue")
        assertTrue(legacy.grants("GM_setValue"))
        assertTrue(legacy.grants("GM.setValue"))
        val modern = script("// @match *://*/*\n// @grant GM.setValue")
        assertTrue(modern.grants("GM_setValue"))
        assertTrue(modern.grants("GM.setValue"))
        // A grant that was not declared is still not granted, whichever spelling is asked about.
        assertFalse(legacy.grants("GM.deleteValue"))
        assertFalse(legacy.grants("GM.deleteValue".replace("GM.", "GM_")))
    }
}
