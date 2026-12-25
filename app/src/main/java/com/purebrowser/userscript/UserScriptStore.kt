package com.purebrowser.userscript

import android.content.Context
import android.util.AtomicFile
import com.purebrowser.core.TextDownloader
import com.purebrowser.core.writeUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Explicitly installed scripts only; opening a web page never installs executable code. */
class UserScriptStore(context: Context) {
    val interaction = UserScriptInteraction()
    /** [commitSeq] is one monotonic sequence per atomic commit shared by all its keys and its ack. */
    data class ValueChange(val id: String, val key: String, val old: Any?, val value: Any?,
        val session: PrivateSession?, val owner: Any?, val commitSeq: Long = 0L)
    private val _changes = kotlinx.coroutines.flow.MutableSharedFlow<ValueChange>(extraBufferCapacity = 256)
    val changes = _changes.asSharedFlow()
    private val directory = File(context.applicationContext.filesDir, "userscripts")
    private val manifest = AtomicFile(File(directory, "scripts.json"))
    private val mutex = Mutex()
    /** Guarded by [mutex]; advances once per successful atomic value commit. */
    private var commitSequence = 0L
    private val _scripts = MutableStateFlow<List<InstalledUserScript>>(emptyList())
    val scripts = _scripts.asStateFlow()
    @Volatile var initialized = false
        private set
    var loadFailed = false
        private set

    /**
     * GM values written during a private session, held here and nowhere else.
     *
     * A private session wipes its WebView profile and its cookies on exit; a script's values are
     * the one thing in that session this app would otherwise write to disk under a name that
     * outlives it. They are keyed by script id in memory, so two private tabs of the same script
     * see the same values while the session lasts, and nothing survives it.
     */
    class PrivateSession internal constructor() {
        internal val values = mutableMapOf<String, String>()
    }
    @Volatile var privateSession = PrivateSession()
        private set

    /**
     * A nonce that advances whenever a script's injected program would differ.
     *
     * A runtime watches this alongside the script list: private GM values are not part of any
     * [InstalledUserScript], so a private write changes what a script is injected with while every
     * script stays equal, and a list-keyed observer would never be woken at all. The runtime then
     * compares the values themselves per script, so the wake-up costs one script's rebuild rather
     * than every installed program.
     */
    private val programRevision = MutableStateFlow(0L)
    val programs: StateFlow<Long> = programRevision.asStateFlow()

    /** Raises [programs]; callers that mutate values reach the runtime through this. */
    fun notifyChanged() {
        programRevision.update { it + 1 }
    }

    /**
     * A private session's values were just discarded; the next one must not inherit them.
     *
     * [notifyChanged] is the same signal a saved-script edit raises, so a runtime that is watching
     * the store rebuilds what it injects. Without it a private write would be invisible to the
     * runtime, which caches the program per script and would keep handing the next document the
     * values from before the write.
     */
    fun beginPrivateSession() {
        privateSession = PrivateSession()
        notifyChanged()
    }

    fun endPrivateSession() {
        privateSession = PrivateSession()
        notifyChanged()
    }

    /**
     * The values to hand a script's next document, from the place that owns them for this session:
     * the private map while browsing privately, the saved script otherwise.
     */
    fun valuesFor(id: String, private: Boolean): String =
        if (private) privateSession.let { session -> synchronized(session) { session.values[id] } } ?: "{}"
        else _scripts.value.find { it.metadata.id == id }?.values ?: "{}"

    suspend fun initialize() = withContext(Dispatchers.IO) {
        mutex.withLock { initializeLocked() }
    }

