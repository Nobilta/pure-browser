package com.purebrowser.backup

import android.util.JsonReader
import android.util.JsonToken
import com.purebrowser.core.PlaybackSpeed
import com.purebrowser.core.VideoFit
import com.purebrowser.data.BookmarkFolders
import com.purebrowser.data.BookmarkHtml
import com.purebrowser.data.ImportedHistory
import com.purebrowser.download.MAX_DOWNLOAD_THREADS
import com.purebrowser.download.MIN_DOWNLOAD_THREADS
import com.purebrowser.download.isExternalActivityCharsValid
import com.purebrowser.download.isExternalPackageCharsValid
import com.purebrowser.filter.FilterController
import com.purebrowser.filter.FilterListFormat
import com.purebrowser.filter.FilterSubscriptions
import com.purebrowser.search.SearchEngineKind
import com.purebrowser.search.SearchEngineManager
import com.purebrowser.site.SiteSettingsRepository
import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON codec for [SettingsBackup]. Decoding validates every known field strictly — a
 * wrong type, enum or range rejects the whole file — while unknown fields and groups
 * are ignored so newer exporters stay readable.
 */
object SettingsBackupCodec {

    const val MAX_APP_VERSION_CHARS = 128
    const val MAX_EXPORTED_AT_CHARS = 64
    const val MAX_BUILT_IN_ID_CHARS = 64
    const val MAX_BUILT_IN_ENTRIES = 64

    /** Library bounds mirror the stores that receive the rows, so import cannot fail on size. */
    const val MAX_BACKUP_BOOKMARKS = BookmarkHtml.MAX_BOOKMARKS
    const val MAX_BACKUP_HISTORY = 20_000
    const val MAX_LIBRARY_URL_CHARS = 8_192
    const val MAX_LIBRARY_TITLE_CHARS = 512
    const val MAX_FOLDER_PATH_DEPTH = BookmarkFolders.MAX_DEPTH
    const val MAX_FOLDER_PATH_SEGMENT_CHARS = BookmarkFolders.MAX_NAME
    const val MAX_FOLDER_PATHS = BookmarkFolders.MAX_FOLDERS

    /** 2100-01-01: a crafted file cannot place visits arbitrarily far into the future. */
    const val MAX_VISIT_TIME_MILLIS = 4_102_444_800_000

    fun encode(backup: SettingsBackup): String = encodeRoot(backup).toString()

    /**
     * The document as a tree; the envelope writer streams it instead of turning it into text.
     * With [streamingLibrary] the migration carries the library snapshot and must be written by
     * a snapshot-aware writer (the encrypted export path); the default keeps the legacy tree for
     * callers that inspect or stringify the whole document.
     */
    internal fun encodeRoot(backup: SettingsBackup, streamingLibrary: Boolean = false): JSONObject {
        val root = JSONObject()
            .put("format", backup.format)
            .put("schemaVersion", backup.schemaVersion)
            .put("appVersion", backup.appVersion)
            .put("exportedAt", backup.exportedAt)
        if (backup.missingGroups.isNotEmpty()) {
            root.put("missingGroups", JSONArray().apply { backup.missingGroups.forEach { put(it) } })
        }
        root.put("settings", JSONObject())
        val settings = root.getJSONObject("settings")

        backup.settings.browser?.let { browser ->
            val group = JSONObject()
            browser.theme?.let { group.put("theme", it) }
            browser.bottomAddressBar?.let { group.put("bottomAddressBar", it) }
            browser.fixedTopBar?.let { group.put("fixedTopBar", it) }
            browser.swipeTabs?.let { group.put("swipeTabs", it) }
            browser.pullToRefresh?.let { group.put("pullToRefresh", it) }
            browser.dohEnabled?.let { group.put("dohEnabled", it) }
            browser.dohProvider?.let { group.put("dohProvider", it) }
            browser.dohCustomUrl?.let { group.put("dohCustomUrl", it) }
            browser.dohCustomBootstrap?.let { group.put("dohCustomBootstrap", it) }
            browser.dohScope?.let { group.put("dohScope", it) }
            browser.dohDomains?.let { group.put("dohDomains", it) }
            browser.autoCheckUpdates?.let { group.put("autoCheckUpdates", it) }
            browser.incognitoEnabled?.let { group.put("incognitoEnabled", it) }
            browser.bookmarkSuggestionsEnabled?.let { group.put("bookmarkSuggestionsEnabled", it) }
            browser.historySuggestionsEnabled?.let { group.put("historySuggestionsEnabled", it) }
            browser.searchSuggestionsEnabled?.let { group.put("searchSuggestionsEnabled", it) }
            browser.privateSearchSuggestionsEnabled?.let { group.put("privateSearchSuggestionsEnabled", it) }
            browser.clearScope?.let { group.put("clearScope", it.toJson()) }
            browser.clearOnExit?.let { group.put("clearOnExit", it) }
            browser.crashAndStatsEnabled?.let { group.put("crashAndStatsEnabled", it) }
            browser.blockThirdPartyCookies?.let { group.put("blockThirdPartyCookies", it) }
            browser.browserFullscreenEnabled?.let { group.put("browserFullscreenEnabled", it) }
            browser.video?.let { video ->
                val v = JSONObject()
                video.backgroundPlayback?.let { v.put("backgroundPlayback", it) }
                video.enhancedControls?.let { v.put("enhancedControls", it) }
                video.verticalGestures?.let { v.put("verticalGestures", it) }
                video.horizontalSeek?.let { v.put("horizontalSeek", it) }
                video.holdToBoost?.let { v.put("holdToBoost", it) }
                video.boostRate?.let { v.put("boostRate", it.toDouble()) }
                video.preferredSpeed?.let { v.put("preferredSpeed", it.toDouble()) }
                group.put("video", v)
            }
            settings.put("browser", group)
        }

        backup.settings.home?.let { home ->
            val group = JSONObject()
            home.mode?.let { group.put("mode", it) }
            home.fixedUrl?.let { group.put("fixedUrl", it) }
            home.restoreLastSession?.let { group.put("restoreLastSession", it) }
            settings.put("home", group)
        }

        backup.settings.search?.let { search ->
            val group = JSONObject()
            search.currentEngineId?.let { group.put("currentEngineId", it) }
            search.currentImageEngineId?.let { group.put("currentImageEngineId", it) }
            listOf("customEngines" to search.customEngines, "customImageEngines" to search.customImageEngines)
                .forEach { (key, engines) ->
                    engines?.let { group.put(key, encodeEngines(it)) }
                }
            settings.put("search", group)
        }

        backup.settings.downloads?.let { downloads ->
            val group = JSONObject()
            downloads.threadCount?.let { group.put("threadCount", it) }
            downloads.unmeteredOnly?.let { group.put("unmeteredOnly", it) }
            downloads.directoryModeHint?.let { group.put("directoryModeHint", it) }
            downloads.maxConcurrentDownloads?.let { group.put("maxConcurrentDownloads", it) }
            downloads.speedLimitKib?.let { group.put("speedLimitKib", it) }
            downloads.externalMode?.let { group.put("externalMode", it) }
            downloads.externalPackageName?.let { group.put("externalPackageName", it) }
            downloads.externalActivityName?.let { group.put("externalActivityName", it) }
            downloads.externalAppLabel?.let { group.put("externalAppLabel", it) }
            downloads.externalProtocol?.let { group.put("externalProtocol", it) }
            downloads.externalSkipConfirm?.let { group.put("externalSkipConfirm", it) }
            downloads.externalPassHeaders?.let { group.put("externalPassHeaders", it) }
            downloads.externalPassCookies?.let { group.put("externalPassCookies", it) }
            settings.put("downloads", group)
        }

        backup.settings.filtering?.let { filtering ->
            val group = JSONObject()
            filtering.enabled?.let { group.put("enabled", it) }
            filtering.autoUpdate?.let { group.put("autoUpdate", it) }
            filtering.builtIns?.let { builtIns ->
                val array = JSONArray()
                builtIns.forEach { array.put(JSONObject().put("id", it.id).put("enabled", it.enabled)) }
                group.put("builtIns", array)
            }
            filtering.customSubscriptions?.let { subscriptions ->
                val array = JSONArray()
                subscriptions.forEach {
                    array.put(JSONObject().put("name", it.name).put("url", it.url).put("enabled", it.enabled))
                }
                group.put("customSubscriptions", array)
            }
            filtering.userRules?.let { rules ->
                val array = JSONArray()
                rules.forEach { array.put(it) }
                group.put("userRules", array)
            }
            settings.put("filtering", group)
        }

        backup.settings.sites?.let { sites ->
            val array = JSONArray()
            sites.forEach { site ->
                val preferences = JSONObject()
                val p = site.preferences
                p.filtering?.let { preferences.put("filtering", it) }
                p.javaScript?.let { preferences.put("javaScript", it) }
                p.images?.let { preferences.put("images", it) }
                p.thirdPartyCookies?.let { preferences.put("thirdPartyCookies", it) }
                p.desktop?.let { preferences.put("desktop", it) }
                p.textZoom?.let { preferences.put("textZoom", it) }
                p.webDarkening?.let { preferences.put("webDarkening", it) }
                p.desktopWidth?.let { preferences.put("desktopWidth", it) }
                // Explicit JSON null round-trips "follow the browser default"; absence
                // would silently keep the target device's override instead.
                when (val enhanced = p.enhancedPlayback) {
                    is BackupOptional.Present -> preferences.put(
                        "enhancedPlayback", enhanced.value ?: JSONObject.NULL)
                    BackupOptional.Absent -> Unit
                }
                when (val mirror = p.videoMirror) {
                    is BackupOptional.Present -> preferences.put(
                        "videoMirror", mirror.value ?: JSONObject.NULL)
                    BackupOptional.Absent -> Unit
                }
                when (val fit = p.videoFit) {
                    is BackupOptional.Present -> preferences.put("videoFit", fit.value ?: JSONObject.NULL)
                    BackupOptional.Absent -> Unit
                }
                when (val agent = p.userAgent) {
                    is BackupOptional.Present -> preferences.put("userAgent", agent.value ?: JSONObject.NULL)
                    BackupOptional.Absent -> Unit
                }
                array.put(JSONObject().put("origin", site.origin).put("preferences", preferences))
            }
            settings.put("sites", array)
        }

        backup.settings.bookmarks?.let { library ->
            val group = JSONObject()
            val folders = JSONArray()
            library.folders.forEach { path -> folders.put(jsonArrayOf(path)) }
            group.put("folders", folders)
            val entries = JSONArray()
            library.entries.forEach { entry ->
                val item = JSONObject().put("title", entry.title).put("url", entry.url)
                if (entry.folderPath.isNotEmpty()) item.put("folderPath", jsonArrayOf(entry.folderPath))
                entries.put(item)
            }
            group.put("entries", entries)
            settings.put("bookmarks", group)
        }

        backup.settings.history?.let { history ->
            val array = JSONArray()
            history.forEach { entry ->
                array.put(
                    JSONObject()
                        .put("title", entry.title)
                        .put("url", entry.url)
                        .put("visitTime", entry.visitTime)
                        .put("visitCount", entry.visitCount),
                )
            }
            settings.put("history", array)
        }

        backup.passwords?.let { root.put("passwords", com.purebrowser.password.PasswordDataCodec.encode(it)) }
        backup.migration?.let {
            root.put("migration", if (streamingLibrary) BrowserMigrationCodec.encodeStreaming(it, backup.missingGroups)
                else BrowserMigrationCodec.encode(it, backup.missingGroups))
        }
        return root
    }

