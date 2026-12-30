package com.purebrowser.download

import android.app.DownloadManager
import com.purebrowser.download.DownloadValidation.MAX_USER_AGENT_LENGTH
import com.purebrowser.download.DownloadValidation.MAX_CONTENT_DISPOSITION_LENGTH
import com.purebrowser.download.DownloadValidation.PAGE_FILE_PREFIX
import com.purebrowser.download.DownloadValidation.validDownloadUrl
import com.purebrowser.download.DownloadValidation.validHttpUrl
import com.purebrowser.download.DownloadValidation.sanitizeFilename
import com.purebrowser.download.DownloadValidation.sanitizeHeader
import com.purebrowser.download.DownloadValidation.sanitizeMime
import com.purebrowser.download.DownloadValidation.MAX_COOKIE_LENGTH
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.StrictMode
import android.util.Log
import android.webkit.CookieManager
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class DownloadDeleteResult(
    val removedCount: Int,
    val failedFileCount: Int,
)

/**
 * Process-scoped owner of downloads started by the browser.
 *
 * New tasks use [HttpDownloadEngine], which is the only way to honour both a user-selected
 * Storage Access Framework directory and a segmented thread count. Legacy entries created by
 * earlier versions remain readable through Android [DownloadManager] and migrate naturally as
 * the user clears or retries them.
 */
