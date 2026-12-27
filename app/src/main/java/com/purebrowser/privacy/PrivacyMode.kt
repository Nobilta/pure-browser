package com.purebrowser.privacy

import com.purebrowser.data.commitConfirmed
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers

/**
 * Owns whether the browser is currently incognito, and enforces what that means.
 *
 * The mode is process-wide rather than per-tab. Per-tab incognito needs a second WebView
 * profile alive at the same time, and two profiles means two cookie jars that the pool would
 * have to keep straight for every acquire — a real source of "why am I logged out" bugs.
 * A single mode for the whole window is what X Browser and Via do, and it is honest about
 * what the user gets.
 */
class PrivacyMode(private val appContext: android.content.Context) {
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var lastCleanupSucceeded: Boolean by mutableStateOf(true)
        private set
    private val cleanup = PrivacyCleanupBarrier(cleanupScope)
    val cleanupState = cleanup.state
    val isTransitioning: Boolean get() = cleanupState.value != PrivacyCleanupBarrier.State.READY
    suspend fun awaitReady() = cleanup.awaitReady()
    enum class Recovery { SCOPE, SITES }
    var recovery: Recovery? by mutableStateOf(null)
        private set
    /** Changes on every cleanup attempt; the recovery UI resets its sub-dialogs on it. */
    var cleanupAttempt: Long by mutableLongStateOf(0L)
        private set

    fun retryCleanup() = retryCleanupWith {}

    fun repairSites() = retryCleanupWith {
        (appContext.applicationContext as com.purebrowser.App).siteSettings.repair()
    }

