package com.purebrowser.download

import android.content.ComponentName
import android.content.Intent
import androidx.core.net.toUri
import com.purebrowser.tabs.MediaNavigation
import java.util.Locale

enum class ExternalDownloaderMode { INTERNAL, CHOOSER, SPECIFIC_APP }

/** SEND = ACTION_SEND with text/plain and EXTRA_TEXT. */
enum class ExternalLaunchProtocol { AUTO, VIEW, SEND }

data class ExternalDownloadConfig(
    val mode: ExternalDownloaderMode = ExternalDownloaderMode.INTERNAL,
    val packageName: String = "",
    val activityName: String = "",
    val protocol: ExternalLaunchProtocol = ExternalLaunchProtocol.AUTO,
    val skipConfirmDialog: Boolean = false,
    val passHeaders: Boolean = true,
    val passCookies: Boolean = false,
)

data class ExternalDownloadParams(
    val url: String,
    val filename: String? = null,
    val mimeType: String? = null,
    val referer: String? = null,
    val userAgent: String? = null,
    val cookieHeader: String? = null,
    val isIncognito: Boolean = false,
    val hasInlineResponse: Boolean = false,
    val hasPageFile: Boolean = false,
)

enum class ExternalFallbackReason {
    PAGE_FILE,
    MISSING_TARGET,
    INLINE_RESPONSE,
    UNSAFE_SCHEME,
    INCOGNITO_DIRECT,
}

data class ExternalAppCandidate(
    val packageName: String,
    val activityName: String? = null,
    val label: String,
) {
    val displayLabel: String get() = label.ifBlank { packageName }
}

/**
 * Pure builder and policy for launching third-party downloaders.
 *
 * ACTION_VIEW intents carry only the data URI (never an octet-stream MIME type or
 * CATEGORY_BROWSABLE, which third-party downloaders often do not declare). ADM and 1DM both
 * accept alternating header names and values in a String array. Only a user-selected package
 * can receive cookies, and private handoffs omit both cookies and the source page.
 */
object ExternalDownloaderIntentBuilder {
    /**
     * Best-effort popularity order of known external downloaders (not exhaustive):
     * ADM, ADM Pro, 1DM, 1DM+, NDM, Free Download Manager, Thunder/Xunlei, Aria2App.
     */
    val POPULAR_PACKAGES: List<String> = listOf(
        "com.dv.adm",
        "com.dv.adm.pay",
        "idm.internet.download.manager",
        "idm.internet.download.manager.plus",
        "com.nmdownloadmanager",
        "org.freedownloadmanager.fdm",
        "com.xunlei.downloadprovider",
        "com.gianlu.aria2app",
        "com.aria2.app",
    )

    fun popularRank(packageName: String): Int {
        val index = POPULAR_PACKAGES.indexOf(packageName)
        return if (index >= 0) index else Int.MAX_VALUE
    }

    /** Deduplicates package+activity and orders popular packages by rank, others by label. */
    fun sortCandidates(candidates: List<ExternalAppCandidate>): List<ExternalAppCandidate> {
        return candidates
            .distinctBy { it.packageName to it.activityName }
            .sortedWith(
                compareBy<ExternalAppCandidate> { popularRank(it.packageName) }
                    .thenBy { it.displayLabel.lowercase(Locale.ROOT) }
                    .thenBy { it.displayLabel }
                    .thenBy { it.packageName }
                    .thenBy { it.activityName.orEmpty() },
            )
    }

    fun isSafeExternalScheme(url: String): Boolean {
        return DownloadValidation.validDownloadUrl(url) == url && DownloadValidation.redactCredentials(url) == url
    }

    /** Reason automatic external dispatch must fall back, or null when external is allowed. */
    fun automaticFallbackReason(
        params: ExternalDownloadParams,
        config: ExternalDownloadConfig,
    ): ExternalFallbackReason? {
        if (params.hasPageFile) return ExternalFallbackReason.PAGE_FILE
        if (!isSafeExternalScheme(params.url)) return ExternalFallbackReason.UNSAFE_SCHEME
        if (config.mode == ExternalDownloaderMode.SPECIFIC_APP && config.packageName.isBlank()) return ExternalFallbackReason.MISSING_TARGET
        if (params.hasInlineResponse) return ExternalFallbackReason.INLINE_RESPONSE
        if (params.isIncognito && config.skipConfirmDialog) return ExternalFallbackReason.INCOGNITO_DIRECT
        return null
    }

    fun shouldAutoFallback(
        config: ExternalDownloadConfig,
        params: ExternalDownloadParams,
    ): Boolean = automaticFallbackReason(params, config) != null

