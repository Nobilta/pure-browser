package com.purebrowser.privacy

import android.annotation.SuppressLint
import android.content.Context
import com.purebrowser.App
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

enum class DataProfile { NORMAL, PRIVATE }
enum class ClearDataType { WEBSITE_DATA, COOKIES, HISTORY, PERMISSIONS }
enum class HistoryPeriod(val durationMs: Long?) { HOUR(3_600_000), DAY(86_400_000), ALL(null) }
/** The global clear action always targets normal browsing; private data is cleared on exit. */
data class ClearDataRequest(
    val types: Set<ClearDataType> = setOf(ClearDataType.WEBSITE_DATA, ClearDataType.HISTORY),
    val historyPeriod: HistoryPeriod = HistoryPeriod.ALL,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("types", JSONArray(types.map { it.name }))
        .put("historyPeriod", historyPeriod.name)

    companion object {
        internal fun stored(value: Any?): ClearDataRequest? {
            if (value == null) return ClearDataRequest() // Legacy marker without a scope.
            if (value !is String) return null
            return try {
                fromJson(JSONObject(value))
            } catch (_: org.json.JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        fun fromJson(json: JSONObject): ClearDataRequest {
            val values = json.getJSONArray("types")
            val types = (0 until values.length()).map { ClearDataType.valueOf(values.getString(it)) }.toSet()
            require(ClearDataType.WEBSITE_DATA !in types || ClearDataType.COOKIES !in types)
            return ClearDataRequest(types, HistoryPeriod.valueOf(json.getString("historyPeriod")))
        }
    }
}

/** Manual cleanup reports individual failures. Exit cleanup retains the request for retry on failure. */
internal suspend fun App.clearNormalBrowsingData(
    request: ClearDataRequest,
    requestedAt: Long? = null,
    onFailure: (ClearDataType, Exception) -> Unit = { _, error -> throw error },
) {
    val cleaner = BrowsingDataCleaner(this)
    val referenceTime = requestedAt ?: System.currentTimeMillis()
    for (type in request.types) {
        try {
            when (type) {
                ClearDataType.WEBSITE_DATA -> cleaner.clearWebsiteData(DataProfile.NORMAL)
                ClearDataType.COOKIES -> cleaner.clearCookies(DataProfile.NORMAL)
                ClearDataType.PERMISSIONS -> siteSettings.clearPermissions()
                ClearDataType.HISTORY -> withContext(Dispatchers.IO) {
                    val since = request.historyPeriod.durationMs?.let { referenceTime - it } ?: 0L
                    history.clearSince(since, requestedAt ?: Long.MAX_VALUE)
                }
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            onFailure(type, error)
        }
    }
}

/** Select the owning store explicitly. An absent private profile is an error, never a default-store fallback. */
@SuppressLint("RequiresFeature")
class BrowsingDataCleaner(private val context: Context) {
    val supportsCompleteDeletion: Boolean get() = WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)

    private fun storage(profile: DataProfile): WebStorage = when (profile) {
        DataProfile.NORMAL -> WebStorage.getInstance()
        DataProfile.PRIVATE -> checkNotNull(IncognitoProfile.profileOrNull()) { "Private profile unavailable" }.webStorage
    }
    private fun cookies(profile: DataProfile): CookieManager = when (profile) {
        DataProfile.NORMAL -> CookieManager.getInstance()
        DataProfile.PRIVATE -> checkNotNull(IncognitoProfile.cookieManager()) { "Private profile unavailable" }
    }

    suspend fun clearCookies(profile: DataProfile) = withTimeout(15_000) {
        val manager = cookies(profile)
        suspendCancellableCoroutine { continuation ->
            manager.removeAllCookies {
                // false means no cookies existed, not that deletion failed.
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
        manager.flush()
    }

    suspend fun clearWebsiteData(profile: DataProfile, sessionProfile: DataProfile = profile) {
        val store = storage(profile)
        if (supportsCompleteDeletion) {
            withTimeout(15_000) { suspendCancellableCoroutine { continuation ->
                WebStorageCompat.deleteBrowsingData(store) { if (continuation.isActive) continuation.resume(Unit) }
            } }
        } else {
            // Legacy APIs cannot promise complete IndexedDB/service-worker erasure. UI states the limitation.
            store.deleteAllData()
            clearCookies(profile)
            val instance = WebView(context)
            try {
                if (profile == DataProfile.PRIVATE) check(IncognitoProfile.attach(instance)) { "Private profile unavailable" }
                instance.clearCache(true)
            } finally { instance.destroy() }
        }
        clearCertificateDecisions(profile, sessionProfile = sessionProfile)
        if (profile == DataProfile.NORMAL) WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword()
    }

    /** Modern API clears the registrable site including subdomains, not just one origin.
     * Legacy private browsing shares WebView storage, but still owns its app-side decisions. */
    suspend fun clearSite(profile: DataProfile, origin: String, sessionProfile: DataProfile = profile) {
        val store = storage(profile)
        val privateOwner = (context.applicationContext as? App)?.privacyMode
            ?.takeIf { sessionProfile == DataProfile.PRIVATE && it.isIncognito }
        val epoch = privateOwner?.sessionEpoch
        if (supportsCompleteDeletion) {
            withTimeout(15_000) { suspendCancellableCoroutine { continuation ->
                WebStorageCompat.deleteBrowsingDataForSite(store, origin) { if (continuation.isActive) continuation.resume(Unit) }
            } }
        } else store.deleteOrigin(origin)
        // Exit already revokes the entire private session. Never apply a late completion
        // to the new session's decisions or attach the SSL reset to its new profile.
        if (privateOwner != null && (!privateOwner.isIncognito || privateOwner.sessionEpoch != epoch)) return
        clearCertificateDecisions(profile, origin, sessionProfile)
    }

    /** WebView exposes only a table-wide SSL reset. Reapply retained explicit certificates on
     * subsequent challenges, so clearing a site does not revoke unrelated decisions. */
    private fun clearCertificateDecisions(profile: DataProfile, origin: String? = null, sessionProfile: DataProfile = profile) {
        val app = context.applicationContext as? com.purebrowser.App ?: return
        val warnings = if (sessionProfile == DataProfile.PRIVATE) app.privateCertificateWarnings else app.normalCertificateWarnings
        val access = if (sessionProfile == DataProfile.PRIVATE) app.privateMediaAccessSession else app.normalMediaAccessSession
        if (origin == null) { warnings.clear(); access.clear() }
        else { warnings.clearSite(origin, supportsCompleteDeletion); access.clearSite(origin, supportsCompleteDeletion) }
        val instance = WebView(context)
        try {
            if (profile == DataProfile.PRIVATE) check(IncognitoProfile.attach(instance)) { "Private profile unavailable" }
            instance.clearSslPreferences()
        } finally { instance.destroy() }
    }
}
