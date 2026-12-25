package com.purebrowser.core

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.net.toUri
import java.net.URISyntaxException

/**
 * Handing non-web URLs to other apps.
 *
 * This is the single most security-sensitive function in a WebView browser, and the
 * naive implementation is a component-hijacking hole. `Intent.parseUri` with
 * [Intent.URI_INTENT_SCHEME] honours an explicit `component=` in the URL, so
 *
 *     intent://x#Intent;component=com.victim/.SomeExportedActivity;...;end
 *
 * would let any page start any exported component of any installed app with attacker-
 * controlled extras. The mitigations below mirror what Chrome does: strip the explicit
 * component and selector, force the BROWSABLE category, drop URI-permission grant flags,
 * and refuse to target ourselves. Which schemes may be handed off is decided by
 * [UrlUtils.isExternalHandoff]; a browser cannot enumerate every installed app's scheme,
 * so consent per site plus this sanitising is what makes an unrecognised one safe.
 */
object ExternalIntentHandler {

    private const val TAG = "ExternalIntent"

    /** Chrome's documented escape hatch: a web URL to use when the app is absent. */
    private const val EXTRA_FALLBACK_URL = "browser_fallback_url"

    sealed interface Result {
        /** Launched an external app. */
        data object Launched : Result

        /** Nothing could handle it; load this URL in the WebView instead. */
        data class Fallback(val url: String) : Result

        /** Refused, and there is no fallback. Caller should stay put. */
        data object Rejected : Result
    }

    /** A URL after sanitising: either the intent a launch would use, or a refusal. */
    internal sealed interface Prepared {
        data class Ready(val intent: Intent, val fallbackUrl: String?) : Prepared

        /** The unwrapped target must stay in the browser; only a web fallback remains. */
        data class Refused(val fallbackUrl: String?) : Prepared
    }

    /**
     * Builds the sanitized intent a launch would use, without launching it.
     *
     * The confirmation prompt resolves the target app from exactly this intent, so the name
     * it shows and the app that opens cannot drift apart. Returns null when the URL is not a
     * hand-off at all; a refused inner scheme is [Prepared.Refused] so its web fallback still
     * works.
     */
    internal fun prepare(url: String): Prepared? {
        if (!UrlUtils.isExternalHandoff(url)) {
            Log.i(TAG, "scheme must stay in the browser: ${UrlUtils.schemeOf(url)}")
            return null
        }

        val intent = parse(url) ?: return null
        // Intent fallbacks are page-controlled data. Only ordinary web URLs may be
        // loaded here; accepting javascript:, data:, or content: would turn an absent
        // external app into a script/opaque-URL execution primitive.
        val fallback = intent.getStringExtra(EXTRA_FALLBACK_URL)
            ?.takeIf { UrlUtils.isHttpUrl(it) }

        sanitize(intent)

        // An `intent://...#Intent;scheme=foo;end` URI rewrites `intent.data` to `foo://...`.
        // Re-check the unwrapped scheme so `intent:` cannot smuggle a blocked scheme
        // (file:, content:, javascript:, …) past the outer gate.
        val targetScheme = intent.data?.scheme?.takeIf { it.isNotBlank() }
            ?: return Prepared.Refused(fallback)
        if (targetScheme.lowercase() in setOf("intent", "android-app")) return Prepared.Refused(fallback)
        if (UrlUtils.schemeOf(url) in setOf("intent", "android-app") &&
            (targetScheme.equals("http", ignoreCase = true) ||
                targetScheme.equals("https", ignoreCase = true))
        ) {
            // `intent://...#Intent;scheme=https...` is a page asking another browser to take a
            // web URL. Handing that to the resolver would either open Chrome or bounce back as
            // "target is ourselves"; keep it in this WebView instead.
            val target = intent.dataString?.takeIf { UrlUtils.isHttpUrl(it) }
            return Prepared.Refused(target ?: fallback)
        }
        if (!targetScheme.equals("http", ignoreCase = true) &&
            !targetScheme.equals("https", ignoreCase = true) &&
            !UrlUtils.isExternalHandoff("$targetScheme:")
        ) {
            Log.i(TAG, "intent target scheme must stay in the browser: $targetScheme")
            return Prepared.Refused(fallback)
        }
        return Prepared.Ready(intent, fallback)
    }

