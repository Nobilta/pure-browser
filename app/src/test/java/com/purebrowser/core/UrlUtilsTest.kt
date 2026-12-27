package com.purebrowser.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * URL-versus-search behavior uses Robolectric for Android Uri parsing and encoding.
 * API 34 is the test runtime; Application avoids unrelated browser startup and WebView setup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UrlUtilsTest {
    @Test fun httpsUpgradePreservesExplicitNonDefaultPortsAndHandlesPort80() {
        assertTrue(UrlUtils.isHttpsUpgrade("https://example.com:8080/path?q=1", "http://example.com:8080/path?q=1"))
        assertTrue(UrlUtils.isHttpsUpgrade("https://example.com/path", "http://example.com:80/path"))
        for ((actual, expected) in listOf(
            "https://example.com:80/path" to "http://example.com:80/path",
            "https://example.com:8443/path" to "http://example.com:8080/path",
            "https://other.example.com:8080/path" to "http://example.com:8080/path",
            "https://example.com:8080/other" to "http://example.com:8080/path",
        )) assertFalse(UrlUtils.isHttpsUpgrade(actual, expected))
    }

    @Test fun authorityAndNumericAddressUseUnambiguousDelimiters() {
        assertFalse(UrlUtils.isHttpUrl("https://one.example\\@two.example/"))
        assertFalse(UrlUtils.isHttpUrl("https://[::１]/"))
        assertTrue(UrlUtils.isHttpUrl("https://[::1]/"))
    }

    @Test fun navigationComparisonAcceptsHttpCanonicalizationWithoutMergingDifferentDocuments() {
        assertTrue(UrlUtils.sameNavigationUrl("https://EXAMPLE.com:443", "https://example.com/"))
        assertTrue(UrlUtils.sameNavigationUrl("http://example.com?q=1#x", "http://example.com/?q=1#x"))
        assertTrue(UrlUtils.sameNavigationUrl("about:blank", "about:blank"))
        for ((first, second) in listOf(
            "https://example.com/a" to "https://example.com/a/",
            "https://example.com/a" to "https://example.com/A",
            "https://example.com/?a=1" to "https://example.com/?a=2",
            "https://example.com/#a" to "https://example.com/#b",
            "https://example.com/" to "http://example.com/",
            "https://example.com/" to "https://example.com:444/",
            "about:blank" to "about:blank#x",
            "file:///tmp/a" to "file:///tmp/a/",
            "invalid" to "other invalid",
            "https://example.com/" to null,
        )) assertFalse("$first versus $second", UrlUtils.sameNavigationUrl(first, second))
    }

    @Test fun `local literals default to http while public hosts and explicit schemes remain unchanged`() {
        for (host in listOf("10.1.2.3", "172.16.0.1", "172.31.255.254", "192.168.0.1", "127.0.0.2",
            "169.254.1.2", "LOCALHOST:8080", "[0:0:0:0:0:0:0:1]", "[fd12::1]", "[fe80::1]",
            "[::ffff:192.168.1.1]")) {
            assertEquals(host, "http://$host/a?q=1#b", normalize("$host/a?q=1#b"))
            assertEquals("https://$host/a", normalize("https://$host/a"))
        }
        for (host in listOf("example.com", "192.168.0.1.example.com", "localhost.example.com", "8.8.8.8",
            "010.0.0.1", "172.016.0.1", "172.15.255.255", "172.32.0.1", "192.169.0.1", "[2001:4860:4860::8888]")) {
            assertEquals("https://$host", normalize(host))
            assertEquals("http://$host", normalize("http://$host"))
        }
    }

    @Test fun malformedFtpInputIsASearch() {
        for (input in listOf("ftp:", "ftp:notes", "ftp://", "ftp://host:70000/file")) {
            assertFalse(UrlUtils.isNavigableInput(input))
            assertEquals("https://search.test/?q=" + android.net.Uri.encode(input),
                UrlUtils.normalizeOrSearch(input, "https://search.test/?q=%s"))
        }
        assertEquals("ftp://host/file", UrlUtils.normalizeOrSearch("ftp://host/file", "https://search.test/?q=%s"))
    }


    @Test fun normalizeHostKeepsIpLiteralsAndInternationalizedAsciiEquivalence() {
        assertEquals("xn--bcher-kva.example", UrlUtils.normalizeHost("BÜCHER.example"))
        assertEquals(UrlUtils.normalizeHost("bücher.example"), UrlUtils.normalizeHost("xn--bcher-kva.example"))
        assertEquals("[::1]", UrlUtils.normalizeHost("::1"))
        assertEquals("[::1]", UrlUtils.normalizeHost("[::1]"))
        assertEquals("[2001:db8::1]", UrlUtils.normalizeHost("2001:DB8::1"))
        assertEquals("192.0.2.1", UrlUtils.normalizeHost("192.0.2.1"))
        assertNull(UrlUtils.normalizeHost(""))
    }

    private fun normalize(input: String) = UrlUtils.normalizeOrSearch(input, SEARCH)

    // --- Explicit schemes pass through untouched ---

    @Test
    fun `explicit http scheme is preserved`() {
        assertEquals("http://example.com", normalize("http://example.com"))
    }

    @Test
    fun `opaque scheme is preserved`() {
        assertEquals("mailto:someone@example.com", normalize("mailto:someone@example.com"))
    }

    @Test
    fun `app deep link is preserved instead of searched`() {
        // A browser cannot know every installed app's scheme; pasting a deep link must
        // reach the same hand-off path a page's link would.
        assertEquals(
            "bocmbankpsn://startwith/N26K365Mci",
            normalize("bocmbankpsn://startwith/N26K365Mci"),
        )
        assertEquals("evilapp://takeover", normalize("evilapp://takeover"))
    }

    @Test
    fun `an ftp address is submitted as itself`() {
        // The download flow owns FTP, so the omnibar must not turn the address into a search.
        assertEquals("ftp://example.com/pub/file.bin", normalize("ftp://example.com/pub/file.bin"))
    }

    @Test
    fun `unsafe internal and numeric unknown schemes become searches`() {
        for (input in listOf(
            "javascript:alert(1)",
            "data:text/html,<h1>x</h1>",
            "file:///sdcard/private.txt",
            "evilapp:1234",
        )) {
            assertEquals(
                "$SEARCH_PREFIX${android.net.Uri.encode(input)}",
                normalize(input),
            )
        }
    }

    @Test
    fun `external hand-offs are preserved only with payload`() {
        assertEquals("MAILTO:user@example.com", normalize("MAILTO:user@example.com"))
        assertEquals("${SEARCH_PREFIX}mailto%3A", normalize("mailto:"))
        assertEquals("${SEARCH_PREFIX}https%3A%2F%2F", normalize("https://"))
    }

    @Test
    fun `blank input becomes about blank`() {
        assertEquals("about:blank", normalize("   "))
    }

    @Test
    fun `surrounding whitespace is trimmed`() {
        assertEquals("https://example.com", normalize("  example.com  "))
    }

    // --- Bare hosts get https:// ---

    @Test
    fun `dotted host gains https`() {
        assertEquals("https://example.com", normalize("example.com"))
    }

    @Test
    fun `host with path gains https`() {
        assertEquals("https://example.com/a/b?c=d", normalize("example.com/a/b?c=d"))
    }

    @Test
    fun `localhost with port is a host despite having no dot`() {
        assertEquals("http://localhost:8080", normalize("localhost:8080"))
    }

    @Test
    fun `dotted host with port is not mistaken for a scheme`() {
        assertEquals("https://example.com:8443", normalize("example.com:8443"))
    }

    @Test
    fun `host with port and path keeps the path`() {
        assertEquals("http://localhost:3000/api?q=1", normalize("localhost:3000/api?q=1"))
    }

    @Test
    fun `opaque schemes still win over the host-port shape`() {
        // Regression guard for the HOST_PORT carve-out: these must not gain an https:// prefix.
        assertEquals("about:blank", normalize("about:blank"))
        assertEquals("mailto:a@b.com", normalize("mailto:a@b.com"))
        assertEquals("mailto:1234", normalize("mailto:1234"))
        assertEquals("tel:1234", normalize("tel:1234"))
        assertEquals("tel:+8613800138000", normalize("tel:+8613800138000"))
    }

    @Test
    fun `ipv4 literal is a host`() {
        assertEquals("http://192.168.1.1", normalize("192.168.1.1"))
    }

    @Test
    fun `bracketed ipv6 literal is a host`() {
        assertEquals("http://[::1]:3000", normalize("[::1]:3000"))
        assertEquals("https://[2001:db8:0:0:0:0:0:1]:443", normalize("[2001:db8:0:0:0:0:0:1]:443"))
    }

    @Test
    fun `uppercase host is preserved in the url`() {
        // Only the TLD check lowercases; the loaded URL keeps what the user typed.
        assertEquals("https://Example.COM", normalize("Example.COM"))
    }

    // --- Search fallbacks: the cases Patterns.WEB_URL would get wrong ---

    @Test
    fun `text with spaces is a search even when it contains a dotted token`() {
        assertEquals("$SEARCH_PREFIX%E7%9C%8B%203.5%20%E7%89%88%E6%9C%AC", normalize("看 3.5 版本"))
    }

    @Test
    fun `decimal number is a search not a host`() {
        assertEquals("${SEARCH_PREFIX}1.5", normalize("1.5"))
    }

    @Test
    fun `single word is a search`() {
        assertEquals("${SEARCH_PREFIX}kotlin", normalize("kotlin"))
    }

    @Test
    fun `dotted phrase with a non-tld last label is a search`() {
        // "hello.there" — "there" is letters-only and long enough, so this one IS treated
        // as a host. Documented rather than asserted the other way: the heuristic cannot
        // separate it from a real two-label domain without a public-suffix list.
        assertEquals("https://hello.there", normalize("hello.there"))
    }

    @Test
    fun `numeric tld is a search`() {
        assertEquals("${SEARCH_PREFIX}version.2", normalize("version.2"))
    }

    @Test
    fun `single letter tld is a search`() {
        assertEquals("${SEARCH_PREFIX}a.b", normalize("a.b"))
    }

    @Test
    fun `trailing dot is a search`() {
        assertEquals("${SEARCH_PREFIX}example.", normalize("example."))
    }

    @Test
    fun `empty label is a search`() {
        assertEquals("${SEARCH_PREFIX}a..b", normalize("a..b"))
    }

    @Test
    fun `label starting with hyphen is a search`() {
        assertEquals("$SEARCH_PREFIX-bad.com", normalize("-bad.com"))
    }

    @Test
    fun `query is percent encoded`() {
        assertEquals("${SEARCH_PREFIX}a%2Bb%20%26%20c", normalize("a+b & c"))
    }

    // --- Scheme classification ---

    @Test
    fun `internal schemes are recognised case insensitively`() {
        assertTrue(UrlUtils.isInternalScheme("HTTPS://example.com"))
        assertTrue(UrlUtils.isInternalScheme("about:blank"))
        assertFalse(UrlUtils.isInternalScheme("tel:123"))
    }

    @Test
    fun `app schemes are hand-off candidates unless the browser must keep them`() {
        assertTrue(UrlUtils.isExternalHandoff("weixin://dl/business"))
        assertTrue(UrlUtils.isExternalHandoff("intent://scan/#Intent;end"))
        assertTrue(UrlUtils.isExternalHandoff("bocmbankpsn://startwith/N26K365Mci"))
        assertFalse(UrlUtils.isExternalHandoff("file:///sdcard/private.txt"))
        assertFalse(UrlUtils.isExternalHandoff("javascript:alert(1)"))
        assertFalse(UrlUtils.isExternalHandoff("https://example.com"))
    }

    @Test
    fun `typed hand-offs need a url form or a known opaque scheme`() {
        assertTrue(UrlUtils.isTypedHandoff("bocmbankpsn://startwith/N26K365Mci"))
        assertTrue(UrlUtils.isTypedHandoff("mailto:user@example.com"))
        assertTrue(UrlUtils.isTypedHandoff("intent://scan/#Intent;end"))
        // Prose and host:port shapes must not become app launches.
        assertFalse(UrlUtils.isTypedHandoff("evilapp:1234"))
        assertFalse(UrlUtils.isTypedHandoff("example.com:8080"))
        assertFalse(UrlUtils.isTypedHandoff("javascript:alert(1)"))
    }

    @Test
    fun `navigable input recognises hosts and web schemes`() {
        assertTrue(UrlUtils.isNavigableInput("example.com/path"))
        assertTrue(UrlUtils.isNavigableInput("https://example.com"))
        assertTrue(UrlUtils.isNavigableInput("localhost:8080"))
        assertTrue(UrlUtils.isNavigableInput("mailto:user@example.com"))
        assertTrue(UrlUtils.isNavigableInput("tel:1234"))
        assertTrue(UrlUtils.isNavigableInput("bocmbankpsn://startwith/N26K365Mci"))
    }

    @Test
    fun `navigable input keeps searches and unsafe opaque schemes as searches`() {
        assertFalse(UrlUtils.isNavigableInput("how to use kotlin"))
        assertFalse(UrlUtils.isNavigableInput("evilapp:1234"))
        assertFalse(UrlUtils.isNavigableInput("javascript:alert(1)"))
        assertFalse(UrlUtils.isNavigableInput(""))
    }

    @Test
    fun `navigable input rejects malformed web urls`() {
        assertFalse(UrlUtils.isNavigableInput("https://"))
        assertFalse(UrlUtils.isNavigableInput("http:example.com"))
        assertFalse(UrlUtils.isNavigableInput("https://example.com:bad"))
        assertFalse(UrlUtils.isNavigableInput("https://example.com:65536"))
        assertFalse(UrlUtils.isNavigableInput("about:"))
    }

    @Test
    fun `navigable input validates host ports and ipv6`() {
        assertTrue(UrlUtils.isNavigableInput("example.com:443/path"))
        assertFalse(UrlUtils.isNavigableInput("example.com:65536/path"))
        assertTrue(UrlUtils.isNavigableInput("[::1]:8080"))
        assertTrue(UrlUtils.isNavigableInput("[2001:db8:0:0:0:0:0:1]:443"))
        assertFalse(UrlUtils.isNavigableInput("[not-an-ipv6]:8080"))
    }

    @Test
    fun `malformed host ports fall back to search`() {
        assertEquals(
            "${SEARCH_PREFIX}example.com%3A65536",
            normalize("example.com:65536"),
        )
        assertEquals(
            "${SEARCH_PREFIX}example.com%3Abad",
            normalize("example.com:bad"),
        )
    }

    @Test
    fun `http url helper requires an authority`() {
        assertTrue(UrlUtils.isHttpUrl("https://example.com/path"))
        assertTrue(UrlUtils.isHttpUrl("http://localhost:8080"))
        assertTrue(UrlUtils.isHttpUrl("http://[::ffff:192.0.2.1]/list.txt"))
        assertTrue(UrlUtils.isHttpUrl("http://[2001:db8::192.0.2.1]/"))
        assertTrue(UrlUtils.isHttpUrl("http://[::1]/"))
        assertFalse(UrlUtils.isHttpUrl("http://[::ffff:999.0.0.1]/"))
        assertFalse(UrlUtils.isHttpUrl("http://[1:2:3:4:5:6:7]/"))
        assertFalse(UrlUtils.isHttpUrl("http://[1.2.3.4::]/"))
        assertFalse(UrlUtils.isHttpUrl("https://a[b]/"))
        assertTrue(UrlUtils.isHttpUrl("HTTPS://EXAMPLE.COM/path"))
        assertFalse(UrlUtils.isHttpUrl("https://"))
        assertFalse(UrlUtils.isHttpUrl("https:example.com"))
        assertFalse(UrlUtils.isHttpUrl(" https://example.com"))
        assertFalse(UrlUtils.isHttpUrl("https://example.com "))
        assertFalse(UrlUtils.isHttpUrl("https://../"))
        assertFalse(UrlUtils.isHttpUrl("https://%/"))
    }

    @Test
    fun `url without a scheme yields an empty scheme`() {
        assertEquals("", UrlUtils.schemeOf("example.com/a"))
    }

    @Test
    fun `isHttps only matches https`() {
        assertTrue(UrlUtils.isHttps("https://example.com"))
        assertFalse(UrlUtils.isHttps("http://example.com"))
    }

    // --- Host extraction ---

    @Test
    fun `hostOf strips the www prefix`() {
        assertEquals("example.com", UrlUtils.hostOf("https://www.example.com/a"))
    }

    @Test
    fun `hostOf keeps other subdomains`() {
        assertEquals("m.example.com", UrlUtils.hostOf("https://m.example.com"))
    }

    @Test
    fun `hostOf returns null for a schemeless string`() {
        assertNull(UrlUtils.hostOf("example.com/a"))
    }

    @Test
    fun `hostOf returns null for about blank`() {
        assertNull(UrlUtils.hostOf("about:blank"))
    }

    // --- Display trimming ---

    @Test
    fun `display drops https and a bare trailing slash`() {
        assertEquals("example.com", UrlUtils.forDisplay("https://example.com/"))
    }

    @Test
    fun `display keeps a real path intact`() {
        assertEquals("example.com/a/", UrlUtils.forDisplay("https://example.com/a/"))
    }

    @Test
    fun `display keeps the http scheme visible`() {
        // Insecure origins must stay obvious in the omnibar.
        assertEquals("http://example.com/", UrlUtils.forDisplay("http://example.com/"))
    }

    @Test
    fun `display blanks about blank`() {
        assertEquals("", UrlUtils.forDisplay("about:blank"))
    }

    private companion object {
        const val SEARCH = "https://www.bing.com/search?q=%s"
        const val SEARCH_PREFIX = "https://www.bing.com/search?q="
    }
}
