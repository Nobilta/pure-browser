package com.purebrowser.backup

import java.io.Closeable

/**
 * Compact JSON writer used only for library snapshots. It writes UTF-8 bytes straight into the
 * chunked output instead of routing every token through android.util.JsonWriter and an
 * OutputStreamWriter; a 20k/100k library is serialised on every export and again on import, and
 * that character-at-a-time path dominated the decode time after the snapshot refactor.
 *
 * The token stream is the same canonical JSON as org.json / JsonWriter: same key order (the
 * caller's), same number text, the same escapes for quotes, backslash, control characters and
 * U+2028/U+2029. Malformed lone surrogates become `?`, like Java's UTF-8 encoder.
 */
internal class SnapshotWriter(private val out: ChunkedOutput) : Closeable {
    private val buffer = ByteArray(16 * 1024)
    private var position = 0
    private val scopes = ArrayList<Scope>(8)

    private class Scope(val objectScope: Boolean) {
        var count = 0
        var afterName = false
    }

    override fun close() = flushBuffer()

    private fun flushBuffer() {
        if (position > 0) {
            out.write(buffer, 0, position)
            position = 0
        }
    }

    private fun byte(value: Int) {
        if (position == buffer.size) flushBuffer()
        buffer[position++] = value.toByte()
    }

    private fun ascii(text: String) {
        for (c in text) byte(c.code)
    }

    private fun beforeValue() {
        val scope = scopes.lastOrNull() ?: return
        if (scope.objectScope) {
            check(scope.afterName) { "A name must precede an object value" }
            scope.afterName = false
        } else if (scope.count++ > 0) {
            byte(','.code)
        }
    }

    private fun open(scope: Scope, marker: Char) {
        beforeValue()
        byte(marker.code)
        scopes.add(scope)
    }

    fun beginObject() = open(Scope(true), '{')

    fun beginArray() = open(Scope(false), '[')

    fun endObject() {
        val scope = scopes.removeAt(scopes.lastIndex)
        check(scope.objectScope && !scope.afterName)
        byte('}'.code)
    }

    fun endArray() {
        val scope = scopes.removeAt(scopes.lastIndex)
        check(!scope.objectScope)
        byte(']'.code)
    }

    fun name(name: String) {
        val scope = scopes.last()
        check(scope.objectScope && !scope.afterName)
        if (scope.count++ > 0) byte(','.code)
        string(name)
        byte(':'.code)
        scope.afterName = true
    }

    fun nullValue() {
        beforeValue()
        ascii("null")
    }

    fun value(value: Boolean) {
        beforeValue()
        ascii(if (value) "true" else "false")
    }

    fun value(value: Long) {
        beforeValue()
        ascii(value.toString())
    }

    fun value(value: Double) {
        beforeValue()
        require(value.isFinite()) { "Forbidden numeric value: $value" }
        ascii(value.toString())
    }

    fun value(value: String) {
        beforeValue()
        string(value)
    }

    private fun string(value: String) {
        byte('"'.code)
        var index = 0
        while (index < value.length) {
            val c = value[index]
            val code = c.code
            when {
                code < 0x80 -> when (c) {
                    '"' -> { byte('\\'.code); byte('"'.code) }
                    '\\' -> { byte('\\'.code); byte('\\'.code) }
                    '\t' -> { byte('\\'.code); byte('t'.code) }
                    '\b' -> { byte('\\'.code); byte('b'.code) }
                    '\n' -> { byte('\\'.code); byte('n'.code) }
                    '\r' -> { byte('\\'.code); byte('r'.code) }
                    '\u000C' -> { byte('\\'.code); byte('f'.code) }
                    else -> if (code < 0x20) unicodeEscape(code) else byte(code)
                }
                code == 0x2028 || code == 0x2029 -> unicodeEscape(code)
                code < 0x800 -> {
                    byte(0xC0 or (code shr 6))
                    byte(0x80 or (code and 0x3F))
                }
                c.isHighSurrogate() && index + 1 < value.length && value[index + 1].isLowSurrogate() -> {
                    val point = Character.toCodePoint(c, value[index + 1])
                    byte(0xF0 or (point shr 18))
                    byte(0x80 or ((point shr 12) and 0x3F))
                    byte(0x80 or ((point shr 6) and 0x3F))
                    byte(0x80 or (point and 0x3F))
                    index++
                }
                c.isSurrogate() -> byte('?'.code)
                else -> {
                    byte(0xE0 or (code shr 12))
                    byte(0x80 or ((code shr 6) and 0x3F))
                    byte(0x80 or (code and 0x3F))
                }
            }
            index++
        }
        byte('"'.code)
    }

    private fun unicodeEscape(code: Int) {
        byte('\\'.code)
        byte('u'.code)
        for (shift in intArrayOf(12, 8, 4, 0)) {
            val digit = (code shr shift) and 0xF
            byte(if (digit < 10) '0'.code + digit else 'a'.code + digit - 10)
        }
    }
}
