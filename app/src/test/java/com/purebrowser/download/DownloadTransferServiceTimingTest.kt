package com.purebrowser.download

import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import androidx.webkit.WebViewFeature
import com.purebrowser.App
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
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
import java.time.Duration

/**
 * Controllable-timing check of [DownloadTransferService]'s delayed stop against a new task
 * arriving inside the stop grace period.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [DownloadTransferServiceTimingTest.NoProfiles::class])
@LooperMode(LooperMode.Mode.PAUSED)
class DownloadTransferServiceTimingTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class NoProfiles {
        companion object {
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) = false
        }
    }

    private class IdleSource : PageFileSource {
        override fun start(id: Long, url: String, size: Long, sink: PageFileSink) = true
        override fun requestNext(id: Long, written: Long) = true
        override fun isTransferring(id: Long) = true
        override fun cancel() = Unit
    }

    private fun acceptPageFile(handler: DownloadHandler, name: String): Long {
        val offer = PageFileOffer("blob:https://example.com/$name", "https://example.com/page",
            "application/octet-stream", 4096, "$name.bin")
        val id = (handler.enqueueOrGetExisting("page-file://$name", null, null, null,
            pageFile = offer) as DownloadHandler.EnqueueOutcome.Started).id
        assertTrue(handler.startPageFile(id, offer, IdleSource()))
        return id
    }

    @Test fun newTaskInsideGracePeriodCancelsTheStopAndKeepsTheNotification() {
        val app = RuntimeEnvironment.getApplication() as App
        val handler = app.downloadHandler
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        val controller = Robolectric.buildService(DownloadTransferService::class.java).create()
        val service = controller.get()
        val shadow = shadowOf(service)
        val main = shadowOf(Looper.getMainLooper())
        try {
            val first = acceptPageFile(handler, "first")
            main.idle()
            service.onStartCommand(Intent(app, DownloadTransferService::class.java), 0, 1)
            main.idle()
            assertFalse(shadow.isStoppedBySelf())
            assertTrue(notifications.activeNotifications.isNotEmpty())

            // The last task ends: the service enters its grace period instead of stopping at once.
            handler.failPageFile(first, "unavailable")
            main.idleFor(Duration.ofMillis(DownloadTransferService.STOP_GRACE_PERIOD_MS / 2))
            assertFalse("Service must not stop inside the grace period", shadow.isStoppedBySelf())
            assertFalse(shadow.isForegroundStopped())

            // A new task arrives before the grace period elapses.
            val second = acceptPageFile(handler, "second")
            main.idle()
            main.idleFor(Duration.ofMillis(DownloadTransferService.STOP_GRACE_PERIOD_MS * 2))
            assertFalse("A task arriving inside the grace period must keep the service alive",
                shadow.isStoppedBySelf())
            assertFalse(shadow.isForegroundStopped())
            assertEquals(DownloadStatus.DOWNLOADING, handler.downloads.value.single { it.id == second }.status)
            assertTrue(notifications.activeNotifications.any { it.id == DownloadTransferService.NOTIFICATION_ID })

            // Once the new task also ends, the service stops after the grace period.
            handler.failPageFile(second, "unavailable")
            // The grace delay is posted on the main looper; advance it in steps until it fires.
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!shadow.isStoppedBySelf() && System.nanoTime() < deadline) {
                main.idle()
                main.idleFor(Duration.ofMillis(100))
                Thread.sleep(10)
            }
            assertTrue("Service stops after the grace period once no task remains", shadow.isStoppedBySelf())
            assertTrue(shadow.isForegroundStopped())
        } finally {
            controller.destroy()
            runBlocking { handler.closeAndAwait() }
        }
    }
}