    private fun jsonArrayOf(values: List<String>): JSONArray = JSONArray().apply { values.forEach { put(it) } }

    /**
     * Two passes over the same file: the first only checks that the whole document parses and
     * carries what an import needs, and the second materialises it group by group.
     */
    internal fun decode(open: () -> java.io.InputStream): SettingsBackup {
        val (expected, expectedDigest, schema) = open().use { input ->
            val counted = BackupJson.Counted(input)
            val validated = precheck(JsonReader(BackupJson.source(counted)))
            Triple(counted.bytes, counted.digest(), validated)
        }
        return open().use { input ->
            val counted = BackupJson.Counted(input)
            val backup = decode(JsonReader(BackupJson.source(counted)), schema)
            require(counted.bytes == expected && counted.digest().contentEquals(expectedDigest)) {
                "The backup file changed while it was read"
            }
            backup
        }
    }

    /** Validate generated values at the boundary without rebuilding the complete migration. */
    internal fun prepareExport(backup: SettingsBackup): MigrationExport {
        val migration = requireNotNull(backup.migration)
        val partial = backup.missingGroups.isNotEmpty()
        require(backup.schemaVersion == if (partial) SettingsBackup.PARTIAL_VERSION else SettingsBackup.PASSWORD_VERSION)
        require(backup.format == SettingsBackup.FORMAT_ID)
        val root = encodeRoot(backup, streamingLibrary = true)
        boundedMetadata(root, "appVersion", MAX_APP_VERSION_CHARS)
        boundedMetadata(root, "exportedAt", MAX_EXPORTED_AT_CHARS)
        validateMigration(backup.settings, migration, backup.missingGroups)
        val settings = root.getJSONObject("settings")
        settings.keys().forEach { name ->
            try {
                readGroup(BackupSettings(), name, settings)
            } catch (error: Exception) {
                if (error is SettingsBackupException && error.groups.isNotEmpty()) throw error
                val groups = when (name) {
                    "search" -> failedSearchHalves(settings.optJSONObject("search"))
                    "bookmarks", "history" -> emptyList()
                    else -> listOf(name)
                }
                throw SettingsBackupException(error.message ?: "Invalid $name", groups, error)
            }
        }
        BrowserMigrationCodec.validateExport(migration, root.getJSONObject("migration"), backup.missingGroups)
        root.optJSONObject("passwords")?.let { value ->
            try { decodePasswords(value) } catch (error: Exception) {
                if (error is SettingsBackupException && error.groups.isNotEmpty()) throw error
                throw SettingsBackupException(error.message ?: "Invalid passwords", listOf("passwords"), error)
            }
        }
        if (partial) {
            val fields = root.getJSONObject("migration").keys().asSequence().toSet()
            validateGroupManifest(presentGroups(backup.settings, fields, backup.passwords), backup.missingGroups)
        }
        // Only non-partial callers use this instance directly; partial callers rebuild with exact failedGroups.
        return MigrationExport(backup, root, failedGroups = emptyList())
    }

