package com.purebrowser.webdav

import org.json.JSONObject
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class FloccusDecryptionException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Floccus E2EE envelope (PBKDF2-HMAC-SHA256 + AES-256-GCM) decryption. */
object FloccusCrypto {
    private const val ITERATIONS = 250_000
    private const val KEY_BITS = 256
    private const val IV_BYTES = 16
    private const val TAG_BITS = 128

    fun isEnvelope(text: String): Boolean {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{")) return false
        return runCatching {
            val json = JSONObject(trimmed)
            json.opt("ciphertext") is String && json.opt("salt") is String
        }.getOrDefault(false)
    }

    fun decryptEnvelope(passphrase: String, jsonText: String): String {
        val json = try {
            JSONObject(jsonText)
        } catch (e: Exception) {
            throw FloccusDecryptionException("Invalid Floccus envelope JSON", e)
        }
        val ciphertext = json.opt("ciphertext") as? String
            ?: throw FloccusDecryptionException("Envelope is missing ciphertext")
        val salt = json.opt("salt") as? String
            ?: throw FloccusDecryptionException("Envelope is missing salt")
        return decryptAes(passphrase, ciphertext, salt)
    }

    fun decryptLegacy(passphrase: String, base64Payload: String, fileSalt: String): String =
        decryptAes(passphrase, base64Payload.trim(), fileSalt)

    fun decryptBookmarkPayload(text: String, passphrase: String, fileSalt: String): String {
        if (isEnvelope(text)) return decryptEnvelope(passphrase, text)
        return try {
            decryptLegacy(passphrase, text.trim(), fileSalt)
        } catch (e: FloccusDecryptionException) {
            throw FloccusDecryptionException("Floccus payload is neither a valid envelope nor legacy ciphertext", e)
        }
    }

    fun encryptEnvelope(passphrase: String, xml: String): String {
        require(passphrase.isNotBlank())
        val random = java.security.SecureRandom()
        val salt = ByteArray(64).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val spec = PBEKeySpec(passphrase.toCharArray(), salt.toByteArray(), ITERATIONS, KEY_BITS)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
            finally { spec.clearPassword() }
        val data = xml.toByteArray()
        return try {
            val iv = ByteArray(IV_BYTES).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            JSONObject().put("ciphertext", Base64.getEncoder().encodeToString(iv + cipher.doFinal(data)))
                .put("salt", salt).toString()
        } finally {
            key.fill(0)
            data.fill(0)
        }
    }

    private fun decryptAes(passphrase: String, payloadBase64: String, saltString: String): String {
        var keyBytes: ByteArray? = null
        var plainBytes: ByteArray? = null
        var pbeSpec: PBEKeySpec? = null
        return try {
            val combined = decodeBase64(payloadBase64)
            require(combined.size >= IV_BYTES + 16) { "Ciphertext payload is too short" }
            val iv = combined.copyOfRange(0, IV_BYTES)
            val body = combined.copyOfRange(IV_BYTES, combined.size)

            // Floccus feeds the salt string itself (often hex characters) as UTF-8, never hex-decoded.
            val spec = PBEKeySpec(passphrase.toCharArray(), saltString.toByteArray(Charsets.UTF_8), ITERATIONS, KEY_BITS)
            pbeSpec = spec
            keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            val key = SecretKeySpec(keyBytes, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            val decrypted = cipher.doFinal(body)
            plainBytes = decrypted
            String(decrypted, Charsets.UTF_8)
        } catch (e: FloccusDecryptionException) {
            throw e
        } catch (e: Exception) {
            throw FloccusDecryptionException("Floccus AES-GCM decryption failed", e)
        } finally {
            pbeSpec?.clearPassword()
            keyBytes?.fill(0)
            plainBytes?.fill(0)
        }
    }

    private fun decodeBase64(value: String): ByteArray {
        val trimmed = value.trim()
        return runCatching { Base64.getDecoder().decode(trimmed) }
            .getOrElse {
                runCatching { Base64.getMimeDecoder().decode(trimmed) }
                    .getOrElse { throw FloccusDecryptionException("Invalid base64 ciphertext", it) }
            }
    }
}
