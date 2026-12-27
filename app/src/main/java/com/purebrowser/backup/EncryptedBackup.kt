package com.purebrowser.backup

import android.util.JsonReader
import com.purebrowser.password.PasswordCrypto
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** The entire portable payload is protected, including translation keys and script values. */
object EncryptedBackup {
    const val FORMAT = "pure-browser-encrypted-backup"
    // Keep decoded triplets together. Android 10–13 can repeat bytes across a split padded tail.
    private const val DECODE_BUFFER_BYTES = 8190
    private const val VERIFY_BLOCK_BYTES = 64 * 1024
    private const val PURPOSE = "$FORMAT-1"

    fun encode(export: MigrationExport, password: CharArray, out: OutputStream) = encode(export.root, password, out)

    /** Text envelopes remain for the callers that assert on the file they are about to write. */
    fun encode(export: MigrationExport, password: CharArray): String =
        ByteArrayOutputStream().also { encode(export, password, it) }.toString(Charsets.UTF_8.name())

    fun encode(backup: SettingsBackup, password: CharArray): String = ByteArrayOutputStream().also {
        encode(SettingsBackupCodec.encodeRoot(backup, streamingLibrary = true), password, it)
    }.toString(Charsets.UTF_8.name())

    internal fun encodeForTest(
        backup: SettingsBackup,
        password: CharArray,
        deriveKey: (CharArray, ByteArray) -> javax.crypto.SecretKey,
    ): String = ByteArrayOutputStream().also {
        encode(SettingsBackupCodec.encodeRoot(backup, streamingLibrary = true), password, it, deriveKey)
    }.toString(Charsets.UTF_8.name())