    /**
     * Which search half caused a failed search-group validation: each half is validated on its
     * own, so a bad custom image engine list does not also mark the readable web half failed.
     * Both are reported when the search container itself is not an object or no single half
     * explains the failure.
     */
    private fun failedSearchHalves(search: JSONObject?): List<String> {
        search ?: return listOf("webSearch", "imageSearch")
        val failed = mutableListOf<String>()
        for ((half, keys) in listOf(
            "webSearch" to listOf("currentEngineId", "customEngines"),
            "imageSearch" to listOf("currentImageEngineId", "customImageEngines"),
        )) {
            if (keys.none { search.has(it) }) continue
            val isolated = JSONObject().put("search", JSONObject().apply {
                keys.forEach { key -> if (search.has(key)) put(key, search.get(key)) }
            })
            if (runCatching { readGroup(BackupSettings(), "search", isolated) }.isFailure) failed += half
        }
        return failed.ifEmpty { listOf("webSearch", "imageSearch") }
    }

    /**
     * Top-level fields that decide the format or reach restore. Each may appear only once:
     * a repeated name would let two readers disagree on the document's version or content.
     * Unknown extension fields are still skipped wherever they appear.
     */
    private val TOP_LEVEL_FIELDS = setOf(
        "format", "schemaVersion", "appVersion", "exportedAt", "settings", "missingGroups", "migration", "passwords",
    )

    /**
     * Pass 1: the document has to parse from end to end and carry the fields every import
     * needs. Nothing is materialised, so a file that fails here never reaches a group.
     */
    internal fun precheck(reader: JsonReader): Int {
        var format = ""
        var schema = -1
        var settings = false
        val seen = hashSetOf<String>()
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            if (name in TOP_LEVEL_FIELDS && !seen.add(name)) throw SettingsBackupException("Duplicate $name")
            when (name) {
                "format" -> format = if (reader.peek() == JsonToken.STRING) reader.nextString() else { reader.skipValue(); "" }
                "schemaVersion" -> schema = schemaVersion(reader)
                "settings" -> settings = when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> { reader.skipValue(); true }
                    JsonToken.NULL -> { reader.nextNull(); false }
                    else -> throw SettingsBackupException("settings must be an object")
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (reader.peek() != JsonToken.END_DOCUMENT) throw SettingsBackupException("Invalid backup JSON")
        if (format != SettingsBackup.FORMAT_ID) throw SettingsBackupException("Unknown file format")
        if (!supported(schema)) throw SettingsBackupException("Unsupported schema version $schema")
        if (!settings) throw SettingsBackupException("Missing settings")
        return schema
    }

    /**
     * Pass 2: the same groups the tree decoder builds, materialised one at a time while the
     * document streams by. A group the file placed before its schema version is kept until that
     * version is known, so the key order of the file never changes what it means.
     *
     * [knownSchema] is the version the caller's already-verified first pass found (plaintext files
     * are read twice). With it, fields that the version does not restore are skipped while
     * streaming instead of being held in memory until the version token shows up.
     */
    internal fun decode(reader: JsonReader, knownSchema: Int? = null): SettingsBackup {
        var format = ""
        var schema = knownSchema ?: -1
        var appVersion = ""
        var exportedAt = ""
        var settings: BackupSettings? = null
        var rememberSpeedOff = false
        var migration: BrowserMigration? = null
        var passwords: com.purebrowser.password.PasswordData? = null
        var missingGroups: List<String>? = null
        var missingSeen = false
        var pendingMigration: JSONObject? = null
        var migrationFields: Set<String>? = null
        fun acceptMigration(value: Any) {
            if (schema == SettingsBackup.PARTIAL_VERSION && missingGroups == null) {
                pendingMigration = value as? JSONObject
                return
            }
            // The decoded migration cannot tell an absent field from an empty one; the manifest
            // check needs which fields the file actually carried.
            if (value is JSONObject) migrationFields = value.keys().asSequence().toSet()
            migration = decodeMigration(value, if (schema == SettingsBackup.PARTIAL_VERSION) missingGroups!!.toSet() else null)
        }
        fun decodePendingMigration() {
            val pending = pendingMigration ?: return
            pendingMigration = null
            acceptMigration(pending)
        }
        val early = mutableListOf<Pair<String, Any>>()
        fun decodeEarly() {
            early.forEach { (name, value) ->
                if (name == "migration" && schema >= SettingsBackup.MIGRATION_VERSION) acceptMigration(value)
                if (name == "passwords" && schema >= SettingsBackup.PASSWORD_VERSION) passwords = decodePasswords(value)
            }
            early.clear()
            decodePendingMigration()
        }
        val seen = hashSetOf<String>()
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            if (name in TOP_LEVEL_FIELDS && !seen.add(name)) throw SettingsBackupException("Duplicate $name")
            when (name) {
                "format" -> format = if (reader.peek() == JsonToken.STRING) reader.nextString() else { reader.skipValue(); "" }
                "schemaVersion" -> {
                    val actual = schemaVersion(reader)
                    if (knownSchema != null && actual != knownSchema) {
                        // The first pass verified another version; the caller's digest check reports it.
                        throw IllegalArgumentException("The backup file changed while it was read")
                    }
                    schema = actual
                    decodeEarly()
                }
                "appVersion" -> appVersion = metadata(reader, "appVersion", MAX_APP_VERSION_CHARS)
                "exportedAt" -> exportedAt = metadata(reader, "exportedAt", MAX_EXPORTED_AT_CHARS)
                "settings" -> readSettings(reader).let { read ->
                    settings = read.settings
                    rememberSpeedOff = read.rememberSpeedOff
                }
                "missingGroups" -> {
                    missingSeen = true
                    missingGroups = readMissingGroups(reader)
                    decodePendingMigration()
                }
                "migration", "passwords" -> when {
                    schema == -1 -> {
                        early += name to if (name == "migration") readMigration(reader) else readSection(reader, name)
                    }
                    name == "migration" && schema >= SettingsBackup.MIGRATION_VERSION ->
                        acceptMigration(readMigration(reader))
                    name == "passwords" && schema >= SettingsBackup.PASSWORD_VERSION ->
                        passwords = decodePasswords(readSection(reader, name))
                    else -> reader.skipValue()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (reader.peek() != JsonToken.END_DOCUMENT) throw SettingsBackupException("Invalid backup JSON")
        if (format != SettingsBackup.FORMAT_ID) throw SettingsBackupException("Unknown file format")
        if (!supported(schema)) throw SettingsBackupException("Unsupported schema version $schema")
        val group = (settings ?: throw SettingsBackupException("Missing settings")).let { read ->
            // Only the version an old release wrote carries the retired switch, and the switch is
            // read while the settings stream by: the mapping waits until the whole document is
            // known, so `settings` may appear before `schemaVersion`.
            if (schema == SettingsBackup.SCHEMA_VERSION && rememberSpeedOff) defaultSpeedWhenOff(read) else read
        }
        if (schema != SettingsBackup.PARTIAL_VERSION && missingSeen) {
            throw SettingsBackupException("Unexpected missingGroups")
        }
        val missing = if (schema == SettingsBackup.PARTIAL_VERSION) {
            missingGroups ?: throw SettingsBackupException("Missing missingGroups")
        } else emptyList()
        if (schema >= SettingsBackup.MIGRATION_VERSION && schema != SettingsBackup.PARTIAL_VERSION && migration == null) {
            throw SettingsBackupException("Invalid migration data: No value for migration")
        }
        if (schema == SettingsBackup.PASSWORD_VERSION && passwords == null) {
            throw SettingsBackupException("Invalid passwords: No value for passwords")
        }
        if (schema == SettingsBackup.PARTIAL_VERSION) {
            if (group.bookmarks != null || group.history != null) throw SettingsBackupException("Duplicate library groups")
            validateGroupManifest(presentGroups(group, migrationFields, passwords), missing)
        }
        return assemble(schema, appVersion, exportedAt, group, migration, passwords, missing)
    }

    private fun supported(schema: Int): Boolean =
        schema == SettingsBackup.SCHEMA_VERSION || schema == SettingsBackup.MIGRATION_VERSION ||
            schema == SettingsBackup.PASSWORD_VERSION || schema == SettingsBackup.PARTIAL_VERSION

    private fun assemble(
        schema: Int,
        appVersion: String,
        exportedAt: String,
        settings: BackupSettings,
        migration: BrowserMigration?,
        passwords: com.purebrowser.password.PasswordData?,
        missingGroups: List<String> = emptyList(),
    ): SettingsBackup {
        if (migration != null) validateMigration(settings, migration, missingGroups)
        return SettingsBackup(
            migration = migration,
            passwords = passwords,
            format = SettingsBackup.FORMAT_ID,
            schemaVersion = schema,
            appVersion = appVersion,
            exportedAt = exportedAt,
            settings = settings,
            missingGroups = missingGroups,
        )
    }

    private fun validateMigration(s: BackupSettings, migration: BrowserMigration, missing: Collection<String> = emptyList()) {
        if (s.bookmarks != null || s.history != null) throw SettingsBackupException("Duplicate library groups")
        val absent = missing.toSet()
        if (absent.isEmpty()) {
            if (s.browser == null || s.home == null || s.search == null || s.downloads == null || s.filtering == null || s.sites == null) {
                throw SettingsBackupException("Incomplete browser backup")
            }
        } else {
            for ((group, value) in listOf(
                "browser" to s.browser, "home" to s.home, "downloads" to s.downloads, "sites" to s.sites,
            )) {
                if (group !in absent && value == null) throw SettingsBackupException("Incomplete browser backup")
            }
            if ("filtering" !in absent && s.filtering == null) throw SettingsBackupException("Incomplete browser backup")
            if ("webSearch" !in absent && "imageSearch" !in absent && s.search == null) {
                throw SettingsBackupException("Incomplete browser backup")
            }
        }
        if ("filtering" in absent) return
        val filtering = s.filtering ?: throw SettingsBackupException("Incomplete browser backup")
        val urls = FilterSubscriptions.BUILT_INS.map { it.url } +
            filtering.customSubscriptions.orEmpty().map { it.url }
        if (!urls.containsAll(migration.filterPayloads.keys)) throw SettingsBackupException("Unknown filter snapshot", listOf("filtering"))
        val bytes = migration.filterPayloads.bytes + FilterController.utf8Bytes(filtering.userRules.orEmpty().joinToString("\n"))
        if (bytes > FilterListFormat.MAX_TOTAL_BYTES) throw SettingsBackupException("Filter data too large", listOf("filtering"))
    }

    private fun readMissingGroups(reader: JsonReader): List<String> {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) throw SettingsBackupException("missingGroups must be an array")
        val groups = mutableListOf<String>()
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.STRING) throw SettingsBackupException("missingGroups must contain strings")
            val id = reader.nextString()
            if (id !in SettingsBackup.ALL_GROUPS) throw SettingsBackupException("Unknown missing group")
            if (id in groups) throw SettingsBackupException("Duplicate missing group")
            groups += id
        }
        reader.endArray()
        if (groups.isEmpty()) throw SettingsBackupException("Partial backup must name missing groups")
        return groups
    }

