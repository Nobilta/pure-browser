package com.purebrowser.translate

import android.content.Context
import android.os.SystemClock
import android.view.ActionMode
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.purebrowser.R
import com.purebrowser.core.UrlUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns translation jobs, tab snapshots and UI state for one browser window. */
internal class TranslationController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: Host,
    private val settingsDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val translate: suspend (TranslationSettings, List<String>) -> List<String> = { settings, texts ->
        TranslationClient(settings).translateAll(texts, settings.targetLanguage)
    },
) {
    interface Host {
        val view: WebView?
        val url: String
        val documentEpoch: Long
        val ownerTabId: String?
        val selectedTabId: String?
        val panelVisible: Boolean
        fun message(text: String)
        fun documentAvailable(view: WebView): () -> Boolean {
            val epoch = documentEpoch
            return { this.view === view && documentEpoch == epoch }
        }
    }

    private val settingsRepository = TranslationSettingsRepository(context)
    var settings by mutableStateOf(TranslationSettings())
        private set
    var keyStorageError by mutableStateOf(false)
        private set
    var settingsReady by mutableStateOf(false)
        private set
    private val settingsMutex = Mutex()
    private var settingsLoadJob: Job
    private var settingsSaveJob: Job? = null
    private val pageTranslator = PageTranslator(context)
    var busy by mutableStateOf(false)
        private set
    var progress by mutableIntStateOf(0)
        private set
    var pageTranslated by mutableStateOf(false)
        private set
    var sessionActive by mutableStateOf(false)
        private set
    var complete by mutableStateOf(false)
        private set
    var closing by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set
    var selectionOriginal by mutableStateOf<String?>(null)
        private set
    var selectionTranslated by mutableStateOf<String?>(null)
        private set
    var selectionBusy by mutableStateOf(false)
        private set
    var selectionError by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null
    private var scrollJob: Job? = null
    private var pollJob: Job? = null
    private var generationId = 0
    // One configuration per page session, retained with its tab while global defaults change.
    var appliedSettings by mutableStateOf<TranslationSettings?>(null)
        private set
    private val appliedMode get() = appliedSettings?.pageMode
    val pageActive get() = sessionActive || pageTranslated || hasPending
    val canResume: Boolean
        get() = pageTranslated && !sessionActive && !complete && !busy && !closing && appliedSettings != null
    private var pending = linkedMapOf<Int, TranslationPageItem>()
    var hasPending by mutableStateOf(false)
        private set
    private var totalChars = 0
    private var doneChars = 0
    private var scrollPending = false
    private var retryAt = 0L
    private var replaceBatchFailures = 0
    private var errorReported = false
    private var truncationReported = false
    private var replaceRescanNeeded = false

    init {
        settingsLoadJob = launchSettingsOperation(loading = true, settingsRepository::load)
    }

    private data class TranslationTabSnapshot(
        val url: String,
        val settings: TranslationSettings,
        val pageTranslated: Boolean,
        val sessionActive: Boolean,
        val complete: Boolean,
        val pending: LinkedHashMap<Int, TranslationPageItem>,
        val totalChars: Int,
        val doneChars: Int,
        val progress: Int,
        val truncationReported: Boolean,
        val errorMessage: String? = null,
    )
    private val tabSnapshots = mutableMapOf<String, TranslationTabSnapshot>()
    private var selectionJob: Job? = null
    private var selectionCaptureJob: Job? = null
    private var stateJob: Job? = null

    private fun saveForTab(tabId: String) {
        val settings = appliedSettings ?: return
        if (!sessionActive && !pageTranslated && pending.isEmpty()) return
        tabSnapshots[tabId] = TranslationTabSnapshot(
            url = host.url,
            settings = settings,
            pageTranslated = pageTranslated,
            sessionActive = sessionActive,
            complete = complete,
            pending = LinkedHashMap(pending),
            totalChars = totalChars,
            doneChars = doneChars,
            progress = progress,
            truncationReported = truncationReported,
            errorMessage = errorMessage,
        )
    }

    private fun startComparisonResume(view: WebView, tabId: String) {
        if (host.ownerTabId != tabId || host.selectedTabId != tabId) return
        job?.cancel()
        scrollJob?.cancel()
        generationId++
        val generation = generationId
        val pageGeneration = host.documentEpoch
        sessionActive = true
        complete = false
        busy = true
        hasPending = true
        closing = false
        job = scope.launch {
            try {
                runComparisonTranslationLoop(view, pageGeneration, generation)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                busy = false
                sessionActive = false
                complete = false
                hasPending = true
                reportPageTranslationError(error)
            } finally {
                if (generationId == generation) busy = false
            }
        }
    }

    private fun restoreTranslationSnapshot(view: WebView, tabId: String, snapshot: TranslationTabSnapshot) {
        pending.clear()
        pending.putAll(snapshot.pending)
        totalChars = snapshot.totalChars
        doneChars = snapshot.doneChars
        progress = snapshot.progress
        pageTranslated = snapshot.pageTranslated
        sessionActive = snapshot.sessionActive
        complete = snapshot.complete
        hasPending = snapshot.pending.isNotEmpty() || !snapshot.complete
        appliedSettings = snapshot.settings
        closing = false
        errorMessage = snapshot.errorMessage
        truncationReported = snapshot.truncationReported
        busy = false
        if (sessionActive) {
            val knownIds = pending.keys.joinToString(",")
            view.evaluateJavascript("window.__pureTranslateResume?.([$knownIds])", null)
        }
        when {
            snapshot.settings.pageMode == TranslationPageMode.COMPARE && snapshot.sessionActive ->
                startComparisonResume(view, tabId)
            snapshot.settings.pageMode == TranslationPageMode.REPLACE && snapshot.sessionActive -> {
                sessionActive = true
                startReplacePolling(view, host.documentEpoch, generationId)
                if (pending.isNotEmpty()) startVisibleTranslationJob()
            }
        }
    }

    fun refresh() {
        val view = host.view ?: run {
            pageTranslated = false
            sessionActive = false
            complete = false
            return
        }
        val tabId = host.selectedTabId ?: run {
            pageTranslated = false
            sessionActive = false
            complete = false
            return
        }
        stateJob?.cancel()
        stateJob = scope.launch {
            if (host.view !== view || host.ownerTabId != tabId || host.selectedTabId != tabId ||
                sessionActive
            ) return@launch
            val pageUrl = host.url
            val epoch = host.documentEpoch
            val mode = runCatching { pageTranslator.translatedMode(view) }.getOrNull()
            currentCoroutineContext().ensureActive()
            if (host.view !== view || host.ownerTabId != tabId || host.selectedTabId != tabId ||
                host.url != pageUrl || host.documentEpoch != epoch || sessionActive
            ) return@launch
            val snapshot = tabSnapshots.remove(tabId)
            // Reloaded WebViews no longer own the JS observers saved by the old document.
            if (snapshot != null && snapshot.url == pageUrl && snapshot.settings.pageMode == mode) {
                restoreTranslationSnapshot(view, tabId, snapshot)
                return@launch
            }
            pageTranslated = mode != null
            appliedSettings = mode?.let { settings.copy(pageMode = it) }
            complete = mode != null
        }
    }

    /**
     * WebView owns the selection while ActionMode is alive. Read it before finishing the mode;
     * finishing first clears the DOM selection and the async read then returns an empty string.
     */
    fun translateSelection(mode: ActionMode, capturedView: WebView? = host.view,
        isCurrent: () -> Boolean = { host.view === capturedView }) {
        val view = capturedView ?: run {
            runCatching { mode.finish() }
            return
        }
        if (selectionCaptureJob?.isActive == true) return
        selectionCaptureJob = scope.launch {
            val text = try {
                pageTranslator.selection(view)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isCurrent()) host.message(error.message ?: context.getString(R.string.translate_error, ""))
                return@launch
            } finally {
                runCatching { mode.finish() }
            }
            if (!isCurrent()) return@launch
            startSelection(text)
        }
    }

    /** Starts the result panel from text captured by the native selection action. */
    private fun startSelection(text: String) {
        if (text.isBlank()) {
            host.message(context.getString(R.string.translate_selection_empty))
            return
        }
        selectionJob?.cancel()
        selectionOriginal = text
        selectionTranslated = null
        selectionError = null
        selectionBusy = true
        selectionJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val current = kotlinx.coroutines.currentCoroutineContext()[Job]
            try {
                while (!settingsReady) settingsLoadJob.join()
                val translated = translate(settings, listOf(text)).single()
                if (selectionJob === current) selectionTranslated = translated
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (selectionJob === current) selectionError = error.message ?: context.getString(R.string.translate_error, "")
            } finally {
                if (selectionJob === current) selectionBusy = false
            }
        }
        selectionJob?.start()
    }

    private fun detach() {
        job?.cancel()
        scrollJob?.cancel()
        pollJob?.cancel()
        stateJob?.cancel()
        generationId++
        pending.clear()
        hasPending = false
        scrollPending = false
        busy = false
        progress = 0
        totalChars = 0
        doneChars = 0
        pageTranslated = false
        sessionActive = false
        complete = false
        closing = false
        appliedSettings = null
        errorMessage = null
        retryAt = 0L
        replaceBatchFailures = 0
        errorReported = false
        truncationReported = false
        replaceRescanNeeded = false
    }

    fun translatePage(): Boolean {
        if (busy || pageTranslated || sessionActive) return false
        val view = host.view ?: return false
        if (!UrlUtils.isHttpUrl(host.url)) {
            errorMessage = context.getString(R.string.translate_no_text)
            return false
        }
        val settings = this.settings
        if (!settings.configured) {
            errorMessage = context.getString(R.string.translate_not_configured)
            return false
        }
        detach()
        busy = true
        sessionActive = true
        val mode = settings.pageMode
        appliedSettings = settings
        // The epoch owns the document; pushState can change its URL without replacing it.
        val pageGeneration = host.documentEpoch
        val generation = generationId
        job = scope.launch {
            try {
                if (mode == TranslationPageMode.COMPARE) {
                    val session = pageTranslator.startComparison(view)
                    if (host.view !== view || host.documentEpoch != pageGeneration ||
                        generationId != generation
                    ) return@launch
                    if (session.totalGroups == 0) return@launch reportEmptyPage()
                    totalChars = session.totalCharacters.coerceAtLeast(1)
                    hasPending = true
                    reportTruncation(session.truncated)
                    runComparisonTranslationLoop(view, pageGeneration, generation)
                } else {
                    val page = pageTranslator.collect(view)
                    if (host.view !== view || host.documentEpoch != pageGeneration ||
                        generationId != generation
                    ) return@launch
                    if (page.items.isEmpty()) return@launch reportEmptyPage()
                    totalChars = page.totalCharacters.coerceAtLeast(1)
                    page.items.forEach { pending[it.id] = it }
                    hasPending = pending.isNotEmpty()
                    reportTruncation(page.truncated)
                    startReplacePolling(view, pageGeneration, generation)
                    translateVisiblePageItems(view, pageGeneration, generation, allowFallback = true)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return@launch
                busy = false
                complete = false
                if (mode == TranslationPageMode.REPLACE && pageTranslated) {
                    // The initial viewport pass can contain several batches. A failure after
                    // the first one used to cancel the poll and stop the session, unlike the
                    // same failure from a scroll-triggered batch. Keep the watcher alive and
                    // use the same 2-second backoff.
                    onReplaceBatchFailure()
                } else {
                    pollJob?.cancel()
                    sessionActive = false
                    if (!pageTranslated) {
                        pending.clear()
                        hasPending = false
                        appliedSettings = null
                        closing = true
                        restoreSafely(view, comparison = mode == TranslationPageMode.COMPARE)
                        if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return@launch
                    } else {
                        hasPending = true
                    }
                }
                reportPageTranslationError(error)
            } finally {
                if (generationId == generation) {
                    busy = false
                    if (mode == TranslationPageMode.REPLACE) {
                        updateReplaceSessionComplete()
                        if (!pageTranslated && !hasPending) {
                            sessionActive = false
                            complete = false
                            appliedSettings = null
                        }
                        queueVisibleTranslationAfterBatch()
                    } else if (!pageTranslated && !hasPending) {
                        sessionActive = false
                        complete = false
                        appliedSettings = null
                    }
                }
            }
        }
        return true
    }

    /**
     * Hcfy-style comparison loop. JS owns the IntersectionObserver/MutationObserver and only
     * marks groups ready when they enter the viewport. Native takes those groups serially,
     * applies each batch back into its paragraph, and keeps polling at a low rate once the
     * current page is complete so dynamically inserted content can resume the session.
     */
    private suspend fun runComparisonTranslationLoop(
        view: WebView,
        pageGeneration: Long,
        generation: Int,
    ) {
        val settings = appliedSettings ?: return
        val documentAvailable = host.documentAvailable(view)
        var consecutiveFailures = 0
        var statusFailures = 0
        while (currentCoroutineContext().isActive) {
            if (!sessionActive ||
                host.view !== view ||
                host.documentEpoch != pageGeneration || generationId != generation
            ) break
            var ids: List<Int>? = null
            try {
                val batch = pageTranslator.takeReady(view)
                if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return
                updateComparisonMetrics(batch)
                if (batch.items.isEmpty()) {
                    // An idle observer waiting for scrolling or DOM changes is healthy.
                    consecutiveFailures = 0
                    if (batch.complete && statusFailures > 0) {
                        statusFailures = 0
                        errorMessage = null
                        errorReported = false
                    }
                    busy = false
                    if (batch.complete) delay(800) else delay(180)
                    continue
                }
                ids = batch.items.map { it.id }
                complete = false
                hasPending = true
                busy = true
                val translated = translate(settings, batch.items.map { it.text })
                if (host.view !== view ||
                    host.documentEpoch != pageGeneration || generationId != generation
                ) break
                val appliedCount = pageTranslator.applyComparison(
                    view,
                    batch.items.zip(translated) { item, text -> item.id to text },
                    settings.targetLanguage,
                )
                // The batch is no longer eligible for requeue/rollback once applyComparison returns.
                ids = null
                pageTranslated = pageTranslated || appliedCount > 0
                consecutiveFailures = 0
                busy = false
                errorMessage = null
                errorReported = false
                val status = try {
                    pageTranslator.comparisonStatus(view)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (statusError: Exception) {
                    if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return
                    complete = false
                    progress = progress.coerceAtMost(99)
                    if (++statusFailures >= MAX_CONSECUTIVE_FAILURES) {
                        sessionActive = false
                        hasPending = false
                        reportPageTranslationError(statusError)
                        return
                    }
                    hasPending = true
                    reportPageTranslationError(statusError)
                    delay(800)
                    continue
                }
                if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return
                statusFailures = 0
                errorReported = false
                updateComparisonMetrics(status)
                delay(60)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // The batch has already left JS's ready queue. Put it back before unwinding so a
                // tab switch cannot strand these paragraphs in pending=true forever.
                ids?.let { taken ->
                    withContext(NonCancellable) {
                        if (documentAvailable()) runCatching { pageTranslator.requeueComparison(view, taken) }
                    }
                }
                throw cancelled
            } catch (error: Exception) {
                if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return
                busy = false
                complete = false
                if (pageTranslated) {
                    progress = progress.coerceAtMost(99)
                    if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        // Keep the existing translations and their Restore action available.
                        sessionActive = false
                        hasPending = false
                        reportPageTranslationError(error)
                        return
                    }
                    try {
                        if (documentAvailable()) {
                            // A lost takeReady callback leaves the entire batch unknown to us.
                            if (ids == null) pageTranslator.resumeUnacknowledged(view)
                            else pageTranslator.requeueComparison(view, ids)
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                    }
                    if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return
                    hasPending = true
                    reportPageTranslationError(error)
                    delay(2_000)
                    continue
                }
                restoreSafely(view, comparison = true)
                if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return
                sessionActive = false
                hasPending = false
                appliedSettings = null
                closing = true
                reportPageTranslationError(error)
                return
            }
        }
    }

    private suspend fun restoreSafely(view: WebView, comparison: Boolean) {
        try {
            if (comparison) pageTranslator.restoreComparison(view) else pageTranslator.restore(view)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    private fun reportTruncation(truncated: Boolean) {
        if (!truncated || truncationReported) return
        truncationReported = true
        host.message(context.getString(R.string.translate_truncated))
    }

    private fun updateComparisonMetrics(batch: com.purebrowser.translate.TranslationComparisonBatch) {
        reportTruncation(batch.truncated)
        totalChars = batch.totalCharacters.coerceAtLeast(1)
        doneChars = batch.doneCharacters
        progress = if (batch.totalCharacters > 0) {
            val raw = (batch.doneCharacters * 100 / batch.totalCharacters).coerceIn(0, 100)
            if (!batch.complete) raw.coerceAtMost(99) else raw
        } else 0
        hasPending = !batch.complete
        complete = batch.complete
    }

    private fun updateReplaceSessionComplete() {
        if (sessionActive && appliedMode == TranslationPageMode.REPLACE &&
            pageTranslated && pending.isEmpty() && !replaceRescanNeeded
        ) {
            complete = true
            hasPending = false
            progress = 100
        }
    }

    /**
     * Replacement mode keeps a lightweight rescan alive while a session is active. This covers
     * nested scroll containers and text/style mutations that the old top-level scroll listener
     * could not see; the JS side returns only new or changed text nodes.
     */
    private fun startReplacePolling(
        view: WebView,
        pageGeneration: Long,
        generation: Int,
    ) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var consecutiveFailures = 0
            while (isActive) {
                delay(if (complete) 800 else 350)
                if (!sessionActive ||
                    appliedMode != TranslationPageMode.REPLACE ||
                    generationId != generation ||
                    host.view !== view ||
                    host.documentEpoch != pageGeneration
                ) break
                val updated = try {
                    if (consecutiveFailures > 0 || replaceRescanNeeded) pageTranslator.resumeUnacknowledged(view)
                    pageTranslator.collectNewReplace(view)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // JS can consume the dirty flag, new revisions and removals before the callback
                    // is lost. Finish the in-flight batch before rebuilding the remaining queue.
                    while (job?.isActive == true) job?.join()
                    if (!sessionActive || generationId != generation || host.view !== view ||
                        host.documentEpoch != pageGeneration
                    ) break
                    pending.clear()
                    complete = false
                    progress = progress.coerceAtMost(99)
                    if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        sessionActive = false
                        hasPending = false
                        reportPageTranslationError(error)
                        break
                    }
                    hasPending = true
                    continue
                }
                if (!sessionActive || generationId != generation || host.view !== view ||
                    host.documentEpoch != pageGeneration
                ) break
                consecutiveFailures = 0
                replaceRescanNeeded = false
                reportTruncation(updated.truncated)
                updated.updatePending(pending)
                totalChars = updated.totalCharacters.coerceAtLeast(1)
                hasPending = pending.isNotEmpty()
                if (updated.items.isNotEmpty() || hasPending) {
                    complete = false
                    progress = (doneChars * 100 / totalChars).coerceIn(0, 99)
                }
                val now = SystemClock.uptimeMillis()
                val visible = if (job?.isActive != true && !busy &&
                    pending.isNotEmpty() && now >= retryAt
                ) {
                    runCatching { pageTranslator.visibleIds(view, TranslationPageMode.REPLACE) }
                        .getOrDefault(emptySet())
                } else {
                    emptySet()
                }
                val hasVisiblePending = visible.any { pending.containsKey(it) }
                if (hasVisiblePending) {
                    startVisibleTranslationJob()
                }
                if (pending.isEmpty() && !busy) {
                    updateReplaceSessionComplete()
                    // Keep watching after the last batch: user-opened panels and infinite
                    // scroll can add text later. Only Stop/navigation ends this loop.
                }
            }
        }
    }

    private fun reportEmptyPage() {
        val message = context.getString(R.string.translate_no_text)
        errorMessage = message
        if (!host.panelVisible) host.message(message)
    }

    private fun reportPageTranslationError(error: Exception) {
        val message = error.message ?: ""
        errorMessage = message
        // The sheet is normally dismissed once a page translation starts, so an error must
        // also be visible from the page-level floating control. Retries keep the error text
        // but do not repeat the toast every retry.
        if (!errorReported && !host.panelVisible) {
            host.message(context.getString(R.string.translate_error, message))
        }
        errorReported = true
    }

    /**
     * Translates only the text blocks near the viewport, then returns. Scrolling asks for the
     * next viewport; the whole page is never translated in one blocking pass.
     */
    private suspend fun translateVisiblePageItems(
        view: WebView,
        pageGeneration: Long,
        generation: Int,
        modeOverride: TranslationPageMode? = null,
        allowFallback: Boolean = false,
    ): Int {
        val settings = appliedSettings ?: return 0
        val documentAvailable = host.documentAvailable(view)
        val mode = modeOverride ?: settings.pageMode
        var applied = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (host.view !== view || host.documentEpoch != pageGeneration ||
                generationId != generation
            ) break
            val visible = runCatching { pageTranslator.visibleIds(view, mode) }.getOrDefault(emptySet())
            // A page can start with a full-screen hero and no text inside the prefetch window.
            // Translate a small first batch anyway so the page control appears and a later
            // scroll can continue, instead of leaving the session with no visible work.
            val candidates = if (allowFallback && visible.isEmpty() && applied == 0) {
                pending.values.take(24)
            } else {
                pending.values.filter { it.id in visible }
            }
            val batch = ArrayList<TranslationPageItem>()
            var batchChars = 0
            for (item in candidates) {
                if (batch.isNotEmpty() && (batch.size >= 24 || batchChars + item.text.length > 6000)) break
                batch += item
                batchChars += item.text.length
                if (batch.size >= 24) break
            }
            if (batch.isEmpty()) break
            batch.forEach { pending.remove(it.id) }
            hasPending = pending.isNotEmpty()
            try {
                val translated = translate(settings, batch.map { it.text })
                if (host.view !== view || host.documentEpoch != pageGeneration ||
                    generationId != generation
                ) break
                val pairs = batch.zip(translated) { item, text -> item.id to text }
                val appliedCount = if (mode == TranslationPageMode.COMPARE) {
                    pageTranslator.applyComparison(view, pairs, settings.targetLanguage)
                } else {
                    pageTranslator.apply(
                        view,
                        batch.zip(translated) { item, text -> Triple(item.id, item.version, text) },
                    )
                }
                pageTranslated = pageTranslated || appliedCount > 0
                if (appliedCount > 0) doneChars += batchChars
                progress = if (totalChars > 0) {
                    val raw = (doneChars * 100 / totalChars).coerceIn(0, 100)
                    if (pending.isNotEmpty()) raw.coerceAtMost(99) else raw
                } else 0
                retryAt = 0L
                replaceBatchFailures = 0
                errorReported = false
                errorMessage = null
                applied += appliedCount
                if (mode == TranslationPageMode.REPLACE) {
                    // Rejected results may be the first batch. Collect their replacements
                    // before completion logic can mistake the temporarily empty native queue
                    // for an ended session and stop the watcher. Sampling failure must not
                    // requeue or roll back the batch that was already applied.
                    val fresh = try {
                        pageTranslator.collectNewReplace(view)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) break
                        replaceRescanNeeded = true
                        complete = false
                        hasPending = true
                        progress = progress.coerceAtMost(99)
                        break
                    }
                    replaceRescanNeeded = false
                    reportTruncation(fresh.truncated)
                    fresh.updatePending(pending)
                    hasPending = pending.isNotEmpty()
                    progress = if (totalChars > 0) {
                        val raw = (doneChars * 100 / totalChars).coerceIn(0, 100)
                        if (pending.isNotEmpty()) raw.coerceAtMost(99) else raw
                    } else 0
                }
            } catch (error: Exception) {
                // Let JS requeue the current revision, including on tab-switch cancellation.
                // The original batch may now refer to an excluded node or an older revision.
                withContext(NonCancellable) {
                    if (documentAvailable()) runCatching { pageTranslator.requeueReplace(view, batch) }
                    if (error !is kotlinx.coroutines.CancellationException && documentAvailable() && host.view === view &&
                        generationId == generation
                    ) {
                        val fresh = runCatching { pageTranslator.collectNewReplace(view) }.getOrNull()
                        if (fresh != null && host.view === view &&
                            generationId == generation && host.documentEpoch == pageGeneration
                        ) {
                            reportTruncation(fresh.truncated)
                            fresh.updatePending(pending)
                            totalChars = fresh.totalCharacters.coerceAtLeast(1)
                            hasPending = pending.isNotEmpty()
                            if (hasPending) {
                                complete = false
                                progress = (doneChars * 100 / totalChars).coerceIn(0, 99)
                            }
                        } else if (fresh == null && host.view === view &&
                            generationId == generation && host.documentEpoch == pageGeneration
                        ) {
                            // If rescanning failed too, restore the unapplied batch so completion
                            // logic cannot mistake an empty queue for 100% completion.
                            batch.forEach { item ->
                                if (item.version >= (pending[item.id]?.version ?: -1)) pending[item.id] = item
                            }
                            hasPending = pending.isNotEmpty()
                            if (hasPending) {
                                complete = false
                                progress = (doneChars * 100 / totalChars).coerceIn(0, 99)
                            }
                        }
                    }
                }
                throw error
            }
            delay(120)
        }
        return applied
    }

    fun onScroll() {
        if (!sessionActive || appliedMode == null || pending.isEmpty()) return
        if (job?.isActive == true) {
            scrollPending = true
            return
        }
        scrollJob?.cancel()
        scrollJob = scope.launch {
            delay(180)
            if (job?.isActive == true) {
                scrollPending = true
                return@launch
            }
            startVisibleTranslationJob()
        }
    }

    private fun queueVisibleTranslationAfterBatch() {
        if (!sessionActive || !scrollPending || pending.isEmpty()) return
        scrollPending = false
        scrollJob?.cancel()
        scrollJob = scope.launch {
            delay(40)
            startVisibleTranslationJob()
        }
    }

    // A successful DOM poll says nothing about the translation provider.
    private fun onReplaceBatchFailure() {
        if (++replaceBatchFailures >= MAX_CONSECUTIVE_FAILURES) {
            sessionActive = false
            hasPending = false
            pollJob?.cancel()
        } else {
            hasPending = pending.isNotEmpty()
            retryAt = SystemClock.uptimeMillis() + 2_000
        }
    }

    private fun startVisibleTranslationJob() {
        if (!sessionActive) return
        if (SystemClock.uptimeMillis() < retryAt) return
        val view = host.view ?: return
        val mode = appliedMode ?: return
        if (pending.isEmpty() || busy) return
        val pageGeneration = host.documentEpoch
        val generation = generationId
        busy = true
        job = scope.launch {
            try {
                translateVisiblePageItems(view, pageGeneration, generation, modeOverride = mode)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return@launch
                complete = false
                onReplaceBatchFailure()
                reportPageTranslationError(error)
            } finally {
                if (generationId == generation) busy = false
                if (host.view === view && host.documentEpoch == pageGeneration && generationId == generation) {
                    updateReplaceSessionComplete()
                    queueVisibleTranslationAfterBatch()
                }
            }
        }
    }

    fun resumeTranslation(): Boolean {
        if (!canResume) return false
        val view = host.view ?: return false
        val existing = appliedSettings ?: return false
        if (!UrlUtils.isHttpUrl(host.url)) return false
        // Refresh API credentials from current settings so updating a broken key takes effect.
        val activeSettings = existing.copy(
            azureKey = settings.azureKey,
            azureRegion = settings.azureRegion,
            deeplKey = settings.deeplKey,
            libreEndpoint = settings.libreEndpoint,
            libreKey = settings.libreKey,
        )
        appliedSettings = activeSettings
        job?.cancel()
        scrollJob?.cancel()
        pollJob?.cancel()
        generationId++
        val generation = generationId
        val pageGeneration = host.documentEpoch
        errorMessage = null
        errorReported = false
        replaceBatchFailures = 0
        retryAt = 0L
        closing = false
        sessionActive = true
        complete = false
        hasPending = true
        busy = true
        if (activeSettings.pageMode == TranslationPageMode.COMPARE) {
            job = scope.launch {
                try {
                    runCatching { pageTranslator.resumeUnacknowledged(view) }
                    runComparisonTranslationLoop(view, pageGeneration, generation)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return@launch
                    busy = false
                    sessionActive = false
                    complete = false
                    hasPending = false
                    reportPageTranslationError(error)
                } finally {
                    if (generationId == generation) busy = false
                }
            }
        } else {
            replaceRescanNeeded = true
            startReplacePolling(view, pageGeneration, generation)
            job = scope.launch {
                try {
                    runCatching { pageTranslator.resumeUnacknowledged(view) }
                    val updated = pageTranslator.collectNewReplace(view)
                    if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return@launch
                    replaceRescanNeeded = false
                    reportTruncation(updated.truncated)
                    updated.updatePending(pending)
                    totalChars = updated.totalCharacters.coerceAtLeast(1)
                    hasPending = pending.isNotEmpty()
                    if (pending.isNotEmpty()) {
                        translateVisiblePageItems(view, pageGeneration, generation, allowFallback = true, modeOverride = TranslationPageMode.REPLACE)
                    } else {
                        updateReplaceSessionComplete()
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (host.view !== view || host.documentEpoch != pageGeneration || generationId != generation) return@launch
                    complete = false
                    onReplaceBatchFailure()
                    reportPageTranslationError(error)
                } finally {
                    if (generationId == generation) busy = false
                    if (host.view === view && host.documentEpoch == pageGeneration && generationId == generation) {
                        updateReplaceSessionComplete()
                        queueVisibleTranslationAfterBatch()
                    }
                }
            }
        }
        return true
    }

    fun restore() {
        host.ownerTabId?.let { tabSnapshots.remove(it) }
        val view = host.view
        val mode = appliedMode
        detach()
        closing = view != null
        if (view != null) {
            val generation = generationId
            busy = true
            job = scope.launch {
                try {
                    if (mode == TranslationPageMode.COMPARE) pageTranslator.restoreComparison(view)
                    else pageTranslator.restore(view)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (generationId == generation) reportPageTranslationError(error)
                } finally {
                    if (generationId == generation) busy = false
                }
            }
        }
    }

    // Serialize preference operations in UI order. Only a newer edit supersedes a pending save.
    private fun launchSettingsOperation(loading: Boolean = false, operation: () -> TranslationSettings?) = scope.launch {
        settingsMutex.withLock {
            try {
                val loaded = withContext(settingsDispatcher) { operation() }
                if (loaded != null) settings = loaded
                keyStorageError = settingsRepository.lastLoadKeyError
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("TranslationController", "Translation settings storage failed", error)
                keyStorageError = true
            }
            if (loading) settingsReady = true
        }
    }

    fun updateSettings(value: TranslationSettings) {
        settingsLoadJob.cancel()
        settingsReady = true
        settings = value
        settingsSaveJob?.cancel()
        settingsSaveJob = launchSettingsOperation {
            settingsRepository.save(value)
            null
        }
    }

    fun reloadSettings(discardPendingSave: Boolean = false) {
        settingsLoadJob.cancel()
        if (discardPendingSave) settingsSaveJob?.cancel()
        settingsReady = false
        settingsLoadJob = launchSettingsOperation(loading = true, settingsRepository::load)
    }

    fun clearUnreadableKeys() {
        launchSettingsOperation {
            settingsRepository.clearUnreadableKeys()
            null
        }
    }

    fun clearError() { errorMessage = null }

    fun dismissSelection() {
        selectionJob?.cancel()
        selectionJob = null
        selectionOriginal = null
        selectionTranslated = null
        selectionError = null
        selectionBusy = false
    }

    fun onPageStarted() {
        detach()
        selectionCaptureJob?.cancel()
        dismissSelection()
    }

    fun onTabChanging(nextTabId: String, liveTabIds: Set<String>) {
        host.ownerTabId?.takeIf { it != nextTabId }?.let(::saveForTab)
        onPageStarted()
        tabSnapshots.keys.retainAll(liveTabIds)
    }

    private companion object {
        const val MAX_CONSECUTIVE_FAILURES = 3
    }
}
