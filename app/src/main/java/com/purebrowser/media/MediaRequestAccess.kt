package com.purebrowser.media

import android.annotation.SuppressLint
import androidx.core.net.toUri
import com.purebrowser.tabs.MediaNavigation
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** User decisions scoped to their origin/challenge and current privacy session, never persisted. */
internal class MediaRequestAccess {
    /** Each browsing environment owns its credentials and certificate decisions. */
    class Session {
        private data class Credentials(val username: String, val password: String)
        private val credentials = ConcurrentHashMap<Pair<String, String>, Credentials>()
        private val certificates = ConcurrentHashMap<String, ApprovedCertificate>()
        fun rememberLogin(url: String, realm: String, username: String, password: String) {
            val origin = MediaNavigation.origin(url).ifEmpty { return }
            credentials[origin to realm] = Credentials(username, password)
        }
        fun basic(url: String, realm: String, utf8: Boolean): String? = credentials[MediaNavigation.origin(url) to realm]?.let {
            if (':' in it.username) return null
            "Basic " + Base64.getEncoder().encodeToString("${it.username}:${it.password}".toByteArray(if (utf8) Charsets.UTF_8 else Charsets.ISO_8859_1))
        }
        fun approveCertificate(url: String, certificate: X509Certificate) {
            val origin = MediaNavigation.origin(url).ifEmpty { return }
            certificates[origin] = ApprovedCertificate(certificate)
        }
        fun hasCertificateDecision(url: String): Boolean = certificates.containsKey(MediaNavigation.origin(url))
        fun acceptsCertificate(url: String, certificate: X509Certificate): Boolean =
            certificates[MediaNavigation.origin(url)]?.matches(certificate) == true
        fun configure(connection: HttpsURLConnection) {
            certificates[MediaNavigation.origin(connection.url.toString())]?.configure(connection)
        }
        fun clear() { credentials.clear(); certificates.clear() }
        fun clearSite(origin: String, includeSubdomains: Boolean) {
            credentials.keys.removeAll { com.purebrowser.security.CertificateWarnings.affects(it.first, origin, includeSubdomains) }
            certificates.keys.removeAll { com.purebrowser.security.CertificateWarnings.affects(it, origin, includeSubdomains) }
        }
    }
    /** Published from WebView's worker thread and consumed by UI callbacks. */
    @Volatile var session = Session()
    class Challenge internal constructor(val url: String, val realm: String, val utf8: Boolean, val mainFrame: Boolean)
    private val pendingChallenge = AtomicReference<Challenge?>()
    private val authorized = ConcurrentHashMap<String, Challenge>()

    fun challenge(url: String, header: String, mainFrame: Boolean): Challenge? {
        val parsed = if (header.trimStart().startsWith("Basic ", true)) {
            val realm = REALM.find(header)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            realm?.let { Challenge(url, it.replace("\\\"", "\"").replace("\\\\", "\\"),
                Regex("charset\\s*=\\s*\"?UTF-8", RegexOption.IGNORE_CASE).containsMatchIn(header), mainFrame) }
        } else null
        pendingChallenge.set(parsed)
        return parsed
    }

    fun challengeFor(host: String, realm: String): Challenge? = pendingChallenge.get()?.takeIf {
        it.url.toUri().host.equals(host, true) && it.realm == realm
    }

    fun useCachedLogin(pending: Challenge?): Boolean {
        pending ?: return false
        if (session.basic(pending.url, pending.realm, pending.utf8) == null) return false
        authorized[pending.url] = pending
        return true
    }

    enum class AuthenticatedRequest { DOCUMENT, SUBRESOURCE }

    fun authenticate(pending: Challenge?, username: String, password: String): AuthenticatedRequest? {
        pending ?: return null
        if (':' in username) return null
        session.rememberLogin(pending.url, pending.realm, username, password)
        authorized[pending.url] = pending
        // A dialog may complete after another request has published a new challenge.
        pendingChallenge.compareAndSet(pending, null)
        return if (pending.mainFrame) AuthenticatedRequest.DOCUMENT else AuthenticatedRequest.SUBRESOURCE
    }

    fun authorization(url: String): String? = authorized[url]?.let { session.basic(url, it.realm, it.utf8) }

    fun configure(connection: HttpsURLConnection) = session.configure(connection)

    @SuppressLint("CustomX509TrustManager") // Delegates validation to the system trust manager; only exact user-pinned leaf certs bypass default chain trust on CertificateException.
    private class ApprovedCertificate(certificate: X509Certificate) {
        private val encoded = certificate.encoded
        fun matches(certificate: X509Certificate) = MessageDigest.isEqual(encoded, certificate.encoded)
        fun configure(connection: HttpsURLConnection) {
            connection.sslSocketFactory = context.socketFactory
            val normalVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            connection.hostnameVerifier = javax.net.ssl.HostnameVerifier { host, session ->
                normalVerifier.verify(host, session) || (host.equals(connection.url.host, true) &&
                    runCatching { matches(session.peerCertificates.first() as X509Certificate) }.getOrDefault(false))
            }
        }
        val context: SSLContext by lazy {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
            val system = factory.trustManagers.filterIsInstance<X509TrustManager>().first()
            SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(object : X509TrustManager {
                    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                        try { system.checkServerTrusted(chain, authType) }
                        catch (error: CertificateException) { if (chain.isEmpty() || !matches(chain[0])) throw error }
                    }
                }), null)
            }
        }
    }

    companion object {
        private val REALM = Regex("realm\\s*=\\s*(?:\"((?:\\\\.|[^\"\\\\])*)\"|([^,\\s]+))", RegexOption.IGNORE_CASE)
    }
}
