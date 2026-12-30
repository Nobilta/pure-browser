package com.purebrowser.download

import com.purebrowser.data.commitConfirmed
import android.content.res.Resources
import com.purebrowser.R
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.edit
import androidx.core.net.toUri

/** Where newly-created downloads are published after the transfer completes. */
enum class DownloadDestinationMode {
    SYSTEM_DOWNLOADS,
    CUSTOM_DIRECTORY,
}

/**
 * Where one confirmed task saves: the part of [DownloadSettings] a record keeps.
 *
 * A settings snapshot has threads, a network policy and limits, none of which describe a place;
 * a redownload keeps the place its record came from.
 */
data class DownloadDestination(
    val mode: DownloadDestinationMode,
    val treeUri: String?,
    val label: String,
) {
    companion object {
        fun labelFor(mode: DownloadDestinationMode, customLabel: String?): String =
            if (mode == DownloadDestinationMode.CUSTOM_DIRECTORY) {
                customLabel?.takeIf { it.isNotBlank() } ?: CUSTOM_DIRECTORY_LABEL
            } else {
                SYSTEM_DIRECTORY_LABEL
            }
    }
}

/**
 * Persisted download preferences.
 *
 * A Storage Access Framework tree URI is deliberately stored instead of a filesystem path.
 * Android 10+ does not grant applications arbitrary path access, while a persisted tree grant
 * remains writable across process restarts without broad storage permissions.
 */
data class DownloadSettings(
    val destinationMode: DownloadDestinationMode = DownloadDestinationMode.SYSTEM_DOWNLOADS,
    val customTreeUri: String? = null,
    val customDirectoryLabel: String? = null,
    val threadCount: Int = DEFAULT_DOWNLOAD_THREADS,
    val unmeteredOnly: Boolean = false,
    val maxConcurrentDownloads: Int = DEFAULT_CONCURRENT_DOWNLOADS,
    /** Zero means unlimited; shared across tasks, including their parallel connections. */
    val speedLimitKib: Int = 0,
    val externalMode: ExternalDownloaderMode = ExternalDownloaderMode.INTERNAL,
    val externalPackageName: String = "",
    val externalActivityName: String = "",
    val externalAppLabel: String = "",
    val externalProtocol: ExternalLaunchProtocol = ExternalLaunchProtocol.AUTO,
    val externalSkipConfirm: Boolean = false,
    val externalPassHeaders: Boolean = true,
    val externalPassCookies: Boolean = false,
) {
    val destinationLabel: String get() = DownloadDestination.labelFor(destinationMode, customDirectoryLabel)

    fun destination(): DownloadDestination =
        DownloadDestination(destinationMode, customTreeUri.takeIf { destinationMode == DownloadDestinationMode.CUSTOM_DIRECTORY }, destinationLabel)

    fun displayDestinationLabel(resources: Resources): String = localizeDownloadDirectory(resources, destinationLabel)

    fun externalConfig(): ExternalDownloadConfig = ExternalDownloadConfig(
        mode = externalMode,
        packageName = externalPackageName,
        activityName = externalActivityName,
        protocol = ExternalLaunchProtocol.AUTO,
        skipConfirmDialog = externalMode != ExternalDownloaderMode.INTERNAL,
        passHeaders = true,
        passCookies = externalPassCookies && externalMode == ExternalDownloaderMode.SPECIFIC_APP &&
            externalPackageName.isNotBlank(),
    )
}

