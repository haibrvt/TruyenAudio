package com.personal.truyenaudio.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.databinding.ActivityVideoPlayerBinding
import com.personal.truyenaudio.network.FacebookVideoRepository
import com.personal.truyenaudio.network.YouTubeAudioRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class VideoPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVideoPlayerBinding
    private lateinit var prefs: AppPrefs
    private val youTubeRepo = YouTubeAudioRepository()
    private val facebookRepo = FacebookVideoRepository()
    private var exoPlayer: ExoPlayer? = null

    private var episodeUrls: ArrayList<String> = arrayListOf()
    private var episodeTitles: ArrayList<String> = arrayListOf()
    private var currentIndex: Int = 0
    private var storyId: String = ""
    private var pendingSeekPosMs: Long = 0L
    private var streamPreparedForCurrentEpisode: Boolean = false
    private var activeFacebookFallbackUrl: String? = null
    private var resolveJob: Job? = null
    private val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f)
    private var speedIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityVideoPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        episodeUrls = intent.getStringArrayListExtra(EXTRA_URLS) ?: arrayListOf()
        episodeTitles = intent.getStringArrayListExtra(EXTRA_TITLES) ?: arrayListOf()
        currentIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, (episodeUrls.size - 1).coerceAtLeast(0))
        storyId = intent.getStringExtra(EXTRA_STORY_ID).orEmpty()
        pendingSeekPosMs = intent.getLongExtra(EXTRA_START_POSITION_MS, 0L).coerceAtLeast(0L)

        binding.btnVideoBack.setOnClickListener { finish() }
        binding.btnVideoSpeed.setOnClickListener { cycleSpeed() }
        binding.btnVideoNext.setOnClickListener {
            if (currentIndex + 1 < episodeUrls.size) {
                playEpisode(currentIndex + 1, isInitial = false)
            }
        }

        if (episodeUrls.isEmpty()) {
            Toast.makeText(this, "Không có video để phát", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        playEpisode(currentIndex, isInitial = true)
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % speeds.size
        val spd = speeds[speedIndex]
        binding.btnVideoSpeed.text = "${spd}x"
        exoPlayer?.setPlaybackSpeed(spd)
    }

    private fun ensureExoPlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        return ExoPlayer.Builder(this).build().also { player ->
            exoPlayer = player
            binding.videoPlayerView.player = player
            player.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!isPlaying) {
                        saveVideoProgress(sync = false)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) {
                        if (currentIndex + 1 < episodeUrls.size) {
                            playEpisode(currentIndex + 1, isInitial = false)
                        } else {
                            saveVideoProgress(sync = true)
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    val fbUrl = activeFacebookFallbackUrl
                    if (fbUrl != null) {
                        activeFacebookFallbackUrl = null
                        playFacebookWebView(fbUrl)
                    } else {
                        Toast.makeText(
                            this@VideoPlayerActivity,
                            "Không phát được video: ${error.message ?: "Lỗi phát"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            })
        }
    }

    private fun playEpisode(index: Int, isInitial: Boolean = false) {
        resolveJob?.cancel()
        activeFacebookFallbackUrl = null
        currentIndex = index.coerceIn(0, episodeUrls.lastIndex)
        if (!isInitial) {
            pendingSeekPosMs = 0L
        }
        streamPreparedForCurrentEpisode = false
        val rawUrl = episodeUrls[currentIndex]
        val title = episodeTitles.getOrNull(currentIndex).orEmpty().ifBlank { "Video ${currentIndex + 1}" }
        binding.tvVideoTitle.text = title
        binding.btnVideoNext.visibility = if (currentIndex + 1 < episodeUrls.size) View.VISIBLE else View.GONE

        if (!isInitial) {
            saveVideoProgress(sync = true, forceZero = true)
        } else if (YouTubeAudioRepository.isTikTokUrl(rawUrl)) {
            saveVideoProgress(sync = true, forceZero = true)
        }

        when {
            YouTubeAudioRepository.isTikTokUrl(rawUrl) -> playTikTok(rawUrl)
            FacebookVideoRepository.isFacebookUrl(rawUrl) -> playFacebook(rawUrl)
            else -> playYouTubeDirect(rawUrl)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun playTikTok(rawUrl: String) {
        exoPlayer?.stop()
        binding.videoPlayerView.visibility = View.GONE
        binding.btnVideoSpeed.visibility = View.GONE
        binding.tiktokWebView.visibility = View.VISIBLE
        binding.videoLoading.visibility = View.VISIBLE

        val web = binding.tiktokWebView
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                binding.videoLoading.visibility = View.GONE
            }
        }

        resolveJob = lifecycleScope.launch {
            try {
                val resolved = runCatching { youTubeRepo.resolveTikTokUrl(rawUrl) }.getOrDefault(rawUrl)
                if (!isActive) return@launch
                val videoId = YouTubeAudioRepository.extractTikTokVideoId(resolved)
                val targetUrl = if (!videoId.isNullOrBlank()) {
                    "https://www.tiktok.com/player/v1/$videoId?autoplay=1&music_info=1&description=1"
                } else {
                    resolved
                }
                web.loadUrl(targetUrl)
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun playFacebook(rawUrl: String) {
        binding.tiktokWebView.visibility = View.GONE
        binding.tiktokWebView.loadUrl("about:blank")
        binding.videoPlayerView.visibility = View.VISIBLE
        binding.btnVideoSpeed.visibility = View.VISIBLE
        binding.videoLoading.visibility = View.VISIBLE

        val player = ensureExoPlayer()
        resolveJob = lifecycleScope.launch {
            try {
                val info = runCatching { facebookRepo.resolveVideoInfo(rawUrl) }.getOrNull()
                if (!isActive) return@launch
                val canonicalUrl = info?.canonicalUrl ?: rawUrl
                if (info != null && info.title.isNotBlank() && !info.title.equals("Video Facebook", ignoreCase = true)) {
                    val existingTitle = episodeTitles.getOrNull(currentIndex).orEmpty()
                    if (existingTitle.isBlank() ||
                        existingTitle.startsWith("Video Facebook", ignoreCase = true) ||
                        existingTitle.startsWith("Facebook", ignoreCase = true)
                    ) {
                        if (currentIndex < episodeTitles.size) {
                            episodeTitles[currentIndex] = info.title
                        }
                        binding.tvVideoTitle.text = info.title
                    }
                }

                activeFacebookFallbackUrl = canonicalUrl
                val stream = runCatching { facebookRepo.resolveDirectVideoUrl(canonicalUrl) }.getOrNull()
                if (!isActive) return@launch

                if (stream != null) {
                    val factory = DefaultHttpDataSource.Factory()
                        .setUserAgent(FacebookVideoRepository.MOBILE_UA)
                        .setAllowCrossProtocolRedirects(true)
                    val mediaSource = ProgressiveMediaSource.Factory(factory)
                        .createMediaSource(MediaItem.fromUri(stream.videoUrl))
                    player.setMediaSource(mediaSource)
                    val seekPos = pendingSeekPosMs
                    pendingSeekPosMs = 0L
                    if (seekPos > 0L) {
                        player.seekTo(seekPos)
                    }
                    player.setPlaybackSpeed(speeds[speedIndex])
                    player.prepare()
                    streamPreparedForCurrentEpisode = true
                    player.play()
                    binding.videoLoading.visibility = View.GONE
                } else {
                    activeFacebookFallbackUrl = null
                    playFacebookWebView(canonicalUrl)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                activeFacebookFallbackUrl = null
                playFacebookWebView(rawUrl)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun playFacebookWebView(canonicalUrl: String) {
        exoPlayer?.stop()
        streamPreparedForCurrentEpisode = false
        binding.videoPlayerView.visibility = View.GONE
        binding.btnVideoSpeed.visibility = View.GONE
        binding.tiktokWebView.visibility = View.VISIBLE
        binding.videoLoading.visibility = View.VISIBLE

        val web = binding.tiktokWebView
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        web.settings.userAgentString = FacebookVideoRepository.MOBILE_UA
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                return !(url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                val safeUrl = url.orEmpty()
                return !(safeUrl.startsWith("http://", ignoreCase = true) || safeUrl.startsWith("https://", ignoreCase = true))
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.videoLoading.visibility = View.GONE
            }
        }
        web.loadUrl(FacebookVideoRepository.buildEmbedUrl(canonicalUrl, autoplay = true))
    }

    @OptIn(UnstableApi::class)
    private fun playYouTubeDirect(rawUrl: String) {
        binding.tiktokWebView.visibility = View.GONE
        binding.tiktokWebView.loadUrl("about:blank")
        binding.videoPlayerView.visibility = View.VISIBLE
        binding.btnVideoSpeed.visibility = View.VISIBLE
        binding.videoLoading.visibility = View.VISIBLE

        val player = ensureExoPlayer()
        resolveJob = lifecycleScope.launch {
            try {
                val resolved = youTubeRepo.resolveDirectVideoStream(rawUrl)
                if (!isActive) return@launch
                if (resolved.audioUrl != null) {
                    val factory = DefaultHttpDataSource.Factory()
                        .setAllowCrossProtocolRedirects(true)
                    val videoSource = ProgressiveMediaSource.Factory(factory)
                        .createMediaSource(MediaItem.fromUri(resolved.videoUrl))
                    val audioSource = ProgressiveMediaSource.Factory(factory)
                        .createMediaSource(MediaItem.fromUri(resolved.audioUrl))
                    player.setMediaSource(MergingMediaSource(videoSource, audioSource))
                } else {
                    player.setMediaItem(MediaItem.fromUri(resolved.videoUrl))
                }
                val seekPos = pendingSeekPosMs
                pendingSeekPosMs = 0L
                if (seekPos > 0L) {
                    player.seekTo(seekPos)
                }
                player.setPlaybackSpeed(speeds[speedIndex])
                player.prepare()
                streamPreparedForCurrentEpisode = true
                player.play()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Toast.makeText(
                    this@VideoPlayerActivity,
                    "Không phát được video: ${t.message ?: "Lỗi mạng"}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                binding.videoLoading.visibility = View.GONE
            }
        }
    }

    private fun saveVideoProgress(sync: Boolean = false, forceZero: Boolean = false) {
        if (storyId.isBlank()) return
        val url = episodeUrls.getOrNull(currentIndex) ?: return
        val title = episodeTitles.getOrNull(currentIndex).orEmpty().ifBlank { "Video ${currentIndex + 1}" }
        val isWebPlayback = binding.tiktokWebView.visibility == View.VISIBLE || YouTubeAudioRepository.isTikTokUrl(url)
        val player = exoPlayer
        val posMs = when {
            forceZero || isWebPlayback -> 0L
            streamPreparedForCurrentEpisode && player != null -> player.currentPosition.coerceAtLeast(0L)
            else -> pendingSeekPosMs.coerceAtLeast(0L)
        }
        val durMs = if (!isWebPlayback && streamPreparedForCurrentEpisode && player != null && player.duration > 0L) {
            player.duration
        } else {
            0L
        }
        prefs.saveProgress(storyId, url, title, posMs, durMs, sync = sync)
    }

    override fun onPause() {
        super.onPause()
        saveVideoProgress(sync = true)
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        saveVideoProgress(sync = true)
        resolveJob?.cancel()
        exoPlayer?.release()
        exoPlayer = null
        binding.tiktokWebView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URLS = "extra_urls"
        private const val EXTRA_TITLES = "extra_titles"
        private const val EXTRA_INDEX = "extra_index"
        private const val EXTRA_STORY_ID = "extra_story_id"
        private const val EXTRA_START_POSITION_MS = "extra_start_position_ms"

        fun launch(
            context: Context,
            urls: List<String>,
            titles: List<String>,
            startIndex: Int = 0,
            storyId: String = "",
            startPositionMs: Long = 0L
        ) {
            val intent = Intent(context, VideoPlayerActivity::class.java).apply {
                putStringArrayListExtra(EXTRA_URLS, ArrayList(urls))
                putStringArrayListExtra(EXTRA_TITLES, ArrayList(titles))
                putExtra(EXTRA_INDEX, startIndex)
                putExtra(EXTRA_STORY_ID, storyId)
                putExtra(EXTRA_START_POSITION_MS, startPositionMs)
            }
            context.startActivity(intent)
        }
    }
}
