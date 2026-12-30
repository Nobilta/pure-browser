package com.purebrowser.cloud

import android.app.Application
import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CloudSecretAndSettingsTest {
    @Test fun secretsAreEncryptedAtRestAndSupportPartialUpdateAndClear() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteSharedPreferences("webdav_secret_store")
        val store = CloudSecretStore(context)
        store.save(webdavPassword = "dav-super-secret", floccusPassphrase = "floccus-secret-pass")
        val prefs = context.getSharedPreferences("webdav_secret_store", Context.MODE_PRIVATE)
        assertFalse(prefs.all.values.filterIsInstance<String>().any { it.contains("dav-super-secret") || it.contains("floccus-secret-pass") })
        val loaded = store.load()
        assertEquals("dav-super-secret", loaded.webdavPassword)
        assertEquals("floccus-secret-pass", loaded.floccusPassphrase)
        assertFalse(store.lastLoadKeyError)

        // Null leaves untouched field unchanged; empty clears only target field.
        store.save(webdavPassword = "rotated-dav-pass")
        assertEquals("rotated-dav-pass", store.load().webdavPassword)
        assertEquals("floccus-secret-pass", store.load().floccusPassphrase)
        store.save(floccusPassphrase = "")
        assertEquals("", store.load().floccusPassphrase)
        assertEquals("rotated-dav-pass", store.load().webdavPassword)
    }

    @Test fun interruptedAccountSwitchNeverPairsTheNewPasswordWithTheOldServer() {
        val context = RuntimeEnvironment.getApplication()
        val repo = CloudSyncSettingsRepository(context)
        val original = CloudSyncConfig(serverUrl = "https://a.test/", username = "user")
        val next = original.copy(serverUrl = "https://b.test/")
        repo.save(original)
        val store = CloudSecretStore(context)
        store.save("old")
        // Process death skips the in-process exception rollback.
        assertThrows(AssertionError::class.java) {
            store.updatingSecrets("new", "", "", account = next) { throw AssertionError("interrupted") }
        }
        assertEquals("", CloudSecretStore(context).load().webdavPassword)
        store.updatingSecrets("new", "", "", account = next) { repo.save(next) }
        assertEquals("new", CloudSecretStore(context).load().webdavPassword)
    }

    @Test fun encryptedBackupAuthorizationRollsBackAndExpiresOnDisable() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteSharedPreferences("webdav_secret_store")
        val store = CloudSecretStore(context)
        store.save("original", "passphrase", "private-backup-key")
        val prefs = context.getSharedPreferences("webdav_secret_store", Context.MODE_PRIVATE)
        assertFalse(prefs.all.toString().contains("private-backup-key"))
        assertThrows(java.io.IOException::class.java) {
            store.updatingSecrets("wrong", "", "") { throw java.io.IOException("cannot persist settings") }
        }
        assertEquals(CloudSecrets("original", "passphrase", "private-backup-key"), store.load())
        store.save(backupPassword = "")
        assertEquals(CloudSecrets("original", "passphrase"), store.load())
        val day = 86_400_000L
        val cfg = CloudSyncConfig(backupDays = 7, lastBackup = day)
        assertFalse(cfg.backupDue(8 * day - 1))
        assertTrue(cfg.backupDue(8 * day))
        assertTrue(cfg.copy(backupDays = 1).backupDue(2 * day))
        assertFalse(cfg.copy(backupDays = 0).backupDue(10 * day))
    }

    @Test fun corruptCiphertextIsIsolatedAndClearable() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteSharedPreferences("webdav_secret_store")
        val store = CloudSecretStore(context)
        store.save(webdavPassword = "good-pass", floccusPassphrase = "good-floccus")
        context.getSharedPreferences("webdav_secret_store", Context.MODE_PRIVATE).edit()
            .putString("enc_webdav_password", "{\"iv\":\"AAAA\",\"data\":\"BBBB\"}").commit()
        val loaded = store.load()
        assertEquals("", loaded.webdavPassword)
        assertEquals("good-floccus", loaded.floccusPassphrase)
        assertTrue(store.lastLoadKeyError)
        store.clearUnreadableSecrets()
        assertFalse(store.lastLoadKeyError)
        assertEquals("", store.load().webdavPassword)
        assertEquals("good-floccus", store.load().floccusPassphrase)
    }

    @Test fun permanentKeyLossDetectionMatchesKeystoreSemantics() {
        assertTrue(CloudSecretStore.isPermanentKeyLoss(KeyPermanentlyInvalidatedException("wiped")))
        assertTrue(CloudSecretStore.isPermanentKeyLoss(IllegalStateException("wrap", KeyPermanentlyInvalidatedException("inner"))))
        assertFalse(CloudSecretStore.isPermanentKeyLoss(IllegalArgumentException("bad input")))
        assertFalse(CloudSecretStore.isPermanentKeyLoss(RuntimeException("transient")))
    }

    @Test fun snapshotNamingPruningAndPathSafety() {
        val t0 = 1_800_000_000_000L
        val names = (0 until 8).map { CloudSnapshotPolicy.snapshotFileName(t0 + it * 1000) }
        assertTrue(names.zipWithNext().all { (a, b) -> a < b })
        val userFiles = listOf("bookmarks.xbel.lock", "other.txt", "PureBrowser-1.pb", "PureBrowser-20260229-120000-000.pb",
            "PureBrowser-20261229-250000-123.pb", "PureBrowser-20261229-120000-12.pb", "PureBrowser-20261229-120000-123.pb.tmp")
        assertTrue(userFiles.none(CloudSnapshotPolicy::isSnapshotName))
        assertTrue(CloudSnapshotPolicy.isSnapshotName("PureBrowser-20261229-120000-000.pb"))
        assertFalse(names.first() in CloudSnapshotPolicy.pruneCandidates(names, 1, names.first()))
        val pruned = CloudSnapshotPolicy.pruneCandidates(names + userFiles, 5)
        assertEquals(names.take(3), pruned)
        assertTrue(CloudSnapshotPolicy.pruneCandidates(names.take(3), 5).isEmpty())
        assertEquals("PureBrowser/a/b", CloudSnapshotPolicy.normalizeSubdir("/PureBrowser/a/b/"))
        assertThrows(IllegalArgumentException::class.java) { CloudSnapshotPolicy.normalizeSubdir("../escape") }
        assertEquals("/PureBrowser/file.pb", CloudSnapshotPolicy.requireSafeRelativeFilePath("/PureBrowser/file.pb"))
        assertThrows(IllegalArgumentException::class.java) { CloudSnapshotPolicy.requireSafeRelativeFilePath("/a/../../evil.xbel") }
    }

    @Test fun cloudConfigRoundTripsWithoutTouchingSecrets() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteSharedPreferences("cloud_sync_settings")
        val repo = CloudSyncSettingsRepository(context)
        val cfg = CloudSyncConfig(
            serverUrl = "https://nas.example.com/dav/", username = "alice",
            allowCleartextHttp = false, backupSubdir = "PureBrowser", keepSnapshots = 7,
            bookmarkPath = "/bookmarks.xbel", bookmarkFormat = CloudBookmarkFormat.XBEL,
            bookmarkEncryption = CloudBookmarkEncryption.FLOCCUS, respectLockFile = true,
            bookmarkStrategy = CloudBookmarkStrategy.MIRROR, autoSyncOnStart = true,
        )
        repo.save(cfg)
        val loaded = repo.load()
        assertEquals(cfg.serverUrl, loaded.serverUrl)
        assertEquals(7, loaded.keepSnapshots)
        assertEquals(CloudBookmarkFormat.XBEL, loaded.bookmarkFormat)
        assertEquals(CloudBookmarkEncryption.FLOCCUS, loaded.bookmarkEncryption)
        assertEquals(CloudBookmarkStrategy.MIRROR, loaded.bookmarkStrategy)
        assertTrue(loaded.autoSyncOnStart)
        repo.recordSyncStatus(12345L, ok = false, note = "401 unauthorized", etag = null)
        assertEquals(12345L, repo.load().lastSyncAt)
        assertFalse(repo.load().lastSyncOk)
        assertEquals("401 unauthorized", repo.load().lastSyncNote)
    }
}
