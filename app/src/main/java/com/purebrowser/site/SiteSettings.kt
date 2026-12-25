package com.purebrowser.site

import com.purebrowser.data.commitConfirmed
import android.content.Context
import androidx.core.net.toUri
import com.purebrowser.core.UrlUtils
import com.purebrowser.core.VideoFit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.IDN
import java.util.Locale

/** Permissions use the full origin. A grant never silently spreads to a subdomain or port. */
object SiteOrigin {
    fun of(url: String): String? = runCatching {
        if (!UrlUtils.isHttpUrl(url) || url.length > 8192) return null
        val uri = url.toUri()
        val scheme = uri.scheme!!.lowercase(Locale.ROOT)
        val rawHost = uri.host ?: return null
        val host = if (rawHost.contains(':')) "[${rawHost.removeSurrounding("[", "]").lowercase(Locale.ROOT)}]"
            else IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        val port = uri.port.takeUnless { it == -1 || (scheme == "https" && it == 443) || (scheme == "http" && it == 80) }
        "$scheme://$host${port?.let { ":$it" }.orEmpty()}"
    }.getOrNull()

    fun canRequestPermission(origin: String): Boolean = origin.startsWith("https://") ||
        origin.toUri().host?.removeSurrounding("[", "]") in setOf("localhost", "127.0.0.1", "::1")
}

enum class SitePermission { ASK, ALLOW, BLOCK }
enum class SiteCapability { CAMERA, MICROPHONE, LOCATION, PROTECTED_MEDIA }

/** Downloads are asked about or blocked; a page never earns an automatic download. */
enum class DownloadPermission { ASK, BLOCK }

data class SiteSettings(
    val filtering: Boolean = true,
    val javaScript: Boolean = true,
    val images: Boolean = true,
    val thirdPartyCookies: Boolean = true,
    val desktop: Boolean = false,
    val textZoom: Int = 100,
    val camera: SitePermission = SitePermission.ASK,
    val microphone: SitePermission = SitePermission.ASK,
    val location: SitePermission = SitePermission.ASK,
    val protectedMedia: SitePermission = SitePermission.ASK,
    val externalApps: SitePermission = SitePermission.ASK,
    val downloads: DownloadPermission = DownloadPermission.ASK,
    val webDarkening: Boolean = true,
    val desktopWidth: Int = 1024,
    /** Per-site UA override; null keeps the browser's own mobile/desktop choice. */
    val userAgent: String? = null,
    // Null inherits the browser default; an explicit choice belongs to this origin only.
    val enhancedPlayback: Boolean? = null,
    // The enhanced player's picture shape for this origin. Null is the source's own ratio and an
    // unmirrored picture, which is why an unset choice is pruned like any other default.
    val videoMirror: Boolean? = null,
    val videoFit: VideoFit? = null,
) {
    fun useEnhancedPlayback(default: Boolean): Boolean = enhancedPlayback ?: default

    fun useVideoMirror(): Boolean = videoMirror ?: false

    fun useVideoFit(): VideoFit = videoFit ?: VideoFit.NATURAL

    fun permission(capability: SiteCapability) = when (capability) {
        SiteCapability.CAMERA -> camera
        SiteCapability.MICROPHONE -> microphone
        SiteCapability.LOCATION -> location
        SiteCapability.PROTECTED_MEDIA -> protectedMedia
    }

    fun withPermission(capability: SiteCapability, permission: SitePermission) = when (capability) {
        SiteCapability.CAMERA -> copy(camera = permission)
        SiteCapability.MICROPHONE -> copy(microphone = permission)
        SiteCapability.LOCATION -> copy(location = permission)
        SiteCapability.PROTECTED_MEDIA -> copy(protectedMedia = permission)
    }

    fun withPermissionsFrom(source: SiteSettings): SiteSettings = copy(
        camera = source.camera, microphone = source.microphone, location = source.location,
        protectedMedia = source.protectedMedia, externalApps = source.externalApps,
        downloads = source.downloads,
    )

    fun forPrivateSession(): SiteSettings = SiteCapability.entries.fold(copy(
        externalApps = if (externalApps == SitePermission.BLOCK) externalApps else SitePermission.ASK,
        downloads = if (downloads == DownloadPermission.BLOCK) downloads else DownloadPermission.ASK,
    )) { settings, capability ->
        settings.withPermission(capability, if (permission(capability) == SitePermission.BLOCK)
            SitePermission.BLOCK else SitePermission.ASK)
    }
}

