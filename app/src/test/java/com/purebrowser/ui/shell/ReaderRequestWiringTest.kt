package com.purebrowser.ui.shell

import android.content.Context
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.core.BrowserPageHost
import com.purebrowser.download.closeAndAwait
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.resetApplicationFactory
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ReaderRequestWiringTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val main get() = shadowOf(Looper.getMainLooper())
    private val controllers = mutableListOf<ActivityController<MainActivity>>()
    private lateinit var activity: MainActivity

    private class FakeArticlePage(context: Context) : WebView(context) {
        val callbacks = ArrayDeque<ValueCallback<String>?>()
        override fun getUrl(): String? = "https://article.example/story"
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            callbacks.addLast(resultCallback)
        }
    }

    @Before fun setUp() {
        resetApplicationFactory()
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("auto_check_updates", false).putBoolean("incognito_enabled", false).commit()
        app.getSharedPreferences("package_migration", 0).edit().putBoolean("used", true).commit()
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        controllers.clear()
        app.downloadHandler.closeAndAwait()
    }

    private fun openWithFakePage(): Pair<FakeArticlePage, Any> {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controllers += controller
        activity = controller.get()
        val session = ViewModelProvider(activity)[BrowserSessionState::class.java]
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!session.initialized && System.nanoTime() < deadline) {
            main.idleFor(Duration.ofMillis(25)); Thread.sleep(10)
        }
        main.idleFor(Duration.ofMillis(100))
        val pages = MainActivity::class.java.getDeclaredField("pages").apply { isAccessible = true }
            .get(activity) as BrowserPageHost
        val fake = FakeArticlePage(activity)
        pages.setForeground(fake, session.normalTabs.currentTab!!.id)
        val sheetNav = MainActivity::class.java.getDeclaredField("sheetNavigation").apply { isAccessible = true }
            .get(activity)
        return fake to sheetNav
    }

    private fun field(name: String): Any? =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun readerSessionValue(): Any? =
        (field("readerSession\$delegate") as androidx.compose.runtime.State<*>).value

    private fun pumpUntil(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            main.idleFor(Duration.ofMillis(20))
            Thread.sleep(10)
        }
        main.idleFor(Duration.ofMillis(40))
        assertTrue("Timed out waiting for: $label", condition())
    }

    private fun articleJson(title: String): String = JSONObject()
        .put("title", title).put("language", "en")
        .put("content", "<p>Body of $title article</p>").put("byline", "").put("siteName", "")
        .put("paragraphs", JSONArray().put("Body of $title article")).toString()

    private fun invokePrivate(name: String) {
        MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(activity)
    }

    private fun currentSheetDestination(sheetNav: Any): Any? {
        val current = sheetNav.javaClass.getMethod("getCurrent").invoke(sheetNav) ?: return null
        return current.javaClass.getMethod("getDestination").invoke(current)
    }

    private fun closeSpeechSheet(sheetNav: Any) {
        sheetNav.javaClass.getMethod("clear").invoke(sheetNav)
        (field("readerSpeech") as com.purebrowser.reader.ReaderSpeechController).clear()
        main.idleFor(Duration.ofMillis(50))
    }

    @Test fun backAndEscapeInvalidatePendingSpeechBeforeSheetOpens() {
        val (page, sheetNav) = openWithFakePage()
        val speechBefore = field("speechRequest") as Long

        // Back while speech extraction is in flight and sheet has not opened yet.
        invokePrivate("openReaderSpeech")
        pumpUntil("speech JS evaluation started") { page.callbacks.isNotEmpty() }
        val requestAtBack = field("speechRequest") as Long
        activity.onBackPressedDispatcher.onBackPressed()
        main.idleFor(Duration.ofMillis(40))
        assertTrue("Back must invalidate speechRequest as well as readerRequest",
            (field("speechRequest") as Long) > requestAtBack)
        val cb1 = page.callbacks.removeFirst()
        cb1?.onReceiveValue(articleJson("Late speech after Back"))
        main.idleFor(Duration.ofMillis(400))
        assertNull("Late speech result after Back must not prepare speech",
            (field("readerSpeech") as com.purebrowser.reader.ReaderSpeechController).state.value.documentId)
        assertNull(currentSheetDestination(sheetNav))

        // Esc while another speech extraction is in flight (sheet still closed).
        val requestBeforeEsc = field("speechRequest") as Long
        invokePrivate("openReaderSpeech")
        pumpUntil("second speech JS evaluation started") { page.callbacks.isNotEmpty() }
        val esc = MainActivity::class.java.getDeclaredMethod("handleEscapeKey").apply { isAccessible = true }
        esc.invoke(activity)
        assertTrue((field("speechRequest") as Long) > requestBeforeEsc)
        val cb2 = page.callbacks.removeFirst()
        cb2?.onReceiveValue(articleJson("Late speech after Esc"))
        main.idleFor(Duration.ofMillis(400))
        assertNull((field("readerSpeech") as com.purebrowser.reader.ReaderSpeechController).state.value.documentId)
        assertNull(currentSheetDestination(sheetNav))
        assertTrue(field("speechRequest") as Long > speechBefore)
    }

    @Test fun currentSpeechAndReaderRequestsStillCompleteAndLateReaderAfterBackDropped() {
        val (page, sheetNav) = openWithFakePage()

        // Positive control: a current speech request with the 4-arg isCurrent completes.
        invokePrivate("openReaderSpeech")
        pumpUntil("speech extraction JS call") { page.callbacks.isNotEmpty() }
        page.callbacks.removeFirst()?.onReceiveValue(articleJson("Current speech article"))
        pumpUntil("speech sheet opened for current request") {
            currentSheetDestination(sheetNav)?.toString()?.contains("READER_SPEECH") == true
        }
        closeSpeechSheet(sheetNav)

        // Reader request: Back/Esc invalidates pending extraction via isCurrent and counter.
        invokePrivate("toggleReaderMode")
        pumpUntil("reader extraction JS call") { page.callbacks.isNotEmpty() }
        val cbReader = page.callbacks.removeFirst()
        val esc = MainActivity::class.java.getDeclaredMethod("handleEscapeKey").apply { isAccessible = true }
        esc.invoke(activity)
        cbReader?.onReceiveValue(articleJson("Cancelled reader article"))
        main.idleFor(Duration.ofMillis(400))
        assertNull("Cancelled reader must not open session", readerSessionValue())
    }
}
