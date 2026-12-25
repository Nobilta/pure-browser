package com.purebrowser.download

import android.util.Log
import com.purebrowser.tabs.MediaNavigation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

internal data class DownloadRequestHeaders(
    val userAgent: String,
    val cookie: String?,
    val referer: String?,
)

/** Metadata from the final response after redirects. */
internal data class HttpFetch(val url: String, val contentType: String?)

internal data class DownloadPayload(
    val parts: List<File>,
    val totalBytes: Long,
    val actualThreadCount: Int,
    val hlsContainer: HlsContainer? = null,
)

/**
 * HTTP transfer engine used for newly-created browser downloads.
 *
 * It downloads into app-owned temporary files first. That makes segmented transfers work
 * with every Storage Access Framework provider, including providers whose final document is
 * not seekable. The caller publishes the parts to MediaStore or the selected tree only after
 * every byte has been validated.
 */
internal class HttpDownloadEngine(private val rateLimiter: DownloadRateLimiter = DownloadRateLimiter()) : DownloadTransport {
    private val connections = ConcurrencyBudget(total = 8, perHost = 4)
    private val cancelGuards = java.util.concurrent.ConcurrentHashMap<HttpURLConnection, Job>()

    override suspend fun download(
        url: String,
        headers: DownloadRequestHeaders,
        requestedThreads: Int,
        tempDirectory: File,
        onProgress: (downloaded: Long, total: Long, actualThreads: Int) -> Unit,
    ): DownloadPayload = withContext(Dispatchers.IO) {
        if (!tempDirectory.mkdirs() && !tempDirectory.isDirectory) {
            throw DownloadStorageException("Unable to create download temporary directory")
        }

        val threadLimit = DownloadSettingsRepository.normalizeThreadCount(requestedThreads)
        currentCoroutineContext().ensureActive()
        val checkpoint = DownloadCheckpoint.read(tempDirectory, url)
        val probe = if (checkpoint != null) {
            // Keep rejected credentials/addresses recoverable. Servers that reject only Range
            // still get the existing full-response fallback.
            try {
                probeRangeSupport(url, headers)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: DownloadHttpException) {
                if (rejected.isTransient || rejected.code in listOf(401, 403, 404, 410)) throw rejected
                Log.w(TAG, "Range revalidation rejected; restarting the download", rejected)
                null
            }
        } else if (threadLimit > 1) {
            try { probeRangeSupport(url, headers) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: IOException) {
                // The message of a failed probe names the host and port it could not reach.
                Log.w(TAG, "Range probe failed; using one stream: ${error.javaClass.simpleName}")
                null
            }
        } else {
            null
        }
        probe?.fullResponse?.let { connection ->
            return@withContext downloadSingle(url, headers, tempDirectory, onProgress, connection)
        }
        if (checkpoint != null && probe?.supportsRanges == true && probe.totalBytes == checkpoint.total &&
            probe.validator == checkpoint.validator &&
            DownloadCheckpoint.digest(probe.entityUrl) == checkpoint.entityUrlDigest) {
            try {
                return@withContext downloadParallel(url, headers, tempDirectory, checkpoint.total,
                    checkpoint.threads, checkpoint.validator, probe.entityUrl, onProgress)
            } catch (rejected: ResumeRejected) {
                Log.w(TAG, "Server rejected resume; restarting the entity", rejected)
            }
        }
        // Changed/missing validators and invalid sidecars invalidate every old byte.
        currentCoroutineContext().ensureActive()
        tempDirectory.deleteRecursively()
        if (!tempDirectory.mkdirs() && !tempDirectory.isDirectory) {
            throw DownloadStorageException("Unable to recreate download temporary directory")
        }
        val threadCount = probe?.totalBytes
            ?.let { total -> DownloadRanges.effectiveThreadCount(total, threadLimit) }
            ?.takeIf { probe.supportsRanges && probe.validator != null && it > 1 }
            ?: 1

        if (threadCount == 1) {
            return@withContext downloadSingle(url, headers, tempDirectory, onProgress)
        }
        val rangeProbe = requireNotNull(probe)
        DownloadCheckpoint(
            DownloadCheckpoint.digest(url), rangeProbe.totalBytes,
            requireNotNull(rangeProbe.validator), threadCount, DownloadCheckpoint.digest(rangeProbe.entityUrl),
        ).save(tempDirectory)

        try {
            downloadParallel(
                url = url,
                headers = headers,
                tempDirectory = tempDirectory,
                totalBytes = rangeProbe.totalBytes,
                threadCount = threadCount,
                validator = rangeProbe.validator,
                entityUrl = rangeProbe.entityUrl,
                onProgress = onProgress,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ResumeRejected) {
            // Some CDNs advertise ranges but reject concurrent ranges or change the entity
            // between requests. A clean single-stream retry is safer than leaving corrupt
            // chunks behind.
            Log.w(TAG, "Segmented transfer failed; retrying with one stream", error)
            tempDirectory.deleteRecursively()
            if (!tempDirectory.mkdirs() && !tempDirectory.isDirectory) {
                throw DownloadStorageException("Unable to recreate download temporary directory")
            }
            onProgress(0L, rangeProbe.totalBytes, 1)
            downloadSingle(url, headers, tempDirectory, onProgress)
        }
    }

    /** Validate an explicitly supplied address without changing the old checkpoint or parts. */
    internal suspend fun replacementCheckpoint(
        oldUrl: String,
        newUrl: String,
        headers: DownloadRequestHeaders,
        directory: File,
    ): Pair<DownloadCheckpoint, String> = withContext(Dispatchers.IO) {
        val old = DownloadCheckpoint.read(directory, oldUrl) ?: throw DownloadLinkMismatch()
        val probe = probeRangeSupport(newUrl, headers)
        probe.fullResponse?.let(::releaseConnection)
        if (!probe.supportsRanges || probe.totalBytes != old.total || probe.validator == null) {
            throw DownloadLinkMismatch()
        }
        // Validators identify versions of one resource. Across addresses, compare every retained
        // byte: equal names, lengths or ETags alone cannot establish equivalence.
        if (DownloadCheckpoint.digest(probe.entityUrl) != old.entityUrlDigest || probe.validator != old.validator) {
            DownloadRanges.split(old.total, old.threads).forEachIndexed { index, range ->
                val part = File(directory, "part-$index")
                val length = part.length()
                if (length == 0L) return@forEachIndexed
                val expected = range.first..(range.first + length - 1)
                val connection = openConnection(newUrl, headers, "bytes=${expected.first}-${expected.last}", probe.validator)
                try {
                    val code = connection.responseCode
                    if (code == 412 || code == 416) throw DownloadLinkMismatch()
                    if (code !in 200..299) throw DownloadHttpException(code)
                    val contentRange = connection.getHeaderField("Content-Range")
                    requireIdentityEncoding(connection)
                    if (code != HttpURLConnection.HTTP_PARTIAL || parseContentRange(contentRange) != expected ||
                        parseContentRangeTotal(contentRange) != old.total || connection.url.toExternalForm() != probe.entityUrl ||
                        entityValidator(connection) != probe.validator) throw DownloadLinkMismatch()
                    connection.inputStream.use { remote ->
                        java.io.DataInputStream(part.inputStream().buffered()).use { local ->
                            val buffer = ByteArray(BUFFER_SIZE_BYTES)
                            val saved = ByteArray(BUFFER_SIZE_BYTES)
                            var remaining = length
                            while (remaining > 0) {
                                currentCoroutineContext().ensureActive()
                                val count = remote.read(buffer, 0, minOf(remaining, rateLimiter.readSize(buffer.size).toLong()).toInt())
                                if (count < 0) throw IOException("Replacement response ended early")
                                rateLimiter.acquire(count)
                                local.readFully(saved, 0, count)
                                for (offset in 0 until count) if (buffer[offset] != saved[offset]) throw DownloadLinkMismatch()
                                remaining -= count
                            }
                        }
                    }
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw error
                } finally { releaseConnection(connection) }
            }
        }
        old.copy(urlDigest = DownloadCheckpoint.digest(newUrl), validator = probe.validator,
            entityUrlDigest = DownloadCheckpoint.digest(probe.entityUrl)) to probe.entityUrl
    }

    internal suspend fun resumeReplacement(
        url: String, headers: DownloadRequestHeaders, directory: File, checkpoint: DownloadCheckpoint,
        entityUrl: String, onProgress: (Long, Long, Int) -> Unit,
    ): DownloadPayload = withContext(Dispatchers.IO) {
        try {
            downloadParallel(url, headers, directory, checkpoint.total, checkpoint.threads,
                checkpoint.validator, entityUrl, onProgress)
        } catch (_: ResumeRejected) {
            // Updating an address must never silently replace the retained parts with a full body.
            throw DownloadLinkMismatch()
        }
    }

    private suspend fun probeRangeSupport(
        url: String,
        headers: DownloadRequestHeaders,
    ): RangeProbe {
        val connection = openConnection(url, headers, range = "bytes=0-0")
        var retained = false
        return try {
            val code = connection.responseCode
            if (code in 200..299) requireIdentityEncoding(connection)
            val finalScheme = connection.url.protocol.lowercase()
            if (finalScheme != "http" && finalScheme != "https") {
                throw IOException("Download redirected to unsupported scheme")
            }
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                val contentRange = connection.getHeaderField("Content-Range")
                val total = parseContentRangeTotal(contentRange)
                val returnedRange = parseContentRange(contentRange)
                val validator = entityValidator(connection)
                connection.inputStream.use { input -> if (input.read() >= 0) rateLimiter.acquire(1) }
                RangeProbe(
                    totalBytes = total,
                    supportsRanges = total > 0L && returnedRange == 0L..0L,
                    validator = validator,
                    entityUrl = connection.url.toExternalForm(),
                )
            } else {
                if (code !in 200..299 && code != 416) throw DownloadHttpException(code)
                // A successful full response already consumed the URL. Hand it to the
                // single-stream writer, including when a server ignored Range.
                retained = code in 200..299
                RangeProbe(
                    totalBytes = connection.contentLengthLong.coerceAtLeast(0L),
                    supportsRanges = false,
                    validator = null,
                    entityUrl = connection.url.toExternalForm(),
                    fullResponse = connection.takeIf { retained },
                )
            }
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            if (!retained) releaseConnection(connection)
        }
    }

