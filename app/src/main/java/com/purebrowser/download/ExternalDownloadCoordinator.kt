package com.purebrowser.download

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.TransactionTooLargeException
import androidx.core.net.toUri
import com.purebrowser.MainActivity
import com.purebrowser.R

internal fun downloaderHandlers(context: Context, pkg: String? = null): List<android.content.pm.ResolveInfo> {
    val pm = context.packageManager
    val view = Intent(Intent.ACTION_VIEW, "https://example.com/download".toUri()).setPackage(pkg)
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(pkg)
    return (pm.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY) +
        pm.queryIntentActivities(send, PackageManager.MATCH_DEFAULT_ONLY)).filter { it.activityInfo?.exported == true }
}

/**
 * Queries installed external downloaders and dispatches ACTION_VIEW / ACTION_SEND intents.
 *
 * The target app never receives non-network schemes, blob:/data: page files, or (in incognito)
 * cookies. A failed launch is returned to the caller so an existing confirmation can stay open.
 */
internal class ExternalDownloadCoordinator(
    private val appContext: Context,
    private val startActivity: (Intent) -> Unit,
    private val message: (String) -> Unit,
) {
    constructor(context: Context, message: (String) -> Unit) : this(
        context.applicationContext,
        message = message,
        startActivity = { intent -> context.startActivity(intent) },
    )

    /** Lists packages able to handle http(s) VIEW (plus SEND text/plain), popular downloaders first. */
    fun loadCandidates(): List<ExternalAppCandidate> {
        val pm = appContext.packageManager
        val resolved = downloaderHandlers(appContext)
        return ExternalDownloaderIntentBuilder.sortCandidates(
            resolved.asSequence()
                .filter { it.activityInfo.packageName != appContext.packageName }
                .map { info ->
                    val pkg = info.activityInfo.packageName
                    ExternalAppCandidate(
                        packageName = pkg,
                        activityName = null,
                        label = runCatching { info.activityInfo.applicationInfo.loadLabel(pm)?.toString() }.getOrNull().orEmpty(),
                    )
                }.toList(),
        )
    }

    private fun selfComponents(): Array<ComponentName> {
        val pkg = appContext.packageName
        val components = downloaderHandlers(appContext, pkg).mapTo(linkedSetOf()) {
            ComponentName(pkg, it.activityInfo.name)
        }
        components.add(ComponentName(appContext, MainActivity::class.java))
        return components.toTypedArray()
    }

    /** Returns true when an external app accepted the launch; false on ActivityNotFoundException. */
    fun tryLaunch(
        params: ExternalDownloadParams, config: ExternalDownloadConfig, dispatch: (Intent) -> Unit = startActivity,
    ): Boolean {
        if (config.mode == ExternalDownloaderMode.INTERNAL ||
            !ExternalDownloaderIntentBuilder.isSafeExternalScheme(params.url)) return false
        if (config.mode == ExternalDownloaderMode.SPECIFIC_APP &&
            (config.packageName.isBlank() || config.packageName == appContext.packageName)) return false
        val chooserTitle = appContext.getString(R.string.external_downloader_chooser_title)
        val exclude = if (config.mode == ExternalDownloaderMode.CHOOSER) selfComponents() else emptyArray()
        val intents = ExternalDownloaderIntentBuilder.buildLaunchIntents(params, config, chooserTitle, exclude)
        for (intent in intents) {
            try {
                val component = intent.component
                if (component != null && appContext.packageManager.queryIntentActivities(
                        Intent(intent).setComponent(null), PackageManager.MATCH_DEFAULT_ONLY,
                    ).none { it.activityInfo?.exported == true && it.activityInfo.name == component.className }
                ) continue
                dispatch(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // AUTO protocol tries ACTION_SEND next; otherwise fall through to fallback.
            } catch (_: SecurityException) {
                // The package can require different permissions for VIEW and SEND.
            } catch (_: IllegalStateException) {
                return false
            } catch (_: TransactionTooLargeException) {
                return false
            } catch (error: RuntimeException) {
                if (error.cause !is TransactionTooLargeException) throw error
                return false
            }
        }
        return false
    }

    fun paramsOf(
        request: DownloadRequestCoordinator.Request,
        filenameOverride: String? = null,
    ): ExternalDownloadParams = ExternalDownloadParams(
        url = request.url,
        filename = (filenameOverride ?: request.filename).takeIf { it.isNotBlank() },
        mimeType = request.mimeType,
        referer = request.referer.takeUnless { request.isPrivate },
        userAgent = request.userAgent,
        cookieHeader = request.cookieHeader.takeUnless { request.isPrivate },
        isIncognito = request.isPrivate,
        hasInlineResponse = request.response != null,
        hasPageFile = request.pageFile != null || request.pageFileSource != null,
    )

    /**
     * Handles an explicit user click on "download with external app" from the confirmation dialog.
     * The confirmation retains its directory selection across a failed attempt.
     */
    fun launchExplicitFromPending(
        requestCoordinator: DownloadRequestCoordinator,
        request: DownloadRequestCoordinator.Request,
        filename: String,
        useSystemChooser: Boolean,
        settings: DownloadSettings,
    ): Boolean {
        val params = paramsOf(request, filenameOverride = filename)
        val explicitBlock = ExternalDownloaderIntentBuilder.explicitFallbackReason(params)
        if (explicitBlock != null) {
            message(
                when (explicitBlock) {
                    ExternalFallbackReason.PAGE_FILE -> appContext.getString(R.string.external_fallback_page_file)
                    else -> appContext.getString(R.string.external_fallback_unsupported_url)
                },
            )
            return false
        }
        val config = settings.externalConfig().let { base ->
            if (useSystemChooser || base.mode != ExternalDownloaderMode.SPECIFIC_APP || base.packageName.isBlank()) {
                base.copy(mode = ExternalDownloaderMode.CHOOSER, passCookies = false)
            } else base
        }
        return requestCoordinator.launchPendingExternally(request, filename) {
            tryLaunch(params, config).also { launched ->
                if (!launched) message(appContext.getString(R.string.external_downloader_unavailable_fallback))
            }
        }
    }
}
