package com.purebrowser.tabs

import android.content.SharedPreferences
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.download.closeAndAwait
import com.purebrowser.privacy.ClearDataRequest
import com.purebrowser.privacy.ClearDataType
import com.purebrowser.privacy.HistoryPeriod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContextImpl
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class,
    shadows = [BrowserSessionStateTest.NoProfiles::class, BrowserSessionExitTest.ExitContext::class])
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserSessionExitTest {
    @org.junit.Before @org.junit.After
    fun useCurrentApplication() = resetApplicationFactory()

    @Implements(className = "android.app.ContextImpl")
    class ExitContext : ShadowContextImpl() {
        class Controls {
            @Volatile var failNextMarker = false
            @Volatile var blockMarker = false
            @Volatile var blockTab = false
            @Volatile var markerStarted = CountDownLatch(1)
            @Volatile var tabStarted = CountDownLatch(1)
            @Volatile var release = CountDownLatch(1)
            fun reset() {
                failNextMarker = false
                blockMarker = false
                blockTab = false
                markerStarted = CountDownLatch(1)
                tabStarted = CountDownLatch(1)
                release = CountDownLatch(1)
            }
        }

        @Implementation override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val delegate = super.getSharedPreferences(name, mode)
            if (name != "exit_cleanup" && name != "exit_tabs") return delegate
            return wrap(delegate, name)
        }

        private fun wrap(delegate: SharedPreferences, name: String): SharedPreferences =
            Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                val result = invoke(delegate, method, args)
                if (method.name == "edit") {
                    val editor = result as SharedPreferences.Editor
                    Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(SharedPreferences.Editor::class.java)) { _, edit, editArgs ->
                        val edited = invoke(editor, edit, editArgs)
                        if (edit.name != "commit") edited else when {
                            name == "exit_cleanup" && controls.failNextMarker -> {
                                controls.failNextMarker = false
                                false
                            }
                            name == "exit_cleanup" && controls.blockMarker -> {
                                controls.blockMarker = false
                                controls.markerStarted.countDown()
                                controls.release.await(30, TimeUnit.SECONDS)
                                edited
                            }
                            name == "exit_tabs" && controls.blockTab -> {
                                controls.blockTab = false
                                controls.tabStarted.countDown()
                                controls.release.await(30, TimeUnit.SECONDS)
                                edited
                            }
                            else -> edited
                        }
                    }
                } else result
            } as SharedPreferences

        private fun invoke(target: Any, method: Method, args: Array<Any?>?): Any? = try {
            method.invoke(target, *(args.orEmpty()))
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }

        companion object {
            val controls = Controls()
        }
    }

    private val scope = ClearDataRequest(setOf(ClearDataType.HISTORY), HistoryPeriod.ALL)

    private fun awaitLatch(latch: CountDownLatch) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (latch.count > 0 && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(0L, latch.count)
    }

    private fun awaitResult(state: BrowserSessionState, expected: BrowserSessionState.ExitResult) {
        val deadline = System.nanoTime() + 5_000_000_000L
        val mainLooper = shadowOf(Looper.getMainLooper())
        while (state.exitResults.value != expected && System.nanoTime() < deadline) {
            // Advance paused looper time so withTimeoutOrNull(EXIT_SESSION_WAIT_MS) actually fires.
            mainLooper.idleFor(Duration.ofMillis(50))
            Thread.sleep(10)
        }
        mainLooper.idle()
        assertEquals(expected, state.exitResults.value)
    }

    @Test fun exitInFlightSurvivesRecreationAndTheCurrentActivityFinishes() {
        val app = RuntimeEnvironment.getApplication() as App
        com.purebrowser.ui.shell.FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("auto_check_updates", false).apply()
        val controls = ExitContext.controls.apply { reset(); blockMarker = true }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val factory = ViewModelProvider.AndroidViewModelFactory(app)
        val state = ViewModelProvider(controller.get(), factory)[BrowserSessionState::class.java]
        val original = controller.get()
        try {
            val initializedDeadline = System.nanoTime() + 5_000_000_000L
            while (!state.initialized && System.nanoTime() < initializedDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue(state.initialized)
            // Persist a real URL, keeping the home tab visible. A Robolectric WebView never
            // finishes a network load and its infinite progress animation blocks recreate().
            state.normalTabs.createTab("https://exit.example/", select = false)
            state.requestExit(true, scope, true, "exit_tabs")
            awaitLatch(controls.markerStarted)
            assertNull(state.exitResults.value)

            controller.recreate()
            val current = controller.get()
            assertNotSame(original, current)
            assertSame(state, ViewModelProvider(current, factory)[BrowserSessionState::class.java])
            assertNull(state.exitResults.value)
            controls.release.countDown()
            val finishDeadline = System.nanoTime() + 5_000_000_000L
            val mainLooper = shadowOf(Looper.getMainLooper())
            while (!(current.isFinishing || current.isDestroyed) && System.nanoTime() < finishDeadline) {
                mainLooper.idleFor(Duration.ofMillis(20))
                Thread.sleep(10)
            }
            assertTrue(current.isFinishing || current.isDestroyed)
            assertTrue(state.clearNormalDataOnExit)
            assertTrue(app.getSharedPreferences("exit_cleanup", 0).getBoolean("pending", false))
        } finally {
            controls.release.countDown()
            state.clearNormalDataOnExit = false
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test fun markerFailureCanBeRetriedWithoutFinishingTheSession() {
        val app = RuntimeEnvironment.getApplication() as App
        val controls = ExitContext.controls.apply { reset(); failNextMarker = true }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val state = ViewModelProvider(controller.get())[BrowserSessionState::class.java]
        try {
            state.initialized = true
            state.requestExit(true, scope, true, "exit_tabs")
            awaitResult(state, BrowserSessionState.ExitResult.FAILED)
            assertFalse(state.clearNormalDataOnExit)

            state.consumeExitResult()
            state.requestExit(true, scope, true, "exit_tabs")
            awaitResult(state, BrowserSessionState.ExitResult.FINISH)
            assertTrue(state.clearNormalDataOnExit)
        } finally {
            controls.release.countDown()
            state.clearNormalDataOnExit = false
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test fun blockedOptionalSnapshotStillReachesTheExitResultAtItsDeadline() {
        val app = RuntimeEnvironment.getApplication() as App
        val controls = ExitContext.controls.apply { reset(); blockTab = true }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val state = ViewModelProvider(controller.get())[BrowserSessionState::class.java]
        try {
            state.initialized = true
            state.normalTabs.createTab("https://slow-save.example/")
            state.requestExit(true, scope, true, "exit_tabs")
            awaitLatch(controls.tabStarted)
            awaitResult(state, BrowserSessionState.ExitResult.FINISH)
            assertTrue(state.clearNormalDataOnExit)
            // The test writer is still blocked: completion came from the bounded wait, not the save.
            assertEquals(1L, controls.release.count)
        } finally {
            controls.release.countDown()
            state.clearNormalDataOnExit = false
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }
}
