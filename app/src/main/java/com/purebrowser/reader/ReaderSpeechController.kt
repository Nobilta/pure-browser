package com.purebrowser.reader

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import java.io.File
import java.io.FileInputStream
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.edit
import com.purebrowser.MainActivity
import com.purebrowser.R
import com.purebrowser.media.BrowserMediaSession
import com.purebrowser.media.MediaPlaybackTracker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/** Window-owned, memory-only article playback. Android's installed engine owns synthesis. */
internal class ReaderSpeechController(
    private val context: Context,
    private val media: BrowserMediaSession,
    private val createPlayer: () -> MediaPlayer = { MediaPlayer() },
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val createEngine: (Context, TextToSpeech.OnInitListener, String?) -> TextToSpeech = { c, listener, engine ->
        TextToSpeech(c, listener, engine)
    },
) : BrowserMediaSession.Owner {
    data class Engine(val name: String, val label: String)
    data class State(
        val documentId: String? = null, val title: String = "", val language: String = "",
        val loading: Boolean = false, val playing: Boolean = false, val completed: Boolean = false,
        val paragraph: Int = 0, val paragraphCount: Int = 0, val preview: String = "",
        val engines: List<Engine> = emptyList(), val engine: String = "",
        val voices: List<SpeechVoice> = emptyList(), val voice: SpeechVoice? = null,
        val automaticVoice: Boolean = true,
        val rate: Float = 1f, val error: Int? = null,
    )
    private val prefs = context.getSharedPreferences("reader_speech", Context.MODE_PRIVATE)
    private fun savedRate() = prefs.getFloat("rate", 1f).takeIf { it.isFinite() }?.coerceIn(.5f, 2f) ?: 1f
    private val mutable = MutableStateFlow(State(rate = savedRate()))
    val state = mutable.asStateFlow()
    private val handler = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val wakeLock = context.getSystemService(android.os.PowerManager::class.java)
        .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "PureBrowser:ReaderSpeech").apply { setReferenceCounted(false) }
    private var synthesisTimeout: Runnable? = null
    private var prepareTimeout: Runnable? = null
    private var playbackWatchdog: Runnable? = null
    private var focus: AudioFocusRequest? = null
    private var focusGeneration = 0L
    private var tts: TextToSpeech? = null
    private var player: MediaPlayer? = null
    private var audioInput: FileInputStream? = null
    private val audioDirectory = File(context.cacheDir, "reader-speech")
    init {
        // A process can die between creating a synthesis target and unlinking it.
        // No article/audio is restored; remove only this feature's temporary files.
        audioDirectory.listFiles()?.forEach { it.delete() }
    }
    private var initTimeout: Runnable? = null
    private var engineGeneration = 0L
    private var utterance = 0L
    private var chunks = emptyList<ReaderSpeechText.Chunk>()
    private var index = 0
    private var privateArticle = false
    private var initialized = false
    private val current get() = mutable.value
    private val voiceKey get() = "voice:${current.engine}:${current.language}"

    fun prepare(documentId: String, article: ReaderArticle, incognito: Boolean) {
        clear()
        privateArticle = incognito
        val locale = ReaderSpeechText.articleLocale(article)
        chunks = ReaderSpeechText.chunks(article.paragraphs, locale ?: Locale.ROOT, minOf(500, TextToSpeech.getMaxSpeechInputLength()))
        mutable.value = current.copy(documentId = documentId, title = article.title,
            language = locale?.toLanguageTag().orEmpty(), paragraphCount = article.paragraphs.size,
            paragraph = chunks.firstOrNull()?.paragraph ?: 0,
            preview = chunks.firstOrNull()?.text.orEmpty(), error = if (chunks.isEmpty()) R.string.speech_no_text else null)
        refreshEngine()
    }

    fun reloadRate() {
        val rate = savedRate()
        if (current.rate == rate) return
        applyRate(rate)
    }

    fun refreshEngine() {
        if (current.documentId == null || current.loading || current.playing) return
        initialize(prefs.getString("engine", "").orEmpty(), preserveVoice = true)
    }

    val usesSystemEngine get() = prefs.getString("engine", "").isNullOrBlank()

    fun selectAutomaticVoice() {
        pause()
        prefs.edit { remove(voiceKey) }
        val language = current.language.takeIf { it.isNotBlank() }?.let(Locale::forLanguageTag)
        mutable.value = current.copy(voice = ReaderSpeechText.chooseVoice(current.voices, language, null), automaticVoice = true, error = null)
    }

    fun selectEngine(name: String) {
        prefs.edit { putString("engine", name) }
        initialize(name)
    }

    @Suppress("DEPRECATION")
    private fun initialize(requested: String, preserveVoice: Boolean = false) {
        // An unknown-language choice belongs to this article, not a shared preference.
        // Keep it across settings refresh only while the same engine still offers it.
        val previousEngine = current.engine
        val previousVoice = current.voice?.name?.takeIf { preserveVoice && !current.automaticVoice }
        pause()
        media.detach(this)
        initialized = false
        initTimeout?.let(handler::removeCallbacks)
        val generation = ++engineGeneration
        tts?.shutdown(); tts = null
        val engines = context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
            .filter { it.serviceInfo.enabled && it.serviceInfo.applicationInfo.enabled }
            .map { Engine(it.serviceInfo.packageName, it.loadLabel(context.packageManager).toString()) }
            .distinctBy { it.name }.sortedBy { it.label }
        mutable.value = current.copy(engines = engines, engine = requested, loading = true, voices = emptyList(), voice = null, error = null)
        if (engines.isEmpty() || (requested.isNotBlank() && engines.none { it.name == requested })) {
            mutable.value = current.copy(loading = false, error = R.string.speech_engine_unavailable)
            return
        }
        initTimeout = Runnable {
            if (generation == engineGeneration && current.loading) {
                ++engineGeneration
                tts?.shutdown(); tts = null
                mutable.value = current.copy(loading = false, error = R.string.speech_engine_unavailable)
            }
        }.also { handler.postDelayed(it, 10_000) }
        // A posted callback cannot race assignment even when a vendor reports init synchronously.
        tts = createEngine(context, TextToSpeech.OnInitListener { status -> handler.post {
            if (generation != engineGeneration) return@post
            initTimeout?.let(handler::removeCallbacks); initTimeout = null
            val engine = tts ?: return@post
            if (status != TextToSpeech.SUCCESS) {
                engine.shutdown()
                tts = null
                mutable.value = current.copy(loading = false, error = R.string.speech_engine_unavailable)
                return@post
            }
            initialized = true
            engine.setAudioAttributes(attributes)
            val name = requested.ifBlank { engine.defaultEngine.orEmpty() }
            val colorOsAccessibility = engines.any { it.name == name && it.label == "TTS Accessibility Engine" }
            val voices = engine.voices.orEmpty().filter {
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
            }.map { SpeechVoice(it.name, ReaderSpeechText.voiceLocale(it.locale, colorOsAccessibility), it.isNetworkConnectionRequired, it.quality) }
                .sortedWith(compareBy<SpeechVoice> { it.network }.thenBy { it.locale.toLanguageTag() }.thenBy { it.name })
            mutable.value = current.copy(loading = false, engine = name, voices = voices)
            val language = current.language.takeIf { it.isNotBlank() }?.let(Locale::forLanguageTag)
            val preferred = previousVoice?.takeIf { name == previousEngine && voices.any { voice -> voice.name == it } }
                ?: if (current.language.isBlank()) null else prefs.getString(voiceKey, null)
            val selected = ReaderSpeechText.chooseVoice(voices, language, preferred)
            mutable.value = current.copy(voice = selected, automaticVoice = preferred == null || selected?.name != preferred)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) { handler.post {
                    if (generation != engineGeneration || id != utterance.toString() || !current.playing) return@post
                    synthesisTimeout?.let(handler::removeCallbacks); synthesisTimeout = null
                    playSynthesizedAudio(id)
                } }
                @Deprecated("Android legacy error callback")
                override fun onError(id: String?) = onError(id, TextToSpeech.ERROR)
                override fun onError(id: String?, code: Int) { handler.post {
                    if (generation == engineGeneration && id == utterance.toString() && current.playing) fail(R.string.speech_failed)
                } }
                override fun onStop(id: String?, interrupted: Boolean) { handler.post {
                    if (generation == engineGeneration && id == utterance.toString() && current.playing) pause()
                } }
            })
        } }, requested.takeIf { it.isNotBlank() })
    }

    /** Online voices are selected only by the voice picker after its privacy confirmation. */
    fun selectVoice(name: String) {
        val voice = current.voices.firstOrNull { it.name == name } ?: return
        pause()
        if (current.language.isNotBlank()) prefs.edit { putString(voiceKey, name) }
        mutable.value = current.copy(voice = voice, automaticVoice = false, error = null)
    }

    fun setRate(rate: Float) {
        if (!rate.isFinite()) return
        val value = rate.coerceIn(.5f, 2f)
        prefs.edit { putFloat("rate", value) }
        applyRate(value)
    }

    private fun applyRate(value: Float) {
        val resume = current.playing
        pause()
        mutable.value = current.copy(rate = value)
        if (resume) play()
    }

    fun play() {
        if (!initialized || current.loading || current.voice == null || chunks.isEmpty() || current.playing) return
        if (current.completed) index = 0
        val engine = tts ?: return
        val voice = engine.voices.orEmpty().firstOrNull { it.name == current.voice?.name }
        if (voice == null || engine.setVoice(voice) != TextToSpeech.SUCCESS || engine.setSpeechRate(current.rate) != TextToSpeech.SUCCESS) {
            fail(R.string.speech_voice_unavailable); return
        }
        val focusId = ++focusGeneration
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change ->
                if (focusId == focusGeneration && change != AudioManager.AUDIOFOCUS_GAIN) pause()
            }, handler).build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            fail(R.string.speech_focus_unavailable); return
        }
        focus = request
        wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        mutable.value = current.copy(playing = true, completed = false, error = null)
        publishMedia()
        speakChunk()
    }

    private fun speakChunk() {
        val chunk = chunks.getOrNull(index) ?: return
        mutable.value = current.copy(paragraph = chunk.paragraph, preview = chunk.text)
        val id = (++utterance).toString()
        releaseAudio()
        if (current.playing) wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        synthesisTimeout?.let(handler::removeCallbacks)
        synthesisTimeout = Runnable {
            if (id == utterance.toString() && current.playing) fail(R.string.speech_failed)
        }.also { handler.postDelayed(it, SYNTHESIS_TIMEOUT_MS) }
        try {
            check(audioDirectory.isDirectory || audioDirectory.mkdirs())
            val file = File.createTempFile("utterance-", ".wav", audioDirectory)
            try {
                // Keep a read descriptor while the engine writes its own descriptor. Once
                // queued, unlink the pathname immediately: the audio survives only in these
                // open descriptors, including during a private session or process crash.
                audioInput = FileInputStream(file)
                if (tts?.synthesizeToFile(chunk.text, null, file, id) != TextToSpeech.SUCCESS) fail(R.string.speech_failed)
            } finally { file.delete() }
        } catch (_: java.io.IOException) { fail(R.string.speech_failed) }
        catch (_: IllegalStateException) { fail(R.string.speech_failed) }
        if (current.playing) publishMedia()
    }

    private fun playSynthesizedAudio(id: String) {
        val input = audioInput ?: run { fail(R.string.speech_failed); return }
        try {
            val output = createPlayer()
            player = output
            output.setAudioAttributes(attributes)
            output.setDataSource(input.fd)
            input.close(); audioInput = null
            output.setOnPreparedListener {
                if (player === output && current.playing && id == utterance.toString()) {
                    prepareTimeout?.let(handler::removeCallbacks); prepareTimeout = null
                    wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
                    output.start()
                    schedulePlaybackWatchdog(output, id)
                    publishMedia()
                }
            }
            output.setOnCompletionListener {
                if (player !== output || !current.playing || id != utterance.toString()) return@setOnCompletionListener
                releaseAudio()
                if (index + 1 < chunks.size) { index++; speakChunk() }
                else { pause(); mutable.value = current.copy(completed = true); media.detach(this) }
            }
            output.setOnErrorListener { _, _, _ ->
                if (player === output && id == utterance.toString()) fail(R.string.speech_failed)
                true
            }
            prepareTimeout?.let(handler::removeCallbacks)
            prepareTimeout = Runnable {
                if (player === output && current.playing && id == utterance.toString()) fail(R.string.speech_failed)
            }.also { handler.postDelayed(it, PREPARE_TIMEOUT_MS) }
            output.prepareAsync()
        } catch (_: java.io.IOException) { fail(R.string.speech_failed) }
        catch (_: IllegalStateException) { fail(R.string.speech_failed) }
        catch (_: IllegalArgumentException) { fail(R.string.speech_failed) }
    }

    private fun schedulePlaybackWatchdog(output: MediaPlayer, id: String) {
        playbackWatchdog?.let(handler::removeCallbacks)
        var lastPosition = runCatching { output.currentPosition }.getOrDefault(0)
        var lastProgressMs = nowMs()
        val task = object : Runnable {
            override fun run() {
                if (player !== output || !current.playing || id != utterance.toString()) return
                val position = runCatching { output.currentPosition }.getOrDefault(-1)
                val now = nowMs()
                if (position > lastPosition) {
                    lastPosition = position
                    lastProgressMs = now
                    wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
                } else if (now - lastProgressMs >= PLAYBACK_STALL_TIMEOUT_MS) {
                    fail(R.string.speech_failed)
                    return
                }
                handler.postDelayed(this, PLAYBACK_WATCHDOG_INTERVAL_MS)
            }
        }
        playbackWatchdog = task
        handler.postDelayed(task, PLAYBACK_WATCHDOG_INTERVAL_MS)
    }

    private fun releaseAudio() {
        prepareTimeout?.let(handler::removeCallbacks); prepareTimeout = null
        playbackWatchdog?.let(handler::removeCallbacks); playbackWatchdog = null
        player?.release(); player = null
        audioInput?.close(); audioInput = null
    }

    fun pause() {
        ++utterance // stop/done callbacks from the previous request cannot advance the new one.
        tts?.stop()
        synthesisTimeout?.let(handler::removeCallbacks); synthesisTimeout = null
        if (wakeLock.isHeld) wakeLock.release()
        releaseAudio()
        ++focusGeneration
        focus?.let(audio::abandonAudioFocusRequest); focus = null
        if (current.playing) { mutable.value = current.copy(playing = false); publishMedia() }
    }

    private fun fail(message: Int) { pause(); mutable.value = current.copy(error = message) }

    fun skip(delta: Int) {
        val target = if (delta > 0) chunks.firstOrNull { it.paragraph > current.paragraph }
            else chunks.lastOrNull { it.paragraph < current.paragraph }
        val paragraph = target?.paragraph ?: return
        val next = chunks.indexOfFirst { it.paragraph == paragraph }
        val resume = current.playing
        pause(); index = next
        mutable.value = current.copy(paragraph = paragraph, preview = chunks[index].text, completed = false)
        if (resume) play() else publishMedia()
    }

    fun clear() {
        pause(); media.detach(this)
        ++engineGeneration
        initTimeout?.let(handler::removeCallbacks); initTimeout = null
        tts?.shutdown(); tts = null; initialized = false
        chunks = emptyList(); index = 0; privateArticle = false
        mutable.value = State(rate = current.rate)
    }

    private fun publishMedia() {
        if (current.documentId == null) return
        media.update(this, MediaPlaybackTracker.Signal(isPlaying = current.playing, hasMedia = true,
            frameId = "reader", videoId = current.documentId.orEmpty(), playbackRate = current.rate),
            current.title, privateArticle, allowBackground = true)
    }
    override val isSpeech get() = true
    override val canSkipPrevious get() = chunks.firstOrNull()?.let { it.paragraph < current.paragraph } == true
    override val canSkipNext get() = chunks.lastOrNull()?.let { it.paragraph > current.paragraph } == true
    override fun skipPrevious() = skip(-1)
    override fun skipNext() = skip(1)
    override fun stop() = clear()
    override fun setPlaying(playing: Boolean) { if (playing) play() else pause() }
    override fun seek(positionMs: Long) = Unit
    override fun openIntent(): Intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    internal companion object {
        const val SYNTHESIS_TIMEOUT_MS = 30_000L
        const val PREPARE_TIMEOUT_MS = 10_000L
        const val PLAYBACK_WATCHDOG_INTERVAL_MS = 2_000L
        const val PLAYBACK_STALL_TIMEOUT_MS = 15_000L
        const val WAKE_LOCK_TIMEOUT_MS = 120_000L
    }
}
