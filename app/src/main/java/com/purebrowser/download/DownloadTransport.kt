package com.purebrowser.download

import java.io.File
import java.io.IOException
import java.io.OutputStream

/** A local file, flush/close or checkpoint failure: retrying the network cannot fix it. */
internal class DownloadStorageException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Wraps only the local storage operation [block], leaving input stream read errors untouched. */
internal inline fun <T> localStorage(message: String = "Local download storage failed", block: () -> T): T =
    try {
        block()
    } catch (error: IOException) {
        if (error is DownloadStorageException) throw error
        throw DownloadStorageException(message, error)
    }

/**
 * Streams local output while distinguishing open/write/close failures from source reads inside [block]:
 * a source read error still closes the output (like `use`) but keeps its original exception.
 */
internal inline fun <S : OutputStream, T> withStorageOutput(open: () -> S, block: (S) -> T): T {
    val output = localStorage("Unable to open download temporary file") { open() }
    try {
        val result = block(output)
        localStorage("Unable to close download temporary file") { output.close() }
        return result
    } catch (error: Throwable) {
        runCatching { output.close() }
        throw error
    }
}

/**
 * The half of a task that turns an address into bytes.
 *
 * Everything the rest of the task does — the confirmation, the temporary parts, publishing to
 * MediaStore or a tree, the terminal record, the notification and the way the file opens — is one
 * implementation for every source. Only "where do the bytes come from" differs, so this is the seam:
 * an HTTP range transfer, one FTP stream and a playlist's segments all leave the same thing behind,
 * parts in the task's temporary directory plus the total they add up to.
 *
 * Implementations own their temporary state. A transport that can resume reads what an interrupted
 * attempt left in [tempDirectory]; one that cannot simply overwrites it.
 */
internal interface DownloadTransport {
    suspend fun download(
        url: String,
        headers: DownloadRequestHeaders,
        requestedThreads: Int,
        tempDirectory: File,
        onProgress: (downloaded: Long, total: Long, actualThreads: Int) -> Unit,
    ): DownloadPayload
}

/**
 * Progress at the cadence a task row can use.
 *
 * The HTTP engine reports at most five times a second; a transport that copies its own bytes
 * (FTP) or walks a playlist (HLS) has to hold the same line, because every report republishes the
 * task snapshot and rewrites the list.
 */
internal class TransferProgress(private val report: (Long, Long, Int) -> Unit) {
    private var lastNanos = 0L

    /** Both transports that use this move bytes over one connection. */
    fun update(downloaded: Long, total: Long, force: Boolean = false) {
        val now = System.nanoTime()
        if (!force && now - lastNanos < INTERVAL_NANOS) return
        lastNanos = now
        report(downloaded, total, 1)
    }

    private companion object {
        const val INTERVAL_NANOS = 200_000_000L
    }
}
