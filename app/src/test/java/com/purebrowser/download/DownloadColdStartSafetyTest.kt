package com.purebrowser.download

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadColdStartSafetyTest {
    @Test fun mainThreadMutationsReturnImmediatelyWhileMetadataLoads() = runBlocking {
        val base = RuntimeEnvironment.getApplication()
        val realPrefs = base.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingPrefs = object : SharedPreferences by realPrefs {
            override fun getAll(): MutableMap<String, *> {
                if (Thread.currentThread() !== android.os.Looper.getMainLooper().thread) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                return realPrefs.all
            }
        }
        val wrapped = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == DownloadMetadataStore.PREFS_NAME) blockingPrefs else super.getSharedPreferences(name, mode)
        }
        val handler = DownloadHandler(wrapped, loadAsync = true)
        try {
            assertTrue("Async metadata restore should have started on IO", entered.await(5, TimeUnit.SECONDS))
            val deleteResult = CompletableDeferred<DownloadDeleteResult>()
            val notifications = AtomicInteger(0)
            val activity = org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().get()
            val presenter = DownloadPresenter(wrapped, handler, DownloadFileOpener(activity, { handler }, {})) {
                notifications.incrementAndGet()
            }

            // All of these run on the Robolectric main thread while metadataReady latch is still held.
            var callbackOnMain = false
            handler.cancel(-100L)
            handler.pause(listOf(-101L))
            handler.pauseActiveTransfers()
            handler.delete(-102L, deleteFile = false) {
                callbackOnMain = Thread.currentThread() === android.os.Looper.getMainLooper().thread
                deleteResult.complete(it)
            }
            presenter.retry(listOf(-103L))

            assertTrue("delete callback must wait for metadata restore, not block main", !deleteResult.isCompleted)
            assertEquals("retry notification must wait for metadata restore", 0, notifications.get())

            release.countDown()
            val deadline = System.currentTimeMillis() + 5_000
            while (!deleteResult.isCompleted && System.currentTimeMillis() < deadline) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                kotlinx.coroutines.delay(20)
            }
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertTrue("delete callback should complete after metadata loads", deleteResult.isCompleted)
            assertTrue("delete onComplete must run on the main thread", callbackOnMain)
            assertEquals(DownloadDeleteResult(0, 0), deleteResult.await())
        } finally {
            release.countDown()
            handler.closeAndAwait()
        }
    }
}
