package com.personal.truyenaudio.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.personal.truyenaudio.R
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.databinding.ActivityVideoPlayerBinding
import com.personal.truyenaudio.network.YouTubeAudioRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.hypot

class VideoPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVideoPlayerBinding
    private lateinit var prefs: AppPrefs
    private val youTubeRepo = YouTubeAudioRepository()
    private var exoPlayer: ExoPlayer? = null

    private var episodeUrls: ArrayList<String> = arrayListOf()
    private var episodeTitles: ArrayList<String> = arrayListOf()
    private var currentIndex: Int = 0
    private var storyId: String = ""
    private var pendingSeekPosMs: Long = 0L
    private var streamPreparedForCurrentEpisode: Boolean = false
    private var resolveJob: Job? = null
    private val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f)
    private var speedIndex = 0

    private var isLandscapeVideo: Boolean = false
    private var isLandscapeFullscreen: Boolean = false
    private var isZoomedFill: Boolean = false
    private var lastControllerVisibility: Int = View.VISIBLE
    private var baseTopBarPadH: Int = 0
    private var baseTopBarPadV: Int = 0
    private var waitingToUnlockPortraitAfterManualExit: Boolean = false
    private var orientationListener: OrientationEventListener? = null

    private var isHoldSpeedActive: Boolean = false
    private var savedSpeedBeforeHold: Float = 1.0f
    private var holdTouchDownX: Float = 0f
    private var holdTouchDownY: Float = 0f
    private var holdTouchCancelled: Boolean = false
    private var suppressNextClickUp: Boolean = false
    private var touchSlopPx: Float = 0f
    private val holdSpeedRunnable = Runnable { startHoldSpeedBoost() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        binding = ActivityVideoPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        baseTopBarPadH = binding.videoTopBar.paddingLeft
        baseTopBarPadV = binding.videoTopBar.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(binding.videoTopBar) { view, insets ->
            if (isLandscapeFullscreen) {
                val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                view.setPadding(
                    baseTopBarPadH + cutout.left,
                    baseTopBarPadV + cutout.top,
                    baseTopBarPadH + cutout.right,
                    baseTopBarPadV
                )
            } else {
                view.setPadding(baseTopBarPadH, baseTopBarPadV, baseTopBarPadH, baseTopBarPadV)
            }
            insets
        }

        binding.videoPlayerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                lastControllerVisibility = visibility
                syncTopBarVisibility()
            }
        )
        touchSlopPx = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        setupHoldSpeedGesture()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isLandscapeFullscreen) {
                    exitLandscapeFullscreen(lockPortrait = false, manualExit = true)
                } else {
                    finish()
                }
            }
        })

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation != ORIENTATION_UNKNOWN && (orientation <= 30 || orientation >= 330)) {
                    if (waitingToUnlockPortraitAfterManualExit && isLandscapeVideo && !isLandscapeFullscreen) {
                        waitingToUnlockPortraitAfterManualExit = false
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER
                        disable()
                    }
                }
            }
        }

        prefs = AppPrefs(this)
        episodeUrls = intent.getStringArrayListExtra(EXTRA_URLS) ?: arrayListOf()
        episodeTitles = intent.getStringArrayListExtra(EXTRA_TITLES) ?: arrayListOf()
        currentIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, (episodeUrls.size - 1).coerceAtLeast(0))
        storyId = intent.getStringExtra(EXTRA_STORY_ID).orEmpty()
        pendingSeekPosMs = intent.getLongExtra(EXTRA_START_POSITION_MS, 0L).coerceAtLeast(0L)

        binding.btnVideoBack.setOnClickListener { finish() }
        binding.btnVideoSpeed.setOnClickListener { cycleSpeed() }
        binding.btnVideoResizeMode.setOnClickListener { toggleResizeMode() }
        binding.btnVideoFullscreen.setOnClickListener { toggleLandscapeFullscreen() }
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
        stopHoldSpeedBoost(restoreSpeed = false)
        speedIndex = (speedIndex + 1) % speeds.size
        val spd = speeds[speedIndex]
        binding.btnVideoSpeed.text = "${spd}x"
        exoPlayer?.setPlaybackSpeed(spd)
    }

    private fun playEpisode(index: Int, isInitial: Boolean = false) {
        resolveJob?.cancel()
        stopHoldSpeedBoost(restoreSpeed = true)
        waitingToUnlockPortraitAfterManualExit = false
        orientationListener?.disable()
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

        if (YouTubeAudioRepository.isTikTokUrl(rawUrl)) {
            playTikTok(rawUrl)
        } else {
            playYouTubeDirect(rawUrl)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun playTikTok(rawUrl: String) {
        stopHoldSpeedBoost(restoreSpeed = true)
        exoPlayer?.stop()
        isLandscapeVideo = false
        binding.videoPlayerView.setFullscreenButtonClickListener(null)
        exitLandscapeFullscreen(lockPortrait = true, manualExit = false)
        binding.videoPlayerView.visibility = View.GONE
        binding.btnVideoSpeed.visibility = View.GONE
        binding.tiktokWebView.visibility = View.VISIBLE
        binding.videoLoading.visibility = View.VISIBLE
        syncTopBarVisibility()

        val web = binding.tiktokWebView
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                binding.videoLoading.visibility = View.GONE
                syncTopBarVisibility()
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
    private fun playYouTubeDirect(rawUrl: String) {
        binding.tiktokWebView.visibility = View.GONE
        binding.tiktokWebView.loadUrl("about:blank")
        binding.videoPlayerView.visibility = View.VISIBLE
        binding.btnVideoSpeed.visibility = View.VISIBLE
        binding.videoLoading.visibility = View.VISIBLE
        syncTopBarVisibility()

        if (exoPlayer == null) {
            exoPlayer = ExoPlayer.Builder(this).build().also { player ->
                binding.videoPlayerView.player = player
                player.addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width <= 0 || videoSize.height <= 0) return
                        handleVideoSizeDetected(isVideoSizeLandscape(videoSize))
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (!isPlaying) {
                            saveVideoProgress(sync = false)
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) {
                            stopHoldSpeedBoost(restoreSpeed = true)
                            if (currentIndex + 1 < episodeUrls.size) {
                                playEpisode(currentIndex + 1, isInitial = false)
                            } else {
                                saveVideoProgress(sync = true)
                            }
                        }
                    }
                })
            }
        }

        resolveJob = lifecycleScope.launch {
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
                binding.videoPlayerView.showController()
                binding.videoTopBar.visibility = View.VISIBLE
            } finally {
                binding.videoLoading.visibility = View.GONE
                syncTopBarVisibility()
            }
        }
    }

    private fun isVideoSizeLandscape(videoSize: VideoSize): Boolean {
        val rotated = videoSize.unappliedRotationDegrees == 90 || videoSize.unappliedRotationDegrees == 270
        val displayWidth = if (rotated) videoSize.height.toFloat() else videoSize.width * videoSize.pixelWidthHeightRatio
        val displayHeight = if (rotated) videoSize.width * videoSize.pixelWidthHeightRatio else videoSize.height.toFloat()
        return displayWidth > displayHeight * 1.05f
    }

    private fun handleVideoSizeDetected(landscape: Boolean) {
        isLandscapeVideo = landscape
        if (landscape) {
            binding.videoPlayerView.setFullscreenButtonClickListener {
                toggleLandscapeFullscreen()
            }
            val inLandscapeNow = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            if (inLandscapeNow || isLandscapeFullscreen) {
                enterLandscapeFullscreen(forceOrientation = false)
            } else {
                if (!waitingToUnlockPortraitAfterManualExit) {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER
                }
                updateFullscreenUi()
                syncTopBarVisibility()
            }
        } else {
            binding.videoPlayerView.setFullscreenButtonClickListener(null)
            exitLandscapeFullscreen(lockPortrait = true, manualExit = false)
        }
    }

    private fun toggleLandscapeFullscreen() {
        if (!isLandscapeVideo) return
        if (isLandscapeFullscreen) {
            exitLandscapeFullscreen(lockPortrait = false, manualExit = true)
        } else {
            enterLandscapeFullscreen(forceOrientation = true)
        }
    }

    private fun enterLandscapeFullscreen(forceOrientation: Boolean) {
        waitingToUnlockPortraitAfterManualExit = false
        orientationListener?.disable()
        isLandscapeFullscreen = true
        if (forceOrientation) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        applySystemBars(fullscreen = true)
        updateFullscreenUi()
        syncTopBarVisibility()
    }

    private fun exitLandscapeFullscreen(lockPortrait: Boolean, manualExit: Boolean) {
        isLandscapeFullscreen = false
        resetResizeModeToFit()
        if (lockPortrait) {
            waitingToUnlockPortraitAfterManualExit = false
            orientationListener?.disable()
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else if (manualExit) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            if (isLandscapeVideo && orientationListener?.canDetectOrientation() == true) {
                waitingToUnlockPortraitAfterManualExit = true
                orientationListener?.enable()
            } else {
                waitingToUnlockPortraitAfterManualExit = false
                orientationListener?.disable()
            }
        }
        applySystemBars(fullscreen = false)
        updateFullscreenUi()
        syncTopBarVisibility()
    }

    @OptIn(UnstableApi::class)
    private fun toggleResizeMode() {
        isZoomedFill = !isZoomedFill
        binding.videoPlayerView.resizeMode = if (isZoomedFill) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        binding.btnVideoResizeMode.text = if (isZoomedFill) "Vừa màn" else "Phóng đầy"
    }

    @OptIn(UnstableApi::class)
    private fun resetResizeModeToFit() {
        isZoomedFill = false
        binding.videoPlayerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        binding.btnVideoResizeMode.text = "Phóng đầy"
    }

    private fun updateFullscreenUi() {
        binding.btnVideoFullscreen.visibility = if (isLandscapeVideo) View.VISIBLE else View.GONE
        binding.btnVideoResizeMode.visibility = if (isLandscapeVideo && isLandscapeFullscreen) View.VISIBLE else View.GONE
        binding.btnVideoResizeMode.text = if (isZoomedFill) "Vừa màn" else "Phóng đầy"

        val iconRes = if (isLandscapeFullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen
        val desc = if (isLandscapeFullscreen) "Thoát toàn màn hình" else "Xem ngang toàn màn hình"
        binding.btnVideoFullscreen.setImageResource(iconRes)
        binding.btnVideoFullscreen.contentDescription = desc

        binding.videoPlayerView.findViewById<ImageView>(androidx.media3.ui.R.id.exo_fullscreen)?.apply {
            setImageResource(iconRes)
            contentDescription = desc
        }
        binding.videoPlayerView.findViewById<ImageView>(androidx.media3.ui.R.id.exo_minimal_fullscreen)?.apply {
            setImageResource(iconRes)
            contentDescription = desc
        }
    }

    private fun syncTopBarVisibility() {
        val showTopBar = binding.tiktokWebView.visibility == View.VISIBLE ||
            binding.videoLoading.visibility == View.VISIBLE ||
            !isLandscapeFullscreen ||
            lastControllerVisibility == View.VISIBLE
        binding.videoTopBar.visibility = if (showTopBar) View.VISIBLE else View.GONE
    }

    private fun applySystemBars(fullscreen: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !fullscreen)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = if (fullscreen) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            window.attributes = lp
        }
        val controller = WindowInsetsControllerCompat(window, binding.root)
        if (fullscreen) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(binding.videoTopBar)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupHoldSpeedGesture() {
        binding.videoPlayerView.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.removeCallbacks(holdSpeedRunnable)
                    holdTouchDownX = event.x
                    holdTouchDownY = event.y
                    holdTouchCancelled = false
                    suppressNextClickUp = false
                    view.postDelayed(holdSpeedRunnable, HOLD_SPEED_DELAY_MS)
                    false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!isHoldSpeedActive && !holdTouchCancelled) {
                        if (hypot(event.x - holdTouchDownX, event.y - holdTouchDownY) > touchSlopPx) {
                            view.removeCallbacks(holdSpeedRunnable)
                            holdTouchCancelled = true
                        }
                    }
                    isHoldSpeedActive
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (!isHoldSpeedActive) {
                        view.removeCallbacks(holdSpeedRunnable)
                        holdTouchCancelled = true
                    }
                    isHoldSpeedActive
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(holdSpeedRunnable)
                    val shouldConsume = isHoldSpeedActive || suppressNextClickUp
                    suppressNextClickUp = false
                    if (isHoldSpeedActive) {
                        stopHoldSpeedBoost(restoreSpeed = true)
                    }
                    if (shouldConsume) {
                        view.isPressed = false
                        true
                    } else {
                        false
                    }
                }

                else -> false
            }
        }
    }

    private fun startHoldSpeedBoost() {
        if (holdTouchCancelled || isHoldSpeedActive) return
        val player = exoPlayer ?: return
        if (!streamPreparedForCurrentEpisode ||
            !player.playWhenReady ||
            player.playbackState == Player.STATE_ENDED ||
            binding.videoPlayerView.visibility != View.VISIBLE
        ) {
            return
        }
        savedSpeedBeforeHold = player.playbackParameters.speed.takeIf { it > 0f } ?: speeds[speedIndex]
        val boostedSpeed = (savedSpeedBeforeHold * 2.0f).coerceIn(0.25f, 4.0f)
        isHoldSpeedActive = true
        suppressNextClickUp = true
        player.setPlaybackSpeed(boostedSpeed)
        binding.tvHoldSpeedBadge.text = "» ${formatSpeedLabel(boostedSpeed)}"
        binding.tvHoldSpeedBadge.visibility = View.VISIBLE
        binding.videoPlayerView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        binding.videoPlayerView.hideController()
        binding.videoPlayerView.isPressed = false
        binding.videoPlayerView.cancelLongPress()
    }

    private fun stopHoldSpeedBoost(restoreSpeed: Boolean = true) {
        binding.videoPlayerView.removeCallbacks(holdSpeedRunnable)
        if (!isHoldSpeedActive) {
            binding.tvHoldSpeedBadge.visibility = View.GONE
            return
        }
        isHoldSpeedActive = false
        binding.tvHoldSpeedBadge.visibility = View.GONE
        if (restoreSpeed) {
            exoPlayer?.setPlaybackSpeed(savedSpeedBeforeHold)
        }
    }

    private fun formatSpeedLabel(speed: Float): String {
        val clean = String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
        return "${clean}x"
    }

    private fun saveVideoProgress(sync: Boolean = false, forceZero: Boolean = false) {
        if (storyId.isBlank()) return
        val url = episodeUrls.getOrNull(currentIndex) ?: return
        val title = episodeTitles.getOrNull(currentIndex).orEmpty().ifBlank { "Video ${currentIndex + 1}" }
        val isTikTok = YouTubeAudioRepository.isTikTokUrl(url)
        val player = exoPlayer
        val posMs = when {
            forceZero || isTikTok -> 0L
            streamPreparedForCurrentEpisode && player != null -> player.currentPosition.coerceAtLeast(0L)
            else -> pendingSeekPosMs.coerceAtLeast(0L)
        }
        val durMs = if (!isTikTok && streamPreparedForCurrentEpisode && player != null && player.duration > 0L) {
            player.duration
        } else {
            0L
        }
        prefs.saveProgress(storyId, url, title, posMs, durMs, sync = sync)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE && isLandscapeVideo) {
            enterLandscapeFullscreen(forceOrientation = false)
        } else if (newConfig.orientation == Configuration.ORIENTATION_PORTRAIT && isLandscapeFullscreen) {
            exitLandscapeFullscreen(lockPortrait = false, manualExit = false)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isLandscapeFullscreen) {
            applySystemBars(fullscreen = true)
        }
    }

    override fun onResume() {
        super.onResume()
        if (isLandscapeFullscreen) {
            applySystemBars(fullscreen = true)
        }
        if (waitingToUnlockPortraitAfterManualExit &&
            isLandscapeVideo &&
            !isLandscapeFullscreen &&
            orientationListener?.canDetectOrientation() == true
        ) {
            orientationListener?.enable()
        }
    }

    override fun onPause() {
        super.onPause()
        stopHoldSpeedBoost(restoreSpeed = true)
        orientationListener?.disable()
        saveVideoProgress(sync = true)
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        stopHoldSpeedBoost(restoreSpeed = false)
        orientationListener?.disable()
        saveVideoProgress(sync = true)
        resolveJob?.cancel()
        exoPlayer?.release()
        exoPlayer = null
        binding.tiktokWebView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val HOLD_SPEED_DELAY_MS = 350L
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