    private suspend fun downloadSingle(
        url: String,
        headers: DownloadRequestHeaders,
        tempDirectory: File,
        onProgress: (Long, Long, Int) -> Unit,
        fullResponse: HttpURLConnection? = null,
    ): DownloadPayload {
        val destination = File(tempDirectory, "part-0")
        val connection = fullResponse ?: openConnection(url, headers)
        try {
            requireWholeResponse(connection)
            if (fullResponse != null) {
                tempDirectory.deleteRecursively()
                if (!tempDirectory.mkdirs() && !tempDirectory.isDirectory) {
                    throw DownloadStorageException("Unable to recreate download temporary directory")
                }
            }
            val finalScheme = connection.url.protocol.lowercase()
            if (finalScheme != "http" && finalScheme != "https") {
                throw IOException("Download redirected to unsupported scheme")
            }

            val declaredTotal = connection.contentLengthLong.coerceAtLeast(0L)
            val validator = entityValidator(connection)
            if (declaredTotal > 0 && validator != null) {
                DownloadCheckpoint(
                    DownloadCheckpoint.digest(url), declaredTotal, validator, 1,
                    DownloadCheckpoint.digest(connection.url.toExternalForm()),
                ).save(tempDirectory)
            }
            return connection.inputStream.use { input ->
                copyResponse(input, declaredTotal, destination, onProgress)
            }
        } catch (cancelled: CancellationException) {
            if (DownloadCheckpoint.read(tempDirectory, url) == null) destination.delete()
            throw cancelled
        } catch (error: Exception) {
            if (error is ResumeRejected || DownloadCheckpoint.read(tempDirectory, url) == null) destination.delete()
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            releaseConnection(connection)
        }
    }