    /**
     * Fallback reason when the user explicitly picks an external downloader in the confirmation
     * dialog. Page files stay internal and unsafe schemes are never exported. Inline responses are
     * allowed; the pending confirmation owns the response until a successful handoff.
     */
    fun explicitFallbackReason(params: ExternalDownloadParams): ExternalFallbackReason? {
        if (params.hasPageFile) return ExternalFallbackReason.PAGE_FILE
        if (!isSafeExternalScheme(params.url)) return ExternalFallbackReason.UNSAFE_SCHEME
        return null
    }

    fun isAllowedForExplicitUserExternal(
        params: ExternalDownloadParams,
        config: ExternalDownloadConfig = ExternalDownloadConfig(),
    ): Boolean {
        // Explicit choice happens inside the confirmation dialog, so skipConfirmDialog is irrelevant.
        return explicitFallbackReason(params) == null
    }

    fun buildViewIntent(params: ExternalDownloadParams, config: ExternalDownloadConfig): Intent {
        return applyTargetAndExtras(Intent(Intent.ACTION_VIEW, params.url.toUri()), params, config)
    }

    fun buildSendIntent(params: ExternalDownloadParams, config: ExternalDownloadConfig): Intent {
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, params.url)
        return applyTargetAndExtras(intent, params, config)
    }

    /**
     * Ordered intents for the caller to try (catching ActivityNotFoundException between entries).
     * CHOOSER mode offers both protocols in one chooser, preferring VIEW for shared targets.
     */
    fun buildLaunchIntents(
        params: ExternalDownloadParams,
        config: ExternalDownloadConfig,
        chooserTitle: String,
        excludeComponents: Array<ComponentName> = emptyArray(),
    ): List<Intent> {
        val targets = when (config.protocol) {
            ExternalLaunchProtocol.VIEW -> listOf(buildViewIntent(params, config))
            ExternalLaunchProtocol.SEND -> listOf(buildSendIntent(params, config))
            ExternalLaunchProtocol.AUTO -> listOf(
                buildViewIntent(params, config),
                buildSendIntent(params, config),
            )
        }
        if (config.mode == ExternalDownloaderMode.CHOOSER) {
            val chooser = Intent.createChooser(targets.first(), chooserTitle)
            if (targets.size > 1) {
                chooser.putExtra(Intent.EXTRA_ALTERNATE_INTENTS, targets.drop(1).toTypedArray())
            }
            if (excludeComponents.isNotEmpty()) {
                chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, excludeComponents)
            }
            return listOf(chooser)
        }
        return targets
    }

    private fun applyTargetAndExtras(
        intent: Intent,
        params: ExternalDownloadParams,
        config: ExternalDownloadConfig,
    ): Intent {
        if (config.mode == ExternalDownloaderMode.SPECIFIC_APP && config.packageName.isNotBlank()) {
            intent.setPackage(config.packageName)
            if (config.activityName.isNotBlank()) {
                intent.component = ComponentName.createRelative(config.packageName, config.activityName)
            }
        }

        val safeFilename = params.filename?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }?.let(FilenameParser::sanitize)
        if (safeFilename != null) {
            intent.putExtra("com.android.extra.filename", safeFilename)
            intent.putExtra("extra_filename", safeFilename)
            intent.putExtra(Intent.EXTRA_TITLE, safeFilename)
            if (intent.action == Intent.ACTION_SEND) {
                intent.putExtra(Intent.EXTRA_SUBJECT, safeFilename)
            }
        }

        if (config.passHeaders && DownloadValidation.validHttpUrl(params.url) != null) {
            val referer = if (params.isIncognito) null else
                MediaNavigation.create(params.url, params.referer)?.referer?.takeIf { it.isNotEmpty() }
            val userAgent = DownloadValidation.sanitizeHeader(params.userAgent, DownloadValidation.MAX_USER_AGENT_LENGTH)
            val cookie = if (config.passCookies && !params.isIncognito &&
                config.mode == ExternalDownloaderMode.SPECIFIC_APP && config.packageName.isNotBlank()) {
                DownloadValidation.sanitizeHeader(params.cookieHeader, DownloadValidation.MAX_COOKIE_LENGTH)
            } else {
                null
            }

            if (referer != null) intent.putExtra("extra_referer", referer)
            if (userAgent != null) intent.putExtra("extra_useragent", userAgent)
            if (cookie != null) intent.putExtra("extra_cookies", cookie)

            val headers = buildList {
                if (referer != null) { add("Referer"); add(referer) }
                if (userAgent != null) { add("User-Agent"); add(userAgent) }
                if (cookie != null) { add("Cookie"); add(cookie) }
            }
            if (headers.isNotEmpty()) intent.putExtra("headers", headers.toTypedArray())
        }
        return intent
    }

}
