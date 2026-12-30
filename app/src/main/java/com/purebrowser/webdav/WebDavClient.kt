package com.purebrowser.webdav

import android.net.Uri
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import com.purebrowser.network.BrowserNetwork
import com.purebrowser.text.TextDecoder
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

open class WebDavException(message: String, cause: Throwable? = null) : Exception(message, cause)

class WebDavHttpException(val code: Int, message: String) : WebDavException(message)

data class WebDavConfig(
    val baseUrl: String,
    val username: String,
    val password: String,
    val allowCleartextHttp: Boolean = false,
) {
    init {
        val uri = try {
            URI(baseUrl)
        } catch (e: Exception) {
            throw WebDavException("Invalid WebDAV base URL", e)
        }
        when (uri.scheme?.lowercase()) {
            "https" -> Unit
            "http" -> if (!allowCleartextHttp) throw WebDavException("Cleartext http:// base URL requires allowCleartextHttp = true")
            else -> throw WebDavException("WebDAV base URL must use https:// scheme")
        }
        val parsed = baseUrl.toHttpUrlOrNull()
        if (parsed == null || parsed.host.isBlank() || uri.rawUserInfo != null ||
            parsed.query != null || parsed.fragment != null
        ) {
            throw WebDavException("WebDAV base URL is invalid or embeds credentials/query")
        }
    }

    override fun toString(): String =
        "WebDavConfig(baseUrl='$baseUrl', username='$username', password='***', allowCleartextHttp=$allowCleartextHttp)"
}

data class WebDavEntry(
    val href: String,
    /** Decoded path relative to [WebDavConfig.baseUrl], without leading/trailing slashes. */
    val path: String,
    val isCollection: Boolean,
    val contentLength: Long,
    val lastModified: String?,
    val etag: String?,
    val displayName: String?,
)

data class WebDavMetadata(val etag: String?, val lastModified: String?, val size: Long)

/**
 * Blocking OkHttp WebDAV calls wrapped on [Dispatchers.IO].
 * [path] arguments are decoded paths relative to [WebDavConfig.baseUrl] (`/` separators);
 * [WebDavEntry.path] can be passed directly back to file/collection operations.
 *
 * Redirects: 307/308 are followed for all methods (same origin only); 301/302/303 are followed only
 * for GET/HEAD. Non-GET/HEAD 301/302/303 responses fail with [WebDavHttpException] so request
 * semantics are never silently rewritten.
 */
class WebDavClient(val config: WebDavConfig) {
    private val baseHttpUrl: HttpUrl = run {
        val raw = config.baseUrl.toHttpUrlOrNull() ?: throw WebDavException("Invalid WebDAV base URL")
        val path = if (raw.encodedPath.endsWith('/')) raw.encodedPath else raw.encodedPath + "/"
        raw.newBuilder().encodedPath(path).build()
    }
    private val baseSegments: List<String> = baseHttpUrl.pathSegments.filter { it.isNotEmpty() }
    private val authorization: String = Credentials.basic(
        config.username, config.password, Charset.forName("UTF-8"),
    )

    private val client: OkHttpClient = sharedClient

    private class EntryFields {
        var isCollection = false
        var contentLength: Long? = null
        var lastModified: String? = null
        var etag: String? = null
        var displayName: String? = null

        fun include(other: EntryFields) {
            isCollection = isCollection || other.isCollection
            contentLength = contentLength ?: other.contentLength
            lastModified = lastModified ?: other.lastModified
            etag = etag ?: other.etag
            displayName = displayName ?: other.displayName
        }
    }

    suspend fun propfind(
        path: String,
        depth: Int = 1,
        body: String = DEFAULT_PROPFIND_BODY,
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        val segments = pathSegments(path, allowEmpty = true)
        propfindBlocking(segments, depth, body, trailingSlash = segments.isEmpty() || depth != 0)
    }

    /** Depth-1 listing of direct non-collection children of [path] relative to baseUrl. */
    suspend fun list(path: String): List<WebDavEntry> =
        propfind(path, depth = 1).filter { !it.isCollection }

    suspend fun mkcol(path: String): Unit = withContext(Dispatchers.IO) {
        mkcolBlocking(pathSegments(path, allowEmpty = false))
    }

    /** Creates every missing path segment under baseUrl, tolerating existing (405) collections. */
    suspend fun ensureCollection(path: String): Unit = withContext(Dispatchers.IO) {
        val segments = pathSegments(path, allowEmpty = true)
        for (i in 1..segments.size) mkcolBlocking(segments.subList(0, i))
    }

