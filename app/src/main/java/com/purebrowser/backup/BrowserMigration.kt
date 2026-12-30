package com.purebrowser.backup

import android.app.LocaleManager
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.util.Base64
import com.purebrowser.tabs.TabManager
import com.purebrowser.core.TextDownloader
import com.purebrowser.data.commitConfirmed
import com.purebrowser.download.DownloadHandler
import com.purebrowser.download.DownloadMetadataStore
import com.purebrowser.download.DownloadStatus
import com.purebrowser.home.HomeRepository
import com.purebrowser.filter.FilterListFormat
import com.purebrowser.filter.FilterSnapshots
import com.purebrowser.reader.ReaderStyle
import com.purebrowser.translate.*
import com.purebrowser.userscript.*
import org.json.JSONArray
import org.json.JSONObject

/** Portable, explicitly saved browser data. WebView profiles and device grants stay on the device. */
data class BrowserMigration(
    val library: LibrarySnapshot,
    val shortcuts: JSONArray,
    val scripts: List<InstalledUserScript>,
    val reader: ReaderStyle,
    val translation: TranslationSettings,
    val tabs: JSONObject,
    val downloads: JSONArray,
    val hints: Map<String, Boolean>,
    val language: String,
    val filterPayloads: FilterSnapshots,
    val speechRate: Float? = null,
) {
    fun tabSnapshot() = Bundle().apply {
        putString("tabs", tabs.getJSONArray("tabs").toString())
        putInt("current", tabs.getInt("current"))
    }
}

internal object BrowserMigrationCodec {
    val FIELDS = setOf("library", "shortcuts", "scripts", "reader", "translation", "tabs",
        "downloads", "hints", "language", "filterPayloads", "speechRate")
    private val hintKeys = listOf("welcome_seen", "translation_seen", "video_seen", "password_manager_seen")

    private data class Preferences(
        val reader: ReaderStyle,
        val translation: TranslationSettings,
        val hints: Map<String, Boolean>,
        val speechRate: Float?,
    )

    private fun emptyLibrary() = LibraryBackup.empty()

    private fun emptyTabs() = JSONObject().put("tabs", JSONArray()).put("current", -1)

    /**
     * [missing] is null for a complete migration (every unreadable group throws, as before). A
     * manual partial backup passes a set: unreadable groups are recorded there and their fields
     * are omitted from the encoded document. Groups outside [selectedGroups] are skipped without
     * invoking their storage reads.
     */
    suspend fun collect(
        context: Context, scripts: UserScriptStore, downloads: DownloadHandler, tabs: Bundle,
        filterPayloads: FilterSnapshots, missing: MutableSet<String>? = null,
        selectedGroups: Set<String>? = null, tabsUnavailable: Boolean = false,
    ): BrowserMigration {
        val wanted = selectedGroups ?: SettingsBackup.ALL_GROUPS.toSet()
        suspend fun <T> part(group: String, fallback: T, read: suspend () -> T): T {
            if (group !in wanted) return fallback
            return if (missing == null) try {
                read()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw SettingsBackupException("Unable to read $group", listOf(group), error)
            } else try {
                read()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                missing += group
                fallback
            }
        }
        val preferences = part(
            "preferences",
            Preferences(ReaderStyle(), TranslationSettings(), hintKeys.associateWith { false }, null),
        ) {
            val hints = context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            val translationRepo = TranslationSettingsRepository(context)
            val translation = translationRepo.load()
            if (translationRepo.lastLoadKeyError) {
                throw java.io.IOException("Translation API keys could not be decrypted")
            }
            Preferences(
                ReaderStyle.load(context), translation,
                hintKeys.associateWith { hints.getBoolean(it, false) },
                context.getSharedPreferences("reader_speech", Context.MODE_PRIVATE).getFloat("rate", 1f)
                    .takeIf { it.isFinite() }?.coerceIn(.5f, 2f) ?: 1f,
            )
        }
        return BrowserMigration(
            part("library", emptyLibrary()) { LibraryBackup.collectSnapshot(context) },
            part("shortcuts", JSONArray()) { HomeRepository(context).exportShortcuts() },
            part("scripts", emptyList()) { scripts.exportScripts() },
            preferences.reader, preferences.translation,
            part("tabs", emptyTabs()) {
                if (tabsUnavailable) throw java.io.IOException("Tab snapshot unavailable")
                JSONObject().put("tabs", JSONArray(tabs.getString("tabs") ?: "[]")).put("current", tabs.getInt("current", -1))
            },
            part("downloadRecords", JSONArray()) { downloads.exportRecords() }, preferences.hints,
            part("language", "") {
                if (Build.VERSION.SDK_INT >= 33) context.getSystemService(LocaleManager::class.java).applicationLocales.get(0)?.let(::languageTag).orEmpty() else ""
            },
            filterPayloads,
            preferences.speechRate,
        )
    }

