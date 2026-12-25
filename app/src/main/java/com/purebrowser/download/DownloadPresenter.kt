package com.purebrowser.download

import android.content.Context
import com.purebrowser.R
import kotlinx.coroutines.flow.StateFlow

/**
 * The user-facing half of downloads: what a finished operation turns into on screen, and the one
 * place a page starts a transfer. Keeping it here leaves the Activity to own entry points and
 * routing instead of download phrasing.
 *
 * Results are reported through [notify], the Activity's one feedback channel, instead of a
 * platform toast. A toast here bypassed the app's snackbar styling and could not offer an action;
 * the download sheet already sits above a snackbar host, so a toast was only a second, foreign
 * feedback system on the same screen.
 */
class DownloadPresenter(
    private val context: Context,
    private val handler: DownloadHandler,
    private val opener: DownloadFileOpener,
    private val notify: (String) -> Unit,
) {
    val downloads: StateFlow<List<DownloadItem>> get() = handler.downloads

    fun openFile(id: Long) = opener.open(id)
    fun cancel(id: Long) = handler.cancel(id)
    fun pause(ids: List<Long>) = handler.pause(ids)

    fun retry(ids: List<Long>) {
        if (!handler.retry(ids)) notify(context.getString(R.string.ui_unable_to_retry_this_download))
    }

    suspend fun canUpdateLink(id: Long): Boolean = handler.canUpdateLink(id)

    /** A null error closes the dialog. Failed cookie reads leave the checkpoint available for retry. */
    suspend fun updateLink(id: Long, url: String, privateCookieFor: suspend (String) -> Result<String?>): Int? {
        @androidx.annotation.StringRes
        var error = R.string.download_update_link_invalid
        val restarted = handler.updateLink(id, url) { target ->
            privateCookieFor(target).onFailure { error = R.string.private_cookie_read_failed }
        }
        return if (restarted) null else error
    }

    fun delete(ids: List<Long>, deleteFile: Boolean) {
        handler.delete(ids, deleteFile) { result ->
            when {
                ids.size > 1 -> notifyCleared(result, deleteFile)
                result.failedFileCount > 0 -> notify(
                    context.getString(R.string.ui_unable_to_delete_the_local_file_the_download),
                )
                result.removedCount > 0 && deleteFile -> notify(
                    context.getString(R.string.ui_download_record_and_local_file_deleted),
                )
                result.removedCount > 0 -> notify(context.getString(R.string.ui_download_record_deleted))
            }
        }
    }

    fun clearCompleted(deleteFiles: Boolean) {
        handler.clearCompleted(deleteFiles) { result -> notifyCleared(result, deleteFiles) }
    }

    private fun notifyCleared(result: DownloadDeleteResult, deleteFiles: Boolean) {
        when {
            result.failedFileCount > 0 -> notify(
                context.getString(R.string.downloads_cleared_partial, result.removedCount, result.failedFileCount),
            )
            result.removedCount > 0 && deleteFiles -> notify(
                context.getString(R.string.ui_cleared_records_and_files, result.removedCount),
            )
            result.removedCount > 0 -> notify(
                context.getString(R.string.ui_cleared_records, result.removedCount),
            )
        }
    }
}
