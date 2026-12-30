package com.purebrowser.telemetry

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.core.content.edit
import androidx.webkit.WebViewCompat
import com.purebrowser.BuildConfig
import com.purebrowser.data.commitConfirmed
import com.purebrowser.network.BrowserNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A reporting window exists only while a normal browser Activity is in the foreground. */
internal class TelemetryManager(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val isIncognito: () -> Boolean,
    private val endpointOverride: String? = null,
    private val startupDelayMs: Long = STARTUP_DELAY_MS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val isDebuggable: () -> Boolean = {
        (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    },
    private val client: OkHttpClient? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val crashDir: File get() = File(appContext.filesDir, "telemetry/crashes")
    private val fileLock = Any()
    private val stateLock = Any()
    private val handlerInstalled = AtomicBoolean(false)
    private val handlingCrash = AtomicBoolean(false)

    private class Window {
        var job: Job? = null
        var call: Call? = null
        var exitPermit: MappedByteBuffer? = null
    }

    @Volatile private var active: Window? = null
    @Volatile private var cleanup: Job? = null
    @Volatile private var currentScreen = "unknown"
    @Volatile private var webViewMajor = "unknown"
    private var disabled = false
    private val exitLock = Any()
    private var checkedExits = false
    // Open and touch the shared page on IO. Clearing its timestamp on pause takes effect
    // for the next process immediately, even if Android throttles a state-summary update.
    private val localExitPermit by lazy {
        val file = File(appContext.noBackupFilesDir, "telemetry-exit-window")
        RandomAccessFile(file, "rw").use { storage ->
            val migrate = storage.length() == 0L
            storage.channel.map(FileChannel.MapMode.READ_WRITE, 0, Long.SIZE_BYTES.toLong()).also { page ->
                if (migrate) page.putLong(0, prefs.getLong(KEY_EXIT_WINDOW, 0L))
                if (prefs.contains(KEY_EXIT_WINDOW)) prefs.edit { remove(KEY_EXIT_WINDOW) }
            }
        }
    }

    private fun allowed(window: Window): Boolean =
        active === window && cleanup?.isCompleted != false && runCatching { !isIncognito() }.getOrDefault(false)

    fun updateScreen(screen: String) {
        if (active != null) currentScreen = TelemetrySanitizer.normalizeScreen(screen)
    }

    /** Called on the main thread after preferences, onboarding and the actual session are known. */
    fun updateEligibility(enabled: Boolean, normalForeground: Boolean) {
        synchronized(stateLock) {
            if (!enabled || !normalForeground || runCatching(isIncognito).getOrDefault(true)) {
                pause()
                if (!enabled && !disabled) {
                    val previous = cleanup
                    cleanup = scope.launch(ioDispatcher) {
                        previous?.join()
                        runCatching { clearPendingCrashFiles() }
                        if (Build.VERSION.SDK_INT >= 30) runCatching {
                            synchronized(exitLock) { localExitPermit.putLong(0, 0L) }
                        }
                    }
                }
                disabled = !enabled
                return
            }
            disabled = false
            if (active != null) return
            val window = Window()
            val previousCleanup = cleanup
            active = window
            window.job = scope.launch(ioDispatcher) {
                previousCleanup?.join()
                delay(startupDelayMs)
                while (isActive && allowed(window)) {
                    val start = nowMillis()
                    try {
                        runSyncPass(window)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Diagnostics must never block browsing or surface a network failure.
                    }
                    // A browser can stay in the foreground across a UTC day/month boundary.
                    delay((DAY_MS - Math.floorMod(start, DAY_MS) - (nowMillis() - start)).coerceIn(1L, DAY_MS))
                }
            }
        }
    }

    fun pause() {
        synchronized(stateLock) {
            val window = active ?: return
            active = null
            currentScreen = "unknown"
            window.job?.cancel()
            window.call?.cancel()
            window.exitPermit?.putLong(0, 0L)
        }
    }

    fun installCrashHandler() {
        if (!handlerInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (handlingCrash.compareAndSet(false, true)) {
                runCatching { captureUncaughtCrash(throwable) }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    internal fun captureUncaughtCrash(throwable: Throwable) {
        val window = active ?: return
        if (!allowed(window)) return
        val payload = buildCrashPayload(
            kind = "java_crash",
            exception = TelemetrySanitizer.exceptionClassName(throwable),
            frames = TelemetrySanitizer.frames(throwable),
        )
        synchronized(fileLock) {
            if (allowed(window)) writePendingCrashFileLocked(payload)
        }
    }

    /** The only non-fatal event. A system memory eviction is not a renderer crash. */
    fun recordRendererCrash() {
        val window = active ?: return
        if (!allowed(window)) return
        val screen = currentScreen
        scope.launch(ioDispatcher) {
            runCatching {
                val today = utcDay(nowMillis())
                synchronized(fileLock) {
                    if (allowed(window) && prefs.getString(KEY_NON_FATAL_DAY, null) != today &&
                        writePendingCrashFileLocked(buildCrashPayload("non_fatal", "WebViewRenderProcessGone", screen))
                    ) {
                        prefs.edit { putString(KEY_NON_FATAL_DAY, today) }
                    }
                }
            }
        }
    }

    internal fun runSyncPass() {
        active?.let { runSyncPass(it) }
    }

    private fun runSyncPass(window: Window) {
        if (!allowed(window)) return
        webViewMajor = runCatching {
            TelemetrySanitizer.webviewMajorVersion(WebViewCompat.getCurrentWebViewPackage(appContext)?.versionName)
        }.getOrDefault("unknown")
        pruneOldCrashFiles()
        runCatching { collectAndMarkExits(window) }
        val baseUrl = endpointOverride?.trimEnd('/') ?: if (isDebuggable()) return else DEFAULT_ENDPOINT
        sendDailyPingIfDue(window, baseUrl)
        uploadPendingCrashFiles(window, baseUrl)
    }

    private fun sendDailyPingIfDue(window: Window, baseUrl: String) {
        if (!allowed(window)) return
        val today = utcDay(nowMillis())
        val month = today.take(7)
        val monthly: Boolean
        val first: Boolean
        synchronized(prefs) {
            if (!allowed(window) || prefs.getString(KEY_LAST_DAILY, null) == today) return
            monthly = prefs.getString(KEY_LAST_MONTHLY, null) != month
            first = !prefs.getBoolean(KEY_FIRST_REPORTED, false)
            // Reserve the attempt before I/O. Losing the response must not count twice on resume.
            prefs.commitConfirmed(mapOf(KEY_LAST_DAILY to today))
        }
        val body = commonFields()
            .put("lang", TelemetrySanitizer.normalizeLanguage(Locale.getDefault()))
            .put("daily", true).put("monthly", monthly).put("first", first)
        if (postJson(window, "$baseUrl/v1/ping", body.toString()) in 200..299) {
            if (monthly || first) prefs.commitConfirmed(
                mapOf(KEY_LAST_MONTHLY to month, KEY_FIRST_REPORTED to true),
            )
        }
    }

    private fun uploadPendingCrashFiles(window: Window, baseUrl: String) {
        val files = synchronized(fileLock) { queuedFiles().take(MAX_PENDING_FILES) }
        for (file in files) {
            if (!allowed(window)) return
            val payload = synchronized(fileLock) {
                if (!file.isFile) return@synchronized null
                val parsed = runCatching {
                    if (file.length() !in 1..MAX_FILE_BYTES) return@runCatching null
                    JSONObject(file.readText()).takeIf(TelemetrySanitizer::validCrash)
                }.getOrNull()
                if (parsed == null) file.delete()
                parsed?.toString()
            } ?: continue
            val code = postJson(window, "$baseUrl/v1/crash", payload)
            if (code in 200..299 || (code in 400..499 && code != 429)) {
                synchronized(fileLock) { file.delete() }
            }
        }
    }

    /** Only a positive ordinary foreground marker from this APK and its matching local permit
     * qualify. No OS text, traces, PID, marker or precise timestamp ever enters a report. */
    private fun collectAndMarkExits(window: Window) {
        if (Build.VERSION.SDK_INT < 30) return
        synchronized(exitLock) {
            if (!allowed(window) || window.exitPermit != null) return
            val manager = appContext.getSystemService(ActivityManager::class.java) ?: return
            val permit = localExitPermit
            if (!checkedExits) {
                val previous = permit.getLong(0)
                val exit = if (previous > 0) manager.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
                    .firstOrNull { it.processName == appContext.packageName } else null
                if (!allowed(window)) return
                if (exit != null && exit.timestamp in previous..nowMillis() &&
                    exit.processStateSummary.contentEquals(exitMarker(previous))
                ) {
                    val payload = when (exit.reason) {
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> buildCrashPayload("native_crash", "NativeCrash", "unknown")
                        ApplicationExitInfo.REASON_ANR -> buildCrashPayload("anr", "ANR", "unknown")
                        else -> null
                    }
                    if (payload != null) synchronized(fileLock) {
                        if (!allowed(window) || !writePendingCrashFileLocked(payload)) return
                    }
                }
                permit.putLong(0, 0L)
                checkedExits = true
            }
            if (!allowed(window)) return
            // Binder can outlive this window. Only publish a matching local permit if
            // pause() did not revoke eligibility while the system call was in flight.
            val startedAt = nowMillis()
            manager.setProcessStateSummary(exitMarker(startedAt))
            synchronized(stateLock) {
                if (!allowed(window)) return
                permit.putLong(0, startedAt)
                window.exitPermit = permit
            }
        }
    }

    private fun exitMarker(startedAt: Long) =
        ByteBuffer.allocate(12).putInt(BuildConfig.VERSION_CODE).putLong(startedAt).array()

    private fun commonFields() = JSONObject()
        .put("v", BuildConfig.VERSION_NAME)
        .put("vc", BuildConfig.VERSION_CODE)
        .put("api", Build.VERSION.SDK_INT)
        .put("wv", webViewMajor)
        .put("abi", TelemetrySanitizer.normalizeAbi(Build.SUPPORTED_ABIS.firstOrNull()))

    private fun buildCrashPayload(
        kind: String,
        exception: String,
        screen: String = currentScreen,
        frames: JSONArray = JSONArray(),
    ) = commonFields()
        .put("kind", kind)
        .put("screen", TelemetrySanitizer.normalizeScreen(screen))
        .put("exception", exception)
        .put("frames", frames)

    private fun queuedFiles() = crashDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
        ?.sortedBy { it.lastModified() }.orEmpty()

    private fun writePendingCrashFileLocked(payload: JSONObject): Boolean {
        if (!TelemetrySanitizer.validCrash(payload)) return false
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES) return false
        val dir = crashDir
        if (!dir.exists() && !dir.mkdirs()) return false
        val files = queuedFiles()
        files.take((files.size - MAX_PENDING_FILES + 1).coerceAtLeast(0)).forEach { it.delete() }
        val tmp = File.createTempFile("crash-", ".tmp", dir)
        return try {
            tmp.writeBytes(bytes)
            tmp.renameTo(File(dir, tmp.nameWithoutExtension + ".json"))
        } finally {
            tmp.delete()
        }
    }

    private fun pruneOldCrashFiles() {
        val cutoff = nowMillis() - MAX_FILE_AGE_MS
        synchronized(fileLock) {
            crashDir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".tmp") || file.lastModified() < cutoff) file.delete()
            }
        }
    }

    internal fun clearPendingCrashFiles() {
        synchronized(fileLock) { crashDir.listFiles()?.forEach { it.delete() } }
    }

    internal fun pendingCrashCount(): Int = synchronized(fileLock) { queuedFiles().size }

    private fun postJson(window: Window, url: String, json: String): Int {
        val request = Request.Builder().url(url).post(json.toRequestBody(JSON_MEDIA_TYPE)).build()
        val call = try {
            BrowserNetwork.routed(client ?: defaultClient).newCall(request)
        } catch (_: Exception) { return -1 }
        synchronized(stateLock) {
            if (!allowed(window)) return -1
            window.call = call
        }
        return try {
            call.execute().use { it.code }
        } catch (_: Exception) {
            -1
        } finally {
            synchronized(stateLock) { window.call = null }
        }
    }

    private fun utcDay(millis: Long) = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString()

    companion object {
        const val DEFAULT_ENDPOINT = "https://pb.net-api.indevs.in"
        internal const val PREFS_NAME = "telemetry_state"
        private const val KEY_LAST_DAILY = "last_daily_day"
        private const val KEY_LAST_MONTHLY = "last_monthly_month"
        private const val KEY_FIRST_REPORTED = "install_reported" // retain the previous first-report preference
        private const val KEY_EXIT_WINDOW = "normal_window_start"
        private const val KEY_NON_FATAL_DAY = "nf_day"
        private const val STARTUP_DELAY_MS = 5_000L
        private const val DAY_MS = 86_400_000L
        private const val MAX_PENDING_FILES = 5
        private const val MAX_FILE_BYTES = 32 * 1024L
        private const val MAX_FILE_AGE_MS = 14L * DAY_MS
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val defaultClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }
}
