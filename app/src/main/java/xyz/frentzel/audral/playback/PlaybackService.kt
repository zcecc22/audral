package xyz.frentzel.audral.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import xyz.frentzel.audral.MainActivity
import xyz.frentzel.audral.R
import xyz.frentzel.audral.appContainer
import xyz.frentzel.audral.playback.platform.MusicAttributes

/**
 * Playing with Audral off the screen: the media session behind the lock screen, headset and Bluetooth
 * buttons, its notification, audio focus, and a wake lock while there is sound. Up from the first
 * play until [LINGER_MS] after the last.
 */
class PlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val player by lazy { appContainer.player }
    private lateinit var session: MediaSession
    private lateinit var wakeLock: PowerManager.WakeLock
    private var focused = false
    private var resumeOnFocus = false
    private var ending: Job? = null
    private var lastStart = 0

    private val focus by lazy {
        // Notifications lower the music by themselves; only what takes the sound away comes here.
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(MusicAttributes)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus) player.setPlaying(true)
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        val wasPlaying = player.state.value.playing
                        player.setPlaying(false)
                        // Play has to ask again: during a call the answer is no.
                        focused = false
                        // Two in a row, as an alarm and then a call: still from before the first.
                        resumeOnFocus = resumeOnFocus || wasPlaying
                    }
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        focused = false
                        resumeOnFocus = false
                        player.setPlaying(false)
                    }
                }
            }
            .build()
    }

    /** The headphones were pulled out: don't go on through the speaker. */
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                resumeOnFocus = false
                player.setPlaying(false)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW))
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audral:playback")
        wakeLock.setReferenceCounted(false)
        session = MediaSession(this, "Audral").apply {
            setCallback(Controls())
            setSessionActivity(openApp())
            isActive = true
        }
        registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), RECEIVER_NOT_EXPORTED)
        scope.launch {
            combine(player.nowPlaying, player.state.map { it.info?.durationUs }.distinctUntilChanged(), ::Pair).collect { (now, duration) ->
                session.setMetadata(metadata(now, duration))
                if (player.state.value.playing) wakeLock.acquire(WAKE_LIMIT_MS)
                notifyIfUp()
            }
        }
        scope.launch {
            player.state.map(::playbackState).distinctUntilChanged { a, b -> a.sameAs(b) }.collect { session.setPlaybackState(it.build()) }
        }
        scope.launch {
            player.state.map { it.playing }.distinctUntilChanged().collect(::onPlaying)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        // Every startForegroundService has to be answered, also when it is up already.
        startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        // The play command itself may still be on its way to the engine.
        if (!player.state.value.playing) endLater()
        return START_NOT_STICKY
    }

    private fun onPlaying(playing: Boolean) {
        if (playing) {
            ending?.cancel()
            resumeOnFocus = false
            if (!focused) focused = getSystemService(AudioManager::class.java).requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            // During a call, for one.
            if (!focused) return player.setPlaying(false)
            // Released on pause. The limit is for a bug, not for a long queue: each track renews it.
            wakeLock.acquire(WAKE_LIMIT_MS)
        } else {
            if (wakeLock.isHeld) wakeLock.release()
            endLater()
        }
        notifyIfUp()
    }

    /**
     * Paused, the service stays for a while: once it is gone, Android may not let the headset's button
     * start it again.
     */
    private fun endLater() {
        ending?.cancel()
        ending = scope.launch {
            delay(LINGER_MS)
            // Not if another start is on its way: Android ends the app for leaving that one unanswered.
            stopSelf(lastStart)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.state.value.playing) stopSelf(lastStart)
    }

    override fun onDestroy() {
        player.setPlaying(false)
        unregisterReceiver(unplugged)
        getSystemService(AudioManager::class.java).abandonAudioFocusRequest(focus)
        if (wakeLock.isHeld) wakeLock.release()
        session.release()
        scope.cancel()
        super.onDestroy()
    }

    private inner class Controls : MediaSession.Callback() {
        override fun onPlay() = player.setPlaying(true)
        override fun onPause() {
            resumeOnFocus = false
            player.setPlaying(false)
        }

        override fun onStop() = onPause()
        override fun onSkipToNext() = player.next()
        override fun onSkipToPrevious() = player.previous()
        override fun onSeekTo(pos: Long) = player.seekTo(pos * 1000)
    }

    private fun metadata(now: NowPlaying?, durationUs: Long?): MediaMetadata = MediaMetadata.Builder().apply {
        if (now != null) {
            putString(MediaMetadata.METADATA_KEY_TITLE, now.title)
            putString(MediaMetadata.METADATA_KEY_ARTIST, now.artist)
            putString(MediaMetadata.METADATA_KEY_ALBUM, now.album)
            putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, now.cover)
        }
        // Without a length there is no seek bar.
        if (durationUs != null && durationUs > 0) putLong(MediaMetadata.METADATA_KEY_DURATION, durationUs / 1000)
    }.build()

    /** What the session shows. Android counts the position on by itself, so only jumps are worth telling. */
    private class Shown(val state: Int, val positionMs: Long, val at: Long, val trackId: Long?) {
        fun sameAs(other: Shown): Boolean {
            val expected = positionMs + if (state == PlaybackState.STATE_PLAYING) other.at - at else 0
            return state == other.state && trackId == other.trackId && kotlin.math.abs(other.positionMs - expected) < 1_000
        }

        fun build(): PlaybackState = PlaybackState.Builder()
            .setActions(ACTIONS)
            .setState(state, positionMs, if (state == PlaybackState.STATE_PLAYING) 1f else 0f, at)
            .build()
    }

    private fun playbackState(state: PlayerState) = Shown(
        when {
            state.queue.current == null -> PlaybackState.STATE_NONE
            state.playing && state.buffering -> PlaybackState.STATE_BUFFERING
            state.playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        },
        state.positionUs / 1000,
        android.os.SystemClock.elapsedRealtime(),
        state.queue.current?.id,
    )

    private fun notifyIfUp() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.activeNotifications.any { it.id == NOTIFICATION }) manager.notify(NOTIFICATION, notification())
    }

    /** Android draws the buttons and the seek bar from the session. */
    private fun notification(): Notification {
        val now = player.nowPlaying.value
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_audral)
            .setContentTitle(now?.title ?: "Audral")
            .setContentText(now?.artist)
            .setLargeIcon(now?.cover)
            .setContentIntent(openApp())
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken))
            .build()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).setAction(MainActivity.SHOW_PLAYER),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private companion object {
        const val CHANNEL = "playback"
        const val NOTIFICATION = 1
        const val LINGER_MS = 10 * 60_000L
        const val WAKE_LIMIT_MS = 6 * 3_600_000L
        const val ACTIONS = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO
    }
}
