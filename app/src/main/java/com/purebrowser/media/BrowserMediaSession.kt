package com.purebrowser.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import androidx.core.content.ContextCompat
import com.purebrowser.R
import java.lang.ref.WeakReference

/** One system media owner for web playback or reader speech. Decoders stay with their owners. */
class BrowserMediaSession(private val context: Context) {
    interface Owner {
        fun setPlaying(playing: Boolean)
        fun seek(positionMs: Long)
        fun openIntent(): Intent
        val isSpeech: Boolean get() = false
        val canSkipPrevious: Boolean get() = false
        val canSkipNext: Boolean get() = false
        fun skipPrevious() {}
        fun skipNext() {}
        fun stop() { setPlaying(false) }
    }
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private var owner = WeakReference<Owner>(null)
    private val waitingForPause = java.util.WeakHashMap<Owner, Pair<String, String?>>()
    private var signal = MediaPlaybackTracker.Signal()
    private var title = ""
    private var backgroundAllowed = false
    private var serviceRequested = false
    /** Keep the stopped owner until its asynchronous pause reaches the media probe. */
    private var awaitingStop = false
    /** Identifies the document the current controls belong to; stale intents are ignored. */
    private var ownerToken = 0L
    /** PendingIntents minted for [ownerToken]; the previous set is cancelled when it changes. */
    private val actionIntents = mutableMapOf<String, PendingIntent>()
    private var session: MediaSession? = null
    // Chromium's AudioFocusDelegate already requests focus for the decoder. A second
    // app request steals focus from that delegate (even in the same UID) and pauses it.
    // System focus loss reaches the existing delegate; probe signals update this session.

