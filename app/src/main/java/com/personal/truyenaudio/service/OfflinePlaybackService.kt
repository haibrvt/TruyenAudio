package com.personal.truyenaudio.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.ui.MainActivity

class OfflinePlaybackService : MediaSessionService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaSession: MediaSession? = null
    private lateinit var prefs: AppPrefs

    private val periodicSaveRunnable = object : Runnable {
        override fun run() {
            val player = mediaSession?.player
            if (player != null && player.isPlaying) {
                persistProgress(player, sync = false, allowZero = false)
                mainHandler.postDelayed(this, SAVE_INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()

        val extractorsFactory = DefaultExtractorsFactory()
            .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this, extractorsFactory))
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                mainHandler.removeCallbacks(periodicSaveRunnable)
                if (isPlaying) {
                    mainHandler.postDelayed(periodicSaveRunnable, SAVE_INTERVAL_MS)
                } else {
                    persistProgress(player, sync = true, allowZero = false)
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                persistProgress(player, sync = true, allowZero = true)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION ||
                    reason == Player.DISCONTINUITY_REASON_SEEK
                ) {
                    persistProgress(player, sync = true, allowZero = true)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                    persistProgress(player, sync = true, allowZero = false)
                }
            }
        })

        val sessionIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionPending = PendingIntent.getActivity(
            this,
            0,
            sessionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionPending)
            .build()
    }

    private fun persistProgress(player: Player, sync: Boolean, allowZero: Boolean) {
        if (player.playbackState == Player.STATE_IDLE) return
        val item = player.currentMediaItem ?: return
        val storyId = item.mediaMetadata.extras?.getString(EXTRA_STORY_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        val chapterId = item.mediaId.takeIf { it.isNotBlank() } ?: return
        val chapterTitle = item.mediaMetadata.title?.toString() ?: ""
        val pos = player.currentPosition.coerceAtLeast(0L)
        val dur = player.duration.coerceAtLeast(0L)
        if (allowZero || pos > 0L) {
            prefs.saveProgress(storyId, chapterId, chapterTitle, pos, dur, sync)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player != null) {
            persistProgress(player, sync = true, allowZero = false)
        }
        if (player == null || !player.playWhenReady || player.playbackState == Player.STATE_IDLE) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(periodicSaveRunnable)
        mediaSession?.let { session ->
            persistProgress(session.player, sync = true, allowZero = false)
            session.player.release()
            session.release()
            mediaSession = null
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_STORY_ID = "extra_story_id"
        private const val SAVE_INTERVAL_MS = 3000L
    }
}
