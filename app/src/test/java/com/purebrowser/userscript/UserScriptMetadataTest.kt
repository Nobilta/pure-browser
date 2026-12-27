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
        val value = script("// @match https://example.com/*\n// @grant GM_webRequest\n// @resource icon https://site.test/i.png")
        assertFalse(value.supported)
        assertTrue(value.unsupported.contains("@grant GM_webRequest"))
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

    @Test fun missingMatchesUnsafeRegexIncludesAndMalformedPatternsAreExplicit() {
        assertFalse(script("// @grant none").supported)
        assertFalse(script("// @include /(a+)+$/").supported)
        assertFalse(script("// @include /(a|aa)+/").supported)
        assertFalse(script("// @include /.*.*.*.*.*.*.*!$/").supported)
        assertFalse(script("// @include /a+a+a+a+a+b/").supported)
        assertFalse(script("// @include /" + "(a|a)".repeat(10) + "!/").supported)
        assertFalse(script("// @include /" + "a?".repeat(40) + "!/").supported)
        assertFalse(script("// @include /.+a.+a.+!/").supported)
        assertFalse(script("// @include /((((a|a)?a|a)?a|a)?)/").supported)
        assertFalse(script("// @include /(?=foo)bar/").supported)
        assertFalse(script("// @include /(foo)\\1/").supported)
        assertFalse(script("// @include /unclosed").supported)
        assertFalse(script("// @match https://*example.com/*").supported)
        assertFalse(script("// @match https://example.com").supported)
        assertFalse(script("// @match http://localhost:0/*").supported)
        assertFalse(script("// @match http://localhost:70000/*").supported)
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
        assertFalse(script("// @match *://*/*\n// @run-at context-menu").supported)
        assertTrue(script("// @match *://*/*\n// @run-at document-body").supported)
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

    @Test fun matchSupportsExplicitAndWildcardPorts() {
        val fixedPort = script("// @match http://localhost:8080/app*")
        assertTrue(fixedPort.supported)
        assertTrue(fixedPort.matchesUrl("http://localhost:8080/app/home"))
        assertFalse(fixedPort.matchesUrl("http://localhost:9090/app/home"))
        assertFalse(fixedPort.matchesUrl("http://localhost/app/home"))

        val anyPort = script("// @match http://localhost:*/app*")
        assertTrue(anyPort.supported)
        assertTrue(anyPort.matchesUrl("http://localhost:8080/app/home"))
        assertTrue(anyPort.matchesUrl("http://localhost/app/home"))
    }

    @Test fun magicTldAndSafeLinearRegexIncludesWorkAndRejectSpoofing() {
        val tld = script("// @include https://www.google.tld/search*\n// @exclude /secret=[0-9]+/i")
        assertTrue(tld.supported)
        assertTrue(tld.matchesUrl("https://www.google.com/search?q=pure"))
        assertTrue(tld.matchesUrl("https://www.google.co.jp/search?q=pure"))
        assertFalse(tld.matchesUrl("https://www.google.com.evil.net/search?q=pure"))
        assertFalse(tld.matchesUrl("https://www.google.com/search?SECRET=123"))

        // .tld spoofing vectors: suffix wildcard, path spoof, userinfo spoof, and literal .tld path.
        val suffixWildcard = script("// @include https://google.tld*")
        assertFalse(suffixWildcard.matchesUrl("https://google.com.evil.com/"))
        val pathSpoof = script("// @include https://*.google.tld/*")
        assertFalse(pathSpoof.matchesUrl("https://evil.com/x/.google.com/"))
        val portWildcard = script("// @include https://google.tld:*/*")
        assertFalse(portWildcard.matchesUrl("https://google.com:443@evil.com/pwn"))
        val literalPath = script("// @include https://example.com/file.tld")
        assertTrue(literalPath.matchesUrl("https://example.com/file.tld"))
        // Trailing root dot must still match .tld (so @exclude cannot be bypassed via google.com.).
        assertTrue(tld.matchesUrl("https://www.google.com./search?q=pure"))

        val regex = script("// @include /^https?:\\/\\/(?:www\\.|m\\.)?example\\.com\\/(article|post)\\/[0-9]+/i")
        assertTrue(regex.supported)
        assertTrue(regex.matchesUrl("https://m.example.com/ARTICLE/42"))
        assertTrue(regex.matchesUrl("http://example.com/post/7"))
        assertFalse(regex.matchesUrl("https://other.example.com/article/42"))

        // Bounded-repeat ReDoS patterns (e.g. 33^4 or unbounded * 33^3) and \Q...\E escapes must be rejected.
        assertFalse(script("// @include /a{0,32}a{0,32}a{0,32}a{0,32}z/").supported)
        assertFalse(script("// @include /.*a{0,32}a{0,32}a{0,32}z/").supported)
        assertFalse(script("// @include /\\Q[\\E(a+)+\\Q]\\E/").supported)
        // Realistic URL regexes with bounded ranges stay accepted.
        val boundedOk = script("// @include /^https?:\\/\\/(?:www\\.)?example\\.com\\/items\\/[0-9]{1,4}$/")
        assertTrue(boundedOk.supported)
        assertTrue(boundedOk.matchesUrl("https://www.example.com/items/1234"))
    }

    @Test fun newV12GrantsRequireAppropriateBridgeAndCapsAre24() {
        val download = script("// @match *://*/*\n// @grant GM_download\n// @grant GM.notification\n// @grant window.close\n// @grant window.focus")
        assertTrue(download.supported)
        assertTrue(download.needsBridge)
        assertTrue(download.needsModernBridge)
        assertTrue(download.grants("GM.download"))
        assertTrue(download.grants("GM_notification"))
        assertTrue(download.grants("window.close"))
        assertTrue(download.grants("window.focus"))

        val urlChange = script("// @match *://*/*\n// @grant window.onurlchange")
        assertTrue(urlChange.supported)
        assertFalse(urlChange.needsBridge)
        assertFalse(urlChange.needsModernBridge)

        val twentyFourRequires = (1..24).joinToString("\n") { "// @require https://cdn.test/lib$it.js" }
        assertTrue(script("// @match *://*/*\n$twentyFourRequires").supported)
        val twentyFiveRequires = (1..25).joinToString("\n") { "// @require https://cdn.test/lib$it.js" }
        assertFalse(script("// @match *://*/*\n$twentyFiveRequires").supported)
    }

    @Test fun omittedGrantInfersOnlyLowPrivilegeApisAndIgnoresComments() {
        val plain = UserScriptMetadata.parse(
            "// ==UserScript==\n// @name Legacy\n// @match https://example.com/*\n// ==/UserScript==\n" +
                "// GM_setValue('ignored_in_comment', 1)\n" +
                "const label = \"GM_deleteValue\";\n" +
                "const re = /\\/*$/; const httpRe = /^https?:\\/\\//;\n" +
                "if (cond) /it's/.test(label);\n" +
                "const nested = `outer \${`don't`} \${GM_getValue('k')}`;\n" +
                "GM_addStyle('.ad{display:none}'); GM_xmlhttpRequest({}); GM_download({});",
        )
        assertTrue(plain.supported)
        assertTrue(plain.grants("GM_addStyle"))
        assertTrue(plain.grants("GM_getValue"))
        assertFalse("Comment-only reference must not be inferred", plain.grants("GM_setValue"))
        assertFalse("String-literal reference must not be inferred", plain.grants("GM_deleteValue"))
        assertFalse("High-privilege GM_xmlhttpRequest must never be auto-granted", plain.grants("GM_xmlhttpRequest"))
        assertFalse("High-privilege GM_download must never be auto-granted", plain.grants("GM_download"))

        val explicitNone = UserScriptMetadata.parse(
            "// ==UserScript==\n// @name ExplicitNone\n// @match https://example.com/*\n// @grant none\n// ==/UserScript==\n" +
                "GM_addStyle('.ad{display:none}');",
        )
        assertEquals(listOf("none"), explicitNone.grants)
        assertFalse(explicitNone.grants("GM_addStyle"))

        val edgeLexer = UserScriptMetadata.parse(
            "// ==UserScript==\n// @name EdgeLexer\n// @match https://example.com/*\n// ==/UserScript==\n" +
                "const r = i++ / n; /*\nGM_setValue('k', 'v');\n*/\n" +
                "const r2 = i++ / 2; GM_listValues(); const s = j / 2;\n" +
                "{ init(); } /'/.test(s); GM_getValue('ok');\r" +
                "// bare cr comment\rGM_addStyle('.a{}');",
        )
        assertTrue(edgeLexer.supported)
        assertFalse("Commented GM_setValue after postfix i++/n must stay ignored", edgeLexer.grants("GM_setValue"))
        assertTrue("GM_listValues after postfix i++/2 must be detected", edgeLexer.grants("GM_listValues"))
        assertTrue("GM_getValue after block-ending regex /'/ must be detected", edgeLexer.grants("GM_getValue"))
        assertTrue("GM_addStyle after bare CR line comment must be detected", edgeLexer.grants("GM_addStyle"))

        val fakeClosingMarker = UserScriptMetadata.parse(
            "// ==UserScript==\n// @name FakeEnd\n// @description ends at // ==/UserScript== GM_addStyle\n" +
                "// @match https://example.com/*\n// ==/UserScript==\nconsole.log('hi');",
        )
        assertTrue(fakeClosingMarker.supported)
        assertFalse(
            "Header text containing '// ==/UserScript==' must not trigger implicit grants",
            fakeClosingMarker.grants("GM_addStyle"),
        )
    }
}
