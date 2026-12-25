package com.purebrowser.migration

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor

/** Only the new app with the same signing identity can read or acknowledge the prepared backup. */
class PackageMigrationProvider : ContentProvider() {
    override fun onCreate() = true

    private fun authorize() {
        val app = requireNotNull(context)
        val peerUid = app.packageManager.getApplicationInfo(PackageMigration.NEW, 0).uid
        check(app.packageName == PackageMigration.OLD && Binder.getCallingUid() == peerUid &&
            PackageMigration.trustedPeer(app, PackageMigration.NEW)) { "Untrusted migration caller" }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        authorize()
        val app = requireNotNull(context)
        return when (method) {
            "pending" -> PackageMigration.pending(app)?.also { item ->
                // Direct launch from the system installer bypasses the bridge's TRANSFER stage;
                // recording the receiver's query ensures reopening the bridge lands in MANUAL if
                // this handoff later fails without acknowledgement.
                PackageMigration.markHandoffStarted(app, item.getString("digest"))
            }
            "complete" -> {
                PackageMigration.complete(app, requireNotNull(arg))
                Bundle.EMPTY
            }
            else -> throw IllegalArgumentException("Unknown migration operation")
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        authorize()
        require(uri == PackageMigration.URI && mode == "r")
        val app = requireNotNull(context)
        check(PackageMigration.pending(app) != null)
        return ParcelFileDescriptor.open(PackageMigration.backupFile(app), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "application/json"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
}
