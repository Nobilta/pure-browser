package com.purebrowser.cloud

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.purebrowser.data.commitConfirmed
import com.purebrowser.password.PasswordCrypto
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Secrets for WebDAV and Floccus; never persisted as plaintext and never exported in backups. */
data class CloudSecrets(
    val webdavPassword: String = "",
    val floccusPassphrase: String = "",
    val backupPassword: String = "",
)

internal interface CloudKeyProvider {
    fun getKey(create: Boolean, secondary: Boolean): SecretKey
    fun resetKey(secondary: Boolean) {}
    fun clearCache() {}
}

private object AndroidCloudKeyProvider : CloudKeyProvider {
    private const val KEY_ALIAS = "pure-browser-webdav-keystore"
    private fun alias(secondary: Boolean) = if (secondary) "$KEY_ALIAS-secondary" else KEY_ALIAS
    private var cachedKey: Pair<Boolean, SecretKey>? = null
    private val robolectricKey: SecretKey by lazy {
        SecretKeySpec(ByteArray(32) { (it * 11 + 5).toByte() }, "AES")
    }

    @Synchronized
    override fun clearCache() {
        cachedKey = null
    }

    @Synchronized
    override fun resetKey(secondary: Boolean) {
        cachedKey = null
        if (Build.FINGERPRINT == "robolectric") return
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.deleteEntry(alias(secondary))
    }

    @Synchronized
    override fun getKey(create: Boolean, secondary: Boolean): SecretKey {
        if (Build.FINGERPRINT == "robolectric") return robolectricKey
        cachedKey?.takeIf { it.first == secondary }?.let { return it.second }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias(secondary), null) as? SecretKey)?.let {
            cachedKey = secondary to it
            return it
        }
        check(create) { "WebDAV keystore key is unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias(secondary),
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey().also { cachedKey = secondary to it }
    }
}

/**
 * Keystore AES-256-GCM storage for WebDAV password and Floccus passphrase.
 *
 * All methods are blocking; callers must run them on Dispatchers.IO. Modelled on
 * TranslationSettingsRepository: permanent key loss resets the key and re-encrypts all
 * retained secrets, corrupt ciphertext is isolated per field and can be cleared explicitly,
 * and plaintext byte arrays are wiped immediately.
 */
