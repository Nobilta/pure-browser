package com.purebrowser.download

import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ArchiveFileSourceTest {
    @Test fun cancellationFromAnotherTaskDoesNotDiscardTheArchive() = runBlocking {
        val file = File.createTempFile("archive", ".mhtml").apply { writeText("saved bytes") }
        val source = ArchiveFileSource(file)
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        try {
            // A stale owner cannot close a source still awaiting confirmation either.
            source.cancel(1L)
            assertTrue(source.start(2L, "archive", file.length()) { chunks.trySend(it) })
            source.cancel(1L)
            assertTrue(source.isTransferring(2L))
            assertTrue(source.requestNext(2L, 0L))
            assertEquals("saved bytes", withTimeout(5_000) { chunks.receive().decodeToString() })
            source.cancel(2L)
            withTimeout(5_000) { while (file.exists()) delay(10) }
            assertFalse(source.isTransferring(2L))
        } finally { source.cancel(); file.delete() }
    }

    @Test fun streamsBoundedSlicesAndRemovesTheTemporaryFile() = runBlocking {
        val bytes = ByteArray(600_000) { (it % 251).toByte() }
        val file = File.createTempFile("archive", ".mhtml").apply { writeBytes(bytes) }
        val source = ArchiveFileSource(file)
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        try {
            assertTrue(source.start(1L, "archive", bytes.size.toLong()) { chunks.trySend(it) })
            val output = ByteArrayOutputStream()
            withTimeout(5_000) {
                while (source.requestNext(1L, output.size().toLong())) {
                    val next = chunks.receive()
                    assertTrue(next.size <= 128 * 1024)
                    output.write(next)
                }
                while (file.exists()) delay(10)
            }
            assertArrayEquals(bytes, output.toByteArray())
            assertFalse(source.isTransferring(1L))
            assertNull(source.failureReason(1L))
        } finally { source.cancel(); file.delete() }
    }

    @Test fun cancelledAndTruncatedSourcesCannotReportSuccess() = runBlocking {
        val file = File.createTempFile("archive", ".mhtml")
        val source = ArchiveFileSource(file)
        try {
            assertTrue(source.start(1L, "archive", 10L) { error("Empty file has no bytes") })
            assertTrue(source.requestNext(1L, 0L))
            withTimeout(5_000) { while (source.isTransferring(1L) || file.exists()) delay(10) }
            assertEquals("read", source.failureReason(1L))
            assertFalse(source.requestNext(1L, 0))
        } finally { source.cancel(); file.delete() }
        val pending = File.createTempFile("archive", ".mhtml")
        val rejected = ArchiveFileSource(pending)
        rejected.cancel()
        withTimeout(5_000) { while (pending.exists()) delay(10) }
        assertFalse(rejected.start(2L, "archive", 10) {})
    }
    @Test fun mismatchedOffsetsAreRejectedAndSinkFailureTerminatesTheSource() = runBlocking {
        val file = File.createTempFile("archive", ".mhtml").apply { writeText("saved bytes") }
        val source = ArchiveFileSource(file)
        try {
            assertTrue(source.start(1L, "archive", file.length()) { throw IllegalStateException("Sink closed") })
            assertFalse(source.requestNext(1L, 3L))
            assertTrue(source.requestNext(1L, 0L))
            withTimeout(5_000) { while (source.isTransferring(1L) || file.exists()) delay(10) }
            assertEquals("read", source.failureReason(1L))
            assertNull(source.failureReason(2L))
        } finally { source.cancel(); file.delete() }
    }

}
