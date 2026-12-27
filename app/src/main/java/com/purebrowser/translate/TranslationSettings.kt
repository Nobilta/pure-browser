package com.purebrowser.translate

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.core.content.edit
import com.purebrowser.data.commitConfirmed
import com.purebrowser.password.PasswordCrypto
import org.json.JSONObject
import java.security.KeyStore
import java.util.Locale
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

enum class TranslationPageMode { REPLACE, COMPARE }

enum class TranslationProvider {
    MYMEMORY,
    GOOGLE,
    AZURE,
    DEEPL,
    LIBRETRANSLATE,
}

data class TranslationLanguage(val code: String, val label: String)

/**
 * User-visible translation preferences. API keys are encrypted at rest with an Android Keystore
 * AES-GCM key; legacy plaintext entries migrate silently on first load. Explicit encrypted browser
 * migration includes decrypted keys after an export notice and re-encrypts them on import.
 */
data class TranslationSettings(
    val provider: TranslationProvider = TranslationProvider.MYMEMORY,
    val targetLanguage: String = defaultTranslationTarget(),
    val sourceLanguage: String = "auto",
    val pageMode: TranslationPageMode = TranslationPageMode.REPLACE,
    val azureKey: String = "",
    val azureRegion: String = "",
    val deeplKey: String = "",
    val libreEndpoint: String = "",
    val libreKey: String = "",
) {
    val configured: Boolean
        get() = when (provider) {
            TranslationProvider.MYMEMORY, TranslationProvider.GOOGLE -> true
            TranslationProvider.AZURE -> azureKey.isNotBlank()
            TranslationProvider.DEEPL -> deeplKey.isNotBlank()
            TranslationProvider.LIBRETRANSLATE -> com.purebrowser.core.TextDownloader.isHttpUrl(libreEndpoint.trim())
        }

    /** Never let a data-class toString put an API key into a log or crash report. */
    override fun toString(): String =
        "TranslationSettings(provider=$provider, target=$targetLanguage, source=$sourceLanguage, configured=$configured)"
}

internal interface TranslationKeyProvider {
    fun getKey(create: Boolean): SecretKey
    fun resetKey() {}
}

private object AndroidTranslationKeyProvider : TranslationKeyProvider {
    private const val KEY_ALIAS = "pure-browser-translation-keys"
    private var cachedKey: SecretKey? = null
    // Robolectric JVM tests have no AndroidKeyStore provider; real devices always use Keystore.
    private val robolectricKey: SecretKey by lazy {
        SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")
    }

    override fun resetKey() {
        cachedKey = null
        if (Build.FINGERPRINT == "robolectric") return
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.deleteEntry(KEY_ALIAS)
    }

