package com.personal.truyenaudio.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.network.CatalogRepository
import com.personal.truyenaudio.network.PersistentCookieJar
import com.personal.truyenaudio.ui.MainActivity
import java.util.Locale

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

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()

        val extractorsFactory = DefaultExtractorsFactory()
            .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(CatalogRepository.MOBILE_UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(25_000)
            .setReadTimeoutMs(60_000)
        val baseDataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
        val fallbackCookieJar = PersistentCookieJar(this)
        val resolvingFactory = ResolvingDataSource.Factory(baseDataSourceFactory) { dataSpec ->
            val scheme = dataSpec.uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                return@Factory dataSpec
            }
            val urlStr = dataSpec.uri.toString()
            val extraHeaders = LinkedHashMap<String, String>()
            extraHeaders["User-Agent"] = CatalogRepository.MOBILE_UA
            val referer = when {
                urlStr.contains("truyenreviewhay.com", ignoreCase = true) -> AppPrefs.BASE_URL
                urlStr.contains("truyenaudio.org", ignoreCase = true) -> "https://truyenaudio.org/"
                urlStr.contains("truyenaudio.sbs", ignoreCase = true) ||
                    urlStr.contains("archive.org", ignoreCase = true) -> "https://truyenaudio.sbs/"
                urlStr.contains("audiostory.store", ignoreCase = true) -> "https://audiostory.store/"
                urlStr.contains("googlevideo.com", ignoreCase = true) ||
                    urlStr.contains("youtube.com", ignoreCase = true) -> "https://www.youtube.com/"
                urlStr.contains("echop.site", ignoreCase = true) -> "https://echop.site/"
                else -> ""
            }
            if (referer.isNotBlank()) {
                extraHeaders["Referer"] = referer
            }
            val cookieHeader = (CatalogRepository.sharedCookieJar ?: fallbackCookieJar)
                .cookieHeaderFor(urlStr)
            if (cookieHeader.isNotBlank()) {
                extraHeaders["Cookie"] = cookieHeader
            }
            dataSpec.withAdditionalHeaders(extraHeaders)
        }

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(resolvingFactory, extractorsFactory))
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
