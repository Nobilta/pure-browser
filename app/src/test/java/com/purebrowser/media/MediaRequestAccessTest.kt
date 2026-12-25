package com.purebrowser.media

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaRequestAccessTest {
    @Test fun certificateApprovalRequiresTheExactCertificateAndOriginAndIsClearedWithTheSession() {
        fun certificate(name: String) = javaClass.getResourceAsStream("/media/$name.pem")!!.use {
            java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it) as java.security.cert.X509Certificate
        }
        val approved = certificate("approved")
        val session = MediaRequestAccess.Session()
        val url = "https://media.test/video.mp4"
        assertFalse(session.acceptsCertificate(url, approved))
        session.approveCertificate(url, approved)
        assertTrue(session.acceptsCertificate("https://media.test:443/next.mp4", certificate("approved")))
        assertFalse(session.acceptsCertificate(url, certificate("replacement")))
        assertFalse(session.acceptsCertificate("https://other.test/video.mp4", approved))
        assertFalse(session.acceptsCertificate("https://media.test:444/video.mp4", approved))
        assertFalse(session.acceptsCertificate("http://media.test/video.mp4", approved))
        session.clear()
        assertFalse(session.acceptsCertificate(url, approved))
    }

    @Test fun clearSiteRevokesOnlyMatchingCertificatesAndCredentials() {
        val approved = javaClass.getResourceAsStream("/media/approved.pem")!!.use {
            java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it) as java.security.cert.X509Certificate
        }
        val session = MediaRequestAccess.Session()
        for (url in listOf("https://media.example.com:444/file", "https://other.test/file")) {
            session.approveCertificate(url, approved)
            session.rememberLogin(url, "realm", "name", "password")
        }
        session.clearSite("https://example.com", includeSubdomains = true)
        assertFalse(session.acceptsCertificate("https://media.example.com:444/file", approved))
        assertNull(session.basic("https://media.example.com:444/file", "realm", false))
        assertTrue(session.acceptsCertificate("https://other.test/file", approved))
        assertNotNull(session.basic("https://other.test/file", "realm", false))
    }

    @Test fun nativeLoginCanAuthorizeOnlyTheChallengedMediaUrl() {
        val access = MediaRequestAccess()
        val url = "https://media.test/video.mp4?token=1"
        val challenge = access.challenge(url, "Basic realm=\"Video\", charset=\"UTF-8\"", true)
        assertNull(access.challengeFor("other.test", "Video"))
        assertNull(access.challengeFor("media.test", "Wrong realm"))
        assertSame(challenge, access.challengeFor("media.test", "Video"))
        assertNull(access.authenticate(challenge, "invalid:name", "password"))
        assertEquals(MediaRequestAccess.AuthenticatedRequest.DOCUMENT, access.authenticate(challenge, "用户", "密码"))
        assertEquals("Basic " + Base64.getEncoder().encodeToString("用户:密码".toByteArray()), access.authorization(url))
        assertNull(access.authorization("https://media.test/other.mp4"))
        assertNull(access.authorization("http://media.test/video.mp4?token=1"))
        assertNull(access.authorization(url + "changed"))
        assertNull(MediaRequestAccess().authorization(url))
        access.challenge(url, "Digest realm=\"Video\", nonce=\"opaque\"", true)
        assertNull(access.authenticate(access.challengeFor("media.test", "Video"), "test", "pure"))
        val next = MediaRequestAccess().also { it.session = access.session }
        val nextChallenge = next.challenge("https://media.test/next.mp4", "Basic realm=\"Video\", charset=UTF-8", true)
        assertTrue(next.useCachedLogin(nextChallenge))
        assertNotNull(next.authorization("https://media.test/next.mp4"))
        val otherChallenge = next.challenge("https://other.test/next.mp4", "Basic realm=\"Video\"", true)
        assertFalse(next.useCachedLogin(otherChallenge))
        access.session.clear()
        assertNull(access.authorization(url))
        assertNull(next.authorization("https://media.test/next.mp4"))
    }

    @Test fun interleavedChallengesAuthorizeTheirOwnUrlAndRealm() {
        val access = MediaRequestAccess()
        val firstUrl = "https://media.test/route-a.mp4"
        val secondUrl = "https://cdn.test/route-b.mp4"
        access.session.rememberLogin(firstUrl, "A", "first", "one")
        access.session.rememberLogin(secondUrl, "B", "second", "two")
        // Request B publishes its challenge between A's response and cache lookup.
        val first = access.challenge(firstUrl, "Basic realm=A", false)
        val second = access.challenge(secondUrl, "Basic realm=B", false)
        assertTrue(access.useCachedLogin(first))
        assertTrue(access.useCachedLogin(second))
        assertEquals("Basic " + Base64.getEncoder().encodeToString("first:one".toByteArray()), access.authorization(firstUrl))
        assertEquals("Basic " + Base64.getEncoder().encodeToString("second:two".toByteArray()), access.authorization(secondUrl))
        access.challenge(secondUrl, "Digest realm=B", false)
        assertTrue(access.useCachedLogin(first))
        assertFalse(access.useCachedLogin(null))
    }

    @Test fun completingADialogCannotAuthenticateOrClearANewerChallenge() {
        val access = MediaRequestAccess()
        val first = access.challenge("https://media.test/a.mp4", "Basic realm=A", false)
        val dialog = access.challengeFor("media.test", "A")
        assertSame(first, dialog)
        val second = access.challenge("https://other.test/b.mp4", "Basic realm=B", true)
        assertEquals(MediaRequestAccess.AuthenticatedRequest.SUBRESOURCE, access.authenticate(dialog, "first", "one"))
        assertNotNull(access.authorization(first!!.url))
        assertNull(access.authorization(second!!.url))
        assertSame(second, access.challengeFor("other.test", "B"))
        assertEquals(MediaRequestAccess.AuthenticatedRequest.DOCUMENT, access.authenticate(second, "second", "two"))
        assertNull(access.challengeFor("other.test", "B"))
    }
}
