package com.purebrowser.network

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale

/** Framing for the single cleartext HTTP exchange owned by a proxy connection. */
internal class ProxyHttpExchange(
    private val method: String,
    fields: List<Pair<String, String>>,
) {
    private val requestedUpgrades = if ("upgrade" in fields.tokens("connection")) fields.tokens("upgrade").toSet() else emptySet()
    private val request = Body.framed(fields, response = false)
    private var response: Body? = null
    private val headers = ByteArrayOutputStream()
    private var delimiter = 0
    private var eagerUpgrade: ByteArray? = null
    var upgraded = false
        private set
    var complete = false
        private set
    val canReadRequest: Boolean get() = upgraded || eagerUpgrade == null

    fun clientBytes(bytes: ByteBuffer, emit: (ByteBuffer) -> Unit) {
        if (upgraded) { emit(bytes); return }
        val start = bytes.position()
        request.consume(bytes)
        emit(bytes.duplicate().apply { position(start); limit(bytes.position()) })
        // Buffer at most one read beyond an upgrade request, then stop reading until 101.
        // Ordinary HTTP keeps observing cancellation, but never forwards a pipelined request.
        if (bytes.hasRemaining() && requestedUpgrades.isNotEmpty()) {
            eagerUpgrade = ByteArray(bytes.remaining()).also(bytes::get)
        }
    }

    fun takeUpgradeBytes(): ByteBuffer? = if (upgraded) eagerUpgrade?.let {
        eagerUpgrade = null
        ByteBuffer.wrap(it)
    } else null

    fun serverBytes(bytes: ByteBuffer, emit: (ByteBuffer) -> Unit) {
        while (bytes.hasRemaining() && !complete) {
            if (upgraded) { emit(bytes); return }
            val body = response
            if (body != null) {
                val start = bytes.position()
                body.consume(bytes)
                emit(bytes.duplicate().apply { position(start); limit(bytes.position()) })
                complete = body.done
                return
            }
            val start = bytes.position()
            while (bytes.hasRemaining() && delimiter != 4) {
                val byte = bytes.get().toInt() and 255
                delimiter = when {
                    byte == (if (delimiter % 2 == 0) 13 else 10) -> delimiter + 1
                    byte == 13 -> 1
                    else -> 0
                }
            }
            val count = bytes.position() - start
            if (headers.size() + count > 64 * 1024) throw IOException("Proxy response headers too large")
            val part = bytes.duplicate().apply { position(start); limit(start + count) }
            while (part.hasRemaining()) headers.write(part.get().toInt())
            if (delimiter != 4) return
            val lines = headers.toString(Charsets.ISO_8859_1.name()).removeSuffix("\r\n\r\n").split("\r\n")
            headers.reset(); delimiter = 0
            val status = lines.first().split(' ', limit = 3)
            val code = status.getOrNull(1)?.toIntOrNull() ?: throw IOException("Invalid proxy response")
            if (status[0] !in listOf("HTTP/1.0", "HTTP/1.1") || code !in 100..599) throw IOException("Invalid proxy response")
            if (lines.first().any { it == '\r' || it == '\n' || it == '\u0000' }) throw IOException("Invalid proxy status line")
            val fields = parseFields(lines.drop(1), response = true)
            if (code == 101) {
                if (requestedUpgrades.isEmpty() || fields.tokens("upgrade").none { it in requestedUpgrades } ||
                    "upgrade" !in fields.tokens("connection")) throw IOException("Unexpected protocol upgrade")
                upgraded = true
                emit(ByteBuffer.wrap((lines.first() + "\r\n" + fields.joinToString("\r\n") { "${it.first}: ${it.second}" } + "\r\n\r\n").toByteArray(Charsets.ISO_8859_1)))
                continue
            }
            val interim = code < 200
            val rewritten = buildString {
                append(lines.first()); append("\r\n")
                fields.filter { it.first != "connection" && it.first != "proxy-connection" }.forEach { (key, value) ->
                    append(key); append(": "); append(value); append("\r\n")
                }
                if (!interim) append("Connection: close\r\n")
                append("\r\n")
            }
            if (!interim) {
                eagerUpgrade = null
                response = if (method == "HEAD" || code == 204 || code == 304) Body(0) else Body.framed(fields, response = true)
                complete = response!!.done
            }
            emit(ByteBuffer.wrap(rewritten.toByteArray(Charsets.ISO_8859_1)))
        }
    }

    fun serverEof() {
        if (!upgraded && response?.endsAtEof != true && !complete) throw IOException("Incomplete proxy response")
        if (!upgraded) complete = true
    }

    /** Consume exactly one body, retaining chunk syntax and trailers on the wire. */
    private class Body(private var remaining: Long, private val chunked: Boolean = false) {
        val endsAtEof: Boolean get() = remaining == -1L && !chunked
        var done = !chunked && remaining == 0L
            private set
        private var state = 0 // size line, data, data CR, data LF, trailers
        private val line = StringBuilder()
        private var trailerBytes = 0

        fun consume(bytes: ByteBuffer) {
            if (!chunked) {
                val count = if (remaining < 0) bytes.remaining() else minOf(remaining, bytes.remaining().toLong()).toInt()
                bytes.position(bytes.position() + count)
                if (remaining >= 0) { remaining -= count; done = remaining == 0L }
                return
            }
            while (bytes.hasRemaining() && !done) {
                if (state == 1) {
                    val count = minOf(remaining, bytes.remaining().toLong()).toInt()
                    bytes.position(bytes.position() + count); remaining -= count
                    if (remaining == 0L) state = 2
                    continue
                }
                val char = (bytes.get().toInt() and 255).toChar()
                when (state) {
                    2 -> { if (char != '\r') throw IOException("Invalid chunk delimiter"); state = 3 }
                    3 -> { if (char != '\n') throw IOException("Invalid chunk delimiter"); state = 0 }
                    else -> {
                        line.append(char)
                        if (line.length > 8192 || (state == 4 && ++trailerBytes > 64 * 1024)) throw IOException("Chunk line too large")
                        if (char == '\n') {
                            if (!line.endsWith("\r\n")) throw IOException("Invalid chunk line")
                            if (state == 4) done = line.length == 2
                            else {
                                val sizeLine = line.toString().removeSuffix("\r\n")
                                val size = if (';' in sizeLine) sizeLine.substringBefore(';').trimEnd(' ', '\t') else sizeLine
                                if (size.isEmpty() || size.any { it !in "0123456789abcdefABCDEF" }) throw IOException("Invalid chunk size")
                                remaining = size.toLongOrNull(16) ?: throw IOException("Chunk too large")
                                state = if (remaining == 0L) 4 else 1
                            }
                            line.setLength(0)
                        }
                    }
                }
            }
        }

        companion object {
            fun framed(fields: List<Pair<String, String>>, response: Boolean): Body {
                val lengths = fields.values("content-length").flatMap { it.split(',') }.map { it.trim() }
                val encodings = fields.tokens("transfer-encoding")
                if (encodings.isNotEmpty()) {
                    if (lengths.isNotEmpty()) throw IOException("Ambiguous HTTP framing")
                    if (encodings.last() == "chunked") return Body(0, chunked = true)
                    if (response) return Body(-1)
                    throw IOException("Unframed request transfer encoding")
                }
                if (lengths.isEmpty()) return Body(if (response) -1 else 0)
                if (lengths.distinct().size != 1 || lengths[0].isEmpty() || lengths[0].any { it !in '0'..'9' }) throw IOException("Invalid content length")
                return Body(lengths[0].toLongOrNull() ?: throw IOException("Content length too large"))
            }
        }
    }

    companion object {
        fun parseFields(lines: List<String>, response: Boolean = false): List<Pair<String, String>> = lines.map { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) throw IOException("Invalid proxy header")
            val name = line.substring(0, colon).let { if (response) it.trimEnd(' ', '\t') else it }
            if (name.isEmpty() || name.any { !tokenChar(it) }) throw IOException("Invalid proxy header name")
            val value = line.substring(colon + 1)
            if (value.any { it == '\r' || it == '\n' || it == '\u0000' }) throw IOException("Invalid proxy header value")
            name.lowercase(Locale.ROOT) to value.trim(' ', '\t')
        }
        internal fun tokenChar(char: Char): Boolean = char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "!#$%&'*+-.^_`|~"
        private fun List<Pair<String, String>>.values(key: String) = filter { it.first == key }.map { it.second }
        private fun List<Pair<String, String>>.tokens(key: String) = values(key).flatMap { it.split(',') }
            .map { it.trim(' ', '\t').lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
    }
}
