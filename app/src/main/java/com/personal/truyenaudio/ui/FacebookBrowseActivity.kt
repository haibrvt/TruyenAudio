package com.personal.truyenaudio.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.databinding.ActivityFacebookBrowseBinding
import com.personal.truyenaudio.network.FacebookVideoRepository
import kotlinx.coroutines.launch
import org.json.JSONTokener
import java.net.URLDecoder
import java.net.URLEncoder

class FacebookBrowseActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFacebookBrowseBinding
    private lateinit var prefs: AppPrefs
    private val facebookRepo = FacebookVideoRepository()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFacebookBrowseBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        setupWebView()
        setupControls()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.fbBrowseWebView.canGoBack()) {
                    binding.fbBrowseWebView.goBack()
                } else {
                    finish()
                }
            }
        })

        val initialUrl = intent.getStringExtra(EXTRA_INITIAL_URL)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_WATCH_URL
        binding.fbBrowseWebView.loadUrl(initialUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val web = binding.fbBrowseWebView
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        web.settings.userAgentString = FacebookVideoRepository.MOBILE_UA

        web.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) {
                    binding.tvFbTitle.text = title
                }
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                return handleUrlLoading(view, url)
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return handleUrlLoading(view, url.orEmpty())
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                binding.fbProgress.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.fbProgress.visibility = View.GONE
                val title = view?.title?.takeIf { it.isNotBlank() }
                if (title != null) {
                    binding.tvFbTitle.text = title
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                val title = view?.title?.takeIf { it.isNotBlank() }
                if (title != null) {
                    binding.tvFbTitle.text = title
                }
            }
        }
    }

    private fun handleUrlLoading(view: WebView?, url: String): Boolean {
        if (url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        if (url.startsWith("intent://", ignoreCase = true)) {
            val fallbackMatch = FALLBACK_URL_REGEX.find(url)?.groupValues?.getOrNull(1)
            val decoded = fallbackMatch?.let {
                runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull()
            }
            if (!decoded.isNullOrBlank() &&
                decoded.startsWith("http", ignoreCase = true) &&
                FacebookVideoRepository.isFacebookUrl(decoded)
            ) {
                view?.loadUrl(decoded)
            }
            return true
        }
        // Block fb://, market://, and other external schemes to stay inside the app.
        return true
    }

    private fun setupControls() {
        binding.btnFbBack.setOnClickListener {
            if (binding.fbBrowseWebView.canGoBack()) {
                binding.fbBrowseWebView.goBack()
            } else {
                finish()
            }
        }
        binding.btnFbClose.setOnClickListener { finish() }
        binding.btnFbWatch.setOnClickListener {
            binding.fbBrowseWebView.loadUrl(DEFAULT_WATCH_URL)
        }
        binding.btnFbReels.setOnClickListener {
            binding.fbBrowseWebView.loadUrl(DEFAULT_REELS_URL)
        }
        binding.btnFbSearch.setOnClickListener { showSearchDialog() }
        binding.btnFbPasteLink.setOnClickListener { showPasteLinkDialog() }
        binding.btnFbWatchSave.setOnClickListener { captureCurrentVideoAndLaunch() }
    }

    private fun showSearchDialog() {
        val input = EditText(this).apply {
            setText("phim ngắn thuyết minh")
            setSelection(text.length)
            hint = "Từ khóa tìm video Facebook..."
        }
        val wrap = FrameLayout(this).apply {
            setPadding(48, 20, 48, 8)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Tìm phim trên Facebook")
            .setView(wrap)
            .setPositiveButton("Tìm") { _, _ ->
                val q = input.text?.toString()?.trim().orEmpty()
                if (q.isNotBlank()) {
                    val encoded = URLEncoder.encode(q, "UTF-8")
                    binding.fbBrowseWebView.loadUrl("https://m.facebook.com/watch/search/?q=$encoded")
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showPasteLinkDialog() {
        val input = EditText(this).apply {
            hint = "Dán link Facebook (Watch / Reels / fb.watch)..."
        }
        val wrap = FrameLayout(this).apply {
            setPadding(48, 20, 48, 8)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Dán link video Facebook")
            .setView(wrap)
            .setPositiveButton("Xem & Lưu") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                val url = FacebookVideoRepository.extractFirstUrl(raw) ?: raw
                if (FacebookVideoRepository.isFacebookUrl(url)) {
                    openAndSaveFacebookVideo(url, null)
                } else {
                    Toast.makeText(this, "Vui lòng dán link Facebook hợp lệ", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun captureCurrentVideoAndLaunch() {
        val currentUrl = binding.fbBrowseWebView.url.orEmpty()
        if (FacebookVideoRepository.isFacebookVideoUrl(currentUrl)) {
            openAndSaveFacebookVideo(currentUrl, binding.fbBrowseWebView.title)
            return
        }

        val js = """
            (function() {
                var pat = /\/(reel|reels|videos)\/|\/watch\/?\?v=\d+|video\.php/i;
                if (pat.test(window.location.href)) return window.location.href;
                var vh = window.innerHeight || document.documentElement.clientHeight || 800;
                var centerY = vh / 2;
                var bestHref = "";
                var bestDist = 1e9;
                var links = document.querySelectorAll('a[href]');
                for (var i = 0; i < links.length; i++) {
                    var href = links[i].href || '';
                    if (!pat.test(href)) continue;
                    var rect = links[i].getBoundingClientRect();
                    if (rect.width <= 0 || rect.height <= 0) continue;
                    if (rect.bottom < 0 || rect.top > vh) continue;
                    var mid = (rect.top + rect.bottom) / 2;
                    var dist = Math.abs(mid - centerY);
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestHref = href;
                    }
                }
                return bestHref;
            })();
        """.trimIndent()

        binding.fbBrowseWebView.evaluateJavascript(js) { rawResult ->
            val foundUrl = runCatching {
                JSONTokener(rawResult ?: "").nextValue()?.toString()
            }.getOrNull()?.trim().orEmpty()
            if (foundUrl.startsWith("http", ignoreCase = true) &&
                FacebookVideoRepository.isFacebookVideoUrl(foundUrl)
            ) {
                openAndSaveFacebookVideo(foundUrl, binding.fbBrowseWebView.title)
            } else {
                Toast.makeText(
                    this,
                    "Hãy mở một video hoặc Reel Facebook trước, hoặc bấm Dán link",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openAndSaveFacebookVideo(rawUrl: String, fallbackTitle: String?) {
        binding.fbProgress.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val info = facebookRepo.resolveVideoInfo(rawUrl)
                val resolvedTitle = when {
                    info.title.isNotBlank() &&
                        !info.title.equals("Video Facebook", ignoreCase = true) -> info.title
                    !fallbackTitle.isNullOrBlank() &&
                        !fallbackTitle.equals("Facebook", ignoreCase = true) -> fallbackTitle.trim().take(120)
                    else -> info.title.ifBlank { "Video Facebook" }
                }
                val storyId = "video_fb_${info.videoId ?: info.canonicalUrl.hashCode()}"
                val savedProgress = prefs.getProgress(storyId)
                val rawPosMs = savedProgress?.positionMs ?: 0L
                val savedDurMs = savedProgress?.durationMs ?: 0L
                val startPosMs = if (savedDurMs > 0L && rawPosMs >= savedDurMs - 5_000L) {
                    0L
                } else {
                    rawPosMs.coerceAtLeast(0L)
                }

                prefs.saveProgress(storyId, info.canonicalUrl, resolvedTitle, startPosMs, savedDurMs, sync = true)
                prefs.addOrUpdateListeningStory(
                    id = storyId,
                    url = info.canonicalUrl,
                    title = resolvedTitle,
                    coverUrl = info.coverUrl,
                    sourceLabel = "Facebook",
                    chapterCountText = "Xem trực tiếp",
                    isVideo = true
                )

                VideoPlayerActivity.launch(
                    context = this@FacebookBrowseActivity,
                    urls = listOf(info.canonicalUrl),
                    titles = listOf(resolvedTitle),
                    startIndex = 0,
                    storyId = storyId,
                    startPositionMs = startPosMs
                )
            } finally {
                binding.fbProgress.visibility = View.GONE
            }
        }
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        binding.fbBrowseWebView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_INITIAL_URL = "extra_initial_url"
        private const val DEFAULT_WATCH_URL = "https://m.facebook.com/watch/"
        private const val DEFAULT_REELS_URL = "https://m.facebook.com/reel/"
        private val FALLBACK_URL_REGEX = Regex("S\\.browser_fallback_url=([^;]+)")

        fun launch(context: Context, initialUrl: String = DEFAULT_WATCH_URL) {
            val intent = Intent(context, FacebookBrowseActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_URL, initialUrl)
            }
            context.startActivity(intent)
        }
    }
}
