package com.purebrowser.backup

import java.io.InputStream
import java.io.OutputStream
import org.json.JSONObject

/**
 * The bookmark/history library as compact, canonical UTF-8 JSON bytes split into fixed chunks.
 *
 * The document has the same shape the library always had:
 * `{"bookmark_folders":[[...],...],"bookmarks":[[...],...],"history":[[...],...]}`.
 * It never exists as one `String`, one `ByteArray` or one org.json tree, so a 20k/100k library
 * costs roughly its encoded size instead of millions of boxed Java objects. The bytes are
 * immutable once the snapshot is handed out; writers copy them straight to the stream.
 */
class LibrarySnapshot internal constructor(
    internal val chunks: List<ByteArray>,
    val byteSize: Long,
) {
    /** Raw UTF-8 JSON bytes, exactly as they appear inside the external backup document. */
    fun writeTo(out: OutputStream) {
        for (chunk in chunks) out.write(chunk)
    }

    internal fun inputStream(): InputStream = ChunkInput(chunks)

    internal fun toJsonObject(): JSONObject = JSONObject(toString())

    override fun toString(): String = inputStream().bufferedReader(Charsets.UTF_8).use { it.readText() }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LibrarySnapshot || byteSize != other.byteSize) return false
        var ai = 0
        var ao = 0
        var bi = 0
        var bo = 0
        while (true) {
            while (ai < chunks.size && ao == chunks[ai].size) { ai++; ao = 0 }
            while (bi < other.chunks.size && bo == other.chunks[bi].size) { bi++; bo = 0 }
            val a = ai < chunks.size
            val b = bi < other.chunks.size
            if (!a || !b) return a == b
            if (chunks[ai][ao] != other.chunks[bi][bo]) return false
            ao++
            bo++
        }
    }

    override fun hashCode(): Int {
        var hash = 1
        for (chunk in chunks) for (byte in chunk) hash = 31 * hash + byte
        return hash
    }
}

/** Accumulates bytes in fixed-size chunks so growing a document never copies it. */
internal class ChunkedOutput(private val chunkSize: Int = 64 * 1024) : OutputStream() {
    private val chunks = ArrayList<ByteArray>()
    private var current = ByteArray(0)
    private var used = 0
    var size = 0L
        private set

    private fun nextChunk() {
        if (current.isNotEmpty()) chunks.add(current)
        current = ByteArray(chunkSize)
        used = 0
    }

    private fun ensureWritable() {
        if (used == current.size) nextChunk()
    }

    override fun write(b: Int) {
        ensureWritable()
        current[used++] = b.toByte()
        size++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var offset = off
        var remaining = len
        while (remaining > 0) {
            ensureWritable()
            val count = minOf(remaining, current.size - used)
            System.arraycopy(b, offset, current, used, count)
            used += count
            offset += count
            remaining -= count
            size += count
        }
    }

    /** The caller's stream stays open; the snapshot is assembled after the writer is flushed. */
    override fun close() = Unit

    fun toSnapshot(): LibrarySnapshot {
        val result = ArrayList<ByteArray>(chunks.size + 1)
        result.addAll(chunks)
        if (used > 0) result.add(if (used == current.size) current else current.copyOf(used))
        return LibrarySnapshot(result, size)
    }
}

/** Reads a snapshot chunk by chunk without ever joining it into one array. */
private class ChunkInput(private val chunks: List<ByteArray>) : InputStream() {
    private var index = 0
    private var position = 0

    override fun read(): Int {
        while (index < chunks.size) {
            val chunk = chunks[index]
            if (position < chunk.size) return chunk[position++].toInt() and 0xff
            index++
            position = 0
        }
        return -1
    }

    override fun read(target: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (index < chunks.size) {
            val chunk = chunks[index]
            if (position < chunk.size) {
                val count = minOf(len, chunk.size - position)
                System.arraycopy(chunk, position, target, off, count)
                position += count
                return count
            }
            index++
            position = 0
        }
        return -1
    }

    override fun available(): Int {
        var remaining = 0
        var i = index
        var pos = position
        while (i < chunks.size) {
            remaining += chunks[i].size - pos
            i++
            pos = 0
        }
        return remaining
    }
}
