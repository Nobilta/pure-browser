package com.purebrowser.download

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExternalDownloaderIntentBuilderTest {
    private val url = "https://example.com/files/archive.zip"
    private val baseParams = ExternalDownloadParams(
        url = url,
        filename = "archive.zip",
        mimeType = "application/zip",
        referer = "https://example.com/page",
        userAgent = "Mozilla/5.0 Test",
        cookieHeader = "sid=secret123",
    )

    @Test
    fun `AUTO returns VIEW then SEND and protocol overrides return single matching intent`() {
        val auto = ExternalDownloaderIntentBuilder.buildLaunchIntents(
            baseParams,
            ExternalDownloadConfig(mode = ExternalDownloaderMode.SPECIFIC_APP, packageName = "com.dv.adm"),
            "Choose",
        )
        assertEquals(2, auto.size)
        assertEquals(Intent.ACTION_VIEW, auto[0].action)
        assertEquals(Intent.ACTION_SEND, auto[1].action)

        val viewOnly = ExternalDownloaderIntentBuilder.buildLaunchIntents(
            baseParams,
            ExternalDownloadConfig(mode = ExternalDownloaderMode.SPECIFIC_APP, packageName = "com.dv.adm", protocol = ExternalLaunchProtocol.VIEW),
            "Choose",
        )
        assertEquals(1, viewOnly.size)
        assertEquals(Intent.ACTION_VIEW, viewOnly[0].action)
        assertEquals(Uri.parse(url), viewOnly[0].data)
        assertNull(viewOnly[0].type)
        assertFalse(viewOnly[0].categories?.contains(Intent.CATEGORY_BROWSABLE) ?: false)

        val sendOnly = ExternalDownloaderIntentBuilder.buildLaunchIntents(
            baseParams,
            ExternalDownloadConfig(protocol = ExternalLaunchProtocol.SEND),
            "Choose",
        )
        assertEquals(1, sendOnly.size)
        assertEquals(Intent.ACTION_SEND, sendOnly[0].action)
        assertEquals("text/plain", sendOnly[0].type)
        assertEquals(url, sendOnly[0].getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun `CHOOSER offers VIEW without MIME then SEND and neither inherits a package cookie grant`() {
        val octet = baseParams.copy(mimeType = "application/octet-stream")
        val view = ExternalDownloaderIntentBuilder.buildViewIntent(octet, ExternalDownloadConfig())
        assertNull(view.type)
        assertEquals(Uri.parse(url), view.data)

        val chooser = ExternalDownloaderIntentBuilder.buildLaunchIntents(
            baseParams,
            ExternalDownloadConfig(mode = ExternalDownloaderMode.CHOOSER, packageName = "com.dv.adm", passCookies = true),
            "Open with",
        )
        assertEquals(1, chooser.size)
        assertEquals(Intent.ACTION_CHOOSER, chooser[0].action)
        @Suppress("DEPRECATION")
        val inner = chooser[0].getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(inner)
        assertEquals(Intent.ACTION_VIEW, inner!!.action)
        assertEquals(Uri.parse(url), inner.data)
        val alternates = androidx.core.content.IntentCompat.getParcelableArrayExtra(
            chooser.single(), Intent.EXTRA_ALTERNATE_INTENTS, Intent::class.java,
        )
        val send = alternates!!.single() as Intent
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals(url, send.getStringExtra(Intent.EXTRA_TEXT))
        for (target in listOf(inner, send)) {
            assertNull(target.`package`)
            assertNull(target.getStringExtra("extra_cookies"))
            assertFalse(target.getStringArrayExtra("headers")!!.contains("Cookie"))
        }
    }

    @Test
    fun `SPECIFIC_APP targeting and candidate sorting work as specified`() {
        val specific = ExternalDownloadConfig(
            mode = ExternalDownloaderMode.SPECIFIC_APP,
            packageName = "org.freedownloadmanager.fdm",
            activityName = "org.freedownloadmanager.fdm.MainActivity",
        )
        val explicit = ExternalDownloaderIntentBuilder.buildViewIntent(baseParams, specific)
        assertEquals(ComponentName("org.freedownloadmanager.fdm", "org.freedownloadmanager.fdm.MainActivity"), explicit.component)

        val pkgOnly = ExternalDownloaderIntentBuilder.buildViewIntent(
            baseParams,
            specific.copy(activityName = ""),
        )
        assertEquals("org.freedownloadmanager.fdm", pkgOnly.`package`)
        assertNull(pkgOnly.component)

        val candidates = listOf(
            ExternalAppCandidate("zzz.unknown", label = "Zulu Downloader"),
            ExternalAppCandidate("org.freedownloadmanager.fdm", label = "Free Download Manager"),
            ExternalAppCandidate("com.dv.adm", label = "ADM"),
            ExternalAppCandidate("aaa.unknown", label = "alpha loader"),
            ExternalAppCandidate("idm.internet.download.manager", label = "1DM"),
            ExternalAppCandidate("com.dv.adm", label = "ADM duplicate"),
            ExternalAppCandidate("zzz.unknown", activityName = "zzz.unknown.Second", label = "Zulu Second"),
        )
        val sorted = ExternalDownloaderIntentBuilder.sortCandidates(candidates)
        assertEquals(
            listOf("com.dv.adm", "idm.internet.download.manager", "org.freedownloadmanager.fdm"),
            sorted.take(3).map { it.packageName },
        )
        assertEquals(listOf("alpha loader", "Zulu Downloader", "Zulu Second"), sorted.drop(3).map { it.displayLabel })
        assertEquals(6, sorted.size)
        assertTrue(ExternalDownloaderIntentBuilder.popularRank("com.dv.adm") < ExternalDownloaderIntentBuilder.popularRank("org.freedownloadmanager.fdm"))
        assertEquals(Int.MAX_VALUE, ExternalDownloaderIntentBuilder.popularRank("zzz.unknown"))
        assertEquals("com.x", ExternalAppCandidate("com.x", label = "").displayLabel)
    }

    @Test
    fun `filename is sanitized and extras respect passHeaders passCookies and incognito`() {
        val traversal = baseParams.copy(filename = "../../evil\\name.zip")
        val adm = ExternalDownloadConfig(
            mode = ExternalDownloaderMode.SPECIFIC_APP, packageName = "com.dv.adm", passCookies = true,
        )
        val allOn = ExternalDownloaderIntentBuilder.buildViewIntent(
            traversal,
            adm,
        )
        assertEquals("name.zip", allOn.getStringExtra("com.android.extra.filename"))
        assertEquals("name.zip", allOn.getStringExtra("extra_filename"))
        assertEquals("name.zip", allOn.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals("https://example.com/page", allOn.getStringExtra("extra_referer"))
        assertEquals("Mozilla/5.0 Test", allOn.getStringExtra("extra_useragent"))
        assertEquals("sid=secret123", allOn.getStringExtra("extra_cookies"))
        // ADM and 1DM accept alternating names and values, not a CRLF string.
        val expected = listOf("Referer", "https://example.com/page", "User-Agent", "Mozilla/5.0 Test", "Cookie", "sid=secret123")
        assertEquals(expected, allOn.getStringArrayExtra("headers")!!.toList())
        val redacted = ExternalDownloaderIntentBuilder.buildViewIntent(
            baseParams.copy(referer = "https://user:pass@example.com/a@b"), adm)
        assertEquals("https://example.com/a@b", redacted.getStringExtra("extra_referer"))
        assertFalse(redacted.getStringArrayExtra("headers")!!.any { "user:pass" in it })
        val sent = ExternalDownloaderIntentBuilder.buildSendIntent(baseParams, adm.copy(packageName = "com.dv.adm.pay"))
        assertEquals(expected, sent.getStringArrayExtra("headers")!!.toList())

        val noHeaders = ExternalDownloaderIntentBuilder.buildViewIntent(
            baseParams,
            adm.copy(passHeaders = false),
        )
        assertNull(noHeaders.getStringExtra("extra_referer"))
        assertNull(noHeaders.getStringExtra("extra_useragent"))
        assertNull(noHeaders.getStringExtra("extra_cookies"))
        assertFalse(noHeaders.hasExtra("headers"))
        assertEquals("archive.zip", noHeaders.getStringExtra("extra_filename"))

        val noCookie = ExternalDownloaderIntentBuilder.buildViewIntent(
            baseParams,
            adm.copy(passCookies = false),
        )
        assertNull(noCookie.getStringExtra("extra_cookies"))
        assertFalse(noCookie.getStringArrayExtra("headers")!!.contains("Cookie"))
        assertNotNull(noCookie.getStringExtra("extra_referer"))

        val incognito = ExternalDownloaderIntentBuilder.buildViewIntent(
            baseParams.copy(isIncognito = true),
            adm,
        )
        assertNull(incognito.getStringExtra("extra_cookies"))
        assertNull(incognito.getStringExtra("extra_referer"))
        assertEquals(listOf("User-Agent", "Mozilla/5.0 Test"), incognito.getStringArrayExtra("headers")!!.toList())
    }

    @Test
    fun unrepresentableSourceOriginOmitsBothRefererFormats() {
        val source = "https://" + "a".repeat(64) + ".example/path"
        assertEquals("", com.purebrowser.tabs.MediaNavigation.create(url, source)?.referer)
        val config = ExternalDownloadConfig(mode = ExternalDownloaderMode.SPECIFIC_APP, packageName = "com.example.receiver")
        for (intent in ExternalDownloaderIntentBuilder.buildLaunchIntents(baseParams.copy(referer = source), config, "Open")) {
            assertFalse(intent.hasExtra("extra_referer"))
            assertEquals(listOf("User-Agent", baseParams.userAgent), intent.getStringArrayExtra("headers")!!.toList())
        }
    }

    @Test
    fun externalHeadersFollowTheDestinationAndNamesUseTheSameRulesAsLocalFiles() {
        val config = ExternalDownloadConfig(mode = ExternalDownloaderMode.SPECIFIC_APP, packageName = "com.example.receiver", passCookies = true)
        val from = "https://example.com/account?tab=2#details"
        fun intent(target: String, name: String = "..") = ExternalDownloaderIntentBuilder.buildViewIntent(
            baseParams.copy(url = target, referer = from, filename = name), config,
        )
        assertEquals("https://example.com/account?tab=2", intent(url).getStringExtra("extra_referer"))
        assertEquals("https://example.com/", intent("https://other.example/file").getStringExtra("extra_referer"))
        assertNull(intent("http://example.com/file").getStringExtra("extra_referer"))
        val ftp = intent("ftp://example.com/file", "a\u202Eb.txt")
        for (field in listOf("extra_referer", "extra_useragent", "extra_cookies", "headers")) assertFalse(ftp.hasExtra(field))
        assertEquals("a_b.txt", ftp.getStringExtra("extra_filename"))
        assertEquals("download", intent(url).getStringExtra("extra_filename"))
    }

    @Test
    fun `scheme safety only allows http https ftp case-insensitively`() {
        val unsafe = listOf(
            "ftp://user:pass@example.com/a",
            "https://name@example.com/a",
            "file:///sdcard/a.zip",
            "content://media/external/file/1",
            "intent://example.com/a#Intent;end",
            "blob:https://example.com/uuid",
            "data:application/zip;base64,AAAA",
            "javascript:alert(1)",
            "magnet:?xt=urn:btih:abc",
            "not-a-url",
            "",
        )
        for (bad in unsafe) {
            assertFalse("Expected unsafe: $bad", ExternalDownloaderIntentBuilder.isSafeExternalScheme(bad))
            val params = baseParams.copy(url = bad)
            assertNotNull(ExternalDownloaderIntentBuilder.automaticFallbackReason(params, ExternalDownloadConfig()))
            assertFalse(ExternalDownloaderIntentBuilder.isAllowedForExplicitUserExternal(params))
        }

        for (good in listOf("http://example.com/a", "https://example.com/a", "ftp://example.com/a", "HTTPS://EXAMPLE.COM/A", "Ftp://example.com/a", "ftp://example.com/a@b")) {
            assertTrue("Expected safe: $good", ExternalDownloaderIntentBuilder.isSafeExternalScheme(good))
            assertNull(ExternalDownloaderIntentBuilder.automaticFallbackReason(baseParams.copy(url = good), ExternalDownloadConfig()))
        }
    }

    @Test
    fun `fallback matrix matches automatic and explicit external policy`() {
        val incognitoSkip = ExternalDownloadConfig(skipConfirmDialog = true, passCookies = true)

        // Page file always falls back (automatic and explicit), regardless of incognito/skip.
        val pageFile = baseParams.copy(hasPageFile = true, url = "https://example.com/blob-page")
        assertEquals(ExternalFallbackReason.PAGE_FILE, ExternalDownloaderIntentBuilder.automaticFallbackReason(pageFile, incognitoSkip))
        assertEquals(ExternalFallbackReason.PAGE_FILE, ExternalDownloaderIntentBuilder.explicitFallbackReason(pageFile))
        assertFalse(ExternalDownloaderIntentBuilder.isAllowedForExplicitUserExternal(pageFile, incognitoSkip))

        // Inline response falls back for automatic, allowed for explicit user override.
        val inline = baseParams.copy(hasInlineResponse = true)
        assertEquals(ExternalFallbackReason.INLINE_RESPONSE, ExternalDownloaderIntentBuilder.automaticFallbackReason(inline, ExternalDownloadConfig()))
        assertTrue(ExternalDownloaderIntentBuilder.shouldAutoFallback(ExternalDownloadConfig(), inline))
        assertNull(ExternalDownloaderIntentBuilder.explicitFallbackReason(inline))
        assertTrue(ExternalDownloaderIntentBuilder.isAllowedForExplicitUserExternal(inline, incognitoSkip))

        // Incognito + skipConfirmDialog never direct-launches silently, but dialog confirmation works.
        val incognito = baseParams.copy(isIncognito = true)
        assertEquals(ExternalFallbackReason.INCOGNITO_DIRECT, ExternalDownloaderIntentBuilder.automaticFallbackReason(incognito, incognitoSkip))
        assertNull(ExternalDownloaderIntentBuilder.automaticFallbackReason(incognito, incognitoSkip.copy(skipConfirmDialog = false)))
        assertTrue(ExternalDownloaderIntentBuilder.isAllowedForExplicitUserExternal(incognito, incognitoSkip))

        // Unsafe scheme blocked for both automatic and explicit even when inline response is false.
        val unsafeInline = baseParams.copy(url = "content://foo/bar", hasInlineResponse = true)
        assertEquals(ExternalFallbackReason.UNSAFE_SCHEME, ExternalDownloaderIntentBuilder.automaticFallbackReason(unsafeInline, ExternalDownloadConfig()))
        assertFalse(ExternalDownloaderIntentBuilder.isAllowedForExplicitUserExternal(unsafeInline))
    }
}