    /** Which units a partial backup actually carries, derived from its decoded/encoded groups. */
    private fun presentGroups(
        settings: BackupSettings,
        migrationFields: Set<String>?,
        passwords: com.purebrowser.password.PasswordData?,
    ): Set<String> {
        val written = linkedSetOf<String>()
        if (settings.browser != null) written += "browser"
        if (settings.home != null) written += "home"
        if (settings.downloads != null) written += "downloads"
        if (settings.sites != null) written += "sites"
        settings.search?.let { search ->
            val web = search.currentEngineId != null || search.customEngines != null
            if (web) {
                if (search.currentEngineId == null || search.customEngines == null) {
                    throw SettingsBackupException("Incomplete search group", listOf("webSearch"))
                }
                written += "webSearch"
            }
            val image = search.currentImageEngineId != null || search.customImageEngines != null
            if (image) {
                if (search.currentImageEngineId == null || search.customImageEngines == null) {
                    throw SettingsBackupException("Incomplete search group", listOf("imageSearch"))
                }
                written += "imageSearch"
            }
            if (!web && !image) throw SettingsBackupException("Empty search group")
        }
        val filteringSettings = settings.filtering != null
        val filterPayloads = migrationFields?.contains("filterPayloads") == true
        if (filteringSettings != filterPayloads) throw SettingsBackupException("Incomplete filtering group")
        if (filteringSettings) written += "filtering"
        if (migrationFields != null) {
            for ((key, group) in listOf(
                "library" to "library", "shortcuts" to "shortcuts", "scripts" to "scripts",
                "tabs" to "tabs", "downloads" to "downloadRecords", "language" to "language",
            )) {
                if (key in migrationFields) written += group
            }
            val preferencesFields = listOf("reader", "translation", "hints").map { it in migrationFields }
            // speechRate belongs to the preferences group; a partial file that omits preferences
            // must not carry it, or the restore would silently drop the rate.
            if (preferencesFields.all { it }) written += "preferences"
            else if (preferencesFields.any { it } || "speechRate" in migrationFields) {
                throw SettingsBackupException("Incomplete preferences group", listOf("preferences"))
            }
        }
        if (passwords != null) written += "passwords"
        return written
    }

    private fun validateGroupManifest(written: Set<String>, missing: List<String>) {
        if (missing.isEmpty()) throw SettingsBackupException("Partial backup must name missing groups")
        val missingSet = missing.toSet()
        if (missingSet.any { it in written }) throw SettingsBackupException("Backup group is both written and missing")
        if (written + missingSet != SettingsBackup.ALL_GROUPS.toSet()) {
            throw SettingsBackupException("Missing group list does not match the backup")
        }
    }

    private fun schemaVersion(reader: JsonReader): Int {
        if (reader.peek() != JsonToken.NUMBER) throw SettingsBackupException("schemaVersion must be an integer")
        return reader.nextString().toLongOrNull()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            ?: throw SettingsBackupException("schemaVersion must be an integer")
    }

    private fun metadata(reader: JsonReader, key: String, limit: Int): String {
        val value = when (reader.peek()) {
            JsonToken.STRING -> reader.nextString()
            JsonToken.NULL -> { reader.nextNull(); "" }
            else -> throw SettingsBackupException("$key must be a string")
        }
        if (value.length > limit) throw SettingsBackupException("$key is too long")
        return value
    }