    /**
     * One plain GET into [sink], for a transport whose bytes are not a range transfer.
     *
     * HLS playlists, keys and segments are fetched here rather than through their own client so they
     * keep the rules every other HTTP read in the app has: the shared redirect walk, the per-host
     * connection lease, the request headers, and the global byte budget. The caller owns [sink].
     */
    internal suspend fun fetchTo(
        url: String,
        headers: DownloadRequestHeaders,
        sink: java.io.OutputStream,
        /** The origin [DownloadRequestHeaders.cookie] belongs to; null means [url]. */
        cookieOrigin: String? = null,
        maxBytes: Int? = null,
        navigation: MediaNavigation? = null,
    ): HttpFetch {
        val connection = openConnection(url, headers, cookieOrigin = cookieOrigin, navigation = navigation)
        try {
            requireWholeResponse(connection)
            if (maxBytes != null && connection.contentLengthLong > maxBytes) {
                throw DownloadSizeLimitException(maxBytes, declared = true)
            }
            var total = 0L
            connection.inputStream.use { input ->
                val buffer = ByteArray(BUFFER_SIZE_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer, 0, rateLimiter.readSize(buffer.size))
                    if (count < 0) break
                    if (count == 0) continue
                    if (maxBytes != null && total + count > maxBytes) {
                        throw DownloadSizeLimitException(maxBytes, declared = false)
                    }
                    rateLimiter.acquire(count)
                    localStorage("Unable to write fetched bytes") { sink.write(buffer, 0, count) }
                    total += count
                }
            }
            val expected = connection.contentLengthLong
            if (expected >= 0 && total != expected) throw IOException("Response length mismatch: expected $expected, got $total")
            return HttpFetch(connection.url.toExternalForm(), connection.contentType)
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            releaseConnection(connection)
        }
    }

    suspend fun downloadResponse(
        response: DownloadResponse,
        tempDirectory: File,
        onProgress: (Long, Long, Int) -> Unit,
    ): DownloadPayload = withContext(Dispatchers.IO) {
        val destination = File(tempDirectory, "part-0")
        response.use {
            if (!it.wholeResponse) throw IOException("Partial response cannot be downloaded as a complete file")
            if (!tempDirectory.mkdirs() && !tempDirectory.isDirectory) {
                throw DownloadStorageException("Unable to create download temporary directory")
            }
            try {
                copyResponse(it.body, it.length.coerceAtLeast(0), destination, onProgress)
            } catch (error: Exception) {
                destination.delete()
                throw error
            }
        }
    }

    private suspend fun copyResponse(
        input: java.io.InputStream,
        declaredTotal: Long,
        destination: File,
        onProgress: (Long, Long, Int) -> Unit,
    ): DownloadPayload {
        var downloaded = 0L
        var lastUpdateNanos = 0L
        withStorageOutput({ FileOutputStream(destination).buffered() }) { output ->
            val buffer = ByteArray(BUFFER_SIZE_BYTES)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer, 0, rateLimiter.readSize(buffer.size))
                if (count < 0) break
                if (count == 0) continue
                if (declaredTotal > 0 && downloaded + count > declaredTotal) throw ResumeRejected("Full response exceeded Content-Length")
                rateLimiter.acquire(count)
                localStorage("Unable to write download part") { output.write(buffer, 0, count) }
                downloaded += count
                val now = System.nanoTime()
                if (now - lastUpdateNanos >= PROGRESS_INTERVAL_NANOS) {
                    lastUpdateNanos = now
                    onProgress(downloaded, declaredTotal, 1)
                }
            }
        }
        val total = declaredTotal.takeIf { it > 0L } ?: downloaded
        if (declaredTotal > 0L && downloaded != declaredTotal) {
            throw IOException("Length mismatch: expected $declaredTotal, got $downloaded")
        }
        onProgress(downloaded, total, 1)
        return DownloadPayload(listOf(destination), total, 1)
    }

    private suspend fun downloadParallel(
        url: String,
        headers: DownloadRequestHeaders,
        tempDirectory: File,
        totalBytes: Long,
        threadCount: Int,
        validator: String?,
        entityUrl: String,
        onProgress: (Long, Long, Int) -> Unit,
    ): DownloadPayload = coroutineScope {
        val ranges = DownloadRanges.split(totalBytes, threadCount)
        val parts = ranges.indices.map { index -> File(tempDirectory, "part-$index") }
        val downloaded = AtomicLong(parts.sumOf { it.length() })
        val lastUpdateNanos = AtomicLong(0L)

        fun reportProgress(force: Boolean = false) {
            val now = System.nanoTime()
            val last = lastUpdateNanos.get()
            if (force || now - last >= PROGRESS_INTERVAL_NANOS) {
                if (force || lastUpdateNanos.compareAndSet(last, now)) {
                    onProgress(downloaded.get(), totalBytes, ranges.size)
                }
            }
        }

        reportProgress(force = true)
        ranges.mapIndexed { index, range ->
                async(Dispatchers.IO) {
                    downloadRange(
                        url = url,
                        headers = headers,
                        destination = parts[index],
                        range = range,
                        totalBytes = totalBytes,
                        validator = validator,
                        entityUrl = entityUrl,
                        downloaded = downloaded,
                        reportProgress = ::reportProgress,
                    )
                }
        }.awaitAll()
        reportProgress(force = true)
        DownloadPayload(parts, totalBytes, ranges.size)
    }

    private suspend fun downloadRange(
        url: String,
        headers: DownloadRequestHeaders,
        destination: File,
        range: LongRange,
        totalBytes: Long,
        validator: String?,
        entityUrl: String,
        downloaded: AtomicLong,
        reportProgress: () -> Unit,
    ) {
        val expected = range.last - range.first + 1L
        val offset = destination.length()
        if (offset == expected) return
        if (offset > expected) throw ResumeRejected("Partial file exceeded its range")
        val remaining = (range.first + offset)..range.last
        val connection = openConnection(url, headers, "bytes=${remaining.first}-${remaining.last}", validator)
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_PARTIAL) {
                if (code in listOf(200, 400, 412, 416)) throw ResumeRejected("Range request returned HTTP $code")
                throw DownloadHttpException(code)
            }
            val contentRange = connection.getHeaderField("Content-Range")
            requireIdentityEncoding(connection)
            val responseRange = parseContentRange(contentRange)
            val responseTotal = parseContentRangeTotal(contentRange)
            if (responseRange != remaining || responseTotal != totalBytes || connection.url.toExternalForm() != entityUrl ||
                (validator != null && entityValidator(connection) != validator)) {
                throw ResumeRejected("Range response no longer matches the entity")
            }

            var written = offset
            withStorageOutput({ FileOutputStream(destination, true).buffered() }) { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER_SIZE_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer, 0, rateLimiter.readSize(buffer.size))
                        if (count < 0) break
                        if (count == 0) continue
                        written += count
                        if (written > expected) throw ResumeRejected("Range response exceeded request")
                        rateLimiter.acquire(count)
                        localStorage("Unable to write download range part") { output.write(buffer, 0, count) }
                        downloaded.addAndGet(count.toLong())
                        reportProgress()
                    }
                }
            }
            if (written != expected) {
                throw IOException("Range length mismatch: expected $expected, got $written")
            }
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            releaseConnection(connection)
        }
    }

    private suspend fun openConnection(
        url: String,
        headers: DownloadRequestHeaders,
        range: String? = null,
        validator: String? = null,
        cookieOrigin: String? = null,
        navigation: MediaNavigation? = null,
    ): HttpURLConnection {
        // A raw Cookie header belongs to the address that supplied it. For a plain download that
        // is this URL; a playlist passes its own page address instead, so a segment or key on
        // another host never receives it. The request itself still goes to [url].
        val cookieScope = URL(cookieOrigin ?: url)
        var current = URL(url)
        var source = navigation
        var ordinaryReferer = headers.referer?.takeIf { navigation == null && it.isNotBlank() }?.let {
            val page = try { URL(it) } catch (_: java.net.MalformedURLException) { return@let null }
            when {
                page.protocol !in setOf("http", "https") || page.host.isBlank() -> null
                page.protocol == "https" && current.protocol == "http" -> null
                sameOrigin(page, current) -> URL(page.protocol, page.host, page.port, page.file).toExternalForm()
                else -> URL(page.protocol, page.host, page.port, "/").toExternalForm()
            }
        }
        repeat(MAX_REDIRECTS + 1) { hop ->
            if (current.protocol !in setOf("http", "https") || current.host.isBlank()) {
                throw IOException("Unsupported download URL")
            }
            val lease = connections.acquire(current.host)
            val connection = try {
                currentCoroutineContext().ensureActive()
                (com.purebrowser.network.BrowserNetwork.openConnection(current)).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                requestMethod = "GET"
                setRequestProperty("Accept-Encoding", "identity")
                headers.userAgent.takeIf(String::isNotBlank)?.let { setRequestProperty("User-Agent", it) }
                // A raw Cookie header is scoped to the URL that supplied it. Platform
                // auto-redirects can forward that header to an unrelated download host.
                if (sameOrigin(cookieScope, current)) {
                    headers.cookie?.takeIf(String::isNotBlank)?.let { setRequestProperty("Cookie", it) }
                }
                val referer = if (navigation != null) source?.referer else ordinaryReferer
                referer?.takeIf(String::isNotBlank)?.let { setRequestProperty("Referer", it) }
                range?.let { setRequestProperty("Range", it) }
                validator?.let { setRequestProperty("If-Range", it) }
                }
            } catch (error: Throwable) {
                lease.close()
                throw error
            }
            // A blocked read cannot observe cancellation until its connection is closed.
            val cancelGuard = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally {
                    try { connection.disconnect() } finally { lease.close() }
                }
            }
            cancelGuards[connection] = cancelGuard
            cancelGuard.invokeOnCompletion { cancelGuards.remove(connection, cancelGuard) }
            try {
                if (connection.responseCode !in REDIRECT_CODES) return connection
                if (hop == MAX_REDIRECTS) throw IOException("Too many download redirects")
                val location = connection.getHeaderField("Location") ?: throw IOException("Missing redirect URL")
                val next = URL(current, location)
                if (next.protocol !in setOf("http", "https") || next.host.isBlank() ||
                    next.userInfo != null || (current.protocol == "https" && next.protocol != "https")) {
                    throw IOException("Unsafe download redirect")
                }
                source = source?.follow(next.toString(), isRedirect = true,
                    responsePolicy = connection.getHeaderField("Referrer-Policy"))
                if (!sameOrigin(current, next)) ordinaryReferer = ordinaryReferer?.takeIf { it.isNotBlank() }?.let {
                    val origin = URL(it)
                    URL(origin.protocol, origin.host, origin.port, "/").toExternalForm()
                }
                current = next
            } catch (error: Exception) {
                releaseConnection(connection)
                currentCoroutineContext().ensureActive()
                throw error
            }
            releaseConnection(connection)
        }
        throw IOException("Too many download redirects")
    }

    private fun releaseConnection(connection: HttpURLConnection) {
        cancelGuards.remove(connection)?.cancel()
    }

    private fun entityValidator(connection: HttpURLConnection): String? {
        val etag = connection.getHeaderField("ETag")?.takeIf { value ->
            value.length in 2..1024 && value.first() == '"' && value.last() == '"' &&
                value.substring(1, value.lastIndex).none { it == '"' || it.isISOControl() }
        }
        if (etag != null) return etag
        val modified = connection.getHeaderFieldDate("Last-Modified", -1)
        val date = connection.getHeaderFieldDate("Date", -1)
        return connection.getHeaderField("Last-Modified")?.takeIf {
            it.length <= 1024 && modified > 0 && date - modified >= 60_000 && it.none(Char::isISOControl)
        }
    }

    private fun requireIdentityEncoding(connection: HttpURLConnection) {
        val encoding = connection.getHeaderField("Content-Encoding")?.trim()
        if (!encoding.isNullOrEmpty() && !encoding.equals("identity", ignoreCase = true)) {
            throw IOException("Server ignored the requested identity encoding")
        }
    }

    /** Some servers label a fragment HTTP 200 even when retrying without Range. */
    private fun requireWholeResponse(connection: HttpURLConnection) {
        val code = connection.responseCode
        if (code !in 200..299 || code == HttpURLConnection.HTTP_PARTIAL) throw DownloadHttpException(code)
        if (connection.getHeaderField("Content-Range") != null) throw IOException("Full response carries Content-Range")
        requireIdentityEncoding(connection)
    }

    private class ResumeRejected(message: String) : IOException(message)

    private fun sameOrigin(first: URL, second: URL): Boolean =
        first.protocol.equals(second.protocol, true) && first.host.equals(second.host, true) &&
            (if (first.port >= 0) first.port else first.defaultPort) ==
            (if (second.port >= 0) second.port else second.defaultPort)

    private fun parseContentRangeTotal(value: String?): Long {
        val match = CONTENT_RANGE_WITH_TOTAL.matchEntire(value?.trim().orEmpty()) ?: return 0L
        return match.groupValues[3].toLongOrNull()?.takeIf { it > 0L } ?: 0L
    }

    private fun parseContentRange(value: String?): LongRange? {
        val match = CONTENT_RANGE_WITH_TOTAL.matchEntire(value?.trim().orEmpty()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        return if (start >= 0L && end >= start) start..end else null
    }

    private data class RangeProbe(
        val totalBytes: Long,
        val supportsRanges: Boolean,
        val validator: String?,
        val entityUrl: String,
        val fullResponse: HttpURLConnection? = null,
    )

    private companion object {
        const val TAG = "HttpDownloadEngine"
        const val CONNECT_TIMEOUT_MS = 30_000
        const val READ_TIMEOUT_MS = 30_000
        const val BUFFER_SIZE_BYTES = 64 * 1024
        const val PROGRESS_INTERVAL_NANOS = 200_000_000L
        const val MAX_REDIRECTS = 5
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        val CONTENT_RANGE_WITH_TOTAL = Regex(
            "bytes\\s+(\\d+)-(\\d+)/(\\d+)",
            RegexOption.IGNORE_CASE,
        )
    }
}

