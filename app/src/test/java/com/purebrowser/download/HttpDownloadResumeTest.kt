package com.purebrowser.download

import android.app.Application
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HttpDownloadResumeTest {
    private val body = ByteArray(3 * 1024 * 1024 + 137) { (it % 251).toByte() }
    private val requests = ConcurrentLinkedQueue<Pair<String?, String?>>()
    private var server: HttpServer? = null
    private val directory = Files.createTempDirectory("pure-resume").toFile()
    private val headers = DownloadRequestHeaders("Pure/Test", null, null)

    @After fun cleanup() { server?.stop(0); directory.deleteRecursively() }

    private fun start(
        etag: String = "\"stable\"",
        ignoreResume: Boolean = false,
        encoding: String? = null,
        rejectProbe: Boolean = false,
        rejectProbeCode: Int = 405,
        rejectResumeCode: Int? = null,
    ): String {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/file") { exchange ->
                val range = exchange.requestHeaders.getFirst("Range")
                val validator = exchange.requestHeaders.getFirst("If-Range")
                requests += range to validator
                if (validator != null && rejectResumeCode != null) {
                    exchange.sendResponseHeaders(rejectResumeCode, -1)
                    exchange.close()
                    return@createContext
                }
                if (rejectProbe && range != null) {
                    exchange.sendResponseHeaders(rejectProbeCode, -1)
                    exchange.close()
                    return@createContext
                }
                exchange.responseHeaders.add("ETag", etag)
                encoding?.let { exchange.responseHeaders.add("Content-Encoding", it) }
                val useRange = range != null && !(ignoreResume && validator != null)
                val (first, last) = if (useRange) range!!.removePrefix("bytes=").split('-').map { it.toInt() }
                    else listOf(0, body.lastIndex)
                if (useRange) exchange.responseHeaders.add("Content-Range", "bytes $first-$last/${body.size}")
                exchange.sendResponseHeaders(if (useRange) 206 else 200, (last - first + 1).toLong())
                runCatching { exchange.responseBody.use { it.write(body, first, last - first + 1) } }
            }
            start()
        }
        return "http://127.0.0.1:${server!!.address.port}/file"
    }

    private fun merged(payload: DownloadPayload): ByteArray = java.io.ByteArrayOutputStream().use { output ->
        payload.parts.forEach { output.write(it.readBytes()) }; output.toByteArray()
    }

    @Test fun interruptedLinkReplacementKeepsThePreviousCheckpointReadable() {
        val original = "https://example.org/file"
        val next = "https://example.org/new"
        val previous = DownloadCheckpoint(DownloadCheckpoint.digest(original), 8192, "\"stable\"", 1)
        val replacement = DownloadCheckpoint(DownloadCheckpoint.digest(next), 8192, "\"stable\"", 1)
        previous.save(directory)
        replacement.stage(directory)
        assertEquals(previous, DownloadCheckpoint.read(directory, original))
        assertEquals(null, DownloadCheckpoint.read(directory, next))

        replacement.commit(directory)
        assertEquals(replacement, DownloadCheckpoint.read(directory, next))
        assertEquals(null, DownloadCheckpoint.read(directory, original))
    }

    @Test fun rateLimitedResumeKeepsTheCheckpointAndDoesNotRequestAFullBody() = runBlocking {
        val url = start(rejectResumeCode = 429)
        val checkpoint = DownloadCheckpoint(DownloadCheckpoint.digest(url), body.size.toLong(), "\"stable\"", 1)
        checkpoint.save(directory)
        val saved = body.copyOfRange(0, 1234)
        File(directory, "part-0").writeBytes(saved)
        try {
            HttpDownloadEngine().download(url, headers, 1, directory) { _, _, _ -> }
            fail("Rate-limited transfer restarted")
        } catch (error: DownloadHttpException) {
            assertEquals(429, error.code)
            assertTrue(error.isTransient)
        }
        assertEquals(listOf("bytes=0-0", "bytes=1234-${body.lastIndex}"), requests.map { it.first })
        assertArrayEquals(saved, File(directory, "part-0").readBytes())
        assertEquals(checkpoint, DownloadCheckpoint.read(directory, url))
    }

    @Test fun rateLimitedReplacementKeepsItsHttpFailureAndRetainedBytes() = runBlocking {
        val url = start(rejectResumeCode = 429)
        val oldUrl = "$url?old"
        val checkpoint = DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 1)
        checkpoint.save(directory)
        val saved = body.copyOfRange(0, 1234)
        File(directory, "part-0").writeBytes(saved)
        try {
            HttpDownloadEngine().replacementCheckpoint(oldUrl, url, headers, directory)
            fail("Rate-limited replacement accepted")
        } catch (error: DownloadHttpException) {
            assertEquals(429, error.code)
            assertTrue(error.isTransient)
        }
        try {
            HttpDownloadEngine().resumeReplacement(url, headers, directory, checkpoint, url) { _, _, _ -> }
            fail("Rate-limited replacement resumed")
        } catch (error: DownloadHttpException) {
            assertEquals(429, error.code)
            assertTrue(error.isTransient)
        }
        assertArrayEquals(saved, File(directory, "part-0").readBytes())
        assertNotNull(DownloadCheckpoint.read(directory, oldUrl))
    }

    @Test fun replacementPreconditionAndRangeRejectionPreservePartsAndReportCannotResume() = runBlocking {
        for (code in listOf(412, 416)) {
            val url = start(rejectResumeCode = code)
            val oldUrl = "$url?old"
            val checkpoint = DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 1)
            checkpoint.save(directory)
            val saved = body.copyOfRange(0, 1234)
            File(directory, "part-0").writeBytes(saved)
            val engine = HttpDownloadEngine()
            try { engine.replacementCheckpoint(oldUrl, url, headers, directory); fail("HTTP $code accepted") }
            catch (_: DownloadLinkMismatch) { }
            try { engine.resumeReplacement(url, headers, directory, checkpoint, url) { _, _, _ -> }; fail("HTTP $code resumed") }
            catch (_: DownloadLinkMismatch) { }
            assertArrayEquals(saved, File(directory, "part-0").readBytes())
            assertNotNull(DownloadCheckpoint.read(directory, oldUrl))
            server!!.stop(0)
        }
    }

    @Test fun expiredAddressesKeepTheCheckpointAndEverySavedByte() = runBlocking {
        for (code in listOf(401, 403, 404, 410)) {
            val url = start(rejectProbe = true, rejectProbeCode = code)
            DownloadCheckpoint(DownloadCheckpoint.digest(url), body.size.toLong(), "\"stable\"", 1).save(directory)
            val saved = body.copyOfRange(0, 1234)
            val part = File(directory, "part-0").apply { writeBytes(saved) }
            try { HttpDownloadEngine().download(url, headers, 1, directory) { _, _, _ -> }; fail() }
            catch (error: DownloadHttpException) { assertEquals(code, error.code) }
            assertArrayEquals(saved, part.readBytes())
            assertNotNull(DownloadCheckpoint.read(directory, url))
            server!!.stop(0)
        }
    }

    @Test fun newAddressVerifiesAllSavedSegmentsThenDownloadsOnlyMissingRanges() = runBlocking {
        val newUrl = start()
        val oldUrl = "$newUrl?expired"
        val checkpoint = DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 3)
        checkpoint.save(directory)
        val ranges = DownloadRanges.split(checkpoint.total, checkpoint.threads)
        val lengths = listOf(ranges[0].last.toInt() + 1, 777, 0)
        lengths.forEachIndexed { i, length ->
            if (length > 0) File(directory, "part-$i").writeBytes(body.copyOfRange(ranges[i].first.toInt(), ranges[i].first.toInt() + length))
        }
        val engine = HttpDownloadEngine()
        val (updated, entityUrl) = engine.replacementCheckpoint(oldUrl, newUrl, headers, directory)
        assertNotNull(DownloadCheckpoint.read(directory, oldUrl)) // Validation alone never changes ownership.
        assertEquals(listOf("bytes=0-0", "bytes=0-${lengths[0] - 1}", "bytes=${ranges[1].first}-${ranges[1].first + 776}"), requests.map { it.first })
        updated.save(directory)
        requests.clear()
        val payload = engine.resumeReplacement(newUrl, headers, directory, updated, entityUrl) { _, _, _ -> }
        assertArrayEquals(body, merged(payload))
        assertEquals(setOf("bytes=${ranges[1].first + 777}-${ranges[1].last}", "bytes=${ranges[2].first}-${ranges[2].last}"), requests.map { it.first }.toSet())
    }

    @Test fun matchingSizeAndEtagCannotJoinDifferentFiles() = runBlocking {
        val newUrl = start()
        val oldUrl = "$newUrl?old"
        DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 1).save(directory)
        val saved = body.copyOfRange(0, 200_000).also { it[100_000] = (it[100_000] + 1).toByte() }
        File(directory, "part-0").writeBytes(saved)
        try { HttpDownloadEngine().replacementCheckpoint(oldUrl, newUrl, headers, directory); fail() }
        catch (_: DownloadLinkMismatch) { }
        assertArrayEquals(saved, File(directory, "part-0").readBytes())
        assertNotNull(DownloadCheckpoint.read(directory, oldUrl))
        assertNull(DownloadCheckpoint.read(directory, newUrl))
    }

    @Test fun aReplacementThatIgnoresIfRangeDoesNotRestartOrTruncate() = runBlocking {
        val newUrl = start(ignoreResume = true)
        val oldUrl = "$newUrl?old"
        DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 1).save(directory)
        val saved = body.copyOfRange(0, 7000)
        File(directory, "part-0").writeBytes(saved)
        try { HttpDownloadEngine().replacementCheckpoint(oldUrl, newUrl, headers, directory); fail() }
        catch (_: DownloadLinkMismatch) { }
        assertArrayEquals(saved, File(directory, "part-0").readBytes())
        assertNotNull(DownloadCheckpoint.read(directory, oldUrl))
    }

    @Test fun cancellationKeepsValidatedPrefixAndNewEngineResumesOnlyMissingBytes() = runBlocking {
        val url = start()
        try {
            HttpDownloadEngine().download(url, headers, 1, directory) { bytes, _, _ ->
                if (bytes > 0) throw CancellationException("User paused")
            }
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        val prefix = File(directory, "part-0").length()
        assertTrue(prefix in 1 until body.size.toLong())
        assertNotNull(DownloadCheckpoint.read(directory, url))
        requests.clear()
        val payload = HttpDownloadEngine().download(url, headers, 8, directory) { _, _, _ -> }
        assertArrayEquals(body, merged(payload))
        assertEquals(listOf("bytes=0-0", "bytes=$prefix-${body.lastIndex}"), requests.map { it.first })
        assertEquals("\"stable\"", requests.last().second)
        assertEquals(1, payload.actualThreadCount)
    }

    @Test fun processRecoverySkipsCompletedSegmentsAndContinuesPartialSegments() = runBlocking {
        val url = start()
        val ranges = DownloadRanges.split(body.size.toLong(), 3)
        DownloadCheckpoint(DownloadCheckpoint.digest(url), body.size.toLong(), "\"stable\"", 3).save(directory)
        File(directory, "part-0").writeBytes(body.copyOfRange(0, ranges[0].last.toInt() + 1))
        File(directory, "part-1").writeBytes(body.copyOfRange(ranges[1].first.toInt(), ranges[1].first.toInt() + 777))
        val payload = HttpDownloadEngine().download(url, headers, 16, directory) { _, _, _ -> }
        assertEquals(3, payload.actualThreadCount)
        assertArrayEquals(body, merged(payload))
        assertEquals(setOf("bytes=0-0", "bytes=${ranges[1].first + 777}-${ranges[1].last}",
            "bytes=${ranges[2].first}-${ranges[2].last}"), requests.map { it.first }.toSet())
        assertTrue(requests.filter { it.first != "bytes=0-0" }.all { it.second == "\"stable\"" })
    }

    @Test fun changedEntityDiscardsEveryOldByte() = runBlocking {
        val url = start(etag = "\"new\"")
        DownloadCheckpoint(DownloadCheckpoint.digest(url), body.size.toLong(), "\"old\"", 1).save(directory)
        File(directory, "part-0").writeBytes(ByteArray(10000) { 99 })
        val payload = HttpDownloadEngine().download(url, headers, 1, directory) { _, _, _ -> }
        assertArrayEquals(body, merged(payload))
        assertEquals(listOf("bytes=0-0", null), requests.map { it.first })
    }

    @Test fun serverIgnoringIfRangeRestartsWithoutAppendingAFullBody() = runBlocking {
        val url = start(ignoreResume = true)
        DownloadCheckpoint(DownloadCheckpoint.digest(url), body.size.toLong(), "\"stable\"", 1).save(directory)
        File(directory, "part-0").writeBytes(body.copyOfRange(0, 7000))
        val payload = HttpDownloadEngine().download(url, headers, 1, directory) { _, _, _ -> }
        assertArrayEquals(body, merged(payload))
        assertEquals(listOf("bytes=0-0", "bytes=7000-${body.lastIndex}", null), requests.map { it.first })
    }

    @Test fun failedRevalidationKeepsPartialDataForAnotherRetry() = runBlocking {
        val url = start()
        DownloadCheckpoint(DownloadCheckpoint.digest(url), body.size.toLong(), "\"stable\"", 1).save(directory)
        val part = File(directory, "part-0").apply { writeBytes(body.copyOfRange(0, 1234)) }
        server!!.stop(0)
        try { HttpDownloadEngine().download(url, headers, 1, directory) { _, _, _ -> }; fail() }
        catch (_: java.io.IOException) { }
        assertEquals(1234L, part.length())
        assertNotNull(DownloadCheckpoint.read(directory, url))
    }

    @Test fun transientRevalidationFailurePreservesPartialDataForTheRetry() = runBlocking {
        val url = start(rejectProbe = true, rejectProbeCode = 503)
        DownloadCheckpoint(DownloadCheckpoint.digest(url), body.size.toLong(), "\"stable\"", 1).save(directory)
        val part = File(directory, "part-0").apply { writeBytes(ByteArray(1234) { 7 }) }
        try {
            HttpDownloadEngine().download(url, headers, 1, directory) { _, _, _ -> }
            fail("Expected the transient HTTP failure to surface")
        } catch (error: DownloadHttpException) {
            assertTrue(error.isTransient)
        }
        assertEquals(1234L, part.length())
        assertNotNull(DownloadCheckpoint.read(directory, url))
    }

    @Test fun rejectedRevalidationRestartsInsteadOfLeavingTheTaskPinned() = runBlocking {
        val url = start(rejectProbe = true)
        DownloadCheckpoint(DownloadCheckpoint.digest(url), body.size.toLong(), "\"stable\"", 1).save(directory)
        File(directory, "part-0").writeBytes(ByteArray(1234) { 7 })
        val payload = HttpDownloadEngine().download(url, headers, 1, directory) { _, _, _ -> }
        assertArrayEquals(body, merged(payload))
        assertEquals(listOf("bytes=0-0", null), requests.map { it.first })
        // The fresh single-stream transfer writes a new checkpoint for a future resume; it just
        // must not append to the rejected prefix.
        assertEquals(body.size.toLong(), DownloadCheckpoint.read(directory, url)?.total)
    }

    @Test fun encodedResponsesCannotBeSavedAsTheRequestedFile() = runBlocking {
        val url = start(encoding = "gzip")
        try { HttpDownloadEngine().download(url, headers, 1, directory) { _, _, _ -> }; fail() }
        catch (_: java.io.IOException) { }
        assertFalse(File(directory, "part-0").exists())
    }

    @Test fun corruptedCheckpointCannotResumeAnotherUrlOrAnOversizedSegment() {
        DownloadCheckpoint(DownloadCheckpoint.digest("https://example.com/a"), 100, "\"stable\"", 1).save(directory)
        assertNull(DownloadCheckpoint.read(directory, "https://other.example/a"))
        File(directory, "part-0").writeBytes(ByteArray(101))
        assertNull(DownloadCheckpoint.read(directory, "https://example.com/a"))
    }

    /**
     * The sidecar lives beside the partial bytes for as long as a task is paused, so it must not
     * carry the URL: the record JSON is redacted for a private session, and this file would
     * otherwise be a second copy of the same query string, outliving the session.
     */
    @Test fun theSidecarStoresNoUrlOnlyItsDigest() {
        val directory = tempDirectory()
        val url = "https://cdn.example.com/movie.m4s?token=secret-value&user=42"
        DownloadCheckpoint(DownloadCheckpoint.digest(url), 4096, "\"stable\"", 2).save(directory)

        val text = File(directory, "resume.properties").readText()
        assertFalse("the URL must not be written", text.contains("token"))
        assertFalse(text.contains("secret-value"))
        assertFalse(text.contains("cdn.example.com"))

        // Validation still identifies the entity, and only the entity it came from.
        assertNotNull(DownloadCheckpoint.read(directory, url))
        assertNull(DownloadCheckpoint.read(directory, "https://cdn.example.com/movie.m4s?token=other"))
    }

    /** A v1 sidecar is still readable, so an upgrade does not discard bytes someone paused. */
    @Test fun aSidecarWrittenBeforeTheDigestChangeIsStillResumed() {
        val directory = tempDirectory()
        val url = "https://cdn.example.com/file.bin"
        File(directory, "resume.properties").writeText(
            listOf(
                "version=1",
                "url=$url",
                "total=4096",
                "validator=\"stable\"",
                "threads=1",
                "entityUrl=$url",
            ).joinToString("\n", postfix = "\n"),
        )

        val checkpoint = requireNotNull(DownloadCheckpoint.read(directory, url))
        assertEquals(DownloadCheckpoint.digest(url), checkpoint.urlDigest)
        assertEquals(DownloadCheckpoint.digest(url), checkpoint.entityUrlDigest)
        // A different URL is still refused, and the file is rewritten without the URL on the next
        // save, which is what clears the plain text from an upgraded install.
        assertNull(DownloadCheckpoint.read(directory, "https://cdn.example.com/other.bin"))
        checkpoint.save(directory)
        assertFalse(File(directory, "resume.properties").readText().contains("cdn.example.com"))
    }

    private fun tempDirectory(): File {
        val directory = File(
            RuntimeEnvironment.getApplication().noBackupFilesDir,
            "checkpoint-probe-${System.nanoTime()}",
        )
        assertTrue(directory.mkdirs() || directory.isDirectory)
        return directory
    }
}