    /**
     * The decoded settings plus the one retired field an old file may still carry: whether
     * `settings.browser.video.rememberSpeed` was written as an explicit `false`. It is read while
     * the group streams by and applied only once the document's schema version is known, so the
     * file's key order never changes what it means.
     */
    private class ReadSettings(val settings: BackupSettings, val rememberSpeedOff: Boolean)

    private fun readSettings(reader: JsonReader): ReadSettings {
        when (reader.peek()) {
            JsonToken.NULL -> throw SettingsBackupException("Missing settings")
            JsonToken.BEGIN_OBJECT -> Unit
            else -> throw SettingsBackupException("settings must be an object")
        }
        var settings = BackupSettings()
        var rememberSpeedOff = false
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            if (name in SETTING_GROUPS) {
                val group = JSONObject().put(name, BackupJson.value(reader, 2))
                settings = readGroup(settings, name, group)
                if (name == "browser") rememberSpeedOff = remembersSpeedOff(group)
            } else {
                BackupJson.skip(reader, 2)
            }
        }
        reader.endObject()
        return ReadSettings(settings, rememberSpeedOff)
    }

    /**
     * Only an explicit `false` counts as off. An absent switch, or one stored as something other
     * than a boolean, says nothing about what the user chose, so it never rewrites the saved speed.
     */
    private fun remembersSpeedOff(browserGroup: JSONObject): Boolean {
        val video = browserGroup.optJSONObject("browser")?.optJSONObject("video") ?: return false
        return video.opt("rememberSpeed") == false
    }

    /**
     * An old release kept the chosen speed after the user turned "remember playback speed" off and
     * then never applied it: a new video played at normal speed. Importing that stale speed would
     * make every video faster or slower than the user saw, so an explicitly off switch with a saved
     * speed that already passed [validatePreferredSpeed] imports as [PlaybackSpeed.DEFAULT].
     * A file without a saved speed keeps the missing-field rule.
     */
    private fun defaultSpeedWhenOff(settings: BackupSettings): BackupSettings {
        val browser = settings.browser ?: return settings
        val video = browser.video ?: return settings
        if (video.preferredSpeed == null) return settings
        return settings.copy(browser = browser.copy(video = video.copy(preferredSpeed = PlaybackSpeed.DEFAULT)))
    }

    private val SETTING_GROUPS = setOf("browser", "home", "search", "downloads", "filtering", "sites", "bookmarks", "history")

    private fun readGroup(settings: BackupSettings, name: String, group: JSONObject) = when (name) {
        "browser" -> settings.copy(browser = strictGroup(group, name)?.let(::decodeBrowser))
        "home" -> settings.copy(home = strictGroup(group, name)?.let(::decodeHome))
        "search" -> settings.copy(search = strictGroup(group, name)?.let(::decodeSearch))
        "downloads" -> settings.copy(downloads = strictGroup(group, name)?.let(::decodeDownloads))
        "filtering" -> settings.copy(filtering = strictGroup(group, name)?.let(::decodeFiltering))
        "sites" -> settings.copy(sites = strictSites(group))
        "bookmarks" -> settings.copy(bookmarks = strictGroup(group, name)?.let(::decodeBookmarks))
        "history" -> settings.copy(history = strictHistory(group))
        else -> settings
    }

    private val PASSWORD_FIELDS = setOf("enabled", "excluded", "entries")

    /**
     * Reads the migration group in place. Every field keeps the old materialising reader except
     * the library, which stays a chunked snapshot: it is copied into canonical bytes while the
     * document streams by and is validated by [BrowserMigrationCodec.decode]. Unknown fields use
     * the same depth budget and a duplicated `library` keeps the last value, like JSONObject.
     */
    private fun readMigration(reader: JsonReader): JSONObject {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) throw SettingsBackupException("migration must be an object")
        val result = JSONObject()
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            when {
                name == "library" && reader.peek() == JsonToken.BEGIN_OBJECT ->
                    result.put("library", LibraryBackup.read(reader, 2))
                name in BrowserMigrationCodec.FIELDS -> result.put(name, BackupJson.value(reader, 2))
                else -> BackupJson.skip(reader, 2)
            }
        }
        reader.endObject()
        return result
    }

    private fun readSection(reader: JsonReader, name: String): Any {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) throw SettingsBackupException("$name must be an object")
        val fields = if (name == "migration") BrowserMigrationCodec.FIELDS else PASSWORD_FIELDS
        return BackupJson.fields(reader, 1, fields)
    }

    private fun decodeMigration(value: Any, missing: Set<String>? = null): BrowserMigration = try {
        BrowserMigrationCodec.decode(value as? JSONObject ?: throw IllegalArgumentException("migration must be an object"), missing)
    } catch (error: Exception) {
        throw SettingsBackupException("Invalid migration data: ${error.message}")
    }

    private fun decodePasswords(value: Any): com.purebrowser.password.PasswordData = try {
        com.purebrowser.password.PasswordDataCodec.decode(value as? JSONObject ?: throw IllegalArgumentException("passwords must be an object"))
    } catch (error: Exception) {
        throw SettingsBackupException("Invalid passwords: ${error.message}")
    }

    /**
     * Known group names are type-checked: `browser: false` is a corrupt file, not a
     * group that happens to be absent. Unknown fields stay compatibility-ignored.
     */
    private fun strictGroup(settings: JSONObject, name: String): JSONObject? {
        if (!settings.has(name) || settings.isNull(name)) return null
        return settings.optJSONObject(name)
            ?: throw SettingsBackupException("settings.$name must be an object")
    }

    private fun strictSites(settings: JSONObject): List<BackupSite>? {
        if (!settings.has("sites") || settings.isNull("sites")) return null
        return settings.optJSONArray("sites")?.let(::decodeSites)
            ?: throw SettingsBackupException("settings.sites must be an array")
    }

    private fun decodeBrowser(group: JSONObject): BackupBrowser {
        val theme = optionalString(group, "theme")
        if (theme != null && theme !in setOf("SYSTEM", "LIGHT", "DARK")) {
            throw SettingsBackupException("Unknown theme: $theme")
        }
        if (optionalString(group, "dohProvider") == "CUSTOM" &&
            com.purebrowser.network.secureDnsUrl(optionalString(group, "dohCustomUrl").orEmpty()) == null) {
            throw SettingsBackupException("Custom DoH requires an HTTPS URL")
        }
        return BackupBrowser(
            theme = optionalString(group, "theme"),
            bottomAddressBar = optionalBoolean(group, "bottomAddressBar"),
            fixedTopBar = optionalBoolean(group, "fixedTopBar"),
            swipeTabs = optionalBoolean(group, "swipeTabs"),
            pullToRefresh = optionalBoolean(group, "pullToRefresh"),
            dohEnabled = optionalBoolean(group, "dohEnabled"),
            dohProvider = optionalString(group, "dohProvider")?.also {
                if (com.purebrowser.network.SecureDnsProvider.entries.none { provider -> provider.name == it })
                    throw SettingsBackupException("Unknown DoH provider")
            },
            dohCustomUrl = optionalString(group, "dohCustomUrl")?.also {
                if (it.isNotEmpty() && com.purebrowser.network.secureDnsUrl(it) == null) throw SettingsBackupException("Invalid DoH URL")
            },
            dohCustomBootstrap = optionalString(group, "dohCustomBootstrap")?.also {
                if (com.purebrowser.network.bootstrapAddresses(it) == null) throw SettingsBackupException("Invalid DoH bootstrap")
            },
            dohScope = optionalString(group, "dohScope")?.also {
                if (com.purebrowser.network.SecureDnsScope.entries.none { scope -> scope.name == it })
                    throw SettingsBackupException("Unknown DoH scope")
            },
            dohDomains = optionalString(group, "dohDomains")?.let {
                com.purebrowser.network.secureDnsDomains(it) ?: throw SettingsBackupException("Invalid DoH domains")
            },
            autoCheckUpdates = optionalBoolean(group, "autoCheckUpdates"),
            incognitoEnabled = optionalBoolean(group, "incognitoEnabled"),
            bookmarkSuggestionsEnabled = optionalBoolean(group, "bookmarkSuggestionsEnabled"),
            historySuggestionsEnabled = optionalBoolean(group, "historySuggestionsEnabled"),
            searchSuggestionsEnabled = optionalBoolean(group, "searchSuggestionsEnabled"),
            privateSearchSuggestionsEnabled = optionalBoolean(group, "privateSearchSuggestionsEnabled"),
            clearScope = optionalObject(group, "clearScope")?.let {
                try { com.purebrowser.privacy.ClearDataRequest.fromJson(it) }
                catch (error: Exception) { throw SettingsBackupException("Invalid browsing data scope: ${error.message}") }
            },
            clearOnExit = optionalBoolean(group, "clearOnExit"),
            crashAndStatsEnabled = optionalBoolean(group, "crashAndStatsEnabled"),
            blockThirdPartyCookies = optionalBoolean(group, "blockThirdPartyCookies"),
            browserFullscreenEnabled = optionalBoolean(group, "browserFullscreenEnabled"),
            video = optionalObject(group, "video")?.let { video ->
                validateBoostRate(video)
                validatePreferredSpeed(video)
                BackupVideo(
                    backgroundPlayback = optionalBoolean(video, "backgroundPlayback"),
                    enhancedControls = optionalBoolean(video, "enhancedControls"),
                    verticalGestures = optionalBoolean(video, "verticalGestures"),
                    horizontalSeek = optionalBoolean(video, "horizontalSeek"),
                    holdToBoost = optionalBoolean(video, "holdToBoost"),
                    boostRate = optionalDouble(video, "boostRate")?.toFloat(),
                    preferredSpeed = optionalDouble(video, "preferredSpeed")?.toFloat(),
                )
            },
        )
    }

    private fun decodeHome(group: JSONObject): BackupHome {
        val mode = optionalString(group, "mode")
        if (mode != null && mode !in setOf("NAVIGATION", "FIXED_URL")) {
            throw SettingsBackupException("Unknown homepage mode: $mode")
        }
        val home = BackupHome(
            mode = mode,
            fixedUrl = optionalString(group, "fixedUrl"),
            restoreLastSession = optionalBoolean(group, "restoreLastSession"),
        )
        home.fixedUrl?.let {
            if (!com.purebrowser.core.UrlUtils.isHttpUrl(it)) {
                throw SettingsBackupException("Homepage URL is not HTTP(S)")
            }
        }
        return home
    }

    private fun encodeEngines(engines: List<BackupCustomEngine>): JSONArray = JSONArray().apply {
        engines.forEach { engine ->
            put(JSONObject().put("id", engine.id).put("name", engine.name).put("template", engine.template)
                .apply { engine.suggestUrlTemplate?.let { put("suggestUrlTemplate", it) } })
        }
    }

    private fun decodeSearch(group: JSONObject): BackupSearch = BackupSearch(
        currentEngineId = optionalString(group, "currentEngineId"),
        customEngines = decodeEngines(group, "customEngines", SearchEngineKind.WEB),
        currentImageEngineId = optionalString(group, "currentImageEngineId"),
        customImageEngines = decodeEngines(group, "customImageEngines", SearchEngineKind.IMAGE),
    )

    private fun decodeEngines(group: JSONObject, key: String, kind: SearchEngineKind): List<BackupCustomEngine>? {
        val array = optionalArray(group, key) ?: return null
        if (array.length() > SearchEngineManager.MAX_CUSTOM_ENGINES) throw SettingsBackupException("Too many custom search engines")
        val engines = (0 until array.length()).map { index ->
            val item = array.optJSONObject(index) ?: throw SettingsBackupException("search.$key[$index] is not an object")
            BackupCustomEngine(
                id = requiredString(item, "id"),
                name = requiredString(item, "name"),
                template = requiredString(item, "template"),
                suggestUrlTemplate = optionalString(item, "suggestUrlTemplate"),
            )
        }
        if (!SearchEngineManager.isValidCustomEngineList(kind, engines.map { it.toEngine() })) {
            throw SettingsBackupException("Invalid search.$key")
        }
        return engines
    }

    private fun decodeDownloads(group: JSONObject): BackupDownloads {
        val hint = optionalString(group, "directoryModeHint")
        if (hint != null && hint !in setOf("SYSTEM_DOWNLOADS", "CUSTOM_DIRECTORY")) {
            throw SettingsBackupException("Unknown directory mode hint: $hint")
        }
        val threads = optionalInt(group, "threadCount")
        val concurrent = optionalInt(group, "maxConcurrentDownloads")
        val speed = optionalInt(group, "speedLimitKib")
        if (concurrent != null && concurrent !in 1..com.purebrowser.download.MAX_CONCURRENT_DOWNLOADS) {
            throw SettingsBackupException("Download concurrency out of range")
        }
        if (speed != null && speed !in 0..com.purebrowser.download.MAX_SPEED_LIMIT_KIB) {
            throw SettingsBackupException("Download speed limit out of range")
        }
        if (threads != null && threads !in MIN_DOWNLOAD_THREADS..MAX_DOWNLOAD_THREADS) {
            throw SettingsBackupException("Download thread count out of range")
        }
        val externalMode = optionalString(group, "externalMode")
        if (externalMode != null && externalMode !in setOf("INTERNAL", "CHOOSER", "SPECIFIC_APP")) {
            throw SettingsBackupException("Unknown external downloader mode: $externalMode")
        }
        val externalProtocol = optionalString(group, "externalProtocol")
        if (externalProtocol != null && externalProtocol !in setOf("AUTO", "VIEW", "SEND")) {
            throw SettingsBackupException("Unknown external launch protocol: $externalProtocol")
        }
        val externalPkg = optionalString(group, "externalPackageName")
        if (externalPkg != null && (externalPkg.length > 150 || !isExternalPackageCharsValid(externalPkg))) {
            throw SettingsBackupException("Invalid external downloader package")
        }
        val externalActivity = optionalString(group, "externalActivityName")
        if (externalActivity != null && (externalActivity.length > 200 || !isExternalActivityCharsValid(externalActivity))) {
            throw SettingsBackupException("Invalid external downloader activity")
        }
        val externalLabel = optionalString(group, "externalAppLabel")
        if (externalLabel != null && externalLabel.length > 120) {
            throw SettingsBackupException("External downloader label too long")
        }
        return BackupDownloads(
            threadCount = threads,
            unmeteredOnly = optionalBoolean(group, "unmeteredOnly"),
            directoryModeHint = hint,
            maxConcurrentDownloads = concurrent,
            speedLimitKib = speed,
            externalMode = externalMode,
            externalPackageName = externalPkg,
            externalActivityName = externalActivity,
            externalAppLabel = externalLabel,
            externalProtocol = externalProtocol,
            externalSkipConfirm = optionalBoolean(group, "externalSkipConfirm"),
            externalPassHeaders = optionalBoolean(group, "externalPassHeaders"),
            externalPassCookies = optionalBoolean(group, "externalPassCookies"),
        )
    }

    private fun decodeFiltering(group: JSONObject): BackupFiltering {
        var builtIns: List<BackupBuiltInSubscription>? = null
        optionalArray(group, "builtIns")?.let { array ->
            if (array.length() > MAX_BUILT_IN_ENTRIES) throw SettingsBackupException("Too many built-in subscriptions")
            builtIns = (0 until array.length()).map { index ->
                val item = array.optJSONObject(index)
                    ?: throw SettingsBackupException("filtering.builtIns[$index] is not an object")
                val id = requiredString(item, "id")
                if (id.isBlank() || id.length > MAX_BUILT_IN_ID_CHARS) {
                    throw SettingsBackupException("Built-in subscription id out of range")
                }
                BackupBuiltInSubscription(
                    id = id,
                    enabled = requiredBoolean(item, "enabled"),
                )
            }
        }
        var customs: List<BackupCustomSubscription>? = null
        optionalArray(group, "customSubscriptions")?.let { array ->
            if (array.length() > 32) throw SettingsBackupException("Too many custom filter subscriptions")
            customs = (0 until array.length()).map { index ->
                val item = array.optJSONObject(index)
                    ?: throw SettingsBackupException("filtering.customSubscriptions[$index] is not an object")
                val subscription = BackupCustomSubscription(
                    name = requiredString(item, "name"),
                    url = requiredString(item, "url"),
                    enabled = requiredBoolean(item, "enabled"),
                )
                if (subscription.name.isEmpty() || subscription.name.length > 128) {
                    throw SettingsBackupException("Subscription name out of range")
                }
                val trimmed = subscription.url.trim()
                if (!com.purebrowser.core.TextDownloader.isHttpUrl(trimmed)) {
                    throw SettingsBackupException("Subscription URL is not HTTP(S): ${subscription.url}")
                }
                subscription.copy(url = trimmed)
            }
            try {
                FilterSubscriptions.validateCustomLists(customs!!.map { Triple(it.name, it.url, it.enabled) })
            } catch (error: IllegalArgumentException) {
                throw SettingsBackupException(error.message ?: "Invalid subscriptions")
            }
        }
        val rules = optionalArray(group, "userRules")?.let { array ->
            if (array.length() > FilterSubscriptions.MAX_USER_RULES) {
                throw SettingsBackupException("Too many user rules")
            }
            (0 until array.length()).map { index ->
                val rule = array.opt(index) as? String
                    ?: throw SettingsBackupException("filtering.userRules[$index] is not a rule")
                if (!com.purebrowser.filter.BlockRules.isValidUserRule(rule)) {
                    throw SettingsBackupException("Unsupported user rule: ${rule.take(80)}")
                }
                rule
            }
        }
        if (rules != null && FilterController.utf8Bytes(rules.joinToString("\n")) > FilterSubscriptions.MAX_USER_RULES_BYTES) {
            throw SettingsBackupException("User rules too large")
        }
        return BackupFiltering(
            enabled = optionalBoolean(group, "enabled"),
            autoUpdate = optionalBoolean(group, "autoUpdate"),
            builtIns = builtIns,
            customSubscriptions = customs,
            userRules = rules,
        )
    }

    private fun decodeSites(array: JSONArray): List<BackupSite> {
        if (array.length() > SiteSettingsRepository.MAX_SITES) {
            throw SettingsBackupException("Too many site entries")
        }
        val sites = (0 until array.length()).map { index ->
            val item = array.optJSONObject(index)
                ?: throw SettingsBackupException("sites[$index] is not an object")
            val origin = requiredString(item, "origin")
            if (com.purebrowser.site.SiteOrigin.of(origin) != origin) {
                throw SettingsBackupException("Invalid site origin: $origin")
            }
            val preferencesObject = item.optJSONObject("preferences")
                ?: throw SettingsBackupException("sites[$index].preferences is missing")
            val zoom = optionalInt(preferencesObject, "textZoom")
            if (zoom != null && zoom !in 50..200) {
                throw SettingsBackupException("Site text zoom out of range")
            }
            val width = optionalInt(preferencesObject, "desktopWidth")
            if (width != null && width !in SiteSettingsRepository.DESKTOP_WIDTHS) {
                throw SettingsBackupException("Site desktop width not supported: $width")
            }
            // An unknown preset is a file this build cannot honour: the names the player sends to
            // the page are the same ones the file carries, and the stored form has to keep them.
            val fit = if (!preferencesObject.has("videoFit")) BackupOptional.Absent
            else if (preferencesObject.isNull("videoFit")) BackupOptional.Present(null)
            else {
                val name = string(preferencesObject, "videoFit")
                if (VideoFit.entries.none { it.name == name }) {
                    throw SettingsBackupException("Site video fit not supported: $name")
                }
                BackupOptional.Present(name)
            }
            BackupSite(
                origin = origin,
                preferences = BackupSitePreferences(
                    filtering = optionalBoolean(preferencesObject, "filtering"),
                    javaScript = optionalBoolean(preferencesObject, "javaScript"),
                    images = optionalBoolean(preferencesObject, "images"),
                    thirdPartyCookies = optionalBoolean(preferencesObject, "thirdPartyCookies"),
                    desktop = optionalBoolean(preferencesObject, "desktop"),
                    textZoom = zoom,
                    webDarkening = optionalBoolean(preferencesObject, "webDarkening"),
                    desktopWidth = width,
                    enhancedPlayback = if (preferencesObject.has("enhancedPlayback")) {
                        BackupOptional.Present(
                            if (preferencesObject.isNull("enhancedPlayback")) null
                            else requiredBoolean(preferencesObject, "enhancedPlayback"))
                    } else BackupOptional.Absent,
                    videoMirror = if (preferencesObject.has("videoMirror")) {
                        BackupOptional.Present(
                            if (preferencesObject.isNull("videoMirror")) null
                            else requiredBoolean(preferencesObject, "videoMirror"))
                    } else BackupOptional.Absent,
                    userAgent = when {
                        !preferencesObject.has("userAgent") -> BackupOptional.Absent
                        preferencesObject.isNull("userAgent") -> BackupOptional.Present(null)
                        else -> {
                            val value = string(preferencesObject, "userAgent")
                            val normalized = SiteSettingsRepository.normalizeUserAgent(value)
                            if (normalized == null && value.trim().isNotEmpty()) {
                                throw SettingsBackupException("Invalid site user agent")
                            }
                            BackupOptional.Present(normalized)
                        }
                    },
                    videoFit = fit,
                ),
            )
        }
        val origins = sites.map { it.origin }
        if (origins.size != origins.toSet().size) {
            throw SettingsBackupException("Duplicate site origin")
        }
        return sites
    }

    private fun decodeBookmarks(group: JSONObject): BackupBookmarks {
        val folders = optionalArray(group, "folders")?.let { array ->
            if (array.length() > MAX_FOLDER_PATHS) throw SettingsBackupException("Too many bookmark folders")
            (0 until array.length()).map { index ->
                decodeFolderPath(array.opt(index), "bookmarks.folders[$index]")
            }
        }.orEmpty()
        val entries = optionalArray(group, "entries")?.let { array ->
            if (array.length() > MAX_BACKUP_BOOKMARKS) throw SettingsBackupException("Too many bookmarks")
            (0 until array.length()).map { index ->
                val item = array.optJSONObject(index)
                    ?: throw SettingsBackupException("bookmarks.entries[$index] is not an object")
                val url = libraryUrl(item, "bookmarks.entries[$index]")
                val title = optionalString(item, "title").orEmpty()
                if (title.length > MAX_LIBRARY_TITLE_CHARS) {
                    throw SettingsBackupException("bookmarks.entries[$index].title is too long")
                }
                BackupBookmark(
                    title = title,
                    url = url,
                    // A missing path means the bookmark bar, exactly as the store models it.
                    folderPath = optionalArray(item, "folderPath")
                        ?.let { decodeFolderPath(it, "bookmarks.entries[$index].folderPath") }
                        .orEmpty(),
                )
            }
        }.orEmpty()
        return BackupBookmarks(folders, entries)
    }

    private fun decodeFolderPath(value: Any?, label: String): List<String> {
        val array = value as? JSONArray ?: throw SettingsBackupException("$label must be an array")
        if (array.length() > MAX_FOLDER_PATH_DEPTH) throw SettingsBackupException("$label is nested too deeply")
        return (0 until array.length()).map { index ->
            val segment = array.opt(index) as? String
                ?: throw SettingsBackupException("$label[$index] must be a string")
            val name = segment.trim()
            if (name.isEmpty() || '\u0000' in name || name.length > MAX_FOLDER_PATH_SEGMENT_CHARS) {
                throw SettingsBackupException("$label[$index] is out of range")
            }
            name
        }
    }

    private fun strictHistory(settings: JSONObject): List<BackupHistoryEntry>? {
        if (!settings.has("history") || settings.isNull("history")) return null
        val array = settings.optJSONArray("history")
            ?: throw SettingsBackupException("settings.history must be an array")
        if (array.length() > MAX_BACKUP_HISTORY) throw SettingsBackupException("Too many history entries")
        return (0 until array.length()).map { index ->
            val item = array.optJSONObject(index)
                ?: throw SettingsBackupException("history[$index] is not an object")
            val url = libraryUrl(item, "history[$index]")
            val title = optionalString(item, "title").orEmpty()
            if (title.length > MAX_LIBRARY_TITLE_CHARS) {
                throw SettingsBackupException("history[$index].title is too long")
            }
            val visitTime = requiredLong(item, "visitTime")
            if (visitTime <= 0 || visitTime > MAX_VISIT_TIME_MILLIS) {
                throw SettingsBackupException("history[$index].visitTime is out of range")
            }
            // Absent or null means "a single visit"; only the store's own bound is enforced.
            val visitCount = if (item.has("visitCount") && !item.isNull("visitCount")) {
                int(item, "visitCount")
            } else 1
            if (visitCount !in 1..ImportedHistory.MAX_VISIT_COUNT) {
                throw SettingsBackupException("history[$index].visitCount is out of range")
            }
            BackupHistoryEntry(title = title, url = url, visitTime = visitTime, visitCount = visitCount)
        }
    }

    /** Library rows land in stores that accept HTTP(S) only; reject them here, not mid-write. */
    private fun libraryUrl(item: JSONObject, label: String): String {
        val url = requiredString(item, "url").trim()
        if (url.length > MAX_LIBRARY_URL_CHARS || !com.purebrowser.core.UrlUtils.isHttpUrl(url)) {
            throw SettingsBackupException("$label.url is not an HTTP(S) address")
        }
        return url
    }

    private fun validateBoostRate(group: JSONObject) {
        val value = optionalDouble(group, "boostRate") ?: return
        if (value.toFloat() !in PlaybackSpeed.BOOST_OPTIONS) {
            throw SettingsBackupException("Playback boost rate is not an offered choice: $value")
        }
    }

    private fun validatePreferredSpeed(group: JSONObject) {
        val value = optionalDouble(group, "preferredSpeed") ?: return
        val normalized = PlaybackSpeed.normalizeSelection(value.toFloat())
        if (normalized == null || kotlin.math.abs(normalized - value.toFloat()) > 0.001f) {
            throw SettingsBackupException("Preferred playback speed is not an offered choice: $value")
        }
    }

    // --- Strict, null-preserving accessors: absent = keep current, wrong type = reject. ---

    private fun boundedMetadata(root: JSONObject, key: String, limit: Int): String {
        val value = optionalString(root, key).orEmpty()
        if (value.length > limit) throw SettingsBackupException("$key is too long")
        return value
    }

    private fun optionalObject(group: JSONObject, key: String): JSONObject? =
        if (!group.has(key) || group.isNull(key)) null else group.optJSONObject(key)
            ?: throw SettingsBackupException("$key must be an object")

    private fun optionalArray(group: JSONObject, key: String): JSONArray? =
        if (!group.has(key) || group.isNull(key)) null else group.optJSONArray(key)
            ?: throw SettingsBackupException("$key must be an array")

    private fun optionalString(group: JSONObject, key: String): String? =
        if (!group.has(key) || group.isNull(key)) null else string(group, key)

    private fun optionalBoolean(group: JSONObject, key: String): Boolean? =
        if (!group.has(key) || group.isNull(key)) null else requiredBoolean(group, key)

    private fun optionalInt(group: JSONObject, key: String): Int? =
        if (!group.has(key) || group.isNull(key)) null else int(group, key)

    private fun optionalDouble(group: JSONObject, key: String): Double? =
        if (!group.has(key) || group.isNull(key)) null else double(group, key)

    private fun string(group: JSONObject, key: String): String {
        val value = group.opt(key)
        return value as? String ?: throw SettingsBackupException("$key must be a string")
    }

    private fun requiredString(group: JSONObject, key: String): String {
        if (!group.has(key) || group.isNull(key)) throw SettingsBackupException("$key is missing")
        return string(group, key)
    }

    private fun requiredBoolean(group: JSONObject, key: String): Boolean {
        val value = group.opt(key)
        return value as? Boolean ?: throw SettingsBackupException("$key must be a boolean")
    }

    private fun int(group: JSONObject, key: String): Int {
        val value = group.opt(key)
        return (value as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            ?: throw SettingsBackupException("$key must be an integer")
    }

    private fun requiredLong(group: JSONObject, key: String): Long {
        if (!group.has(key) || group.isNull(key)) throw SettingsBackupException("$key is missing")
        val value = group.opt(key)
        return (value as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?: throw SettingsBackupException("$key must be an integer")
    }

    private fun double(group: JSONObject, key: String): Double {
        val value = group.opt(key)
        return (value as? Number)?.toDouble() ?: throw SettingsBackupException("$key must be a number")
    }
}
