package com.purebrowser.ui.library

import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.purebrowser.data.Bookmark
import com.purebrowser.data.cancellableQuery
import com.purebrowser.data.BookmarkFolder
import com.purebrowser.data.BookmarkFolders
import com.purebrowser.data.BookmarkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Folder navigation and mutations have one owner, independent of Activity callbacks. */
class BookmarkLibrary(private val scope: CoroutineScope, private val repository: BookmarkManager,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onDuplicate: (() -> Unit)? = null, private val onFailure: () -> Unit) {
    var folderId by mutableLongStateOf(0L)
        private set
    var folders by mutableStateOf<List<BookmarkFolder>>(emptyList())
        private set
    var busy by mutableStateOf(false)
        private set
    private val pager = LibraryPager(scope, Bookmark::id, ioDispatcher) { query, limit, offset ->
        if (query.isBlank()) repository.getFolderBookmarks(folderId, limit, offset)
        else cancellableQuery { repository.searchBookmarks(query, limit, offset, it) }
    }
    val entries get() = pager.entries
    val query get() = pager.query
    val loading get() = pager.loading
    val hasMore get() = pager.hasMore
    val error get() = pager.error
    val path get() = runCatching { BookmarkFolders.path(folderId, folders) }.getOrDefault(emptyList())
    private var folderGeneration = 0L
    private var foldersLoaded = false
    private var refreshPending = false
    private companion object { const val PAGE_SIZE = 50 }

    // Typing a search only needs the folder list for path labels, which is loaded once when the
    // sheet opens. Refreshing the whole folder table on every keystroke was the expensive part.
    fun search(value: String) { if (!busy) { pager.search(value); ensureFolders() } }
    fun refresh() {
        if (busy) {
            refreshPending = true
            return
        }
        pager.refresh()
        readFolders()
    }
    fun loadMore() { if (!busy) pager.loadMore() }
    fun openFolder(id: Long) { if (!busy) { folderId = id; search("") } }

    private fun ensureFolders() { if (!foldersLoaded) readFolders() }

    private fun readFolders() {
        val generation = ++folderGeneration
        scope.launch {
            try {
                val snapshot = withContext(ioDispatcher) { repository.getFolders() }
                if (generation == folderGeneration) {
                    folders = snapshot
                    foldersLoaded = true
                    if (folderId != 0L && snapshot.none { it.id == folderId }) {
                        folderId = 0L
                        pager.search("")
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { onFailure() }
        }
    }

    fun mutate(action: BookmarkManager.() -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(ioDispatcher) { repository.action() }
                refreshAndWait()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: android.database.sqlite.SQLiteConstraintException) { (onDuplicate ?: onFailure)() }
            catch (_: Exception) { onFailure() }
            finally {
                // A refresh requested while the write was in flight must still be published
                // when the write fails. Otherwise the failed mutation leaves the visible page
                // on the old snapshot until the next user action.
                if (refreshPending) {
                    try { refreshAndWait() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { onFailure() }
                }
                busy = false
            }
        }
    }

    /**
     * Reloads folders and the current page and returns only once the refreshed results are
     * published, so rapid taps after a mutation cannot overlap it against the old page.
     * Any refresh requested while busy is coalesced into another pass before releasing [busy].
     */
    private suspend fun refreshAndWait() {
        do {
            refreshPending = false
            val generation = ++folderGeneration
            val directory = folderId
            val activeQuery = pager.query
            val count = entries.size.coerceAtLeast(PAGE_SIZE)
            val (snapshot, page) = withContext(ioDispatcher) {
                val folders = repository.getFolders()
                val rows = pager.readWindow(activeQuery, count + 1, 0)
                folders to rows
            }
            if (generation != folderGeneration) continue
            folders = snapshot
            foldersLoaded = true
            if (directory != 0L && snapshot.none { it.id == directory }) {
                // The folder was removed (possibly by a restore): return to the root directory.
                folderId = 0L
                val rows = withContext(ioDispatcher) { repository.getFolderBookmarks(0L, count + 1) }
                if (generation == folderGeneration) {
                    pager.replaceLoaded(rows.take(count), rows.size > count, query = "")
                }
            } else if (folderId == directory && pager.query == activeQuery) {
                pager.replaceLoaded(page.take(count), page.size > count)
            }
        } while (refreshPending)
    }

    fun moveRelative(id: Long, folder: Boolean, anchorId: Long, after: Boolean) {
        if (busy || query.isNotBlank()) return
        busy = true
        ++folderGeneration
        pager.pauseLoading()
        val directory = folderId
        scope.launch {
            try {
                withContext(ioDispatcher) { repository.moveRelative(id, folder, directory, anchorId, after) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { onFailure() }
            finally {
                try {
                    refreshAndWait()
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { onFailure() }
                finally { busy = false }
            }
        }
    }
}
