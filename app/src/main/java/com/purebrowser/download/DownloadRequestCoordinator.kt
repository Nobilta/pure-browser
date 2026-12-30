package com.purebrowser.download

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Per-document download confirmation and abuse limits. Only the selected tab publishes
 * UI state; switching back restores that document's budget. Main-frame navigation or
 * closing a tab drops its requests and credentials. Nothing here is persisted; the
 * session ViewModel only retains it across Activity recreation.
 * Call on the UI thread, like WebView's download/navigation callbacks.
 */
class DownloadRequestCoordinator(
    private val handler: DownloadHandler,
    private val afterMetadataLoaded: (() -> Unit) -> Unit = handler::afterMetadataLoaded,
) {
    data class Request(
        val url: String,
        val filename: String,
        val mimeType: String?,
        val userAgent: String?,
        val contentDisposition: String?,
        val referer: String?,
        val isPrivate: Boolean,
        val cookieHeader: String?,
        val sourceOrigin: String?,
        val contentLength: Long? = null,
        /**
         * Set when the page built the file in memory; see [PageFileDownload].
         *
         * Such a request is decided against the page's own address rather than the placeholder one it
         * carries, so the download engine never sees it.
         */
        val pageFile: PageFileOffer? = null,
        val response: DownloadResponse? = null,
        /** App-owned captured bytes, retained with their confirmation across recreation. */
        val pageFileSource: PageFileSource? = null,
    ) {
        val identity: String
            get() = pageFile?.let { DownloadValidation.PAGE_FILE_PREFIX + it.url } ?: url.substringBefore('#')
    }

    data class Confirmation(val request: Request, val isNewCopy: Boolean,
        val directory: DownloadHandler.DirectorySelection,
        /** A task for this identity is unfinished; confirming starts another copy of it. */
        val isDuplicate: Boolean = false,
        /** The last manual handoff from this confirmation failed to launch. */
        val externalUnavailable: Boolean = false)
    sealed class SubmitResult {
        data class Confirm(val request: Request) : SubmitResult()
        /** A direct user action gets local feedback, never automatic sheet navigation. */
        data object ConfirmationBusy : SubmitResult()
        data object Suppressed : SubmitResult()
        data class Intercepted(val count: Int, val firstNotice: Boolean, val awaitingConfirmation: Boolean) : SubmitResult()
    }

    private class Document {
        var pending: Confirmation? = null
        var preparing: Request? = null
        // Bounded by the same implicit budget. Never retain a handed-off request or its cookies.
        val externalHandoffs = mutableMapOf<Pair<String, String>, Long>()
        val request get() = pending?.request ?: preparing
        var intercepted = 0
        var budget = MAX_IMPLICIT_DIALOGS
        var noticed = false
        fun close() {
            request?.response?.close()
            request?.pageFileSource?.cancel()
            pending?.directory?.close()
            preparing = null
            pending = null
        }
    }
    private val documents = mutableMapOf<String, Document>()
    // The Android result has no link identity. Keep one chooser until it returns, even across navigation.
    private var chooserOpen = false
    private var foreground = 0L
    private val cancelledOrigins = linkedSetOf<String>()
    private var tabId = "initial"
    private val document: Document get() = documents.getOrPut(tabId) { Document() }
    private val _pending = MutableStateFlow<Confirmation?>(null)
    val pending: StateFlow<Confirmation?> = _pending.asStateFlow()

    fun selectTab(id: String) { tabId = id; publish() }
    fun startDocument(id: String) {
        discardDocument(id)
        if (id == tabId) publish()
    }
    fun retainTabs(ids: Set<String>) {
        documents.keys.filterNot { it in ids }.forEach(::discardDocument)
        if (tabId in ids) publish() else { _pending.value = null }
    }
    fun resetTransientState() {
        documents.values.forEach(Document::close)
        documents.clear()
        cancelledOrigins.clear()
        publish()
    }
    private fun discardDocument(id: String) {
        val removed = documents.remove(id) ?: return
        removed.close()
    }
    private fun publish() {
        _pending.value = document.pending
    }

    fun submit(request: Request): SubmitResult = submitOwned(request, explicit = false)

    /** Long-press actions bypass page suppression/budgets, but still require confirmation. */
    fun submitFromUser(request: Request): SubmitResult = submitOwned(request, explicit = true)

    private class ExternalHandoff(val chooser: Boolean, val recipient: String, val canLaunch: () -> Boolean, val launch: (Request) -> Boolean)

    /** Use the same pending slot, duplicate check, and implicit budget as a built-in download. */
    fun submitDirectExternal(
        request: Request, chooser: Boolean = false, recipient: String = "", canLaunch: () -> Boolean = { true }, launch: (Request) -> Boolean,
    ): SubmitResult = submitOwned(request, explicit = false, external = ExternalHandoff(chooser, recipient, canLaunch, launch))

    fun onChooserReturned() {
        chooserOpen = false
    }

    fun onBrowserResumed() {
        foreground++
    }

    /**
     * Keep the original response, confirmation and its one-off
     * directory grant until the receiver accepts the handoff, so a failed launch preserves edits.
     */
    internal fun launchPendingExternally(request: Request, filename: String, launch: () -> Boolean): Boolean {
        val state = document
        val confirmation = state.pending?.takeIf { it.request === request } ?: return false
        val launched = launch()
        if (launched) {
            state.close()
            request.sourceOrigin?.let(cancelledOrigins::remove)
        } else if (!confirmation.externalUnavailable || request.filename != filename) {
            // StateFlow retains the old reference for equal values. Keep the same request
            // in the document too, so another retry passes the ownership check above.
            state.pending = confirmation.copy(
                request = request.copy(filename = filename),
                externalUnavailable = true,
            )
        }
        publish()
        return launched
    }

    private fun submitOwned(
        request: Request,
        explicit: Boolean,
        external: ExternalHandoff? = null,
    ): SubmitResult {
        request.response?.let(handler::prepareResponse)
        val result = submit(request, explicit, external)
        if (result !is SubmitResult.Confirm) {
            request.response?.close()
            request.pageFileSource?.cancel()
        }
        return result
    }

    private fun submit(request: Request, explicit: Boolean, external: ExternalHandoff?): SubmitResult {
        val state = document
        val identity = request.identity
        if (external?.chooser == true && chooserOpen) return SubmitResult.Suppressed
        // A specific app does not report whether it kept the download. Collapse callbacks until
        // we return, then offer a confirmation for repeats without auto-launching it again.
        val handedOff = if (external != null && !external.chooser)
            state.externalHandoffs[identity to external.recipient] else null
        if (handedOff == foreground) return SubmitResult.Suppressed
        if (state.request?.let { it.identity == identity && it.isPrivate == request.isPrivate } == true) {
            return SubmitResult.Suppressed
        }
        if (state.request != null) {
            if (explicit) return SubmitResult.ConfirmationBusy
            return interceptNotice(awaitingConfirmation = true)
        }
        if (!explicit && state.budget <= 0) return interceptNotice(awaitingConfirmation = false)
        if (!explicit) state.budget--
        state.preparing = request
        afterMetadataLoaded {
            if (state.preparing === request) prepareConfirmation(state, request, external.takeIf { handedOff == null })
        }
        return SubmitResult.Confirm(request)
    }

    private fun prepareConfirmation(state: Document, request: Request, external: ExternalHandoff?) {
        val existing = handler.existingTaskFor(request.identity, request.isPrivate)
        // A newer completed record can coexist with an unfinished copy.
        val completed = existing?.second == DownloadStatus.COMPLETED
        val duplicate = if (completed) {
            handler.existingTaskFor(request.identity, request.isPrivate, includeCompleted = false) != null
        } else existing != null
        // If the page or Activity lost the foreground while metadata loaded, retain its confirmation.
        if (external != null && existing == null && state === documents[tabId] &&
            !(external.chooser && chooserOpen) && external.canLaunch()) {
            var launched = false
            if (external.chooser) chooserOpen = true
            try {
                launched = external.launch(request)
                if (launched) {
                    if (!external.chooser) state.externalHandoffs[request.identity to external.recipient] = foreground
                    request.sourceOrigin?.let(cancelledOrigins::remove)
                }
            } finally {
                if (external.chooser && !launched) chooserOpen = false
                state.close()
            }
            return
        }
        state.preparing = null
        state.pending = Confirmation(request, isNewCopy = completed && !duplicate,
            directory = handler.directorySelection(), isDuplicate = duplicate)
        if (state === documents[tabId]) publish()
    }

    fun confirmPending(retryResponse: Boolean = false, filename: String? = null, destination: DownloadDestination? = null): DownloadHandler.EnqueueOutcome {
        val state = document
        val confirmation = state.pending ?: return DownloadHandler.EnqueueOutcome.Rejected
        val request = confirmation.request
        val outcome = handler.enqueueOrGetExisting(
            request.url, request.userAgent, request.contentDisposition, request.mimeType,
            referer = request.referer, isPrivate = request.isPrivate, cookieHeader = request.cookieHeader,
            newCopy = confirmation.isNewCopy, parallel = confirmation.isDuplicate, pageFile = request.pageFile, response = request.response,
            retryResponse = retryResponse && request.response?.unavailable?.value != null,
            filename = filename, destination = destination,
        )
        if (outcome != DownloadHandler.EnqueueOutcome.Rejected) {
            if (outcome is DownloadHandler.EnqueueOutcome.Existing) {
                request.response?.close()
                request.pageFileSource?.cancel()
            }
            state.pending?.directory?.close()
            state.pending = null
            request.sourceOrigin?.let(cancelledOrigins::remove)
            publish()
        }
        return outcome
    }

    /**
     * Cancelling means "not this time"; only the origin's cancel history remembers it.
     *
     * Returns the origin whose second consecutive cancel this is, so the caller can ask whether to
     * stop asking about that website. Every request counts: an explicit action and a duplicate
     * prompt ask it exactly as a page-initiated one does.
     */
    fun rejectPending(): String? {
        val state = document
        val request = state.request ?: return null
        state.close()
        publish()
        val origin = request.sourceOrigin ?: return null
        if (origin in cancelledOrigins) return origin
        cancelledOrigins.add(origin)
        if (cancelledOrigins.size > MAX_REMEMBERED_ORIGINS) cancelledOrigins.remove(cancelledOrigins.first())
        return null
    }

    /** Drops the origin's cancel history, so the next single cancel does not ask again. */
    fun forgetCancelledOrigin(origin: String) {
        cancelledOrigins.remove(origin)
    }

    private fun interceptNotice(awaitingConfirmation: Boolean): SubmitResult.Intercepted {
        val state = document
        state.intercepted++
        val first = !state.noticed
        state.noticed = true
        return SubmitResult.Intercepted(state.intercepted, first, awaitingConfirmation)
    }

    companion object {
        private const val MAX_IMPLICIT_DIALOGS = 3
        private const val MAX_REMEMBERED_ORIGINS = 32
    }
}