    suspend fun put(
        path: String,
        file: File,
        contentType: String = "application/octet-stream",
        maxBytes: Long = MAX_UPLOAD_BYTES,
        createOnly: Boolean = false,
    ): Unit = withContext(Dispatchers.IO) {
        val segments = pathSegments(path, allowEmpty = false)
        if (!file.isFile) throw WebDavException("Upload source is not a file")
        if (file.length() > maxBytes) throw WebDavException("File exceeds maximum upload size of $maxBytes bytes")
        val request = authorized(urlFor(segments, trailingSlash = false))
            .apply { if (createOnly) header("If-None-Match", "*") }
            .put(file.asRequestBody(contentType.toMediaType()))
            .build()
        execute(request) { }
    }

    suspend fun put(
        path: String,
        bytes: ByteArray,
        contentType: String = "application/octet-stream",
        maxBytes: Long = MAX_UPLOAD_BYTES,
    ): Unit = withContext(Dispatchers.IO) {
        val segments = pathSegments(path, allowEmpty = false)
        if (bytes.size > maxBytes) throw WebDavException("Payload exceeds maximum upload size of $maxBytes bytes")
        val request = authorized(urlFor(segments, trailingSlash = false))
            .put(bytes.toRequestBody(contentType.toMediaType()))
            .build()
        execute(request) { }
    }

    /** Create only when absent, or update exactly the revision that was read. */
    suspend fun putRevision(path: String, data: ByteArray, etag: String?, type: String): String? =
        withContext(Dispatchers.IO) {
            val url = urlFor(pathSegments(path, allowEmpty = false), trailingSlash = false)
            val request = authorized(url)
                .apply { if (etag == null) header("If-None-Match", "*") else header("If-Match", etag) }
                .put(data.toRequestBody(type.toMediaType())).build()
            execute(request) { it.header("ETag") }
        }

