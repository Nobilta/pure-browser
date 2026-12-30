package com.purebrowser.data

import com.purebrowser.R
import com.purebrowser.privacy.ClearDataRequest
import android.content.Context
import androidx.core.content.edit
import com.purebrowser.core.PlaybackSpeed
import kotlinx.coroutines.CompletableDeferred

enum class ThemeMode(val labelRes: Int) {
    SYSTEM(R.string.ui_system_default), LIGHT(R.string.ui_light), DARK(R.string.ui_dark),
}

data class VideoPreferences(
    val enhancedControls: Boolean = true,
    val verticalGestures: Boolean = true,
    val horizontalSeek: Boolean = true,
    val holdToBoost: Boolean = true,
    val boostRate: Float = 2f,
    val preferredSpeed: Float = PlaybackSpeed.DEFAULT,
    val backgroundPlayback: Boolean = false,
)

data class BrowserPreferences(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val video: VideoPreferences = VideoPreferences(),
    val bottomAddressBar: Boolean = false,
    val fixedTopBar: Boolean = false,
    val swipeTabs: Boolean = false,
    /** Pull down from the top of the page to reload it; off until the user opts in. */
    val pullToRefresh: Boolean = false,
    /** Check the public release manifest once per process start and offer a newer build. */
    val autoCheckUpdates: Boolean = true,
    /**
     * The user's wish to browse incognito. Persisted across restarts, unlike the live
     * session in PrivacyMode: every cold start opens a brand-new incognito session and
     * never restores private tabs or cookies.
     */
    val incognitoEnabled: Boolean = false,
    /** Local bookmark matches in the omnibar suggestions dropdown. */
    val bookmarkSuggestionsEnabled: Boolean = true,
    /** Local normal-mode browsing history matches in the omnibar suggestions dropdown. */
    val historySuggestionsEnabled: Boolean = true,
    /** Online search suggestions in normal mode; the input is sent to the current engine. */
    val searchSuggestionsEnabled: Boolean = true,
    /**
     * Online search suggestions in incognito. Off by default: the user must opt in
     * before any incognito input leaves the device.
     */
    val privateSearchSuggestionsEnabled: Boolean = false,
    /** Clear ordinary browsing data when the user explicitly exits. */
    val clearOnExit: Boolean = false,
    val clearScope: ClearDataRequest = ClearDataRequest(),
    /**
     * Preselected on first use. Reporting starts only after setup in a normal foreground window.
     * Existing explicit choices survive upgrades and settings imports that omit this key.
     */
    val crashAndStatsEnabled: Boolean = true,
    /** Global cap; per-site permission cannot override it. */
    val blockThirdPartyCookies: Boolean = false,
    /**
     * The user's wish for immersive browsing: system bars, omnibar and toolbar stay
     * hidden and the page fills the screen. A small floating entry point keeps
     * browser actions reachable; unlike video fullscreen this never recreates the
     * WebView or changes the profile.
     */
    val browserFullscreenEnabled: Boolean = false,
    val secureDns: com.purebrowser.network.SecureDnsSettings = com.purebrowser.network.SecureDnsSettings(),
) {
    fun onlineSuggestionsEnabled(isIncognito: Boolean): Boolean =
        if (isIncognito) privateSearchSuggestionsEnabled else searchSuggestionsEnabled
}

