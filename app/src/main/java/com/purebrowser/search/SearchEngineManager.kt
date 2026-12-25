package com.purebrowser.search

import com.purebrowser.data.commitConfirmed
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject

/**
 * Manages search engine selection and custom search engines.
 */
class SearchEngineManager(
    private val context: Context,
    private val kind: SearchEngineKind = SearchEngineKind.WEB,
) {
    /**
     * True when a stored custom-engine list exists but could not be read completely (JSON read
     * failure, blank payload, skipped, duplicate, colliding or excess entries). Daily reads still
     * return the tolerated subset; backup export treats this flag as an unreadable group.
     */
    @Volatile var loadFailed: Boolean = false
        private set

    private val prefs: SharedPreferences =
        context.getSharedPreferences("search_engines", Context.MODE_PRIVATE)

    companion object {
        private const val TAG = "SearchEngineManager"
        // Settings import and both search kinds use separate managers over the same file.
        private val engineLock = Any()
        internal const val MAX_CUSTOM_ENGINES = 12
        private const val MAX_NAME_LENGTH = 64
        private const val MAX_TEMPLATE_LENGTH = 2_048
        private const val MAX_PERSISTED_JSON_LENGTH = 64 * 1024

        /**
         * Runs every rule a custom engine list must satisfy, without writing anything:
         * settings imports call this to reject a bad file before any group is applied.
         */
        internal fun isValidCustomEngineList(kind: SearchEngineKind, engines: List<SearchEngine>): Boolean {
            if (engines.size > MAX_CUSTOM_ENGINES) return false
            if (engines.any { !Regex("custom_[A-Za-z0-9_]{1,60}").matches(it.id) || !it.isCustom || it.name.isBlank() }) return false
            if (engines.map { it.id }.toSet().size != engines.size) return false
            if (engines.map { it.name.trim().lowercase() }.toSet().size != engines.size) return false
            for (engine in engines) {
                if (engine.name.length > MAX_NAME_LENGTH || engine.searchUrlTemplate.length > MAX_TEMPLATE_LENGTH) return false
                if (!kind.isValidTemplate(engine.searchUrlTemplate)) return false
                if (!kind.isValidSuggestTemplate(engine.suggestUrl)) return false
            }
            if (engines.any { engine -> kind.builtIns.any { it.name.equals(engine.name.trim(), ignoreCase = true) } }) return false
            return buildCustomEnginesJson(engines).length <= MAX_PERSISTED_JSON_LENGTH
        }

        private fun buildCustomEnginesJson(engines: List<SearchEngine>): String {
            val array = JSONArray()
            engines.take(MAX_CUSTOM_ENGINES).forEach { engine ->
                array.put(
                    JSONObject()
                        .put("id", engine.id)
                        .put("name", engine.name)
                        .put("url", engine.searchUrlTemplate)
                        .apply { engine.suggestUrl?.let { put("suggestUrl", it) } },
                )
            }
            return array.toString()
        }

        private fun SearchEngineKind.isValidSuggestTemplate(template: String?): Boolean =
            if (this == SearchEngineKind.IMAGE) template.isNullOrBlank()
            else SearchSuggestionProvider.isValidSuggestTemplate(template)

        /** Replace exactly one token without accepting extra braces or a stray percent sign. */
        internal fun templateProbe(template: String, placeholder: String): String? {
            val token = if (placeholder in template) placeholder else "%s"
            val index = template.indexOf(token)
            if (index < 0) return null
            val probe = template.replaceRange(index, index + token.length, "query")
            if ('{' in probe || '}' in probe || "%s" in probe || template.getOrNull(index - 1) == '%') return null
            return probe
        }

        private fun SearchEngineKind.isValidTemplate(template: String): Boolean {
            if (template.isEmpty() || template.any { it.isWhitespace() || it.isISOControl() }) {
                return false
            }
            val probe = templateProbe(template, placeholder) ?: return false
            val parsed = probe.toUri()
            val scheme = parsed.scheme?.lowercase() ?: return false
            return (scheme == "http" || scheme == "https") && !parsed.host.isNullOrBlank()
        }
    }

    private val currentKey = if (kind == SearchEngineKind.WEB) "current_engine_id" else "current_image_engine_id"
    private val customKey = if (kind == SearchEngineKind.WEB) "custom_engines" else "custom_image_engines"
    private val defaultEngine = kind.builtIns.first()
    private val builtinIds = kind.builtIns.mapTo(HashSet()) { it.id }
    private val builtinNames = kind.builtIns.mapTo(HashSet()) { it.name.lowercase() }

    internal fun initializeWelcomeEngine() = synchronized(engineLock) {
        if (!prefs.contains(currentKey)) setCurrentEngine(SearchEngine.BING)
    }

    /**
     * Gets the currently selected search engine.
     */
    fun getCurrentEngine(): SearchEngine = synchronized(engineLock) {
        val id = prefs.getString(currentKey, defaultEngine.id) ?: defaultEngine.id
        getEngineById(id) ?: defaultEngine
    }

    /**
     * Sets the current search engine.
     */
    fun setCurrentEngine(engine: SearchEngine) {
        setCurrentEngineById(engine.id)
    }

    /**
     * Sets the current search engine by ID.
     */
    fun setCurrentEngineById(id: String): Unit = synchronized(engineLock) {
        // Never persist an ID that cannot be resolved.  A malformed preference should
        // fall back to the built-in default on the next read rather than making every
        // caller handle a dangling engine object.
        if (getEngineById(id) != null) {
            prefs.edit { putString(currentKey, id) }
        } else {
            prefs.edit { remove(currentKey) }
        }
    }

    /**
     * Gets all available search engines (built-in + custom).
     */
    fun getAvailableEngines(): List<SearchEngine> = synchronized(engineLock) {
        kind.builtIns + getCustomEngines()
    }

    /**
     * Gets a search engine by its ID.
     */
    fun getEngineById(id: String): SearchEngine? {
        return getAvailableEngines().find { it.id == id }
    }

    /**
     * Adds a custom search engine. [suggestUrlTemplate] is an optional HTTPS OpenSearch
     * JSON template used for online suggestions; null or blank disables online
     * suggestions for this engine without affecting submit-search.
     */
    fun addCustomEngine(
        name: String,
        searchUrlTemplate: String,
        suggestUrlTemplate: String? = null,
    ): SearchEngine = synchronized(engineLock) {
        val cleanName = name.trim()
        val cleanTemplate = searchUrlTemplate.trim()
        val cleanSuggest = suggestUrlTemplate?.trim().orEmpty().ifEmpty { null }
        validateCustomEngine(cleanName, cleanTemplate, cleanSuggest)

        val existing = getCustomEngines()
        require(existing.size < MAX_CUSTOM_ENGINES) {
            "Too many custom search engines (maximum $MAX_CUSTOM_ENGINES)"
        }
        require(cleanName.lowercase() !in builtinNames &&
            existing.none { it.name.equals(cleanName, ignoreCase = true) }) {
            "A custom search engine with this name already exists"
        }

        val id = "custom_${System.currentTimeMillis()}_${(0..9999).random()}"
        val engine = SearchEngine(
            id = id,
            name = cleanName,
            searchUrlTemplate = cleanTemplate,
            suggestUrl = cleanSuggest,
            isCustom = true,
        )

        saveCustomEngines(existing + engine)

        engine
    }

    /**
     * Removes a custom search engine.
     */
    fun removeCustomEngine(id: String): Unit = synchronized(engineLock) {
        val engines = getCustomEngines().filter { it.id != id }
        saveCustomEngines(engines)

        // If removed engine was current, reset to default
        if (prefs.getString(currentKey, null) == id) {
            setCurrentEngineById(defaultEngine.id)
        }
    }

    /** Both kinds share one preference file so a backup applies them atomically. */
    fun importSettings(
        customEngines: List<SearchEngine>?,
        currentEngineId: String?,
        customImageEngines: List<SearchEngine>? = null,
        currentImageEngineId: String? = null,
    ): Unit = synchronized(engineLock) {
        val values = importValues(customEngines, currentEngineId).toMutableMap()
        if (customImageEngines != null || currentImageEngineId != null) {
            values.putAll(SearchEngineManager(context, SearchEngineKind.IMAGE)
                .importValues(customImageEngines, currentImageEngineId))
        }
        prefs.commitConfirmed(values)
    }

    internal fun importValues(
        customEngines: List<SearchEngine>?,
        currentEngineId: String?,
    ): Map<String, Any> = synchronized(engineLock) {
        if (customEngines == null && currentEngineId == null) return@synchronized emptyMap()
        require(customEngines == null || isValidCustomEngineList(kind, customEngines)) { "Invalid custom engine list" }
        val finalEngines = kind.builtIns + (customEngines ?: getCustomEngines())
        val finalId = currentEngineId ?: getCurrentEngine().id
        require(finalEngines.any { it.id == finalId }) { "Current engine does not resolve" }
        buildMap {
            customEngines?.let { put(customKey, buildCustomEnginesJson(it)) }
            put(currentKey, finalId)
        }
    }

    private fun getCustomEngines(): List<SearchEngine> {
        val json = prefs.getString(customKey, null)
        if (json == null) {
            loadFailed = false
            return emptyList()
        }
        if (json.length > MAX_PERSISTED_JSON_LENGTH) {
            loadFailed = true
            Log.w(TAG, "Stored custom engines exceed $MAX_PERSISTED_JSON_LENGTH characters; ignoring them")
            return emptyList()
        }
        // Simple JSON parsing - format: [{id,name,url}]
        return try {
            parseCustomEnginesJson(json)
        } catch (e: Exception) {
            // Reporting none hides the engines until something rewrites the preference, so the
            // reason has to reach the log; nothing here deletes the stored value.
            loadFailed = true
            Log.w(TAG, "Unreadable custom engines; ignoring them", e)
            emptyList()
        }
    }

    private fun saveCustomEngines(engines: List<SearchEngine>) {
        require(isValidCustomEngineList(kind, engines)) { "Invalid or oversized custom engine list" }
        val json = buildCustomEnginesJson(engines)
        prefs.edit { putString(customKey, json) }
        loadFailed = false
    }

    private fun parseCustomEnginesJson(json: String): List<SearchEngine> {
        val array = JSONArray(json)
        var complete = true
        val engines = buildList<SearchEngine> {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index)
                if (item == null) {
                    complete = false
                    continue
                }
                val id = item.optString("id").trim()
                val rawName = item.optString("name").trim()
                val rawUrl = item.optString("url").trim()
                val rawSuggest = item.optString("suggestUrl").trim()
                if (rawName.length > MAX_NAME_LENGTH || rawUrl.length > MAX_TEMPLATE_LENGTH) {
                    complete = false
                    continue
                }
                if (rawSuggest.isNotEmpty() &&
                    (rawSuggest.length > MAX_TEMPLATE_LENGTH ||
                        !kind.isValidSuggestTemplate(rawSuggest))
                ) {
                    complete = false
                    continue
                }
                val name = rawName
                val url = rawUrl
                // Ignore duplicate IDs/names from a hand-edited or truncated preference blob.
                // Built-ins are resolved first, so a custom entry also may not shadow one of
                // their IDs or names.
                if (id.isNotEmpty() && name.isNotEmpty() && kind.isValidTemplate(url) &&
                    !builtinIds.contains(id) && name.lowercase() !in builtinNames &&
                    none { it.id == id || it.name.equals(name, true) }
                ) {
                    add(
                        SearchEngine(
                            id = id,
                            name = name,
                            searchUrlTemplate = url,
                            suggestUrl = rawSuggest.ifEmpty { null },
                            isCustom = true,
                        ),
                    )
                    if (size >= MAX_CUSTOM_ENGINES && index < array.length() - 1) {
                        complete = false
                        break
                    }
                } else {
                    complete = false
                }
            }
        }
        loadFailed = !complete
        if (!complete) Log.w(TAG, "Stored custom engines contain skipped or excess entries; omitting them from backups")
        return engines
    }

    private fun validateCustomEngine(name: String, template: String, suggestTemplate: String?) {
        require(name.isNotEmpty()) { "Search engine name must not be blank" }
        require(name.length <= MAX_NAME_LENGTH) {
            "Search engine name is too long (maximum $MAX_NAME_LENGTH characters)"
        }
        require(template.length <= MAX_TEMPLATE_LENGTH) {
            "Search URL is too long (maximum $MAX_TEMPLATE_LENGTH characters)"
        }
        require(kind.isValidTemplate(template)) {
            "Search URL must be an HTTP(S) URL with exactly one ${kind.placeholder} or %s placeholder"
        }
        if (suggestTemplate != null) {
            require(kind.isValidSuggestTemplate(suggestTemplate)) {
                "Suggest URL must be HTTPS with a host and exactly one {query} or %s placeholder"
            }
        }
    }
}
