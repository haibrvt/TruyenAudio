package com.personal.truyenaudio.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.personal.truyenaudio.databinding.ActivityVideoPlayerBinding
import com.personal.truyenaudio.network.YouTubeAudioRepository
import kotlinx.coroutines.launch

class VideoPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVideoPlayerBinding
    private val youTubeRepo = YouTubeAudioRepository()
    private var exoPlayer: ExoPlayer? = null

    private var episodeUrls: ArrayList<String> = arrayListOf()
    private var episodeTitles: ArrayList<String> = arrayListOf()
    private var currentIndex: Int = 0
    private val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f)
    private var speedIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityVideoPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        episodeUrls = intent.getStringArrayListExtra(EXTRA_URLS) ?: arrayListOf()
        episodeTitles = intent.getStringArrayListExtra(EXTRA_TITLES) ?: arrayListOf()
        currentIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, (episodeUrls.size - 1).coerceAtLeast(0))

        binding.btnVideoBack.setOnClickListener { finish() }
        binding.btnVideoSpeed.setOnClickListener { cycleSpeed() }
        binding.btnVideoNext.setOnClickListener {
            if (currentIndex + 1 < episodeUrls.size) {
                playEpisode(currentIndex + 1)
            }
        }

        if (episodeUrls.isEmpty()) {
            Toast.makeText(this, "Không có video để phát", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        playEpisode(currentIndex)
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % speeds.size
        val spd = speeds[speedIndex]
        binding.btnVideoSpeed.text = "${spd}x"
        exoPlayer?.setPlaybackSpeed(spd)
    }

    private fun playEpisode(index: Int) {
        currentIndex = index.coerceIn(0, episodeUrls.lastIndex)
        val rawUrl = episodeUrls[currentIndex]
        val title = episodeTitles.getOrNull(currentIndex).orEmpty().ifBlank { "Video ${currentIndex + 1}" }
        binding.tvVideoTitle.text = title
        binding.btnVideoNext.visibility = if (currentIndex + 1 < episodeUrls.size) View.VISIBLE else View.GONE

        if (YouTubeAudioRepository.isTikTokUrl(rawUrl)) {
            playTikTok(rawUrl)
        } else {
            playYouTubeDirect(rawUrl)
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

        lifecycleScope.launch {
            val resolved = runCatching { youTubeRepo.resolveTikTokUrl(rawUrl) }.getOrDefault(rawUrl)
            val videoId = YouTubeAudioRepository.extractTikTokVideoId(resolved)
            val targetUrl = if (!videoId.isNullOrBlank()) {
                "https://www.tiktok.com/player/v1/$videoId?autoplay=1&music_info=1&description=1"
            } else {
                resolved
            }
            web.loadUrl(targetUrl)
        }
    }

    @OptIn(UnstableApi::class)
    private fun playYouTubeDirect(rawUrl: String) {
        binding.tiktokWebView.visibility = View.GONE
        binding.tiktokWebView.loadUrl("about:blank")
        binding.videoPlayerView.visibility = View.VISIBLE
        binding.btnVideoSpeed.visibility = View.VISIBLE
        binding.videoLoading.visibility = View.VISIBLE

        if (exoPlayer == null) {
            exoPlayer = ExoPlayer.Builder(this).build().also { player ->
                binding.videoPlayerView.player = player
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED && currentIndex + 1 < episodeUrls.size) {
                            playEpisode(currentIndex + 1)
                        }
                    }
                })
            }
        }

        lifecycleScope.launch {
            try {
                val resolved = youTubeRepo.resolveDirectVideoStream(rawUrl)
                val player = exoPlayer ?: return@launch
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
                player.setPlaybackSpeed(speeds[speedIndex])
                player.prepare()
                player.play()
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

    override fun onPause() {
        super.onPause()
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        exoPlayer?.release()
        exoPlayer = null
        binding.tiktokWebView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URLS = "extra_urls"
        private const val EXTRA_TITLES = "extra_titles"
        private const val EXTRA_INDEX = "extra_index"

        fun launch(
            context: Context,
            urls: List<String>,
            titles: List<String>,
            startIndex: Int = 0
        ) {
            val intent = Intent(context, VideoPlayerActivity::class.java).apply {
                putStringArrayListExtra(EXTRA_URLS, ArrayList(urls))
                putStringArrayListExtra(EXTRA_TITLES, ArrayList(titles))
                putExtra(EXTRA_INDEX, startIndex)
            }
            context.startActivity(intent)
        }
    }
}