    override fun getKey(create: Boolean): SecretKey {
        if (Build.FINGERPRINT == "robolectric") return robolectricKey
        cachedKey?.let { return it }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let {
            cachedKey = it
            return it
        }
        check(create) { "Translation keystore key is unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey().also { cachedKey = it }
    }
}

class TranslationSettingsRepository internal constructor(
    context: Context,
    private val keyProvider: TranslationKeyProvider,
) {
    constructor(context: Context) : this(context, AndroidTranslationKeyProvider)

    private val prefs = context.applicationContext
        .getSharedPreferences("translation_settings", Context.MODE_PRIVATE)

    @Volatile var lastLoadKeyError: Boolean = false
        private set
    @Volatile private var failedEncryptedFields: Set<String> = emptySet()

    // Browser imports and the settings UI share the same Keystore alias and preferences.
    fun load(): TranslationSettings = synchronized(keyProvider) {
        val failed = mutableSetOf<String>()
        val migrations = mutableMapOf<String, String>()
        val legacyRemovals = mutableListOf<String>()

        fun readSecret(legacyKey: String, encryptedKey: String): String {
            val encrypted = prefs.getString(encryptedKey, null)
            if (!encrypted.isNullOrEmpty()) {
                return try {
                    val key = keyProvider.getKey(create = false)
                    val plain = PasswordCrypto.open(JSONObject(encrypted), key, aad(encryptedKey))
                    try { plain.toString(Charsets.UTF_8).take(512) } finally { plain.fill(0) }
                } catch (error: Exception) {
                    Log.w(TAG, "Failed to decrypt $encryptedKey", error)
                    failed += encryptedKey
                    ""
                }
            }
            val legacy = prefs.getString(legacyKey, null).orEmpty().take(512)
            if (legacy.isNotEmpty()) {
                migrations[encryptedKey] = legacy
                legacyRemovals += legacyKey
            }
            return legacy
        }

        val settings = TranslationSettings(
            provider = runCatching {
                TranslationProvider.valueOf(prefs.getString("provider", null).orEmpty())
            }.getOrDefault(TranslationProvider.MYMEMORY),
            targetLanguage = prefs.getString("target", null)?.takeIf { it.length <= 16 }
                ?: defaultTranslationTarget(),
            sourceLanguage = prefs.getString("source", null)?.takeIf { it.length <= 16 } ?: "auto",
            pageMode = runCatching {
                TranslationPageMode.valueOf(prefs.getString("page_mode", null).orEmpty())
            }.getOrDefault(TranslationPageMode.REPLACE),
            azureKey = readSecret("azure_key", ENC_AZURE_KEY),
            azureRegion = prefs.getString("azure_region", null).orEmpty().take(64),
            deeplKey = readSecret("deepl_key", ENC_DEEPL_KEY),
            libreEndpoint = prefs.getString("libre_endpoint", null).orEmpty().take(2048),
            libreKey = readSecret("libre_key", ENC_LIBRE_KEY),
        )
        if (migrations.isNotEmpty()) {
            try {
                val encrypted = encryptSecrets(migrations)
                prefs.edit {
                    encrypted.forEach { (k, v) -> putString(k, v) }
                    legacyRemovals.forEach { remove(it) }
                }
            } catch (error: Exception) {
                Log.w(TAG, "Deferred translation key migration", error)
            }
        }
        failedEncryptedFields = failed
        lastLoadKeyError = failed.isNotEmpty()
        settings
    }

    fun save(settings: TranslationSettings, confirmed: Boolean = false): Unit = synchronized(keyProvider) {
        val values = mapOf(
            ENC_AZURE_KEY to settings.azureKey,
            ENC_DEEPL_KEY to settings.deeplKey,
            ENC_LIBRE_KEY to settings.libreKey,
        )
        // An empty setting also represents an unreadable field. Preserve it until explicit removal.
        val remainingFailed = failedEncryptedFields.filterTo(mutableSetOf()) { !confirmed && values[it].isNullOrEmpty() }
        val encrypted = encryptSecrets(values - remainingFailed)
        if (confirmed) {
            prefs.commitConfirmed(mapOf(
                "provider" to settings.provider.name,
                "target" to settings.targetLanguage,
                "source" to settings.sourceLanguage,
                "page_mode" to settings.pageMode.name,
                "azure_key" to null,
                "deepl_key" to null,
                "libre_key" to null,
                ENC_AZURE_KEY to encrypted.getValue(ENC_AZURE_KEY),
                "azure_region" to settings.azureRegion,
                ENC_DEEPL_KEY to encrypted.getValue(ENC_DEEPL_KEY),
                "libre_endpoint" to settings.libreEndpoint,
                ENC_LIBRE_KEY to encrypted.getValue(ENC_LIBRE_KEY),
            ))
            failedEncryptedFields = emptySet()
            lastLoadKeyError = false
            return@synchronized
        }
        prefs.edit {
            putString("provider", settings.provider.name)
            putString("target", settings.targetLanguage)
            putString("source", settings.sourceLanguage)
            putString("page_mode", settings.pageMode.name)
            remove("azure_key")
            remove("deepl_key")
            remove("libre_key")
            encrypted.forEach { (field, value) -> putString(field, value) }
            putString("azure_region", settings.azureRegion)
            putString("libre_endpoint", settings.libreEndpoint)
        }
        failedEncryptedFields = remainingFailed
        lastLoadKeyError = remainingFailed.isNotEmpty()
    }

    /** Explicitly removes only encrypted fields that failed to load, preserving healthy keys. */
    fun clearUnreadableKeys(): Unit = synchronized(keyProvider) {
        prefs.edit { failedEncryptedFields.forEach { remove(it) } }
        failedEncryptedFields = emptySet()
        lastLoadKeyError = false
    }

    private fun encryptSecrets(values: Map<String, String>): Map<String, String> {
        if (values.values.all { it.isEmpty() }) return values
        fun sealAll(): Map<String, String> {
            val key = keyProvider.getKey(create = true)
            return values.mapValues { (field, value) ->
                if (value.isEmpty()) return@mapValues ""
                val bytes = value.toByteArray(Charsets.UTF_8)
                try {
                    PasswordCrypto.seal(bytes, key, aad(field)).toString()
                } finally {
                    bytes.fill(0)
                }
            }
        }
        return try {
            sealAll()
        } catch (error: Exception) {
            if (!isPermanentKeyLoss(error)) throw error
            // Re-encrypt every field with the replacement key, including already sealed ones.
            keyProvider.resetKey()
            sealAll()
        }
    }

    private fun aad(field: String) = "pure-browser-translation-key-1:$field"

    companion object {
        private const val TAG = "TranslationSettings"
        internal const val ENC_AZURE_KEY = "enc_azure_key"
        internal const val ENC_DEEPL_KEY = "enc_deepl_key"
        internal const val ENC_LIBRE_KEY = "enc_libre_key"

        /**
         * True only when Android Keystore reports permanent key invalidation or key corruption
         * (including when AndroidKeyStoreSpi wraps it in UnrecoverableKeyException). Transient
         * Keystore daemon failures return false so healthy keys for other providers are never wiped.
         */
        internal fun isPermanentKeyLoss(error: Throwable): Boolean {
            var current: Throwable? = error
            val seen = HashSet<Throwable>()
            while (current != null && seen.add(current)) {
                if (current is KeyPermanentlyInvalidatedException) return true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    current is android.security.KeyStoreException &&
                    current.numericErrorCode == android.security.KeyStoreException.ERROR_KEY_CORRUPTED &&
                    !current.isTransientFailure) {
                    return true
                }
                current = current.cause
            }
            return false
        }
    }
}

val TRANSLATION_TARGETS = listOf(
    TranslationLanguage("zh-CN", "简体中文"),
    TranslationLanguage("zh-TW", "繁體中文"),
    TranslationLanguage("en", "English"),
    TranslationLanguage("ja", "日本語"),
    TranslationLanguage("ko", "한국어"),
    TranslationLanguage("fr", "Français"),
    TranslationLanguage("de", "Deutsch"),
    TranslationLanguage("es", "Español"),
    TranslationLanguage("ru", "Русский"),
    TranslationLanguage("ar", "العربية"),
)

val TRANSLATION_SOURCES = listOf(TranslationLanguage("auto", "Auto")) + TRANSLATION_TARGETS

fun defaultTranslationTarget(locale: Locale = Locale.getDefault()): String = when (locale.language) {
    "zh" -> if (locale.country == "TW" || locale.country == "HK" || locale.country == "MO" ||
        locale.script == "Hant"
    ) "zh-TW" else "zh-CN"
    "ja" -> "ja"
    "ko" -> "ko"
    "fr" -> "fr"
    "de" -> "de"
    "es" -> "es"
    "ru" -> "ru"
    "ar" -> "ar"
    else -> "en"
}
