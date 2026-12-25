package com.purebrowser.security

import android.webkit.SslErrorHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.security.cert.X509Certificate

/** One pending document challenge. Navigation/disposal invalidates its captured UI callbacks. */
internal class CertificateChallenge {
    data class Request(val handler: SslErrorHandler, val url: String, val certificate: X509Certificate?, val errors: List<Int>)
    var pending by mutableStateOf<Request?>(null)
        private set

    fun request(handler: SslErrorHandler, url: String, certificate: X509Certificate?, errors: List<Int> = emptyList()) {
        cancel()
        pending = Request(handler, url, certificate, errors)
    }

    fun take(request: Request): Request? {
        if (pending !== request) return null
        pending = null
        return request
    }

    fun cancel(request: Request? = pending) {
        if (request == null) return
        take(request)?.handler?.cancel()
    }
}
