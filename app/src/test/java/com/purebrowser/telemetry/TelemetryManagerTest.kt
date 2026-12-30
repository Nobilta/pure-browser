package com.purebrowser.telemetry

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import com.purebrowser.BuildConfig
import com.purebrowser.core.ParkedWebViewClient
import com.purebrowser.backup.BackupBrowser
import com.purebrowser.backup.BackupSettings
import com.purebrowser.backup.SettingsBackup
import com.purebrowser.backup.SettingsBackupCodec
import com.purebrowser.data.BrowserPreferencesRepository
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowActivityManager
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelemetryManagerTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun retainsReleaseMappingOwners() {
        val names = listOf("cz1", "s80", "vr2\$a")
        val error = RuntimeException().apply {
            stackTrace = names.map { StackTraceElement(it, "a", null, 10) }.toTypedArray()
        }
        val frames = TelemetrySanitizer.frames(error)
        assertEquals(names, (0 until frames.length()).map { frames.getJSONArray(it).getString(0) })
    }

    @Test
    fun framesNeverReadMessagesOrSourceFilesAndRejectNonCodeFields() {
        val error = object : RuntimeException() {
            override val message: String get() = error("Do not inspect diagnostic text")
        }
        error.stackTrace = arrayOf(
            StackTraceElement("com.purebrowser.MainActivity", "onCreate", "private document.pdf", 123),
            StackTraceElement("a.b", "c", "private query", -2),
            StackTraceElement("other.example.Page", "onCreate", "Foo.kt", 123),
            StackTraceElement("android.app.Activity", "private query", "Foo.kt", 124),
            StackTraceElement("com.purebrowser.Foo", "call", null, Int.MAX_VALUE),
        )
        assertEquals("other", TelemetrySanitizer.exceptionClassName(error))
        val frames = TelemetrySanitizer.frames(error)
        assertEquals(2, frames.length())
        assertEquals("""["com.purebrowser.MainActivity","onCreate",123]""", frames.getJSONArray(0).toString())
        assertEquals("""["a.b","c",-2]""", frames.getJSONArray(1).toString())
        val cause = IllegalArgumentException("private cause")
        cause.stackTrace = Array(60) { StackTraceElement("java.util.List", "get", "private", it) }
        error.initCause(cause)
        assertEquals(48, TelemetrySanitizer.frames(error).length())
        assertFalse(TelemetrySanitizer.frames(error).toString().contains("private"))

        assertEquals("145", TelemetrySanitizer.webviewMajorVersion("145.0.7632.1"))
        assertEquals("unknown", TelemetrySanitizer.webviewMajorVersion(null))
        assertEquals("zh", TelemetrySanitizer.normalizeLanguage(Locale.SIMPLIFIED_CHINESE))
        assertEquals("zh-Hant", TelemetrySanitizer.normalizeLanguage(Locale.TRADITIONAL_CHINESE))
        assertEquals("en", TelemetrySanitizer.normalizeLanguage(Locale.US))
        assertEquals("other", TelemetrySanitizer.normalizeLanguage(Locale.JAPANESE))
        assertEquals("unknown", TelemetrySanitizer.normalizeScreen("https://evil.example"))
        assertEquals("cloud_sync", TelemetrySanitizer.normalizeScreen("cloud_sync"))
    }

    @Test
    fun queuedCrashAcceptsCanonicalReleaseVersions() {
        val crash = JSONObject("""{"kind":"anr","vc":118,"api":34,"wv":"145","abi":"arm64-v8a","screen":"browser","exception":"ANR","frames":[]}""")
        for (version in listOf("0.18", "1.3", "1.2.0", "999999999.0.1")) {
            assertTrue(version, TelemetrySanitizer.validCrash(crash.put("v", version)))
        }
        for (version in listOf("1", "01.3", "1.02.3", "1000000000.0", "1.2.3.4", "1.2-beta")) {
            assertFalse(version, TelemetrySanitizer.validCrash(crash.put("v", version)))
        }
    }

    @Test
    fun pingDeduplicatesByUtcDayAndMonthAndUploadsSanitizedCrash(): Unit = runBlocking {
        context.deleteSharedPreferences(TelemetryManager.PREFS_NAME)
        val pings = CopyOnWriteArrayList<JSONObject>()
        val crashes = CopyOnWriteArrayList<JSONObject>()
        val crashStatus = AtomicInteger(204)
        val pingStatus = AtomicInteger(204)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/ping") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            pings += JSONObject(body)
            ex.sendResponseHeaders(pingStatus.get(), -1)
            ex.close()
        }
        server.createContext("/v1/crash") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            crashes += JSONObject(body)
            ex.sendResponseHeaders(crashStatus.get(), -1)
            ex.close()
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var now = 1_703_808_000_000L // 2023-12-29T00:00:00Z
            var incognito = false
            val manager = TelemetryManager(
                appContext = context,
                scope = scope,
                isIncognito = { incognito },
                endpointOverride = "http://127.0.0.1:${server.address.port}",
                startupDelayMs = 60_000L,
                nowMillis = { now },
                ioDispatcher = Dispatchers.Unconfined,
                isDebuggable = { false },
            )
            manager.clearPendingCrashFiles()
            // Neither a cold start nor an unfinished welcome screen starts reporting.
            manager.captureUncaughtCrash(RuntimeException("before setup"))
            manager.updateEligibility(enabled = true, normalForeground = false)
            manager.captureUncaughtCrash(RuntimeException("while setting up"))
            manager.runSyncPass()
            assertEquals(0, manager.pendingCrashCount())
            assertEquals(0, pings.size)
            manager.updateEligibility(enabled = true, normalForeground = true)
            manager.updateScreen("settings")

            // First sync on day 1 sends daily + monthly + first.
            manager.runSyncPass()
            assertEquals(1, pings.size)
            assertTrue(pings[0].getBoolean("daily"))
            assertTrue(pings[0].getBoolean("monthly"))
            assertTrue(pings[0].getBoolean("first"))

            // Second sync on same day sends no ping.
            manager.runSyncPass()
            assertEquals(1, pings.size)

            // Next day in same month sends daily=true, monthly=false, first=false.
            now += 86_400_000L // 2023-12-30
            manager.runSyncPass()
            assertEquals(2, pings.size)
            assertTrue(pings[1].getBoolean("daily"))
            assertFalse(pings[1].getBoolean("monthly"))
            assertFalse(pings[1].getBoolean("first"))

            // Next month sends monthly=true again.
            now += 3 * 86_400_000L // 2024-01-02
            manager.runSyncPass()
            assertEquals(3, pings.size)
            assertTrue(pings[2].getBoolean("monthly"))

            // Capture crash with sensitive URL -> sanitized on disk -> retained on 500 -> deleted on 204.
            manager.captureUncaughtCrash(IllegalStateException("crash at https://private.example/secret"))
            assertEquals(1, manager.pendingCrashCount())
            crashStatus.set(500)
            manager.runSyncPass()
            assertEquals(1, crashes.size)
            assertEquals(1, manager.pendingCrashCount())
            assertFalse(crashes[0].has("message"))
            assertFalse(crashes[0].has("stack"))
            assertTrue(crashes[0].getJSONArray("frames").length() > 0)
            assertFalse(crashes[0].toString().contains("private.example"))
            assertEquals("settings", crashes[0].getString("screen"))

            crashStatus.set(204)
            manager.runSyncPass()
            assertEquals(2, crashes.size)
            assertEquals(0, manager.pendingCrashCount())

            // Incognito never captures crashes and never sends pings.
            incognito = true
            now += 86_400_000L
            manager.captureUncaughtCrash(RuntimeException("private boom"))
            assertEquals(0, manager.pendingCrashCount())
            manager.runSyncPass()
            assertEquals(3, pings.size)

            // Turning preference off deletes any unsent local crash files.
            incognito = false
            manager.captureUncaughtCrash(RuntimeException("queued before opt-out"))
            assertEquals(1, manager.pendingCrashCount())
            manager.updateEligibility(enabled = false, normalForeground = true)
            assertEquals(0, manager.pendingCrashCount())

            // Renderer failures are the only non-fatal event and deduplicate per UTC day.
            manager.updateEligibility(enabled = true, normalForeground = true)
            manager.recordRendererCrash()
            assertEquals(1, manager.pendingCrashCount())
            manager.recordRendererCrash()
            assertEquals(1, manager.pendingCrashCount())
            val telemetryPrefs = context.getSharedPreferences(TelemetryManager.PREFS_NAME, android.content.Context.MODE_PRIVATE)
            assertEquals("2024-01-03", telemetryPrefs.getString("nf_day", null))
            manager.pause()
            manager.runSyncPass()
            assertEquals(3, pings.size)
            assertEquals(1, manager.pendingCrashCount())
            manager.clearPendingCrashFiles()

            // Old files with text fields cannot cross the new protocol on upgrade.
            File(context.filesDir, "telemetry/crashes/legacy.json").writeText(
                crashes[0].put("message", "private query").toString(),
            )
            pingStatus.set(500)
            manager.updateEligibility(true, true)
            manager.runSyncPass()
            assertEquals(0, manager.pendingCrashCount())
            assertEquals(2, crashes.size)
            assertEquals(4, pings.size)
            manager.pause()
            manager.updateEligibility(true, true)
            manager.runSyncPass()
            assertEquals(4, pings.size)
            manager.pause()
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun reportingWaitsForNormalForegroundAndSchedulesTheNextUtcDay() = runTest {
        context.deleteSharedPreferences(TelemetryManager.PREFS_NAME)
        val pings = CopyOnWriteArrayList<JSONObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/ping") { ex ->
            pings += JSONObject(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            ex.sendResponseHeaders(if (pings.size == 1) 503 else 204, -1)
            ex.close()
        }
        server.start()
        var privateMode: Boolean? = null
        val manager = TelemetryManager(
            context, backgroundScope, isIncognito = { checkNotNull(privateMode) },
            endpointOverride = "http://127.0.0.1:${server.address.port}",
            ioDispatcher = StandardTestDispatcher(testScheduler),
            nowMillis = { 1_704_067_200_000L - 30_000 + testScheduler.currentTime },
        )
        try {
            manager.clearPendingCrashFiles()
            manager.updateEligibility(true, true)
            manager.captureUncaughtCrash(RuntimeException("mode unavailable"))
            assertEquals(0, manager.pendingCrashCount())
            advanceTimeBy(5_100)
            privateMode = false
            manager.updateEligibility(true, true)
            advanceTimeBy(4_999)
            assertTrue(pings.isEmpty())
            // Switching during the delay cancels this window, even on returning later.
            manager.pause()
            privateMode = true
            manager.updateEligibility(true, true)
            advanceTimeBy(5_100)
            assertTrue(pings.isEmpty())
            privateMode = false
            manager.updateEligibility(true, true)
            advanceTimeBy(5_001)
            assertEquals(1, pings.size)
            manager.updateEligibility(true, true)
            advanceTimeBy(30_000 - testScheduler.currentTime)
            runCurrent()
            assertEquals(2, pings.size)
            // Yesterday's failed first report did not consume either successful flag.
            assertTrue(pings[1].getBoolean("monthly"))
            assertTrue(pings[1].getBoolean("first"))
            advanceTimeBy(86_400_001)
            assertEquals(3, pings.size)
            assertFalse(pings[2].getBoolean("monthly"))
            assertFalse(pings[2].getBoolean("first"))
            manager.pause()
            advanceTimeBy(86_400_001)
            assertEquals(3, pings.size)
        } finally {
            manager.pause()
            server.stop(0)
        }
    }

    @Test
    fun nativeAndAnrRequireMatchingOrdinarySessionAndSameBuild() = runTest {
        val activityManager = shadowOf(context.getSystemService(ActivityManager::class.java)!!)
        val prefs = context.getSharedPreferences(TelemetryManager.PREFS_NAME, 0)
        val started = System.currentTimeMillis() - 1_000
        val marker = ByteBuffer.allocate(12).putInt(BuildConfig.VERSION_CODE).putLong(started).array()
        fun verify(reason: Int, summary: ByteArray?, expected: String?, permit: Long = started) {
            val permitFile = java.io.File(context.noBackupFilesDir, "telemetry-exit-window")
            if (permitFile.exists()) java.io.RandomAccessFile(permitFile, "rw").use { it.writeLong(permit) }
            else prefs.edit().putLong("normal_window_start", permit).apply()
            val exit = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(context.packageName)
                .setTimestamp(started + 100)
                .setDescription("private diagnostics")
                .setReason(reason)
            if (summary != null) exit.setProcessStateSummary(summary)
            activityManager.addApplicationExitInfo(exit.build())
            val manager = TelemetryManager(
                context, backgroundScope, isIncognito = { false }, isDebuggable = { true },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
            manager.clearPendingCrashFiles()
            manager.updateEligibility(true, true)
            manager.runSyncPass()
            manager.runSyncPass()
            if (expected == null) {
                assertEquals(0, manager.pendingCrashCount())
            } else {
                assertEquals(1, manager.pendingCrashCount())
                val payload = File(context.filesDir, "telemetry/crashes").listFiles()!!.single().readText()
                assertEquals(expected, JSONObject(payload).getString("kind"))
                assertFalse(payload.contains("private"))
                assertFalse(payload.contains(started.toString()))
            }
            manager.pause()
            assertEquals(0L, java.io.RandomAccessFile(permitFile, "r").use { it.readLong() })
            manager.clearPendingCrashFiles()
        }
        verify(ApplicationExitInfo.REASON_CRASH_NATIVE, marker, "native_crash")
        verify(ApplicationExitInfo.REASON_ANR, marker, "anr")
        verify(ApplicationExitInfo.REASON_ANR, null, null)
        verify(ApplicationExitInfo.REASON_ANR, ByteArray(12), null)
        verify(ApplicationExitInfo.REASON_ANR, marker, null, permit = started - 1)
        verify(ApplicationExitInfo.REASON_ANR, marker, null, permit = 0)
        verify(ApplicationExitInfo.REASON_LOW_MEMORY, marker, null)
    }

    @org.robolectric.annotation.Implements(ActivityManager::class)
    class PausingHistory : ShadowActivityManager() {
        companion object {
            var afterRead: (() -> Unit)? = null
            @Volatile var onSummary: (() -> Unit)? = null
        }
        @org.robolectric.annotation.Implementation
        override fun getHistoricalProcessExitReasons(packageName: String?, pid: Int, maxNum: Int): List<*> =
            super.getHistoricalProcessExitReasons(packageName, pid, maxNum).also { afterRead?.invoke() }

        @org.robolectric.annotation.Implementation
        protected fun setProcessStateSummary(@Suppress("UNUSED_PARAMETER") summary: ByteArray?) {
            onSummary?.invoke()
        }
    }

    @Test
    @Config(shadows = [PausingHistory::class])
    fun pauseDoesNotWaitForSystemSummaryOrPermitALateMarker() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CountDownLatch(1)
        val paused = CountDownLatch(1)
        var pausedBeforeReturn = false
        val manager = TelemetryManager(context, scope, { false }, startupDelayMs = 0, isDebuggable = { true })
        PausingHistory.onSummary = {
            entered.countDown()
            pausedBeforeReturn = paused.await(5, TimeUnit.SECONDS)
        }
        try {
            manager.updateEligibility(true, true)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val window = scope.coroutineContext.job.children.single()
            manager.pause()
            paused.countDown()
            runBlocking { withTimeout(5_000) { window.join() } }
            assertTrue(pausedBeforeReturn)
            val permit = File(context.noBackupFilesDir, "telemetry-exit-window")
            assertEquals(0L, java.io.RandomAccessFile(permit, "r").use { it.readLong() })
        } finally {
            paused.countDown()
            PausingHistory.onSummary = null
            manager.pause()
            scope.cancel()
        }
    }

    @Test
    @Config(shadows = [PausingHistory::class])
    fun interruptedExitCheckIsRetriedInTheNextOrdinaryWindow() = runTest {
        val start = System.currentTimeMillis() - 1000
        val prefs = context.getSharedPreferences(TelemetryManager.PREFS_NAME, 0)
        prefs.edit().putLong("normal_window_start", start).apply()
        val historical = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(context.packageName).setTimestamp(start + 10).setReason(ApplicationExitInfo.REASON_ANR)
            .setProcessStateSummary(ByteBuffer.allocate(12).putInt(BuildConfig.VERSION_CODE).putLong(start).array()).build()
        shadowOf(context.getSystemService(ActivityManager::class.java)!!).addApplicationExitInfo(historical)
        val manager = TelemetryManager(context, backgroundScope, { false }, isDebuggable = { true },
            ioDispatcher = StandardTestDispatcher(testScheduler))
        manager.updateEligibility(true, true)
        PausingHistory.afterRead = manager::pause
        try { manager.runSyncPass() } finally { PausingHistory.afterRead = null }
        assertEquals(0, manager.pendingCrashCount())
        val permit = File(context.noBackupFilesDir, "telemetry-exit-window")
        assertEquals(start, java.io.RandomAccessFile(permit, "r").use { it.readLong() })
        manager.updateEligibility(true, true)
        manager.runSyncPass()
        manager.runSyncPass()
        assertEquals(1, manager.pendingCrashCount())
        manager.pause()
    }

    @Test
    fun olderCleanupCannotClearANewlyEnabledWindowsQueue() = runTest {
        val work = ArrayDeque<Runnable>()
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { work.addLast(block) }
        }
        val manager = TelemetryManager(context, backgroundScope, { false }, ioDispatcher = dispatcher)
        manager.updateEligibility(false, false)
        manager.updateEligibility(true, true)
        manager.updateEligibility(false, false)
        manager.updateEligibility(true, true)
        // Run the newest jobs first. They must still wait for the first cleanup.
        while (work.size > 1) work.removeLast().run()
        manager.captureUncaughtCrash(IllegalStateException())
        assertEquals(0, manager.pendingCrashCount())
        while (work.isNotEmpty()) work.removeFirst().run()
        manager.captureUncaughtCrash(IllegalStateException())
        assertEquals(1, manager.pendingCrashCount())
        manager.pause()
        while (work.isNotEmpty()) work.removeFirst().run()
    }

    @Test
    fun parkedViewPreservesEvictionVersusRendererCrash() {
        val evictions = mutableListOf<Boolean>()
        val client = ParkedWebViewClient { _, crashed -> evictions += crashed }
        val view = WebView(context)
        try {
            for (crashed in listOf(false, true)) {
                val detail = object : RenderProcessGoneDetail() {
                    override fun didCrash() = crashed
                    override fun rendererPriorityAtExit() = 0
                }
                assertTrue(client.onRenderProcessGone(view, detail))
            }
            assertEquals(listOf(false, true), evictions)
        } finally {
            view.destroy()
        }
    }

    @Test
    fun enteringIncognitoCancelsTheActiveHttpCallAndSkipsTheRestOfTheQueue() {
        context.deleteSharedPreferences(TelemetryManager.PREFS_NAME)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<Call>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.add(chain.call())
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            throw IOException("Cancelled local test call")
        }.build()
        val manager = TelemetryManager(
            context, scope, isIncognito = { false }, endpointOverride = "http://127.0.0.1:1",
            startupDelayMs = 0, client = client,
        )
        try {
            manager.clearPendingCrashFiles()
            manager.updateEligibility(true, true)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val window = scope.coroutineContext.job.children.single()
            manager.captureUncaughtCrash(RuntimeException("ordinary"))
            manager.pause()
            assertTrue(calls.single().isCanceled())
            manager.captureUncaughtCrash(RuntimeException("private"))
            release.countDown()
            runBlocking { withTimeout(5_000) { window.join() } }
            assertEquals(1, calls.size)
            assertEquals(1, manager.pendingCrashCount())
        } finally {
            release.countDown()
            manager.pause()
            scope.cancel()
            manager.clearPendingCrashFiles()
        }
    }

    @Test
    fun failOpenWhenUnreachableAndDebugBuildsSkipProductionUpload() {
        context.deleteSharedPreferences(TelemetryManager.PREFS_NAME)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            // Unreachable local port fails silently without throwing.
            val unreachable = TelemetryManager(
                appContext = context,
                scope = scope,
                isIncognito = { false },
                endpointOverride = "http://127.0.0.1:1",
                startupDelayMs = 60_000L,
                isDebuggable = { false },
            )
            unreachable.clearPendingCrashFiles()
            unreachable.updateEligibility(true, true)
            unreachable.captureUncaughtCrash(RuntimeException("offline crash"))
            unreachable.runSyncPass()
            assertEquals(1, unreachable.pendingCrashCount())

            unreachable.pause()
            // Debuggable build with no endpoint override never clears pending files via network.
            val debugManager = TelemetryManager(
                appContext = context,
                scope = scope,
                isIncognito = { false },
                endpointOverride = null,
                startupDelayMs = 60_000L,
                isDebuggable = { true },
            )
            debugManager.updateEligibility(true, true)
            debugManager.runSyncPass()
            assertEquals(1, debugManager.pendingCrashCount())
            debugManager.clearPendingCrashFiles()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun preferenceDefaultsEnabledAndRoundTripsThroughBackupCodec() {
        val repo = BrowserPreferencesRepository(context)
        assertTrue(repo.load().crashAndStatsEnabled)
        repo.save(repo.load().copy(crashAndStatsEnabled = false))
        assertFalse(repo.load().crashAndStatsEnabled)

        val backup = SettingsBackup(
            format = SettingsBackup.FORMAT_ID,
            schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = "1.2.0",
            exportedAt = "2026-12-29T00:00:00Z",
            settings = BackupSettings(browser = BackupBrowser(crashAndStatsEnabled = false)),
        )
        val encoded = SettingsBackupCodec.encode(backup)
        val decoded = SettingsBackupCodec.decode { encoded.byteInputStream() }
        assertEquals(false, decoded.settings.browser?.crashAndStatsEnabled)
    }
}
