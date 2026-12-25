package com.purebrowser.backup

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.runtime.State
import com.purebrowser.R
import com.purebrowser.App
import com.purebrowser.download.closeAndAwait
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.robolectric.RuntimeEnvironment
import com.purebrowser.password.PasswordAccess
import com.purebrowser.password.PasswordStore
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class SettingsDocumentsTestActivity : ComponentActivity() {
    lateinit var documents: SettingsDocuments
    var throwPickerNotFound = false
    override fun onStop() {
        if (!isChangingConfigurations) documents.clearSensitiveState()
        super.onStop()
    }
    @Suppress("OVERRIDE_DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        if (throwPickerNotFound) throw android.content.ActivityNotFoundException("no document picker")
        super.startActivityForResult(intent, requestCode, options)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsDocumentsTest {

    private val completePlaintext = """
        {
          "format":"pure-browser-settings","schemaVersion":3,"appVersion":"1.0","exportedAt":"2026-09-20T00:00:00Z",
          "settings":{
            "browser":{"theme":"DARK"},
            "home":{"mode":"NAVIGATION"},
            "search":{"currentEngineId":"google","customEngines":[],
                      "currentImageEngineId":"bing","customImageEngines":[]},
            "downloads":{"threadCount":3},
            "filtering":{"enabled":false,"autoUpdate":false},
            "sites":[]
          },
          "migration":{
            "library":{"bookmark_folders":[],"bookmarks":[],"history":[]},
            "shortcuts":[],"scripts":[],
            "reader":{"size":18,"lineHeight":1.75,"paper":"SYSTEM"},
            "translation":{"provider":"MYMEMORY","target":"en","source":"auto","pageMode":"REPLACE",
                "azureKey":"","azureRegion":"","deeplKey":"","libreEndpoint":"","libreKey":""},
            "tabs":{"tabs":[],"current":-1},
            "downloads":[],
            "hints":{"welcome_seen":false,"translation_seen":false,"video_seen":false},
            "language":"",
            "filterPayloads":{}
          },
          "passwords":{"enabled":true,"excluded":[],"entries":[]}
        }
    """.trimIndent()
    @Test fun leavingTheWindowDiscardsAnImportStillBeingRead() = cancelledImport()
    @Test fun aFailedReadAfterLeavingTheWindowDoesNotShowAnError() = cancelledImport(readFails = true)
    @Test fun leavingBeforeTheReadStartsDoesNotBlockTheNextImport() = cancelledImport(startReading = false)

    private fun cancelledImport(startReading: Boolean = true, readFails: Boolean = false) = runTest {
        val controller = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create()
        val activity = controller.get()
        val messages = mutableListOf<String>()
        activity.documents = SettingsDocuments(activity, this, { Bundle() }, messages::add,
            PasswordAccess(activity, this, PasswordStore(activity), messages::add))
        controller.start().resume().visible()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val input = File.createTempFile("pending-backup", ".json", activity.cacheDir).apply {
            writeText("""{"format":"${EncryptedBackup.FORMAT}","version":1}""")
        }
        val provider = object : ContentProvider() {
            var firstRead = true
            override fun onCreate() = true
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (firstRead) {
                    firstRead = false
                    if (readFails) throw java.io.FileNotFoundException("Provider became unavailable")
                }
                return ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun getType(uri: Uri) = "application/json"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        }
        provider.attachInfo(activity, ProviderInfo().apply { authority = "backup.pending.test" })
        ShadowContentResolver.registerProviderInternal("backup.pending.test", provider)
        fun importFile() {
            activity.documents.importFile()
            val request = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("Import must be available again", request)
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
                Intent().setData(Uri.parse("content://backup.pending.test/backup"))))
        }
        @Suppress("UNCHECKED_CAST")
        fun pendingInput() = (SettingsDocuments::class.java.getDeclaredField("encryptedInput\$delegate")
            .apply { isAccessible = true }.get(activity.documents) as State<*>).value
        try {
            importFile()
            if (startReading) {
                runCurrent()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
            }
            controller.pause().stop()
            release.countDown()
            coroutineContext.job.children.toList().joinAll()
            assertNull("A late file read must not reopen the password dialog after onStop", pendingInput())
            assertTrue(messages.isEmpty())

            controller.start().resume()
            importFile()
            coroutineContext.job.children.toList().joinAll()
            assertNotNull("A new foreground import must still open its password dialog", pendingInput())
            assertTrue(messages.isEmpty())
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
            input.delete()
        }
    }
    @Test @Config(application = App::class) fun plaintextFormatFourWithMissingPasswordsIsRejectedBeforePreview() = runTest {
        val app = RuntimeEnvironment.getApplication() as App
        val controller = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create()
        val activity = controller.get()
        val messages = mutableListOf<String>()
        activity.documents = SettingsDocuments(activity, this, { Bundle() }, messages::add,
            PasswordAccess(activity, this, PasswordStore(activity), messages::add))
        controller.start().resume().visible()
        val root = JSONObject(completePlaintext).put("schemaVersion", 4)
            .put("missingGroups", JSONArray(listOf("passwords")))
        root.remove("passwords")
        val input = File.createTempFile("plaintext-partial", ".json", activity.cacheDir)
        input.writeText(root.toString())
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
            override fun getType(uri: Uri) = "application/json"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        }
        provider.attachInfo(activity, ProviderInfo().apply { authority = "backup.partial.test" })
        ShadowContentResolver.registerProviderInternal("backup.partial.test", provider)
        val uri = Uri.parse("content://backup.partial.test/partial")
        // With the guard removed this legitimate partial would pass preview(), so the
        // assertions below truly prove the plaintext-schema-4 rejection.
        val duplicate = withContext(Dispatchers.IO) {
            SettingsBackupCodec.decode { requireNotNull(activity.contentResolver.openInputStream(uri)) }
        }
        assertTrue("search" in app.settingsTransfer.preview(duplicate).groups)
        try {
            activity.documents.importFile()
            val request = shadowOf(activity).nextStartedActivityForResult
            assertNotNull(request)
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
                Intent().setData(uri)))
            coroutineContext.job.children.toList().joinAll()
            assertTrue(messages.contains(activity.getString(R.string.settings_import_invalid)))
            @Suppress("UNCHECKED_CAST")
            val candidate = (SettingsDocuments::class.java.getDeclaredField("candidate\$delegate")
                .apply { isAccessible = true }.get(activity.documents) as State<*>).value
            assertNull("plaintext partial must not reach the replace preview", candidate)
        } finally {
            controller.pause().stop().destroy()
            input.delete()
            app.downloadHandler.closeAndAwait()
            app.filterController.close()
            app.bookmarks.close()
            app.history.close()
        }
    }

}
