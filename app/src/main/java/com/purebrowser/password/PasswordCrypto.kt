package com.purebrowser.password

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import org.json.JSONObject

/** Versioned authenticated encryption shared by the local vault and portable backups. */
object PasswordCrypto {
    private val random = SecureRandom()
    fun salt(): ByteArray = ByteArray(16).also(random::nextBytes)

    fun derive(password: CharArray, salt: ByteArray): SecretKey {
        require(password.isNotEmpty() && salt.size == 16)
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        return try {
            val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try { javax.crypto.spec.SecretKeySpec(encoded, "AES") } finally { encoded.fill(0) }
        } finally { spec.clearPassword() }
    }

    fun seal(data: ByteArray, key: SecretKey, purpose: String): JSONObject {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(purpose.toByteArray(Charsets.UTF_8))
        return JSONObject().put("iv", encode(cipher.iv)).put("data", encode(cipher.doFinal(data)))
    }

    fun open(data: JSONObject, key: SecretKey, purpose: String): ByteArray {
        val iv = decode(data.getString("iv"))
        require(iv.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(purpose.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(decode(data.getString("data")))
    }

    fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun decode(text: String): ByteArray = Base64.getDecoder().decode(text)
}
