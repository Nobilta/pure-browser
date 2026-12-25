package com.purebrowser.security

import android.app.Application
import android.webkit.SslErrorHandler
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [CertificateChallengeTest.HandlerShadow::class])
class CertificateChallengeTest {
    @org.robolectric.annotation.Implements(SslErrorHandler::class)
    class HandlerShadow {
        var cancelled = 0
        @org.robolectric.annotation.Implementation fun cancel() { cancelled++ }
    }
    private fun handler(): SslErrorHandler = org.robolectric.util.ReflectionHelpers.newInstance(SslErrorHandler::class.java)
    private fun cancellations(handler: SslErrorHandler): Int = org.robolectric.shadow.api.Shadow.extract<HandlerShadow>(handler).cancelled

    @Test fun warningReasonsFollowTheOriginAndItsClearBoundary() {
        val warnings = CertificateWarnings()
        val reasons = listOf(android.net.http.SslError.SSL_UNTRUSTED, android.net.http.SslError.SSL_IDMISMATCH)
        warnings.remember("https://example.test/one", reasons)
        warnings.remember("https://example.test/two")
        assertEquals(reasons, warnings.errors("https://example.test/three"))
        assertTrue(warnings.errors("https://example.test:8443/").isEmpty())
        warnings.clearSite("https://example.test/", false)
        assertFalse(warnings.contains("https://example.test/"))
        assertTrue(warnings.errors("https://example.test/").isEmpty())
    }

    @Test fun warningAndCleanupIgnoreRawQueryCharactersOutsideTheOrigin() {
        val warnings = CertificateWarnings()
        for (origin in listOf("https://example.test", "https://[::1]:8443")) {
            val url = "$origin/path?q={raw|value}"
            warnings.remember(url)
            assertTrue(warnings.contains("$origin/another"))
            warnings.clearSite(url, false)
            assertFalse(warnings.contains("$origin/"))
        }
    }

    @Test fun replacingAndCancellingAChallengeInvalidatesCapturedCallbacks() {
        val owner = CertificateChallenge()
        val first = handler()
        owner.request(first, "https://first.test/", null)
        val stale = requireNotNull(owner.pending)
        val second = handler()
        owner.request(second, "https://second.test/", null)
        assertEquals(1, cancellations(first))
        assertNull(owner.take(stale))
        owner.cancel(stale)
        assertEquals(0, cancellations(second))
        val current = requireNotNull(owner.pending)
        assertSame(current, owner.take(current))
        assertNull(owner.take(current))
        owner.request(second, "https://second.test/next", null)
        val abandoned = requireNotNull(owner.pending)
        owner.cancel()
        assertNull(owner.take(abandoned))
        assertEquals(1, cancellations(second))
    }

    @Test fun siteCleanupKeepsOtherOriginsAndPrivateDecisionsIndependent() {
        val normal = CertificateWarnings()
        val private = CertificateWarnings()
        normal.remember("https://a.example.com:444/media")
        normal.remember("https://other.test/")
        private.remember("https://a.example.com:444/media")
        normal.clearSite("https://example.com", includeSubdomains = true)
        assertFalse(normal.contains("https://a.example.com:444/"))
        assertTrue(normal.contains("https://other.test/"))
        assertTrue(private.contains("https://a.example.com:444/"))
        private.clearSite("https://a.example.com", includeSubdomains = false)
        assertTrue(private.contains("https://a.example.com:444/"))
        private.clearSite("https://a.example.com:444", includeSubdomains = false)
        assertFalse(private.contains("https://a.example.com:444/"))
        assertTrue(normal.contains("https://other.test/"))
    }
}