class DownloadHandler internal constructor(
    context: Context,
    loadAsync: Boolean,
) : Closeable {
    constructor(context: Context) : this(context, loadAsync = false)

    private val appContext = context.applicationContext
    private val legacyManager =
        appContext.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val metadataStore: DownloadMetadataStore
    private val settingsRepository: DownloadSettingsRepository
    private val settingsObserver: Closeable
    private val rateLimiter = DownloadRateLimiter()
    internal val engine = HttpDownloadEngine(rateLimiter)
    private val ftp = FtpDownloadEngine(rateLimiter)
    private val hls = HlsDownloadEngine(engine)
    private val tasks = ConcurrencyBudget(total = 3, perHost = 2)
    private val destinationWriter = DownloadDestinationWriter(appContext)
    private val metadata = ConcurrentHashMap<Long, DownloadMetadata>()
    private val jobs = ConcurrentHashMap<Long, Job>()
    private val privatePlaylists = ConcurrentHashMap<Long, String>()
    private val responses = ConcurrentHashMap<Long, DownloadResponse>()
    private val deleting = ConcurrentHashMap.newKeySet<Long>()
    private val taskLock = Any()
    private val pendingDirectories = mutableSetOf<DirectorySelection>()
    /** Survives replacement of a cancelled job that was itself waiting for an older job. */
    private val transferLocks = ConcurrentHashMap<Long, Mutex>()
    private val interrupted = ConcurrentHashMap.newKeySet<Long>()
    /**
     * Tasks whose bytes arrive from the page instead of from an address.
     *
     * The Blob behind such a task lives in the renderer that made it, so its placeholder URL must
     * never be fetched and its record can never be resumed. Membership is in memory only: after a
     * restart the record comes back without it and simply offers no resume, which is the same answer
     * for a file nobody can fetch again.
     */
    private val fromPageTasks = ConcurrentHashMap.newKeySet<Long>()
    private val pageFileFailures = ConcurrentHashMap<Long, String>()
    private val lastProgressPersist = AtomicLong(0L)
    private val lastPageProgressPublish = AtomicLong(0L)
    private val lastProgressPublish = AtomicLong(0L)
    private val progressPublishScheduled = AtomicBoolean(false)
    /** Serialises JSON snapshots so completion and deletion cannot overwrite one another. */
    private val metadataLock = Any()
    private val activeIndices = mutableMapOf<Long, Int>()

    private val _downloads = MutableStateFlow<List<DownloadItem>>(emptyList())
    val downloads: StateFlow<List<DownloadItem>> = _downloads.asStateFlow()
    private val _activeTransfers = MutableStateFlow<List<DownloadItem>>(emptyList())
    val activeTransfers: StateFlow<List<DownloadItem>> = _activeTransfers.asStateFlow()
    private val downloadOrder = compareByDescending<DownloadItem> { it.timestamp }
        .thenComparator { first, second ->
            // Local ids decrease at creation; positive legacy ids retain the system ordering.
            if (first.id < 0L && second.id < 0L) first.id.compareTo(second.id)
            else second.id.compareTo(first.id)
        }

    private val transferScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Written by the legacy-system poller on a coroutine and read by the monitor loop. */
    @Volatile private var legacySnapshot: List<DownloadItem> = emptyList()
    private var refreshJob: Job? = null
    private var monitorJob: Job? = null
    private val nextLocalId = AtomicLong(-System.currentTimeMillis().coerceAtLeast(1L))
    private val metadataReady = java.util.concurrent.CountDownLatch(1)
    private val resumeRequested = AtomicBoolean(false)
    @Volatile private var closed = false
    /**
     * The identity tasks created now belong to: [DownloadIdentity.Normal] outside a private
     * session, and the running session's identity inside one; see [rotatePrivateScope].
     */
    @Volatile private var sessionIdentity: DownloadIdentity = DownloadIdentity.Normal

    private val completionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == DownloadManager.ACTION_DOWNLOAD_COMPLETE) refresh()
        }
    }

    init {
        val oldPolicy = StrictMode.allowThreadDiskWrites()
        try {
            metadataStore = DownloadMetadataStore(appContext.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE))
            settingsRepository = DownloadSettingsRepository(appContext)
            settingsObserver = settingsRepository.observeTransferPolicy {
                val limit = settingsRepository.maxConcurrentDownloads
                tasks.updateLimits(limit, minOf(2, limit))
                rateLimiter.setLimit(settingsRepository.speedLimitKib * 1024L)
            }
            if (!loadAsync) {
                restoreMetadata()
                metadataReady.countDown()
            }
        } finally {
            StrictMode.setThreadPolicy(oldPolicy)
        }
        ContextCompat.registerReceiver(
            appContext,
            completionReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        if (loadAsync) {
            transferScope.launch {
                try {
                    restoreMetadata()
                } finally {
                    metadataReady.countDown()
                }
                if (closed) return@launch
                publishSnapshots()
                cleanupOrphanedTemporaryFiles()
                refresh()
                if (resumeRequested.compareAndSet(true, false)) resumeInterrupted()
                startLegacyMonitor()
            }
        } else {
            transferScope.launch { cleanupOrphanedTemporaryFiles() }
            publishSnapshots()
            refresh()
            startLegacyMonitor()
        }
    }

    private fun isMetadataReady(): Boolean = metadataReady.count == 0L

    private fun isMainThread(): Boolean =
        runCatching { android.os.Looper.getMainLooper()?.thread === Thread.currentThread() }.getOrDefault(false)

    private fun awaitMetadataLoaded() {
        if (isMetadataReady()) return
        try {
            metadataReady.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** A cold-start confirmation must see restored duplicates without waiting on the UI thread. */
    internal fun afterMetadataLoaded(action: () -> Unit) {
        if (isMetadataReady()) return action()
        transferScope.launch {
            awaitMetadataLoaded()
            withContext(Dispatchers.Main.immediate) { action() }
        }
    }

    private fun startLegacyMonitor() {
        // Only legacy system tasks need polling. Local transfers push progress directly, and a
        // record set without one never gains one (only a restored process has that backend), so
        // the loop ends instead of waking this process every five seconds for nothing.
        monitorJob = transferScope.launch {
            while (isActive && !closed) {
                if (metadata.values.none { it.backend == DownloadBackend.LEGACY_SYSTEM }) return@launch
                refresh()
                val hasRunningLegacy = legacySnapshot.any {
                    it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PAUSED
                }
                delay(if (hasRunningLegacy) ACTIVE_POLL_INTERVAL_MS else IDLE_POLL_INTERVAL_MS)
            }
        }
    }

    /** Outcome of a deduplicating enqueue: a new task, an existing one, or a refusal. */
    sealed interface EnqueueOutcome {
        data class Started(val id: Long) : EnqueueOutcome
        data class Existing(val id: Long, val status: DownloadStatus) : EnqueueOutcome
        data object Rejected : EnqueueOutcome
    }

    /** A live socket cannot wait for a different network; confirmation has a bounded lifetime. */
    internal fun prepareResponse(response: DownloadResponse) {
        if (!networkAllowed(settingsRepository.unmeteredOnly, response.network)) {
            response.discard(DownloadResponse.Unavailable.NETWORK)
        } else response.hold(transferScope)
    }

    /**
     * Enqueues a validated HTTP(S) download, deduplicated against the tasks this engine
     * already owns. Task identity is the target URL without its fragment plus the
     * private/normal identity context — query, encoding and path case stay part of the
     * identity, and requests from a different context are never merged. An unfinished
     * (queued, transferring, saving, paused) or completed task is returned as
     * [EnqueueOutcome.Existing]; failed tasks may be superseded, and [newCopy] explicitly
     * starts another copy of a completed download without deleting its record or file.
     * [parallel] starts another copy even while the first one is unfinished.
     * The dedup check and the task creation run in one critical section so concurrent
     * WebView callbacks cannot both pass the check. Callers must wait via [afterMetadataLoaded]
     * or run off the UI thread during cold start because this blocks until `metadataReady`.
     */
    fun enqueueOrGetExisting(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        referer: String? = null,
        isPrivate: Boolean = false,
        cookieHeader: String? = if (isPrivate) null else runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull(),
        newCopy: Boolean = false,
        parallel: Boolean = false,
        /**
         * The length the page reported for a file it built in memory; see
         * [PageFileDownload]. Presence is what makes this a page-file task: the address is the
         * page's own metadata URI, nothing about it is fetchable, and the transfer that follows is
         * driven by [startPageFile] rather than by the engine.
         */
        pageFile: PageFileOffer? = null,
        response: DownloadResponse? = null,
        retryResponse: Boolean = false,
        filename: String? = null,
        destination: DownloadDestination? = null,
        replacingLegacyId: Long? = null,
    ): EnqueueOutcome {
        if (closed) return EnqueueOutcome.Rejected
        awaitMetadataLoaded()
        if (closed) return EnqueueOutcome.Rejected
        val requestedScope = sessionIdentity
        val offer = pageFile
        // A page file is recorded under its placeholder address, never under the blob: address the
        // page used. The placeholder is what identifies the record as one after a restart, and what
        // [validDownloadUrl] refuses so nothing can ever try to fetch it.
        val cleanUrl = if (offer != null) PAGE_FILE_PREFIX + offer.url
        else validDownloadUrl(url) ?: return EnqueueOutcome.Rejected
        val dedupUrl = offer?.let { PAGE_FILE_PREFIX + it.url } ?: cleanUrl.substringBefore('#')
        val safeMime = mimeType?.substringBefore(';')?.let(::sanitizeMime).orEmpty()
            .ifEmpty { "application/octet-stream" }
        // A playlist URL names the playlist, so the saved file's extension describes the stream it
        // lists. The record keeps the *source* MIME: the transfer, a retry and a redownload all
        // decide what to fetch from it, and the MIME the finished file is published with is chosen
        // when the bytes are written.
        val playlist = offer == null && HlsDownloadEngine.handles(cleanUrl, safeMime)
        // FTP and HLS move bytes over one connection whatever the thread setting says, and the
        // detail sheet shows this count before the first progress callback can correct it.
        // Same predicate as transportFor: the FTP engine, not the thread setting, owns its stream.
        val singleConnection = playlist || cleanUrl.startsWith("ftp://", ignoreCase = true)
        val safeUserAgent = sanitizeHeader(userAgent, MAX_USER_AGENT_LENGTH).orEmpty()
        val safeDisposition = sanitizeHeader(contentDisposition, MAX_CONTENT_DISPOSITION_LENGTH)
        val safeReferer = referer?.let(::validHttpUrl)
        val safeCookie = sanitizeHeader(
            cookieHeader,
            MAX_COOKIE_LENGTH,
        )
        val settings = settingsRepository.load()
        val target = destination ?: settings.destination()
        response?.let(::prepareResponse)
        val id = createLocalId()
        synchronized(taskLock) {
            if (closed || isPrivate && requestedScope.isPrivate && sessionIdentity != requestedScope) return EnqueueOutcome.Rejected
            // Minted inside the critical section that the doc above already describes: the scope is
            // a read-decide-write on the session identity, and two requests arriving together would
            // otherwise mint two scopes and leave the loser's task in a session no later call can
            // name, so it could never be resumed. A private task belongs to the private session
            // that created it; a later session with the same URL must not be merged into its record.
            val identity = identityForNewTask(isPrivate)
            if (!parallel) existingMetadataFor(dedupUrl, identity, includeCompleted = !newCopy, excludeId = replacingLegacyId)
                ?.let { return EnqueueOutcome.Existing(it.id, it.status) }
            if (target.mode == DownloadDestinationMode.CUSTOM_DIRECTORY) {
                val tree = target.treeUri?.toUri() ?: return EnqueueOutcome.Rejected
                try {
                    settingsRepository.keepDirectoryGrant(tree)
                } catch (_: SecurityException) {
                    return EnqueueOutcome.Rejected
                }
            }
            val created = DownloadMetadata(
                id = id,
                backend = DownloadBackend.LOCAL,
                url = cleanUrl,
                userAgent = safeUserAgent,
                cookie = safeCookie,
                contentDisposition = safeDisposition,
                mimeType = safeMime,
                filename = uniqueFilename(
                    sanitizeFilename(
                        (filename?.trim()?.takeIf { it.isNotEmpty() } ?: offer?.name?.takeIf { it.isNotBlank() }
                            ?: FilenameParser.resolve(safeDisposition, cleanUrl, safeMime))
                            .let { if (playlist) HlsDownloadEngine.outputName(it) else it },
                    ),
                ),
                referer = safeReferer,
                timestamp = System.currentTimeMillis(),
                status = DownloadStatus.QUEUED,
                // The length the page reported and the user confirmed. It is what the finished file
                // is checked against, so a page that stops early becomes a failure rather than a
                // silently truncated download.
                totalBytes = (offer?.size ?: response?.length)?.coerceAtLeast(0L) ?: 0L,
                // A page file is exempt: its bytes are already in the renderer, so there is no
                // network to wait for. Everything else keeps the user setting, which this line
                // used to overwrite for every download.
                unmeteredOnly = offer == null && settings.unmeteredOnly,
                responseBacked = response != null && !retryResponse,
                identity = identity,
                // A page file supplies its own bytes; FTP and HLS move them over one connection.
                // Neither has a segmented transfer to configure, and the page file has nothing
                // metered to defer.
                configuredThreadCount = if (offer != null || singleConnection) 1 else settings.threadCount,
                actualThreadCount = if (offer != null || response != null || singleConnection) 1
                    else settings.threadCount,
                destinationMode = target.mode,
                customTreeUri = target.treeUri,
                destinationLabel = target.label,
            )
            if (offer != null) fromPageTasks.add(id)
            if (response != null && !retryResponse) responses[id] = response
            metadata[id] = created
            // Session exit must see the owner as soon as it sees an accepted network transfer.
            persistChanges(listOf(id))
            if (offer == null) launchTransfer(id)
        }
        publishSnapshots()
        return EnqueueOutcome.Started(id)
    }

    /**
     * Starts a page-built file moving into [id]'s task.
     *
     * The bytes are pulled one slice at a time: a slice arrives on the WebView's thread, is copied
     * into a queue there, and is only then written to disk — after which the next slice is asked for.
     * Nothing accumulates the file in memory, and the page is never ahead of the disk by more than the
     * one slice in flight. That is what makes a page free to build something far larger than this
     * process should ever hold.
     *
     * The whole transfer runs on one coroutine so the ordering is structural rather than defended: the
     * writer reads the queue in order, and only this coroutine ever touches the output stream.
     */
    fun startPageFile(id: Long, offer: PageFileOffer, source: PageFileSource): Boolean {
        val queue = java.util.ArrayDeque<ByteArray>()
        val lock = Object()
        var firstRequestAccepted = true

        synchronized(taskLock) {
            if (closed || id in deleting || metadata[id]?.identity?.canResumeIn(sessionIdentity) != true || id !in fromPageTasks || jobs[id] != null) {
                return false
            }
            val writerLock = transferLocks.computeIfAbsent(id) { Mutex() }
            if (!writerLock.tryLock()) return false
            try {
                val directory = temporaryDirectory(id)
                val partFile = File(directory, "part-0")
                // Register before starting: even a synchronous page response belongs to this job.
                val job = transferScope.launch(start = CoroutineStart.LAZY) {
                    val pump = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[Job])
                    var failure: String? = null
                    var written = 0L
                    var lastActivity = android.os.SystemClock.elapsedRealtime()
                    writerLock.withLock {
                        var handedToFinish = false
                        try {
                            check(directory.mkdirs() || directory.isDirectory) { "Cannot create page download directory" }
                            java.io.BufferedOutputStream(java.io.FileOutputStream(partFile)).use { stream ->
                                while (true) {
                                    val next = synchronized(lock) { queue.poll() }
                                    if (next != null) {
                                        if (next.isEmpty()) {
                                            failure = "empty"
                                            withContext(source.requestDispatcher) { source.cancel(id) }
                                            break
                                        }
                                        stream.write(next)
                                        stream.flush()
                                        written += next.size.toLong()
                                        lastActivity = android.os.SystemClock.elapsedRealtime()
                                        onPageFileProgress(id, written)
                                        if (!withContext(source.requestDispatcher) { source.requestNext(id, written) }) break
                                        continue
                                    }
                                    if (!source.isTransferring(id)) break
                                    if (android.os.SystemClock.elapsedRealtime() - lastActivity >= PAGE_FILE_IDLE_TIMEOUT_MS) {
                                        failure = "timeout"
                                        break
                                    }
                                    delay(PUMP_IDLE_DELAY_MS)
                                }
                            }
                            handedToFinish = true
                            // Publish cancellably under the writer lock so cancelling a large save
                            // interrupts the copy immediately instead of pinning it in NonCancellable.
                            finishPageFileLocked(id, failure, listOf(partFile).filter { it.isFile }, pump)
                        } catch (cancelled: CancellationException) {
                            if (!handedToFinish) {
                                withContext(NonCancellable) {
                                    cleanupCancelledPageFileLocked(id, pump)
                                }
                            }
                            throw cancelled
                        } catch (error: Exception) {
                            Log.e(TAG, "Page file write failed: $id", error)
                            failure = failure ?: "write"
                            handedToFinish = true
                            withContext(NonCancellable) {
                                finishPageFileLocked(id, failure, listOf(partFile).filter { it.isFile }, pump)
                            }
                        }
                    }
                }

                val sink = PageFileSink { bytes ->
                    // Handed off, not written: this runs on the WebView's thread and must not touch the disk.
                    synchronized(lock) { queue.addLast(bytes) }
                }
                if (!source.start(id, offer.url, offer.size, sink)) {
                    job.cancel()
                    return false
                }
                pageFileSources[id] = source
                jobs[id] = job
                job.invokeOnCompletion {
                    jobs.remove(id, job)
                    removeTransferLockIfIdle(id, writerLock)
                }
                // Start the service and request the first slice before releasing the writer lock.
                // A refused service must never leave a pump writing without a foreground owner.
                if (startTransferService() && source.requestNext(id, 0L)) {
                    metadata.computeIfPresent(id) { _, current -> current.copy(status = DownloadStatus.DOWNLOADING) }
                    job.start()
                } else {
                    source.cancel(id)
                    job.cancel()
                    firstRequestAccepted = false
                }
            } finally {
                writerLock.unlock()
                removeTransferLockIfIdle(id, writerLock)
            }
        }
        if (!firstRequestAccepted) {
            failPageFile(id, "unavailable")
            return false
        }
        publishSnapshots()
        return true
    }

    /** Records an asynchronous page-side failure without performing disk IO on the caller's thread. */
    fun onPageFileFailed(id: Long, reason: String) {
        synchronized(taskLock) {
            if (closed || metadata[id]?.status?.active != true) return
            pageFileFailures.putIfAbsent(id, reason)
        }
        pageFileSources[id]?.cancel(id)
    }

    /** Called by [PageFileDownload] for each slice so the sheet and notification keep up. */
    fun onPageFileProgress(id: Long, written: Long) {
        val transferJob = jobs[id]
        synchronized(taskLock) {
            metadata.computeIfPresent(id) { _, current ->
                if (transferJob != null && jobs[id] !== transferJob) current
                else if (!current.status.active) current
                else current.copy(
                    bytesDownloaded = written.coerceAtLeast(0L),
                    // The declared length is the only total a page file has; it was fixed when the
                    // user confirmed, so progress stays a fraction of what they agreed to.
                    totalBytes = if (current.totalBytes > 0) current.totalBytes else written,
                )
            }
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = lastPageProgressPublish.get()
        if (now - previous >= PAGE_PROGRESS_PUBLISH_INTERVAL_MS &&
            lastPageProgressPublish.compareAndSet(previous, now)
        ) publishProgress()
    }

    private fun cleanupCancelledPageFileLocked(id: Long, owner: Job) {
        if (jobs[id] !== owner) {
            pageFileFailures.remove(id)
            return
        }
        fromPageTasks.remove(id)
        pageFileSources.remove(id)?.cancel(id)
        val lateFailure = pageFileFailures.remove(id)
        if (lateFailure != null && !closed) {
            failPageFileLocked(id, lateFailure, owner)
            return
        }
        if (metadata[id] == null) cleanupTemporaryFiles(id)
        jobs.remove(id, owner)
    }

    /** Completes a page file while the pump owns its writer lock. Stale owners do nothing. */
    internal suspend fun finishPageFileLocked(id: Long, reason: String?, parts: List<File>, publishing: Job) {
        if (closed || jobs[id] !== publishing) return
        val entry = metadata[id] ?: return
        fromPageTasks.remove(id)
        // Taken out here rather than in failPageFile, because this method is the production path
        // and it used to remove the source *before* delegating — so the cancel inside failPageFile
        // found nothing, and a failed write left the page still reporting a transfer it would never
        // finish. The reference is dropped either way; only a failure also stops the source.
        val source = pageFileSources.remove(id)
        // Read the registry inside the lock: failPageFile may record while the pump is
        // finishing, and the pump's own finally must not consume the marker either.
        val failure = reason ?: pageFileFailures.remove(id) ?: source?.failureReason(id)
        val totalBytes = if (failure == null) parts.sumOf { it.length() } else 0L
        if (failure == null && totalBytes >= entry.totalBytes) {
            var published = false
            try {
                publishParts(id, parts, totalBytes, actualThreads = 1, clearSource = true, owner = publishing)
                published = true
                val lateFailure = pageFileFailures.remove(id)
                if (lateFailure != null) {
                    source?.cancel(id)
                    failPageFileLocked(id, lateFailure, publishing)
                    return
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    source?.cancel(id)
                    val lateFailure = pageFileFailures.remove(id)
                    if (lateFailure != null && !closed) {
                        failPageFileLocked(id, lateFailure, publishing)
                    } else {
                        if (metadata[id] == null) cleanupTemporaryFiles(id)
                        jobs.remove(id, publishing)
                    }
                }
                throw cancelled
            } catch (error: Exception) {
                // The destination refused the file — a revoked tree, a full volume, a provider that
                // will not open. The task has to end in FAILED here: letting this escape the
                // writer’s finally would leave the record in SAVING with its parts on disk.
                Log.e(TAG, "Page file publish failed: $id", error)
                source?.cancel(id)
                failPageFileLocked(id, "publish", publishing)
                return
            } finally {
                if (published) {
                    withContext(NonCancellable) {
                        try {
                            finishTransfer(id, publishing)
                        } finally {
                            jobs.remove(id, publishing)
                        }
                    }
                }
            }
            return
        }
        source?.cancel(id)
        failPageFileLocked(id, failure ?: "short", publishing)
    }

    /** Marks failure immediately when idle; file cleanup waits for the writer on IO. */
    fun failPageFile(id: Long, reason: String) {
        synchronized(taskLock) {
            if (closed || metadata[id]?.status?.active != true) return
            pageFileFailures.putIfAbsent(id, reason)
        }
        pageFileSources[id]?.cancel(id)
        jobs[id]?.cancel()
        // Source setup and failure can race; both must use the same writer lock.
        val writerLock = transferLocks.computeIfAbsent(id) { Mutex() }
        if (writerLock.tryLock()) {
            var handedToCleanup = false
            try {
                if (closed) return
                failPageFileLocked(id, reason, jobs[id], cleanFiles = false)
                // The lock stays reserved until the queued cleanup has run, so a retry or a new
                // transfer cannot race the old directory's deletion through a fresh lock.
                handedToCleanup = true
                transferScope.launch {
                    try {
                        cleanupTemporaryFiles(id)
                    } finally {
                        writerLock.unlock()
                        removeTransferLockIfIdle(id, writerLock)
                    }
                }
            } finally {
                if (!handedToCleanup) {
                    writerLock.unlock()
                    removeTransferLockIfIdle(id, writerLock)
                }
            }
        } else {
            // A writer still owns the lock. It will see the marker in its own locked path. If it
            // has already passed that check, a short follow-up removes the record and fails the
            // task instead of leaving a permanent marker.
            transferScope.launch {
                try {
                    writerLock.withLock {
                        val late = pageFileFailures.remove(id) ?: return@withLock
                        if (!closed) {
                            val latest = metadata[id]
                            if (latest != null &&
                                latest.status.active
                            ) {
                                failPageFileLocked(id, late, jobs[id])
                            }
                        }
                    }
                } finally {
                    removeTransferLockIfIdle(id, writerLock)
                }
            }
        }
    }

    private fun failPageFileLocked(id: Long, reason: String, owner: Job? = null, cleanFiles: Boolean = true) {
        if (owner != null && jobs[id] !== owner) {
            pageFileFailures.remove(id)
            return
        }
        fromPageTasks.remove(id)
        pageFileFailures.remove(id)
        // Stopping the source matters as much as forgetting it: while it still reports a
        // transfer, the page next blob download is refused because this one looks running.
        pageFileSources.remove(id)?.cancel(id)
        if (metadata[id] == null) {
            owner?.let { jobs.remove(id, it) }
            return
        }
        Log.w(TAG, "Page file download failed: $id ($reason)")
        if (cleanFiles) cleanupTemporaryFiles(id)
        synchronized(taskLock) {
            metadata.computeIfPresent(id) { _, current ->
                if (current.status.active)
                    current.copy(status = DownloadStatus.FAILED,
                        failure = if (reason == "write" || reason == "publish") DownloadFailure.STORAGE else DownloadFailure.SOURCE_UNAVAILABLE) else current
            }
        }
        owner?.let { jobs.remove(id, it) }
        persistMetadata(durable = true)
        publishSnapshots()
    }

    /**
     * Whether [entry] is a download whose bytes came from the page rather than from an address.
     *
     * The in-memory set is the live answer; the placeholder prefix is what survives a restart, and a
     * restored record has to be recognised too — otherwise it comes back offering a resume that
     * [retry] would refuse.
     */
    private fun isPageFile(entry: DownloadMetadata): Boolean =
        entry.id in fromPageTasks || entry.url.startsWith(PAGE_FILE_PREFIX)

    /** The [PageFileSource] filling each task, so cancel, delete and failure can stop it. */
    private val pageFileSources = ConcurrentHashMap<Long, PageFileSource>()

    /**
     * The newest non-failed task already owning [identityUrl] in the given context, if any.
     * Worker-thread / post-`metadataReady` only: blocks until metadata restoration finishes.
     */
    fun existingTaskFor(identityUrl: String, isPrivate: Boolean, includeCompleted: Boolean = true): Pair<Long, DownloadStatus>? {
        awaitMetadataLoaded()
        return synchronized(taskLock) {
            existingMetadataFor(identityUrl, if (isPrivate) privateQueryIdentity() else DownloadIdentity.Normal, includeCompleted)
        }?.let { it.id to it.status }
    }

    /**
     * Starts a new private download scope. Private records only claim URLs inside the
     * session that created them, so the same link in a later private session starts a
     * fresh task instead of surfacing the previous session's record.
     */
    fun rotatePrivateScope() {
        synchronized(taskLock) {
            sessionIdentity = DownloadIdentity.PrivateSession(DownloadIdentity.nextScope())
        }
        // The identity decides which tasks the list may offer to resume, so the projection the
        // UI reads has to be rebuilt with it.
        publishSnapshots()
    }

    /** Returns to normal browsing: private records stop claiming new requests' URLs. */
    fun endPrivateScope() {
        val privateTasks = synchronized(taskLock) {
            val endedSession = sessionIdentity
            sessionIdentity = DownloadIdentity.Normal
            // Earlier sessions already own their pending cleanup; do not delete their files twice.
            metadata.values.filter { it.identity.isPrivate && it.identity == endedSession }.map { it.id to jobs[it.id] }
        }
        // Ending the session prevents resuming; it does not cancel an accepted download or
        // remove its record. Each writer keeps its working data until that transfer finishes.
        privateTasks.forEach { (id, transfer) ->
            transferScope.launch {
                transfer?.join()
                val writerLock = transferLocks[id]
                if (writerLock == null) clearEndedPrivateTask(id)
                else {
                    writerLock.withLock { clearEndedPrivateTask(id) }
                    removeTransferLockIfIdle(id, writerLock)
                }
                publishSnapshots()
            }
        }
        publishSnapshots()
    }

    /** Called only after the accepted writer has stopped; retries may still need its playlist. */
    private fun clearEndedPrivateTask(id: Long) {
        cleanupTemporaryFiles(id)
        synchronized(taskLock) {
            metadata.computeIfPresent(id) { _, entry ->
                entry.copy(url = if (isPageFile(entry)) DownloadValidation.PAGE_FILE_PREFIX else "",
                    cookie = null, referer = null)
            }
        }
    }

    /**
     * The identity a task created now belongs to.
     *
     * A private task belongs to the running session. One created without a session start — a
     * launch that opens straight into private mode — takes a fresh scope, which is what lets the
     * rest of that session's requests deduplicate against it instead of starting parallel copies.
     */
    private fun identityForNewTask(isPrivate: Boolean): DownloadIdentity = if (!isPrivate) {
        DownloadIdentity.Normal
    } else {
        sessionIdentity.takeIf { it.isPrivate }
            ?: DownloadIdentity.PrivateSession(DownloadIdentity.nextScope()).also { sessionIdentity = it }
    }

    /**
     * The identity a private *query* is about: the running session, or the placeholder that only
     * a migrated record can carry when no session is running.
     */
    private fun privateQueryIdentity(): DownloadIdentity =
        sessionIdentity.takeIf { it.isPrivate } ?: DownloadIdentity.UNRECORDED

    /**
     * The filename a confirmed request for [url] will most likely receive. The unique
     * suffix assigned at enqueue time may still differ when another task takes the name
     * first; the started download reports the final name.
     */
    fun previewFilename(url: String, contentDisposition: String?, mimeType: String?): String? {
        val cleanUrl = validDownloadUrl(url) ?: return null
        val safeMime = mimeType?.substringBefore(';')?.let(::sanitizeMime).orEmpty()
            .ifEmpty { "application/octet-stream" }
        val safeDisposition = sanitizeHeader(contentDisposition, MAX_CONTENT_DISPOSITION_LENGTH)
        val resolved = FilenameParser.resolve(safeDisposition, cleanUrl, safeMime)
        return sanitizeFilename(
            if (HlsDownloadEngine.handles(cleanUrl, safeMime)) HlsDownloadEngine.outputName(resolved) else resolved,
        )
    }

    /** The half of a task that fetches [url]; page files never reach it. */
    private fun transportFor(url: String, mimeType: String): DownloadTransport = when {
        HlsDownloadEngine.handles(url, mimeType) -> hls
        url.startsWith("ftp://", ignoreCase = true) -> ftp
        else -> engine
    }

    private fun existingMetadataFor(
        dedupUrl: String,
        identity: DownloadIdentity,
        includeCompleted: Boolean = true,
        excludeId: Long? = null,
    ): DownloadMetadata? =
        metadata.values.asSequence()
            // Identity is the whole dedup scope: tasks of one private session coalesce with each
            // other, and never with another session's, while ordinary tasks share one identity.
            .filter { !it.recordOnly && it.id != excludeId && it.identity == identity && it.status != DownloadStatus.FAILED }
            .filter { includeCompleted || it.status != DownloadStatus.COMPLETED }
            .filter { it.url.substringBefore('#') == dedupUrl }
            .maxByOrNull { it.timestamp }

    /** Cancels an active task and removes its incomplete data and browser record. */
    fun cancel(id: Long) {
        if (closed) return
        if (!isMetadataReady() && isMainThread()) {
            transferScope.launch {
                awaitMetadataLoaded()
                cancel(id)
            }
            return
        }
        awaitMetadataLoaded()
        if (closed) return
        val entry = synchronized(taskLock) {
            val current = metadata[id] ?: return
            // A completed download is terminal: its file and row belong to the library, not to a
            // notification action that raced the completion. Removing while holding the same lock
            // as progress and completion makes the status decision atomic.
            if (current.status == DownloadStatus.COMPLETED || id in deleting) return
            if (metadata.remove(id) == null) return
            current
        }
        interrupted.remove(id)
        responses.remove(id)?.close()
        // The record dies here, so the page must stop handing bytes over: the sink they reach would
        // otherwise keep writing into a task nothing is watching.
        pageFileSources.remove(id)?.cancel(id)
        fromPageTasks.remove(id)
        pageFileFailures.remove(id)
        synchronized(taskLock) { jobs.remove(id)?.cancel() }
        if (entry.backend == DownloadBackend.LEGACY_SYSTEM) {
            transferScope.launch { legacyManager.remove(id) }
        } else {
            transferScope.launch {
                cleanupRemovedTask(id)
                entry.destinationUri?.let(destinationWriter::delete)
            }
        }
        // The record has left memory already, but its removal still has to reach preferences
        // before this returns: a lost cancel would bring back a record whose file is gone.
        persistChanges(listOf(id))
        publishSnapshots()
        refresh()
    }

    /**
     * Removes one record, stopping it first when it is still transferring. If [deleteFile] is true,
     * the record is retained when its corresponding local file cannot be deleted so the user can
     * retry instead of losing it.
     */
    fun delete(
        id: Long,
        deleteFile: Boolean,
        onComplete: (DownloadDeleteResult) -> Unit = {},
    ) = deleteRecords(listOf(id to null), deleteFile, onComplete)

    internal fun delete(ids: List<Long>, deleteFile: Boolean, onComplete: (DownloadDeleteResult) -> Unit) =
        deleteRecords(ids.map { it to null }, deleteFile, onComplete)

    /**
     * Removes [targets], each guarded by the record it was chosen from when one is given.
     *
     * Per record nothing changes: its own writer lock still decides, its file is still deleted
     * before its record is, its temporary files and its notification still go with it, and a file
     * that cannot be deleted still keeps the record. What is batched is the tail — directory
     * grants, the persisted snapshot and the published list are settled once for the whole set
     * instead of once per record, which is what made clearing a long history quadratic.
     */
    private fun deleteRecords(
        targets: List<Pair<Long, DownloadMetadata?>>,
        deleteFile: Boolean,
        onComplete: (DownloadDeleteResult) -> Unit,
    ) {
        if (!isMetadataReady() && isMainThread()) {
            afterMetadataLoaded { deleteRecords(targets, deleteFile, onComplete) }
            return
        }
        awaitMetadataLoaded()
        val accepted = synchronized(taskLock) {
            targets.mapNotNull { (id, expected) ->
                val entry = metadata[id]
                if (closed || entry == null || (expected != null && expected != entry) || !deleting.add(id)) {
                    return@mapNotNull null
                }
                interrupted.remove(id)
                responses.remove(id)?.close()
                pageFileSources.remove(id)?.cancel(id)
                fromPageTasks.remove(id)
                pageFileFailures.remove(id)
                jobs.remove(id)?.cancel()
                id to transferLocks.computeIfAbsent(id) { Mutex() }
            }
        }
        if (accepted.isEmpty()) {
            onComplete(DownloadDeleteResult(0, 0))
            return
        }
        transferScope.launch {
            var removed = 0
            var failed = 0
            try {
                for ((id, writerLock) in accepted) {
                    var gone = false
                    var fileDeleted = true
                    // A cancelled job may still be unwinding an earlier writer. Read metadata only
                    // after that writer releases the lock; progress/saving may have replaced it.
                    writerLock.withLock {
                        val entry = metadata[id] ?: return@withLock
                        fileDeleted = !deleteFile || deleteStoredFile(entry)
                        if (fileDeleted) {
                            gone = metadata.remove(id) != null
                            cleanupTemporaryFiles(id)
                        } else {
                            // Retain a usable record when file deletion fails, never an active row
                            // whose transfer has already been cancelled.
                            metadata.computeIfPresent(id) { _, current ->
                                if (current.status.active) current.copy(status = DownloadStatus.PAUSED, bytesPerSecond = 0)
                                else current
                            }
                        }
                    }
                    if (gone) {
                        removed++
                        DownloadNotifications.dismiss(appContext, id)
                    }
                    if (!fileDeleted) failed++
                }
            } finally {
                // Settled even when one record threw: whatever already left memory has to reach
                // the snapshot, exactly as the per-record deletes it replaces would have left it.
                if (removed > 0) releaseUnusedDirectoryGrants()
                persistMetadata(durable = true)
                publishSnapshots()
                refresh()
                accepted.forEach { (id, writerLock) ->
                    deleting.remove(id)
                    removeTransferLockIfIdle(id, writerLock)
                }
            }
            withContext(Dispatchers.Main.immediate) {
                onComplete(DownloadDeleteResult(removed, failed))
            }
        }
    }

    /** Pausing keeps validated partial bytes; cancellation removes the whole task. */
    fun pause(id: Long) = pause(listOf(id))

    internal fun pause(ids: List<Long>, serviceStopped: Boolean = false) {
        if (closed) return
        if (!isMetadataReady() && isMainThread()) {
            transferScope.launch {
                awaitMetadataLoaded()
                pause(ids, serviceStopped)
            }
            return
        }
        awaitMetadataLoaded()
        val paused = mutableListOf<Long>()
        synchronized(taskLock) {
            if (closed) return
            for (id in ids) {
                val current = metadata[id] ?: continue
                if (current.backend != DownloadBackend.LOCAL || !current.status.active) continue
                metadata[id] = when {
                    canContinue(current) -> current.copy(status = DownloadStatus.PAUSED)
                    serviceStopped && current.identity.isPrivate && !isPageFile(current) ->
                        current.copy(status = DownloadStatus.FAILED, failure = DownloadFailure.CANNOT_RESUME)
                    else -> continue
                }
                responses.remove(id)?.close()
                interrupted.remove(id)
                jobs[id]?.cancel()
                paused.add(id)
            }
            if (paused.isEmpty()) return
        }
        // The paused state has to reach preferences before this returns: a lost pause comes back
        // as an interrupted record that resumes on its own at the next start.
        persistChanges(paused)
        publishSnapshots()
    }

    /** Only tasks interrupted while running are resumed automatically, once foregrounded. */
    fun resumeInterrupted() {
        resumeRequested.set(true)
        if (metadataReady.count > 0L) return
        if (!resumeRequested.compareAndSet(true, false)) return
        retry(interrupted.toList().filter { interrupted.remove(it) && it !in fromPageTasks })
    }

    /** Worker-thread / post-`metadataReady` synchronous retry; UI callers should gate with [afterMetadataLoaded]. */
    fun retry(id: Long): Long? {
        awaitMetadataLoaded()
        return restart(id)
    }

    /**
     * Queue resumable tasks together. Redownloads and legacy replacements create new records.
     * Worker-thread / post-`metadataReady` synchronous retry; UI callers should gate with [afterMetadataLoaded].
     */
    internal fun retry(ids: List<Long>): Boolean {
        awaitMetadataLoaded()
        return synchronized(taskLock) {
            val queued = mutableListOf<Long>()
            var accepted = true
            for (id in ids) {
                if (restart(id, batch = queued) == null) accepted = false
            }
            if (queued.isNotEmpty()) {
                persistChanges(queued)
                publishSnapshots()
                queued.forEach { launchTransfer(it) }
            }
            accepted
        }
    }

    /** Private cookies are obtained for the new URL from the requesting browser session. */
    suspend fun updateLink(id: Long, url: String, privateCookieFor: suspend (String) -> Result<String?>): Boolean {
        if (!isMetadataReady()) withContext(Dispatchers.IO) { awaitMetadataLoaded() }
        val clean = validHttpUrl(url) ?: return false
        if (!canUpdateLink(id)) return false
        val privateCookie = if (metadata[id]?.identity?.isPrivate == true) {
            privateCookieFor(clean).getOrElse { return false }
        } else null
        return withContext(Dispatchers.IO) { restart(id, clean, privateCookie) != null }
    }

    /** Read the checkpoint on demand, never while publishing progress snapshots. */
    suspend fun canUpdateLink(id: Long): Boolean = withContext(Dispatchers.IO) {
        awaitMetadataLoaded()
        val entry = metadata[id] ?: return@withContext false
        canUpdateLink(entry) && DownloadCheckpoint.read(temporaryDirectory(id), entry.url) != null
    }

    private data class ReplacementLink(val url: String, val cookie: String?)

    private fun canUpdateLink(entry: DownloadMetadata): Boolean =
        !entry.recordOnly &&
        entry.backend == DownloadBackend.LOCAL && entry.identity.canResumeIn(sessionIdentity) &&
            entry.status in setOf(DownloadStatus.PAUSED, DownloadStatus.FAILED) &&
            validHttpUrl(entry.url) != null && !HlsDownloadEngine.handles(entry.url, entry.mimeType)

    private fun restart(id: Long, replacementUrl: String? = null, privateCookie: String? = null,
        batch: MutableList<Long>? = null): Long? = synchronized(taskLock) {
        if (closed || id in deleting) return null
        val old = metadata[id] ?: return null
        if (old.recordOnly) return null
        if (replacementUrl != null && (!canUpdateLink(old) || HlsDownloadEngine.handles(replacementUrl, old.mimeType))) return null
        // A page file can never be fetched again: its bytes were handed over by the document that
        // built them and that document is gone. Offering a resume would only produce a failure.
        if (isPageFile(old)) return null
        if (!old.identity.canResumeIn(sessionIdentity)) return null
        if (old.status !in setOf(DownloadStatus.COMPLETED, DownloadStatus.FAILED, DownloadStatus.PAUSED)) return null
        val destination = if (old.destinationMode == DownloadDestinationMode.CUSTOM_DIRECTORY &&
            !DownloadSettingsRepository.hasWritableGrant(appContext, old.customTreeUri)
        ) settingsRepository.load().destination()
        else DownloadDestination(old.destinationMode, old.customTreeUri, old.destinationLabel)
        if (old.status == DownloadStatus.COMPLETED || old.backend == DownloadBackend.LEGACY_SYSTEM) {
            // A new generation never owns/deletes the old file or record. Active copies
            // still coalesce so repeated taps cannot create parallel identical transfers.
            // A task of another session may be viewed, but cannot borrow this one's identity.
            val replacingLegacy = old.backend == DownloadBackend.LEGACY_SYSTEM && old.status != DownloadStatus.COMPLETED
            val cookie = cookieFor(old)
            return when (val outcome = enqueueOrGetExisting(
                old.url, old.userAgent, old.contentDisposition, old.mimeType, old.referer,
                isPrivate = old.identity.isPrivate, cookieHeader = cookie, newCopy = true,
                filename = old.filename,
                destination = destination,
                replacingLegacyId = if (replacingLegacy) id else null,
            )) {
                is EnqueueOutcome.Started -> outcome.id.also { if (replacingLegacy) cancel(id) }
                is EnqueueOutcome.Existing -> outcome.id
                EnqueueOutcome.Rejected -> null
            }
        }
        val replacement = replacementUrl?.let {
            ReplacementLink(it, if (old.identity.isPrivate) sanitizeHeader(privateCookie, MAX_COOKIE_LENGTH)
                else cookieFor(old.copy(url = it)))
        }
        val cookie = cookieFor(old)
        if (!metadata.replace(id, old, old.copy(
                status = DownloadStatus.QUEUED,
                destinationMode = destination.mode,
                customTreeUri = destination.treeUri,
                destinationLabel = destination.label,
                cookie = cookie,
                bytesPerSecond = 0,
                failure = null,
                // The handed-over response has been consumed or closed. Retry now owns a
                // normal HTTP transfer, so it can resume and recover across process death.
                responseBacked = false,
            ))) return null
        val previous = jobs[id]
        previous?.cancel()
        if (batch != null) {
            batch.add(id)
            return id
        }
        launchTransfer(id, replacement)
        persistChanges(listOf(id))
        publishSnapshots()
        id
    }

    private fun launchTransfer(id: Long, replacement: ReplacementLink? = null) = synchronized(taskLock) {
        if (closed || id in deleting || metadata[id]?.status?.active != true) return@synchronized
        val writerLock = transferLocks.computeIfAbsent(id) { Mutex() }
        val job = transferScope.launch(start = CoroutineStart.LAZY) {
            writerLock.withLock {
                val entry = metadata[id]
                if (entry?.status?.active == true) {
                    val response = responses[id]
                    val host = (replacement?.url ?: entry.url).toUri().host.orEmpty()
                    if (response == null) {
                        awaitNetwork(id, entry.unmeteredOnly)
                        tasks.acquire(host).use {
                            if (metadata[id]?.status?.active == true) performDownload(id, replacement)
                        }
                    } else {
                        // Bound only the acquisition, never the transfer. A response already
                        // accepted by the user must not silently turn into another GET.
                        var lease: ConcurrencyBudget.Lease? = null
                        try {
                            val allowed = networkAllowed(entry.unmeteredOnly, response.network)
                            // Store the lease inside the timeout: cancellation after acquire
                            // returns must still release it in finally.
                            val acquired = allowed && response.unavailable.value == null && withTimeoutOrNull(5_000) {
                                lease = tasks.acquire(host)
                                true
                            } == true
                            if (!acquired) response.discard(if (allowed) DownloadResponse.Unavailable.EXPIRED else DownloadResponse.Unavailable.NETWORK)
                            if (metadata[id]?.status?.active == true) performDownload(id)
                        } finally { lease?.close() }
                    }
                }
            }
        }
        jobs[id] = job
        job.invokeOnCompletion {
            jobs.remove(id, job)
            removeTransferLockIfIdle(id, writerLock)
        }
        if (startTransferService()) job.start() else pause(listOf(id), serviceStopped = true)
    }

    /** Called off the UI thread; only completed, readable content URIs may leave the app. */
    fun fileToOpen(id: Long): DownloadOpenResult {
        if (closed) return DownloadOpenResult.Unavailable
        awaitMetadataLoaded()
        val entry = metadata[id] ?: return DownloadOpenResult.Unavailable
        DownloadNotifications.dismiss(appContext, id)
        val completed = if (entry.backend == DownloadBackend.LEGACY_SYSTEM) {
            try { queryLegacy(entry)?.status == DownloadStatus.COMPLETED }
            catch (_: RuntimeException) { return DownloadOpenResult.Unavailable }
        } else entry.status == DownloadStatus.COMPLETED
        if (!completed) return DownloadOpenResult.NotCompleted
        val uri = when (entry.backend) {
            DownloadBackend.LEGACY_SYSTEM -> runCatching { legacyManager.getUriForDownloadedFile(id) }.getOrNull()
            DownloadBackend.LOCAL -> entry.destinationUri?.toUri()
        } ?: return DownloadOpenResult.Unavailable
        return DownloadFiles.inspect(appContext, uri, entry.filename)
    }

    /**
     * Called when Android's foreground-service time budget expires.
     *
     * Ordinary transfers pause, which costs nothing because their bytes can be fetched again. A page
     * file is left alone — [pause] refuses it, and for the right reason: the document that holds its
     * bytes cannot hand them over twice, so stopping it would delete data the user already accepted
     * for a transfer nothing could continue. The pump ends the task by itself when the page stops
     * delivering, which is also the only outcome a stopped transfer could have had.
     */
    fun pauseActiveTransfers() {
        if (!isMetadataReady()) return
        val active = metadata.values.filter { it.backend == DownloadBackend.LOCAL && it.status.active }.map { it.id }
        if (active.isNotEmpty()) pause(active, serviceStopped = true)
    }

    /** Refreshes only legacy DownloadManager records; local tasks publish their own state. */
    @Synchronized
    fun refresh() {
        if (closed || metadataReady.count > 0L || refreshJob?.isActive == true) return
        refreshJob = transferScope.launch {
            val legacyEntries = metadata.values
                .filter { it.backend == DownloadBackend.LEGACY_SYSTEM }
            val next = try {
                legacyEntries.mapNotNull(::queryLegacy).sortedByDescending { it.timestamp }
            } catch (error: RuntimeException) {
                // A failed system query cannot establish which records were removed.
                Log.w(TAG, "Could not refresh system downloads", error)
                return@launch
            }
            var statusChanged = false
            for (item in next) metadata.computeIfPresent(item.id) { _, entry ->
                if (entry.status == item.status) entry else {
                    statusChanged = true
                    entry.copy(status = item.status)
                }
            }
            val present = next.mapTo(HashSet()) { it.id }
            if (metadata.keys.removeIf { id ->
                    metadata[id]?.backend == DownloadBackend.LEGACY_SYSTEM && id !in present
                } || statusChanged
            ) {
                // The system download manager is the source of truth for these records and the
                // poll repeats, so this mirror queues instead of waiting for the writer.
                persistMetadata(durable = false)
            }
            legacySnapshot = next
            publishSnapshots()
        }
    }

    /** Worker-thread teardown: blocks until in-flight metadata restoration completes. */
    override fun close() {
        awaitMetadataLoaded()
        // A finishing transfer takes taskLock to publish its terminal state, so closing under the
        // same lock keeps the record and the job from disagreeing about the last write.
        val sources = synchronized(taskLock) {
            if (closed) return
            closed = true
            settingsObserver.close()
            jobs.values.forEach(Job::cancel)
            jobs.clear()
            responses.values.forEach { it.close() }
            responses.clear()
            metadata.replaceAll { _, entry ->
                if (entry.backend == DownloadBackend.LOCAL &&
                    entry.status.active
                ) {
                    entry.copy(status = DownloadStatus.PAUSED)
                } else {
                    entry
                }
            }
            pageFileSources.toMap().also { pageFileSources.clear() }
        }
        sources.forEach { (id, source) -> source.cancel(id) }
        persistMetadata(durable = true)
        monitorJob?.cancel()
        refreshJob?.cancel()
        transferScope.cancel()
        runCatching { appContext.unregisterReceiver(completionReceiver) }
    }

    private fun networkAllowed(unmeteredOnly: Boolean, responseNetwork: android.net.Network? = null): Boolean {
        val connectivity = appContext.getSystemService(android.net.ConnectivityManager::class.java)
        val network = responseNetwork ?: connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (!unmeteredOnly || capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    private fun updateTransfer(id: Long, owner: Job, update: (DownloadMetadata) -> DownloadMetadata) =
        synchronized(taskLock) {
            if (jobs[id] === owner) metadata.computeIfPresent(id) { _, value -> update(value) }
        }

    private suspend fun awaitNetwork(id: Long, unmeteredOnly: Boolean) {
        val owner = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[Job])
        owner.ensureActive()
        if (networkAllowed(unmeteredOnly)) return
        updateNetworkStatus(id, owner, DownloadStatus.WAITING_NETWORK)
        do {
            delay(1500)
        } while (!networkAllowed(unmeteredOnly))
        updateNetworkStatus(id, owner, DownloadStatus.QUEUED)
    }

    private fun updateNetworkStatus(id: Long, owner: Job, status: DownloadStatus) {
        var changed = false
        updateTransfer(id, owner) { entry ->
            if (entry.status.active && entry.status != status) {
                changed = true
                entry.copy(status = status)
            } else entry
        }
        if (changed) publishSnapshots()
    }

    private suspend fun <T> retryTransfer(id: Long, unmeteredOnly: Boolean, action: suspend () -> T): T {
        var retries = 0
        val owner = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[Job])
        while (true) {
            awaitNetwork(id, unmeteredOnly)
            updateTransfer(id, owner) { value -> if (value.status.active) value.copy(status = DownloadStatus.DOWNLOADING) else value }
            publishSnapshots()
            try { return action() } catch (error: java.io.IOException) {
                if (error is DownloadStorageException) throw error
                if (error is DownloadLinkMismatch) throw error
                if (error is UnsupportedHlsException) throw error
                if (error is DownloadHttpException && !error.isTransient) throw error
                if (error is DownloadFtpException && !error.isTransient) throw error
                if (++retries > 2) throw error
                updateTransfer(id, owner) { value -> if (value.status.active) value.copy(status = DownloadStatus.QUEUED, bytesPerSecond = 0) else value }
                publishSnapshots()
                delay(1000L shl (retries - 1))
            }
        }
    }

    /**
     * Publishes verified temporary parts and marks [id] complete.
     *
     * This is the half of a download that has nothing to do with where the bytes came from: the parts
     * are already on disk and validated, and what is left is opening the destination, copying them in,
     * recording the result or deleting the file again if the record vanished underneath us. Both
     * transfer kinds share it — [performDownload] after the engine fetched segments, and
     * [finishPageFileLocked] after the page handed slices over.
     *
     * The caller owns the terminal state of its own coroutine ([jobs], temporary cleanup); this only
     * moves the task through SAVING to COMPLETED.
     */
    private suspend fun publishParts(
        id: Long,
        parts: List<File>,
        totalBytes: Long,
        actualThreads: Int,
        /** Cleared once published: a page file has no address to redownload from. */
        clearSource: Boolean,
        /**
         * The transfer publishing these bytes.
         *
         * A pause followed immediately by a retry replaces the job but keeps the task id, and the
         * retry reuses the same temporary directory. The previous transfer therefore has to prove
         * it is still the one that owns the record before it marks anything SAVING or COMPLETED:
         * without that, a transfer that had just been superseded published its stale parts under
         * the new task, set it COMPLETED, and then deleted the directory the new transfer was
         * about to write into.
         */
        owner: Job,
        hlsContainer: HlsContainer? = null,
    ) {
        synchronized(taskLock) {
            metadata.computeIfPresent(id) { _, current ->
                if (jobs[id] !== owner || !current.status.active) current
                else current.copy(status = DownloadStatus.SAVING)
            }
        }
        publishSnapshots()
        // Superseded while finishing: the retry owns the record now, and writing here would
        // overwrite its state and publish bytes that belong to the transfer it replaced.
        if (jobs[id] !== owner) return
        val current = metadata[id] ?: return
        val published = destinationWriter.publish(
            settings = DownloadSettings(
                destinationMode = current.destinationMode,
                customTreeUri = current.customTreeUri,
                customDirectoryLabel = current.destinationLabel,
                threadCount = current.configuredThreadCount,
            ),
            preferredName = hlsContainer?.filename(current.filename) ?: current.filename,
            mimeType = hlsContainer?.mimeType ?: current.mimeType,
            parts = parts,
            onProgress = { percent ->
                synchronized(taskLock) {
                    metadata.computeIfPresent(id) { _, latest ->
                        if (jobs[id] !== owner || latest.status != DownloadStatus.SAVING) latest
                        else latest.copy(savingProgress = percent)
                    }
                }
                publishProgress()
            },
        )
        var accepted = false
        synchronized(taskLock) {
            metadata.computeIfPresent(id) { _, latest ->
                if (jobs[id] !== owner || latest.status != DownloadStatus.SAVING ||
                    (clearSource && pageFileFailures.containsKey(id))) latest
                else {
                    accepted = true
                    latest.copy(
                        filename = published.displayName,
                        outputMimeType = hlsContainer?.mimeType,
                        destinationUri = published.uri.toString(),
                        status = DownloadStatus.COMPLETED,
                        cookie = latest.cookie.takeIf { latest.identity.isPrivate && latest.identity == sessionIdentity },
                        referer = if (clearSource) null else latest.referer,
                        bytesDownloaded = totalBytes,
                        totalBytes = totalBytes,
                        actualThreadCount = actualThreads,
                    )
                }
            }
        }
        // Cancellation can remove metadata between publishing and the atomic update. Never leave an
        // untracked file behind in that race.
        if (!accepted) destinationWriter.delete(published.uri.toString())
    }

    private suspend fun performDownload(id: Long, replacement: ReplacementLink? = null) {
        var entry = metadata[id] ?: return
        val response = responses[id]
        val tempDirectory = temporaryDirectory(id)
        val transferJob = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[Job])
        var sampleTime = android.os.SystemClock.elapsedRealtime()
        var sampleBytes = entry.bytesDownloaded
        try {
            val onProgress: (Long, Long, Int) -> Unit = { downloaded, total, actualThreads ->
                    synchronized(taskLock) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        val duration = now - sampleTime
                        val rate = if (duration >= 300 && downloaded >= sampleBytes) (downloaded - sampleBytes) * 1000 / duration else null
                        if (duration >= 300) { sampleTime = now; sampleBytes = downloaded }
                        metadata.computeIfPresent(id) { _, current ->
                            if (jobs[id] !== transferJob || current.status != DownloadStatus.DOWNLOADING) current
                            else current.copy(
                            bytesDownloaded = downloaded.coerceAtLeast(0L),
                            totalBytes = total.coerceAtLeast(0L),
                            actualThreadCount = actualThreads.coerceAtLeast(1),
                            bytesPerSecond = rate ?: current.bytesPerSecond,
                            )
                        }
                    }
                    publishProgress()
                    val now = android.os.SystemClock.elapsedRealtime()
                    val previous = lastProgressPersist.get()
                    if (now - previous > PROGRESS_PERSIST_INTERVAL_MS &&
                        lastProgressPersist.compareAndSet(previous, now)
                    ) {
                        // A byte checkpoint is not a state a restart must not contradict: the
                        // record keeps its status and the transfer re-reads its own checkpoint.
                        persistMetadata(durable = false)
                    }
                }
            val payload = if (replacement != null) {
                val referer = com.purebrowser.tabs.MediaNavigation.create(replacement.url, entry.referer)?.referer
                val headers = DownloadRequestHeaders(entry.userAgent, replacement.cookie, referer)
                val (checkpoint, entityUrl) = retryTransfer(id, entry.unmeteredOnly) {
                    engine.replacementCheckpoint(entry.url, replacement.url, headers, tempDirectory)
                }
                // The per-task writer lock serializes file changes. Keep fsync out of the
                // global task lock so unrelated UI requests can proceed during the write.
                transferJob.ensureActive()
                checkpoint.stage(tempDirectory)
                synchronized(taskLock) {
                    transferJob.ensureActive()
                    if (jobs[id] !== transferJob) throw CancellationException()
                    entry = requireNotNull(metadata[id]).copy(url = replacement.url, cookie = replacement.cookie, referer = referer)
                    checkpoint.commit(tempDirectory)
                    metadata[id] = entry
                }
                persistMetadata(durable = true)
                publishSnapshots()
                // Checkpoint switch is already committed; only retry the resumed transfer.
                retryTransfer(id, entry.unmeteredOnly) {
                    engine.resumeReplacement(entry.url, headers, tempDirectory, checkpoint, entityUrl, onProgress)
                }
            } else if (response != null) {
                if (!networkAllowed(entry.unmeteredOnly, response.network)) response.discard(DownloadResponse.Unavailable.NETWORK)
                if (!response.start()) throw java.io.IOException("The original download response is no longer available")
                synchronized(taskLock) {
                    metadata.computeIfPresent(id) { _, current ->
                        if (jobs[id] === transferJob && current.status.active)
                            current.copy(status = DownloadStatus.DOWNLOADING) else current
                    }
                }
                if (HlsDownloadEngine.handles(entry.url, entry.mimeType)) {
                    if (!response.wholeResponse) throw java.io.IOException("Partial playlist response cannot be downloaded")
                    // The handed-over body is the playlist itself. Only the playlist is one-shot:
                    // the segments behind it are ordinary requests. Keeping its text means a pause
                    // and continue does not need the consumed response or a new request.
                    val playlist = response.use { HlsDownloadEngine.playlistText(it.body) }
                    if (!entry.identity.isPrivate) {
                        if (!tempDirectory.mkdirs() && !tempDirectory.isDirectory) {
                            throw DownloadStorageException("Unable to create download temporary directory")
                        }
                        HlsDownloadEngine.writeAtomically(File(tempDirectory, HlsDownloadEngine.PLAYLIST_NAME), playlist)
                    }
                    synchronized(taskLock) {
                        metadata.computeIfPresent(id) { _, current ->
                            if (jobs[id] !== transferJob || !entry.identity.canResumeIn(sessionIdentity)) current
                            else {
                                if (entry.identity.isPrivate) privatePlaylists[id] = playlist
                                current.copy(responseBacked = false)
                            }
                        }
                    }
                    persistMetadata(durable = true)
                    retryTransfer(id, entry.unmeteredOnly) {
                        hls.downloadHandedOver(
                            url = entry.url,
                            headers = DownloadRequestHeaders(entry.userAgent, entry.cookie, entry.referer),
                            tempDirectory = tempDirectory,
                            onProgress = onProgress,
                            playlistText = playlist,
                        )
                    }
                } else engine.downloadResponse(response, tempDirectory, onProgress)
            } else retryTransfer(id, entry.unmeteredOnly) {
                val keptPlaylist = File(tempDirectory, HlsDownloadEngine.PLAYLIST_NAME)
                val retained = privatePlaylists[id]
                if (HlsDownloadEngine.handles(entry.url, entry.mimeType) && (retained != null || !entry.identity.isPrivate && keptPlaylist.isFile)) {
                    hls.downloadHandedOver(
                        url = entry.url,
                        headers = DownloadRequestHeaders(entry.userAgent, entry.cookie, entry.referer),
                        tempDirectory = tempDirectory,
                        onProgress = onProgress,
                        playlistText = retained ?: localStorage("Unable to read retained HLS playlist") { keptPlaylist.readText() },
                    )
                } else transportFor(entry.url, entry.mimeType).download(
                    url = entry.url,
                    headers = DownloadRequestHeaders(entry.userAgent, entry.cookie, entry.referer),
                    requestedThreads = entry.configuredThreadCount,
                    tempDirectory = tempDirectory,
                    onProgress = onProgress,
                )
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            publishParts(id, payload.parts, payload.totalBytes, payload.actualThreadCount, clearSource = false,
                owner = transferJob, hlsContainer = payload.hlsContainer)
        } catch (cancelled: CancellationException) {
            // An explicit cancel removes metadata first. close() changes surviving entries to
            // PAUSED, so there is no state to publish from this coroutine.
            throw cancelled
        } catch (error: Exception) {
            // A transfer exception can name the host and port it failed to reach.
            Log.e(TAG, "Download failed: $id (${error.javaClass.simpleName})")
            synchronized(taskLock) {
                metadata.computeIfPresent(id) { _, current ->
                    if (jobs[id] === transferJob && current.status.active)
                        current.copy(status = DownloadStatus.FAILED, failure = when {
                            error is DownloadLinkMismatch -> DownloadFailure.CANNOT_RESUME
                            error is UnsupportedHlsException -> DownloadFailure.UNSUPPORTED
                            current.status == DownloadStatus.SAVING || error is SecurityException ||
                                error is DownloadStorageException -> DownloadFailure.STORAGE
                            response?.wholeResponse == false -> DownloadFailure.SOURCE_UNAVAILABLE
                            response?.unavailable?.value != null -> DownloadFailure.SOURCE_UNAVAILABLE
                            error is DownloadHttpException -> when (error.code) {
                                401, 403 -> DownloadFailure.AUTHORIZATION
                                404, 410 -> DownloadFailure.NOT_FOUND
                                else -> DownloadFailure.SERVER
                            }
                            error is DownloadFtpException -> if (error.code == 530 || error.code == 532)
                                DownloadFailure.AUTHORIZATION else DownloadFailure.SERVER
                            else -> DownloadFailure.NETWORK
                        }) else current
                }
            }
        } finally {
            if (response != null) {
                responses.remove(id, response)
                response.close()
            }
            finishTransfer(id, transferJob)
        }
    }

    private fun isRecoverableStorageFailure(cause: Throwable?): Boolean = when (cause) {
        is java.io.IOException,
        is org.json.JSONException,
        is SecurityException,
        is android.database.SQLException,
        is android.os.RemoteException -> true
        else -> false
    }

    private suspend fun finishTransfer(id: Long, owner: Job) {
        val latest = metadata[id] ?: return cleanupTemporaryFiles(id)
        if (jobs[id] !== owner || latest.status == DownloadStatus.PAUSED) return
        val completed = latest.status == DownloadStatus.COMPLETED
        try {
            persistMetadata(confirmed = completed)
        } catch (error: java.util.concurrent.ExecutionException) {
            val cause = error.cause
            if (cause is CancellationException) throw cause
            if (cause is Error) throw cause
            Log.e(TAG, "Unable to confirm download record: $id (${cause?.javaClass?.simpleName})", error)
            // A failed commit restores the previous snapshot. Overlay the current row so a
            // transient storage failure need not restart a file that was already published, and
            // still publish and announce the terminal state the task actually reached.
            if (completed && isRecoverableStorageFailure(cause) && jobs[id] === owner && metadata[id] === latest) {
                try {
                    persistChanges(listOf(id))
                } catch (retryError: Exception) {
                    if (retryError is CancellationException) throw retryError
                    Log.e(TAG, "Unable to overlay download record: $id (${retryError.javaClass.simpleName})", retryError)
                }
            }
        }
        if (completed) cleanupTemporaryFiles(id)
        publishSnapshots()
        if (jobs[id] !== owner || metadata[id] !== latest) return
        if (completed) DownloadNotifications.completed(appContext, localItem(latest))
        else if (latest.status == DownloadStatus.FAILED && latest.failure in LINK_FAILURES &&
            // The prompt is only actionable when the details sheet can actually offer link
            // replacement: same session, HTTP(S) task, and partial bytes this task still owns.
            withContext(NonCancellable + Dispatchers.IO) { DownloadCheckpoint.read(temporaryDirectory(id), latest.url) != null } &&
            synchronized(taskLock) {
                jobs[id] === owner && metadata[id] === latest && !isPageFile(latest) && canUpdateLink(latest)
            }
        ) {
            DownloadNotifications.needsLink(appContext, localItem(latest))
        }
    }

    private fun queryLegacy(entry: DownloadMetadata): DownloadItem? {
        val cursor = checkNotNull(legacyManager.query(DownloadManager.Query().setFilterById(entry.id))) {
            "System downloads unavailable"
        }
        cursor.use {
            if (!it.moveToFirst()) return null
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val downloaded = it.getLong(
                it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
            ).coerceAtLeast(0L)
            val total = it.getLong(
                it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
            ).coerceAtLeast(0L)
            val mapped = when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> DownloadStatus.COMPLETED
                DownloadManager.STATUS_FAILED -> DownloadStatus.FAILED
                DownloadManager.STATUS_PAUSED -> DownloadStatus.PAUSED
                else -> DownloadStatus.DOWNLOADING
            }
            return DownloadItem(
                id = entry.id,
                filename = entry.filename,
                url = entry.url,
                status = mapped,
                mimeType = entry.mimeType,
                progress = progress(downloaded, total),
                bytesDownloaded = downloaded,
                totalBytes = total,
                timestamp = entry.timestamp,
                threadCount = 1,
                destinationLabel = SYSTEM_DIRECTORY_LABEL,
                // Identity decides these two here as well: a migrated private record must not be
                // offered a resume the manager refuses, and must not have its filename read out.
                showsFilenameInNotification = entry.identity.showsFilenameInNotification,
                canResume = entry.identity.canResumeIn(sessionIdentity),
                sourceUrl = entry.url.takeIf { entry.identity.canResumeIn(sessionIdentity) }?.let(DownloadValidation::redactCredentials),
            )
        }
    }

    private fun canContinue(entry: DownloadMetadata): Boolean =
        !entry.recordOnly && !isPageFile(entry) && entry.identity.canResumeIn(sessionIdentity)

    private fun localItem(entry: DownloadMetadata): DownloadItem = DownloadItem(
        id = entry.id,
        filename = entry.filename,
        url = entry.url,
        status = entry.status,
        progress = progress(entry.bytesDownloaded, entry.totalBytes),
        bytesDownloaded = entry.bytesDownloaded,
        totalBytes = entry.totalBytes,
        timestamp = entry.timestamp,
        threadCount = entry.actualThreadCount,
        destinationLabel = entry.destinationLabel,
        canPause = canContinue(entry),
        bytesPerSecond = entry.bytesPerSecond,
        savingProgress = entry.savingProgress,
        showsFilenameInNotification = entry.identity.showsFilenameInNotification,
        canResume = canContinue(entry),
        requiresNewRequest = entry.responseBacked,
        sourceUrl = entry.url.takeIf { it.isNotEmpty() && !isPageFile(entry) && entry.identity.canResumeIn(sessionIdentity) }?.let(DownloadValidation::redactCredentials),
        failure = entry.failure,
        mimeType = entry.outputMimeType ?: entry.mimeType,
        recordOnly = entry.recordOnly,
    )

    private fun publishSnapshots() = synchronized(metadataLock) {
        if (closed || metadataReady.count > 0L) return@synchronized
        val local = metadata.values
            .filter { it.backend == DownloadBackend.LOCAL }
            .map(::localItem)
        val validLegacyIds = metadata.values
            .filter { it.backend == DownloadBackend.LEGACY_SYSTEM }
            .mapTo(HashSet()) { it.id }
        val all = (local + legacySnapshot.filter { it.id in validLegacyIds })
            .sortedWith(downloadOrder)
        activeIndices.clear()
        all.forEachIndexed { index, item -> if (item.status.active) activeIndices[item.id] = index }
        _downloads.value = all
        _activeTransfers.value = local
            .filter { it.status.active }
            .sortedWith(downloadOrder)
    }

    /** Progress never changes sort order. Copy list references only if a live row changed. */
    private fun updateProgressRows() = synchronized(metadataLock) {
        if (closed) return@synchronized
        var rows: MutableList<DownloadItem>? = null
        val active = _activeTransfers.value.map { previous ->
            val entry = metadata[previous.id]?.takeIf { it.status.active } ?: return@map previous
            val next = localItem(entry)
            if (next == previous) return@map previous
            val updated = rows ?: _downloads.value.toMutableList().also { rows = it }
            updated[activeIndices.getValue(previous.id)] = next
            next
        }
        rows?.let {
            _downloads.value = it
            _activeTransfers.value = active
        }
    }

    /** Coalesce ticks from all writers. Structural and terminal changes publish immediately. */
    private fun publishProgress() {
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = lastProgressPublish.get()
        if (now - previous >= PROGRESS_PUBLISH_INTERVAL_MS && lastProgressPublish.compareAndSet(previous, now)) {
            updateProgressRows()
            return
        }
        if (!progressPublishScheduled.compareAndSet(false, true)) return
        transferScope.launch {
            delay(PROGRESS_PUBLISH_INTERVAL_MS)
            progressPublishScheduled.set(false)
            lastProgressPublish.set(android.os.SystemClock.elapsedRealtime())
            updateProgressRows()
        }
    }

    private fun deleteStoredFile(entry: DownloadMetadata): Boolean = when (entry.backend) {
        DownloadBackend.LEGACY_SYSTEM -> try {
            if (legacyManager.remove(entry.id) > 0) true
            else queryLegacy(entry) == null
        } catch (_: RuntimeException) {
            false
        }
        DownloadBackend.LOCAL -> destinationWriter.delete(entry.destinationUri)
    }

    private fun uniqueFilename(candidate: String): String {
        val names = metadata.values.mapTo(HashSet()) { it.filename }
        val maxAttempts = (names.size + 1).coerceAtLeast(1)
        FilenameParser.uniqueName(candidate, maxAttempts = maxAttempts, exists = names::contains)?.let { return it }
        var index = 1
        while (true) {
            val fallback = "download ($index)"
            if (fallback !in names) return fallback
            index++
        }
    }

    /**
     * Records only: never exports credentials, device grants or partial transfer files.
     * Worker-thread only: blocks until `metadataReady` completes.
     */
    fun exportRecords(): org.json.JSONArray {
        awaitMetadataLoaded()
        val snapshot = synchronized(taskLock) {
            metadata.values.sortedByDescending { it.timestamp }.map { entry ->
                Triple(
                    entry,
                    isPageFile(entry),
                    if (entry.backend == DownloadBackend.LEGACY_SYSTEM) null else localItem(entry),
                )
            }
        }
        return org.json.JSONArray().apply {
            snapshot.forEach { (entry, pageFile, precomputed) ->
                val item = precomputed ?: queryLegacy(entry) ?: return@forEach
                put(org.json.JSONObject().put("filename", entry.filename)
                    .put("url", if (entry.identity.persistSourceUrl && !pageFile)
                        DownloadValidation.redactCredentials(entry.url) else "")
                    .put("private", entry.identity.isPrivate).put("status", item.status.name)
                    .put("bytes", item.bytesDownloaded).put("total", item.totalBytes)
                    .put("timestamp", entry.timestamp).put("mime", entry.outputMimeType ?: entry.mimeType)
                    .put("directory", item.destinationLabel))
            }
        }
    }

    /** Worker-thread only: blocks until `metadataReady` completes. */
    fun canImportRecords(): Boolean {
        awaitMetadataLoaded()
        return synchronized(taskLock) {
            jobs.isEmpty() && deleting.isEmpty() && metadata.values.none { it.status.active }
        }
    }

    /** Worker-thread only: blocks until `metadataReady` completes. */
    fun importRecords(records: org.json.JSONArray) {
        awaitMetadataLoaded()
        synchronized(taskLock) {
            check(canImportRecords()) { "Finish or pause downloads before restoring a backup" }
            val restored = DownloadMetadataStore.importedRecords(records, ::createLocalId)
            synchronized(metadataLock) {
                metadataStore.save(restored, confirmed = true)
                val replacedIds = metadata.keys.toList()
                metadata.clear()
                restored.forEach { metadata[it.id] = it }
                interrupted.clear()
                legacySnapshot = emptyList()
                publishSnapshots()
                transferScope.launch {
                    // One grant sweep for the whole replacement; every removed task still dismisses its
                    // own notification and deletes its own temporary files.
                    releaseUnusedDirectoryGrants()
                    replacedIds.forEach { cleanupRemovedTaskFiles(it) }
                }
            }
        }
    }

    private fun restoreMetadata() {
        val restored = metadataStore.load()
        restored.entries.forEach { metadata[it.id] = it }
        interrupted.addAll(restored.interruptedIds)
    }

    /**
     * The cookie a (re)started transfer for [entry] runs with.
     *
     * An ordinary task reads the jar as it starts, so a retry uses the current sign-in. A private
     * task keeps only the cookie its own session captured in memory: it must never acquire the
     * ordinary profile's credentials, and that captured value is what its WebView was using.
     */
    private fun cookieFor(entry: DownloadMetadata): String? = when (entry.identity.cookiePolicy) {
        CookiePolicy.READ_FROM_COOKIE_JAR ->
            sanitizeHeader(runCatching { CookieManager.getInstance().getCookie(entry.url) }.getOrNull(), MAX_COOKIE_LENGTH)
        CookiePolicy.SESSION_ONLY -> entry.cookie
    }

    private fun persistChanges(ids: List<Long>) = synchronized(metadataLock) {
        metadataStore.saveChanges(ids, metadata::get)
    }

    /** Order submissions under the lock, but never hold it while waiting for the encoder. */
    private fun persistMetadata(durable: Boolean = true, confirmed: Boolean = false) {
        val write = synchronized(metadataLock) { metadataStore.saveLater(metadata.values, confirmed) }
        if (durable) write.get()
    }

    private fun startTransferService(): Boolean = runCatching {
        ContextCompat.startForegroundService(appContext, Intent(appContext, DownloadTransferService::class.java))
    }.onFailure { Log.w(TAG, "Unable to start download foreground service", it) }.isSuccess

    private fun createLocalId(): Long {
        while (true) {
            val id = nextLocalId.getAndDecrement()
            if (id < 0L && !metadata.containsKey(id)) return id
        }
    }

    private fun temporaryRoot(): File = File(
        appContext.noBackupFilesDir,
        TEMP_DIRECTORY_NAME,
    )

    private fun temporaryDirectory(id: Long): File = File(temporaryRoot(), id.toString())

    private fun cleanupTemporaryFiles(id: Long) {
        privatePlaylists.remove(id)
        temporaryDirectory(id).deleteRecursively()
    }

    private fun removeTransferLockIfIdle(id: Long, writerLock: Mutex) = synchronized(taskLock) {
        if (jobs[id] == null && !writerLock.isLocked && id !in deleting) transferLocks.remove(id, writerLock)
    }

    private suspend fun cleanupRemovedTask(id: Long) {
        releaseUnusedDirectoryGrants()
        cleanupRemovedTaskFiles(id)
    }

    /** The per-task half of [cleanupRemovedTask]: its notification and its temporary files. */
    private suspend fun cleanupRemovedTaskFiles(id: Long) {
        DownloadNotifications.dismiss(appContext, id)
        val writerLock = transferLocks[id]
        if (writerLock != null) writerLock.withLock { cleanupTemporaryFiles(id) }
        else cleanupTemporaryFiles(id)
        if (writerLock != null) removeTransferLockIfIdle(id, writerLock)
    }

    /** A confirmation owns its selected grant until enqueue or dismissal, including rotation. */
    inner class DirectorySelection internal constructor() : Closeable {
        @Volatile var destination: DownloadDestination? = null
            private set

        suspend fun select(uri: android.net.Uri): DownloadDestination? = withContext(Dispatchers.IO) {
            val caller = kotlinx.coroutines.currentCoroutineContext()
            // DocumentProvider queries can block; pause/cancel must remain independent of them.
            val label = settingsRepository.describeDirectory(uri)
            synchronized(taskLock) {
                // A rotated/dismissed dialog must not apply a selection queued before cancellation.
                caller.ensureActive()
                if (this@DirectorySelection !in pendingDirectories) return@synchronized null
                settingsRepository.keepDirectoryGrant(uri)
                DownloadDestination(DownloadDestinationMode.CUSTOM_DIRECTORY, uri.toString(),
                    label).also {
                        destination = it
                        releaseUnusedDirectoryGrants()
                    }
            }
        }

        override fun close() {
            synchronized(taskLock) { pendingDirectories.remove(this) }
            transferScope.launch { releaseUnusedDirectoryGrants() }
        }
    }

    internal fun directorySelection(): DirectorySelection = synchronized(taskLock) {
        DirectorySelection().also { pendingDirectories.add(it) }
    }

    internal fun releaseUnusedDirectoryGrants() {
        awaitMetadataLoaded()
        synchronized(taskLock) {
            synchronized(com.purebrowser.text.LocalHtmlResources) {
                com.purebrowser.text.LocalHtmlResources.forgetUnused(appContext)
                val resolver = appContext.contentResolver
                val retained = metadata.values.mapNotNullTo(HashSet()) { it.customTreeUri }
                retained += com.purebrowser.text.LocalHtmlResources.retainedTrees(appContext)
                settingsRepository.customTreeUri?.let(retained::add)
                pendingDirectories.mapNotNullTo(retained) { it.destination?.treeUri }
                resolver.persistedUriPermissions.filter { android.provider.DocumentsContract.isTreeUri(it.uri) &&
                    it.uri.toString() !in retained }.forEach { grant ->
                    val flags = (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                        (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                    try {
                        resolver.releasePersistableUriPermission(grant.uri, flags)
                    } catch (_: SecurityException) {
                        Unit
                    }
                }
            }
        }
    }

    internal suspend fun setDefaultDirectory(uri: android.net.Uri?): DownloadSettings = withContext(Dispatchers.IO) {
        val label = uri?.let(settingsRepository::describeDirectory).orEmpty()
        val caller = kotlinx.coroutines.currentCoroutineContext()
        synchronized(taskLock) {
            caller.ensureActive()
            if (uri == null) return@synchronized settingsRepository.useSystemDownloads()
            settingsRepository.keepDirectoryGrant(uri)
            try {
                caller.ensureActive()
                settingsRepository.useCustomDirectory(uri, label)
            } finally {
                releaseUnusedDirectoryGrants()
            }
        }
    }

    private fun cleanupOrphanedTemporaryFiles() {
        releaseUnusedDirectoryGrants()
        // Releases before 0.5.0 treated partial bytes as disposable external cache.
        appContext.externalCacheDir?.let { File(it, TEMP_DIRECTORY_NAME).deleteRecursively() }
        File(appContext.cacheDir, TEMP_DIRECTORY_NAME).deleteRecursively()
        temporaryRoot().listFiles().orEmpty().forEach { directory ->
            val id = directory.name.toLongOrNull()
            if (id == null) { directory.deleteRecursively(); return@forEach }
            val writerLock = synchronized(taskLock) {
                // Startup IO may finish after a new transfer starts or its private session ends.
                // That accepted writer owns cleanup even when its record can no longer resume.
                if (jobs[id] != null || metadata[id]?.status?.active == true) return@forEach
                transferLocks.computeIfAbsent(id) { Mutex() }.also {
                    // Reserve under taskLock so an idle-lock callback cannot detach it before
                    // deletion. A concurrent retry then waits until this IO finishes.
                    if (!it.tryLock()) return@forEach
                }
            }
            try {
                val entry = metadata[id]
                val keep = entry?.backend == DownloadBackend.LOCAL &&
                    entry.status != DownloadStatus.COMPLETED && !isPageFile(entry) &&
                    entry.identity.canResumeIn(sessionIdentity)
                if (!keep) directory.deleteRecursively()
            } finally {
                writerLock.unlock()
                removeTransferLockIfIdle(id, writerLock)
            }
        }
    }

    private fun progress(downloaded: Long, total: Long): Int = if (total > 0L) {
        (downloaded.toDouble() / total * 100).toInt().coerceIn(0, 100)
    } else {
        0
    }

    companion object {
        const val TAG = "DownloadHandler"
        const val TEMP_DIRECTORY_NAME = "browser-downloads"
        const val ACTIVE_POLL_INTERVAL_MS = 750L
        const val IDLE_POLL_INTERVAL_MS = 5_000L
        /**
         * How long the page-file writer waits when its queue is empty.
         *
         * The sink runs on the WebView's thread, so the writer cannot block on a signal it would have
         * to be handed from that thread. It polls instead; a slice arrives well inside this interval,
         * so the poll costs one wake-up per slice and nothing while idle.
         */
        const val PUMP_IDLE_DELAY_MS = 25L
        /** A page that stops delivering chunks must fail instead of pinning a task forever. */
        const val PAGE_FILE_IDLE_TIMEOUT_MS = 60_000L
        const val PAGE_PROGRESS_PUBLISH_INTERVAL_MS = 200L
        const val PROGRESS_PUBLISH_INTERVAL_MS = 100L
        const val PROGRESS_PERSIST_INTERVAL_MS = 10_000L
        /** Failures whose details sheet may offer link replacement when a checkpoint exists. */
        private val LINK_FAILURES = setOf(
            DownloadFailure.AUTHORIZATION, DownloadFailure.NOT_FOUND, DownloadFailure.CANNOT_RESUME,
        )
    }
}