/** Explicit preferences only; visited URLs, cookies and temporary playback state stay elsewhere. */
class BrowserPreferencesRepository(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE)

    val clearScopeDamaged get() = ClearDataRequest.stored(prefs.all["clear_scope"]) == null

    private fun read(
        scope: ClearDataRequest? = ClearDataRequest.stored(prefs.all["clear_scope"]),
        legacySpeed: Boolean = false,
    ) = BrowserPreferences(
        secureDns = com.purebrowser.network.SecureDnsSettings(
            enabled = prefs.getBoolean("doh_enabled", false),
            customUrl = prefs.getString("doh_custom_url", "").orEmpty(),
            customBootstrap = prefs.getString("doh_custom_bootstrap", "").orEmpty(),
            scope = com.purebrowser.network.SecureDnsScope.entries.firstOrNull {
                it.name == prefs.getString("doh_scope", "ALL")
            } ?: com.purebrowser.network.SecureDnsScope.ALL,
            domains = prefs.getString("doh_domains", "").orEmpty(),
            provider = com.purebrowser.network.SecureDnsProvider.entries.firstOrNull {
                it.name == prefs.getString("doh_provider", "DNSPOD")
            } ?: com.purebrowser.network.SecureDnsProvider.DNSPOD,
        ),
        bottomAddressBar = prefs.getBoolean("bottom_address_bar", false),
        fixedTopBar = prefs.getBoolean("fixed_top_bar", false),
        swipeTabs = prefs.getBoolean("swipe_tabs", false),
        pullToRefresh = prefs.getBoolean("pull_to_refresh", false),
        autoCheckUpdates = prefs.getBoolean("auto_check_updates", true),
        incognitoEnabled = prefs.getBoolean("incognito_enabled", false),
        bookmarkSuggestionsEnabled = prefs.getBoolean("bookmark_suggestions_enabled", true),
        historySuggestionsEnabled = prefs.getBoolean("history_suggestions_enabled", true),
        searchSuggestionsEnabled = prefs.getBoolean("search_suggestions_enabled", true),
        privateSearchSuggestionsEnabled = prefs.getBoolean("private_search_suggestions_enabled", false),
        clearScope = scope ?: ClearDataRequest(emptySet()),
        clearOnExit = scope != null && prefs.getBoolean("clear_on_exit", false),
        crashAndStatsEnabled = prefs.getBoolean("crash_and_stats_enabled", true),
        blockThirdPartyCookies = prefs.getBoolean("block_third_party_cookies", false),
        browserFullscreenEnabled = prefs.getBoolean("browser_fullscreen_enabled", false),
        theme = runCatching { ThemeMode.valueOf(prefs.getString("theme", "SYSTEM").orEmpty()) }
            .getOrDefault(ThemeMode.SYSTEM),
        video = VideoPreferences(
            backgroundPlayback = prefs.getBoolean("video_background", false),
            enhancedControls = prefs.getBoolean("video_controls", true),
            verticalGestures = prefs.getBoolean("video_vertical", true),
            horizontalSeek = prefs.getBoolean("video_seek", true),
            holdToBoost = prefs.getBoolean("video_hold", true),
            boostRate = prefs.getFloat("video_boost", 2f).takeIf { it in PlaybackSpeed.BOOST_OPTIONS } ?: 2f,
            preferredSpeed = preferredSpeed(legacySpeed),
        ),
    )

    /**
     * The saved speed. An old release kept the chosen speed after the user turned "remember
     * playback speed" off and then never applied it, so a migration exports [PlaybackSpeed.DEFAULT]
     * for that state instead of replaying a speed the user switched off. Only an explicitly saved
     * `false` counts, and only with a speed this build offers: a missing key says nothing about
     * the switch. This reads only; the source device keeps its own saved values.
     */
    private fun preferredSpeed(legacySpeed: Boolean): Float {
        val saved = PlaybackSpeed.normalizeSelection(prefs.getFloat("video_speed", 1f))
        if (legacySpeed && saved != null && prefs.all["video_remember_speed"] == false) return PlaybackSpeed.DEFAULT
        return saved ?: 1f
    }

    /**
     * The preferences a migration exports. Only the bridge build reads the old app's own
     * preference file, where a saved speed may outlive the retired switch; every other build
     * keeps the plain [load].
     */
    fun loadForMigration(): BrowserPreferences = synchronized(prefs) { read(legacySpeed = true) }

    /**
     * Persists the incognito wish with a confirmed result. A mode switch must only happen
     * after this succeeds, so unlike [save] this reports the disk write instead of firing
     * and forgetting. Call from an IO dispatcher.
     */
    fun saveIncognitoEnabled(value: Boolean): Boolean = synchronized(prefs) {
        runCatching { commit(mapOf("incognito_enabled" to value)) }.isSuccess
    }

    /** Restore the in-memory value too: a failed commit must not enable fullscreen on reload. */
    fun saveBrowserFullscreenEnabled(value: Boolean): Boolean = synchronized(prefs) {
        runCatching { commit(mapOf("browser_fullscreen_enabled" to value)) }.isSuccess
    }

    fun load(): BrowserPreferences = synchronized(snapshotLock) { pendingCommit?.before ?: read() }

    /** Android can dispatch a change listener before commit() returns to its caller. */
    internal suspend fun loadAfterChange(): BrowserPreferences {
        synchronized(snapshotLock) { pendingCommit }?.finished?.await()
        return load()
    }

    /** commit() changes Android's memory before fsync. Keep the previous value visible through rollback. */
    private fun commit(values: Map<String, Any?>) {
        val pending = PendingCommit(read())
        synchronized(snapshotLock) { pendingCommit = pending }
        try {
            prefs.commitConfirmed(values)
        } finally {
            synchronized(snapshotLock) { pendingCommit = null }
            pending.finished.complete(Unit)
        }
    }

    /**
     * Applies one UI change against the values currently on disk rather than overwriting the whole
     * snapshot the UI was built from. A settings import can commit a field while the settings sheet
     * is open; the next toggle must not put the pre-import snapshot back.
     */
    fun saveChanged(base: BrowserPreferences, target: BrowserPreferences, confirmed: Boolean = false): BrowserPreferences =
        synchronized(prefs) {
            val preserveDamaged = clearScopeDamaged &&
                target.clearScope == base.clearScope && target.clearOnExit == base.clearOnExit
            write(mergeChanged(base, target, read()), confirmed, preserveDamaged)
        }

    /** Runs a read-modify-write atomically with respect to every other repository write. */
    fun update(
        transform: (BrowserPreferences) -> BrowserPreferences,
        confirmed: Boolean = false,
        clearDamagedScope: Boolean = false,
    ): BrowserPreferences =
        synchronized(prefs) {
            val current = read()
            val next = transform(current)
            val preserveDamaged = !clearDamagedScope && clearScopeDamaged &&
                next.clearScope == current.clearScope && next.clearOnExit == current.clearOnExit
            write(next, confirmed, preserveDamaged)
        }

    fun save(value: BrowserPreferences, confirmed: Boolean = false): BrowserPreferences =
        synchronized(prefs) { write(value, confirmed) }

    private fun mergeChanged(
        base: BrowserPreferences,
        target: BrowserPreferences,
        current: BrowserPreferences,
    ): BrowserPreferences {
        fun <T> changed(before: T, after: T, existing: T): T = if (after != before) after else existing
        val video = target.video
        val baseVideo = base.video
        val currentVideo = current.video
        return current.copy(
            secureDns = current.secureDns.copy(
                enabled = changed(base.secureDns.enabled, target.secureDns.enabled, current.secureDns.enabled),
                provider = changed(base.secureDns.provider, target.secureDns.provider, current.secureDns.provider),
                customUrl = changed(base.secureDns.customUrl, target.secureDns.customUrl, current.secureDns.customUrl),
                customBootstrap = changed(base.secureDns.customBootstrap, target.secureDns.customBootstrap, current.secureDns.customBootstrap),
                scope = changed(base.secureDns.scope, target.secureDns.scope, current.secureDns.scope),
                domains = changed(base.secureDns.domains, target.secureDns.domains, current.secureDns.domains),
            ),
            theme = changed(base.theme, target.theme, current.theme),
            bottomAddressBar = changed(base.bottomAddressBar, target.bottomAddressBar, current.bottomAddressBar),
            fixedTopBar = changed(base.fixedTopBar, target.fixedTopBar, current.fixedTopBar),
            swipeTabs = changed(base.swipeTabs, target.swipeTabs, current.swipeTabs),
            pullToRefresh = changed(base.pullToRefresh, target.pullToRefresh, current.pullToRefresh),
            autoCheckUpdates = changed(base.autoCheckUpdates, target.autoCheckUpdates, current.autoCheckUpdates),
            incognitoEnabled = changed(base.incognitoEnabled, target.incognitoEnabled, current.incognitoEnabled),
            bookmarkSuggestionsEnabled = changed(
                base.bookmarkSuggestionsEnabled, target.bookmarkSuggestionsEnabled, current.bookmarkSuggestionsEnabled,
            ),
            historySuggestionsEnabled = changed(
                base.historySuggestionsEnabled, target.historySuggestionsEnabled, current.historySuggestionsEnabled,
            ),
            searchSuggestionsEnabled = changed(
                base.searchSuggestionsEnabled, target.searchSuggestionsEnabled, current.searchSuggestionsEnabled,
            ),
            privateSearchSuggestionsEnabled = changed(
                base.privateSearchSuggestionsEnabled, target.privateSearchSuggestionsEnabled,
                current.privateSearchSuggestionsEnabled,
            ),
            clearScope = changed(base.clearScope, target.clearScope, current.clearScope),
            clearOnExit = changed(base.clearOnExit, target.clearOnExit, current.clearOnExit),
            crashAndStatsEnabled = changed(
                base.crashAndStatsEnabled, target.crashAndStatsEnabled, current.crashAndStatsEnabled,
            ),
            blockThirdPartyCookies = changed(base.blockThirdPartyCookies, target.blockThirdPartyCookies, current.blockThirdPartyCookies),
            browserFullscreenEnabled = changed(
                base.browserFullscreenEnabled, target.browserFullscreenEnabled, current.browserFullscreenEnabled,
            ),
            video = currentVideo.copy(
                backgroundPlayback = changed(
                    baseVideo.backgroundPlayback, video.backgroundPlayback, currentVideo.backgroundPlayback,
                ),
                enhancedControls = changed(
                    baseVideo.enhancedControls, video.enhancedControls, currentVideo.enhancedControls,
                ),
                verticalGestures = changed(
                    baseVideo.verticalGestures, video.verticalGestures, currentVideo.verticalGestures,
                ),
                horizontalSeek = changed(
                    baseVideo.horizontalSeek, video.horizontalSeek, currentVideo.horizontalSeek,
                ),
                holdToBoost = changed(baseVideo.holdToBoost, video.holdToBoost, currentVideo.holdToBoost),
                boostRate = changed(baseVideo.boostRate, video.boostRate, currentVideo.boostRate),
                preferredSpeed = changed(
                    baseVideo.preferredSpeed, video.preferredSpeed, currentVideo.preferredSpeed,
                ),
            ),
        )
    }

    private fun write(
        value: BrowserPreferences,
        confirmed: Boolean,
        preserveDamagedClearScope: Boolean = false,
    ): BrowserPreferences {
        val video = value.video.copy(
            boostRate = value.video.boostRate.takeIf { it in PlaybackSpeed.BOOST_OPTIONS } ?: 2f,
            preferredSpeed = PlaybackSpeed.normalizeSelection(value.video.preferredSpeed) ?: 1f,
        )
        val clearOnExit = if (preserveDamagedClearScope) false else value.clearOnExit && value.clearScope.types.isNotEmpty()
        val values = buildMap<String, Any?> {
            put("doh_enabled", value.secureDns.enabled)
            put("doh_provider", value.secureDns.provider.name)
            put("doh_custom_url", value.secureDns.customUrl)
            put("doh_custom_bootstrap", value.secureDns.customBootstrap)
            put("doh_scope", value.secureDns.scope.name)
            put("doh_domains", value.secureDns.domains)
            put("video_background", video.backgroundPlayback)
            put("bottom_address_bar", value.bottomAddressBar)
            put("fixed_top_bar", value.fixedTopBar)
            put("swipe_tabs", value.swipeTabs)
            put("pull_to_refresh", value.pullToRefresh)
            put("auto_check_updates", value.autoCheckUpdates)
            put("incognito_enabled", value.incognitoEnabled)
            put("bookmark_suggestions_enabled", value.bookmarkSuggestionsEnabled)
            put("history_suggestions_enabled", value.historySuggestionsEnabled)
            put("search_suggestions_enabled", value.searchSuggestionsEnabled)
            put("private_search_suggestions_enabled", value.privateSearchSuggestionsEnabled)
            if (!preserveDamagedClearScope) {
                put("clear_on_exit", clearOnExit)
                put("clear_scope", value.clearScope.toJson().toString())
            }
            put("crash_and_stats_enabled", value.crashAndStatsEnabled)
            put("block_third_party_cookies", value.blockThirdPartyCookies)
            put("browser_fullscreen_enabled", value.browserFullscreenEnabled)
            put("theme", value.theme.name)
            put("video_controls", video.enhancedControls)
            put("video_vertical", video.verticalGestures)
            put("video_seek", video.horizontalSeek)
            put("video_hold", video.holdToBoost)
            put("video_boost", video.boostRate)
            put("video_speed", video.preferredSpeed)
        }
        if (confirmed) commit(values) else synchronized(snapshotLock) { prefs.edit { putValues(values) } }
        return if (preserveDamagedClearScope) {
            value.copy(video = video, clearOnExit = false, clearScope = ClearDataRequest(emptySet()))
        } else {
            value.copy(video = video, clearOnExit = clearOnExit)
        }
    }

    private class PendingCommit(val before: BrowserPreferences) {
        val finished = CompletableDeferred<Unit>()
    }

    private companion object {
        // Writers share the preference-file monitor with commitConfirmed. The snapshot lock
        // protects only in-memory reads and publication, never the disk write or rollback.
        val snapshotLock = Any()
        var pendingCommit: PendingCommit? = null
    }
}
