package com.purebrowser.filter

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.edit
import com.purebrowser.data.commitConfirmed
import com.purebrowser.R
import com.purebrowser.core.TextDownloader
import com.purebrowser.core.writeUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Process-scoped subscriptions. Immutable content files plus a confirmed preference-file
 * manifest preserve the last working list. The manifest shares storage with the global
 * switches so settings imports can commit the entire filtering group in one edit.
 */
class FilterSubscriptions(
    context: Context,
    private val filter: FilterController? = null,
    private val builtIns: List<Source> = BUILT_INS,
    private val fetch: suspend (String, String?, String?) -> TextDownloader.Response = { url, etag, modified ->
        TextDownloader().get(url, FilterListFormat.MAX_BYTES, etag, modified)
    },
) {
    data class Source(
        val id: String,
        val name: String,
        val url: String,
        val mirrorUrl: String,
        val enabledByDefault: Boolean = true,
        @param:androidx.annotation.StringRes val summaryRes: Int = 0,
    )
    data class Subscription(
        val id: String,
        val name: String,
        val url: String,
        val builtIn: Boolean = false,
        val enabled: Boolean = true,
        val ruleCount: Int = 0,
        val bytes: Int = 0,
        val file: String? = null,
        val updatedAt: Long = 0,
        val checkedAt: Long = 0,
        val etag: String? = null,
        val modified: String? = null,
        val validatorUrl: String? = null,
        val error: String? = null,
    )

    private val appContext = context.applicationContext
    private val directory = File(appContext.filesDir, "filter_subscriptions")
    /** Keyed by content identity; see [validateSnapshot]. Shared with the switches, like the manifest. */
    private val ruleCounts = LinkedHashMap<String, Int>()
    private var ruleCountsDirty = false
    /** Revalidate downloaded snapshots when the parser changes between builds. */
    @Suppress("DEPRECATION")
    private val appVersionCode: Long by lazy {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).longVersionCode
    }
    private val legacyManifest = AtomicFile(File(directory, "subscriptions.json"))
    private val prefs = appContext.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
    private val mutex = Mutex()
    @Volatile private var initialized = false
    /** True when a stored subscription manifest exists but could not be decoded. */
    @Volatile var loadFailed: Boolean = false
        private set
    /** True when hand-written rules exist but were dropped because the blob exceeded its cap. */
    @Volatile var userRulesLoadFailed: Boolean = false
        private set
    private val _subscriptions = MutableStateFlow(builtIns.map {
        Subscription(it.id, it.name, it.url, builtIn = true, enabled = it.enabledByDefault)
    })
    private val _busy = MutableStateFlow(false)
    private val _updating = MutableStateFlow(emptySet<String>())
    private val _lastError = MutableStateFlow<String?>(null)
    private val _autoUpdate = MutableStateFlow(prefs.getBoolean("auto_update", true))
    val subscriptions = _subscriptions.asStateFlow()
    val busy = _busy.asStateFlow()
    /** The subscription whose snapshot is being fetched right now, so its row can say so. */
    val updating = _updating.asStateFlow()
    val lastError = _lastError.asStateFlow()
    val autoUpdate = _autoUpdate.asStateFlow()

    /**
     * What happened to a rule the user wrote; the caller says which, so a tap that blocked nothing
     * is never reported as a block.
     */
    enum class RuleChange { ADDED, ALREADY_PRESENT, INVALID, FULL, TOO_LARGE, SAVE_FAILED }

    /**
     * Rules the user added by hand, oldest first.
     *
     * Kept in the same preference entry group as the subscription manifest rather than as a
     * [Subscription]: a subscription is something the app downloads, updates and can fail to fetch,
     * and a hand-written rule is none of those. It is loaded as one more payload in the same engine
     * snapshot, so it participates in blocking exactly like a list rule does.
     */
    private val _userRules = MutableStateFlow<List<String>>(emptyList())
    val userRules = _userRules.asStateFlow()

    suspend fun initialize() {
        if (!initialized || (deferredBuild && downloadsEnabled)) withContext(Dispatchers.IO) {
            mutex.withLock { initializeLocked() }
        }
    }

    /**
     * Adds one hand-written rule.
     *
     * The in-memory list is only advanced after the preference write is confirmed, so a rule that
     * did not reach disk is not reported as applied.
     *
     * A rule is judged by [BlockRules.isValidUserRule] and stored as it stands: one that hides the
     * document is the user's own choice, so it is neither refused nor asked about, and it reaches
     * the engine like any other. The picker writes through this path too, so what arrives here is
     * something the user typed, imported or picked.
     */
    suspend fun addUserRule(rule: String): RuleChange = withContext(Dispatchers.IO) {
        mutex.withLock {
            initializeLocked()
            if (userRulesLoadFailed) return@withLock RuleChange.SAVE_FAILED
            val line = rule.trim()
            if (!BlockRules.isValidUserRule(line)) return@withLock RuleChange.INVALID
            val current = _userRules.value
            if (current.any { it == line }) return@withLock RuleChange.ALREADY_PRESENT
            if (current.size >= MAX_USER_RULES) return@withLock RuleChange.FULL
            val next = current + line
            // Hand-written rules share one budget with the subscriptions in the engine snapshot,
            // so a rule that would push the combined payload past the limit has to be refused here.
            // Accepting it would persist a rule the engine then rejects wholesale, leaving the user
            // with a rule the settings show and the filter never applies.
            if (!fitsPayloadLimit(next)) return@withLock RuleChange.TOO_LARGE
            if (!persistUserRules(next)) return@withLock RuleChange.SAVE_FAILED
            _userRules.value = next
            rebuild()
            RuleChange.ADDED
        }
    }

    /** Removes one rule. False when it was not there, so the caller does not claim a removal. */
    suspend fun removeUserRule(rule: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            initializeLocked()
            if (userRulesLoadFailed) return@withLock false
            val line = rule.trim()
            val current = _userRules.value
            if (current.none { it == line }) return@withLock false
            val next = current.filterNot { it == line }
            if (!persistUserRules(next)) return@withLock false
            _userRules.value = next
            rebuild()
            true
        }
    }

    /** True when the write was confirmed; the caller must not publish the change otherwise. */
    private fun persistUserRules(rules: List<String>): Boolean = runCatching {
        val text = rules.joinToString("\n")
        require(FilterController.utf8Bytes(text) <= MAX_USER_RULES_BYTES)
        prefs.commitConfirmed(mapOf(USER_RULES_KEY to text))
    }.onSuccess { userRulesLoadFailed = false }.isSuccess

    // Snapshot filenames include the content digest. Reuse verified text only within this
    // initialisation or mutation, under the subscription mutex.
    private var verified: MutableMap<String, ValidatedPayload>? = null
    @Volatile private var deferredBuild = false


    private suspend fun initializeLocked() {
        if (initialized) {
            if (deferredBuild && downloadsEnabled) rebuild()
            return
        }
        directory.mkdirs()
        readRuleCounts()
        val hadManifest = prefs.contains(MANIFEST_KEY) || legacyManifest.baseFile.exists()
        val saved = runCatching {
            val text = prefs.getString(MANIFEST_KEY, null)
                ?: legacyManifest.openRead().use { TextDownloader.readText(it, 256 * 1024) }
            require(text.length <= 256 * 1024)
            JSONArray(text)
        }.getOrNull()
        // A missing manifest is a fresh install. An existing one that cannot be decoded is a
        // corrupt store: exporting the empty fallback would tell a later import to clear the
        // subscriptions and rules the user still has on disk.
        loadFailed = hadManifest && saved == null
        val records = mutableMapOf<String, JSONObject>()
        if (saved != null) for (i in 0 until minOf(saved.length(), MAX_CUSTOM_LISTS + builtIns.size)) {
            saved.optJSONObject(i)?.let { records[it.optString("id")] = it }
        }
        var recordsWereRekeyed = false
        val loaded = builtIns.map { source ->
            // Keep the selection and any verified download when a custom URL becomes a preset.
            val record = records.remove(source.id) ?: records.values.firstOrNull {
                it.optString("url").trim() == source.url
            }?.also {
                records.remove(it.optString("id"))
                recordsWereRekeyed = true
            }
            val list = decode(record, Subscription(source.id, source.name, source.url,
                builtIn = true, enabled = source.enabledByDefault))
            val previousId = record?.optString("id").orEmpty()
            if (previousId != source.id && ID.matches(previousId) && list.file != null) {
                val previous = readSavedPayload(list.copy(id = previousId))
                if (previous is SavedPayload.Loaded) {
                    return@map stage(list, previous.payload.text).copy(updatedAt = list.updatedAt, checkedAt = list.checkedAt)
                }
            }
            list
        }.toMutableList()
        records.values.take(MAX_CUSTOM_LISTS).forEach { value ->
            val id = value.optString("id")
            val url = value.optString("url")
            val name = value.optString("name")
            if (ID.matches(id) && TextDownloader.isHttpUrl(url) && name.isNotBlank() && name.length <= MAX_NAME_LENGTH) {
                loaded += decode(value, Subscription(id, name, url))
            }
        }
        if (saved == null && !loadFailed) migrateLegacy(loaded)
        val startupPayloads = HashMap<String, ValidatedPayload>(loaded.size)
        val manifestBefore = loaded.map(::manifestFields)
        _subscriptions.value = loaded.map { savedList ->
            val saved = savedList.file?.let { readSavedPayload(savedList) } ?: SavedPayload.Missing
            // A vanishing or stale file loses its reference (cleanup then deletes it); a failed read
            // keeps it, because one I/O error must not delete the only copy of a list.
            val list = if (saved is SavedPayload.Missing || saved is SavedPayload.Stale) {
                savedList.copy(file = null, etag = null, modified = null, validatorUrl = null, updatedAt = 0, checkedAt = 0)
            } else savedList
            if (saved is SavedPayload.Unreadable) {
                return@map list.copy(error = appContext.getString(R.string.filter_snapshot_unreadable))
            }
            val payload = (saved as? SavedPayload.Loaded)?.payload
            if (payload == null) list.copy(ruleCount = 0, bytes = 0)
            else {
                if (list.enabled) startupPayloads[requireNotNull(list.file)] = payload
                list.copy(ruleCount = payload.rules, bytes = payload.bytes)
            }
        }
        // A dropped or merged snapshot, or a count measured for the first time, has to reach the
        // manifest once; without this every cold start would re-read and re-hash the same file.
        val currentSubscriptions = _subscriptions.value
        if (!loadFailed && (recordsWereRekeyed || currentSubscriptions.map(::manifestFields) != manifestBefore)) {
            persist(currentSubscriptions)
            cleanup()
        }
        _userRules.value = readUserRules()
        persistRuleCounts()
        verified = startupPayloads
        try {
            rebuild()
            initialized = true
        } finally {
            verified = null
        }
    }

    /**
     * Reads the hand-written rules, keeping every one the user could have written themselves.
     *
     * A rule that hides the document is kept, shown and applied like any other — it is not silently
     * thrown away, and it does not make an export or a migration fail. Only a line that is not a
     * rule at all is dropped: it came from an older version or an edited preference file, and an
     * unparseable line makes the whole payload uncountable, so the engine would keep its previous
     * snapshot. The cleaned list is written back on the next change, not here: reading must not
     * write.
     */
    private fun readUserRules(): List<String> {
        val stored = prefs.getString(USER_RULES_KEY, null)
        if (stored == null) {
            userRulesLoadFailed = false
            return emptyList()
        }
        if (FilterController.utf8Bytes(stored) > MAX_USER_RULES_BYTES) {
            // Refusing the whole blob discards every rule the user wrote, which they cannot tell
            // apart from the rules never having been saved. Nothing else here writes a blob this
            // large, so it means the file was edited or truncated; mark the group so an export
            // does not turn the empty fallback into an instruction to clear another device.
            userRulesLoadFailed = true
            Log.w(TAG, "Hand-written rules exceeded $MAX_USER_RULES_BYTES bytes and were not loaded")
            return emptyList()
        }
        val lines = stored.lineSequence().map(String::trim).filter { it.isNotEmpty() }.toList()
        val valid = lines.filter(BlockRules::isValidUserRule)
        // Dropping a line that is not a rule silently and then exporting the remainder would still
        // replace the target's rules on import. Treat one of those, or truncation at the count cap,
        // as an unreadable store so the filtering group is omitted from the export instead.
        val failed = valid.size != lines.size || valid.distinct().size > MAX_USER_RULES
        userRulesLoadFailed = failed
        if (failed) {
            Log.w(TAG, "Hand-written rules contain invalid or excessive entries; not exporting them")
        }
        return valid
            // `addUserRule` refuses a duplicate, so a repeated line can only come from an edited
            // preference file; it is still dropped here, because the settings list keys its rows by
            // the rule text and two identical keys throw when the list is composed.
            .distinct()
            .take(MAX_USER_RULES)
            .toList()
    }

    /**
     * The stored rules the engine is given.
     *
     * A hand-written or imported rule is applied like any other, including one whose selector hides
     * the document: it is the user's own rule, so [BlockRules.isValidUserRule] is what decides
     * whether it can work at all, and only a rule that would break the rule file or be dropped by
     * the engine is left out.
     */
    private fun engineRules(rules: List<String>): List<String> = rules.filter(BlockRules::isValidUserRule)

    /** The fields [persist] writes; equal keys mean the manifest already describes these lists. */
    private fun manifestFields(list: Subscription): List<Any?> = listOf(
        list.id, list.enabled, list.ruleCount, list.bytes, list.file,
        list.updatedAt, list.checkedAt, list.etag, list.modified, list.validatorUrl,
    )

    private fun decode(value: JSONObject?, defaults: Subscription): Subscription {
        if (value == null) return defaults
        val filename = value.optString("file").takeIf { SNAPSHOT.matches(it) }
        return defaults.copy(enabled = value.optBoolean("enabled", defaults.enabled), file = filename,
            ruleCount = value.optInt("ruleCount", defaults.ruleCount),
            bytes = value.optInt("bytes", defaults.bytes),
            updatedAt = value.optLong("updatedAt"), checkedAt = value.optLong("checkedAt"),
            etag = value.optString("etag").takeIf { filename != null && it.isNotBlank() },
            modified = value.optString("modified").takeIf { filename != null && it.isNotBlank() },
            // Older builds only sent conditional requests to the original URL.
            validatorUrl = if (filename != null && (value.has("etag") || value.has("modified")))
                value.optString("validatorUrl", defaults.url) else null)
    }

    private fun migrateLegacy(loaded: MutableList<Subscription>) {
        val raw = appContext.getSharedPreferences("custom_filters", Context.MODE_PRIVATE).getString("lists", null) ?: return
        if (raw.length > 256 * 1024) return
        runCatching {
            val values = JSONArray(raw)
            // Built aside from [loaded], which belongs to the caller: a refused migration must
            // leave the in-memory list exactly as it was, not merely skip the write.
            val candidates = mutableListOf<Subscription>()
            for (i in 0 until minOf(values.length(), MAX_CUSTOM_LISTS)) {
                val item = values.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val name = item.optString("name").take(MAX_NAME_LENGTH)
                val url = item.optString("url")
                if (!ID.matches(id) || name.isBlank() || !TextDownloader.isHttpUrl(url)) continue
                var entry = Subscription(id, name, url)
                val old = File(appContext.cacheDir, "filter_lists/" + id + ".txt")
                runCatching {
                    val text = old.inputStream().use { TextDownloader.readText(it, FilterListFormat.MAX_BYTES) }
                    entry = stage(entry, text)
                }
                candidates += entry
            }
            // The same three ceilings every other write path checks. A migration that saved an
            // over-budget set would leave every list shown as enabled with a rule count while the
            // engine quietly kept its previous snapshot — the exact state checkSize exists to
            // prevent, and the one path that used to skip it.
            checkSize(loaded + candidates)
            persist(loaded + candidates)
            loaded += candidates
        }.onFailure { error ->
            // Nothing was persisted and nothing was added: the legacy store is left for a later
            // build, and the user is no worse off than before this ran.
            Log.w(TAG, "Legacy filter lists were not migrated: ${error.message}")
        }
    }

    fun setAutoUpdate(value: Boolean) {
        prefs.edit { putBoolean("auto_update", value) }
        _autoUpdate.value = value
    }

    suspend fun setEnabled(id: String, value: Boolean): Boolean = mutate(showBusy = false) {
        val next = _subscriptions.value.map { list ->
            if (list.id != id) list else {
                val enabled = list.copy(enabled = value)
                if (value && downloadsEnabled && readPayload(enabled) == null) {
                    _updating.value = setOf(id)
                    try { download(enabled) } finally { _updating.value = emptySet() }
                } else enabled
            }
        }
        // Enabling a list adds its rules to the engine snapshot, so it has to pass the same budget
        // a new rule does. Pure disabling only shrinks (or leaves unchanged) the configuration, so
        // an already over-budget store can still be reduced one list at a time.
        if (value) checkSize(next)
        persist(next)
        _subscriptions.value = next
        true
    }

    suspend fun remove(id: String): Boolean = mutate {
        val next = _subscriptions.value.filterNot { it.id == id && !it.builtIn }
        persist(next)
        _subscriptions.value = next
        true
    }

    suspend fun add(name: String, url: String): Boolean = mutate {
        val cleanName = name.trim()
        val cleanUrl = url.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= MAX_NAME_LENGTH && TextDownloader.isHttpUrl(cleanUrl))
        require(_subscriptions.value.none { it.url == cleanUrl }) { "Already subscribed" }
        require(_subscriptions.value.count { !it.builtIn } < MAX_CUSTOM_LISTS) { "Subscription limit reached" }
        val entry = Subscription(TextDownloader.sha256(cleanUrl).take(16), cleanName, cleanUrl)
        val list = if (downloadsEnabled) download(entry) else entry
        val next = _subscriptions.value + list
        checkSize(next)
        persist(next)
        _subscriptions.value = next
        true
    }

    /** Result of a config-only import: success plus how many lists await their first download. */
    data class ImportOutcome(val ok: Boolean, val pendingUpdates: Int)

    /** Atomic configuration + optional rule payloads captured under one mutex hold for export. */
    data class BackupSnapshot(
        val autoUpdate: Boolean,
        val subscriptions: List<Subscription>,
        val userRules: List<String>,
        val payloads: FilterSnapshots,
    )

    /** Captures subscription configuration and (optionally) validated rule files atomically. */
    suspend fun exportBackupSnapshot(includePayloads: Boolean = true): BackupSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock {
            initializeLocked()
            check(!loadFailed && !userRulesLoadFailed)
            val currentSubscriptions = _subscriptions.value
            val payloads = if (!includePayloads) {
                FilterSnapshots(emptyMap())
            } else {
                FilterSnapshots(buildMap {
                    currentSubscriptions.forEach { list ->
                        val payload = readValidatedPayload(list)
                        check(payload != null || list.file == null) { "Unreadable filter snapshot" }
                        if (payload != null) put(list.url, payload)
                    }
                })
            }
            BackupSnapshot(
                autoUpdate = _autoUpdate.value,
                subscriptions = currentSubscriptions,
                userRules = _userRules.value,
                payloads = payloads,
            )
        }
    }

    /** Export the rules actually in use, so migration also works without re-downloading lists. */
    suspend fun exportPayloads(): FilterSnapshots = exportBackupSnapshot(includePayloads = true).payloads

    /**
     * Applies subscription configuration and optional migration payloads without network requests.
     * Without payloads, custom lists with an existing local snapshot (same URL) keep
     * their cached rules; new ones start without a payload and show up as pending an
     * update. Unknown built-in ids must be filtered out by the caller.
     *
     * A null [customLists] means the file said nothing about custom subscriptions and
     * the current ones are kept untouched; an explicit (possibly empty) list replaces
     * them wholesale, so "absent" and "cleared" stay distinguishable. Hand-written rules
     * follow the same rule, for the same reason: an older file that never carried them
     * must not silently wipe the ones a user wrote on this device.
     */
    suspend fun importConfiguration(
        builtInStates: Map<String, Boolean>,
        customLists: List<Triple<String, String, Boolean>>?,
        enabled: Boolean? = null,
        autoUpdate: Boolean? = null,
        userRules: List<String>? = null,
        payloads: Map<String, String>? = null,
    ): ImportOutcome = withContext(Dispatchers.IO) {
        mutex.withLock {
            _busy.value = true
            _lastError.value = null
            var previousSnapshots: Set<String>? = null
            try {
                customLists?.let { validateCustomLists(it) }
                initializeLocked()
                verified = HashMap()
                // A partial import cannot retain subscriptions from an unreadable manifest.
                check(!loadFailed || customLists != null)
                val current = _subscriptions.value
                var next = current.map { subscription ->
                    if (subscription.builtIn && subscription.id in builtInStates) {
                        subscription.copy(enabled = builtInStates.getValue(subscription.id))
                    } else {
                        subscription
                    }
                }
                val nextRules = userRules?.let { rules ->
                    // Refused here rather than written and dropped: the engine ignores a rule it
                    // cannot read, so a file carrying one has to fail the group instead of
                    // importing as though it had been applied.
                    val cleaned = rules.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    require(cleaned.size <= MAX_USER_RULES) { "User rule limit reached" }
                    require(cleaned.all(BlockRules::isValidUserRule)) { "Unsupported user rule" }
                    cleaned
                } ?: _userRules.value
                if (customLists != null) {
                    next = next.filter { it.builtIn } // custom lists are replaced wholesale
                    require(customLists.size <= MAX_CUSTOM_LISTS) { "Subscription limit reached" }
                    val builtInByUrl = next.filter { it.builtIn }.associateBy { it.url }
                    for ((name, url, enabled) in customLists) {
                        val cleanName = name.trim()
                        val cleanUrl = url.trim()
                        require(cleanName.isNotEmpty() && cleanName.length <= MAX_NAME_LENGTH && TextDownloader.isHttpUrl(cleanUrl))
                        val bundled = builtInByUrl[cleanUrl]
                        if (bundled != null) {
                            next = next.map { if (it.id == bundled.id) it.copy(enabled = enabled) else it }
                            continue
                        }
                        // Reuse a cached payload when the same URL was already subscribed here.
                        val cached = current.firstOrNull { !it.builtIn && it.url == cleanUrl }
                        next += (cached?.copy(name = cleanName, enabled = enabled)
                            ?: Subscription(TextDownloader.sha256(cleanUrl).take(16), cleanName, cleanUrl, enabled = enabled))
                    }
                }
                if (payloads != null) {
                    // With an unreadable manifest, only files introduced by this import are safe to remove.
                    if (loadFailed) previousSnapshots = directory.list()?.mapTo(HashSet()) { it.removeSuffix(".bak") }
                    next = next.map { list ->
                        val text = payloads[list.url]
                        if (text == null) list.copy(file = null, bytes = 0, ruleCount = 0, etag = null, modified = null, validatorUrl = null,
                            updatedAt = 0, checkedAt = 0, error = null)
                        else stage(list, text, (payloads as? FilterSnapshots)?.payload(list.url)).copy(etag = null, modified = null, validatorUrl = null)
                    }
                }
                checkSize(next, nextRules)
                // Only an import that carries rules writes that key: a file that said nothing about
                // them leaves the stored text exactly as it was, including a version of it written
                // by a newer build than the one doing the importing.
                persist(next, enabled, autoUpdate, userRules?.let { nextRules })
                // The import wrote a fresh manifest, so an earlier decode failure no longer
                // describes what is on disk. Rules are only cleared when the file actually
                // carried a userRules list.
                loadFailed = false
                if (userRules != null) userRulesLoadFailed = false
                _subscriptions.value = next
                _userRules.value = nextRules
                filter?.reloadEnabledPreference()
                _autoUpdate.value = prefs.getBoolean("auto_update", true)
                val pending = if (downloadsEnabled) next.count { it.enabled && it.file == null } else 0
                ImportOutcome(ok = true, pendingUpdates = pending)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _lastError.value = appContext.getString(R.string.filter_operation_failed)
                ImportOutcome(ok = false, pendingUpdates = 0)
            } finally {
                try {
                    // A committed snapshot must reach the engine even when its UI closes.
                    withContext(NonCancellable) {
                        if (initialized) {
                            if (!loadFailed) cleanup() else previousSnapshots?.let(::cleanup)
                            rebuild()
                        }
                    }
                } finally {
                    verified = null
                    _busy.value = false
                }
            }
        }
    }

    /** Updates enabled subscriptions by default; a row's explicit update may target a disabled one. */
    suspend fun update(id: String? = null): Boolean = updateMatching { if (id == null) it.enabled else it.id == id }

    /** First payloads for enabled lists without an offline copy; no unrelated refreshes. */
    suspend fun updateMissing(): Boolean {
        initialize()
        val missing: (Subscription) -> Boolean = { it.enabled && it.file == null }
        if (!downloadsEnabled || _subscriptions.value.none(missing)) return true
        return updateMatching(showBusy = false, missing)
    }

    private val downloadsEnabled: Boolean get() = filter?.enabled?.value ?: prefs.getBoolean("enabled", false)

    private suspend fun updateMatching(showBusy: Boolean = true, matches: (Subscription) -> Boolean): Boolean = mutate(showBusy) {
        var allSucceeded = true
        // Prepare general and Chinese-site coverage before the remaining subscriptions.
        val targets = _subscriptions.value.filter(matches).sortedBy {
            when (it.id) { "easylist" -> 0; "easylist-china" -> 1; else -> 2 }
        }
        try {
            for ((index, target) in targets.withIndex()) {
                if (!downloadsEnabled) break
                _updating.value = setOf(target.id)
                try {
                    val nextList = download(target)
                    val next = _subscriptions.value.map { if (it.id == target.id) nextList else it }
                    checkSize(next)
                    persist(next)
                    _subscriptions.value = next
                    // A later slow source must not hold back rules that just became available.
                    if (target.file == null && nextList.enabled && index < targets.lastIndex) {
                        rebuild()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (!downloadsEnabled) break
                    allSucceeded = false
                    val message = if (target.file == null) R.string.filter_missing_snapshot else R.string.filter_update_failed
                    _subscriptions.value = _subscriptions.value.map {
                        if (it.id == target.id) it.copy(error = appContext.getString(message)) else it
                    }
                }
            }
        } finally {
            _updating.value = emptySet()
        }
        allSucceeded
    }

    private suspend fun download(list: Subscription): Subscription {
        val hasSnapshot = list.file != null && readValidatedPayload(list) != null
        val mirror = builtIns.firstOrNull { list.builtIn && it.id == list.id }?.mirrorUrl
        val addresses = listOfNotNull(mirror, list.url)
        for ((index, address) in addresses.withIndex()) {
            currentCoroutineContext().ensureActive()
            check(downloadsEnabled)
            val conditional = hasSnapshot && address == list.validatorUrl && (list.etag != null || list.modified != null)
            val reply: TextDownloader.Response
            val filename: String
            val payload: ValidatedPayload
            val text: String
            try {
                reply = fetch(address, list.etag.takeIf { conditional }, list.modified.takeIf { conditional })
                currentCoroutineContext().ensureActive()
                check(downloadsEnabled)
                text = reply.text ?: run {
                    if (!conditional) throw IOException("No matching snapshot for HTTP 304")
                    return list.copy(checkedAt = System.currentTimeMillis(), error = null)
                }
                filename = snapshotName(list, text)
                payload = validateSnapshot(filename, text)
            } catch (error: IOException) {
                if (index == addresses.lastIndex) throw error
                continue
            }
            return saveSnapshot(list, filename, payload).copy(
                etag = reply.etag, modified = reply.lastModified,
                validatorUrl = address.takeIf { reply.etag != null || reply.lastModified != null })
        }
        error("Missing subscription URL")
    }

    private suspend fun mutate(showBusy: Boolean = true, block: suspend () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (showBusy) _busy.value = true
            _lastError.value = null
            try {
                initializeLocked()
                check(!loadFailed) { "Subscription manifest could not be read" }
                verified = HashMap()
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _lastError.value = appContext.getString(R.string.filter_operation_failed)
                false
            } finally {
                try {
                    // A committed snapshot must reach the engine even when its UI closes.
                    // Keep the progress state until the native/CSS snapshot is active.
                    withContext(NonCancellable) {
                        if (initialized && !loadFailed) {
                            cleanup()
                            rebuild()
                        }
                    }
                } finally {
                    verified = null
                    if (showBusy) _busy.value = false
                }
            }
        }
    }

    /**
     * Refuses a configuration the engine would reject as a whole.
     *
     * Every path that changes what is enabled runs this, because the engine takes one snapshot of
     * subscription payloads plus the hand-written rules and refuses the whole set when any of the
     * three ceilings is passed. Checking only the subscription files leaves a configuration that
     * saves, shows as enabled, and then silently keeps the previous snapshot in the engine.
     *
     * A payload that cannot be read is counted as absent rather than as zero: the rebuild would
     * skip it too, and refusing a change over a list the engine will never see would be wrong.
     *
     * [rules] defaults to the stored hand-written rules, but every caller that is about to commit
     * a *different* set has to pass it: an import writes its rules after this check, so judging it
     * against the old ones would let a file through that the engine then refuses.
     */
    internal fun checkSize(lists: List<Subscription>, rules: List<String> = _userRules.value) {
        // Cache budget: every recorded snapshot counts, enabled or not. exportPayloads backs up
        // disabled snapshots too, and backup decode checks that whole payload sum against
        // MAX_TOTAL_BYTES — counting only enabled items here would write backups that cannot decode.
        val cacheBytes = lists.sumOf { it.bytes.toLong() }
        if (cacheBytes > FilterListFormat.MAX_TOTAL_BYTES) {
            throw IOException("Filter cache storage limit reached")
        }
        // Engine budget: only readable payloads of enabled lists plus active user rules travel in
        // one native snapshot. Unreadable or missing files are skipped by rebuild() as well.
        val sizes = lists.filter { it.enabled }.mapNotNull { readValidatedPayload(it)?.bytes }
        val active = engineRules(rules)
        val rulesBytes = if (active.isEmpty()) 0 else (active.sumOf { FilterController.utf8Bytes(it) } + (active.size - 1).coerceAtLeast(0)).toInt()
        if (!fitsPayloadLimit(sizes, rulesBytes)) throw IOException("Filter payload limit reached")
    }

    private fun snapshotName(list: Subscription, text: String) = list.id + "-" + TextDownloader.sha256(text) + ".txt"

    private fun stage(list: Subscription, text: String, checked: ValidatedPayload? = null): Subscription {
        val filename = snapshotName(list, text)
        val payload = validateSnapshot(filename, text, checked)
        return saveSnapshot(list, filename, payload)
    }

    private fun saveSnapshot(list: Subscription, filename: String, payload: ValidatedPayload): Subscription {
        val atomic = AtomicFile(File(directory, filename))
        // The name describes the verified input, not the existing file's contents.
        // A successful download/import must also replace a damaged copy at that path.
        atomic.writeUtf8(payload.text)
        verified?.set(filename, payload)
        persistRuleCounts()
        val now = System.currentTimeMillis()
        return list.copy(file = filename, bytes = payload.bytes, ruleCount = payload.rules,
            updatedAt = if (list.file == filename && list.updatedAt != 0L) list.updatedAt else now, checkedAt = now, error = null)
    }

    private fun readPayload(list: Subscription): String? = readValidatedPayload(list)?.text

    private fun readValidatedPayload(list: Subscription): ValidatedPayload? {
        val name = list.file ?: return null
        verified?.get(name)?.let { return it }
        val payload = (readSavedPayload(list) as? SavedPayload.Loaded)?.payload ?: return null
        verified?.set(name, payload)
        return payload
    }

    private fun readRuleCounts() {
        val text = prefs.getString(RULE_COUNTS_KEY, null) ?: return
        val stored = try { JSONObject(text) } catch (_: org.json.JSONException) { return }
        stored.keys().forEach { key ->
            // Keys are build-scoped; another build's measurements said nothing about this parser.
            if (!key.startsWith("snapshot:") || !key.endsWith(":$appVersionCode")) return@forEach
            val count = stored.optInt(key, -1)
            if (count > 0 && ruleCounts.size < MAX_CACHED_COUNTS) ruleCounts[key] = count
        }
    }

    /** What a record's snapshot turned out to be. */
    private sealed interface SavedPayload {
        data class Loaded(val payload: ValidatedPayload) : SavedPayload
        /** The record names a file that is no longer on disk. */
        data object Missing : SavedPayload
        /** The bytes are not the ones the name promises: the file is stale, not unreadable. */
        data object Stale : SavedPayload
        /** The file exists but the read itself failed; the reference is kept for a later start. */
        data object Unreadable : SavedPayload
    }

    private fun readSavedPayload(list: Subscription): SavedPayload {
        val name = list.file?.takeIf(SNAPSHOT::matches) ?: return SavedPayload.Missing
        val file = File(directory, name)
        if (!file.isFile) return SavedPayload.Missing
        val text = try {
            file.inputStream().use { TextDownloader.readText(it, FilterListFormat.MAX_BYTES) }
        } catch (_: IOException) {
            return SavedPayload.Unreadable
        }
        if (name != list.id + "-" + TextDownloader.sha256(text) + ".txt") return SavedPayload.Stale
        // The name carries the digest of these bytes, so it identifies them too; the build is part
        // of the key so a new parser re-validates each snapshot once instead of never.
        return try {
            SavedPayload.Loaded(validateSnapshot(name, text))
        } catch (_: IOException) {
            SavedPayload.Stale
        }
    }

    /** Digest-checked snapshots use counts only from the same parser revision. */
    private fun validateSnapshot(name: String, text: String, checked: ValidatedPayload? = null): ValidatedPayload {
        val key = "snapshot:$name:$appVersionCode"
        val cached = ruleCounts[key]
        if (checked == null && cached != null) {
            return ValidatedPayload(text, cached, FilterController.utf8Bytes(text).toInt())
        }
        val payload = checked?.takeIf { it.text === text } ?: FilterListFormat.inspect(text)
        if (cached != payload.rules) {
            if (ruleCounts.size >= MAX_CACHED_COUNTS) ruleCounts.clear()
            ruleCounts[key] = payload.rules
            ruleCountsDirty = true
        }
        return payload
    }

    private fun persistRuleCounts() {
        if (!ruleCountsDirty) return
        ruleCountsDirty = false
        prefs.edit { putString(RULE_COUNTS_KEY, JSONObject(ruleCounts.toMap()).toString()) }
    }

    /**
     * Whether [rules] leave room for them inside the engine’s aggregate payload limit.
     *
     * The same three ceilings [FilterController.replaceLists] enforces are checked here, before the
     * rule is written: per-payload, total payload, and count. Checking only the file size would still
     * let the combined snapshot be refused, which is the failure this exists to prevent.
     */
    private fun fitsPayloadLimit(rules: List<String>): Boolean {
        val enabled = _subscriptions.value.filter { it.enabled }
        val sizes = enabled.mapNotNull { readValidatedPayload(it)?.bytes }
        val active = engineRules(rules)
        return fitsPayloadLimit(sizes, (active.sumOf { FilterController.utf8Bytes(it) } + (active.size - 1).coerceAtLeast(0)).toInt())
    }

    /**
     * The arithmetic behind [fitsPayloadLimit], over sizes the caller already has.
     *
     * Split out so the three ceilings the engine enforces can be pinned directly: seeding payloads
     * near the 32 MiB limit just to watch one comparison fail would cost the test more than the
     * check it covers.
     */
    internal fun fitsPayloadLimit(existingPayloadBytes: List<Int>, rulesBytes: Int): Boolean {
        if (rulesBytes > MAX_USER_RULES_BYTES) return false
        if (existingPayloadBytes.size + 1 > FilterListFormat.MAX_LISTS) return false
        return existingPayloadBytes.sumOf { it.toLong() } + rulesBytes <= FilterListFormat.MAX_TOTAL_BYTES
    }

    private suspend fun rebuild() {
        if (filter == null) return
        if (!downloadsEnabled) {
            deferredBuild = true
            return
        }
        val enabled = _subscriptions.value.filter { it.enabled }.mapNotNull { list -> readPayload(list)?.let { list.name to it } }
        val rules = engineRules(_userRules.value)
        // One payload, named in the settings and in the "why was this blocked" report like any
        // other source. An empty list is left out rather than sent as an empty payload, which
        // FilterListFormat would reject for having no rules. Load manual rules first so a full
        // subscription cannot consume the cosmetic capacity before a saved user rule is applied.
        val payloads = if (rules.isEmpty()) enabled
            else listOf(appContext.getString(R.string.filter_user_rules) to rules.joinToString("\n")) + enabled
        // Null or a failed build leaves the engine holding its previous working snapshot while
        // FilterController still completes firstBuild so navigation is released. Keep retry intent
        // (deferredBuild) until a later explicit initialize/update lands this exact snapshot;
        // rebuild() itself never loops, and completed firstBuild keeps navigations off this path.
        if (filter.usesSnapshot(payloads)) {
            deferredBuild = false
            return
        }
        val job = filter.replaceLists(payloads.map { it.second }, payloads.map { it.first })
        if (job == null) Log.w(TAG, "Filter engine refused the ${payloads.size}-list snapshot")
        job?.join()
        deferredBuild = !filter.usesSnapshot(payloads)
    }

    private fun persist(
        lists: List<Subscription>,
        enabled: Boolean? = null,
        autoUpdate: Boolean? = null,
        userRules: List<String>? = null,
    ) {
        val array = JSONArray()
        lists.forEach { list ->
            array.put(JSONObject().put("id", list.id).put("name", list.name).put("url", list.url)
                .put("enabled", list.enabled).put("file", list.file).put("updatedAt", list.updatedAt)
                .put("checkedAt", list.checkedAt).put("etag", list.etag).put("modified", list.modified)
                .put("validatorUrl", list.validatorUrl).put("ruleCount", list.ruleCount).put("bytes", list.bytes))
        }
        val text = array.toString()
        require(text.length <= 256 * 1024) { "Subscription manifest too large" }
        // Hand-written rules ride in the same confirmed write: an import either lands whole or
        // leaves the previous configuration in place, never half of each.
        val rules = userRules?.joinToString("\n")?.also { require(FilterController.utf8Bytes(it) <= MAX_USER_RULES_BYTES) }
        prefs.commitConfirmed(buildMap {
            put(MANIFEST_KEY, text)
            enabled?.let { put("enabled", it) }
            autoUpdate?.let { put("auto_update", it) }
            rules?.let { put(USER_RULES_KEY, it) }
        })
        // The old AtomicFile is read only until the first successful migration/write.
        // Its payload filenames and HTTP validators are preserved verbatim in the JSON.
        legacyManifest.delete()
    }

    private fun cleanup(preserve: Set<String> = emptySet()) {
        val keep = _subscriptions.value.mapNotNullTo(HashSet()) { it.file }
        keep += preserve
        directory.listFiles()?.filter { SNAPSHOT.matches(it.name) && it.name !in keep }?.forEach {
            if (ruleCounts.remove("snapshot:${it.name}:$appVersionCode") != null) ruleCountsDirty = true
            it.delete()
        }
        // Dropping a file drops its measurement; persistRuleCounts writes only when that changed.
        persistRuleCounts()
    }

    companion object {
        /** Shared by decode, whole-file preflight and the repository write boundary. */
        fun validateCustomLists(lists: List<Triple<String, String, Boolean>>) {
            require(lists.size <= MAX_CUSTOM_LISTS) { "Subscription limit reached" }
            val urls = lists.map { it.second.trim() }
            require(urls.toSet().size == urls.size) { "Duplicate subscription URL" }
            lists.forEach { (name, url, _) ->
                require(name.trim().length in 1..MAX_NAME_LENGTH) { "Subscription name out of range" }
                require(TextDownloader.isHttpUrl(url.trim())) { "Invalid subscription URL" }
            }
        }

        private const val TAG = "FilterSubscriptions"
        private const val MANIFEST_KEY = "subscriptions_manifest"

        /** Hand-written rules. In the same preference file so a settings import commits them too. */
        private const val USER_RULES_KEY = "user_rules"
        private const val RULE_COUNTS_KEY = "rule_counts"
        /** Enough for every preset plus a long run of subscription snapshots. */
        private const val MAX_CACHED_COUNTS = 64

        /**
         * Ceiling on hand-written rules. Small on purpose: every rule is matched against every
         * request, and a list this size is already far past what someone types by hand.
         */
        const val MAX_USER_RULES = 500
        internal const val MAX_USER_RULES_BYTES = 64 * 1024
        const val MAX_NAME_LENGTH = 128
        const val MAX_CUSTOM_LISTS = 32
        private val ID = Regex("[a-f0-9]{16}")
        private val SNAPSHOT = Regex("[a-z0-9-]+-[a-f0-9]{64}\\.txt")
        private const val MIRROR = "https://cdn.jsdmirror.cn/gh"
        private const val ADGUARD_MIRROR = "$MIRROR/AdguardTeam/FiltersRegistry@master/platforms/extension/chromium/filters"
        val BUILT_INS = listOf(
            Source("easylist", "EasyList", "https://easylist.to/easylist/easylist.txt", "$MIRROR/easylist/easylist@gh-pages/easylist.txt", summaryRes = R.string.filter_easylist_summary),
            Source("easyprivacy", "EasyPrivacy", "https://easylist.to/easylist/easyprivacy.txt", "$MIRROR/easylist/easylist@gh-pages/easyprivacy.txt", summaryRes = R.string.filter_easyprivacy_summary),
            Source("easylist-china", "EasyList China", "https://easylist-downloads.adblockplus.org/easylistchina.txt", "$MIRROR/easylist/easylistchina@master/easylistchina.txt", summaryRes = R.string.filter_easylist_china_summary),
            Source("cjx-annoyance", "CJX Annoyance", "https://raw.githubusercontent.com/cjx82630/cjxlist/master/cjx-annoyance.txt",
                "$MIRROR/cjx82630/cjxlist@master/cjx-annoyance.txt", summaryRes = R.string.filter_cjx_summary),
            Source("adguard-mobile-ads", "AdGuard Mobile Ads", "https://filters.adtidy.org/extension/chromium/filters/11.txt",
                "$ADGUARD_MIRROR/11.txt", summaryRes = R.string.filter_mobile_ads_summary),
            Source("adguard-mobile-app-banners", "AdGuard Mobile App Banners", "https://filters.adtidy.org/extension/chromium/filters/20.txt",
                "$ADGUARD_MIRROR/20.txt", enabledByDefault = false, summaryRes = R.string.filter_app_banners_summary),
            Source("easylist-cookie", "EasyList Cookie", "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt",
                "https://fanboy.co.nz/fanboy-cookiemonster.txt", enabledByDefault = false, summaryRes = R.string.filter_cookie_summary),
        )
    }
}
