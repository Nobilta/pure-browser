package com.purebrowser.security

import android.app.Application
import com.purebrowser.media.MediaRequestAccess
import com.purebrowser.tabs.MediaNavigation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CertificateWarningsIdnTest {
    private val unicode = "https://bücher.example/"
    private val ascii = "https://xn--bcher-kva.example/"
    private val unicodeSub = "https://media.bücher.example:444/file"
    private val asciiSub = "https://media.xn--bcher-kva.example:444/file"

    @Test fun mediaOriginIsTheSameForUnicodeAndAsciiHosts() {
        assertEquals("https://xn--bcher-kva.example/", MediaNavigation.origin(unicode))
        assertEquals(MediaNavigation.origin(unicode), MediaNavigation.origin(ascii))
        assertEquals("https://xn--bcher-kva.example:8443/",
            MediaNavigation.origin("https://BÜCHER.example:8443/page"))
        assertEquals("http://xn--bcher-kva.example/", MediaNavigation.origin("http://bücher.example:80/"))
        assertEquals("https://xn--bcher-kva.example/", MediaNavigation.origin("https://bücher.example:443/"))
        assertEquals("https://[::1]:8443/", MediaNavigation.origin("https://[::1]:8443/"))
        assertEquals("", MediaNavigation.origin("file:///tmp/page"))
    }

    @Test fun exactCertificateMatchingNormalizesInternationalizedHosts() {
        for ((candidate, site) in listOf(
            "https://bücher.example:443" to unicode,
            "https://bücher.example:443" to ascii,
            "https://xn--bcher-kva.example:443" to unicode,
            "https://xn--bcher-kva.example:443" to ascii,
        )) {
            assertTrue("$candidate vs $site", CertificateWarnings.affects(candidate, site, includeSubdomains = false))
        }
        assertFalse(CertificateWarnings.affects("https://bücher.example:443", "https://bücher.example:8443", false))
        assertFalse(CertificateWarnings.affects("https://bücher.example:443", "http://bücher.example", false))
        assertFalse(CertificateWarnings.affects("https://bücher.example:443", "https://other.example", false))
    }

    @Test fun subdomainCleanupNormalizesInternationalizedHostsAndKeepsOtherSites() {
        for ((candidate, site) in listOf(
            "https://media.bücher.example:444" to "https://bücher.example",
            "https://media.bücher.example:444" to ascii,
            "https://media.xn--bcher-kva.example:444" to unicode,
            "https://media.xn--bcher-kva.example:444" to ascii,
        )) {
            assertTrue("$candidate vs $site", CertificateWarnings.affects(candidate, site, includeSubdomains = true))
        }
        assertFalse(CertificateWarnings.affects("https://media.bücher.example:444", "https://other.example", true))
    }

    @Test fun storedWarningsAndClearSiteAgreeAcrossUnicodeAndAscii() {
        val warnings = CertificateWarnings()
        warnings.remember(unicodeSub, listOf(android.net.http.SslError.SSL_UNTRUSTED))
        warnings.remember("https://other.test/")
        assertTrue(warnings.contains(asciiSub))
        assertEquals(listOf(android.net.http.SslError.SSL_UNTRUSTED), warnings.errors("https://media.bücher.example:444/other"))
        assertFalse(warnings.contains(unicode))
        // Exact clear on the default port does not remove the :444 origin.
        warnings.clearSite(ascii, includeSubdomains = false)
        assertTrue(warnings.contains(asciiSub))
        warnings.clearSite(ascii, includeSubdomains = true)
        assertFalse(warnings.contains(unicodeSub))
        assertFalse(warnings.contains(asciiSub))
        assertTrue(warnings.contains("https://other.test/"))

        val reverse = CertificateWarnings()
        reverse.remember(asciiSub)
        assertTrue(reverse.contains(unicodeSub))
        reverse.clearSite(unicodeSub, includeSubdomains = false)
        assertFalse(reverse.contains(asciiSub))
    }

    @Test fun mediaCredentialsAndCertificatesClearByInternationalizedSite() {
        val approved = javaClass.getResourceAsStream("/media/approved.pem")!!.use {
            java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it) as java.security.cert.X509Certificate
        }
        val session = MediaRequestAccess.Session()
        session.approveCertificate(unicodeSub, approved)
        session.rememberLogin(asciiSub, "realm", "name", "password")
        session.approveCertificate("https://other.test/file", approved)
        session.rememberLogin("https://other.test/file", "realm", "name", "password")
        assertTrue(session.acceptsCertificate(asciiSub, approved))
        assertNotNull(session.basic(unicodeSub, "realm", false))
        session.clearSite("https://example.com", includeSubdomains = true)
        assertTrue(session.acceptsCertificate(unicodeSub, approved))
        session.clearSite(ascii, includeSubdomains = true)
        assertFalse(session.acceptsCertificate(unicodeSub, approved))
        assertFalse(session.acceptsCertificate(asciiSub, approved))
        assertNull(session.basic(unicodeSub, "realm", false))
        assertNull(session.basic(asciiSub, "realm", false))
        assertTrue(session.acceptsCertificate("https://other.test/file", approved))
        assertNotNull(session.basic("https://other.test/file", "realm", false))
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
