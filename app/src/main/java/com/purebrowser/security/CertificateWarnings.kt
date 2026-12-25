package com.purebrowser.security

import androidx.compose.runtime.mutableStateMapOf
import android.net.Uri
import androidx.core.net.toUri
import com.purebrowser.core.UrlUtils
import java.util.Locale

/** Mirrors explicit SSL overrides for the lifetime of WebView's in-process SSL cache. */
class CertificateWarnings {
    private val origins = mutableStateMapOf<String, List<Int>>()

    fun remember(url: String, errors: List<Int> = emptyList()) {
        origin(url)?.let { origins[it] = errors.ifEmpty { origins[it].orEmpty() } }
    }
    fun contains(url: String): Boolean = origin(url)?.let { origins.containsKey(it) } ?: false
    fun errors(url: String): List<Int> = origin(url)?.let { origins[it] }.orEmpty()
    fun clear() = origins.clear()
    fun clearSite(url: String, includeSubdomains: Boolean) {
        origins.keys.removeAll { affects(it, url, includeSubdomains) }
    }

    companion object {
        internal fun affects(candidate: String, site: String, includeSubdomains: Boolean): Boolean {
            val first = runCatching { candidate.toUri() }.getOrNull() ?: return false
            val second = runCatching { site.toUri() }.getOrNull() ?: return false
            val a = first.host?.let(UrlUtils::normalizeHost) ?: return false
            val b = second.host?.let(UrlUtils::normalizeHost) ?: return false
            if (includeSubdomains) {
                val domain = UrlUtils.registrableDomain(b)
                if (domain != null) return a == domain || a.endsWith(".$domain")
            }
            fun port(uri: Uri) = if (uri.port >= 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
            return a.equals(b, true) && first.scheme.equals(second.scheme, true) && port(first) == port(second)
        }
    }

    private fun origin(url: String): String? = runCatching {
        val uri = url.toUri()
        val rawHost = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
        if (!uri.scheme.equals("https", true)) return@runCatching null
        val host = UrlUtils.normalizeHost(rawHost) ?: return@runCatching null
        "https://${host.lowercase(Locale.ROOT)}:${uri.port.takeIf { it >= 0 } ?: 443}"
    }.getOrNull()
}
