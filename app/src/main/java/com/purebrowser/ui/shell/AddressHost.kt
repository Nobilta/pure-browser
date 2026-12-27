package com.purebrowser.ui.shell

import androidx.core.net.toUri
import java.net.IDN
import java.util.Locale

/** Host fallback for a page without a title; excludes credentials and paths. */
internal fun addressHost(url: String): String {
    val uri = url.toUri()
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return ""
    val rawHost = uri.host.orEmpty()
    // ASCII avoids making a Unicode confusable look like a trusted Latin domain. IPv6 is literal.
    val host = if (':' in rawHost) rawHost else try {
        IDN.toASCII(rawHost).lowercase(Locale.ROOT)
    } catch (_: IllegalArgumentException) {
        // An error page may carry a malformed network URL. Keep its full host visible.
        rawHost
    }
    val port = uri.port.takeIf { it >= 0 && !((scheme == "https" && it == 443) || (scheme == "http" && it == 80)) }
    val suffix = port?.let { ":$it" }.orEmpty()
    return host + suffix
}
