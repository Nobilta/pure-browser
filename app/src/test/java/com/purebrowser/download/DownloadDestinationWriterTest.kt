package com.purebrowser.download

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadDestinationWriterTest {
    @Test fun systemDownloadsUsesTheNameAssignedAtPublication() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val item = Uri.withAppendedPath(collection, "42")
        val directory = File(context.cacheDir, "downloads-provider").apply { mkdirs() }
        val part = File(directory, "part").apply { writeText("completed download bytes") }
        val bytes = File(directory, "saved")
        var pending = true
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/plain"
            override fun insert(uri: Uri, values: ContentValues?): Uri {
                assertEquals(collection, uri)
                assertEquals("report.txt", values?.getAsString(MediaStore.Downloads.DISPLAY_NAME))
                assertEquals(1, values?.getAsInteger(MediaStore.Downloads.IS_PENDING))
                return item
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(bytes,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY)
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
                assertEquals(item, uri)
                assertEquals(0, values?.getAsInteger(MediaStore.Downloads.IS_PENDING))
                pending = false
                return 1
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) =
                MatrixCursor(projection!!).apply {
                    // A pre-existing file is hidden from collection queries. Only publication reveals the collision.
                    if (uri == item && projection.single() == MediaStore.Downloads.DISPLAY_NAME) {
                        addRow(arrayOf(if (pending) "report.txt" else "report (1).txt"))
                    }
                }
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        }
        provider.attachInfo(context, ProviderInfo().apply { authority = MediaStore.AUTHORITY })
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        try {
            val result = DownloadDestinationWriter(context).publish(DownloadSettings(), "report.txt", "text/plain", listOf(part))
            assertEquals(item, result.uri)
            assertEquals("report (1).txt", result.displayName)
            assertEquals(part.readText(), bytes.readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun caseInsensitiveProviderCollisionRetriesWithoutLosingCompletedBytes() = collisionRetries(true)
    @Test fun noRenameProviderCollisionRetriesWithoutLosingCompletedBytes() = collisionRetries(false)

    private fun collisionRetries(renameSupported: Boolean) = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val directory = File(context.cacheDir, "rename-provider").apply { mkdirs() }
        val bytes = File(directory, "temporary")
        val part = File(directory, "part").apply { writeText("completed download bytes") }
        val authority = "rename.test"
        val tree = DocumentsContract.buildTreeDocumentUri(authority, "root")
        val document = DocumentsContract.buildDocumentUriUsingTree(tree, "download")
        val attempts = mutableListOf<String>()
        var storedName = ".purepart.part"
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(bytes,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY)
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) =
                MatrixCursor(projection!!).apply {
                    if (uri.lastPathSegment == "children") addRow(arrayOf("REPORT.TXT"))
                    else addRow(arrayOf<Any>(if (projection[0] == DocumentsContract.Document.COLUMN_FLAGS)
                        (if (renameSupported) DocumentsContract.Document.FLAG_SUPPORTS_RENAME else 0) else storedName))
                }
            override fun call(method: String, arg: String?, extras: Bundle?): Bundle = when (method) {
                "android:createDocument" -> {
                    val name = extras!!.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME)!!
                    if (!name.startsWith(".purepart-")) {
                        attempts += name
                        if (name.equals("REPORT.TXT", ignoreCase = true)) throw java.io.FileNotFoundException("case-insensitive collision")
                        storedName = name
                    }
                    Bundle().apply { putParcelable("uri", document) }
                }
                "android:deleteDocument" -> Bundle()
                "android:renameDocument" -> {
                    val name = extras!!.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME)!!
                    attempts += name
                    if (name.equals("REPORT.TXT", ignoreCase = true)) throw java.io.FileNotFoundException("case-insensitive collision")
                    storedName = name
                    Bundle().apply { putParcelable("uri", document) }
                }
                else -> error(method)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        }
        provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            val result = DownloadDestinationWriter(context).publish(
                DownloadSettings(destinationMode = DownloadDestinationMode.CUSTOM_DIRECTORY, customTreeUri = tree.toString()),
                "report.txt", "text/plain", listOf(part))
            assertEquals(listOf("report.txt", "report (1).txt"), attempts)
            assertEquals("report (1).txt", result.displayName)
            assertFalse(result.temporary)
            assertEquals(part.readText(), bytes.readText())
        } finally {
            context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            directory.deleteRecursively()
        }
    }

    @Test fun deleteDistinguishesConfirmedMissingFromPermissionOrProviderFailure() {
        val context = RuntimeEnvironment.getApplication()
        val authority = "delete-states.test"
        var mode = "missing-empty"
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = when (mode) {
                "missing-empty" -> 0
                "missing-fnfe" -> throw java.io.FileNotFoundException("gone")
                "permission" -> throw SecurityException("revoked")
                "unavailable-null" -> 0
                "unavailable-error" -> throw IllegalStateException("provider down")
                "still-exists" -> 0
                else -> 1
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) =
                when (mode) {
                    "missing-empty" -> MatrixCursor(projection ?: arrayOf("_id"))
                    "unavailable-null" -> null
                    "still-exists" -> MatrixCursor(projection ?: arrayOf("_id")).apply { addRow(arrayOf(1)) }
                    else -> null
                }
        }
        provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val writer = DownloadDestinationWriter(context)
        val target = "content://$authority/item/1"

        mode = "missing-empty"
        assertTrue("confirmed missing via empty cursor must succeed", writer.delete(target))
        mode = "missing-fnfe"
        assertTrue("confirmed missing via FileNotFoundException must succeed", writer.delete(target))
        mode = "permission"
        assertFalse("lost permission must report failure", writer.delete(target))
        mode = "unavailable-null"
        assertFalse("provider returning null query must not be treated as deleted", writer.delete(target))
        mode = "unavailable-error"
        assertFalse("provider exception must report failure", writer.delete(target))
        mode = "still-exists"
        assertFalse("row still present must report failure", writer.delete(target))
    }
}