/** Immutable snapshots are safe to read in WebView callbacks; disk writes are serialized. */
class SiteSettingsRepository private constructor(
    private val prefs: android.content.SharedPreferences?,
    initial: Map<String, SiteSettings>,
    private val sharedPreferences: SiteSettingsRepository? = null,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("site_settings", Context.MODE_PRIVATE), emptyMap(),
    )

    private val mutex: Mutex = sharedPreferences?.mutex ?: Mutex()
    private val stored = if (prefs == null) initial else decode(prefs.getString("sites", null))
    private val repairState = MutableStateFlow(prefs != null && stored == null)
    val needsRepair: StateFlow<Boolean> = sharedPreferences?.needsRepair ?: repairState.asStateFlow()
    private val mutable = MutableStateFlow(Snapshot(stored ?: emptyMap()))
    val entries: StateFlow<Map<String, SiteSettings>> = mutable.asStateFlow()

    fun get(url: String): SiteSettings {
        val local = settingsFor(mutable.value, url)
        return sharedPreferences?.get(url)?.withPermissionsFrom(local) ?: local
    }

    /** Only shared presentation choices can add a normal-mode origin to the private list. */
    internal fun managedSites(): Map<String, SiteSettings> {
        val local = mutable.value
        val shared = sharedPreferences?.entries?.value ?: return local.keys.associateWith(::get)
        val defaults = SiteSettings()
        val preferences = shared.filterValues { it.withPermissionsFrom(defaults) != defaults }
        return (local.keys + preferences.keys).associateWith(::get)
    }

    suspend fun update(url: String, transform: (SiteSettings) -> SiteSettings): Unit = withContext(Dispatchers.IO) {
        val origin = requireNotNull(SiteOrigin.of(url))
        mutex.withLock { updateLocked(origin, transform) }
    }

    // Public preferences and private permission overlays share one write lock, including imports.
    private fun updateLocked(origin: String, transform: (SiteSettings) -> SiteSettings) {
        val next = mutable.value.toMutableMap()
        val desktopSite = requireNotNull(DesktopSite.of(origin))
        val previous = get(origin)
        val settings = transform(previous).let {
            it.copy(
                textZoom = it.textZoom.coerceIn(50, 200),
                desktopWidth = it.desktopWidth.takeIf { width -> width in DESKTOP_WIDTHS } ?: 1024,
                userAgent = normalizeUserAgent(it.userAgent),
            )
        }
        next[origin] = if (sharedPreferences == null) settings else SiteSettings().withPermissionsFrom(settings)
        // One display choice across existing aliases, committed atomically. Do
        // not create extra origins or copy any permission to another host.
        if (sharedPreferences == null) next.replaceAll { site, value ->
            if (DesktopSite.of(site) == desktopSite) value.copy(desktop = settings.desktop, desktopWidth = settings.desktopWidth) else value
        }
        next.entries.removeAll { it.value == SiteSettings() }
        require(next.size <= MAX_SITES) { "Site settings limit reached" }
        if (settings.withPermissionsFrom(previous) != previous) {
            // Explicit page preferences are public saved choices. Private permission
            // grants stay in this session and never replace the public permissions.
            sharedPreferences?.updateLocked(origin) { settings.withPermissionsFrom(it) }
        }
        save(next)
    }

    /**
     * Replaces the migratable subset of every origin's settings from a settings import.
     * Permission decisions are never taken from the file: origins it lists keep their
     * current permissions (new origins start at ASK), and origins it does not list keep
     * their permissions while their migratable fields return to defaults. Fails without
     * touching the store when the store is unreadable — imports must not bypass the
     * same corruption protection as every other write.
     */
    suspend fun applyImported(migratable: Map<String, (SiteSettings) -> SiteSettings>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val next = mutable.value.mapValues { (origin, current) ->
                val transform = migratable[origin]
                if (transform != null) transform(current) else current.copy(
                    filtering = true, javaScript = true, images = true, thirdPartyCookies = true,
                    desktop = false, textZoom = 100, webDarkening = true, desktopWidth = 1024,
                    enhancedPlayback = null, videoMirror = null, videoFit = null,
                    userAgent = null,
                )
            }.toMutableMap()
            migratable.forEach { (origin, transform) ->
                if (origin !in next) next[origin] = transform(SiteSettings())
            }
            next.entries.removeAll { it.value == SiteSettings() }
            require(next.size <= MAX_SITES) { "Site settings limit reached" }
            save(next)
        }
    }

    suspend fun clearPermissions() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val next = mutable.value.mapValues { (_, value) ->
                SiteCapability.entries.fold(value.copy(
                    externalApps = SitePermission.ASK, downloads = DownloadPermission.ASK,
                )) { settings, capability -> settings.withPermission(capability, SitePermission.ASK) }
            }.filterValues { it != SiteSettings() }
            // A corrupted store must stay untouched here; only the confirmed repair() may
            // replace unreadable bytes. clearPermissions() fails loudly on such a store.
            save(next)
        }
    }

    fun privateSession() = SiteSettingsRepository(null,
        mutable.value.mapValues { SiteSettings().withPermissionsFrom(it.value.forPrivateSession()) }
            .filterValues { it != SiteSettings() }, sharedPreferences = this)

    /** Discard an unreadable store only after the user confirms resetting settings. */
    suspend fun repair() {
        if (sharedPreferences != null) {
            sharedPreferences.repair()
        } else withContext(Dispatchers.IO) {
            mutex.withLock { if (repairState.value) save(emptyMap(), force = true) }
        }
    }

    @android.annotation.SuppressLint("UseKtx") // KTX edit discards the commit result; publishing requires a confirmed write.
    private fun save(next: Map<String, SiteSettings>, force: Boolean = false) {
        check(!repairState.value || force) { "Stored site settings are unreadable; reset them before saving" }
        val snapshot = Snapshot(next.toMap())
        if (prefs == null) {
            mutable.value = snapshot
            return
        }
        val json = JSONObject()
        next.forEach { (origin, settings) ->
            val entry = JSONObject().put("filtering", settings.filtering).put("javascript", settings.javaScript)
                .put("images", settings.images).put("thirdPartyCookies", settings.thirdPartyCookies)
                .put("desktop", settings.desktop).put("textZoom", settings.textZoom)
                .put("externalApps", settings.externalApps.name)
                .put("downloads", settings.downloads.name)
                .put("webDarkening", settings.webDarkening).put("desktopWidth", settings.desktopWidth)
                .put("userAgent", settings.userAgent)
                .put("enhancedPlayback", settings.enhancedPlayback)
                .put("videoMirror", settings.videoMirror)
                .put("videoFit", settings.videoFit?.name)
            SiteCapability.entries.forEach { entry.put(it.name, settings.permission(it).name) }
            json.put(origin, entry)
        }
        val text = json.toString()
        require(text.length <= 512 * 1024) { "Site settings storage limit reached" }
        prefs.commitConfirmed(mapOf("sites" to text))
        mutable.value = snapshot
        repairState.value = false
    }

    /** Compute desktop aliases once per write, keeping origin permissions and the index together. */
    private class Snapshot(settings: Map<String, SiteSettings>) : Map<String, SiteSettings> by settings {
        val desktop = buildMap<String, SiteSettings> {
            settings.forEach { (origin, value) ->
                if (value.desktop) DesktopSite.of(origin)?.let { key -> if (key !in this) put(key, value) }
            }
        }

        override fun equals(other: Any?) = other is Map<*, *> && entries == other.entries
        override fun hashCode() = entries.hashCode()
    }

    companion object {
        val DESKTOP_WIDTHS = listOf(0, 980, 1024, 1280, 1440)
        const val MAX_SITES = 256

        /** Long enough for a real UA, short enough that a stored value cannot bloat the file. */
        const val MAX_USER_AGENT = 512

        /** The one place that decides what counts as a stored user agent. */
        fun normalizeUserAgent(raw: String?): String? = raw?.trim()?.takeIf { ua ->
            ua.isNotEmpty() && ua.length <= MAX_USER_AGENT && ua.none(Char::isISOControl)
        }
        private val defaults = SiteSettings()

        private fun settingsFor(sites: Snapshot, url: String): SiteSettings {
            if (sites.isEmpty()) return defaults
            val origin = SiteOrigin.of(url) ?: return defaults
            val exact = sites[origin] ?: defaults
            // Only enabled desktop aliases need a public-suffix lookup. Other settings
            // and any inactive desktop width belong to the exact origin.
            val presentation = if (sites.desktop.isEmpty()) null else DesktopSite.of(url)?.let(sites.desktop::get)
            val desktop = presentation != null
            val width = presentation?.desktopWidth ?: exact.desktopWidth
            if (exact.desktop == desktop && exact.desktopWidth == width) return exact
            return exact.copy(desktop = desktop, desktopWidth = width)
        }

        private fun decode(raw: String?): Map<String, SiteSettings>? = runCatching {
            if (raw == null) return emptyMap()
            if (raw.length > 512 * 1024) return null
            val json = JSONObject(raw)
            buildMap {
                json.keys().asSequence().take(MAX_SITES).forEach { key ->
                    val origin = SiteOrigin.of(key)?.takeIf { it == key } ?: return@forEach
                    val entry = json.optJSONObject(key) ?: return@forEach
                    var value = SiteSettings(filtering = entry.optBoolean("filtering", true),
                        javaScript = entry.optBoolean("javascript", true), images = entry.optBoolean("images", true),
                        thirdPartyCookies = entry.optBoolean("thirdPartyCookies", true), desktop = entry.optBoolean("desktop", false),
                        textZoom = entry.optInt("textZoom", 100).coerceIn(50, 200),
                        externalApps = runCatching { SitePermission.valueOf(entry.optString("externalApps")) }.getOrDefault(SitePermission.ASK),
                        downloads = if (entry.optString("downloads") == DownloadPermission.BLOCK.name)
                            DownloadPermission.BLOCK else DownloadPermission.ASK,
                        webDarkening = entry.optBoolean("webDarkening", true),
                        desktopWidth = entry.optInt("desktopWidth", 1024).takeIf { it in DESKTOP_WIDTHS } ?: 1024,
                        userAgent = normalizeUserAgent(entry.opt("userAgent") as? String),
                        enhancedPlayback = entry.opt("enhancedPlayback") as? Boolean,
                        // A stored value the app cannot read is a value it must not act on; the
                        // page is better served by the source's own ratio than by a wrong crop.
                        videoMirror = entry.opt("videoMirror") as? Boolean,
                        videoFit = entry.optString("videoFit").takeIf { name ->
                            VideoFit.entries.any { it.name == name }
                        }?.let(VideoFit::valueOf))
                    SiteCapability.entries.forEach { capability ->
                        val permission = runCatching { SitePermission.valueOf(entry.optString(capability.name)) }.getOrDefault(SitePermission.ASK)
                        value = value.withPermission(capability, permission)
                    }
                    put(origin, value)
                }
            }
        }.getOrNull()
    }
}