    init {
        notifications.createNotificationChannel(NotificationChannel(CHANNEL,
            context.getString(R.string.media_notification_channel), NotificationManager.IMPORTANCE_LOW))
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) owner.get()?.setPlaying(false)
            }
        }, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun update(source: Owner, value: MediaPlaybackTracker.Signal, name: String,
        incognito: Boolean, allowBackground: Boolean) {
        if (owner.get() !== source) {
            val waiting = waitingForPause[source]
            if (waiting != null) {
                if (value.isPlaying && waiting == (value.identity to value.sourceUrl)) return
                waitingForPause.remove(source)
            }
            if (!value.isPlaying) return
            owner.get()?.let { previous ->
                // WebView acknowledges pause asynchronously. Its in-flight PLAYING report
                // must not immediately reclaim the session from a newly started reader.
                if (!previous.isSpeech && signal.isPlaying) waitingForPause[previous] = signal.identity to signal.sourceUrl
                previous.setPlaying(false)
            }
            releaseSession()
            owner = WeakReference(source)
            ownerToken++
            awaitingStop = false
        }
        val sameMedia = signal.identity == value.identity && signal.sourceUrl == value.sourceUrl
        if (!value.hasMedia || !value.playbackAvailable || (!value.isPlaying && !sameMedia)) {
            detach(source)
            return
        }
        if (awaitingStop) {
            if (!value.isPlaying) { detach(source); return }
            if (sameMedia) return
            awaitingStop = false
        }
        signal = value; title = if (incognito) "" else name.take(256)
        backgroundAllowed = allowBackground
        // A private page gets the same controls; its metadata stays generic so the lock
        // screen never names the page, its address or its site.
        val active = session ?: MediaSession(context, "PureBrowser").also { created ->
            created.setCallback(object : MediaSession.Callback() {
                override fun onPlay() = command(ACTION_PLAY)
                override fun onPause() = command(ACTION_PAUSE)
                override fun onStop() = command(ACTION_STOP)
                override fun onSeekTo(pos: Long) { owner.get()?.seek(pos) }
                override fun onSkipToPrevious() = command(ACTION_PREVIOUS)
                override fun onSkipToNext() = command(ACTION_NEXT)
            })
            session = created
        }
        active.isActive = true
        val hasTimeline = !source.isSpeech && value.duration > 0
        active.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, metadataTitle()).apply {
                if (hasTimeline) putLong(MediaMetadata.METADATA_KEY_DURATION, (value.duration * 1000).toLong())
            }.build())
        var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or PlaybackState.ACTION_PLAY_PAUSE
        if (value.canSeek) actions = actions or PlaybackState.ACTION_SEEK_TO
        if (source.canSkipPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (source.canSkipNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        active.setPlaybackState(PlaybackState.Builder().setActions(actions)
            .setState(if (value.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                if (hasTimeline) (value.position * 1000).toLong() else PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (hasTimeline && value.isPlaying) value.playbackRate ?: 1f else 0f).build())
        active.setSessionActivity(openPage())
        if (backgroundAllowed && value.isPlaying) ensureService()
        else if (serviceRequested && !source.isSpeech) stopService()
        if (serviceRequested) notifications.notify(NOTIFICATION_ID, notification())
    }

    fun detach(source: Owner) {
        waitingForPause.remove(source)
        if (owner.get() !== source) return
        owner.clear()
        signal = MediaPlaybackTracker.Signal()
        title = ""
        backgroundAllowed = false
        awaitingStop = false
        ownerToken++
        releaseSession()
        stopService()
    }

    private fun releaseSession() {
        actionIntents.values.forEach { it.cancel() }
        actionIntents.clear()
        val previous = session ?: return
        session = null
        previous.setCallback(null)
        previous.setPlaybackState(PlaybackState.Builder()
            .setState(PlaybackState.STATE_STOPPED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f).build())
        previous.setMetadata(null)
        previous.isActive = false
        // Inactive alone leaves Android holding a live token and stale PLAYING state.
        previous.release()
    }

    private fun metadataTitle(): String = title.ifBlank { context.getString(R.string.app_name) }

    private fun openPage(): PendingIntent = PendingIntent.getActivity(context, 70,
        owner.get()?.openIntent() ?: Intent(context, com.purebrowser.MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun action(name: String): PendingIntent {
        return actionIntents.getOrPut(name) {
            PendingIntent.getForegroundService(context, name.hashCode(),
                Intent(context, MediaPlaybackService::class.java)
                    .setAction(name + ACTION_TOKEN_SEPARATOR + ownerToken)
                    .putExtra(MediaPlaybackService.EXTRA_OWNER_TOKEN, ownerToken),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
    }

    fun command(action: String?, fromService: Boolean = false, ownerToken: Long = 0L) {
        if (fromService) serviceRequested = true
        // A control can arrive after navigation, a mode switch or a session end. The token
        // names the document the user was controlling; a stale one is ignored and must not
        // stop the playback that replaced it. If nothing owns media any more, the service this
        // intent just started would otherwise keep a notification alive for nobody.
        if ((fromService && action != null && ownerToken == 0L) ||
            (ownerToken != 0L && ownerToken != this.ownerToken)) {
            if (fromService && !(backgroundAllowed && (signal.isPlaying || owner.get()?.isSpeech == true))) {
                stopService()
            }
            return
        }
        val target = owner.get()?.takeUnless { awaitingStop } ?: run { stopService(); return }
        if (fromService && !backgroundAllowed) { stopService(); return }
        when (action) {
            ACTION_PLAY -> {
                if (backgroundAllowed && !fromService) {
                    serviceRequested = runCatching {
                        ContextCompat.startForegroundService(context,
                            Intent(context, MediaPlaybackService::class.java).setAction(ACTION_PLAY)
                                .putExtra(MediaPlaybackService.EXTRA_OWNER_TOKEN, this.ownerToken)); true
                    }.getOrDefault(false)
                    if (!serviceRequested) target.setPlaying(true)
                } else target.setPlaying(true)
            }
            ACTION_PAUSE -> { target.setPlaying(false); if (!target.isSpeech) stopService() }
            ACTION_PREVIOUS -> if (target.canSkipPrevious) target.skipPrevious()
            ACTION_NEXT -> if (target.canSkipNext) target.skipNext()
            ACTION_STOP -> {
                // Releasing the owner immediately lets an in-flight PLAYING report
                // acquire a new session before WebView acknowledges the pause.
                awaitingStop = true
                signal = signal.copy(isPlaying = false)
                this.ownerToken++
                releaseSession()
                stopService()
                target.stop()
            }
            null -> if (!signal.isPlaying && !target.isSpeech) stopService()
        }
    }

    private fun ensureService() {
        if (serviceRequested) return
        serviceRequested = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, MediaPlaybackService::class.java)); true
        }.getOrDefault(false)
    }
    private fun stopService() {
        val requested = serviceRequested
        serviceRequested = false
        try { if (requested) {
            // stopService can cancel a queued foreground start before the service
            // can acknowledge it, which Android treats as a fatal startup failure.
            // Deliver shutdown in start order; stopSelfResult keeps newer starts alive.
            context.startService(Intent(context, MediaPlaybackService::class.java)
                .setAction(MediaPlaybackService.ACTION_FINISH))
        } } catch (_: IllegalStateException) {
            // The OS can restrict the app after it accepted our foreground start.
            // Only a rejected finish falls back to stopping; normal queued starts
            // must still reach startForeground before the ordered finish command.
            context.stopService(Intent(context, MediaPlaybackService::class.java))
        } finally {
            notifications.cancel(NOTIFICATION_ID)
        }
    }
    fun serviceStopped() { serviceRequested = false }
    fun taskRemoved(rootIntent: Intent?) {
        val current = owner.get() ?: run { stopService(); return }
        if (rootIntent?.component == current.openIntent().component) command(ACTION_STOP)
    }
    fun notification(withControls: Boolean = true): Notification {
        val paused = !signal.isPlaying
        val builder = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_ui_play)
            .setContentTitle(metadataTitle()).setContentIntent(openPage())
            .setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(!paused)
        val speech = owner.get()?.isSpeech == true
        var actionCount = 0
        fun add(icon: Int, label: Int, command: String) {
            builder.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, icon),
                context.getString(label), action(command)).build())
            actionCount++
        }
        if (withControls) {
            if (speech && owner.get()?.canSkipPrevious == true) add(R.drawable.ic_ui_back, R.string.speech_previous, ACTION_PREVIOUS)
            add(if (paused) R.drawable.ic_ui_play else R.drawable.ic_ui_pause,
                if (speech) { if (paused) R.string.speech_play else R.string.speech_pause }
                else { if (paused) R.string.ui_play_video else R.string.ui_pause_video }, if (paused) ACTION_PLAY else ACTION_PAUSE)
            if (speech && owner.get()?.canSkipNext == true) add(R.drawable.ic_ui_forward, R.string.speech_next, ACTION_NEXT)
            add(R.drawable.ic_ui_close, R.string.ui_close, ACTION_STOP)
        }
        session?.let {
            val style = Notification.MediaStyle().setMediaSession(it.sessionToken)
            if (withControls) style.setShowActionsInCompactView(*(0 until minOf(3, actionCount)).toList().toIntArray())
            builder.setStyle(style)
        }
        return builder.build()
    }
    companion object {
        const val NOTIFICATION_ID = 2002
        internal const val ACTION_TOKEN_SEPARATOR = '@'
        private const val CHANNEL = "web_media"
        const val ACTION_PLAY = "com.purebrowser.media.PLAY"
        const val ACTION_PAUSE = "com.purebrowser.media.PAUSE"
        const val ACTION_PREVIOUS = "com.purebrowser.media.PREVIOUS"
        const val ACTION_NEXT = "com.purebrowser.media.NEXT"
        const val ACTION_STOP = "com.purebrowser.media.STOP"
    }
}