    suspend fun getToFile(
        path: String,
        dest: File,
        maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
    ): WebDavMetadata = withContext(Dispatchers.IO) {
        val segments = pathSegments(path, allowEmpty = false)
        val request = authorized(urlFor(segments, trailingSlash = false)).get().build()
        try {
            execute(request) { response ->
                val declared = response.body.contentLength()
                if (declared > maxBytes) throw WebDavException("Download exceeds maximum size of $maxBytes bytes")
                dest.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw WebDavException("Cannot create download directory") }
                val total = BufferedOutputStream(FileOutputStream(dest)).use { output ->
                    copyBounded(response.body.byteStream(), output, maxBytes)
                }
                WebDavMetadata(response.header("ETag"), response.header("Last-Modified"), total)
            }
        } catch (t: Throwable) {
            runCatching { dest.delete() }
            throw t
        }
    }

    suspend fun getText(
        path: String,
        maxBytes: Long = DEFAULT_TEXT_BYTES,
    ): Pair<String, WebDavMetadata> = withContext(Dispatchers.IO) {
        val segments = pathSegments(path, allowEmpty = false)
        val request = authorized(urlFor(segments, trailingSlash = false)).get().build()
        execute(request) { response ->
            val declared = response.body.contentLength()
            if (declared > maxBytes) throw WebDavException("Download exceeds maximum size of $maxBytes bytes")
            val bytes = response.body.byteStream().use { readBounded(it, maxBytes) }
            response.decodeText(bytes) to WebDavMetadata(
                response.header("ETag"), response.header("Last-Modified"), bytes.size.toLong(),
            )
        }
    }

    /** False when the resource is already absent or a supplied modification date cannot guard the deletion. */
    suspend fun delete(path: String, etag: String? = null, lastModified: String? = null): Boolean = withContext(Dispatchers.IO) {
        val segments = pathSegments(path, allowEmpty = false)
        // A malformed DAV property must not abort retention for the other snapshots.
        if (etag == null && lastModified != null && lastModified.any { it !in ' '..'~' }) return@withContext false
        val request = authorized(urlFor(segments, trailingSlash = false))
            .apply {
                if (etag != null) header("If-Match", etag)
                else if (lastModified != null) header("If-Unmodified-Since", lastModified)
            }
            .method("DELETE", null)
            .build()
        if (etag == null && lastModified != null && request.headers.getDate("If-Unmodified-Since") == null) {
            return@withContext false
        }
        try {
            execute(request) { true }
        } catch (e: WebDavHttpException) {
            if (e.code == 404) false else throw e
        }
    }

    /** PROPFIND Depth: 0 metadata for a single file; null on 404, throws on 401/other failures. */
    suspend fun stat(path: String): WebDavMetadata? = withContext(Dispatchers.IO) {
        val segments = pathSegments(path, allowEmpty = false)
        val entries = try {
            propfindBlocking(segments, 0, DEFAULT_PROPFIND_BODY, trailingSlash = false)
        } catch (e: WebDavHttpException) {
            if (e.code == 404) return@withContext null else throw e
        }
        val entry = entries.firstOrNull() ?: return@withContext null
        WebDavMetadata(entry.etag, entry.lastModified, entry.contentLength)
    }

    private fun authorized(url: HttpUrl): Request.Builder =
        Request.Builder().url(url).header("Authorization", authorization)

    private suspend fun propfindBlocking(
        segments: List<String>,
        depth: Int,
        body: String,
        trailingSlash: Boolean,
    ): List<WebDavEntry> {
        require(depth >= 0) { "Depth must be >= 0" }
        val request = authorized(urlFor(segments, trailingSlash))
            .header("Depth", depth.toString())
            .method("PROPFIND", body.toRequestBody(XML_MEDIA_TYPE))
            .build()
        return execute(request) { response ->
            if (response.code != 207) {
                throw WebDavHttpException(response.code, "PROPFIND expected HTTP 207 Multi-Status, got ${response.code}")
            }
            val bytes = response.body.byteStream().use { readBounded(it, MAX_PROPFIND_BODY_BYTES) }
            val finalUrl = response.request.url
            val finalSegments = finalUrl.pathSegments.filter { it.isNotEmpty() }
            parseMultistatus(response.decodeText(bytes), finalUrl, finalSegments, depth)
        }
    }

    private fun Response.decodeText(bytes: ByteArray): String {
        val declared = body.contentType()?.parameter("charset")
        val charset = TextDecoder.bom(bytes)?.first ?: declared?.let(Charset::forName) ?: run {
            val head = String(bytes, 0, minOf(bytes.size, 512), Charsets.ISO_8859_1)
            when {
                // KXml also treats "<?xmeta ...?>" as a declaration. Only trust the XML target.
                (head.startsWith("<?xml") && head.getOrNull(5)?.isWhitespace() == true) ||
                    '\u0000' in head.take(4) ->
                    Xml.newPullParser().apply { setInput(bytes.inputStream(), null) }.inputEncoding?.let(Charset::forName)
                BookmarkFileParser.isPlainHtml(head.trimStart()) -> TextDecoder.htmlCharset(bytes)
                else -> null
            }
        } ?: Charsets.UTF_8
        return try {
            charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException("Invalid $charset text in WebDAV response", e)
        }
    }

    private suspend fun mkcolBlocking(segments: List<String>) {
        val request = authorized(urlFor(segments, trailingSlash = true))
            .method("MKCOL", ByteArray(0).toRequestBody(null))
            .build()
        try {
            execute(request) { }
        } catch (e: WebDavHttpException) {
            // 405 = collection already exists; redirects/others must surface rather than fake success.
            if (e.code != 405) throw e
        }
    }

    private fun urlFor(segments: List<String>, trailingSlash: Boolean): HttpUrl {
        val all = baseSegments + segments
        val encoded = if (all.isEmpty()) "/" else {
            "/" + all.joinToString("/") { Uri.encode(it) } + if (trailingSlash) "/" else ""
        }
        return baseHttpUrl.newBuilder().encodedPath(encoded).build()
    }

    private fun pathSegments(path: String, allowEmpty: Boolean): List<String> {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (!allowEmpty && parts.isEmpty()) throw WebDavException("Path must not be empty")
        for (segment in parts) {
            if (segment == "." || segment == ".." || segment.any { it == '\\' || it.code == 0 }) {
                throw WebDavException("Unsafe path segment in WebDAV path")
            }
        }
        return parts
    }

    // Keep cancellation attached until the response body has also finished reading.
    private suspend fun <T> execute(request: Request, consume: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val active = java.util.concurrent.atomic.AtomicReference<okhttp3.Call>()
            continuation.invokeOnCancellation { active.get()?.cancel() }
            try {
                val result = executeBlocking(request) { call ->
                    active.set(call)
                    continuation.context.ensureActive()
                }.use(consume)
                continuation.resume(result)
            } catch (error: Throwable) {
                continuation.resumeWithException(error)
            }
        }

    private fun executeBlocking(request: Request, onCall: (okhttp3.Call) -> Unit): Response {
        var current = request
        var hops = 0
        while (true) {
            val response = try {
                BrowserNetwork.routed(client).newCall(current).also(onCall).execute()
            } catch (e: IOException) {
                throw WebDavException("WebDAV network error: ${e.message}", e)
            }
            val code = response.code
            if (code in 200..299) return response
            if (code in REDIRECT_CODES) {
                if (hops >= MAX_REDIRECTS) {
                    response.close()
                    throw WebDavException("Too many redirects")
                }
                val location = response.header("Location")
                val target = location?.let { current.url.resolve(it) }
                if (target == null) {
                    response.close()
                    throw WebDavHttpException(code, "Redirect $code without a valid Location")
                }
                val secureScheme = !(current.url.scheme == "https" && target.scheme != "https")
                if (!isSameOrigin(current.url, target) || !secureScheme) {
                    response.close()
                    throw WebDavException("Redirect to different origin or insecure scheme rejected")
                }
                val method = current.method
                if (method != "GET" && method != "HEAD" && code !in setOf(307, 308)) {
                    response.close()
                    throw WebDavHttpException(code, "Redirect $code for $method is not followed automatically")
                }
                response.close()
                hops++
                current = current.newBuilder().url(target).build()
                continue
            }
            response.close()
            throw WebDavHttpException(code, "WebDAV request failed with HTTP $code")
        }
    }

    private fun parseMultistatus(
        xml: String,
        requestUrl: HttpUrl,
        collectionSegments: List<String>,
        depth: Int,
    ): List<WebDavEntry> {
        if (xml.contains("<!DOCTYPE", ignoreCase = true)) throw WebDavException("DOCTYPE is not allowed in WebDAV XML")
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        runCatching { parser.setFeature(DOCDECL_FEATURE, false) }
        try {
            parser.setInput(xml.reader())
        } catch (e: Exception) {
            throw WebDavException("Cannot parse WebDAV XML", e)
        }

        val result = ArrayList<WebDavEntry>()
        val seenPaths = HashSet<String>()
        var multistatusSeen = false
        var inResponse = false
        var href: String? = null
        var status = 200
        var fields = EntryFields()
        var propFields = EntryFields()
        var propStatus = 200
        try {
            while (true) {
                when (parser.next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> when {
                        parser.depth == 1 -> multistatusSeen = isDav(parser, "multistatus")
                        parser.depth == 2 && multistatusSeen && isDav(parser, "response") -> {
                            inResponse = true
                            href = null
                            status = 200
                            fields = EntryFields()
                        }
                        !inResponse -> Unit
                        parser.depth == 3 && isDav(parser, "href") -> {
                            val value = parser.nextText().trim()
                            if (href == null && value.isNotEmpty()) href = value
                        }
                        parser.depth == 3 && isDav(parser, "propstat") -> {
                            propFields = EntryFields()
                            propStatus = 200
                        }
                        parser.depth in 3..4 && isDav(parser, "status") -> {
                            val code = parser.nextText().trim().substringAfter(' ', "").trimStart()
                                .substringBefore(' ').toIntOrNull() ?: throw WebDavException("Invalid WebDAV status")
                            if (parser.depth == 3) status = code else propStatus = code
                        }
                        parser.depth == 4 && isDav(parser, "prop") -> propFields = readProperties(parser)
                        parser.depth == 3 && isDav(parser, "prop") -> fields.include(readProperties(parser))
                    }
                    XmlPullParser.END_TAG -> when {
                        inResponse && parser.depth == 3 && isDav(parser, "propstat") ->
                            if (propStatus in 200..299) fields.include(propFields)
                        inResponse && parser.depth == 2 && isDav(parser, "response") -> {
                            val entry = href?.let { buildEntry(it, requestUrl, collectionSegments, depth, fields, status) }
                            if (entry != null && seenPaths.add(entry.path)) result.add(entry)
                            inResponse = false
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (e is WebDavException) throw e
            throw WebDavException("Invalid WebDAV multistatus XML", e)
        }
        if (!multistatusSeen) throw WebDavException("Response is not a WebDAV multistatus document")
        return result
    }

    private fun readProperties(parser: XmlPullParser): EntryFields {
        val fields = EntryFields()
        val depth = parser.depth
        var resourceType = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) break
            if (parser.eventType != XmlPullParser.START_TAG) continue
            if (parser.depth == depth + 1) {
                resourceType = isDav(parser, "resourcetype")
                when {
                    isDav(parser, "getcontentlength") ->
                        fields.contentLength = parser.nextText().trim().toLongOrNull()?.takeIf { it >= 0 }
                    isDav(parser, "getlastmodified") -> fields.lastModified = parser.nextText().trim().ifEmpty { null }
                    isDav(parser, "getetag") -> fields.etag = parser.nextText().trim().ifEmpty { null }
                    isDav(parser, "displayname") -> fields.displayName = parser.nextText().trim().ifEmpty { null }
                }
            } else if (resourceType && parser.depth == depth + 2 && isDav(parser, "collection")) {
                fields.isCollection = true
            }
        }
        return fields
    }

    private fun buildEntry(
        rawHref: String,
        requestUrl: HttpUrl,
        targetSegments: List<String>,
        depth: Int,
        fields: EntryFields,
        status: Int,
    ): WebDavEntry? {
        if ('\\' in rawHref || rawHref.any { it.code == 0 }) return null
        val resolved = requestUrl.resolve(rawHref) ?: return null
        if (resolved.scheme != "http" && resolved.scheme != "https") return null
        if (!isSameOrigin(resolved, requestUrl)) return null
        val entrySegments = decodeSafeSegments(resolved.encodedPath) ?: return null
        if (entrySegments.take(baseSegments.size) != baseSegments) return null
        val self = entrySegments == targetSegments
        if (status !in 200..299) {
            if (self) throw WebDavHttpException(status, "PROPFIND resource returned HTTP $status")
            return null
        }
        if (depth == 0 && !self) return null
        if (depth != 0 && (entrySegments.size != targetSegments.size + 1 ||
                entrySegments.take(targetSegments.size) != targetSegments)) return null
        val relativePath = entrySegments.drop(baseSegments.size).joinToString("/")
        return WebDavEntry(
            href = rawHref,
            path = relativePath,
            isCollection = fields.isCollection,
            contentLength = fields.contentLength ?: 0L,
            lastModified = fields.lastModified,
            etag = fields.etag,
            displayName = fields.displayName,
        )
    }

    private fun decodeSafeSegments(encodedPath: String): List<String>? {
        val segments = ArrayList<String>()
        for (raw in encodedPath.split('/')) {
            if (raw.isEmpty()) continue
            val decoded = try {
                Uri.decode(raw)
            } catch (_: Exception) {
                return null
            }
            if (decoded.isEmpty() || decoded == "." || decoded == ".." ||
                decoded.any { it == '/' || it == '\\' || it.code == 0 }
            ) return null
            segments.add(decoded)
        }
        return segments
    }

    private fun isDav(parser: XmlPullParser, localName: String): Boolean {
        val name = parser.name ?: return false
        return parser.namespace == "DAV:" && name.substringAfter(':', name) == localName
    }

    private fun readBounded(input: InputStream, maxBytes: Long): ByteArray {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw WebDavException("Response body exceeds limit of $maxBytes bytes")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun copyBounded(input: InputStream, output: BufferedOutputStream, maxBytes: Long): Long {
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw WebDavException("Download exceeds maximum size of $maxBytes bytes")
            output.write(buffer, 0, read)
        }
        return total
    }

    companion object {
        const val MAX_UPLOAD_BYTES = 256L * 1024 * 1024
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 256L * 1024 * 1024
        const val DEFAULT_TEXT_BYTES = 32L * 1024 * 1024
        const val MAX_PROPFIND_BODY_BYTES = 8L * 1024 * 1024
        const val DEFAULT_PROPFIND_BODY =
            "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:resourcetype/><d:getcontentlength/>" +
                "<d:getlastmodified/><d:getetag/><d:displayname/></d:prop></d:propfind>"

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        private val XML_MEDIA_TYPE = "application/xml; charset=utf-8".toMediaType()
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private const val MAX_REDIRECTS = 5
        private const val DOCDECL_FEATURE = "http://xmlpull.org/v1/doc/features.html#process-docdecl"

        internal fun isSameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
            a.scheme == b.scheme && a.host == b.host && a.port == b.port
    }
}
