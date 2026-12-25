package com.purebrowser.migration

import android.content.ComponentName
import android.content.Intent
import com.purebrowser.BuildConfig
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.AtomicFile
import com.purebrowser.App
import com.purebrowser.backup.ApplyResult
import com.purebrowser.backup.EncryptedBackup
import com.purebrowser.data.commitConfirmed
import com.purebrowser.core.Hex
import com.purebrowser.password.PasswordCrypto
import java.io.File
import java.io.InputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** One local handover between the two signed application identities. */
internal object PackageMigration {
    const val OLD = "com.mybrowser"
    const val NEW = "com.purebrowser"
    val URI: Uri = Uri.parse("content://$OLD.migration/backup")
    fun preferences(context: Context) = context.getSharedPreferences("package_migration", Context.MODE_PRIVATE)
    fun backupFile(context: Context) = File(context.noBackupFilesDir, "package-migration.json")
    fun hasBrowserData(context: Context): Boolean = preferences(context).getBoolean("used", false) ||
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).contains("welcome_seen") ||
        context.getDatabasePath("browser.db").exists()

    fun shouldReceiveOnLaunch(context: Context): Boolean {
        if (context.packageName != NEW) return false
        val prefs = preferences(context)
        if (prefs.getBoolean("used", false) || prefs.contains("imported") || prefs.getBoolean("finished_ui", false)) return false
        if (!bridgeReady(context)) return false
        // The installer result can race a first launch. Only redirect for a prepared handoff.
        return try {
            context.contentResolver.call(URI, "pending", null, null) != null
        } catch (_: IllegalArgumentException) { false } // Provider removed before the call.
        catch (_: SecurityException) { false } // The peer may have changed since the signature check.
    }

    fun markBrowserUsed(context: Context) {
        if (!preferences(context).getBoolean("used", false))
            preferences(context).edit().putBoolean("used", true).apply()
    }

    fun trustedPeer(context: Context, name: String): Boolean = try {
        context.packageManager.getPackageInfo(name, 0)
        context.packageManager.checkSignatures(context.packageName, name) == PackageManager.SIGNATURE_MATCH
    } catch (_: PackageManager.NameNotFoundException) { false }

    fun newAppReady(context: Context): Boolean = trustedPeer(context, NEW) &&
        context.packageManager.getPackageInfo(NEW, 0).longVersionCode >=
        BuildConfig.EMBEDDED_CODE

    fun receiver(context: Context): Intent? {
        if (!trustedPeer(context, NEW)) return null
        val target = Intent().setComponent(ComponentName(NEW, PackageMigrationActivity::class.java.name))
        return target.takeIf { context.packageManager.resolveActivity(it, 0)?.activityInfo?.exported == true }
    }

    fun bridgeReady(context: Context): Boolean = trustedPeer(context, OLD) &&
        context.packageManager.resolveContentProvider("$OLD.migration", 0)?.packageName == OLD

    fun pending(context: Context): Bundle? {
        val prefs = preferences(context)
        val secret = prefs.getString("secret", null) ?: return null
        val digest = prefs.getString("digest", null) ?: return null
        return Bundle().apply { putString("secret", secret); putString("digest", digest) }
    }

    /**
     * Whether automatic handoff has already been initiated for the current prepared migration task.
     * Used only to stop repeated auto-redirects when the receiver did not confirm completion;
     * never treated as proof of success.
     */
    fun handoffStarted(context: Context): Boolean {
        val prefs = preferences(context)
        val digest = prefs.getString("digest", null) ?: return false
        return prefs.getString("handoff_started", null) == digest
    }

    fun markHandoffStarted(context: Context, digest: String? = null) {
        val prefs = preferences(context)
        val target = digest ?: prefs.getString("digest", null) ?: return
        if (prefs.getString("handoff_started", null) != target) {
            prefs.edit().putString("handoff_started", target).commit()
        }
    }

    fun snapshotTabs(context: Context): Bundle {
        val tabs = context.getSharedPreferences("normal_tabs", Context.MODE_PRIVATE)
        return Bundle().apply {
            putString("tabs", tabs.getString("tabs", "[]"))
            putInt("current", tabs.getInt("current", -1))
        }
    }

    suspend fun prepare(app: App) {
        if (pending(app) != null) return
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        val export = app.settingsTransfer.collectMigration(version, snapshotTabs(app))
        val secret = PasswordCrypto.encode(PasswordCrypto.salt() + PasswordCrypto.salt())
        val password = secret.toCharArray()
        val digest = try { write(app, export, password) } finally { password.fill('\u0000') }
        preferences(app).commitConfirmed(mapOf("secret" to secret, "digest" to digest, "prepare_failed" to null, "handoff_started" to null))
    }

    fun skip(context: Context) {
        preferences(context).commitConfirmed(mapOf("secret" to null, "digest" to null,
            "prepare_failed" to null, "handoff_started" to null, "skipped" to true))
        AtomicFile(backupFile(context)).delete()
    }

    /** Streams the envelope into the handover file, and digests exactly the bytes it wrote. */
    private fun write(app: App, export: com.purebrowser.backup.MigrationExport, password: CharArray): String {
        val file = backupFile(app)
        val digest = MessageDigest.getInstance("SHA-256")
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            EncryptedBackup.encode(export, password, DigestOutputStream(stream, digest))
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
        // Propagate a failed rename and keep the preceding complete file until its replacement is ready.
        val pending = File(file.path + ".new")
        if (pending.exists()) {
            java.nio.file.Files.move(pending.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        return Hex.encode(digest.digest())
    }

    fun complete(context: Context, digest: String) {
        val prefs = preferences(context)
        require(digest == prefs.getString("digest", null))
        prefs.commitConfirmed(mapOf("secret" to null, "handoff_started" to null, "delivered" to true))
        AtomicFile(backupFile(context)).delete()
    }

    /** Claim the one automatic attempt before touching any data. Only this window can retry it. */
    fun beginReceiving(context: Context): Boolean {
        val prefs = preferences(context)
        synchronized(prefs) {
            if (prefs.getBoolean("finished_ui", false) || prefs.contains("imported")) return false
            prefs.commitConfirmed(mapOf("finished_ui" to true))
            return true
        }
    }

    /** A successful tab write is useful even when a different group or the receipt fails. */
    fun finishReceiving(context: Context, result: ApplyResult, digest: String,
        acknowledge: (String) -> Bundle?): Boolean {
        val prefs = preferences(context)
        if ("tabs" in result.applied) {
            // Keep the in-memory flag for the first launch even if Android cannot persist it.
            check(prefs.edit().putBoolean("restore_tabs", true).commit())
        }
        if (result.unmigrated.isNotEmpty()) return false
        prefs.commitConfirmed(mapOf("imported" to digest, "finished_ui" to null))
        return acknowledge(digest) != null
    }

    /** The digest of the handover file as written, without holding the file in memory. */
    private fun digest(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        return Hex.encode(digest.digest())
    }

    fun readBackup(context: Context, metadata: Bundle): com.purebrowser.backup.SettingsBackup {
        val digest = requireNotNull(context.contentResolver.openInputStream(URI)).use { digest(it) }
        require(digest == metadata.getString("digest"))
        val password = requireNotNull(metadata.getString("secret")).toCharArray()
        return try {
            EncryptedBackup.decode({ requireNotNull(context.contentResolver.openInputStream(URI)) }, password)
                .also { require(it.migration != null && it.passwords != null) }
        } finally { password.fill('\u0000') }
    }

    fun embeddedApk(context: Context): File {
        val file = File(context.cacheDir, "updates/migration-new.apk")
        file.parentFile!!.mkdirs()
        try {
            context.assets.open("new-browser.apk").use { input -> file.outputStream().use(input::copyTo) }
            val pm = context.packageManager
            val archive = requireNotNull(pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES))
            val own = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signatures = archive.signingInfo?.apkContentsSigners.orEmpty()
            val trusted = own.signingInfo?.apkContentsSigners.orEmpty()
            require(archive.packageName == NEW && archive.longVersionCode == BuildConfig.EMBEDDED_CODE.toLong() &&
                archive.versionName == BuildConfig.EMBEDDED_VERSION &&
                signatures.size == 1 && trusted.size == 1 && signatures[0] == trusted[0])
        } catch (error: Exception) {
            file.delete()
            throw error
        }
        return file
    }
}