class CloudSecretStore internal constructor(
    context: Context,
    private val keyProvider: CloudKeyProvider,
    private val sealer: (ByteArray, SecretKey, String) -> JSONObject = { bytes, key, aad -> PasswordCrypto.seal(bytes, key, aad) },
) {
    constructor(context: Context) : this(context, AndroidCloudKeyProvider)

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val settings = CloudSyncSettingsRepository(context)
    private val secondary get() = prefs.getBoolean(SECONDARY, false)

    // The binding and ciphertext share a disk commit. An interrupted account change can
    // require re-entry, but a reader can never use another account's password.
    private fun accountId(cfg: CloudSyncConfig) =
        org.json.JSONArray(listOf(webDavOrigin(cfg.serverUrl), cfg.username)).toString()

    private fun discardMismatchedAccount() {
        val owner = prefs.getString(ACCOUNT, null) ?: return
        if (owner != accountId(settings.load())) {
            prefs.commitConfirmed(secretKeys.associateWith { null })
            failedFields = emptySet()
            lastLoadKeyError = false
        }
    }

    @Volatile var lastLoadKeyError: Boolean = false
        private set
    @Volatile private var failedFields: Set<String> = emptySet()

    internal fun <T> updatingSecrets(
        dav: String? = null, floccus: String? = null, backup: String? = null, account: CloudSyncConfig? = null, commit: () -> T,
    ): T = synchronized(keyProvider) {
        if (dav == null && floccus == null && backup == null) return@synchronized commit()
        discardMismatchedAccount()
        val before = prefs.all
        val previousFailures = failedFields
        val oldSlot = secondary
        writeSecrets(dav, floccus, backup, account?.let(::accountId))
        val result = try {
            commit()
        } catch (e: Exception) {
            try {
                prefs.commitConfirmed((secretKeys + SECONDARY).associateWith { before[it] })
                failedFields = previousFailures
                lastLoadKeyError = previousFailures.isNotEmpty()
            } catch (rollback: Exception) {
                e.addSuppressed(rollback)
            }
            throw e
        }
        // Only retire the previous key after the credentials AND the account settings commit.
        // On cleanup failure the unused slot will be reset before its next rotation.
        if (secondary != oldSlot) {
            try { keyProvider.resetKey(oldSlot) } catch (_: Exception) { keyProvider.clearCache() }
        }
        result
    }

    fun load(): CloudSecrets = synchronized(keyProvider) {
        discardMismatchedAccount()
        val failed = mutableSetOf<String>()
        fun read(field: String): String {
            val enc = prefs.getString(field, null)
            if (enc.isNullOrEmpty()) return ""
            return try {
                val key = keyProvider.getKey(create = false, secondary = secondary)
                val plain = PasswordCrypto.open(JSONObject(enc), key, aad(field))
                try { plain.toString(Charsets.UTF_8).take(MAX_SECRET_LENGTH) } finally { plain.fill(0) }
            } catch (_: Exception) {
                keyProvider.clearCache()
                failed += field
                ""
            }
        }
        val result = CloudSecrets(
            webdavPassword = read(ENC_DAV_PASSWORD),
            floccusPassphrase = read(ENC_FLOCCUS_PASSPHRASE),
            backupPassword = read(ENC_BACKUP_PASSWORD),
        )
        failedFields = failed
        lastLoadKeyError = failed.isNotEmpty()
        result
    }

    /** Null argument leaves the stored field unchanged; empty string clears it. */
    fun save(webdavPassword: String? = null, floccusPassphrase: String? = null, backupPassword: String? = null): Unit =
        updatingSecrets(webdavPassword, floccusPassphrase, backupPassword) {}

    private fun writeSecrets(webdavPassword: String?, floccusPassphrase: String?, backupPassword: String?, owner: String?) {
        val updates = mutableMapOf<String, String>()
        webdavPassword?.let { updates[ENC_DAV_PASSWORD] = it }
        floccusPassphrase?.let { updates[ENC_FLOCCUS_PASSPHRASE] = it }
        backupPassword?.let { updates[ENC_BACKUP_PASSWORD] = it }
        require(updates.values.all { it.length <= MAX_SECRET_LENGTH })
        if (updates.isEmpty()) return
        try {
            val encrypted = sealWithKey(updates, keyProvider.getKey(create = true, secondary = secondary))
            commitFields(encrypted, updates.keys, owner)
        } catch (error: Exception) {
            if (!isPermanentKeyLoss(error)) {
                keyProvider.clearCache()
                throw error
            }
            rebuildAllWithNewKey(updates, owner)
        }
    }

    private fun rebuildAllWithNewKey(updates: Map<String, String>, owner: String?) {
        // Keep the active alias intact until both commits succeed, including failed re-encryption.
        val retained = mutableMapOf(
            ENC_DAV_PASSWORD to readDecryptedOrEmpty(ENC_DAV_PASSWORD),
            ENC_BACKUP_PASSWORD to readDecryptedOrEmpty(ENC_BACKUP_PASSWORD),
            ENC_FLOCCUS_PASSPHRASE to readDecryptedOrEmpty(ENC_FLOCCUS_PASSPHRASE),
        )
        for ((field, value) in updates) retained[field] = value
        val next = !secondary
        keyProvider.resetKey(next)
        val encrypted = sealWithKey(retained, keyProvider.getKey(create = true, secondary = next))
        commitFields(encrypted, retained.keys, owner, next)
    }

    private fun commitFields(encrypted: Map<String, String>, fields: Set<String>, owner: String?, nextSlot: Boolean? = null) {
        prefs.commitConfirmed(buildMap {
            if (nextSlot != null) put(SECONDARY, nextSlot)
            if (owner != null) put(ACCOUNT, owner)
            for (field in fields) put(field, encrypted[field].orEmpty().ifEmpty { null })
        })
        failedFields = failedFields.filterTo(mutableSetOf()) { it in prefs.all && it !in fields }
        lastLoadKeyError = failedFields.isNotEmpty()
    }

    /** Removes only fields that failed decryption (e.g. after an unrecoverable Keystore wipe). */
    fun clearUnreadableSecrets() {
        synchronized(keyProvider) {
            if (failedFields.isNotEmpty()) {
                prefs.commitConfirmed(failedFields.associateWith { null })
            }
            failedFields = emptySet()
            lastLoadKeyError = false
        }
    }

    private fun readDecryptedOrEmpty(field: String): String {
        if (field in failedFields) return ""
        val enc = prefs.getString(field, null)
        if (enc.isNullOrEmpty()) return ""
        return try {
            val plain = PasswordCrypto.open(JSONObject(enc), keyProvider.getKey(create = false, secondary = secondary), aad(field))
            try { plain.toString(Charsets.UTF_8) } finally { plain.fill(0) }
        } catch (_: Exception) { "" }
    }

    private fun sealWithKey(values: Map<String, String>, key: SecretKey): Map<String, String> {
        return values.mapValues { (field, value) ->
            if (value.isEmpty()) return@mapValues ""
            val bytes = value.toByteArray(Charsets.UTF_8)
            try { sealer(bytes, key, aad(field)).toString() } finally { bytes.fill(0) }
        }
    }

    private fun aad(field: String): String = "pure-browser-webdav-key-1:$field"

    companion object {
        private const val PREFS_NAME = "webdav_secret_store"
        private const val ENC_DAV_PASSWORD = "enc_webdav_password"
        private const val ENC_FLOCCUS_PASSPHRASE = "enc_floccus_passphrase"
        private const val ENC_BACKUP_PASSWORD = "enc_backup_password"
        private const val SECONDARY = "secondary_key"
        private const val ACCOUNT = "credential_account"
        private val secretKeys = listOf(ACCOUNT, ENC_DAV_PASSWORD, ENC_FLOCCUS_PASSPHRASE, ENC_BACKUP_PASSWORD)
        private const val MAX_SECRET_LENGTH = 2048

        internal fun isPermanentKeyLoss(error: Throwable): Boolean {
            var current: Throwable? = error
            val seen = HashSet<Throwable>()
            while (current != null && seen.add(current)) {
                if (current is KeyPermanentlyInvalidatedException) return true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    current is android.security.KeyStoreException &&
                    current.numericErrorCode == android.security.KeyStoreException.ERROR_KEY_CORRUPTED &&
                    !current.isTransientFailure
                ) {
                    return true
                }
                current = current.cause
            }
            return false
        }
    }
}
