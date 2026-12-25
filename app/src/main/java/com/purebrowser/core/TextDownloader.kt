package com.purebrowser.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.GZIPInputStream
import kotlin.coroutines.coroutineContext

/** Small, bounded text downloads. Never forwards WebView cookies or authentication. */
class TextDownloader {
    data class Response(val text: String?, val etag: String? = null, val lastModified: String? = null)

    suspend fun get(url: String, maxBytes: Int, etag: String? = null, modified: String? = null): Response =
        withContext(Dispatchers.IO) {
            require(isHttpUrl(url)) { "Invalid HTTP(S) URL" }
            val start = URL(url)
            var current = start
            repeat(6) { hop ->
                coroutineContext.ensureActive()
                // A validator describes one origin's representation. Following a redirect to
                // another origin must not leak it there, accept that origin's 304 as ours, or
                // store its response validators against the starting URL.
                val conditional = sameOrigin(start, current)
                val sentEtag = etag?.takeIf { conditional && isValidValidator(it, 1024) }
                val sentModified = modified?.takeIf { conditional && isValidValidator(it, 128) }
                val request = okhttp3.Request.Builder().url(current.toString())
                    .header("User-Agent", "PureBrowser")
                    .header("Accept", "text/plain, application/javascript, */*;q=0.1")
                    .header("Accept-Encoding", "gzip")
                sentEtag?.let { request.header("If-None-Match", it) }
                sentModified?.let { request.header("If-Modified-Since", it) }
                val response = com.purebrowser.network.BrowserNetwork.newCall(request.build(), 15, 20)
                    .readCancellable { connection ->
                    when (val code = connection.code) {
                        301, 302, 303, 307, 308 -> {
                            if (hop == RedirectPolicy.MAX_HOPS) throw IOException("Too many redirects")
                            val location = connection.header("Location") ?: throw IOException("Missing redirect")
                            current = RedirectPolicy.next(current, location) { isHttpUrl(it) }
                                ?: throw IOException("Unsafe redirect")
                            null
                        }
                        304 -> {
                            if (sentEtag == null && sentModified == null) throw IOException("Unexpected HTTP 304")
                            Response(null, sentEtag, sentModified)
                        }
                        200 -> {
                            if (connection.header("Content-Type").orEmpty().contains("text/html", true)) throw IOException("HTML response")
                            if (connection.body.contentLength() > maxBytes) throw IOException("Download too large")
                            val input = connection.body.byteStream().let {
                                if (connection.header("Content-Encoding").equals("gzip", true)) GZIPInputStream(it) else it
                            }
                            val body = input.use { readText(it, maxBytes) }
                            coroutineContext.ensureActive()
                            Response(body, connection.header("ETag")?.takeIf { conditional && isValidValidator(it, 1024) },
                                connection.header("Last-Modified")?.takeIf { conditional && isValidValidator(it, 128) })
                        }
                        else -> throw IOException("HTTP " + code)
                    }
                }
                if (response != null) return@withContext response
            }
            throw IOException("Too many redirects")
        }

    companion object {
        /** Request and stored validators must fit OkHttp's header rules (visible ASCII, SP, HTAB). */
        private fun isValidValidator(value: String, maxLength: Int): Boolean =
            value.length <= maxLength && value.all { it == '\t' || it == ' ' || it.code in 0x21..0x7E }

        private fun sameOrigin(first: URL, second: URL): Boolean =
            first.protocol.equals(second.protocol, true) && first.host.equals(second.host, true) &&
                (if (first.port >= 0) first.port else first.defaultPort) ==
                (if (second.port >= 0) second.port else second.defaultPort)

        fun isHttpUrl(raw: String): Boolean =
            UrlUtils.isHttpUrl(raw, maxLength = 2_048, allowUserInfo = false, allowFragment = false)

        fun readText(input: InputStream, maxBytes: Int): String {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > maxBytes) throw IOException("Download too large")
                output.write(buffer, 0, count)
            }
            val bytes = output.toByteArray()
            return Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        }

        fun sha256(text: String): String = Hex.sha256(text.toByteArray(Charsets.UTF_8))
    }
}
