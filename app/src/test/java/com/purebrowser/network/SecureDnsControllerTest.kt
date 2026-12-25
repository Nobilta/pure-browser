package com.purebrowser.network

import android.app.Application
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SecureDnsControllerTest {
    private class FakePlatform : SecureDnsController.Platform {
        var supported = true
        var address: String? = "http://127.0.0.1:1111"
        var running: String? = address
        val sets = mutableListOf<Pair<String, () -> Unit>>()
        val clears = mutableListOf<() -> Unit>()
        var failNextSet = false

        fun change(value: String?) {
            address = value
            running = value
        }

        override fun supported() = supported
        override suspend fun address() = address
        override fun runningAddress() = running
        override fun setOverride(address: String, callback: () -> Unit) {
            if (failNextSet) { failNextSet = false; throw IllegalStateException("provider rejected override") }
            sets += address to callback
        }
        override fun clearOverride(callback: () -> Unit) { clears += callback }
    }

    private lateinit var previousSettings: SecureDnsSettings
    private lateinit var previousChanged: () -> Unit

    @Before fun saveGlobals() {
        previousSettings = BrowserNetwork.settings
        previousChanged = BrowserNetwork.onProxyChanged
        // The controller reads the saved preference once at construction; every test starts enabled.
        RuntimeEnvironment.getApplication().getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("doh_enabled", true).apply()
        BrowserNetwork.configure(SecureDnsSettings(enabled = true, provider = SecureDnsProvider.CLOUDFLARE))
    }

    @After fun restoreGlobals() {
        BrowserNetwork.configure(previousSettings)
        BrowserNetwork.onProxyChanged = previousChanged
    }

    @Test fun anAcknowledgedOverrideUnblocksTheView() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        assertFalse(view.settings.blockNetworkLoads)
        controller.prepare()
        runCurrent()
        assertTrue(controller.state.value.applying)
        assertTrue(view.settings.blockNetworkLoads)
        assertEquals(1, platform.sets.size)
        platform.sets.single().second()
        runCurrent()
        assertFalse(controller.state.value.error)
        assertFalse(controller.state.value.applying)
        assertFalse(view.settings.blockNetworkLoads)
        view.destroy()
    }

    @Test fun timeoutFailsClosedAndALateCallbackDoesNotUnblockTheView() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        assertEquals(1, platform.sets.size)

        advanceTimeBy(SecureDnsController.PROXY_CALLBACK_TIMEOUT_MS)
        runCurrent()
        assertTrue(controller.state.value.error)
        assertTrue(view.settings.blockNetworkLoads)
        assertFalse(controller.settled)

        val navigation = async { controller.awaitApplied() }
        runCurrent()
        assertEquals("retry after timeout requests a fresh callback", 2, platform.sets.size)
        // The old callback completes only its dead per-attempt deferred.
        platform.sets[0].second()
        runCurrent()
        assertTrue("a late callback cannot lift the current attempt's block", view.settings.blockNetworkLoads)
        assertTrue(controller.state.value.applying)
        assertFalse(navigation.isCompleted)

        platform.sets[1].second()
        runCurrent()
        assertFalse(controller.state.value.error)
        assertTrue(navigation.isCompleted)
        assertFalse(view.settings.blockNetworkLoads)
        navigation.await()
        view.destroy()
    }

    @Test fun changingSettingsWhileWaitingAppliesTheLatestAddress() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        val first = platform.sets.single()
        platform.change("http://127.0.0.1:2222")
        runCurrent()
        assertFalse("a preference change does not start a concurrent apply", platform.sets.size > 1)
        // Completing the old request lets the loop notice the newer desired settings.
        first.second()
        runCurrent()
        assertEquals(2, platform.sets.size)
        assertEquals("http://127.0.0.1:2222", platform.sets[1].first)
        assertTrue(view.settings.blockNetworkLoads)
        platform.sets[1].second()
        runCurrent()
        assertFalse(controller.state.value.error)
        assertFalse(view.settings.blockNetworkLoads)
        view.destroy()
    }

    @Test fun clearingTheProxyAlsoHasABoundedWaitAndCanBeRetried() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        platform.sets.single().second()
        runCurrent()
        assertFalse(view.settings.blockNetworkLoads)

        platform.change(null)
        RuntimeEnvironment.getApplication().getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("doh_enabled", false).apply()
        runCurrent()
        assertEquals(1, platform.clears.size)
        assertTrue(view.settings.blockNetworkLoads)
        advanceTimeBy(SecureDnsController.PROXY_CALLBACK_TIMEOUT_MS)
        runCurrent()
        assertTrue(controller.state.value.error)

        val navigation = async { controller.awaitApplied() }
        runCurrent()
        assertEquals(2, platform.clears.size)
        platform.clears[0]()
        runCurrent()
        assertTrue("a late clear callback cannot unblock the current attempt", view.settings.blockNetworkLoads)
        assertFalse(navigation.isCompleted)
        platform.clears[1]()
        runCurrent()
        assertFalse(controller.state.value.error)
        assertFalse(view.settings.blockNetworkLoads)
        navigation.await()
        view.destroy()
    }

    @Test fun aThrowingProviderReportsFailureAndKeepsTheViewBlocked() = runTest {
        val platform = FakePlatform().apply { failNextSet = true }
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        assertTrue(controller.state.value.error)
        assertTrue(view.settings.blockNetworkLoads)
        assertFalse(controller.settled)
        view.destroy()
    }
    @Test fun aNormalDisableClearsTheProxyAndUnblocksWithoutAnyRetry() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        platform.sets.single().second()
        runCurrent()
        assertFalse(view.settings.blockNetworkLoads)

        platform.change(null)
        RuntimeEnvironment.getApplication().getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("doh_enabled", false).apply()
        runCurrent()
        assertEquals(1, platform.clears.size)
        platform.clears.single()()
        runCurrent()
        assertFalse(controller.state.value.error)
        assertFalse(view.settings.blockNetworkLoads)
        assertTrue(controller.settled)
        view.destroy()
    }

    @Test fun consecutiveSettingsChangesBeforeTheFirstCallbackOnlyApplyTheLatestOnce() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        platform.change("http://127.0.0.1:2222")
        platform.change("http://127.0.0.1:3333")
        platform.sets.single().second()
        runCurrent()
        assertEquals(2, platform.sets.size)
        assertEquals("http://127.0.0.1:3333", platform.sets[1].first)
        platform.sets[1].second()
        runCurrent()
        assertFalse(controller.state.value.error)
        assertFalse(view.settings.blockNetworkLoads)
        view.destroy()
    }

    @Test fun cancellingTheApplyScopeReportsFailureAndKeepsTheViewBlocked() = runTest {
        val platform = FakePlatform()
        val job = Job()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + job)
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), scope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        assertTrue(controller.state.value.applying)
        assertEquals(1, platform.sets.size)

        job.cancel()
        runCurrent()
        assertTrue(controller.state.value.error)
        assertTrue(view.settings.blockNetworkLoads)
        assertFalse(controller.settled)
        view.destroy()
    }

    @Test fun clearTimeoutThenReenableSameAddressDoesNotSkipACK_AndLateClearDoesNotUnblock() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        platform.sets.single().second()
        runCurrent()
        assertFalse(view.settings.blockNetworkLoads)

        platform.change(null)
        RuntimeEnvironment.getApplication().getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("doh_enabled", false).apply()
        runCurrent()
        advanceTimeBy(SecureDnsController.PROXY_CALLBACK_TIMEOUT_MS)
        runCurrent()
        assertTrue(controller.state.value.error)
        assertTrue(view.settings.blockNetworkLoads)

        // Re-enable the previously confirmed address. The timeout left the live route unknown,
        // so equality with the old cached address must not count as an acknowledgement.
        platform.change("http://127.0.0.1:1111")
        RuntimeEnvironment.getApplication().getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("doh_enabled", true).apply()
        runCurrent()
        assertEquals("re-enable must request a fresh proxy acknowledgement", 2, platform.sets.size)
        assertTrue(view.settings.blockNetworkLoads)
        assertTrue(controller.state.value.applying)

        platform.clears[0]()
        runCurrent()
        assertTrue("the late clear callback cannot release the new attempt", view.settings.blockNetworkLoads)
        assertFalse(controller.settled)

        platform.sets[1].second()
        runCurrent()
        assertFalse(controller.state.value.error)
        assertFalse(view.settings.blockNetworkLoads)
        assertTrue(controller.settled)
        view.destroy()
    }

    @Test fun enableTimeoutThenDisableRequiresAnAcknowledgedClear() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        advanceTimeBy(SecureDnsController.PROXY_CALLBACK_TIMEOUT_MS)
        runCurrent()
        assertTrue(controller.state.value.error)
        assertTrue(view.settings.blockNetworkLoads)

        RuntimeEnvironment.getApplication().getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("doh_enabled", false).apply()
        platform.change(null)
        runCurrent()
        assertEquals("disable after a timed-out set must actually clear the route", 1, platform.clears.size)
        assertTrue(view.settings.blockNetworkLoads)
        assertFalse(controller.settled)
        platform.clears.single()()
        runCurrent()
        assertFalse(controller.state.value.error)
        assertFalse(view.settings.blockNetworkLoads)
        assertTrue(controller.settled)
        view.destroy()
    }

    @Test fun aProxyStopNotificationMakesRetryRequireAFreshAcknowledgement() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val view = WebView(RuntimeEnvironment.getApplication())
        controller.attach(view)
        controller.prepare()
        runCurrent()
        platform.sets.single().second()
        runCurrent()
        assertFalse(view.settings.blockNetworkLoads)

        platform.running = null // the local proxy stopped: onProxyChanged reports unknown route
        BrowserNetwork.onProxyChanged()
        runCurrent()
        assertTrue(controller.state.value.error)
        assertTrue(view.settings.blockNetworkLoads)
        assertFalse(controller.settled)

        platform.running = platform.address
        val navigation = async { controller.awaitApplied() }
        runCurrent()
        assertEquals("a retry after an unknown route must request a fresh set", 2, platform.sets.size)
        assertTrue(view.settings.blockNetworkLoads)
        platform.sets[1].second()
        runCurrent()
        assertFalse(controller.state.value.error)
        assertFalse(view.settings.blockNetworkLoads)
        navigation.await()
        view.destroy()
    }

    @Test fun detachAndDestroyedViewExceptionsNeverBlockCompletionOrLiveViews() = runTest {
        val platform = FakePlatform()
        val controller = SecureDnsController(RuntimeEnvironment.getApplication(), backgroundScope, platform)
        val live = WebView(RuntimeEnvironment.getApplication())
        val detached = WebView(RuntimeEnvironment.getApplication())
        val throwing = object : WebView(RuntimeEnvironment.getApplication()) {
            override fun getSettings(): android.webkit.WebSettings {
                throw IllegalStateException("WebView already destroyed")
            }
        }
        controller.attach(live)
        controller.attach(detached)
        controller.attach(throwing)
        controller.detach(detached)
        controller.prepare()
        runCurrent()
        assertTrue(live.settings.blockNetworkLoads)
        assertFalse("detached view must not be touched", detached.settings.blockNetworkLoads)

        val wait = async { controller.awaitApplied() }
        platform.sets.single().second()
        runCurrent()
        wait.await()
        assertFalse(controller.state.value.error)
        assertFalse("live view must still unblock despite throwing sibling", live.settings.blockNetworkLoads)
        assertTrue(controller.settled)
        live.destroy()
        detached.destroy()
    }

    @Test fun unsupportedPlatformWithDisabledDnsUnblocksNetworkLoads() = runTest {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("doh_enabled", false).commit()
        val platform = FakePlatform().apply { supported = false }
        val controller = SecureDnsController(context, backgroundScope, platform)
        val view = WebView(context)
        controller.attach(view)
        controller.prepare()
        runCurrent()
        assertFalse("disabled DNS on unsupported WebView must not set error", controller.state.value.error)
        assertFalse("disabled DNS on unsupported WebView must report unsupported", controller.state.value.supported)
        assertFalse("disabled DNS on unsupported WebView must unblock network loads", view.settings.blockNetworkLoads)
        assertTrue(controller.settled)
        view.destroy()
    }

    @Test fun unsupportedPlatformWithEnabledDnsFailsClosed() = runTest {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("doh_enabled", true).commit()
        val platform = FakePlatform().apply { supported = false }
        val controller = SecureDnsController(context, backgroundScope, platform)
        val view = WebView(context)
        controller.attach(view)
        controller.prepare()
        runCurrent()
        assertTrue("enabled DNS on unsupported WebView must report error", controller.state.value.error)
        assertFalse(controller.state.value.supported)
        assertTrue("enabled DNS on unsupported WebView must stay blocked", view.settings.blockNetworkLoads)
        view.destroy()
    }
}
