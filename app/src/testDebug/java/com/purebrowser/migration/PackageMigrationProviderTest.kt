package com.purebrowser.migration

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

/**
 * The bridge provider answers only the signed new package (same signing identity, exact UID) and
 * changes its published state: "pending" hands out the secret/digest, "complete" clears them and
 * removes the handoff file, and a wrong caller or digest is rejected without changing anything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PackageMigrationProviderTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val pm get() = app.packageManager
    private lateinit var provider: PackageMigrationProvider

    @Before fun setUp() {
        setPackageName(PackageMigration.OLD)
        PackageMigration.preferences(app).edit().clear().commit()
        PackageMigration.backupFile(app).delete()
        val signature = Signature("1234")
        shadowOf(pm).installPackage(packageInfo(PackageMigration.OLD, 115, 1, signature))
        shadowOf(pm).installPackage(packageInfo(PackageMigration.NEW, 116, 2, signature))
        provider = PackageMigrationProvider()
        provider.attachInfo(app, ProviderInfo().apply {
            authority = "${PackageMigration.OLD}.migration"
            exported = true
        })
    }

    @After fun tearDown() {
        ShadowBinder.reset()
        PackageMigration.preferences(app).edit().clear().commit()
        PackageMigration.backupFile(app).delete()
    }

    private fun packageInfo(name: String, code: Long, uid: Int, signature: Signature) = PackageInfo().apply {
        packageName = name
        longVersionCode = code
        applicationInfo = ApplicationInfo().apply {
            packageName = name
            this.uid = uid
        }
        signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
    }

    private fun setPackageName(name: String) {
        val base = field(app, ContextWrapper::class.java, "mBase")
        val loaded = field(base, base.javaClass, "mPackageInfo")
        val packageName = loaded.javaClass.getDeclaredField("mPackageName").apply { isAccessible = true }
        packageName.set(loaded, name)
        assertEquals(name, app.packageName)
    }

    private fun field(target: Any, type: Class<*>, name: String): Any {
        var current: Class<*>? = type
        while (current != null) {
            try {
                return current.getDeclaredField(name).apply { isAccessible = true }.get(target)!!
            } catch (_: NoSuchFieldException) { current = current.superclass }
        }
        error("Missing field $name")
    }

    private fun asNewPackage() {
        val newUid = pm.getApplicationInfo(PackageMigration.NEW, 0).uid
        ShadowBinder.setCallingUid(newUid)
    }

    private fun preparePending() {
        PackageMigration.preferences(app).edit()
            .putString("secret", "secret-value").putString("digest", "digest-value").commit()
        PackageMigration.backupFile(app).writeText("encrypted backup", Charsets.UTF_8)
    }

    @Test fun signedNewPackageReadsPendingHandoffAndAcknowledgementClearsIt() {
        preparePending()
        asNewPackage()
        val pending = provider.call("pending", null, null)
        assertNotNull(pending)
        assertEquals("secret-value", pending?.getString("secret"))
        assertEquals("digest-value", pending?.getString("digest"))
        assertTrue("querying pending marks handoff started for direct-open recovery", PackageMigration.handoffStarted(app))

        // A wrong digest is rejected and leaves the prepared handoff intact.
        assertThrows(IllegalArgumentException::class.java) { provider.call("complete", "wrong", null) }
        assertNotNull(PackageMigration.pending(app))
        assertTrue(PackageMigration.backupFile(app).exists())

        // The exact digest completes the handover: secret is consumed, delivered is recorded.
        provider.call("complete", "digest-value", null)
        assertNull(PackageMigration.pending(app))
        assertFalse(PackageMigration.handoffStarted(app))
        assertTrue(PackageMigration.preferences(app).getBoolean("delivered", false))
        assertFalse(PackageMigration.backupFile(app).exists())
        // A repeated acknowledgement stays harmless, while the handoff remains consumed.
        provider.call("complete", "digest-value", null)
        assertNull(provider.call("pending", null, null))
        assertThrows(IllegalArgumentException::class.java) { provider.call("unknown", null, null) }
    }

    @Test fun wrongCallerOrUntrustedSignatureIsDenied() {
        preparePending()
        val oldUid = pm.getApplicationInfo(PackageMigration.OLD, 0).uid
        ShadowBinder.setCallingUid(oldUid)
        assertThrows(IllegalStateException::class.java) { provider.call("pending", null, null) }
        assertThrows(IllegalStateException::class.java) { provider.openFile(PackageMigration.URI, "r") }

        // Right UID but a different signing identity must also be denied.
        shadowOf(pm).installPackage(packageInfo(PackageMigration.NEW, 116, 2, Signature("9999")))
        asNewPackage()
        assertThrows(IllegalStateException::class.java) { provider.call("pending", null, null) }
        // The denied calls did not alter the prepared state.
        assertEquals("secret-value", PackageMigration.pending(app)?.getString("secret"))
    }

    @Test fun openFileServesThePreparedBackupReadOnly() {
        preparePending()
        asNewPackage()
        val descriptor = provider.openFile(PackageMigration.URI, "r")
        try {
            val bytes = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            assertEquals("encrypted backup", String(bytes, Charsets.UTF_8))
        } finally {
            descriptor.close()
        }
        // Write modes are refused even while a prepared handoff exists.
        for (mode in listOf("w", "rw", "wa", "wt")) {
            assertThrows("mode $mode must be refused", IllegalArgumentException::class.java) {
                provider.openFile(PackageMigration.URI, mode)
            }
        }
        // Without a prepared handoff there is nothing to serve, and wrong URIs are refused.
        PackageMigration.preferences(app).edit().remove("digest").commit()
        assertThrows(IllegalStateException::class.java) { provider.openFile(PackageMigration.URI, "r") }
        assertThrows(IllegalArgumentException::class.java) { provider.openFile(Uri.parse("content://elsewhere/x"), "r") }
    }
}
