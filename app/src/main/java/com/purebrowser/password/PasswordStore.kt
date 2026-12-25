package com.purebrowser.password

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import com.purebrowser.core.writeUtf8
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class PasswordState(val ready: Boolean = false, val protected: Boolean = false, val data: PasswordData? = null, val enabled: Boolean = true)

/** One process owner; writes are atomic and publish only after reaching disk. */
class PasswordStore(context: Context, private val keyAlias: String = "pure-browser-passwords") {
    private val file = AtomicFile(File(context.noBackupFilesDir, "passwords.json"))
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(PasswordState())
    val state = mutableState.asStateFlow()
    private var document: JSONObject? = null
    private var key: SecretKey? = null
    private var salt: ByteArray? = null

    suspend fun initialize() = mutex.withLock { withContext(Dispatchers.IO) { load() } }

    private fun load() {
        if (state.value.ready) return
        // openRead restores the committed backup left by an interrupted Android 10 write.
        val exists = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()
        document = if (exists) JSONObject(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) }) else null
        document?.let { require(it.getInt("version") == 1) }
        salt = document?.optString("salt")?.takeIf(String::isNotEmpty)?.let(PasswordCrypto::decode)
        if (salt != null) {
            require(salt!!.size == 16)
            mutableState.value = PasswordState(ready = true, protected = true, enabled = document!!.optBoolean("enabled", true))
        } else {
            key = if (document == null) null else deviceKey(create = false)
            val data = document?.let { decrypt(it, key!!) } ?: PasswordData()
            mutableState.value = PasswordState(ready = true, data = data, enabled = data.enabled)
        }
    }

    suspend fun unlock(password: CharArray) = mutex.withLock { withContext(Dispatchers.IO) {
        load()
        val derived = salt?.let { PasswordCrypto.derive(password, it) } ?: return@withContext
        val data = decrypt(requireNotNull(document), derived)
        key = derived
        mutableState.value = PasswordState(ready = true, protected = true, data = data, enabled = data.enabled)
    } }

    suspend fun lock() = mutex.withLock {
        if (state.value.protected) {
            key = null
            mutableState.value = state.value.copy(data = null)
        }
    }

    suspend fun snapshot(): PasswordData = mutex.withLock { withContext(Dispatchers.IO) {
        load()
        checkNotNull(state.value.data) { "Password vault is locked" }
    } }

    suspend fun update(transform: (PasswordData) -> PasswordData) = mutex.withLock { withContext(Dispatchers.IO) {
        load()
        write(transform(checkNotNull(state.value.data)), activeKey(), salt)
    } }

    /** Caller verifies the current master password before changing/removing protection. */
    suspend fun protect(password: CharArray?) = mutex.withLock { withContext(Dispatchers.IO) {
        load()
        val data = checkNotNull(state.value.data)
        val newSalt = password?.let { PasswordCrypto.salt() }
        val newKey = if (password != null) PasswordCrypto.derive(password, requireNotNull(newSalt)) else deviceKey(create = true)
        write(data, newKey, newSalt)
    } }

    // Import confirmation prepares local ciphertext before any groups are written. It can then
    // survive rotation/background locking without carrying a plaintext vault through the import.
    class PreparedImport internal constructor(internal val text: String, internal val protection: String)
    suspend fun prepareImport(data: PasswordData): PreparedImport = mutex.withLock { withContext(Dispatchers.IO) {
        load()
        PreparedImport(encrypt(PasswordDataCodec.encode(data), activeKey(), salt).toString(), protection())
    } }

    suspend fun applyImport(prepared: PreparedImport) = mutex.withLock { withContext(Dispatchers.IO) {
        load()
        check(prepared.protection == protection()) { "Vault protection changed during import" }
        val root = JSONObject(prepared.text)
        persist(root)
        document = root
        mutableState.value = state.value.copy(data = key?.let { decrypt(root, it) }, enabled = root.getBoolean("enabled"))
    } }

    private fun activeKey(): SecretKey {
        key?.let { return it }
        check(salt == null) { "Password vault is locked" }
        return deviceKey(create = document == null).also { key = it }
    }

    private fun protection() = salt?.let(PasswordCrypto::encode).orEmpty()

    private fun write(data: PasswordData, newKey: SecretKey, newSalt: ByteArray?) {
        val encoded = PasswordDataCodec.encode(data)
        PasswordDataCodec.decode(encoded)
        val root = encrypt(encoded, newKey, newSalt)
        persist(root)
        document = root
        key = newKey
        salt = newSalt
        mutableState.value = PasswordState(true, newSalt != null, data, data.enabled)
    }

    private fun encrypt(data: JSONObject, key: SecretKey, salt: ByteArray?): JSONObject {
        val bytes = data.toString().toByteArray(Charsets.UTF_8)
        return try {
            PasswordCrypto.seal(bytes, key, "pure-browser-vault-1")
                .put("version", 1).put("salt", salt?.let(PasswordCrypto::encode).orEmpty()).put("enabled", data.getBoolean("enabled"))
        } finally { bytes.fill(0) }
    }

    private fun decrypt(root: JSONObject, key: SecretKey): PasswordData {
        val bytes = PasswordCrypto.open(root, key, "pure-browser-vault-1")
        return try { PasswordDataCodec.decode(JSONObject(bytes.toString(Charsets.UTF_8))) }
        finally { bytes.fill(0) }
    }

    private fun persist(root: JSONObject) {
        file.writeUtf8(root.toString())
    }

    private fun deviceKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        check(create) { "Password vault key is unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

}