    internal fun languageTag(locale: java.util.Locale): String = when (locale.language) {
        "zh" -> if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) "zh-Hant" else "zh-Hans"
        "en" -> "en"
        else -> ""
    }

    /** Tree encoding for tests and small callers; the library becomes a JSONObject again. */
    fun encode(data: BrowserMigration, missing: Collection<String> = emptyList()): JSONObject =
        encodeWith(data, missing, data.library.toJsonObject())

    /**
     * Export encoding: the library stays a snapshot. The streaming document writer copies the
     * snapshot bytes directly at that position, never rebuilding the row tree.
     */
    internal fun encodeStreaming(data: BrowserMigration, missing: Collection<String> = emptyList()): JSONObject =
        encodeWith(data, missing, data.library)

    private fun encodeWith(data: BrowserMigration, missing: Collection<String>, library: Any): JSONObject {
        val result = JSONObject()
        if ("library" !in missing) result.put("library", library)
        if ("shortcuts" !in missing) result.put("shortcuts", data.shortcuts)
        if ("scripts" !in missing) result.put("scripts", JSONArray().apply {
            data.scripts.forEach { script ->
                put(JSONObject().put("source", script.source).put("url", script.sourceUrl ?: JSONObject.NULL)
                    .put("requires", JSONArray(script.requiredCode)).put("enabled", script.enabled)
                    .put("values", JSONObject(script.values))
                    .put("resources", JSONObject().apply { script.resources.forEach { (key, resource) -> put(key, resource.json()) } }))
            }
        })
        if ("preferences" !in missing) {
            result.put("reader", JSONObject().put("size", data.reader.size).put("lineHeight", data.reader.lineHeight.toDouble()).put("paper", data.reader.paper.name))
                .put("translation", data.translation.let { t -> JSONObject().put("provider", t.provider.name)
                    .put("target", t.targetLanguage).put("source", t.sourceLanguage).put("pageMode", t.pageMode.name)
                    .put("azureKey", t.azureKey).put("azureRegion", t.azureRegion).put("deeplKey", t.deeplKey)
                    .put("libreEndpoint", t.libreEndpoint).put("libreKey", t.libreKey) })
                .put("hints", JSONObject(data.hints))
                .apply { data.speechRate?.let { put("speechRate", it.toDouble()) } }
        }
        if ("tabs" !in missing) result.put("tabs", data.tabs)
        if ("downloadRecords" !in missing) result.put("downloads", data.downloads)
        if ("language" !in missing) result.put("language", data.language)
        if ("filtering" !in missing) result.put("filterPayloads", JSONObject(data.filterPayloads))
        return result
    }

    /** Raw database/JSON stores need the same checks as import; the library snapshot is validated in full. */
    fun validateExport(data: BrowserMigration, encoded: JSONObject, missing: Collection<String> = emptyList()) {
        if ("library" !in missing) readBackupGroup("library") { LibraryBackup.validate(data.library) }
        if ("shortcuts" !in missing) readBackupGroup("shortcuts") { validateShortcuts(data.shortcuts) }
        if ("scripts" !in missing) readBackupGroup("scripts") { decodeScripts(encoded.getJSONArray("scripts")) }
        if ("tabs" !in missing) readBackupGroup("tabs") { validateTabs(data.tabs) }
        if ("downloadRecords" !in missing) readBackupGroup("downloadRecords") { validateDownloads(data.downloads) }
        if ("preferences" !in missing) readBackupGroup("preferences") {
            require(data.reader.size in 14..26 && data.reader.lineHeight in 1.5f..2f)
            require(data.speechRate == null || data.speechRate in .5f..2f)
            decodeTranslation(encoded.getJSONObject("translation"))
        }
        if ("filtering" !in missing) readBackupGroup("filtering") {
            require(data.filterPayloads.size <= FilterListFormat.MAX_LISTS)
            require(data.filterPayloads.keys.all { it.length <= 8192 && TextDownloader.isHttpUrl(it) })
        }
    }

    fun decode(root: JSONObject): BrowserMigration = decode(root, null)

    /** A non-null [missing] decodes a partial backup: those groups must be absent from [root]. */
    fun decode(root: JSONObject, missing: Set<String>?): BrowserMigration {
        fun absent(group: String) = missing != null && group in missing
        val library = if (absent("library")) emptyLibrary() else when (val value = root.opt("library")) {
            is LibrarySnapshot -> value.also(LibraryBackup::validate)
            else -> root.getJSONObject("library").also(LibraryBackup::validate).let(LibraryBackup::snapshot)
        }
        val shortcuts = if (absent("shortcuts")) JSONArray() else root.getJSONArray("shortcuts").also(::validateShortcuts)
        val scripts = if (absent("scripts")) emptyList() else decodeScripts(root.getJSONArray("scripts"))
        val preferences = if (absent("preferences")) {
            Preferences(ReaderStyle(), TranslationSettings(), hintKeys.associateWith { false }, null)
        } else {
            val r = root.getJSONObject("reader")
            val reader = ReaderStyle(integer(r, "size", 14, 26).toInt(), number(r, "lineHeight").toFloat(),
                ReaderStyle.Paper.valueOf(string(r, "paper", 16)))
            require(reader.lineHeight in 1.5f..2f)
            val translation = decodeTranslation(root.getJSONObject("translation"))
            val hints = root.getJSONObject("hints").let { h -> hintKeys.associateWith { if (it == "password_manager_seen" && !h.has(it)) false else boolean(h, it) } }
            val speechRate = if (root.has("speechRate")) number(root, "speechRate").toFloat().also { require(it.isFinite() && it in .5f..2f) } else null
            Preferences(reader, translation, hints, speechRate)
        }
        val tabs = if (absent("tabs")) emptyTabs() else root.getJSONObject("tabs").also(::validateTabs)
        val downloads = if (absent("downloadRecords")) JSONArray() else root.getJSONArray("downloads").also(::validateDownloads)
        val language = if (absent("language")) "" else string(root, "language", 32).also {
            require(it in setOf("", "en", "zh", "zh-CN", "zh-TW", "zh-Hans", "zh-Hant"))
        }
        val filters = if (absent("filtering")) FilterSnapshots(emptyMap()) else {
            val payloads = root.getJSONObject("filterPayloads")
            require(payloads.length() <= FilterListFormat.MAX_LISTS)
            var payloadBytes = 0L
            FilterSnapshots(payloads.keys().asSequence().associateWith { url ->
                require(url.length <= 8192 && TextDownloader.isHttpUrl(url))
                val text = string(payloads, url, FilterListFormat.MAX_BYTES)
                FilterListFormat.inspect(text).also {
                    payloadBytes += it.bytes
                    require(payloadBytes <= FilterListFormat.MAX_TOTAL_BYTES)
                }
            })
        }
        return BrowserMigration(
            library, shortcuts, scripts, preferences.reader, preferences.translation, tabs, downloads,
            preferences.hints, language, filters, preferences.speechRate,
        )
    }

    private fun decodeTranslation(t: JSONObject): TranslationSettings {
        val translation = TranslationSettings(
            TranslationProvider.valueOf(string(t, "provider", 32)), string(t, "target", 16), string(t, "source", 16),
            TranslationPageMode.valueOf(string(t, "pageMode", 16)), string(t, "azureKey", 512), string(t, "azureRegion", 64),
            string(t, "deeplKey", 512), string(t, "libreEndpoint", 2048), string(t, "libreKey", 512),
        )
        require(translation.targetLanguage in TRANSLATION_TARGETS.map { it.code })
        require(translation.sourceLanguage in TRANSLATION_SOURCES.map { it.code })
        // Settings save the field while typing; preserve unfinished endpoints too.
        // The translation client validates it when a request is made.
        return translation
    }

    private fun decodeScripts(rows: JSONArray): List<InstalledUserScript> {
        require(rows.length() <= UserScriptStore.MAX_SCRIPTS)
        val ids = hashSetOf<String>()
        var size = 0L
        return (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            val source = string(row, "source", UserScriptStore.MAX_TOTAL_BYTES)
            val metadata = UserScriptMetadata.parse(source)
            require(ids.add(metadata.id))
            val url = if (row.isNull("url")) null else string(row, "url", 8192).also { require(TextDownloader.isHttpUrl(it)) }
            val requires = row.getJSONArray("requires")
            require(requires.length() <= UserScriptMetadata.MAX_REQUIRES)
            val code = (0 until requires.length()).map {
                val value = requires.get(it)
                require(value is String && value.toByteArray().size <= UserScriptStore.MAX_REQUIRE_BYTES && '\u0000' !in value)
                value
            }
            require(code.size <= metadata.requires.size)
            val resources = ScriptResource.readMap(row.getJSONObject("resources"))
            require(metadata.resources.keys.containsAll(resources.keys))
            val enabled = boolean(row, "enabled")
            require(!enabled || metadata.supported && code.size == metadata.requires.size && resources.keys == metadata.resources.keys)
            val values = row.getJSONObject("values")
            require(values.length() <= UserScriptStore.MAX_VALUE_KEYS && values.toString().toByteArray().size <= UserScriptStore.MAX_VALUES_BYTES)
            values.keys().forEach { require(it.length <= UserScriptStore.MAX_VALUE_KEY_CHARS && '\u0000' !in it) }
            size += source.toByteArray().size + code.sumOf { it.toByteArray().size.toLong() } + resources.values.sumOf { it.bytes().size.toLong() }
            require(size <= UserScriptStore.MAX_TOTAL_BYTES)
            InstalledUserScript(metadata, source, url, code, enabled, values.toString(), resources)
        }
    }

    private fun validateShortcuts(rows: JSONArray) {
        require(rows.length() <= HomeRepository.MAX_SHORTCUTS)
        val ids = hashSetOf<String>()
        val urls = hashSetOf<String>()
        val metadata = JSONArray()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val id = string(row, "id", 64)
            require(HomeRepository.ID_PATTERN.matches(id) && ids.add(id))
            string(row, "title", HomeRepository.MAX_TITLE_LENGTH)
            val url = string(row, "url", 8192)
            require(com.purebrowser.core.UrlUtils.isHttpUrl(url) && urls.add(url))
            integer(row, "createdAt", 0, Long.MAX_VALUE)
            boolean(row, "customIcon")
            metadata.put(JSONObject(row.toString()).apply {
                remove("image")
                put("icon", if (row.has("image")) "00000000-0000-0000-0000-000000000000.png" else JSONObject.NULL)
            })
            if (row.has("image")) {
                val bytes = Base64.decode(string(row, "image", 700_000), Base64.NO_WRAP)
                require(bytes.size.toLong() in 1..HomeRepository.MAX_ICON_BYTES)
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                require(options.outWidth in 1..HomeRepository.MAX_DECODE_EDGE && options.outHeight in 1..HomeRepository.MAX_DECODE_EDGE)
                requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)).recycle()
            }
        }
        require(metadata.toString().length <= HomeRepository.MAX_METADATA_LENGTH)
    }

    private fun validateTabs(data: JSONObject) {
        val rows = data.getJSONArray("tabs")
        integer(data, "current", if (rows.length() == 0) -1 else 0, (rows.length() - 1).toLong())
        val ids = hashSetOf<String>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val id = string(row, "id", TabManager.MAX_TAB_ID_LENGTH)
            require(TabManager.TAB_ID_PATTERN.matches(id) && ids.add(id))
            val url = string(row, "url", TabManager.MAX_TAB_URL_LENGTH)
            require(url.isEmpty() || url == "about:blank" || com.purebrowser.core.UrlUtils.isHttpUrl(url))
            string(row, "title", TabManager.MAX_TAB_TITLE_LENGTH)
            string(row, "group", TabManager.MAX_TAB_GROUP_LENGTH)
            if (row.has("pinned")) boolean(row, "pinned")
        }
    }

    private fun validateDownloads(rows: JSONArray) {
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            string(row, "filename", 255)
            val url = string(row, "url", 8192)
            require(url.isEmpty() || com.purebrowser.download.DownloadValidation.validDownloadUrl(url) != null)
            require(!boolean(row, "private") || url.isEmpty())
            DownloadStatus.valueOf(string(row, "status", 32))
            integer(row, "bytes", 0, Long.MAX_VALUE)
            integer(row, "total", 0, Long.MAX_VALUE)
            integer(row, "timestamp", 1, Long.MAX_VALUE)
            string(row, "mime", 256)
            string(row, "directory", 120)
        }
        DownloadMetadataStore.validateImportedRecords(rows)
    }

    private fun string(obj: JSONObject, key: String, max: Int): String {
        val value = obj.get(key)
        require(value is String && value.length <= max && '\u0000' !in value) { "Invalid $key" }
        return value
    }
    private fun boolean(obj: JSONObject, key: String): Boolean = obj.get(key).also { require(it is Boolean) } as Boolean
    private fun number(obj: JSONObject, key: String): Number = obj.get(key).also { require(it is Number) } as Number
    private fun integer(obj: JSONObject, key: String, min: Long, max: Long): Long {
        val value = obj.get(key)
        require(value is Int || value is Long)
        return (value as Number).toLong().also { require(it in min..max) }
    }

    fun restorePreferences(context: Context, data: BrowserMigration, hasTelemetryChoice: Boolean) {
        ReaderStyle.save(context, data.reader, confirmed = true)
        data.speechRate?.let { context.getSharedPreferences("reader_speech", Context.MODE_PRIVATE).commitConfirmed(mapOf("rate" to it)) }
        TranslationSettingsRepository(context).save(data.translation, confirmed = true)
        val onboarding = context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
        // Older backups predate the reporting choice shown on the welcome screen.
        val hints = if (hasTelemetryChoice) data.hints else data.hints - "welcome_seen"
        onboarding.commitConfirmed(hints)
    }

    internal fun restoreTabs(context: Context, data: BrowserMigration): TabManager.StoredTabs {
        val snapshot = data.tabSnapshot()
        val generation = TabManager.replaceMetadata(context, "normal_tabs", snapshot)
        return TabManager.storedTabs(snapshot, generation)
    }

    fun restoreLanguage(context: Context, data: BrowserMigration): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        context.getSystemService(LocaleManager::class.java)
            .applicationLocales = LocaleList.forLanguageTags(data.language)
        return true
    }
}