/** Pure range math kept separate so boundary cases can be covered without network I/O. */
internal object DownloadRanges {
    private const val MIN_BYTES_PER_THREAD = 1024L * 1024L

    fun effectiveThreadCount(totalBytes: Long, requestedThreads: Int): Int {
        if (totalBytes <= 0L) return 1
        val usefulThreads = (totalBytes / MIN_BYTES_PER_THREAD).coerceAtLeast(1L)
        return minOf(
            DownloadSettingsRepository.normalizeThreadCount(requestedThreads).toLong(),
            usefulThreads,
            totalBytes,
        ).toInt().coerceAtLeast(1)
    }

    fun split(totalBytes: Long, threadCount: Int): List<LongRange> {
        if (totalBytes <= 0L) return emptyList()
        val count = threadCount.coerceIn(1, MAX_DOWNLOAD_THREADS)
            .coerceAtMost(totalBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        val baseSize = totalBytes / count
        val remainder = totalBytes % count
        var nextStart = 0L
        return List(count) { index ->
            val length = baseSize + if (index < remainder) 1L else 0L
            val range = nextStart..(nextStart + length - 1L)
            nextStart = range.last + 1L
            range
        }
    }
}

internal class DownloadLinkMismatch : IOException("The replacement cannot resume these partial files")

internal class DownloadHttpException(val code: Int) : IOException("Download returned HTTP $code") {
    /** A server/network condition that may clear; the manager retries these without losing parts. */
    val isTransient: Boolean get() = code in TRANSIENT_CODES

    private companion object {
        val TRANSIENT_CODES = setOf(408, 429, 500, 502, 503, 504)
    }
}

/** Bounded [HttpDownloadEngine.fetchTo] overflow; [declared] distinguishes Content-Length from streamed bytes. */
internal class DownloadSizeLimitException(val maxBytes: Int, val declared: Boolean) :
    IOException("Resource exceeds $maxBytes bytes")
