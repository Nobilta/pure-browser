package com.purebrowser.cloud

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import com.purebrowser.App
import com.purebrowser.backup.SettingsTransfer
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun CloudSyncConfig.backupDue(now: Long = System.currentTimeMillis()): Boolean =
    backupDays in listOf(1, 7) && (lastBackup <= 0 || lastBackup > now || now - lastBackup >= TimeUnit.DAYS.toMillis(backupDays.toLong()))

private fun CloudSyncConfig.syncEnabled() = autoSyncOnStart && bookmarkPath.isNotEmpty() &&
    bookmarkStrategy != CloudBookmarkStrategy.MIRROR && serverUrl.isNotEmpty()

/** Process-owned work does not retain a sheet, its activity or its current tabs. */
internal class CloudTasks(private val app: App) {
    private val repo = CloudSyncSettingsRepository(app)
    private val coordinator by lazy {
        CloudSyncCoordinator(appContext = app, app = app, scope = app.appScope, configRepo = repo,
            secretStore = CloudSecretStore(app), message = {}, onBookmarksChanged = {})
    }
    val changes = MutableStateFlow(0L)
    fun refresh() = changes.update { it + 1 }
    private var lastForeground: Long? = null

    internal val snapshotCache by lazy {
        app.cacheDir.apply {
            val temporary = Regex("""webdav-(?:upload|restore)-[0-9a-f-]{36}\.pb""")
            listFiles { _, name -> temporary.matches(name) }?.forEach { it.delete() }
        }
    }

    fun initialize() {
        app.appScope.launch(Dispatchers.IO) {
            snapshotCache
            CloudJob.schedule(app, repo.load())
        }
    }

    fun observe(library: com.purebrowser.data.BookmarkManager) {
        app.appScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            library.changes.collectLatest {
                val cfg = repo.load()
                if (cfg.syncEnabled() && cfg.bookmarkStrategy == CloudBookmarkStrategy.TWO_WAY) {
                    delay(3000)
                    // Debounce the start only. Never cancel an in-flight conditional write on an edit.
                    app.appScope.launch(Dispatchers.IO) { run(backup = false) }
                }
            }
        }
    }

    fun observe(store: com.purebrowser.password.PasswordStore) {
        app.appScope.launch(Dispatchers.IO) {
            store.state.map { it.protected && it.data != null }.distinctUntilChanged().collectLatest { unlocked ->
                if (unlocked && repo.load().backupDue()) run(backup = true)
            }
        }
    }

    fun foreground() {
        val now = SystemClock.elapsedRealtime()
        if (lastForeground?.let { now - it < 60_000L } == true) return
        lastForeground = now
        app.appScope.launch(Dispatchers.IO) {
            delay(1500)
            if (app.privacyMode.isIncognito || app.privacyMode.isTransitioning) return@launch
            val cfg = repo.load()
            if (cfg.syncEnabled()) run(backup = false)
            if (cfg.backupDue()) run(backup = true)
        }
    }

    suspend fun run(backup: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (app.privacyMode.isIncognito || app.privacyMode.isTransitioning) return@withContext true
        try {
            if (backup) {
                if (repo.load().backupDue()) {
                    coordinator.backupIfDue()
                    refresh()
                }
                true
            } else !repo.load().syncEnabled() || coordinator.runAutomaticSync()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: SettingsTransfer.ImportInProgress) { false }
        catch (_: Exception) {
            if (backup && repo.load().backupDue()) {
                repo.recordBackupFailure()
                refresh()
            }
            false
        }
    }
}

/** Android batches network work. Each invocation checks whether the selected interval has elapsed. */
class CloudJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        running[params.jobId] = scope.launch {
            val success = (application as App).cloudTasks.run(params.jobId == BACKUP)
            running.remove(params.jobId)
            jobFinished(params, !success)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val SYNC = 4108
        private const val BACKUP = 4109

        internal fun schedule(context: Context, cfg: CloudSyncConfig) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            fun update(id: Int, enabled: Boolean, hours: Long) {
                val existing = scheduler.getPendingJob(id)
                if (!enabled) {
                    if (existing != null) scheduler.cancel(id)
                    return
                }
                val flex = TimeUnit.MINUTES.toMillis(30)
                if (existing?.flexMillis == flex && existing.intervalMillis == TimeUnit.HOURS.toMillis(hours)) return
                scheduler.schedule(JobInfo.Builder(id, ComponentName(context, CloudJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(TimeUnit.HOURS.toMillis(hours), flex)
                    .setBackoffCriteria(TimeUnit.MINUTES.toMillis(30), JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .setPersisted(true).build())
            }
            update(SYNC, cfg.syncEnabled(), 1)
            update(BACKUP, cfg.backupDays > 0, 6)
        }
    }
}
