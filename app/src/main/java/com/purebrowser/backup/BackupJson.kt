package com.purebrowser.backup

import java.security.MessageDigest

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PushbackReader
import java.io.Reader
import java.nio.charset.CodingErrorAction
import org.json.JSONArray
import org.json.JSONObject

/** File boundary shared by plain backups and encrypted envelopes. */
internal object BackupJson {
    /** Strict UTF-8, allowing a single leading byte order mark. */
    fun source(input: InputStream): Reader {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val reader = PushbackReader(InputStreamReader(input, decoder), 1)
        val first = reader.read()
        if (first >= 0 && first != 0xfeff) reader.unread(first)
        return reader
    }

    /** Counts what one pass consumed, so two passes can prove they read the same bytes. */
    class Counted(private val input: InputStream) : InputStream() {
        var bytes = 0L
            private set
        private val digest = MessageDigest.getInstance("SHA-256")

        override fun read(): Int = input.read().also {
            if (it >= 0) { bytes++; digest.update(it.toByte()) }
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            input.read(buffer, offset, length).also {
                if (it > 0) { bytes += it; digest.update(buffer, offset, it) }
            }
        fun digest(): ByteArray = digest.digest()
        override fun close() = input.close()
    }

    /** Discard extension fields with the same nesting budget as known values. */
    fun skip(reader: JsonReader, depth: Int) {
        require(depth <= 128) { "Backup JSON is nested too deeply" }
        when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                while (reader.hasNext()) { reader.nextName(); skip(reader, depth + 1) }
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                while (reader.hasNext()) skip(reader, depth + 1)
                reader.endArray()
            }
            else -> reader.skipValue()
        }
    }

    fun fields(reader: JsonReader, depth: Int, names: Set<String>): JSONObject = JSONObject().apply {
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            if (name in names) put(name, value(reader, depth + 1)) else skip(reader, depth + 1)
        }
        reader.endObject()
    }

    /** Materialises one value; the depth bound keeps a crafted file off the call stack. */
    fun value(reader: JsonReader, depth: Int): Any {
        require(depth <= 128) { "Backup JSON is nested too deeply" }
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                reader.beginObject()
                while (reader.hasNext()) put(reader.nextName(), value(reader, depth + 1))
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                reader.beginArray()
                while (reader.hasNext()) put(value(reader, depth + 1))
                reader.endArray()
            }
            JsonToken.STRING -> reader.nextString()
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
            JsonToken.NUMBER -> reader.nextString().let { number ->
                number.toLongOrNull() ?: number.toDouble().also { require(it.isFinite()) }
            }
            else -> error("Invalid backup JSON")
        }
    }

    /** Writes a tree as JSON; it is walked, never turned into a string first. */
    fun write(value: Any?, writer: JsonWriter) {
        when (value) {
            null, JSONObject.NULL -> writer.nullValue()
            is JSONObject -> {
                writer.beginObject()
                value.keys().forEach { name -> writer.name(name); write(value.get(name), writer) }
                writer.endObject()
            }
            is JSONArray -> {
                writer.beginArray()
                for (index in 0 until value.length()) write(value.get(index), writer)
                writer.endArray()
            }
            is String -> writer.value(value)
            is Boolean -> writer.value(value)
            is Number -> number(value, writer)
            else -> error("Unsupported backup value")
        }
    }

    /**
     * Writes a document to raw bytes. Subtrees without a [LibrarySnapshot] still go through
     * [JsonWriter] unchanged; only the container that actually holds the snapshot is walked here
     * so its canonical UTF-8 bytes can be copied straight to the stream between the ordinary
     * JSON tokens. Output is byte-for-byte what one JsonWriter would have produced.
     */
    fun writeTo(value: Any?, out: OutputStream) {
        when {
            value is LibrarySnapshot -> value.writeTo(out)
            containsSnapshot(value) -> when (value) {
                is JSONObject -> {
                    out.write('{'.code)
                    var first = true
                    for (name in value.keys()) {
                        if (!first) out.write(','.code)
                        first = false
                        writeName(name, out)
                        out.write(':'.code)
                        writeTo(value.get(name), out)
                    }
                    out.write('}'.code)
                }
                is JSONArray -> {
                    out.write('['.code)
                    for (index in 0 until value.length()) {
                        if (index > 0) out.write(','.code)
                        writeTo(value.get(index), out)
                    }
                    out.write(']'.code)
                }
                else -> error("Unsupported backup value")
            }
            value is JSONObject || value is JSONArray -> writeTree(value, out)
            else -> writeScalar(value, out)
        }
    }

    private fun containsSnapshot(value: Any?): Boolean = when (value) {
        is LibrarySnapshot -> true
        is JSONObject -> value.keys().asSequence().any { containsSnapshot(value.get(it)) }
        is JSONArray -> (0 until value.length()).any { containsSnapshot(value.get(it)) }
        else -> false
    }

    /** One independent JsonWriter pass; flushed, never closed, so [out] stays open. */
    private fun writeTree(value: Any?, out: OutputStream) {
        val writer = JsonWriter(OutputStreamWriter(out, Charsets.UTF_8))
        write(value, writer)
        writer.flush()
    }

    /** Scalars at a snapshot-holding container's edge; matches JsonWriter's token text. */
    private fun writeScalar(value: Any?, out: OutputStream) {
        when (value) {
            null, JSONObject.NULL -> out.write("null".toByteArray(Charsets.UTF_8))
            is String -> out.write(quote(value).toByteArray(Charsets.UTF_8))
            is Boolean -> out.write((if (value) "true" else "false").toByteArray(Charsets.UTF_8))
            is Number -> {
                val double = value.toDouble()
                require(double.isFinite()) { "Forbidden numeric value: $value" }
                val long = value.toLong()
                val text = if (double == long.toDouble()) long.toString() else double.toString()
                out.write(text.toByteArray(Charsets.UTF_8))
            }
            else -> error("Unsupported backup value")
        }
    }

    private fun writeName(name: String, out: OutputStream) {
        out.write(quote(name).toByteArray(Charsets.UTF_8))
    }

    /** Escapes a string exactly like JsonWriter.string(). */
    internal fun quote(value: String): String =
        StringBuilder(value.length + 2).apply {
            append('"')
            for (c in value) {
                when (c) {
                    '"', '\\' -> { append('\\'); append(c) }
                    '\t' -> append("\\t")
                    '\b' -> append("\\b")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\u000C' -> append("\\f")
                    '\u2028', '\u2029' -> append(String.format("\\u%04x", c.code))
                    else -> if (c.code <= 0x1f) append(String.format("\\u%04x", c.code)) else append(c)
                }
            }
            append('"')
        }.toString()

    private fun number(value: Number, writer: JsonWriter) {
        val double = value.toDouble()
        require(double.isFinite()) { "Forbidden numeric value: $value" }
        val long = value.toLong()
        // org.json prints an integral double as an integer; keep the same text.
        if (double == long.toDouble()) writer.value(long) else writer.value(double)
    }
}