    fun replaceCleanupScope(request: ClearDataRequest) = retryCleanupWith {
        require(request.types.isNotEmpty())
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            exitState.commitConfirmed(mapOf("scope" to request.toJson().toString()))
        }
    }

    private fun retryCleanupWith(prepare: suspend () -> Unit) {
        // A retry may fail again before Compose sees RUNNING. Advance the attempt and clear the
        // previous reason first, so the failure surface always describes the latest attempt.
        recovery = null
        cleanupAttempt++
        cleanup.retry(prepare)
    }

    private val exitState = appContext.getSharedPreferences("exit_cleanup", android.content.Context.MODE_PRIVATE)

    /**
     * Records the clear-on-exit marker. The caller waits for this write before it finishes the
     * window, so it must run off the caller's thread and must not die with the caller's scope:
     * a marker that never reaches disk makes the next launch skip the cleanup.
     */
    suspend fun markNormalCleanupOnExit(request: ClearDataRequest) {
        kotlinx.coroutines.withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            exitState.commitConfirmed(mapOf("pending" to true, "scope" to request.toJson().toString(),
                "requested_at" to System.currentTimeMillis()))
        }
    }

    /** Run after the window releases its pages, or before restoring pages following process death. */
    fun resumeNormalCleanup() {
        if (exitState.all["pending"] != true) return
        cleanupAttempt++
        cleanup.enqueue {
            val accepted = exitState.all
            if (accepted["pending"] != true) return@enqueue
            recovery = null
            val scope = ClearDataRequest.stored(accepted["scope"])
            if (scope == null || scope.types.isEmpty()) {
                recovery = Recovery.SCOPE
                error("Unreadable exit cleanup scope")
            }
            val requestedAt = accepted["requested_at"] as? Long
            val app = appContext.applicationContext as com.purebrowser.App
            app.clearNormalBrowsingData(scope, requestedAt) { type, error ->
                if (type == ClearDataType.PERMISSIONS && app.siteSettings.needsRepair.value) recovery = Recovery.SITES
                throw error
            }
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                synchronized(exitState) {
                    if (exitState.all == accepted) {
                        exitState.commitConfirmed(mapOf("pending" to false, "scope" to null, "requested_at" to null))
                    }
                }
            }
        }
    }

    /** True while incognito. Compose reads this to switch the theme accent and badge. */
    var isIncognito: Boolean by mutableStateOf(false)
        private set

    /** Increases on every entered session; late async work compares it to its captured value. */
    @Volatile var sessionEpoch: Int = 0
        private set

    /**
     * Whether the current incognito session has real storage isolation. False means the
     * fallback: data is wiped on exit but shared while open. Meaningless when
     * [isIncognito] is false.
     */
    var hasRealIsolation: Boolean by mutableStateOf(false)
        private set

    /** Guards the one-per-process shared-jar clear in the fallback path. */
    private var sharedJarCleared = false

    /** Credentials always come from the profile that owns the requesting page. */
    fun cookieManagerForCurrentProfile(): CookieManager? =
        if (isIncognito && hasRealIsolation) IncognitoProfile.cookieManager() else CookieManager.getInstance()

    /** A real isolated profile distinguishes an anonymous read from an unavailable private jar. */
    fun cookiesFor(url: String): Result<String?> {
        val isolated = isIncognito && hasRealIsolation
        val result = runCatching {
            val manager = cookieManagerForCurrentProfile()
            if (isolated) checkNotNull(manager) { "Private profile cookies unavailable" }
            manager?.getCookie(url)
        }
        // Normal/shared mode keeps its historical best-effort anonymous fallback.
        return if (isolated) result else Result.success(result.getOrNull())
    }

    /**
     * Configures [view] for the current mode. Call before the WebView loads anything.
     *
     * Returns true if real isolation was obtained. In incognito, this also turns off the
     * per-WebView HTTP cache that could otherwise write to disk regardless of profile.
     * WebView's old form-data switch was removed from Chromium and has been a no-op since
     * API 26, so current Android versions have nothing useful to toggle here.
     */
    fun applyTo(view: WebView): Boolean {
        if (!isIncognito) {
            view.settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            return false
        }

        val isolated = hasRealIsolation
        if (isolated && !IncognitoProfile.attach(view)) throw IncognitoProfile.AttachmentException()
        if (!isolated && !sharedJarCleared) {
            // The fallback shares the normal cookie jar with everything else. Clear it
            // once per process before any page loads: a force-killed private session
            // may have left its cookies behind, and this session must not start on
            // them (nor on the normal session's logins).
            sharedJarCleared = true
            lastCleanupSucceeded = false
            cleanup.enqueue {
                BrowsingDataCleaner(appContext).clearCookies(DataProfile.NORMAL)
                lastCleanupSucceeded = true
            }
        }

        view.settings.apply {
            // Keep this policy until profile cache deletion is verified across provider
            // versions and process restarts. Legacy WebViews still share the default cache.
            cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        }

        // Geolocation grants are stored per-origin on disk and outlive the session. An
        // incognito session that leaks "this user was at these coordinates" defeats the
        // point, so it starts from a clean slate every time.
        // WebsitePermissions always replies with retain=false; entering private mode
        // must not revoke the default profile's remembered location choices.

        return isolated
    }

    /**
     * Enters incognito. The caller must rebuild its WebView afterwards — a profile cannot be
     * attached to an instance that has already loaded a page.
     */
    fun enter() {
        if (isIncognito || isTransitioning) return
        IncognitoProfile.prepare()
        hasRealIsolation = IncognitoProfile.isSupported
        isIncognito = true
        sessionEpoch++
    }

    /**
     * Leaves incognito and destroys the session's data.
     *
     * [wipeSharedStorage] must be true only when there is no real isolation, because the
     * wipe is indiscriminate: it clears normal-mode cookies too. The caller knows which case
     * it is from [hasRealIsolation]; passing that value through is the intended use.
     */
    fun exit(wipeSharedStorage: Boolean) {
        if (!isIncognito) return
        val isolated = hasRealIsolation
        isIncognito = false
        hasRealIsolation = false
        lastCleanupSucceeded = false
        cleanup.enqueue {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                com.purebrowser.core.WebCaptureCache.clearPrivate(appContext)
            }
            val cleaner = BrowsingDataCleaner(appContext)
            when {
                wipeSharedStorage -> {
                    cleaner.clearWebsiteData(DataProfile.NORMAL, sessionProfile = DataProfile.PRIVATE)
                    android.webkit.GeolocationPermissions.getInstance().clearAll()
                }
                isolated && IncognitoProfile.hasProfileForCleanup() -> {
                    cleaner.clearWebsiteData(DataProfile.PRIVATE)
                    if (cleaner.supportsCompleteDeletion) cleaner.clearCookies(DataProfile.PRIVATE)
                }
            }
            val deleted = IncognitoProfile.destroy()
            // Modern deletion erases site data even if an empty loaded profile remains
            // until the next process. Older providers cannot promise this full erasure.
            lastCleanupSucceeded = !isolated || deleted || cleaner.supportsCompleteDeletion
        }
    }

    /**
     * Per-WebView state that only the instance itself can clear. Call before destroying an
     * incognito WebView; profile-level cleanup (`clearWebsiteData` / `clearCookies`) cannot reach any of it.
     */
    fun wipeInstanceState(view: WebView) {
        view.clearHistory()
        view.clearCache(true)
        view.clearSslPreferences()
    }

}
