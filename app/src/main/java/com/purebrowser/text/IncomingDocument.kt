package com.purebrowser.text

import android.app.Activity
import android.content.Intent
import android.content.Context
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

internal fun Context.isExternalDocument(uri: Uri): Boolean {
    if (!uri.scheme.equals("content", ignoreCase = true)) return false
    val authority = uri.authority?.substringAfterLast('@')?.lowercase() ?: return false
    return authority.isNotEmpty() && authority !in setOf(
        "$packageName.captures", "$packageName.updates", "$packageName.migration",
        "com.mybrowser.migration", "com.purebrowser.migration",
    )
}

/** Only an explicit request to view an HTML file can reopen the system document picker. */
internal fun Context.canReselectHtml(intent: Intent, uri: Uri): Boolean =
    intent.action == Intent.ACTION_VIEW && intent.data == uri &&
        (isExternalDocument(uri) || uri.scheme.equals("file", ignoreCase = true)) &&
        (LocalHtmlDocument.accepts(intent.type) || (intent.type == null &&
            uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase() in setOf("htm", "html")))

/** Validate the sender at the exported Activity boundary, before using our own saved grants. */
internal fun Activity.acceptsIncomingDocument(intent: Intent, uri: Uri, newIntent: Boolean = false): Boolean {
    val canonicalUri = uri.normalizeScheme()
    if (!isExternalDocument(canonicalUri)) return false
    // This alias is non-exported. Only our UID can launch it, after accepting a document or
    // opening an explicitly saved one. It needs no new grant between same-UID activities.
    if (intent.component == ComponentName(this, INTERNAL_VIEWER)) return true
    return if (Build.VERSION.SDK_INT >= 35) {
        try {
            val source = if (newIntent) currentCaller else initialCaller
            source.checkContentUriPermission(canonicalUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
        } catch (_: SecurityException) { false }
        catch (_: IllegalArgumentException) { false } // URI missing from the caller's launch record.
        catch (_: IllegalStateException) { false }
    } else {
        intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 &&
            (intent.data?.normalizeScheme() == canonicalUri || intent.clipData?.let { clip ->
                (0 until clip.itemCount).any { clip.getItemAt(it).uri?.normalizeScheme() == canonicalUri }
            } == true)
    }
}

private const val INTERNAL_VIEWER = "com.purebrowser.text.InternalTextViewer"

internal fun Context.textDocumentIntent(uri: Uri, type: String?): Intent =
    Intent().setComponent(ComponentName(this, INTERNAL_VIEWER)).setDataAndType(uri.normalizeScheme(), type)