    /**
     * Writes the envelope straight to [out]: the document is streamed into the cipher and the
     * ciphertext is base64 encoded as it is produced, so neither is ever held whole. The header
     * precedes the payload so a reader can decrypt while it streams.
     */
    private fun encode(
        root: JSONObject,
        password: CharArray,
        out: OutputStream,
        deriveKey: (CharArray, ByteArray) -> javax.crypto.SecretKey = PasswordCrypto::derive,
    ) {
        val salt = PasswordCrypto.salt()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt))
        cipher.updateAAD(PURPOSE.toByteArray(Charsets.UTF_8))
        out.write(
            """{"format":"$FORMAT","version":1,"salt":"${PasswordCrypto.encode(salt)}","iv":"${PasswordCrypto.encode(cipher.iv)}","data":""""
                .toByteArray(Charsets.UTF_8),
        )
        val payload = Base64.getEncoder().wrap(object : OutputStream() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, offset: Int, length: Int) = out.write(b, offset, length)
            override fun flush() = out.flush()
            /** The caller's stream stays open; only the encoder's own tail is finished. */
            override fun close() = flush()
        })
        val plaintext = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, offset: Int, length: Int) {
                cipher.update(b, offset, length)?.takeIf { it.isNotEmpty() }?.let { payload.write(it) }
            }
        }
        // Subtrees are written with JsonWriter as before; the library snapshot is already
        // canonical UTF-8 JSON and goes straight into the cipher without a tree or a String.
        BackupJson.writeTo(root, plaintext)
        payload.write(cipher.doFinal())
        payload.close()
        out.write("\"}".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    /** Authenticate before parsing. A provider can change its bytes between opens, even at equal length. */
    fun decode(open: () -> InputStream, password: CharArray): SettingsBackup =
        decodeInternal(open, password, PasswordCrypto::derive)

    internal fun decodeForTest(
        text: String,
        password: CharArray,
        deriveKey: (CharArray, ByteArray) -> javax.crypto.SecretKey,
    ): SettingsBackup = decodeInternal({ text.byteInputStream() }, password, deriveKey)

    private fun decodeInternal(
        open: () -> InputStream,
        password: CharArray,
        deriveKey: (CharArray, ByteArray) -> javax.crypto.SecretKey,
    ): SettingsBackup {
        val key = ImportKey(password, deriveKey)
        val hashes = ArrayList<ByteArray>()
        // A data-first envelope needs one header-only scan before the two decryptions.
        fun authenticate(): Boolean = open().use { input ->
            val plain = Plaintext(input, key)
            if (!plain.open()) return@use false
            val buffer = ByteArray(VERIFY_BLOCK_BYTES)
            val digest = MessageDigest.getInstance("SHA-256")
            while (true) {
                val count = readBlock(plain, buffer)
                if (count == 0) break
                digest.update(buffer, 0, count)
                hashes.add(digest.digest())
            }
            true
        }
        if (!authenticate()) require(authenticate())
        return open().use { input ->
            val plain = Plaintext(input, key)
            require(plain.open())
            val verified = VerifiedBlocks(plain, hashes)
            SettingsBackupCodec.decode(JsonReader(BackupJson.source(verified)))
        }
    }

    private fun readBlock(input: InputStream, buffer: ByteArray): Int {
        var used = 0
        while (used < buffer.size) {
            val n = input.read(buffer, used, buffer.size - used)
            if (n < 0) break
            require(n > 0) { "Empty backup read" }
            used += n
        }
        return used
    }

    /** Expose only chunks identical to those covered by the first pass's successful GCM tag. */
    private class VerifiedBlocks(private val input: InputStream, private val hashes: List<ByteArray>) : InputStream() {
        private val block = ByteArray(VERIFY_BLOCK_BYTES)
        private val digest = MessageDigest.getInstance("SHA-256")
        private var index = 0
        private var size = 0
        private var position = 0

        private fun availableBlock(): Boolean {
            if (position < size) return true
            position = 0
            size = readBlock(input, block)
            if (size == 0) {
                require(index == hashes.size) { "The backup file changed while it was read" }
                return false
            }
            digest.update(block, 0, size)
            require(index < hashes.size && digest.digest().contentEquals(hashes[index++])) {
                "The backup file changed while it was read"
            }
            return true
        }

        override fun read(): Int = if (availableBlock()) block[position++].toInt() and 0xff else -1

        override fun read(target: ByteArray, off: Int, length: Int): Int {
            if (length == 0) return 0
            if (!availableBlock()) return -1
            val count = minOf(length, size - position)
            System.arraycopy(block, position, target, off, count)
            position += count
            return count
        }
    }

    fun decode(text: String, password: CharArray): SettingsBackup = decode({ text.byteInputStream() }, password)

    /** Whether the file is an envelope; the payload is skipped, never buffered. */
    fun isEnvelope(input: InputStream): Boolean {
        val scanner = EnvelopeScanner(input)
        scanner.begin()
        while (true) {
            when (scanner.nextName() ?: return false) {
                "format" -> return scanner.string() == FORMAT
                else -> scanner.skipValue()
            }
        }
    }

    private class ImportKey(
        private val password: CharArray,
        private val deriveKey: (CharArray, ByteArray) -> javax.crypto.SecretKey = PasswordCrypto::derive,
    ) {
        var header: Pair<String, String>? = null
            private set
        private lateinit var key: javax.crypto.SecretKey

        fun forHeader(salt: String, iv: String): javax.crypto.SecretKey {
            val current = salt to iv
            if (header == null) {
                key = deriveKey(password, PasswordCrypto.decode(salt))
                header = current
            } else require(header == current) { "The backup file changed while it was read" }
            return key
        }
    }

    private class Plaintext(input: InputStream, private val key: ImportKey) : InputStream() {
        private val scanner = EnvelopeScanner(input)
        private val ciphertext = ByteArray(DECODE_BUFFER_BYTES)
        private var cipher: Cipher? = null
        private var payload: InputStream? = null
        private var raw: Payload? = null
        private var chunk: ByteArray? = null
        private var offset = 0
        private var done = false
        private var payloadSeen = false
        private var format: String? = null
        private var version: Long? = null
        private var salt: String? = null
        private var iv: String? = null

        private val one = ByteArray(1)
        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff

        override fun read(target: ByteArray, off: Int, length: Int): Int {
            if (length == 0) return 0
            while (true) {
                val ready = chunk
                if (ready != null && offset < ready.size) {
                    val count = minOf(length, ready.size - offset)
                    System.arraycopy(ready, offset, target, off, count)
                    offset += count
                    return count
                }
                if (done) return -1
                val count = payload!!.read(ciphertext)
                require(count != 0) { "Empty backup read" }
                chunk = if (count < 0) {
                    done = true
                    drainPayload()
                    header()
                    scanner.end()
                    verifyEnvelope()
                    cipher!!.doFinal()
                } else {
                    cipher!!.update(ciphertext, 0, count)
                }
                offset = 0
            }
        }

        /** Reads the fields up to the payload; true when the payload is still to be streamed. */
        private fun header(): Boolean {
            var name = scanner.nextName()
            while (name != null) {
                when (name) {
                    "format" -> { require(format == null); format = scanner.string() }
                    "version" -> { require(version == null); version = scanner.number() }
                    "salt" -> { require(salt == null); salt = scanner.string() }
                    "iv" -> { require(iv == null); iv = scanner.string() }
                    "data" -> {
                        require(!payloadSeen) { "Duplicate backup payload" }
                        payloadSeen = true
                        val material = if (salt != null && iv != null) salt!! to iv!! else key.header
                        if (material == null) {
                            scanner.skipValue()
                        } else {
                            scanner.beginString()
                            val source = Payload(scanner)
                            raw = source
                            start(material.first, material.second)
                            payload = Base64.getDecoder().wrap(source)
                            return true
                        }
                    }
                    else -> scanner.skipValue()
                }
                name = scanner.nextName()
            }
            return false
        }

        /** A padded payload can end the decoder before its closing quote is read. */
        private fun drainPayload() {
            require(raw!!.read() == -1) { "Trailing data in backup payload" }
        }

        fun open(): Boolean {
            scanner.begin()
            if (header()) return true
            scanner.end()
            verifyEnvelope()
            return false
        }

        private fun verifyEnvelope() {
            require(format == FORMAT && version == 1L) { "Unsupported backup envelope" }
            require(payloadSeen && salt != null && iv != null) { "Incomplete backup envelope" }
            key.forHeader(salt!!, iv!!)
        }

        private fun start(salt: String, iv: String) {
            val nonce = PasswordCrypto.decode(iv)
            require(nonce.size == 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key.forHeader(salt, iv), GCMParameterSpec(128, nonce))
            cipher.updateAAD(PURPOSE.toByteArray(Charsets.UTF_8))
            this.cipher = cipher
        }
    }

    /** The payload string as bytes; the base64 alphabet is ASCII, anything else is a corrupt file. */
    private class Payload(private val scanner: EnvelopeScanner) : InputStream() {
        private val chars = CharArray(8 * 1024)
        private var index = 0
        private var size = 0

        override fun read(): Int {
            if (size < 0) return -1
            while (index == size) {
                size = scanner.stringChunk(chars)
                index = 0
                if (size < 0) return -1
            }
            return chars[index++].code.also { require(it < 0x80) { "Invalid backup payload" } }
        }
    }

    /**
     * The smallest JSON reader that can stream the envelope: the header fields are short enough
     * to buffer, while the payload is handed out in chunks so it never becomes a string.
     */
    private class EnvelopeScanner(input: InputStream) {
        private val reader = BackupJson.source(input)
        private val buffer = CharArray(8 * 1024)
        private var position = 0
        private var limit = 0
        private var comma = false
        private var stringDone = false

        fun begin() {
            skipSpace()
            expect('{')
        }

        /** The next field name, or null once the object ends. */
        fun nextName(): String? {
            skipSpace()
            if (peek() == '}'.code) {
                next()
                return null
            }
            if (comma) expect(',')
            comma = true
            val name = string()
            skipSpace()
            expect(':')
            return name
        }

        fun string(limit: Int = 1024): String {
            beginString()
            val out = StringBuilder()
            val buffer = CharArray(256)
            while (true) {
                val count = stringChunk(buffer)
                if (count < 0) return out.toString()
                out.append(buffer, 0, count)
                require(out.length <= limit) { "Invalid backup envelope" }
            }
        }

        fun number(): Long {
            val text = literal()
            return text.toLongOrNull() ?: throw IllegalArgumentException("Invalid backup envelope")
        }

        fun beginString() {
            skipSpace()
            expect('"')
            stringDone = false
        }

        /** Up to [buffer].size characters of the string value; -1 once its closing quote is read. */
        fun stringChunk(buffer: CharArray): Int {
            if (stringDone) return -1
            var size = 0
            while (size < buffer.size) {
                val c = next()
                require(c >= 0x20) { "Invalid backup envelope" }
                if (c == '"'.code) {
                    stringDone = true
                    return size
                }
                buffer[size++] = if (c == '\\'.code) escape() else c.toChar()
            }
            return size
        }

        fun skipValue(depth: Int = 0) {
            require(depth <= 128) { "Backup JSON is nested too deeply" }
            skipSpace()
            when (peek()) {
                '{'.code -> {
                    next()
                    var first = true
                    while (true) {
                        skipSpace()
                        if (peek() == '}'.code) {
                            next()
                            return
                        }
                        if (!first) expect(',')
                        first = false
                        string()
                        skipSpace()
                        expect(':')
                        skipValue(depth + 1)
                    }
                }
                '['.code -> {
                    next()
                    var first = true
                    while (true) {
                        skipSpace()
                        if (peek() == ']'.code) {
                            next()
                            return
                        }
                        if (!first) expect(',')
                        first = false
                        skipValue(depth + 1)
                    }
                }
                '"'.code -> {
                    beginString()
                    val buffer = CharArray(8 * 1024)
                    while (stringChunk(buffer) >= 0) Unit
                }
                else -> literal()
            }
        }

        /** Only whitespace may follow the document. */
        fun end() {
            skipSpace()
            require(next() < 0) { "Invalid backup envelope" }
        }

        private fun literal(): String {
            skipSpace()
            val out = StringBuilder()
            while (true) {
                val c = peek()
                if (c < 0 || c <= 0x20 || c == ','.code || c == '}'.code || c == ']'.code) break
                require(out.length < MAX_LITERAL_CHARS) { "Invalid backup envelope literal" }
                out.append(next().toChar())
            }
            val text = out.toString()
            require(text == "true" || text == "false" || text == "null" || NUMBER.matches(text)) { "Invalid backup envelope" }
            return text
        }

        private fun escape(): Char = when (val c = next()) {
            '"'.code, '\\'.code, '/'.code -> c.toChar()
            'b'.code -> '\b'
            'f'.code -> '\u000C'
            'n'.code -> '\n'
            'r'.code -> '\r'
            't'.code -> '\t'
            'u'.code -> {
                var value = 0
                repeat(4) { value = value * 16 + digit(next()) }
                value.toChar()
            }
            else -> throw IllegalArgumentException("Invalid backup envelope")
        }

        private fun digit(c: Int): Int = when (c) {
            in '0'.code..'9'.code -> c - '0'.code
            in 'a'.code..'f'.code -> c - 'a'.code + 10
            in 'A'.code..'F'.code -> c - 'A'.code + 10
            else -> throw IllegalArgumentException("Invalid backup envelope")
        }

        private fun next(): Int = peek().also { if (it >= 0) position++ }

        private fun peek(): Int {
            if (position == limit) {
                limit = reader.read(buffer)
                position = 0
            }
            return if (limit < 0) -1 else buffer[position].code
        }

        private fun skipSpace() {
            while (true) {
                val c = peek()
                if (c == ' '.code || c == '\n'.code || c == '\r'.code || c == '\t'.code) next() else return
            }
        }

        private fun expect(c: Char) {
            require(next() == c.code) { "Invalid backup envelope" }
        }

        private companion object {
            const val MAX_LITERAL_CHARS = 1024
            val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
        }
    }
}