    private fun initializeLocked() {
        if (initialized) return
        directory.mkdirs()
        if (manifest.baseFile.exists() || File(directory, "scripts.json.bak").exists()) {
            try {
                val json = manifest.openRead().use { JSONArray(TextDownloader.readText(it, MAX_MANIFEST_BYTES)) }
                require(json.length() <= MAX_SCRIPTS)
                val loaded = mutableListOf<InstalledUserScript>()
                for (i in 0 until json.length()) {
                    val entry = json.getJSONObject(i)
                    val source = entry.getString("source")
                    val metadata = UserScriptMetadata.parse(source)
                    val requires = entry.optJSONArray("requires") ?: JSONArray()
                    require(requires.length() <= UserScriptMetadata.MAX_REQUIRES)
                    val code = (0 until requires.length()).map { requires.getString(it) }
                    val resources = ScriptResource.readMap(entry.optJSONObject("resources") ?: JSONObject())
                    require(metadata.resources.keys.containsAll(resources.keys))
                    val file = valuesFile(metadata.id)
                    val values = if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
                        file.openRead().use { TextDownloader.readText(it, MAX_VALUES_BYTES) }
                            .also { JSONObject(it) }
                    } else "{}"
                    loaded += InstalledUserScript(metadata, source,
                        entry.optString("url").takeIf { TextDownloader.isHttpUrl(it) }, code,
                        entry.optBoolean("enabled") && metadata.supported && code.size == metadata.requires.size &&
                            resources.keys == metadata.resources.keys, values, resources)
                }
                require(loaded.map { it.metadata.id }.distinct().size == loaded.size)
                checkSize(loaded)
                _scripts.value = loaded
            } catch (_: Exception) {
                // Preserve the original file for recovery; do not replace unreadable scripts.
                loadFailed = true
            }
        }
        initialized = true
    }

    suspend fun install(source: String, sourceUrl: String?): InstalledUserScript = withContext(Dispatchers.IO) {
        val metadata = UserScriptMetadata.parse(source)
        // Dependencies are fetched only after the user accepts the installation preview.
        val dependencies = if (metadata.supported) metadata.requires.map {
            TextDownloader().get(it, MAX_REQUIRE_BYTES).text ?: throw IOException("Empty dependency")
        } else emptyList()
        val resources = if (metadata.supported) metadata.resources.mapValues { ScriptResource.fetch(it.value) } else emptyMap()
        mutex.withLock {
            initializeLocked()
            check(!loadFailed) { "Saved scripts could not be read" }
            val old = _scripts.value.find { it.metadata.id == metadata.id }
            require(old != null || _scripts.value.size < MAX_SCRIPTS) { "Script limit reached" }
            val script = InstalledUserScript(metadata, source,
                sourceUrl?.takeIf(TextDownloader::isHttpUrl), dependencies,
                enabled = metadata.supported && (old?.enabled ?: true), values = old?.values ?: "{}", resources = resources)
            val next = if (old == null) _scripts.value + script else _scripts.value.map {
                if (it.metadata.id == metadata.id) script else it
            }
            persist(next)
            _scripts.value = next
            script
        }
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            initializeLocked()
            val next = _scripts.value.map {
                if (it.metadata.id == id) it.copy(enabled = enabled && it.metadata.supported &&
                    it.requiredCode.size == it.metadata.requires.size && it.resources.keys == it.metadata.resources.keys) else it
            }
            persist(next)
            _scripts.value = next
        }
    }

    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            initializeLocked()
            val next = _scripts.value.filterNot { it.metadata.id == id }
            persist(next)
            _scripts.value = next
            if (Regex("[a-f0-9]{32}").matches(id)) valuesFile(id).delete()
            // A private session’s values live in memory only, so deleting the file does not
            // reach them. Leaving them behind means removing and reinstalling the same script in
            // one session brings the previous state back.
            val session = privateSession
            if (synchronized(session) { session.values.remove(id) } != null) notifyChanged()
        }
    }

    /**
     * Native side checks the current grant again, including after a script is disabled.
     *
     * [session] routes the write to its private map instead of the file. The validation is the same
     * either way — a private session grants a script no more storage than a normal one, it only
     * decides where the result may live.
     */
    suspend fun changeValue(
        id: String,
        operation: String,
        key: String,
        value: Any?,
        session: PrivateSession? = null,
        owner: Any? = null,
    ): Boolean = changeValueCommit(id, operation, key, value, session, owner) != 0L

    /**
     * Commits a write and returns its monotonic commit sequence, or 0L when rejected.
     * Callers that acknowledge writes can attach this sequence so a late acknowledgement never
     * overwrites a newer committed state learned from a broadcast or another acknowledgement.
     */
    internal suspend fun changeValueCommit(
        id: String,
        operation: String,
        key: String,
        value: Any?,
        session: PrivateSession? = null,
        owner: Any? = null,
    ): Long = withContext(Dispatchers.IO) {
        mutex.withLock {
            val script = _scripts.value.find { it.metadata.id == id && it.enabled } ?: return@withLock 0L
            val grant = when (operation) { "set" -> "GM_setValue"; "delete" -> "GM_deleteValue"; "setMany" -> "GM_setValues"; "deleteMany" -> "GM_deleteValues"; else -> return@withLock 0L }
            if (!script.metadata.grants(grant) || key.length > MAX_VALUE_KEY_CHARS || key.contains('\u0000')) return@withLock 0L
            // Capture the session before dispatching the request. A queued old write cannot reach
            // the next session's map, even if rotation happens while this write holds its lock.
            if (session != null) {
                val written = synchronized(session) {
                    if (session !== privateSession) return@synchronized null
                    val values = JSONObject(session.values[id] ?: "{}")
                    val changes = applyValues(values, operation, key, value) ?: return@synchronized null
                    if (values.length() > MAX_VALUE_KEYS) return@synchronized null
                    val encoded = values.toString()
                    if (encoded.toByteArray().size > MAX_VALUES_BYTES) return@synchronized null
                    session.values[id] = encoded
                    changes
                } ?: return@withLock 0L
                val commit = ++commitSequence
                notifyChanged()
                written.forEach { (key, old, next) -> _changes.emit(ValueChange(id, key, old, next, session, owner, commit)) }
                return@withLock commit
            }
            val values = JSONObject(script.values)
            val changes = applyValues(values, operation, key, value) ?: return@withLock 0L
            if (values.length() > MAX_VALUE_KEYS) return@withLock 0L
            val text = values.toString()
            if (text.toByteArray().size > MAX_VALUES_BYTES) return@withLock 0L
            valuesFile(id).writeUtf8(text)
            _scripts.value = _scripts.value.map { if (it.metadata.id == id) it.copy(values = text) else it }
            val commit = ++commitSequence
            changes.forEach { (key, old, next) -> _changes.emit(ValueChange(id, key, old, next, null, owner, commit)) }
            commit
        }
    }

    private fun applyValues(values: JSONObject, operation: String, key: String, value: Any?): List<Triple<String, Any?, Any?>>? {
        val updates = when (operation) {
            "setMany" -> (value as? JSONObject)?.let { obj -> obj.keys().asSequence().associateWith { obj.get(it) } } ?: return null
            "deleteMany" -> (value as? JSONArray)?.let { list -> (0 until list.length()).associate { list.getString(it) to null } } ?: return null
            "delete" -> mapOf(key to null)
            else -> mapOf(key to (value ?: JSONObject.NULL))
        }
        if (updates.keys.any { it.length > MAX_VALUE_KEY_CHARS || it.contains('\u0000') }) return null
        return updates.map { (name, next) ->
            val old = values.opt(name)
            if (next == null) values.remove(name) else values.put(name, next)
            Triple(name, old, next)
        }
    }

    suspend fun exportScripts(): List<InstalledUserScript> = withContext(Dispatchers.IO) {
        mutex.withLock {
            initializeLocked()
            check(!loadFailed) { "Saved scripts could not be read" }
            _scripts.value.map { script ->
                val file = valuesFile(script.metadata.id)
                if (file.baseFile.exists()) {
                    val values = file.openRead().use { TextDownloader.readText(it, MAX_VALUES_BYTES) }
                    JSONObject(values)
                    script.copy(values = values)
                } else script
            }
        }
    }

    suspend fun importScripts(scripts: List<InstalledUserScript>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            initializeLocked()
            check(!loadFailed) { "Saved scripts could not be read" }
            val previous = _scripts.value
            try {
                scripts.forEach { valuesFile(it.metadata.id).writeUtf8(it.values) }
                persist(scripts)
            } catch (error: Exception) {
                previous.forEach { old ->
                    try { valuesFile(old.metadata.id).writeUtf8(old.values) }
                    catch (rollback: IOException) { error.addSuppressed(rollback) }
                }
                scripts.filter { next -> previous.none { it.metadata.id == next.metadata.id } }
                    .forEach { valuesFile(it.metadata.id).delete() }
                throw error
            }
            _scripts.value = scripts
            previous.filter { old -> scripts.none { it.metadata.id == old.metadata.id } }
                .forEach { valuesFile(it.metadata.id).delete() }
            notifyChanged()
        }
    }

    private fun valuesFile(id: String) = AtomicFile(File(directory, id + ".values.json"))

    private fun persist(scripts: List<InstalledUserScript>) {
        check(!loadFailed) { "Saved scripts could not be read" }
        checkSize(scripts)
        val json = JSONArray()
        scripts.forEach { script ->
            json.put(JSONObject().put("source", script.source).put("url", script.sourceUrl)
                .put("resources", JSONObject().also { obj -> script.resources.forEach { (name, resource) -> obj.put(name, resource.json()) } })
                .put("requires", JSONArray(script.requiredCode)).put("enabled", script.enabled))
        }
        val encoded = json.toString()
        // JSON escaping and resource encoding count toward the same bound used at startup.
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_MANIFEST_BYTES) { "Script storage limit reached" }
        manifest.writeUtf8(encoded)
    }

    private fun checkSize(scripts: List<InstalledUserScript>) {
        val size = scripts.sumOf { script ->
            require(script.requiredCode.all { it.toByteArray().size <= MAX_REQUIRE_BYTES })
            script.source.toByteArray().size.toLong() + script.requiredCode.sumOf { it.toByteArray().size.toLong() } +
                script.resources.values.sumOf { it.bytes().size.toLong() }
        }
        require(size <= MAX_TOTAL_BYTES) { "Script storage limit reached" }
    }

    companion object {
        const val MAX_SCRIPTS = 24
        const val MAX_TOTAL_BYTES = 12 * 1024 * 1024
        private const val MAX_MANIFEST_BYTES = MAX_TOTAL_BYTES * 2
        const val MAX_REQUIRE_BYTES = 512 * 1024
        const val MAX_VALUES_BYTES = 64 * 1024
        const val MAX_VALUE_KEYS = 256
        const val MAX_VALUE_KEY_CHARS = 256
    }
}
