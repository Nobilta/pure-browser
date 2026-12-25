package com.purebrowser.reader

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.purebrowser.media.BrowserMediaSession
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReaderSpeechControllerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private class Engine(context: Context, val ready: TextToSpeech.OnInitListener) : TextToSpeech(context, null) {
        var listener: UtteranceProgressListener? = null
        val spoken = mutableListOf<Pair<String, String>>()
        var stopped = 0
        var closed = false
        var rate = 1f
        var engineName = "test.engine"
        var availableVoices = setOf(Voice("offline-en", Locale.US, 300, 100, false, emptySet()),
            Voice("online-de", Locale.GERMANY, 300, 100, true, emptySet()))
        override fun getDefaultEngine() = engineName
        override fun getVoices() = availableVoices
        override fun setVoice(voice: Voice?) = SUCCESS
        override fun setSpeechRate(rate: Float): Int { this.rate = rate; return SUCCESS }
        override fun setOnUtteranceProgressListener(value: UtteranceProgressListener?): Int { listener = value; return SUCCESS }
        override fun synthesizeToFile(text: CharSequence?, params: Bundle?, file: java.io.File?, utteranceId: String?): Int {
            spoken += text.toString() to utteranceId.orEmpty(); return SUCCESS
        }
        override fun stop(): Int { stopped++; return SUCCESS }
        override fun shutdown() { closed = true }
    }
    private fun setup(label: String? = null): Pair<ReaderSpeechController, MutableList<Engine>> {
        val info = ResolveInfo().apply {
            nonLocalizedLabel = label
            serviceInfo = ServiceInfo().apply {
                packageName = "test.engine"; name = "TestEngine"; enabled = true
                applicationInfo = ApplicationInfo().apply { packageName = "test.engine"; enabled = true }
            }
        }
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), listOf(info))
        val engines = mutableListOf<Engine>()
        return ReaderSpeechController(context, BrowserMediaSession(context)) { c, listener, _ ->
            Engine(c, listener).also { engines += it }
        } to engines
    }
    private fun ready(engine: Engine) {
        engine.ready.onInit(TextToSpeech.SUCCESS)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
    private val article = ReaderArticle("Private title", "en-US", listOf("First sentence. Second sentence.", "Next paragraph."))
    @Test fun importedRateReachesTheExistingEngineWithoutRecreatingTheWindow() {
        val (controller, engines) = setup()
        controller.prepare("tab", article, false)
        val engine = engines.single()
        ready(engine)
        controller.play()
        context.getSharedPreferences("reader_speech", 0).edit().putFloat("rate", 1.75f).commit()
        controller.reloadRate()
        assertEquals(1.75f, controller.state.value.rate)
        assertEquals(1.75f, engine.rate)
        assertTrue(controller.state.value.playing)
        controller.clear()
    }

    @Test fun colorOsVoicesMatchChineseWithoutChangingEngineVoiceIdentity() {
        val (controller, engines) = setup("TTS Accessibility Engine")
        controller.prepare("tab", article.copy(language = "zh-CN"), false)
        val engine = engines.last()
        engine.availableVoices = setOf(Voice("vendor-chinese", Locale.forLanguageTag("chn"), 300, 100, false, emptySet()),
            Voice("vendor-english", Locale.forLanguageTag("usa"), 300, 100, false, emptySet()))
        ready(engine)
        assertEquals("zh", controller.state.value.voice?.locale?.language)
        assertEquals("vendor-chinese", controller.state.value.voice?.name)
        controller.play()
        assertTrue(controller.state.value.playing)
        assertTrue(engine.spoken.isNotEmpty())
        controller.clear()
    }
    @Test fun automaticChineseVoiceUsesProseWhenThePageLanguageIsMissingOrIncorrect() {
        val (controller, engines) = setup("TTS Accessibility Engine")
        val prose = listOf("这篇中文文章讲解 Android 的使用方法，混合英文术语也应该能够选择中文离线音色。")
        for (language in listOf("", "en-US")) {
            controller.prepare("tab", ReaderArticle("中文文章", language, prose), false)
            val engine = engines.last()
            engine.availableVoices = setOf(
                Voice("vendor-chinese", Locale.forLanguageTag("chn"), 300, 100, false, emptySet()),
                Voice("vendor-english", Locale.forLanguageTag("usa"), 300, 100, false, emptySet()),
                Voice("online-chinese", Locale.CHINA, 500, 100, true, emptySet()))
            ready(engine)
            assertEquals("zh", controller.state.value.language)
            assertEquals("vendor-chinese", controller.state.value.voice?.name)
            assertTrue(controller.state.value.automaticVoice)
            controller.play()
            assertTrue(engine.spoken.isNotEmpty())
            controller.selectVoice("vendor-english")
            controller.selectAutomaticVoice()
            assertEquals("vendor-chinese", controller.state.value.voice?.name)
            controller.clear()
        }
    }
    @Test fun inferredChineseDoesNotAutomaticallyUseAnOnlineVoice() {
        val (controller, engines) = setup()
        controller.prepare("tab", ReaderArticle("", "", listOf("这是一篇没有标记语言的中文文章。")), true)
        val engine = engines.last()
        engine.availableVoices = setOf(Voice("online-chinese", Locale.CHINA, 500, 100, true, emptySet()))
        ready(engine)
        assertNull(controller.state.value.voice)
        controller.play()
        assertTrue(engine.spoken.isEmpty())
        controller.clear()
    }
    @Test fun continuousSpeechRateIsAppliedAndPreservedWithoutQuantization() {
        val (controller, engines) = setup()
        controller.prepare("tab", article, false); ready(engines.last())
        controller.play()
        controller.setRate(1.13f)
        assertEquals(1.13f, controller.state.value.rate)
        assertEquals(1.13f, engines.last().rate)
        assertTrue(controller.state.value.playing)
        controller.clear()
        val (restored, _) = setup()
        assertEquals(1.13f, restored.state.value.rate)
        restored.clear()
    }
    @Test fun pauseResumeIgnoresLateDoneAndSkipUsesParagraphs() {
        val (controller, engines) = setup()
        controller.prepare("tab", article, true); ready(engines.last())
        controller.play()
        val engine = engines.last()
        val old = engine.spoken.last().second
        controller.pause(); engine.listener!!.onDone(old)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        controller.play()
        assertEquals("First sentence.", engine.spoken.last().first)
        controller.skip(1)
        assertEquals("Next paragraph.", engine.spoken.last().first)
        engine.listener!!.onDone(old)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.state.value.playing)
        assertEquals(1, controller.state.value.paragraph)
        controller.clear()
    }
    @Test fun navigationDropsPrivateTextAndRejectsLateInitialization() {
        val (controller, engines) = setup()
        controller.prepare("private", article, true)
        val old = engines.last()
        controller.clear(); ready(old)
        assertTrue(old.closed)
        assertNull(controller.state.value.documentId)
        assertEquals("", controller.state.value.preview)
        assertEquals("", controller.state.value.title)
        controller.play(); assertTrue(old.spoken.isEmpty())
        assertTrue(context.getSharedPreferences("reader_speech", 0).all.values.none { it.toString().contains("Private title") })
    }
    @Test fun missingOfflineVoiceDoesNotSpeakAndEngineChangeDoesNotAutoplay() {
        val (controller, engines) = setup()
        controller.prepare("tab", article.copy(language = "de-DE"), false); ready(engines.last())
        controller.play()
        assertNull(controller.state.value.voice)
        assertTrue(engines.last().spoken.isEmpty())
        controller.selectVoice("online-de"); controller.play()
        assertTrue(controller.state.value.playing)
        val old = engines.last()
        controller.selectEngine(""); ready(engines.last())
        assertTrue(old.closed)
        assertFalse(controller.state.value.playing)
        assertEquals("online-de", controller.state.value.voice?.name)
        controller.clear()
    }
    @Test fun initializationTimeoutAllowsRetryAndRejectsOldCallback() {
        val (controller, engines) = setup()
        controller.prepare("tab", article, false)
        val old = engines.last()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertFalse(controller.state.value.loading)
        assertNotNull(controller.state.value.error)
        controller.refreshEngine(); ready(old)
        assertTrue(controller.state.value.loading)
        ready(engines.last()); assertNotNull(controller.state.value.voice)
        controller.clear()
    }
    @Test fun missingEngineIsActionableWithoutInitializingOrRetainingArticleOnClear() {
        var initialized = false
        val controller = ReaderSpeechController(context, BrowserMediaSession(context)) { c, listener, _ ->
            initialized = true; Engine(c, listener)
        }
        controller.prepare("tab", article, false)
        assertFalse(initialized)
        assertFalse(controller.state.value.loading)
        assertNotNull(controller.state.value.error)
        controller.clear()
        assertNull(controller.state.value.documentId)
    }
    @Test fun synthesisTimeoutStopsAndRemovesItsFile() {
        val (controller, engines) = setup()
        controller.prepare("tab", article, false); ready(engines.last()); controller.play()
        assertTrue(controller.state.value.playing)
        val directory = java.io.File(context.cacheDir, "reader-speech")
        val input = org.robolectric.util.ReflectionHelpers.getField<java.io.FileInputStream>(controller, "audioInput")
        assertTrue(input.channel.isOpen)
        // Android unlinks an open file. A Windows host must close the descriptor first.
        if (java.io.File.separatorChar == '/') assertTrue(directory.listFiles()!!.isEmpty())
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertFalse(controller.state.value.playing)
        assertNotNull(controller.state.value.error)
        assertFalse(input.channel.isOpen)
        if (java.io.File.separatorChar != '/') directory.listFiles()!!.forEach { assertTrue(it.delete()) }
        assertTrue(directory.listFiles()!!.isEmpty())
        controller.clear()
    }
    @Test fun automaticPolicyIsDistinctFromExplicitlySelectingTheSameVoice() {
        val (controller, engines) = setup()
        controller.prepare("one", article, false); ready(engines.last())
        assertTrue(controller.state.value.automaticVoice)
        val automatic = controller.state.value.voice!!.name
        controller.selectVoice(automatic)
        assertFalse(controller.state.value.automaticVoice)
        controller.prepare("two", article, false); ready(engines.last())
        assertFalse(controller.state.value.automaticVoice)
        assertEquals(automatic, controller.state.value.voice!!.name)
        controller.selectAutomaticVoice()
        assertTrue(controller.state.value.automaticVoice)
        assertEquals(automatic, controller.state.value.voice!!.name)
        controller.prepare("three", article, false); ready(engines.last())
        assertTrue(controller.state.value.automaticVoice)
        controller.prepare("unknown", article.copy(language = ""), false); ready(engines.last())
        controller.selectVoice(automatic)
        assertFalse(controller.state.value.automaticVoice)
        controller.prepare("another-unknown", article.copy(language = ""), false); ready(engines.last())
        assertTrue(controller.state.value.automaticVoice)
        assertNull(controller.state.value.voice)
        controller.clear()
    }

    @Test fun unknownLanguageDoesNotReuseAnExplicitVoiceForAnotherUnknownArticle() {
        val (controller, engines) = setup()
        controller.prepare("one", article.copy(language = ""), false); ready(engines.last())
        controller.selectVoice("offline-en"); assertNotNull(controller.state.value.voice)
        controller.prepare("two", article.copy(language = ""), false); ready(engines.last())
        assertNull(controller.state.value.voice)
        controller.clear()
    }

    @Test fun settingsRefreshKeepsAnExplicitUnknownLanguageVoiceOnlyForTheCurrentArticle() {
        for (incognito in listOf(false, true)) for (voice in listOf("offline-en", "online-de")) {
            val (controller, engines) = setup()
            controller.prepare("one", article.copy(language = ""), incognito); ready(engines.last())
            controller.selectVoice(voice)
            controller.skip(1); controller.setRate(1.5f)
            val old = engines.last()
            controller.refreshEngine(); ready(engines.last())
            assertTrue(old.closed)
            assertEquals(voice, controller.state.value.voice?.name)
            assertFalse(controller.state.value.automaticVoice)
            assertFalse(controller.state.value.playing)
            assertEquals(1, controller.state.value.paragraph)
            assertEquals(1.5f, controller.state.value.rate)
            assertFalse(context.getSharedPreferences("reader_speech", 0).contains("voice:test.engine:"))
            controller.prepare("two", article.copy(language = ""), incognito); ready(engines.last())
            assertNull(controller.state.value.voice)
            controller.clear()
        }
    }

    @Test fun settingsRefreshDropsAnUnavailableVoiceOrAChoiceFromAnotherEngine() {
        for (changedEngine in listOf(false, true)) {
            val (controller, engines) = setup()
            controller.prepare("one", article.copy(language = ""), false); ready(engines.last())
            controller.selectVoice("offline-en")
            controller.refreshEngine()
            if (changedEngine) engines.last().engineName = "other.engine"
            else engines.last().availableVoices = engines.last().availableVoices.filterNot { it.name == "offline-en" }.toSet()
            ready(engines.last())
            assertNull(controller.state.value.voice)
            assertTrue(controller.state.value.automaticVoice)
            assertFalse(controller.state.value.playing)
            controller.clear()
        }
    }

    @Test fun settingsRefreshDoesNotTurnAutomaticSelectionIntoAManualPreference() {
        val (controller, engines) = setup()
        controller.prepare("one", article, false); ready(engines.last())
        controller.refreshEngine(); ready(engines.last())
        assertEquals("offline-en", controller.state.value.voice?.name)
        assertTrue(controller.state.value.automaticVoice)
        controller.clear()
    }

    private class FakePlayer : android.media.MediaPlayer() {
        var prepared: OnPreparedListener? = null
        var completed: OnCompletionListener? = null
        var error: OnErrorListener? = null
        var released = false
        var started = false
        var position = 0
        override fun setAudioAttributes(attributes: android.media.AudioAttributes?) = Unit
        override fun setDataSource(fd: java.io.FileDescriptor?) = Unit
        override fun setOnPreparedListener(listener: OnPreparedListener?) { prepared = listener }
        override fun setOnCompletionListener(listener: OnCompletionListener?) { completed = listener }
        override fun setOnErrorListener(listener: OnErrorListener?) { error = listener }
        override fun prepareAsync() = Unit
        override fun start() { started = true }
        override fun getCurrentPosition(): Int = position
        override fun release() { released = true }
    }

    private fun setupWithFakePlayer(): Triple<ReaderSpeechController, MutableList<Engine>, MutableList<FakePlayer>> {
        val info = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = "test.engine"; name = "TestEngine"; enabled = true
                applicationInfo = ApplicationInfo().apply { packageName = "test.engine"; enabled = true }
            }
        }
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), listOf(info))
        val engines = mutableListOf<Engine>()
        val players = mutableListOf<FakePlayer>()
        var clock = 0L
        val controller = ReaderSpeechController(
            context,
            BrowserMediaSession(context),
            createEngine = { c, listener, _ -> Engine(c, listener).also { engines += it } },
            createPlayer = { FakePlayer().also { players += it } },
            nowMs = { clock },
        )
        return Triple(controller, engines, players)
    }

    @Test fun prepareTimeoutStopsStuckPlaybackAndReleasesPlayer() {
        val (controller, engines, players) = setupWithFakePlayer()
        controller.prepare("tab", article, false); ready(engines.last()); controller.play()
        val id = engines.last().spoken.last().second
        engines.last().listener!!.onDone(id)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val player = players.single()
        assertFalse(player.released)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ReaderSpeechController.PREPARE_TIMEOUT_MS + 1_000))
        assertTrue(player.released)
        assertFalse(controller.state.value.playing)
        assertNotNull(controller.state.value.error)
        controller.clear()
    }

    @Test fun playbackWatchdogAllowsProgressAndFailsWhenStalled() {
        val info = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = "test.engine"; name = "TestEngine"; enabled = true
                applicationInfo = ApplicationInfo().apply { packageName = "test.engine"; enabled = true }
            }
        }
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), listOf(info))
        val engines = mutableListOf<Engine>()
        val players = mutableListOf<FakePlayer>()
        var clock = 0L
        val controller = ReaderSpeechController(
            context,
            BrowserMediaSession(context),
            createEngine = { c, listener, _ -> Engine(c, listener).also { engines += it } },
            createPlayer = { FakePlayer().also { players += it } },
            nowMs = { clock },
        )
        controller.prepare("tab", article, false); ready(engines.last()); controller.play()
        val id = engines.last().spoken.last().second
        engines.last().listener!!.onDone(id)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val player = players.single()
        player.prepared!!.onPrepared(player)
        assertTrue(player.started)

        // Advance time well past stall timeout while playback position keeps advancing.
        repeat(10) { step ->
            clock += 2_000L
            player.position = (step + 1) * 500
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ReaderSpeechController.PLAYBACK_WATCHDOG_INTERVAL_MS))
            assertTrue(controller.state.value.playing)
            assertFalse(player.released)
        }

        // Now freeze position and advance past stall timeout.
        repeat(8) {
            clock += 2_000L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ReaderSpeechController.PLAYBACK_WATCHDOG_INTERVAL_MS))
        }
        assertTrue(player.released)
        assertFalse(controller.state.value.playing)
        assertNotNull(controller.state.value.error)
        controller.clear()
    }

}