/** Small SharedPreferences boundary used by both the settings UI and download engine. */
class DownloadSettingsRepository(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal val customTreeUri: String? get() = prefs.getString(KEY_CUSTOM_TREE_URI, null)
    val unmeteredOnly: Boolean get() = prefs.getBoolean("unmetered_only", false)
    val maxConcurrentDownloads: Int get() = prefs.getInt(KEY_CONCURRENT, DEFAULT_CONCURRENT_DOWNLOADS)
        .coerceIn(1, MAX_CONCURRENT_DOWNLOADS)
    val speedLimitKib: Int get() = prefs.getInt(KEY_SPEED_LIMIT, 0).coerceIn(0, MAX_SPEED_LIMIT_KIB)

    /** Hold the listener strongly until close; imports and another repository instance also notify it. */
    internal fun observeTransferPolicy(onChanged: () -> Unit): java.io.Closeable {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_CONCURRENT || key == KEY_SPEED_LIMIT) onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onChanged()
        return java.io.Closeable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun load(): DownloadSettings {
        val treeUri = customTreeUri?.takeIf { it.toUri().scheme == "content" }
        val requestedMode = runCatching {
            DownloadDestinationMode.valueOf(
                prefs.getString(KEY_DESTINATION_MODE, null).orEmpty(),
            )
        }.getOrDefault(DownloadDestinationMode.SYSTEM_DOWNLOADS)

        // A copied preference or revoked provider grant must not make every future download
        // fail. Keep the remembered directory so the user can reselect it, but fall back to
        // public Downloads until a writable persisted grant exists again.
        val hasWritableGrant = hasWritableGrant(appContext, treeUri)
        val effectiveMode = if (
            requestedMode == DownloadDestinationMode.CUSTOM_DIRECTORY && hasWritableGrant
        ) {
            requestedMode
        } else {
            DownloadDestinationMode.SYSTEM_DOWNLOADS
        }

        val pkg = prefs.getString(KEY_EXTERNAL_PACKAGE, "").orEmpty().take(150)
        val label = if (pkg.isEmpty()) "" else try {
            val pm = appContext.packageManager
            pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString().take(120)
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            ""
        }
        return DownloadSettings(
            unmeteredOnly = unmeteredOnly,
            maxConcurrentDownloads = maxConcurrentDownloads,
            speedLimitKib = speedLimitKib,
            destinationMode = effectiveMode,
            customTreeUri = treeUri.takeIf { hasWritableGrant },
            customDirectoryLabel = prefs.getString(KEY_CUSTOM_DIRECTORY_LABEL, null),
            threadCount = normalizeThreadCount(
                prefs.getInt(KEY_THREAD_COUNT, DEFAULT_DOWNLOAD_THREADS),
            ),
            externalMode = runCatching { ExternalDownloaderMode.valueOf(prefs.getString(KEY_EXTERNAL_MODE, null).orEmpty()) }
                .getOrDefault(ExternalDownloaderMode.INTERNAL),
            externalPackageName = pkg,
            externalActivityName = prefs.getString(KEY_EXTERNAL_ACTIVITY, "").orEmpty().take(200),
            externalAppLabel = label,
            externalProtocol = runCatching { ExternalLaunchProtocol.valueOf(prefs.getString(KEY_EXTERNAL_PROTOCOL, null).orEmpty()) }
                .getOrDefault(ExternalLaunchProtocol.AUTO),
            externalSkipConfirm = prefs.getBoolean(KEY_EXTERNAL_SKIP_CONFIRM, false),
            externalPassHeaders = prefs.getBoolean(KEY_EXTERNAL_PASS_HEADERS, true),
            externalPassCookies = prefs.getBoolean(KEY_EXTERNAL_PASS_COOKIES, false),
        )
    }

    /** Imported directory hints never copy or grant access to another device's tree. */
    fun importSettings(
        threadCount: Int?, unmeteredOnly: Boolean?, useSystemDirectory: Boolean,
        maxConcurrentDownloads: Int? = null, speedLimitKib: Int? = null,
        externalMode: String? = null, externalPackageName: String? = null,
        externalActivityName: String? = null, externalAppLabel: String? = null,
        externalProtocol: String? = null, externalSkipConfirm: Boolean? = null,
        externalPassHeaders: Boolean? = null, externalPassCookies: Boolean? = null,
    ) {
        require(threadCount == null || threadCount in MIN_DOWNLOAD_THREADS..MAX_DOWNLOAD_THREADS)
        require(maxConcurrentDownloads == null || maxConcurrentDownloads in 1..MAX_CONCURRENT_DOWNLOADS)
        require(speedLimitKib == null || speedLimitKib in 0..MAX_SPEED_LIMIT_KIB)
        externalMode?.let { ExternalDownloaderMode.valueOf(it) }
        externalProtocol?.let { ExternalLaunchProtocol.valueOf(it) }
        require(externalPackageName == null || (externalPackageName.length <= 150 && isExternalPackageCharsValid(externalPackageName)))
        require(externalActivityName == null || (externalActivityName.length <= 200 && isExternalActivityCharsValid(externalActivityName)))
        require(externalAppLabel == null || externalAppLabel.length <= 120)
        val oldPackage = prefs.getString(KEY_EXTERNAL_PACKAGE, "").orEmpty()
        val pkg = externalPackageName ?: oldPackage
        val activity = externalActivityName ?: if (pkg == oldPackage) prefs.getString(KEY_EXTERNAL_ACTIVITY, "").orEmpty() else ""
        val mode = externalMode ?: prefs.getString(KEY_EXTERNAL_MODE, ExternalDownloaderMode.INTERNAL.name)
        val targetChanged = externalMode != null || externalPackageName != null || externalActivityName != null
        val specific = mode == ExternalDownloaderMode.SPECIFIC_APP.name
        // Even a dormant target is reused when the user switches back to a specific app.
        val invalidTarget = targetChanged && if (pkg.isBlank()) specific || activity.isNotEmpty()
            else pkg == appContext.packageName || downloaderHandlers(appContext, pkg).none {
                activity.isEmpty() || it.activityInfo.name == android.content.ComponentName.createRelative(pkg, activity).className
            }
        val sameRecipient = !invalidTarget && sameExternalRecipient(mode, pkg, activity)
        prefs.commitConfirmed(buildMap {
            threadCount?.let { put(KEY_THREAD_COUNT, it) }
            unmeteredOnly?.let { put("unmetered_only", it) }
            maxConcurrentDownloads?.let { put(KEY_CONCURRENT, it) }
            speedLimitKib?.let { put(KEY_SPEED_LIMIT, it) }
            if (useSystemDirectory) put(KEY_DESTINATION_MODE, DownloadDestinationMode.SYSTEM_DOWNLOADS.name)
            if (targetChanged) {
                put(KEY_EXTERNAL_MODE, if (specific && invalidTarget) ExternalDownloaderMode.INTERNAL.name else mode)
                put(KEY_EXTERNAL_PACKAGE, if (invalidTarget) "" else pkg)
                put(KEY_EXTERNAL_ACTIVITY, if (invalidTarget) "" else activity)
            }
            externalProtocol?.let { put(KEY_EXTERNAL_PROTOCOL, it) }
            externalSkipConfirm?.let { put(KEY_EXTERNAL_SKIP_CONFIRM, it) }
            externalPassHeaders?.let { put(KEY_EXTERNAL_PASS_HEADERS, it) }
            if (!sameRecipient || externalPassCookies == false) put(KEY_EXTERNAL_PASS_COOKIES, false)
        })
    }

    private fun sameExternalRecipient(mode: String?, packageName: String?, activity: String?): Boolean =
        mode == ExternalDownloaderMode.SPECIFIC_APP.name && !packageName.isNullOrBlank() &&
            mode == prefs.getString(KEY_EXTERNAL_MODE, null) &&
            packageName == prefs.getString(KEY_EXTERNAL_PACKAGE, null) &&
            activity.orEmpty() == prefs.getString(KEY_EXTERNAL_ACTIVITY, "").orEmpty()

    fun setExternalMode(mode: ExternalDownloaderMode): DownloadSettings {
        prefs.edit {
            if (mode != ExternalDownloaderMode.SPECIFIC_APP || mode.name != prefs.getString(KEY_EXTERNAL_MODE, null)) {
                putBoolean(KEY_EXTERNAL_PASS_COOKIES, false)
            }
            putString(KEY_EXTERNAL_MODE, mode.name)
        }
        return load()
    }

    fun setExternalTarget(packageName: String, activityName: String?): DownloadSettings {
        require(packageName.isNotEmpty() && packageName != appContext.packageName && packageName.length <= 150 && isExternalPackageCharsValid(packageName)) { "Invalid downloader package" }
        prefs.edit {
            if (!sameExternalRecipient(ExternalDownloaderMode.SPECIFIC_APP.name, packageName, activityName)) {
                putBoolean(KEY_EXTERNAL_PASS_COOKIES, false)
            }
            putString(KEY_EXTERNAL_MODE, ExternalDownloaderMode.SPECIFIC_APP.name)
            putString(KEY_EXTERNAL_PACKAGE, packageName)
            putString(KEY_EXTERNAL_ACTIVITY, activityName.orEmpty().take(200))
        }
        return load()
    }

    fun setExternalProtocol(protocol: ExternalLaunchProtocol): DownloadSettings {
        prefs.edit { putString(KEY_EXTERNAL_PROTOCOL, protocol.name) }
        return load()
    }

    fun setExternalSkipConfirm(enabled: Boolean): DownloadSettings {
        prefs.edit { putBoolean(KEY_EXTERNAL_SKIP_CONFIRM, enabled) }
        return load()
    }

    fun setExternalPassHeaders(enabled: Boolean): DownloadSettings {
        prefs.edit { putBoolean(KEY_EXTERNAL_PASS_HEADERS, enabled) }
        return load()
    }

    fun setExternalPassCookies(enabled: Boolean): DownloadSettings {
        val specific = prefs.getString(KEY_EXTERNAL_MODE, null) == ExternalDownloaderMode.SPECIFIC_APP.name &&
            !prefs.getString(KEY_EXTERNAL_PACKAGE, null).isNullOrBlank()
        prefs.edit { putBoolean(KEY_EXTERNAL_PASS_COOKIES, enabled && specific) }
        return load()
    }

    fun useSystemDownloads(): DownloadSettings {
        prefs.edit { putString(KEY_DESTINATION_MODE, DownloadDestinationMode.SYSTEM_DOWNLOADS.name) }
        return load()
    }

    internal fun keepDirectoryGrant(uri: Uri) {
        val resolver = appContext.contentResolver
        if (resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }) return
        resolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    /** The caller must take a persistable read/write grant before invoking this method. */
    fun useCustomDirectory(uri: Uri, label: String): DownloadSettings {
        require(uri.scheme == "content") { "Download directory must be a content tree URI" }
        val safeLabel = label.trim().take(MAX_DIRECTORY_LABEL_LENGTH).ifBlank { CUSTOM_DIRECTORY_LABEL }
        prefs.edit {
            putString(KEY_DESTINATION_MODE, DownloadDestinationMode.CUSTOM_DIRECTORY.name)
            putString(KEY_CUSTOM_TREE_URI, uri.toString())
            putString(KEY_CUSTOM_DIRECTORY_LABEL, safeLabel)
        }
        return load()
    }

    fun setThreadCount(value: Int): DownloadSettings {
        prefs.edit { putInt(KEY_THREAD_COUNT, normalizeThreadCount(value)) }
        return load()
    }

    fun setUnmeteredOnly(value: Boolean): DownloadSettings {
        prefs.edit { putBoolean("unmetered_only", value) }
        return load()
    }

    fun setMaxConcurrentDownloads(value: Int): DownloadSettings {
        prefs.edit { putInt(KEY_CONCURRENT, value.coerceIn(1, MAX_CONCURRENT_DOWNLOADS)) }
        return load()
    }

    fun setSpeedLimitKib(value: Int): DownloadSettings {
        prefs.edit { putInt(KEY_SPEED_LIMIT, value.coerceIn(0, MAX_SPEED_LIMIT_KIB)) }
        return load()
    }

    /** Human-readable label for a tree picker result; never exposes an opaque URI to users. */
    fun describeDirectory(uri: Uri): String = describeDirectory(appContext, uri)

    companion object {
        fun hasWritableGrant(context: Context, treeUri: String?): Boolean =
            treeUri != null && context.contentResolver.persistedUriPermissions.any {
                it.uri.toString() == treeUri && it.isWritePermission
            }

        /** Same label, callable where only a Context is at hand (no repository needed). */
        fun describeDirectory(context: Context, uri: Uri): String {
            val documentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            val path = documentId
                ?.takeIf { it.contains(':') }
                ?.substringAfter(':')
                ?.replace("/", " › ")
                ?.trim()
                .orEmpty()
            if (path.isNotEmpty()) return path.take(MAX_DIRECTORY_LABEL_LENGTH)

            val documentUri = documentId?.let { DocumentsContract.buildDocumentUriUsingTree(uri, it) }
            if (documentUri != null) {
                runCatching {
                    context.applicationContext.contentResolver.query(
                        documentUri,
                        arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
                    return it.take(MAX_DIRECTORY_LABEL_LENGTH)
                }
            }
            return CUSTOM_DIRECTORY_LABEL
        }

        internal const val PREFS_NAME = "download_settings"
        private const val KEY_DESTINATION_MODE = "destination_mode"
        private const val KEY_CUSTOM_TREE_URI = "custom_tree_uri"
        private const val KEY_CUSTOM_DIRECTORY_LABEL = "custom_directory_label"
        private const val KEY_THREAD_COUNT = "thread_count"
        private const val KEY_CONCURRENT = "max_concurrent_downloads"
        private const val KEY_SPEED_LIMIT = "speed_limit_kib"
        private const val KEY_EXTERNAL_MODE = "external_mode"
        private const val KEY_EXTERNAL_PACKAGE = "external_package"
        private const val KEY_EXTERNAL_ACTIVITY = "external_activity"
        private const val KEY_EXTERNAL_PROTOCOL = "external_protocol"
        private const val KEY_EXTERNAL_SKIP_CONFIRM = "external_skip_confirm"
        private const val KEY_EXTERNAL_PASS_HEADERS = "external_pass_headers"
        private const val KEY_EXTERNAL_PASS_COOKIES = "external_pass_cookies"
        private const val MAX_DIRECTORY_LABEL_LENGTH = 120

        fun normalizeThreadCount(value: Int): Int = value.coerceIn(
            MIN_DOWNLOAD_THREADS,
            MAX_DOWNLOAD_THREADS,
        )
    }
}

internal fun isExternalPackageCharsValid(pkg: String): Boolean =
    pkg.isEmpty() || pkg.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' }

internal fun isExternalActivityCharsValid(activity: String): Boolean =
    activity.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '$' }

const val MIN_DOWNLOAD_THREADS = 1
const val MAX_DOWNLOAD_THREADS = 16
const val DEFAULT_DOWNLOAD_THREADS = 4
const val DEFAULT_CONCURRENT_DOWNLOADS = 3
const val MAX_CONCURRENT_DOWNLOADS = 5
const val MAX_SPEED_LIMIT_KIB = 10 * 1024

// Store stable identifiers, not translated fallback names, in download metadata.
const val SYSTEM_DIRECTORY_LABEL = "@system-downloads"
const val CUSTOM_DIRECTORY_LABEL = "@custom-directory"

fun localizeDownloadDirectory(resources: Resources, label: String): String = when (label) {
    // The literal aliases migrate labels persisted by versions before localization.
    "", SYSTEM_DIRECTORY_LABEL, "系统下载目录" -> resources.getString(R.string.ui_system_downloads_folder)
    CUSTOM_DIRECTORY_LABEL, "自定义目录" -> resources.getString(R.string.ui_custom_folder)
    else -> label
}