    fun handle(context: Context, url: String): Result {
        val prepared = prepare(url) ?: return Result.Rejected
        val fallback = when (prepared) {
            is Prepared.Ready -> prepared.fallbackUrl
            is Prepared.Refused -> prepared.fallbackUrl
        }
        if (prepared !is Prepared.Ready) return fallback?.let(Result::Fallback) ?: Result.Rejected
        val intent = prepared.intent

        if (intent.resolveActivity(context.packageManager)?.packageName == context.packageName) {
            return fallback?.let(Result::Fallback) ?: Result.Rejected
        }

        return try {
            context.startActivity(intent)
            Result.Launched
        } catch (e: ActivityNotFoundException) {
            Log.i(TAG, "no handler for ${UrlUtils.schemeOf(url)}")
            when {
                fallback != null -> Result.Fallback(fallback)
                // market:// is worth one more try via the Play web UI.
                UrlUtils.schemeOf(url) == "market" -> {
                    val id = marketPackageId(url)
                    if (id != null) {
                        Result.Fallback("https://play.google.com/store/apps/details?id=${android.net.Uri.encode(id)}")
                    } else {
                        Result.Rejected
                    }
                }
                else -> Result.Rejected
            }
        } catch (e: SecurityException) {
            // A target that requires a permission we lack.
            Log.w(TAG, "security exception launching intent")
            Result.Rejected
        }
    }

    private fun marketPackageId(url: String): String? {
        val uri = url.toUri()
        val rawQuery = if (uri.isHierarchical) {
            uri.encodedQuery
        } else {
            /*
             * The encoded form, not the decoded one: an opaque URI's `schemeSpecificPart` has
             * already been through `Uri.decode`, so a `%26id%3D` inside an earlier parameter would
             * be read back as a real `&id=` and the package id taken from it. Splitting the encoded
             * text keeps each parameter whole, and the id is decoded once, where it is read.
             */
            uri.encodedSchemeSpecificPart
                ?.substringBefore('#')
                ?.substringAfter('?', missingDelimiterValue = "")
        } ?: return null
        return rawQuery.split('&')
            .firstNotNullOfOrNull { param ->
                val eq = param.indexOf('=')
                if (eq > 0 && param.substring(0, eq) == "id") {
                    android.net.Uri.decode(param.substring(eq + 1))
                } else {
                    null
                }
            }
            ?.takeIf { it.isNotBlank() }
    }

    private fun parse(url: String): Intent? = try {
        when (UrlUtils.schemeOf(url)) {
            "intent" -> Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
            "android-app" -> Intent.parseUri(url, Intent.URI_ANDROID_APP_SCHEME)
            else -> Intent(Intent.ACTION_VIEW, url.toUri())
        }
    } catch (e: URISyntaxException) {
        Log.w(TAG, "unparseable intent url")
        null
    }

    /**
     * Removes everything a page must not be allowed to control.
     *
     * Order matters: the component must be cleared before any resolution attempt, or a
     * resolve would confirm the attacker's target rather than the system's choice.
     */
    private fun sanitize(intent: Intent) {
        intent.action = Intent.ACTION_VIEW
        // The two hijacking vectors.
        intent.component = null
        intent.selector = null
        intent.identifier = null

        // Only activities a browser is allowed to open. An app that has not opted into
        // BROWSABLE has not agreed to be reachable from web content.
        intent.categories?.toList()?.forEach(intent::removeCategory)
        intent.setDataAndType(intent.data, null)
        intent.sourceBounds = null
        intent.addCategory(Intent.CATEGORY_BROWSABLE)

        // Not our job to hand out access to our own content providers.
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK

        // A page may also encode an explicit package without a component. Keeping it
        // would let the page pin resolution to an arbitrary installed app and bypass
        // the normal resolver policy. Let Android resolve the sanitized BROWSABLE intent.
        intent.`package` = null

        // Extras a page has no business setting on an outbound intent.
        intent.replaceExtras(null as android.os.Bundle?)
    }
}
