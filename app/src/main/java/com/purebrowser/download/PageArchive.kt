package com.purebrowser.download

import android.webkit.WebView
import androidx.core.net.toUri
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.purebrowser.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/** Native MHTML capture feeds the same confirmation, destination and records as page downloads. */
internal class PageArchiveSaver(
    private val activity: ComponentActivity,
    private val requests: DownloadRequestCoordinator,
    private val message: (String) -> Unit,
    private val submitted: (DownloadRequestCoordinator.SubmitResult) -> Unit,
) {
    private var saving = false

    fun save(view: WebView, title: String, isPrivate: Boolean, isCurrent: () -> Boolean) {
        if (saving) return
        saving = true
        val url = view.url.orEmpty()
        val name = FilenameParser.sanitize(title.ifBlank { url.toUri().host.orEmpty() }.ifBlank { "page" } + ".mht")
        message(activity.getString(R.string.page_archive_preparing))
        activity.lifecycleScope.launch {
            var file: File? = null
            var source: ArchiveFileSource? = null
            try {
                val temporary = withContext(Dispatchers.IO) {
                    val directory = if (isPrivate) com.purebrowser.core.WebCaptureCache.privateDirectory(activity)
                        else com.purebrowser.core.WebCaptureCache.directory(activity)
                    File.createTempFile("page-", ".mhtml", directory).also { file = it }
                }
                if (!isCurrent()) return@launch
                val saved = kotlinx.coroutines.suspendCancellableCoroutine<String?> { continuation ->
                    val listener = object : android.view.View.OnAttachStateChangeListener {
                        override fun onViewAttachedToWindow(v: android.view.View) = Unit
                        override fun onViewDetachedFromWindow(v: android.view.View) { continuation.cancel() }
                    }
                    view.addOnAttachStateChangeListener(listener)
                    continuation.invokeOnCancellation { view.post { view.removeOnAttachStateChangeListener(listener) } }
                    try {
                        view.saveWebArchive(temporary.absolutePath, false) { path ->
                            view.removeOnAttachStateChangeListener(listener)
                            if (continuation.isActive) continuation.resumeWith(Result.success(path))
                            else activity.lifecycleScope.launch(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { temporary.delete() }
                        }
                    } catch (error: RuntimeException) {
                        view.removeOnAttachStateChangeListener(listener)
                        throw error
                    }
                }
                if (!isCurrent()) return@launch
                if (saved == null) throw java.io.IOException("Archive capture failed")
                val size = withContext(Dispatchers.IO) {
                    val size = temporary.length()
                    if (size == 0L) throw java.io.IOException("Empty archive")
                    if (isPrivate) {
                        val shared = File(com.purebrowser.core.WebCaptureCache.shareDirectory(activity), temporary.name)
                        if (!temporary.renameTo(shared)) throw java.io.IOException("Could not retain archive")
                        file = shared
                    }
                    size
                }
                if (!isCurrent()) return@launch
                val archive = ArchiveFileSource(requireNotNull(file)).also { source = it }
                val offer = PageFileOffer(temporary.name, url, MIME, size, name)
                val result = requests.submitFromUser(DownloadRequestCoordinator.Request(
                    url = DownloadValidation.PAGE_FILE_PREFIX + offer.url, filename = name, mimeType = MIME,
                    userAgent = null, contentDisposition = null, referer = url, isPrivate = isPrivate,
                    cookieHeader = null, sourceOrigin = com.purebrowser.site.SiteOrigin.of(url),
                    contentLength = size, pageFile = offer, pageFileSource = archive,
                ))
                file = null; source = null // The download coordinator now owns these bytes.
                submitted(result)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message(activity.getString(R.string.page_archive_failed))
            } finally {
                saving = false
                source?.cancel()
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { file?.delete() }
            }
        }
    }

    companion object { const val MIME = "multipart/related" }
}

/** One bounded slice in flight; IO and deletion stay off WebView's callback thread. */
internal class ArchiveFileSource(private val file: File) : PageFileSource {
    private val scope = CoroutineScope(Dispatchers.IO.limitedParallelism(1))
    @Volatile private var active = false
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var failure: String? = null
    private var taskId = 0L
    private var length = 0L
    private var sink: PageFileSink? = null
    private var input: InputStream? = null
    private var offset = 0L
    private var pending = false

    @Synchronized override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean {
        if (closed.get() || active) return false
        taskId = id; length = size; this.sink = sink; active = true
        return true
    }

    @Synchronized override fun requestNext(id: Long, written: Long): Boolean {
        if (!isTransferring(id) || pending || written != offset) return false
        if (written >= length) { cancel(); return false }
        pending = true
        scope.launch {
            if (closed.get()) return@launch
            try {
                val stream = input ?: file.inputStream().also { input = it }
                val bytes = ByteArray(minOf(128 * 1024L, length - written).toInt())
                val count = stream.read(bytes)
                if (count < 0) { failure = "read"; this@ArchiveFileSource.cancel() }
                else {
                    synchronized(this@ArchiveFileSource) { offset += count; pending = false }
                    sink?.write(if (count == bytes.size) bytes else bytes.copyOf(count))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { failure = "read"; this@ArchiveFileSource.cancel() }
        }
        return true
    }

    override fun isTransferring(id: Long) = active && taskId == id
    override fun failureReason(id: Long): String? = failure.takeIf { taskId == id }
    @Synchronized override fun cancel(id: Long) { if (taskId == id) cancel() }
    @Synchronized override fun cancel() {
        if (!closed.compareAndSet(false, true)) return
        active = false
        scope.launch {
            try { input?.close() } finally { file.delete(); scope.cancel() }
        }
    }
}
