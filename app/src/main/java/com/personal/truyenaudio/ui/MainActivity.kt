package com.personal.truyenaudio.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.personal.truyenaudio.BuildConfig
import com.personal.truyenaudio.R
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.data.CachedStoryMeta
import com.personal.truyenaudio.databinding.ActivityMainBinding
import com.personal.truyenaudio.databinding.DialogFullPlayerBinding
import com.personal.truyenaudio.download.AudioFileDownloader
import com.personal.truyenaudio.download.DownloadableChapter
import com.personal.truyenaudio.network.AppUpdater
import com.personal.truyenaudio.network.AudioStoryStoreRepository
import com.personal.truyenaudio.network.CatalogPage
import com.personal.truyenaudio.network.CatalogRepository
import com.personal.truyenaudio.network.CatalogStory
import com.personal.truyenaudio.network.DeviceTelemetryManager
import com.personal.truyenaudio.network.EchopRepository
import com.personal.truyenaudio.network.FacebookVideoRepository
import com.personal.truyenaudio.network.GenreOption
import com.personal.truyenaudio.network.RemoteStoryDetail
import com.personal.truyenaudio.network.TruyenAudioOrgRepository
import com.personal.truyenaudio.network.TruyenAudioSbsRepository
import com.personal.truyenaudio.network.UpdateInfo
import com.personal.truyenaudio.network.YouTubeAudioRepository
import com.personal.truyenaudio.offline.AudioChapter
import com.personal.truyenaudio.offline.AudioStory
import com.personal.truyenaudio.offline.EchopCacheManager
import com.personal.truyenaudio.offline.OfflineLibraryManager
import com.personal.truyenaudio.service.OfflinePlaybackService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private enum class CatalogSource {
        TRUYEN_REVIEW_HAY,
        ECHOP,
        TRUYEN_AUDIO_ORG,
        TRUYEN_AUDIO_SBS,
        AUDIO_STORY,
        YOUTUBE,
        SHORT_DRAMA
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var libraryManager: OfflineLibraryManager
    private lateinit var echopCacheManager: EchopCacheManager
    private lateinit var catalogRepo: CatalogRepository
    private lateinit var echopRepo: EchopRepository
    private lateinit var truyenAudioOrgRepo: TruyenAudioOrgRepository
    private lateinit var truyenAudioSbsRepo: TruyenAudioSbsRepository
    private lateinit var audioStoryStoreRepo: AudioStoryStoreRepository
    private lateinit var youTubeRepo: YouTubeAudioRepository
    private lateinit var facebookRepo: FacebookVideoRepository
    private lateinit var appUpdater: AppUpdater
    private lateinit var deviceTelemetry: DeviceTelemetryManager
    private lateinit var downloader: AudioFileDownloader
    private var activeSource = CatalogSource.TRUYEN_REVIEW_HAY
    private var lastFreeSource = CatalogSource.ECHOP
    private var suppressStatusChipReload = false
    private var suppressFreeSourceChipReload = false
    private var activePlayingCatalogStory: CatalogStory? = null
    private var activeFreeDetail: RemoteStoryDetail? = null
    private var prefetchJob: Job? = null
    private var lastPromptedFinishedStoryId: String? = null

    private lateinit var catalogAdapter: CatalogStoryAdapter
    private lateinit var remoteChapterAdapter: RemoteChapterAdapter
    private lateinit var storyAdapter: StoryAdapter
    private lateinit var chapterAdapter: ChapterAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var fullPlayerDialog: BottomSheetDialog? = null
    private var fullPlayerBinding: DialogFullPlayerBinding? = null
    private var isSeeking = false

    private var catalogLoadJob: Job? = null
    private var detailLoadJob: Job? = null
    private var batchDownloadJob: Job? = null

    private var currentSearchQuery = ""
    private var currentGenreSlug = ""
    private var currentGenreLabel = "Tất cả"
    private var currentStatus = ""
    private var currentSort = "newest"
    private var currentPage = 1
    private var hasNextPage = false
    private var catalogLoadedOnce = false
    private var catalogInError = false
    private var availableGenres: List<GenreOption> = emptyList()
    private var downloadedCountsByKey: Map<String, Int> = emptyMap()
    private var currentMarkedFilter = ""
    private var lastRemoteCatalogStories: List<CatalogStory> = emptyList()

    private var currentCatalogStory: CatalogStory? = null
    private var currentRemoteDetail: RemoteStoryDetail? = null
    private var currentDetailIsShortDrama = false

    private var offlineStories: List<AudioStory> = emptyList()
    private var selectedOfflineStory: AudioStory? = null
    private var activePlayingStory: AudioStory? = null

    private var sleepTimerEndMs = 0L
    private var sleepAfterCurrentChapter = false

    private val sortOptions = listOf(
        "newest" to "Mới cập nhật",
        "listens" to "Nhiều lượt nghe",
        "views" to "Tương tác cao",
        "chapters" to "Nhiều chương nhất",
        "title_az" to "Tên A-Z"
    )

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* No-op */ }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            prefs.addExtraFolderUri(uri.toString())
            refreshSettingsFolders()
            loadOfflineLibrary()
            Toast.makeText(this, "Đã thêm thư mục vào thư viện Offline", Toast.LENGTH_SHORT).show()
        }
    }

    private val playerTickRunnable = object : Runnable {
        private var tickCount = 0

        override fun run() {
            updatePlaybackUi()
            tickCount++
            if (tickCount % 5 == 0) {
                saveCurrentPlaybackProgress()
            }
            updateSleepTimerTick()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        libraryManager = OfflineLibraryManager(this)
        echopCacheManager = EchopCacheManager(this)
        catalogRepo = CatalogRepository(this, prefs)
        echopRepo = EchopRepository()
        truyenAudioOrgRepo = TruyenAudioOrgRepository()
        truyenAudioSbsRepo = TruyenAudioSbsRepository()
        audioStoryStoreRepo = AudioStoryStoreRepository()
        youTubeRepo = YouTubeAudioRepository()
        facebookRepo = FacebookVideoRepository()
        appUpdater = AppUpdater(this)
        deviceTelemetry = DeviceTelemetryManager(applicationContext)
        downloader = AudioFileDownloader(
            this,
            libraryManager,
            catalogRepo,
            echopCacheManager,
            youTubeRepo
        )

        requestNotificationPermissionIfNeeded()
        registerNetworkWatchdog()
        setupBottomNav()
        setupCatalogUi()
        setupOfflineUi()
        setupSettingsUi()
        setupMiniPlayer()
        setupBackNavigation()
        connectMediaController()
        loadOfflineLibrary()
        startInitialCatalogAndAuth()
        DeviceTelemetryManager.scheduleDailyHeartbeat(this)
        refreshDeviceStats(sendHeartbeat = true)
        checkAppUpdate(silent = true)
        mainHandler.post(playerTickRunnable)
        handleIncomingShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        loadOfflineLibrary()
        if (binding.storyDetailView.visibility == View.VISIBLE && currentDetailIsShortDrama) {
            refreshRemoteDetailDownloadedState()
        }
        storyAdapter.notifyDataSetChanged()
        selectedOfflineStory?.let { story ->
            val progress = prefs.getProgress(story.id)
            binding.btnResumeStory.text = if (progress != null) "Nghe tiếp" else "Phát từ đầu"
            chapterAdapter.setPlayingChapterId(mediaController?.currentMediaItem?.mediaId)
        }
        updatePlaybackUi()
    }

    override fun onPause() {
        super.onPause()
        saveCurrentPlaybackProgress(sync = true)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        saveCurrentPlaybackProgress(sync = true)
        unregisterNetworkWatchdog()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun registerNetworkWatchdog() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    updateAuthStatusUi()
                    lifecycleScope.launch {
                        catalogRepo.ensureLoggedIn(false)
                        updateAuthStatusUi()
                        if (!catalogLoadedOnce || catalogInError) {
                            loadCatalogPage(currentPage)
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                mainHandler.post { updateAuthStatusUi() }
            }
        }
        networkCallback = callback
        runCatching { cm.registerDefaultNetworkCallback(callback) }
    }

    private fun unregisterNetworkWatchdog() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        networkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun isYouTubeUrl(url: String): Boolean = YouTubeAudioRepository.isYouTubeUrl(url)

    private fun isTikTokUrl(url: String): Boolean = YouTubeAudioRepository.isTikTokUrl(url)

    private fun isFacebookUrl(url: String): Boolean = FacebookVideoRepository.isFacebookUrl(url)

    private fun isFreeSourceUrl(url: String): Boolean {
        return url.contains("echop.site", ignoreCase = true) ||
            url.contains("truyenaudio.org", ignoreCase = true) ||
            url.contains("truyenaudio.sbs", ignoreCase = true) ||
            url.contains("audiostory.store", ignoreCase = true) ||
            isYouTubeUrl(url) ||
            isTikTokUrl(url) ||
            isFacebookUrl(url)
    }

    private fun isFreeSourceActive(): Boolean = activeSource != CatalogSource.TRUYEN_REVIEW_HAY

    private fun sourceLabelFor(source: CatalogSource): String = when (source) {
        CatalogSource.TRUYEN_REVIEW_HAY -> "Kho truyện"
        CatalogSource.ECHOP -> "Ếch Ộp Audio"
        CatalogSource.TRUYEN_AUDIO_ORG -> "TruyenAudio.org"
        CatalogSource.TRUYEN_AUDIO_SBS -> "TruyenAudio.sbs"
        CatalogSource.AUDIO_STORY -> "AudioStory"
        CatalogSource.YOUTUBE -> "YouTube Audio"
        CatalogSource.SHORT_DRAMA -> "Phim ngắn"
    }

    private fun sourceLabelForUrl(url: String): String = when {
        url.contains("echop.site", ignoreCase = true) -> "Ếch Ộp"
        url.contains("truyenaudio.org", ignoreCase = true) -> "TruyenAudio.org"
        url.contains("truyenaudio.sbs", ignoreCase = true) -> "TruyenAudio.sbs"
        url.contains("audiostory.store", ignoreCase = true) -> "AudioStory"
        isTikTokUrl(url) -> "TikTok"
        isFacebookUrl(url) -> "Facebook"
        isYouTubeUrl(url) -> "YouTube"
        else -> "Nguồn Free"
    }

    private fun sourceDomainFor(source: CatalogSource): String = when (source) {
        CatalogSource.TRUYEN_REVIEW_HAY -> "truyenreviewhay.com"
        CatalogSource.ECHOP -> "echop.site"
        CatalogSource.TRUYEN_AUDIO_ORG -> "truyenaudio.org"
        CatalogSource.TRUYEN_AUDIO_SBS -> "truyenaudio.sbs"
        CatalogSource.AUDIO_STORY -> "audiostory.store"
        CatalogSource.YOUTUBE -> "youtube.com"
        CatalogSource.SHORT_DRAMA -> "Video trực tuyến"
    }

    private fun updateAuthStatusUi() {
        when {
            !isNetworkAvailable() -> {
                binding.tvCatalogAuthStatus.text = "Ngoại tuyến"
                binding.tvCatalogAuthStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.accent_amber)
                )
                binding.tvSessionStatus.text =
                    "Trạng thái: Không có mạng (vẫn nghe Offline bình thường)"
            }
            isFreeSourceActive() -> {
                binding.tvCatalogAuthStatus.text = sourceDomainFor(activeSource)
                binding.tvCatalogAuthStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.accent_emerald)
                )
                binding.tvSessionStatus.text = "Trạng thái: Đã kết nối & đăng nhập"
            }
            catalogRepo.isAuthenticatedSession -> {
                binding.tvCatalogAuthStatus.text = "Đã đăng nhập"
                binding.tvCatalogAuthStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.accent_emerald)
                )
                binding.tvSessionStatus.text = "Trạng thái: Đã kết nối & đăng nhập"
            }
            else -> {
                binding.tvCatalogAuthStatus.text = "Đang kết nối..."
                binding.tvCatalogAuthStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.text_secondary)
                )
                binding.tvSessionStatus.text = "Trạng thái: Đang kết nối máy chủ..."
            }
        }
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_online -> switchCatalogSource(CatalogSource.TRUYEN_REVIEW_HAY)
                R.id.nav_echop -> switchCatalogSource(lastFreeSource)
                R.id.nav_offline -> {
                    loadOfflineLibrary()
                    showTab(1)
                }
                R.id.nav_settings -> {
                    refreshSettingsSummary()
                    refreshDeviceStats(sendHeartbeat = false)
                    showTab(2)
                }
            }
            true
        }
        showTab(0)
    }

    private fun switchCatalogSource(target: CatalogSource) {
        val changed = activeSource != target
        activeSource = target
        val isFree = isFreeSourceActive()
        if (isFree) {
            lastFreeSource = target
            suppressFreeSourceChipReload = true
            val chipId = when (target) {
                CatalogSource.ECHOP -> R.id.chipSourceEchop
                CatalogSource.TRUYEN_AUDIO_ORG -> R.id.chipSourceTruyenAudioOrg
                CatalogSource.TRUYEN_AUDIO_SBS -> R.id.chipSourceTruyenAudioSbs
                CatalogSource.AUDIO_STORY -> R.id.chipSourceAudioStory
                CatalogSource.YOUTUBE -> R.id.chipSourceYouTube
                CatalogSource.SHORT_DRAMA -> R.id.chipSourceShortDrama
                else -> R.id.chipSourceEchop
            }
            binding.chipGroupFreeSource.check(chipId)
            suppressFreeSourceChipReload = false
        }

        val isShortDrama = target == CatalogSource.SHORT_DRAMA
        binding.freeSourceBar.visibility = if (isFree) View.VISIBLE else View.GONE
        binding.tvCatalogHeader.text = sourceLabelFor(target)
        binding.chipStatusFull.visibility = if (isFree) View.GONE else View.VISIBLE
        binding.chipStatusOngoing.visibility = if (isFree) View.GONE else View.VISIBLE
        binding.chipStatusDownloaded.visibility = if (isShortDrama) View.GONE else View.VISIBLE
        binding.chipBrowseFacebook.visibility = if (isShortDrama) View.VISIBLE else View.GONE
        binding.etSearch.hint = if (isShortDrama) {
            "Tìm phim ngắn hoặc dán link YT / TikTok / FB..."
        } else {
            "Tìm truyện trên tất cả nguồn..."
        }

        val showGenre = target == CatalogSource.TRUYEN_REVIEW_HAY ||
            target == CatalogSource.TRUYEN_AUDIO_ORG ||
            target == CatalogSource.TRUYEN_AUDIO_SBS ||
            target == CatalogSource.YOUTUBE ||
            target == CatalogSource.SHORT_DRAMA
        binding.chipGenre.visibility = if (showGenre) View.VISIBLE else View.GONE

        if (changed) {
            currentGenreSlug = ""
            currentGenreLabel = "Tất cả"
            binding.chipGenre.text = "Thể loại: Tất cả ▾"
            availableGenres = emptyList()
            if (currentSearchQuery.isNotBlank()) {
                currentSearchQuery = ""
                binding.etSearch.setText("")
            }
        }

        if ((isFree && (currentStatus == "completed" || currentStatus == "ongoing")) ||
            (isShortDrama && currentStatus == "downloaded")
        ) {
            currentStatus = ""
            suppressStatusChipReload = true
            binding.chipGroupStatus.check(R.id.chipStatusAll)
            suppressStatusChipReload = false
        }

        if (changed && binding.storyDetailView.visibility == View.VISIBLE) {
            closeRemoteStoryDetail()
        }

        updateAuthStatusUi()
        showTab(0)
        if (changed) {
            currentMarkedFilter = AppPrefs.MARK_NONE
            updateMarkedFilterChip()
            loadCatalogPage(1)
        }
    }

    private fun showTab(index: Int) {
        binding.catalogContainer.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.offlineContainer.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.settingsContainer.visibility = if (index == 2) View.VISIBLE else View.GONE
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (binding.bottomNav.selectedItemId) {
                    R.id.nav_online, R.id.nav_echop -> {
                        if (binding.storyDetailView.visibility == View.VISIBLE) {
                            closeRemoteStoryDetail()
                        } else {
                            moveTaskToBack(true)
                        }
                    }
                    R.id.nav_offline -> {
                        if (selectedOfflineStory != null) {
                            closeOfflineStoryDetail()
                        } else {
                            binding.bottomNav.selectedItemId = R.id.nav_online
                        }
                    }
                    else -> binding.bottomNav.selectedItemId = R.id.nav_online
                }
            }
        })
    }

    private fun setupCatalogUi() {
        catalogAdapter = CatalogStoryAdapter(
            downloadedCountProvider = { story -> getDownloadedChapterCount(story) },
            markProvider = { story -> prefs.getStoryMark(story.url, story.title) },
            onMenuClick = { story -> showStoryMarkDialog(story) },
            onClick = { story ->
                when {
                    isTikTokUrl(story.url) ->
                        launchTikTokShortDrama(story.url, story.title, story.coverUrl)
                    isFacebookUrl(story.url) ->
                        launchFacebookShortDrama(story.url, story.title, story.coverUrl)
                    !story.url.startsWith("http") || !isNetworkAvailable() ->
                        openLocalStoryFromCatalog(story)
                    else -> openRemoteStoryDetail(story, isShortDrama = isShortDramaStory(story))
                }
            }
        )
        binding.rvCatalog.layoutManager = LinearLayoutManager(this)
        binding.rvCatalog.adapter = catalogAdapter

        remoteChapterAdapter = RemoteChapterAdapter(
            onSelectionChanged = { count -> updateSelectionBar(count) },
            onQuickDownload = { ch ->
                val detail = currentRemoteDetail ?: return@RemoteChapterAdapter
                when {
                    currentDetailIsShortDrama || (activeSource == CatalogSource.SHORT_DRAMA && isYouTubeUrl(detail.url)) -> {
                        val idx = detail.chapters.indexOfFirst { it.id == ch.id }.coerceAtLeast(0)
                        launchShortDramaVideo(detail, idx)
                    }
                    isYouTubeUrl(detail.url) -> {
                        val idx = detail.chapters.indexOfFirst { it.id == ch.id }.coerceAtLeast(0)
                        streamYouTubeChapter(detail, idx)
                    }
                    isFreeSourceUrl(detail.url) ->
                        startEchopAutoDownloadAndPlay(detail, listOf(ch), targetChapterId = ch.id)
                    else ->
                        startBatchChapterDownload(detail.title, detail.coverUrl, listOf(ch))
                }
            },
            onPlayDownloaded = { ch ->
                val detail = currentRemoteDetail ?: return@RemoteChapterAdapter
                when {
                    currentDetailIsShortDrama || (activeSource == CatalogSource.SHORT_DRAMA && isYouTubeUrl(detail.url)) -> {
                        val idx = detail.chapters.indexOfFirst { it.id == ch.id }.coerceAtLeast(0)
                        launchShortDramaVideo(detail, idx)
                    }
                    isYouTubeUrl(detail.url) -> {
                        val idx = detail.chapters.indexOfFirst { it.id == ch.id }.coerceAtLeast(0)
                        streamYouTubeChapter(detail, idx)
                    }
                    isFreeSourceUrl(detail.url) -> {
                        val idx = detail.chapters.indexOfFirst { it.id == ch.id }.coerceAtLeast(0)
                        playEchopCachedStory(detail, startChapterIndex = idx)
                    }
                    else -> playDownloadedChapterByRemote(detail.title, ch)
                }
            }
        )
        binding.rvRemoteChapters.layoutManager = LinearLayoutManager(this)
        binding.rvRemoteChapters.adapter = remoteChapterAdapter

        binding.chipGroupFreeSource.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressFreeSourceChipReload) return@setOnCheckedStateChangeListener
            val target = when (checkedIds.firstOrNull()) {
                R.id.chipSourceTruyenAudioOrg -> CatalogSource.TRUYEN_AUDIO_ORG
                R.id.chipSourceTruyenAudioSbs -> CatalogSource.TRUYEN_AUDIO_SBS
                R.id.chipSourceAudioStory -> CatalogSource.AUDIO_STORY
                R.id.chipSourceYouTube -> CatalogSource.YOUTUBE
                R.id.chipSourceShortDrama -> CatalogSource.SHORT_DRAMA
                else -> CatalogSource.ECHOP
            }
            switchCatalogSource(target)
        }

        binding.swipeCatalog.setOnRefreshListener { loadCatalogPage(currentPage, forceRefresh = true) }
        binding.btnCatalogTimer.setOnClickListener { showSleepTimerDialog() }
        binding.btnCancelBatch.setOnClickListener { batchDownloadJob?.cancel() }
        binding.btnSearch.setOnClickListener { triggerCatalogSearch() }
        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                triggerCatalogSearch()
                true
            } else {
                false
            }
        }

        binding.chipGroupStatus.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressStatusChipReload) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.firstOrNull() ?: R.id.chipStatusAll
            currentStatus = when (checkedId) {
                R.id.chipStatusFull -> "completed"
                R.id.chipStatusOngoing -> "ongoing"
                R.id.chipStatusDownloaded -> "downloaded"
                else -> ""
            }
            currentMarkedFilter = ""
            updateMarkedFilterChip()
            loadCatalogPage(1)
        }

        binding.chipGenre.setOnClickListener { showGenreFilterDialog() }
        binding.chipBrowseFacebook.setOnClickListener {
            mediaController?.pause()
            FacebookBrowseActivity.launch(this)
        }
        binding.chipSort.setOnClickListener { showSortFilterDialog() }
        binding.chipMarkedFilter.setOnClickListener { showMarkedFilterDialog() }
        updateMarkedFilterChip()

        binding.btnPrevPage.setOnClickListener {
            if (currentPage > 1) loadCatalogPage(currentPage - 1)
        }
        binding.btnNextPage.setOnClickListener {
            if (hasNextPage) loadCatalogPage(currentPage + 1)
        }
        binding.btnCatalogRetry.setOnClickListener { loadCatalogPage(currentPage) }
        binding.btnCatalogGoOffline.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_offline
        }

        binding.btnDetailBack.setOnClickListener { closeRemoteStoryDetail() }
        binding.btnDetailRefresh.setOnClickListener {
            currentCatalogStory?.let { fetchRemoteDetail(it) }
        }
        binding.btnDetailMark.setOnClickListener {
            val detail = currentRemoteDetail
            val base = currentCatalogStory
            val story = if (detail != null) {
                val isFull = detail.statusLabel.equals("FULL", ignoreCase = true) || (base?.isFull == true)
                val genre = detail.genresLabel.ifBlank { base?.genreLabel.orEmpty() }
                CatalogStory(
                    detail.url,
                    detail.title,
                    detail.coverUrl,
                    isFull,
                    "${detail.chapters.size} Chương",
                    genre
                )
            } else {
                base ?: return@setOnClickListener
            }
            showStoryMarkDialog(story)
        }

        val openRemoteIntroClick = View.OnClickListener {
            val detail = currentRemoteDetail
            val base = currentCatalogStory
            val title = detail?.title ?: base?.title ?: return@OnClickListener
            val tagsLine = if (detail != null) {
                listOf(detail.genresLabel, detail.listensLabel)
                    .filter { it.isNotBlank() }
                    .joinToString(" • ")
            } else {
                base?.genreLabel.orEmpty()
            }
            val desc = detail?.description?.ifBlank { "Chưa có giới thiệu chi tiết từ trang web." }
                ?: "Đang tải giới thiệu..."
            showFullStoryIntroDialog(title, tagsLine, desc)
        }
        binding.layoutRemoteDesc.setOnClickListener(openRemoteIntroClick)
        binding.tvReadFullDesc.setOnClickListener(openRemoteIntroClick)

        binding.btnDownloadAllStory.setOnClickListener {
            val detail = currentRemoteDetail ?: return@setOnClickListener
            if (currentDetailIsShortDrama) {
                if (detail.chapters.isNotEmpty()) {
                    launchShortDramaVideo(detail, resolveShortDramaResumeIndex(detail))
                }
                return@setOnClickListener
            }
            val undownloaded = detail.chapters.filter {
                !libraryManager.isChapterDownloaded(detail.title, it.chapterNumber, it.title)
            }
            if (undownloaded.isEmpty()) {
                Toast.makeText(
                    this,
                    "Tất cả ${detail.chapters.size} tập đã tải sẵn trên máy",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Tải trọn bộ?")
                    .setMessage("Tải ${undownloaded.size} tập còn lại của \"${detail.title}\" vào thư viện Offline?")
                    .setPositiveButton("Tải ngay") { _, _ ->
                        startBatchChapterDownload(detail.title, detail.coverUrl, undownloaded)
                    }
                    .setNegativeButton("Hủy", null)
                    .show()
            }
        }

        binding.btnSelectRange.setOnClickListener { showRangeSelectDialog() }
        binding.btnToggleSelectAll.setOnClickListener {
            remoteChapterAdapter.toggleSelectAllUndownloaded()
            updateToggleSelectAllLabel()
        }
        binding.btnClearSelection.setOnClickListener {
            remoteChapterAdapter.clearSelection()
            updateToggleSelectAllLabel()
        }
        binding.btnDownloadSelected.setOnClickListener {
            val detail = currentRemoteDetail ?: return@setOnClickListener
            val selected = remoteChapterAdapter.getSelectedChapters()
            if (selected.isEmpty()) return@setOnClickListener
            startBatchChapterDownload(detail.title, detail.coverUrl, selected)
        }
    }

    private fun startInitialCatalogAndAuth() {
        updateAuthStatusUi()
        if (isNetworkAvailable()) {
            lifecycleScope.launch {
                catalogRepo.ensureLoggedIn(false)
                updateAuthStatusUi()
            }
            loadCatalogPage(1)
        } else {
            showCatalogError(
                "Bạn đang ngoại tuyến. Hãy bật mạng để duyệt Kho truyện, hoặc mở tab Nghe Offline."
            )
        }
    }

    private fun triggerCatalogSearch() {
        currentSearchQuery = binding.etSearch.text?.toString()?.trim().orEmpty()
        hideKeyboard()
        loadCatalogPage(1)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
    }

    private fun showGenreFilterDialog() {
        val options = mutableListOf(GenreOption("", "Tất cả thể loại")).apply {
            addAll(availableGenres)
        }
        val labels = options.map { it.name }.toTypedArray()
        val checkedIdx = options.indexOfFirst { it.slug == currentGenreSlug }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Chọn thể loại")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = options[which]
                currentGenreSlug = chosen.slug
                currentGenreLabel = if (chosen.slug.isBlank()) "Tất cả" else chosen.name
                binding.chipGenre.text = "Thể loại: $currentGenreLabel ▾"
                dialog.dismiss()
                loadCatalogPage(1)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showSortFilterDialog() {
        val labels = sortOptions.map { it.second }.toTypedArray()
        val checkedIdx = sortOptions.indexOfFirst { it.first == currentSort }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Sắp xếp theo")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = sortOptions[which]
                currentSort = chosen.first
                binding.chipSort.text = "${chosen.second} ▾"
                dialog.dismiss()
                loadCatalogPage(1)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun shortSourceBadge(source: CatalogSource): String = when (source) {
        CatalogSource.TRUYEN_REVIEW_HAY -> "Kho truyện"
        CatalogSource.ECHOP -> "Ếch Ộp"
        CatalogSource.TRUYEN_AUDIO_ORG -> "TruyenAudio.org"
        CatalogSource.TRUYEN_AUDIO_SBS -> "TruyenAudio.sbs"
        CatalogSource.AUDIO_STORY -> "AudioStory"
        CatalogSource.YOUTUBE -> "YouTube"
        CatalogSource.SHORT_DRAMA -> "Phim ngắn"
    }

    private suspend fun searchAllSources(query: String, forceRefresh: Boolean): Pair<CatalogPage, Int> {
        val extractedUrl = FacebookVideoRepository.extractFirstUrl(query)
        if (extractedUrl != null && (
                isTikTokUrl(extractedUrl) ||
                    isFacebookUrl(extractedUrl) ||
                    (activeSource == CatalogSource.SHORT_DRAMA && isYouTubeUrl(extractedUrl))
                )
        ) {
            return youTubeRepo.fetchShortDramaCatalog(extractedUrl, "", 1) to 1
        }
        val defaultOrder = listOf(
            CatalogSource.YOUTUBE,
            CatalogSource.TRUYEN_REVIEW_HAY,
            CatalogSource.ECHOP,
            CatalogSource.TRUYEN_AUDIO_ORG,
            CatalogSource.TRUYEN_AUDIO_SBS,
            CatalogSource.AUDIO_STORY
        )
        val orderedSources = listOf(activeSource) + defaultOrder.filter { it != activeSource }

        val results = coroutineScope {
            orderedSources.map { source ->
                async(Dispatchers.IO) {
                    val page = withTimeoutOrNull(12_000L) {
                        runCatching {
                            when (source) {
                                CatalogSource.TRUYEN_REVIEW_HAY -> catalogRepo.fetchCatalog(
                                    query = query,
                                    genreSlug = "",
                                    status = "",
                                    sort = currentSort,
                                    page = 1
                                )
                                CatalogSource.ECHOP -> echopRepo.fetchCatalog(
                                    query = query,
                                    sort = currentSort,
                                    page = 1,
                                    forceRefresh = forceRefresh
                                )
                                CatalogSource.TRUYEN_AUDIO_ORG -> truyenAudioOrgRepo.fetchCatalog(
                                    query = query,
                                    genreSlug = "",
                                    page = 1
                                )
                                CatalogSource.TRUYEN_AUDIO_SBS -> truyenAudioSbsRepo.fetchCatalog(
                                    query = query,
                                    genreSlug = "",
                                    page = 1
                                )
                                CatalogSource.AUDIO_STORY -> audioStoryStoreRepo.fetchCatalog(
                                    query = query,
                                    page = 1
                                )
                                CatalogSource.YOUTUBE -> youTubeRepo.fetchCatalog(
                                    query = query,
                                    genreSlug = "",
                                    page = 1
                                )
                                CatalogSource.SHORT_DRAMA -> youTubeRepo.fetchShortDramaCatalog(
                                    query = query,
                                    genreSlug = "",
                                    page = 1
                                )
                            }
                        }.getOrNull()
                    }
                    source to page
                }
            }.awaitAll()
        }

        var okSources = 0
        val seenUrls = HashSet<String>()
        val merged = mutableListOf<CatalogStory>()
        for ((source, page) in results) {
            if (page == null) continue
            okSources++
            val badge = shortSourceBadge(source)
            for (story in page.stories) {
                val normUrl = story.url.trim().trimEnd('/').lowercase(Locale.ROOT)
                if (normUrl.isBlank() || !seenUrls.add(normUrl)) continue
                val cleanGenre = story.genreLabel
                    .removePrefix("YouTube")
                    .removePrefix(" • ")
                    .trim()
                val taggedGenre = if (cleanGenre.isNotBlank()) "[$badge] $cleanGenre" else "[$badge]"
                merged.add(story.copy(genreLabel = taggedGenre))
            }
        }
        return CatalogPage(
            stories = merged,
            genres = emptyList(),
            currentPage = 1,
            hasNextPage = false
        ) to okSources
    }

    private fun loadCatalogPage(page: Int, forceRefresh: Boolean = false) {
        catalogLoadJob?.cancel()
        currentPage = page.coerceAtLeast(1)
        binding.catalogEmptyState.visibility = View.GONE

        if (currentMarkedFilter != AppPrefs.MARK_NONE) {
            loadMarkedCatalog(currentMarkedFilter)
            return
        }
        if (currentStatus == "downloaded") {
            loadDownloadedCatalog()
            return
        }

        binding.catalogPaginationBar.visibility = View.VISIBLE
        if (!binding.swipeCatalog.isRefreshing) {
            binding.catalogLoading.visibility = View.VISIBLE
        }

        val isGlobalSearch = currentSearchQuery.isNotBlank()
        catalogLoadJob = lifecycleScope.launch {
            try {
                var searchOkSources = 0
                val catalogPage = if (isGlobalSearch) {
                    val (pageResult, okCount) = searchAllSources(currentSearchQuery, forceRefresh)
                    searchOkSources = okCount
                    pageResult
                } else {
                    when (activeSource) {
                        CatalogSource.ECHOP -> echopRepo.fetchCatalog(
                            query = "",
                            sort = currentSort,
                            page = currentPage,
                            forceRefresh = forceRefresh
                        )
                        CatalogSource.TRUYEN_AUDIO_ORG -> truyenAudioOrgRepo.fetchCatalog(
                            query = "",
                            genreSlug = currentGenreSlug,
                            page = currentPage
                        )
                        CatalogSource.TRUYEN_AUDIO_SBS -> truyenAudioSbsRepo.fetchCatalog(
                            query = "",
                            genreSlug = currentGenreSlug,
                            page = currentPage
                        )
                        CatalogSource.AUDIO_STORY -> audioStoryStoreRepo.fetchCatalog(
                            query = "",
                            page = currentPage
                        )
                        CatalogSource.YOUTUBE -> youTubeRepo.fetchCatalog(
                            query = "",
                            genreSlug = currentGenreSlug,
                            page = currentPage
                        )
                        CatalogSource.SHORT_DRAMA -> youTubeRepo.fetchShortDramaCatalog(
                            query = "",
                            genreSlug = currentGenreSlug,
                            page = currentPage
                        )
                        CatalogSource.TRUYEN_REVIEW_HAY -> catalogRepo.fetchCatalog(
                            query = "",
                            genreSlug = currentGenreSlug,
                            status = currentStatus,
                            sort = currentSort,
                            page = currentPage
                        )
                    }
                }
                catalogLoadedOnce = true
                catalogInError = false
                if (!isGlobalSearch && catalogPage.genres.isNotEmpty()) {
                    availableGenres = catalogPage.genres
                }
                hasNextPage = !isGlobalSearch && catalogPage.hasNextPage
                lastRemoteCatalogStories = catalogPage.stories

                val visibleStories = catalogPage.stories.filter {
                    prefs.getStoryMark(it.url, it.title) == AppPrefs.MARK_NONE
                }
                catalogAdapter.submitList(visibleStories)
                binding.rvCatalog.scrollToPosition(0)
                updateAuthStatusUi()

                when {
                    catalogPage.stories.isEmpty() -> showCatalogError(
                        if (isGlobalSearch) "Không tìm thấy \"$currentSearchQuery\" trên 6 nguồn."
                        else "Không tìm thấy truyện phù hợp bộ lọc."
                    )
                    visibleStories.isEmpty() ->
                        showCatalogError("Tất cả truyện ở trang này đã được đánh dấu Đã nghe / Không nghe. Bấm Trang sau để xem tiếp.")
                    else -> binding.catalogEmptyState.visibility = View.GONE
                }
                if (isGlobalSearch) {
                    binding.tvPageInfo.text = "Tìm $searchOkSources/6 nguồn • ${visibleStories.size} kết quả"
                    binding.btnPrevPage.isEnabled = false
                    binding.btnNextPage.isEnabled = false
                } else {
                    updatePaginationBar()
                }
                binding.catalogLoading.visibility = View.GONE
                binding.swipeCatalog.isRefreshing = false
            } catch (e: CancellationException) {
                throw e
            } catch (th: Throwable) {
                catalogInError = true
                updateAuthStatusUi()
                catalogAdapter.submitList(emptyList())
                showCatalogError("Không tải được danh sách (${th.message ?: "lỗi mạng"}).")
                updatePaginationBar()
                binding.catalogLoading.visibility = View.GONE
                binding.swipeCatalog.isRefreshing = false
            }
        }
    }

    private fun updateMarkedFilterChip() {
        val listenedCount = prefs.countMarkedStories(AppPrefs.MARK_LISTENED)
        val ignoredCount = prefs.countMarkedStories(AppPrefs.MARK_IGNORED)
        binding.chipMarkedFilter.text = when (currentMarkedFilter) {
            AppPrefs.MARK_LISTENED -> "Mục: Đã nghe ($listenedCount) ▾"
            AppPrefs.MARK_IGNORED -> "Mục: Không nghe ($ignoredCount) ▾"
            else -> {
                val total = listenedCount + ignoredCount
                if (total > 0) "Mục khác ($total) ▾" else "Mục khác ▾"
            }
        }
    }

    private fun showMarkedFilterDialog() {
        val listenedCount = prefs.countMarkedStories(AppPrefs.MARK_LISTENED)
        val ignoredCount = prefs.countMarkedStories(AppPrefs.MARK_IGNORED)
        val options = arrayOf(
            "Danh sách chính (ẩn Đã nghe & Không nghe)",
            "Truyện Đã nghe ($listenedCount)",
            "Truyện Không nghe ($ignoredCount)"
        )
        val checkedIdx = when (currentMarkedFilter) {
            AppPrefs.MARK_LISTENED -> 1
            AppPrefs.MARK_IGNORED -> 2
            else -> 0
        }
        AlertDialog.Builder(this)
            .setTitle("Bộ lọc mục khác")
            .setSingleChoiceItems(options, checkedIdx) { dialog, which ->
                currentMarkedFilter = when (which) {
                    1 -> AppPrefs.MARK_LISTENED
                    2 -> AppPrefs.MARK_IGNORED
                    else -> AppPrefs.MARK_NONE
                }
                updateMarkedFilterChip()
                dialog.dismiss()
                if (currentMarkedFilter == AppPrefs.MARK_NONE) {
                    loadCatalogPage(currentPage)
                } else {
                    loadMarkedCatalog(currentMarkedFilter)
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun loadMarkedCatalog(mark: String) {
        catalogLoadJob?.cancel()
        binding.catalogPaginationBar.visibility = View.GONE
        binding.catalogLoading.visibility = View.GONE

        val mapped = prefs.getMarkedStories(mark).map { e ->
            CatalogStory(
                url = e.url.ifBlank { "local://${e.key}" },
                title = e.title,
                coverUrl = e.coverUrl,
                isFull = e.isFull,
                chapterCountText = e.chapterCountText,
                genreLabel = e.genreLabel
            )
        }

        val queryLower = currentSearchQuery.trim().lowercase(Locale.ROOT)
        val filtered = mapped.filter { story ->
            val matchesQuery = queryLower.isBlank() ||
                story.title.lowercase(Locale.ROOT).contains(queryLower)
            val matchesGenre = currentGenreSlug.isBlank() ||
                story.genreLabel.contains(currentGenreLabel, ignoreCase = true)
            matchesQuery && matchesGenre
        }

        val sorted = when (currentSort) {
            "title_az" -> filtered.sortedWith { a, b -> a.title.compareTo(b.title, ignoreCase = true) }
            "chapters" -> filtered.sortedByDescending { getDownloadedChapterCount(it) }
            else -> filtered
        }

        catalogAdapter.submitList(sorted)
        binding.swipeCatalog.isRefreshing = false
        if (sorted.isEmpty()) {
            val label = if (mark == AppPrefs.MARK_LISTENED) "Đã nghe" else "Không nghe"
            showCatalogError("Chưa có truyện nào trong mục \"$label\".")
        } else {
            binding.catalogEmptyState.visibility = View.GONE
        }
    }

    private fun showStoryMarkDialog(story: CatalogStory) {
        val currentMark = prefs.getStoryMark(story.url, story.title)
        val (labels, actions) = when (currentMark) {
            AppPrefs.MARK_LISTENED -> arrayOf(
                "Đưa lại vào danh sách chính",
                "Chuyển sang Không nghe"
            ) to listOf(AppPrefs.MARK_NONE, AppPrefs.MARK_IGNORED)
            AppPrefs.MARK_IGNORED -> arrayOf(
                "Đưa lại vào danh sách chính",
                "Chuyển sang Đã nghe"
            ) to listOf(AppPrefs.MARK_NONE, AppPrefs.MARK_LISTENED)
            else -> arrayOf(
                "Đánh dấu Đã nghe (chuyển sang Mục khác)",
                "Đánh dấu Không nghe (ẩn khỏi bộ lọc chính)"
            ) to listOf(AppPrefs.MARK_LISTENED, AppPrefs.MARK_IGNORED)
        }

        AlertDialog.Builder(this)
            .setTitle(story.title)
            .setItems(labels) { _, which ->
                val newMark = actions[which]
                prefs.setStoryMark(
                    story.url,
                    story.title,
                    story.coverUrl,
                    story.isFull,
                    story.genreLabel,
                    story.chapterCountText,
                    newMark
                )
                val isEchop = isFreeSourceUrl(story.url)
                if (newMark == AppPrefs.MARK_LISTENED || newMark == AppPrefs.MARK_IGNORED) {
                    prefs.removeListeningStory("", story.url, story.title)
                }
                if (newMark == AppPrefs.MARK_LISTENED && isEchop) {
                    cleanupEchopCacheIfNeeded(story.url, story.title)
                }
                loadOfflineLibrary()
                val toastMsg = when (newMark) {
                    AppPrefs.MARK_LISTENED -> if (isEchop) {
                        "Đã chuyển vào mục Đã nghe & xóa file tạm"
                    } else {
                        "Đã chuyển vào mục Đã nghe"
                    }
                    AppPrefs.MARK_IGNORED -> "Đã chuyển vào mục Không nghe"
                    else -> "Đã đưa lại vào danh sách chính"
                }
                Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
                updateMarkedFilterChip()
                refreshActiveCatalogAfterMarkChange()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun refreshActiveCatalogAfterMarkChange() {
        if (currentMarkedFilter != AppPrefs.MARK_NONE) {
            loadMarkedCatalog(currentMarkedFilter)
            return
        }
        if (currentStatus == "downloaded") {
            loadDownloadedCatalog()
            return
        }

        val visible = lastRemoteCatalogStories.filter {
            prefs.getStoryMark(it.url, it.title) == AppPrefs.MARK_NONE
        }
        catalogAdapter.submitList(visible)
        if (lastRemoteCatalogStories.isNotEmpty() && visible.isEmpty()) {
            showCatalogError("Tất cả truyện ở trang này đã được đánh dấu Đã nghe / Không nghe. Bấm Trang sau để xem tiếp.")
        } else if (visible.isNotEmpty()) {
            binding.catalogEmptyState.visibility = View.GONE
        }
    }

    private fun loadDownloadedCatalog() {
        binding.catalogPaginationBar.visibility = View.GONE
        binding.catalogLoading.visibility = View.GONE
        catalogLoadJob = lifecycleScope.launch {
            val scanned = withContext(Dispatchers.IO) { libraryManager.scanLibrary(prefs) }
            offlineStories = scanned
            rebuildDownloadedCounts(scanned)

            val mapped = scanned.map { story ->
                val folderKey = story.appFolderPath?.let { File(it).name } ?: story.title
                val meta = prefs.findStoryMeta(folderKey) ?: prefs.findStoryMeta(story.title)
                val url = meta?.url?.takeIf { it.startsWith("http") } ?: "local://${story.id}"
                val title = meta?.title?.takeIf { it.isNotBlank() } ?: story.title
                val coverUrl = story.coverUri?.toString() ?: meta?.coverUrl
                val isFull = meta?.isFull ?: false
                val genreLabel = meta?.genreLabel?.takeIf { it.isNotBlank() } ?: story.sourceLabel
                CatalogStory(
                    url = url,
                    title = title,
                    coverUrl = coverUrl,
                    isFull = isFull,
                    chapterCountText = "${story.chapters.size} tập trên máy",
                    genreLabel = genreLabel
                )
            }

            val queryLower = currentSearchQuery.trim().lowercase(Locale.ROOT)
            val filtered = mapped.filter { story ->
                val matchesQuery = queryLower.isBlank() ||
                    story.title.lowercase(Locale.ROOT).contains(queryLower)
                val matchesGenre = if (currentGenreSlug.isBlank()) {
                    true
                } else {
                    val dirName = libraryManager.getStoryDir(story.title).name
                    val meta = prefs.getStoryMeta(dirName) ?: prefs.getStoryMeta(story.title)
                    meta?.genreSlug == currentGenreSlug ||
                        story.genreLabel.contains(currentGenreLabel, ignoreCase = true)
                }
                matchesQuery && matchesGenre
            }

            val sorted = when (currentSort) {
                "title_az" -> filtered.sortedWith { a, b -> a.title.compareTo(b.title, ignoreCase = true) }
                "chapters" -> filtered.sortedByDescending { getDownloadedChapterCount(it) }
                else -> filtered
            }

            catalogAdapter.submitList(sorted)
            binding.swipeCatalog.isRefreshing = false
            if (sorted.isEmpty()) {
                showCatalogError("Chưa có truyện nào đã tải phù hợp bộ lọc.")
            } else {
                binding.catalogEmptyState.visibility = View.GONE
            }
        }
    }

    private fun getDownloadedChapterCount(story: CatalogStory): Int {
        val exact = downloadedCountsByKey[story.title.trim().lowercase(Locale.ROOT)]
        if (exact != null) return exact
        val dirName = libraryManager.getStoryDir(story.title).name.lowercase(Locale.ROOT)
        return downloadedCountsByKey[dirName] ?: 0
    }

    private fun rebuildDownloadedCounts(scanned: List<AudioStory>) {
        val map = HashMap<String, Int>()
        for (s in scanned) {
            map[s.title.trim().lowercase(Locale.ROOT)] = s.chapters.size
            s.appFolderPath?.let { path ->
                map[File(path).name.lowercase(Locale.ROOT)] = s.chapters.size
            }
        }
        downloadedCountsByKey = map
    }

    private fun openLocalStoryFromCatalog(story: CatalogStory) {
        val dirPath = libraryManager.getStoryDir(story.title).absolutePath
        val local = offlineStories.firstOrNull {
            it.id == story.url.removePrefix("local://") ||
                it.appFolderPath == dirPath ||
                it.title.equals(story.title, ignoreCase = true)
        }
        if (local == null) {
            Toast.makeText(this, "Không tìm thấy thư mục truyện trên máy", Toast.LENGTH_SHORT).show()
            return
        }
        binding.bottomNav.selectedItemId = R.id.nav_offline
        openOfflineStoryDetail(local)
    }

    private fun showCatalogError(msg: String) {
        catalogAdapter.submitList(emptyList())
        binding.tvCatalogEmptyMsg.text = msg
        binding.catalogEmptyState.visibility = View.VISIBLE
    }

    private fun updatePaginationBar() {
        binding.tvPageInfo.text = "Trang $currentPage"
        binding.btnPrevPage.isEnabled = currentPage > 1
        binding.btnNextPage.isEnabled = hasNextPage
    }

    private fun openRemoteStoryDetail(
        story: CatalogStory,
        isShortDrama: Boolean = isShortDramaStory(story)
    ) {
        currentCatalogStory = story
        currentRemoteDetail = null
        currentDetailIsShortDrama = isShortDrama
        if (story.url.startsWith("http")) {
            val folderKey = libraryManager.getStoryDir(story.title).name
            prefs.saveStoryMeta(
                folderKey,
                CachedStoryMeta(
                    url = story.url,
                    title = story.title,
                    coverUrl = story.coverUrl,
                    isFull = story.isFull,
                    genreSlug = currentGenreSlug,
                    genreLabel = story.genreLabel,
                    chapterCountText = story.chapterCountText
                )
            )
        }

        binding.catalogListView.visibility = View.GONE
        binding.storyDetailView.visibility = View.VISIBLE
        binding.tvRemoteStoryTitle.text = story.title
        binding.tvRemoteTitleFull.text = story.title

        if (story.genreLabel.isNotBlank()) {
            binding.tvRemoteTags.visibility = View.VISIBLE
            binding.tvRemoteTags.text = story.genreLabel
        } else {
            binding.tvRemoteTags.visibility = View.GONE
        }

        binding.tvRemoteMeta.text = "Đang tải danh sách tập..."
        binding.tvRemoteDescription.text = "Đang tải giới thiệu..."
        binding.tvReadFullDesc.visibility = View.GONE
        binding.selectionActionBar.visibility = View.GONE

        val isEchop = isFreeSourceUrl(story.url)
        val isYt = isYouTubeUrl(story.url)
        if (isShortDrama) {
            val savedProgress = prefs.getProgress(videoStoryIdFor(story.title, story.url))
            binding.btnDownloadAllStory.visibility = View.VISIBLE
            binding.btnDownloadAllStory.isEnabled = false
            binding.btnDownloadAllStory.text = if (savedProgress != null) "Xem tiếp" else "Xem ngay"
            binding.btnSelectRange.visibility = View.GONE
            binding.btnToggleSelectAll.visibility = View.GONE
        } else {
            binding.btnDownloadAllStory.visibility = if (isEchop && !isYt) View.GONE else View.VISIBLE
            binding.btnDownloadAllStory.isEnabled = true
            binding.btnDownloadAllStory.text = if (isYt) "Tải về Offline" else "Tải trọn bộ"
            binding.btnSelectRange.visibility = if (isEchop) View.GONE else View.VISIBLE
            binding.btnToggleSelectAll.visibility = if (isEchop) View.GONE else View.VISIBLE
        }

        if (story.coverUrl != null) {
            binding.ivRemoteCover.load(story.coverUrl) {
                crossfade(true)
                placeholder(R.drawable.ic_book_audio)
                error(R.drawable.ic_book_audio)
            }
        } else {
            binding.ivRemoteCover.setImageResource(R.drawable.ic_book_audio)
        }

        remoteChapterAdapter.submitChapters(
            chapters = emptyList(),
            downloaded = emptySet(),
            watchMode = isShortDrama,
            watchProgress = null
        )
        fetchRemoteDetail(story)
    }

    private fun closeRemoteStoryDetail() {
        detailLoadJob?.cancel()
        currentRemoteDetail = null
        currentCatalogStory = null
        currentDetailIsShortDrama = false
        binding.storyDetailView.visibility = View.GONE
        binding.catalogListView.visibility = View.VISIBLE
    }

    private fun fetchRemoteDetail(story: CatalogStory) {
        detailLoadJob?.cancel()
        val isShortDrama = currentDetailIsShortDrama
        binding.detailLoading.visibility = View.VISIBLE
        detailLoadJob = lifecycleScope.launch {
            try {
                val isFreeSource = isFreeSourceUrl(story.url)
                val detail = when {
                    story.url.contains("echop.site", ignoreCase = true) ->
                        echopRepo.fetchStoryDetail(story.url, story.coverUrl)
                    story.url.contains("truyenaudio.org", ignoreCase = true) ->
                        truyenAudioOrgRepo.fetchStoryDetail(story.url, story.coverUrl)
                    story.url.contains("truyenaudio.sbs", ignoreCase = true) ->
                        truyenAudioSbsRepo.fetchStoryDetail(story.url, story.coverUrl)
                    story.url.contains("audiostory.store", ignoreCase = true) ->
                        audioStoryStoreRepo.fetchStoryDetail(story.url, story.coverUrl)
                    isYouTubeUrl(story.url) ->
                        youTubeRepo.fetchStoryDetail(
                            storyUrl = story.url,
                            fallbackCover = story.coverUrl,
                            labelPrefix = if (isShortDrama) "Phim ngắn" else "YouTube"
                        )
                    else -> catalogRepo.fetchStoryDetail(story.url, story.coverUrl)
                }
                currentRemoteDetail = detail
                updateAuthStatusUi()

                val folderKey = libraryManager.getStoryDir(detail.title).name
                val prevMeta = prefs.getStoryMeta(folderKey)
                val resolvedGenres = detail.genresLabel.ifBlank {
                    prevMeta?.genreLabel?.takeIf { it.isNotBlank() } ?: story.genreLabel
                }
                val resolvedDesc = detail.description.ifBlank { prevMeta?.description.orEmpty() }
                val isFull = detail.statusLabel.equals("FULL", ignoreCase = true) ||
                    (prevMeta?.isFull == true) || story.isFull
                val resolvedGenreSlug = prevMeta?.genreSlug?.takeIf { it.isNotBlank() }
                    ?: currentGenreSlug

                prefs.saveStoryMeta(
                    folderKey,
                    CachedStoryMeta(
                        url = detail.url,
                        title = detail.title,
                        coverUrl = detail.coverUrl ?: prevMeta?.coverUrl,
                        isFull = isFull,
                        genreSlug = resolvedGenreSlug,
                        genreLabel = resolvedGenres,
                        chapterCountText = "${detail.chapters.size} Chương",
                        description = resolvedDesc
                    )
                )

                binding.tvRemoteStoryTitle.text = detail.title
                binding.tvRemoteTitleFull.text = detail.title

                val tagsText = listOf(resolvedGenres, detail.listensLabel)
                    .filter { it.isNotBlank() }
                    .joinToString(" • ")
                if (tagsText.isNotBlank()) {
                    binding.tvRemoteTags.visibility = View.VISIBLE
                    binding.tvRemoteTags.text = tagsText
                } else {
                    binding.tvRemoteTags.visibility = View.GONE
                }

                if (resolvedDesc.isNotBlank()) {
                    binding.tvRemoteDescription.text = resolvedDesc
                    binding.tvReadFullDesc.visibility = View.VISIBLE
                } else {
                    binding.tvRemoteDescription.text = "Chưa có giới thiệu chi tiết từ trang web."
                    binding.tvReadFullDesc.visibility = View.GONE
                }

                detail.coverUrl?.let { cover ->
                    binding.ivRemoteCover.load(cover) {
                        crossfade(true)
                        placeholder(R.drawable.ic_book_audio)
                        error(R.drawable.ic_book_audio)
                    }
                }

                if (isShortDrama) {
                    val videoId = videoStoryIdFor(detail.title, detail.url)
                    val savedProgress = prefs.getProgress(videoId)
                    binding.tvRemoteMeta.text = "Phim ngắn • ${detail.chapters.size} tập • Xem trực tuyến"
                    binding.btnDownloadAllStory.visibility = if (detail.chapters.isNotEmpty()) View.VISIBLE else View.GONE
                    binding.btnDownloadAllStory.isEnabled = detail.chapters.isNotEmpty()
                    binding.btnDownloadAllStory.text = if (savedProgress != null) "Xem tiếp" else "Xem ngay"
                    binding.btnSelectRange.visibility = View.GONE
                    binding.btnToggleSelectAll.visibility = View.GONE
                    remoteChapterAdapter.submitChapters(
                        chapters = detail.chapters,
                        downloaded = emptySet(),
                        watchMode = true,
                        watchProgress = savedProgress
                    )
                    if (detail.chapters.size == 1) {
                        launchShortDramaVideo(detail, 0)
                    }
                } else {
                    val downloadedIds = computeDownloadedChapterIds(detail)
                    val srcLabel = sourceLabelForUrl(detail.url)
                    binding.tvRemoteMeta.text = if (isFreeSource) {
                        "$srcLabel • ${detail.chapters.size} tập • Đã tải ${downloadedIds.size}/${detail.chapters.size}"
                    } else {
                        val statusPrefix = detail.statusLabel.takeIf { it.isNotBlank() }?.let { "$it • " }.orEmpty()
                        "$statusPrefix${detail.chapters.size} tập • Đã tải ${downloadedIds.size}/${detail.chapters.size}"
                    }
                    remoteChapterAdapter.submitChapters(
                        chapters = detail.chapters,
                        downloaded = downloadedIds,
                        watchMode = false,
                        watchProgress = null
                    )
                    updateToggleSelectAllLabel()

                    if (isFreeSource && detail.chapters.isNotEmpty()) {
                        if (isYouTubeUrl(detail.url)) {
                            val multiEp = detail.chapters.size > 1
                            binding.btnSelectRange.visibility = if (multiEp) View.VISIBLE else View.GONE
                            binding.btnToggleSelectAll.visibility = if (multiEp) View.VISIBLE else View.GONE
                            val offlineStoryId = "app_${libraryManager.getStoryDir(detail.title).name}"
                            val savedProgress = prefs.getProgress(offlineStoryId)
                            val clickedVid = YouTubeAudioRepository.extractVideoId(story.url)
                            val resumeIdx = savedProgress?.let { p ->
                                detail.chapters.indexOfFirst { ch ->
                                    val f = libraryManager.findDownloadedChapterFile(detail.title, ch.chapterNumber, ch.title)
                                    f?.absolutePath == p.chapterId || ch.downloadUrl == p.chapterId
                                }.takeIf { it >= 0 }
                            } ?: clickedVid?.let { vid ->
                                detail.chapters.indexOfFirst { ch ->
                                    YouTubeAudioRepository.extractVideoId(ch.downloadUrl) == vid
                                }.takeIf { it >= 0 }
                            } ?: 0
                            streamYouTubeChapter(detail, resumeIdx)
                        } else {
                            val offlineStoryId = "app_${libraryManager.getStoryDir(detail.title).name}"
                            val savedProgress = prefs.getProgress(offlineStoryId)
                            val toFetch = if (detail.chapters.size <= 5) {
                                detail.chapters.filter {
                                    !libraryManager.isChapterDownloaded(detail.title, it.chapterNumber, it.title)
                                }
                            } else {
                                val resumeChapter = savedProgress?.let { p ->
                                    detail.chapters.firstOrNull { ch ->
                                        val downloadedFile = libraryManager.findDownloadedChapterFile(
                                            detail.title, ch.chapterNumber, ch.title
                                        )
                                        downloadedFile?.absolutePath == p.chapterId
                                    }
                                } ?: detail.chapters.first()
                                if (libraryManager.isChapterDownloaded(detail.title, resumeChapter.chapterNumber, resumeChapter.title)) {
                                    emptyList()
                                } else {
                                    listOf(resumeChapter)
                                }
                            }
                            if (toFetch.isEmpty()) {
                                playEchopCachedStory(detail, startChapterIndex = null)
                            } else {
                                startEchopAutoDownloadAndPlay(detail, toFetch)
                            }
                        }
                    }
                }
                binding.detailLoading.visibility = View.GONE
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                binding.tvRemoteMeta.text = "Lỗi tải chi tiết: ${t.message ?: "Không xác định"}"
                Toast.makeText(this@MainActivity, "Không tải được danh sách tập", Toast.LENGTH_SHORT).show()
                binding.detailLoading.visibility = View.GONE
            }
        }
    }

    private fun showFullStoryIntroDialog(title: String, tagsLine: String, description: String) {
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 28, 52, 24)
        }
        if (tagsLine.isNotBlank()) {
            val tvTags = TextView(this).apply {
                text = tagsLine
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_purple_light))
                textSize = 12f
                setPadding(0, 0, 0, 16)
            }
            container.addView(tvTags)
        }
        val tvDesc = TextView(this).apply {
            text = description
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 14f
            setLineSpacing(0f, 1.3f)
        }
        container.addView(tvDesc)
        scroll.addView(container)

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Đóng", null)
            .show()
    }

    private fun computeDownloadedChapterIds(detail: RemoteStoryDetail): Set<Long> =
        detail.chapters
            .filter { libraryManager.isChapterDownloaded(detail.title, it.chapterNumber, it.title) }
            .map { it.id }
            .toSet()

    private fun computeEchopCachedChapterIds(detail: RemoteStoryDetail): Set<Long> =
        detail.chapters
            .filter { echopCacheManager.isChapterCached(detail.title, it.chapterNumber, it.title) }
            .map { it.id }
            .toSet()

    private fun refreshRemoteDetailDownloadedState() {
        val detail = currentRemoteDetail ?: return
        if (currentDetailIsShortDrama) {
            val savedProgress = prefs.getProgress(videoStoryIdFor(detail.title, detail.url))
            binding.tvRemoteMeta.text = "Phim ngắn • ${detail.chapters.size} tập • Xem trực tuyến"
            binding.btnDownloadAllStory.text = if (savedProgress != null) "Xem tiếp" else "Xem ngay"
            remoteChapterAdapter.updateWatchProgress(savedProgress)
            return
        }
        val isFree = isFreeSourceUrl(detail.url)
        val downloadedIds = computeDownloadedChapterIds(detail)
        binding.tvRemoteMeta.text = if (isFree) {
            "${sourceLabelForUrl(detail.url)} • ${detail.chapters.size} tập • Đã tải ${downloadedIds.size}/${detail.chapters.size}"
        } else {
            val statusPrefix = detail.statusLabel.takeIf { it.isNotBlank() }?.let { "$it • " }.orEmpty()
            "$statusPrefix${detail.chapters.size} tập • Đã tải ${downloadedIds.size}/${detail.chapters.size}"
        }
        remoteChapterAdapter.updateDownloadedIds(downloadedIds)
        updateToggleSelectAllLabel()
    }

    private fun startEchopAutoDownloadAndPlay(
        detail: RemoteStoryDetail,
        chaptersToDownload: List<DownloadableChapter>,
        targetChapterId: Long? = null
    ) {
        batchDownloadJob?.cancel()
        binding.batchDownloadBar.visibility = View.VISIBLE
        binding.progressBatch.max = chaptersToDownload.size.coerceAtLeast(1)
        binding.progressBatch.progress = 0
        binding.tvBatchStatus.text = "Đang tải về để phát (${chaptersToDownload.size} tập)..."

        batchDownloadJob = downloader.downloadStoryChapters(
            scope = lifecycleScope,
            storyTitle = detail.title,
            coverUrl = detail.coverUrl,
            chapters = chaptersToDownload,
            onProgress = { done, total, currentTitle ->
                binding.progressBatch.max = total.coerceAtLeast(1)
                binding.progressBatch.progress = done.coerceIn(0, total)
                binding.tvBatchStatus.text = if (currentTitle.startsWith("Đang tạo giọng")) {
                    currentTitle
                } else {
                    "Đang tải về để phát ($done/$total): $currentTitle"
                }
            },
            onChapterSaved = {
                loadOfflineLibrary()
                refreshRemoteDetailDownloadedState()
            },
            onFinished = { savedCount, _, stopReason ->
                binding.batchDownloadBar.visibility = View.GONE
                loadOfflineLibrary()
                refreshRemoteDetailDownloadedState()
                if (stopReason != null && stopReason != "Đã dừng theo yêu cầu") {
                    Toast.makeText(
                        this,
                        "$stopReason (đã sẵn sàng $savedCount tập)",
                        Toast.LENGTH_LONG
                    ).show()
                }
                if (stopReason != "Đã dừng theo yêu cầu") {
                    val targetIdx = targetChapterId?.let { id ->
                        detail.chapters.indexOfFirst { it.id == id }.takeIf { it >= 0 }
                    }
                    playEchopCachedStory(detail, startChapterIndex = targetIdx)
                }
            },
            useEchopCache = false
        )
    }

    private fun playEchopCachedStory(detail: RemoteStoryDetail, startChapterIndex: Int?) {
        val cachedStory = libraryManager.buildDownloadedAudioStory(detail.title, sourceLabelForUrl(detail.url))
        if (cachedStory == null || cachedStory.chapters.isEmpty()) {
            Toast.makeText(this, "Chưa có tập nào sẵn sàng để phát", Toast.LENGTH_SHORT).show()
            return
        }
        activeFreeDetail = detail
        val progress = prefs.getProgress(cachedStory.id)
        val resolvedIdx: Int
        val resolvedPosMs: Long
        if (startChapterIndex != null) {
            val wantedChapter = detail.chapters.getOrNull(startChapterIndex)
            val wantedFile = wantedChapter?.let {
                libraryManager.findDownloadedChapterFile(detail.title, it.chapterNumber, it.title)
            }
            resolvedIdx = if (wantedFile != null) {
                cachedStory.chapters.indexOfFirst { it.id == wantedFile.absolutePath }.coerceAtLeast(0)
            } else {
                startChapterIndex.coerceIn(0, cachedStory.chapters.lastIndex)
            }
            resolvedPosMs = 0L
        } else if (progress != null) {
            resolvedIdx = cachedStory.chapters.indexOfFirst { it.id == progress.chapterId }.coerceAtLeast(0)
            resolvedPosMs = progress.positionMs
        } else {
            resolvedIdx = 0
            resolvedPosMs = 0L
        }

        val catalogMeta = CatalogStory(
            url = detail.url,
            title = detail.title,
            coverUrl = detail.coverUrl,
            isFull = true,
            chapterCountText = if (detail.chapters.size > 1) "${detail.chapters.size} Tập" else "1 Tập (Full)",
            genreLabel = detail.genresLabel
        )
        playStoryFromIndex(cachedStory, resolvedIdx, resolvedPosMs, catalogMeta)
        val playingPath = cachedStory.chapters[resolvedIdx].id
        val playingChapterNum = detail.chapters.firstOrNull { ch ->
            libraryManager.findDownloadedChapterFile(detail.title, ch.chapterNumber, ch.title)?.absolutePath == playingPath
        }?.chapterNumber ?: (resolvedIdx + 1)
        prefetchNextFreeChapter(detail, playingChapterNum)
    }

    private fun isShortDramaStory(story: CatalogStory): Boolean {
        if (isTikTokUrl(story.url) || isFacebookUrl(story.url)) return true
        val genre = story.genreLabel.trim()
        if (genre.startsWith("Phim ngắn", ignoreCase = true) ||
            genre.startsWith("[Phim ngắn]", ignoreCase = true) ||
            genre.startsWith("TikTok", ignoreCase = true) ||
            genre.startsWith("[TikTok]", ignoreCase = true) ||
            genre.startsWith("Facebook", ignoreCase = true) ||
            genre.startsWith("[Facebook]", ignoreCase = true)
        ) {
            return true
        }
        if (genre.startsWith("[")) return false
        return activeSource == CatalogSource.SHORT_DRAMA && isYouTubeUrl(story.url)
    }

    private fun videoStoryIdFor(title: String, url: String): String {
        return when {
            isTikTokUrl(url) ->
                "video_tiktok_${YouTubeAudioRepository.extractTikTokVideoId(url) ?: url.hashCode()}"
            isFacebookUrl(url) ->
                "video_fb_${FacebookVideoRepository.extractFacebookVideoId(url) ?: url.hashCode()}"
            else ->
                "video_${libraryManager.getStoryDir(title).name}"
        }
    }

    private fun resolveShortDramaResumeIndex(detail: RemoteStoryDetail): Int {
        val progress = prefs.getProgress(videoStoryIdFor(detail.title, detail.url)) ?: return 0
        val idx = detail.chapters.indexOfFirst { ch ->
            ch.downloadUrl.removePrefix("yt://") == progress.chapterId || ch.downloadUrl == progress.chapterId
        }
        return idx.coerceAtLeast(0)
    }

    private fun launchTikTokShortDrama(
        url: String,
        title: String,
        coverUrl: String?,
        existingStoryId: String? = null
    ) {
        val storyId = existingStoryId?.takeIf { it.isNotBlank() } ?: videoStoryIdFor(title, url)
        mediaController?.pause()
        prefs.saveProgress(storyId, url, title, 0L, 0L, sync = true)
        prefs.addOrUpdateListeningStory(
            id = storyId,
            url = url,
            title = title,
            coverUrl = coverUrl,
            sourceLabel = "TikTok",
            chapterCountText = "Xem trực tiếp",
            isVideo = true
        )
        loadOfflineLibrary()
        VideoPlayerActivity.launch(
            context = this,
            urls = listOf(url),
            titles = listOf(title),
            startIndex = 0,
            storyId = storyId,
            startPositionMs = 0L
        )
    }

    private fun launchFacebookShortDrama(
        url: String,
        title: String,
        coverUrl: String?,
        existingStoryId: String? = null
    ) {
        val storyId = existingStoryId?.takeIf { it.isNotBlank() } ?: videoStoryIdFor(title, url)
        val savedProgress = prefs.getProgress(storyId)
        val rawPosMs = savedProgress?.positionMs ?: 0L
        val savedDurMs = savedProgress?.durationMs ?: 0L
        val startPosMs = if (savedDurMs > 0L && rawPosMs >= savedDurMs - 5_000L) {
            0L
        } else {
            rawPosMs.coerceAtLeast(0L)
        }
        mediaController?.pause()
        prefs.saveProgress(storyId, url, title, startPosMs, savedDurMs, sync = true)
        prefs.addOrUpdateListeningStory(
            id = storyId,
            url = url,
            title = title,
            coverUrl = coverUrl,
            sourceLabel = "Facebook",
            chapterCountText = "Xem trực tiếp",
            isVideo = true
        )
        loadOfflineLibrary()
        VideoPlayerActivity.launch(
            context = this,
            urls = listOf(url),
            titles = listOf(title),
            startIndex = 0,
            storyId = storyId,
            startPositionMs = startPosMs
        )
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        intent.action = null
        if (sharedText.isBlank()) return
        val extractedUrl = FacebookVideoRepository.extractFirstUrl(sharedText) ?: return

        when {
            isFacebookUrl(extractedUrl) -> {
                switchCatalogSource(CatalogSource.SHORT_DRAMA)
                lifecycleScope.launch {
                    val info = withTimeoutOrNull(6_000L) {
                        runCatching { facebookRepo.resolveVideoInfo(extractedUrl) }.getOrNull()
                    }
                    val targetUrl = info?.canonicalUrl ?: extractedUrl
                    val targetTitle = info?.title ?: "Video Facebook"
                    launchFacebookShortDrama(targetUrl, targetTitle, info?.coverUrl)
                }
            }
            isTikTokUrl(extractedUrl) -> {
                switchCatalogSource(CatalogSource.SHORT_DRAMA)
                val videoId = YouTubeAudioRepository.extractTikTokVideoId(extractedUrl)
                val title = if (!videoId.isNullOrBlank()) "TikTok Video $videoId" else "Video TikTok"
                launchTikTokShortDrama(extractedUrl, title, null)
            }
            isYouTubeUrl(extractedUrl) -> {
                lastFreeSource = CatalogSource.SHORT_DRAMA
                binding.bottomNav.selectedItemId = R.id.nav_echop
                if (activeSource != CatalogSource.SHORT_DRAMA) {
                    switchCatalogSource(CatalogSource.SHORT_DRAMA)
                }
                val story = CatalogStory(
                    url = extractedUrl,
                    title = "Phim ngắn YouTube",
                    coverUrl = null,
                    isFull = true,
                    chapterCountText = "Xem trực tiếp",
                    genreLabel = "Phim ngắn"
                )
                openRemoteStoryDetail(story, isShortDrama = true)
            }
        }
    }

    private fun launchShortDramaVideo(detail: RemoteStoryDetail, startIndex: Int) {
        if (detail.chapters.isEmpty()) return
        mediaController?.pause()
        val storyId = videoStoryIdFor(detail.title, detail.url)
        val urls = detail.chapters.map { it.downloadUrl.removePrefix("yt://") }
        val titles = detail.chapters.map { ch ->
            if (detail.chapters.size > 1) "${ch.chapterNumber}. ${ch.title}" else ch.title
        }
        val safeIdx = startIndex.coerceIn(0, detail.chapters.lastIndex)
        val targetUrl = urls[safeIdx]
        val targetTitle = titles[safeIdx]
        val savedProgress = prefs.getProgress(storyId)?.takeIf { it.chapterId == targetUrl }
        val rawPosMs = savedProgress?.positionMs ?: 0L
        val savedDurMs = savedProgress?.durationMs ?: 0L
        val startPosMs = if (savedDurMs > 0L && rawPosMs >= savedDurMs - 5_000L) 0L else rawPosMs.coerceAtLeast(0L)

        prefs.saveProgress(storyId, targetUrl, targetTitle, startPosMs, savedDurMs, sync = true)
        prefs.addOrUpdateListeningStory(
            id = storyId,
            url = detail.url,
            title = detail.title,
            coverUrl = detail.coverUrl,
            sourceLabel = "Phim ngắn",
            chapterCountText = if (detail.chapters.size > 1) "${detail.chapters.size} tập" else detail.listensLabel.ifBlank { "Phim ngắn" },
            isVideo = true
        )
        loadOfflineLibrary()
        VideoPlayerActivity.launch(
            context = this,
            urls = urls,
            titles = titles,
            startIndex = safeIdx,
            storyId = storyId,
            startPositionMs = startPosMs
        )
    }

    private fun streamYouTubeChapter(detail: RemoteStoryDetail, chapterIndex: Int) {
        val safeIdx = chapterIndex.coerceIn(0, detail.chapters.lastIndex)
        val ch = detail.chapters[safeIdx]
        val storyDir = libraryManager.getStoryDir(detail.title)
        val storyId = "app_${storyDir.name}"
        activeFreeDetail = detail

        // If already downloaded locally in Nghe Offline, play offline immediately.
        val localFile = libraryManager.findDownloadedChapterFile(detail.title, ch.chapterNumber, ch.title)
        if (localFile != null) {
            val offlineStory = libraryManager.buildDownloadedAudioStory(detail.title, "YouTube")
            if (offlineStory != null) {
                val localIdx = offlineStory.chapters.indexOfFirst { it.id == localFile.absolutePath }.coerceAtLeast(0)
                val progress = prefs.getProgress(storyId)
                val resumePos = if (progress?.chapterId == localFile.absolutePath) progress?.positionMs ?: 0L else 0L
                val catalogMeta = CatalogStory(
                    url = detail.url,
                    title = detail.title,
                    coverUrl = detail.coverUrl,
                    isFull = true,
                    chapterCountText = "${detail.chapters.size} Tập",
                    genreLabel = detail.genresLabel
                )
                playStoryFromIndex(offlineStory, localIdx, resumePos, catalogMeta)
                return
            }
        }

        binding.detailLoading.visibility = View.VISIBLE
        Toast.makeText(this, "Đang mở luồng audio YouTube...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                val (directUrl, _) = youTubeRepo.resolveDirectAudioUrl(ch.downloadUrl)
                val chTitle = if (detail.chapters.size > 1) "${ch.chapterNumber}. ${ch.title}" else ch.title
                val chapter = AudioChapter(
                    id = ch.downloadUrl,
                    title = chTitle,
                    uri = Uri.parse(directUrl),
                    sizeBytes = 0L,
                    filePath = null
                )
                val streamStory = AudioStory(
                    id = storyId,
                    title = detail.title,
                    sourceLabel = "YouTube",
                    coverUri = detail.coverUrl?.let { Uri.parse(it) },
                    chapters = listOf(chapter),
                    isAppManaged = false,
                    appFolderPath = null
                )
                val progress = prefs.getProgress(storyId)
                val resumePos = if (progress?.chapterId == ch.downloadUrl) progress?.positionMs ?: 0L else 0L
                val catalogMeta = CatalogStory(
                    url = detail.url,
                    title = detail.title,
                    coverUrl = detail.coverUrl,
                    isFull = true,
                    chapterCountText = detail.listensLabel.ifBlank { "YouTube" },
                    genreLabel = detail.genresLabel
                )
                playStoryFromIndex(streamStory, 0, resumePos, catalogMeta)
            } catch (t: Throwable) {
                Toast.makeText(
                    this@MainActivity,
                    "Không mở được audio YouTube: ${t.message ?: "Lỗi mạng"}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                binding.detailLoading.visibility = View.GONE
            }
        }
    }

    private fun prefetchNextFreeChapter(detail: RemoteStoryDetail, currentChapterNumber: Int) {
        // Prefetch no longer needed (direct MP3 & YouTube stream instantly).
    }

    private fun appendCachedChapterToPlayerIfActive(detail: RemoteStoryDetail, chapter: DownloadableChapter) {
        val controller = mediaController ?: return
        val storyId = "app_${libraryManager.getStoryDir(detail.title).name}"
        if (activePlayingStory?.id != storyId) return
        val file = libraryManager.findDownloadedChapterFile(detail.title, chapter.chapterNumber, chapter.title)
            ?: return
        val mediaId = file.absolutePath
        for (i in 0 until controller.mediaItemCount) {
            if (controller.getMediaItemAt(i).mediaId == mediaId) return
        }
        val title = if (chapter.title.isNotBlank()) "${chapter.chapterNumber}. ${chapter.title}" else "Tập ${chapter.chapterNumber}"
        val extras = Bundle().apply {
            putString(OfflinePlaybackService.EXTRA_STORY_ID, storyId)
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setAlbumTitle(detail.title)
            .setArtist(detail.title)
            .setExtras(extras)
            .build()
        val item = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(metadata)
            .build()
        controller.addMediaItem(item)
    }

    private fun updateSelectionBar(count: Int) {
        if (count > 0) {
            binding.selectionActionBar.visibility = View.VISIBLE
            binding.tvSelectedCount.text = "Đã chọn $count tập"
            binding.btnDownloadSelected.text = "Tải $count tập"
        } else {
            binding.selectionActionBar.visibility = View.GONE
        }
        updateToggleSelectAllLabel()
    }

    private fun updateToggleSelectAllLabel() {
        binding.btnToggleSelectAll.text =
            if (remoteChapterAdapter.areAllUndownloadedSelected()) "Bỏ chọn" else "Chọn hết"
    }

    private fun showRangeSelectDialog() {
        val detail = currentRemoteDetail ?: return
        if (detail.chapters.isEmpty()) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(48, 24, 48, 8)
        }
        val minCh = detail.chapters.minOf { it.chapterNumber }
        val maxCh = detail.chapters.maxOf { it.chapterNumber }

        val etFrom = EditText(this).apply {
            hint = "Từ tập ($minCh)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(minCh.toString())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val dash = TextView(this).apply {
            text = "  –  "
            textSize = 18f
        }
        val etTo = EditText(this).apply {
            hint = "Đến tập ($maxCh)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(minOf(minCh + 9, maxCh).toString())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        container.addView(etFrom)
        container.addView(dash)
        container.addView(etTo)

        AlertDialog.Builder(this)
            .setTitle("Chọn khoảng tập muốn tải")
            .setMessage("Tổng cộng có từ tập $minCh đến tập $maxCh:")
            .setView(container)
            .setPositiveButton("Chọn") { _, _ ->
                val from = etFrom.text.toString().toIntOrNull() ?: minCh
                val to = etTo.text.toString().toIntOrNull() ?: maxCh
                val count = remoteChapterAdapter.selectRange(from, to)
                val msg = if (count == 0) {
                    "Các tập trong khoảng này đã được tải hết"
                } else {
                    "Đã chọn $count tập chưa tải"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun startBatchChapterDownload(
        storyTitle: String,
        coverUrl: String?,
        chapters: List<DownloadableChapter>
    ) {
        if (batchDownloadJob?.isActive == true) {
            Toast.makeText(
                this,
                "Đang có tiến trình tải truyện, hãy đợi xong hoặc bấm Dừng",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        binding.batchDownloadBar.visibility = View.VISIBLE
        binding.progressBatch.max = chapters.size.coerceAtLeast(1)
        binding.progressBatch.progress = 0
        binding.tvBatchStatus.text = "Chuẩn bị tải ${chapters.size} tập..."

        batchDownloadJob = downloader.downloadStoryChapters(
            scope = lifecycleScope,
            storyTitle = storyTitle,
            coverUrl = coverUrl,
            chapters = chapters,
            onProgress = { done, total, currentTitle ->
                binding.progressBatch.max = total.coerceAtLeast(1)
                binding.progressBatch.progress = done.coerceIn(0, total)
                binding.tvBatchStatus.text = "Đang tải ($done/$total): $currentTitle"
            },
            onChapterSaved = {
                loadOfflineLibrary()
                refreshRemoteDetailDownloadedState()
            },
            onFinished = { savedCount, skippedCount, stopReason ->
                binding.batchDownloadBar.visibility = View.GONE
                val msg = if (stopReason != null) {
                    "$stopReason (đã tải $savedCount tập)"
                } else {
                    "Hoàn tất: đã tải $savedCount tập" +
                        if (skippedCount > 0) " (bỏ qua $skippedCount tập đã có)" else ""
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                loadOfflineLibrary()
                refreshRemoteDetailDownloadedState()
            }
        )
    }

    private fun playDownloadedChapterByRemote(storyTitle: String, ch: DownloadableChapter) {
        lifecycleScope.launch {
            val scanned = withContext(Dispatchers.IO) { libraryManager.scanLibrary(prefs) }
            offlineStories = scanned
            val targetBase = libraryManager.buildChapterBaseName(ch.chapterNumber, ch.title)
                .lowercase(Locale.ROOT)
            val expectedDir = libraryManager.getStoryDir(storyTitle).absolutePath
            val story = scanned.firstOrNull {
                it.appFolderPath == expectedDir || it.title.equals(storyTitle, ignoreCase = true)
            }
            if (story == null) {
                Toast.makeText(
                    this@MainActivity,
                    "Không tìm thấy tập đã tải trong thư viện",
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            val chapterIdx = story.chapters.indexOfFirst {
                it.title.lowercase(Locale.ROOT).startsWith(targetBase)
            }.coerceAtLeast(0)
            playStoryFromIndex(story, chapterIdx, 0L)
            binding.bottomNav.selectedItemId = R.id.nav_offline
            openOfflineStoryDetail(story)
        }
    }

    private fun setupOfflineUi() {
        storyAdapter = StoryAdapter(
            prefs = prefs,
            onClick = { story -> openOfflineStoryDetail(story) },
            onDelete = { story -> confirmDeleteStory(story) }
        )
        chapterAdapter = ChapterAdapter(
            onClick = { index, _ ->
                val story = selectedOfflineStory ?: return@ChapterAdapter
                playStoryFromIndex(story, index, 0L)
            },
            onDelete = { chapter -> confirmDeleteChapter(chapter) }
        )

        binding.rvStories.layoutManager = LinearLayoutManager(this)
        binding.rvStories.adapter = storyAdapter
        binding.rvChapters.layoutManager = LinearLayoutManager(this)
        binding.rvChapters.adapter = chapterAdapter

        binding.btnOfflineBack.setOnClickListener { closeOfflineStoryDetail() }
        binding.btnAddFolder.setOnClickListener { folderPickerLauncher.launch(null) }
        binding.btnRefreshLibrary.setOnClickListener { loadOfflineLibrary() }
        binding.btnOfflineTimer.setOnClickListener { showSleepTimerDialog() }
        binding.btnEmptyPickFolder.setOnClickListener { folderPickerLauncher.launch(null) }
        binding.btnEmptyGoCatalog.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_online
        }

        binding.btnResumeStory.setOnClickListener {
            val story = selectedOfflineStory ?: return@setOnClickListener
            val progress = prefs.getProgress(story.id)
            if (progress == null) {
                playStoryFromIndex(story, 0, 0L)
            } else {
                val idx = story.chapters.indexOfFirst { it.id == progress.chapterId }.coerceAtLeast(0)
                val pos = if (idx >= 0) progress.positionMs else 0L
                playStoryFromIndex(story, idx, pos)
            }
        }
    }

    private fun loadOfflineLibrary() {
        lifecycleScope.launch {
            val scanned = withContext(Dispatchers.IO) { libraryManager.scanLibrary(prefs) }
            val listeningEntries = prefs.getListeningStories()
            val merged = mutableListOf<AudioStory>()
            val seenIds = HashSet<String>()
            val seenTitles = HashSet<Pair<Boolean, String>>()

            for (s in scanned) {
                merged.add(s)
                seenIds.add(s.id)
                seenTitles.add(false to s.title.trim().lowercase(Locale.ROOT))
            }

            for (entry in listeningEntries) {
                val entryIsVideo = entry.isVideo ||
                    isTikTokUrl(entry.url) ||
                    isFacebookUrl(entry.url) ||
                    entry.sourceLabel.equals("Phim ngắn", ignoreCase = true) ||
                    entry.sourceLabel.equals("TikTok", ignoreCase = true) ||
                    entry.sourceLabel.equals("Facebook", ignoreCase = true)
                val normTitle = entry.title.trim().lowercase(Locale.ROOT)
                if (seenIds.contains(entry.id) || seenTitles.contains(entryIsVideo to normTitle)) continue
                if (entry.url.isBlank()) continue
                seenIds.add(entry.id)
                seenTitles.add(entryIsVideo to normTitle)
                val chapterLabel = entry.chapterCountText.ifBlank {
                    if (entryIsVideo) "Xem trực tuyến" else "Nghe trực tuyến"
                }
                merged.add(
                    AudioStory(
                        id = entry.id,
                        title = entry.title,
                        sourceLabel = entry.sourceLabel,
                        coverUri = entry.coverUrl?.let { Uri.parse(it) },
                        chapters = listOf(
                            AudioChapter(
                                id = entry.url,
                                title = chapterLabel,
                                uri = Uri.parse(entry.url),
                                sizeBytes = 0L,
                                filePath = null
                            )
                        ),
                        isAppManaged = false,
                        appFolderPath = if (entryIsVideo) "video://${entry.url}" else "online://${entry.url}"
                    )
                )
            }

            val listeningUpdatedMap = listeningEntries.associateBy({ it.id }, { it.updatedAtMs })
            val sortedMerged = merged.sortedByDescending { story ->
                val pTime = prefs.getProgress(story.id)?.updatedAtMs ?: 0L
                val lTime = listeningUpdatedMap[story.id] ?: 0L
                maxOf(pTime, lTime)
            }

            offlineStories = sortedMerged
            rebuildDownloadedCounts(scanned)
            catalogAdapter.refreshBadges()
            if (currentStatus == "downloaded" && binding.storyDetailView.visibility != View.VISIBLE) {
                loadDownloadedCatalog()
            }
            storyAdapter.submitList(sortedMerged)
            restoreActivePlayingStoryIfNeeded(sortedMerged)
            val currentSelected = selectedOfflineStory
            if (currentSelected == null) {
                binding.offlineEmptyState.visibility = if (sortedMerged.isEmpty()) View.VISIBLE else View.GONE
            } else {
                val updated = sortedMerged.firstOrNull { it.id == currentSelected.id }
                if (updated == null) {
                    closeOfflineStoryDetail()
                } else {
                    openOfflineStoryDetail(updated)
                }
            }
        }
    }

    private fun openOfflineStoryDetail(story: AudioStory) {
        val videoUrl = story.appFolderPath?.takeIf { it.startsWith("video://") }?.removePrefix("video://")
        if (!videoUrl.isNullOrBlank()) {
            if (isTikTokUrl(videoUrl)) {
                launchTikTokShortDrama(
                    url = videoUrl,
                    title = story.title,
                    coverUrl = story.coverUri?.toString(),
                    existingStoryId = story.id
                )
                return
            }
            if (isFacebookUrl(videoUrl)) {
                launchFacebookShortDrama(
                    url = videoUrl,
                    title = story.title,
                    coverUrl = story.coverUri?.toString(),
                    existingStoryId = story.id
                )
                return
            }
            val catalogStory = CatalogStory(
                url = videoUrl,
                title = story.title,
                coverUrl = story.coverUri?.toString(),
                isFull = true,
                chapterCountText = story.chapters.firstOrNull()?.title.orEmpty(),
                genreLabel = story.sourceLabel
            )
            lastFreeSource = CatalogSource.SHORT_DRAMA
            binding.bottomNav.selectedItemId = R.id.nav_echop
            if (activeSource != CatalogSource.SHORT_DRAMA) {
                switchCatalogSource(CatalogSource.SHORT_DRAMA)
            }
            openRemoteStoryDetail(catalogStory, isShortDrama = true)
            return
        }
        val onlineUrl = story.appFolderPath?.takeIf { it.startsWith("online://") }?.removePrefix("online://")
        if (!onlineUrl.isNullOrBlank()) {
            val catalogStory = CatalogStory(
                url = onlineUrl,
                title = story.title,
                coverUrl = story.coverUri?.toString(),
                isFull = true,
                chapterCountText = story.chapters.firstOrNull()?.title.orEmpty(),
                genreLabel = story.sourceLabel
            )
            binding.bottomNav.selectedItemId = if (isFreeSourceUrl(onlineUrl)) R.id.nav_echop else R.id.nav_online
            openRemoteStoryDetail(catalogStory)
            return
        }
        selectedOfflineStory = story
        binding.btnOfflineBack.visibility = View.VISIBLE
        val folderKey = story.appFolderPath?.let { File(it).name } ?: story.title
        val cachedMeta = prefs.findStoryMeta(folderKey) ?: prefs.findStoryMeta(story.title)
        val displayTitle = cachedMeta?.title?.takeIf { it.isNotBlank() } ?: story.title

        binding.tvOfflineHeader.text = displayTitle
        binding.tvStoryDetailTitle.text = displayTitle
        binding.tvStoryDetailMeta.text = "${story.chapters.size} tập • ${story.sourceLabel}"

        val desc = cachedMeta?.description.orEmpty()
        if (desc.isNotBlank()) {
            binding.tvOfflineStoryDesc.visibility = View.VISIBLE
            binding.tvOfflineStoryDesc.text = desc
            binding.tvOfflineStoryDesc.setOnClickListener {
                showFullStoryIntroDialog(displayTitle, cachedMeta?.genreLabel.orEmpty(), desc)
            }
        } else {
            binding.tvOfflineStoryDesc.visibility = View.GONE
            binding.tvOfflineStoryDesc.setOnClickListener(null)
        }

        binding.offlineEmptyState.visibility = View.GONE
        binding.chapterListContainer.visibility = View.VISIBLE

        val progress = prefs.getProgress(story.id)
        binding.btnResumeStory.text = if (progress != null) "Nghe tiếp" else "Phát từ đầu"

        val currentMediaId = mediaController?.currentMediaItem?.mediaId
        chapterAdapter.submitList(story.chapters, story.isAppManaged, currentMediaId)
    }

    private fun closeOfflineStoryDetail() {
        selectedOfflineStory = null
        binding.btnOfflineBack.visibility = View.GONE
        binding.tvOfflineHeader.text = "Đang nghe & Xem"
        binding.chapterListContainer.visibility = View.GONE
        binding.offlineEmptyState.visibility = if (offlineStories.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun confirmDeleteStory(story: AudioStory) {
        val isVideoOnly = story.appFolderPath?.startsWith("video://") == true
        val isOnlineOnly = isVideoOnly || story.appFolderPath?.startsWith("online://") == true
        val msg = when {
            isVideoOnly -> "Gỡ \"${story.title}\" khỏi danh sách Đang xem?"
            isOnlineOnly -> "Gỡ \"${story.title}\" khỏi danh sách Đang nghe?"
            else -> "Xóa toàn bộ file đã tải của \"${story.title}\"?"
        }
        AlertDialog.Builder(this)
            .setTitle(
                when {
                    isVideoOnly -> "Gỡ khỏi Đang xem?"
                    isOnlineOnly -> "Gỡ khỏi Đang nghe?"
                    else -> "Xóa bộ truyện?"
                }
            )
            .setMessage(msg)
            .setPositiveButton(if (isOnlineOnly) "Gỡ" else "Xóa") { _, _ ->
                if (activePlayingStory?.id == story.id) {
                    mediaController?.let { c ->
                        c.stop()
                        c.clearMediaItems()
                    }
                    activePlayingStory = null
                    activePlayingCatalogStory = null
                    updatePlaybackUi()
                }
                lifecycleScope.launch(Dispatchers.IO) {
                    val onlineUrl = story.appFolderPath
                        ?.removePrefix("online://")
                        ?.removePrefix("video://")
                        .orEmpty()
                    prefs.removeListeningStory(story.id, onlineUrl, story.title)
                    if (!isOnlineOnly) {
                        libraryManager.deleteStory(story)
                    }
                    withContext(Dispatchers.Main) {
                        loadOfflineLibrary()
                        refreshRemoteDetailDownloadedState()
                    }
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun confirmDeleteChapter(chapter: AudioChapter) {
        AlertDialog.Builder(this)
            .setTitle("Xóa tập này?")
            .setMessage("Xóa file \"${chapter.title}\"?")
            .setPositiveButton("Xóa") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    libraryManager.deleteChapter(chapter)
                    withContext(Dispatchers.Main) {
                        loadOfflineLibrary()
                        refreshRemoteDetailDownloadedState()
                    }
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun connectMediaController() {
        val token = SessionToken(this, ComponentName(this, OfflinePlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            val controller = runCatching { future.get() }.getOrNull() ?: return@addListener
            mediaController = controller
            controller.setPlaybackSpeed(prefs.playbackSpeed)
            restoreActivePlayingStoryIfNeeded(offlineStories)
            controller.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!isPlaying) saveCurrentPlaybackProgress(sync = true)
                    updatePlaybackUi()
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (sleepAfterCurrentChapter && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                        controller.pause()
                        sleepAfterCurrentChapter = false
                        updateSleepTimerBadges()
                        Toast.makeText(
                            this@MainActivity,
                            "Hết tập — đã tạm dừng theo hẹn giờ",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    chapterAdapter.setPlayingChapterId(mediaItem?.mediaId)
                    saveCurrentPlaybackProgress(sync = true, allowZero = true)
                    updatePlaybackUi()
                    val detail = activeFreeDetail
                    val mediaId = mediaItem?.mediaId
                    if (detail != null && mediaId != null && activePlayingStory?.id == "app_${libraryManager.getStoryDir(detail.title).name}") {
                        val currentNum = detail.chapters.firstOrNull { ch ->
                            libraryManager.findDownloadedChapterFile(detail.title, ch.chapterNumber, ch.title)?.absolutePath == mediaId
                        }?.chapterNumber
                        if (currentNum != null) {
                            prefetchNextFreeChapter(detail, currentNum)
                        }
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED && !controller.hasNextMediaItem()) {
                        val detail = activeFreeDetail
                        val currentMediaId = controller.currentMediaItem?.mediaId
                        if (detail != null && currentMediaId != null && activePlayingStory?.id == "app_${libraryManager.getStoryDir(detail.title).name}") {
                            val currentIdx = detail.chapters.indexOfFirst { ch ->
                                ch.downloadUrl == currentMediaId ||
                                    libraryManager.findDownloadedChapterFile(detail.title, ch.chapterNumber, ch.title)?.absolutePath == currentMediaId
                            }
                            if (currentIdx >= 0 && currentIdx + 1 < detail.chapters.size) {
                                if (isYouTubeUrl(detail.url)) {
                                    streamYouTubeChapter(detail, currentIdx + 1)
                                } else {
                                    val nextChapter = detail.chapters[currentIdx + 1]
                                    if (libraryManager.isChapterDownloaded(detail.title, nextChapter.chapterNumber, nextChapter.title)) {
                                        playEchopCachedStory(detail, startChapterIndex = currentIdx + 1)
                                    } else {
                                        startEchopAutoDownloadAndPlay(detail, listOf(nextChapter), targetChapterId = nextChapter.id)
                                    }
                                }
                                return
                            }
                        }
                        promptMarkStoryAsReadIfNeeded()
                    }
                }
            })
            updatePlaybackUi()
        }, MoreExecutors.directExecutor())
    }

    private fun promptMarkStoryAsReadIfNeeded() {
        if (isFinishing || isDestroyed) return
        val story = activePlayingStory ?: return
        if (lastPromptedFinishedStoryId == story.id) return

        val meta = activePlayingCatalogStory
        val folderKey = story.appFolderPath?.let { File(it).name } ?: story.title
        val cachedMeta = prefs.findStoryMeta(folderKey) ?: prefs.findStoryMeta(story.title)

        val url = meta?.url ?: cachedMeta?.url.orEmpty()
        val title = meta?.title ?: cachedMeta?.title?.takeIf { it.isNotBlank() } ?: story.title
        val coverUrl = meta?.coverUrl ?: cachedMeta?.coverUrl
        val isFull = meta?.isFull ?: cachedMeta?.isFull ?: false
        val genreLabel = meta?.genreLabel ?: cachedMeta?.genreLabel ?: story.sourceLabel
        val chapterCountText = meta?.chapterCountText ?: cachedMeta?.chapterCountText
            ?: "${story.chapters.size} tập"

        if (prefs.getStoryMark(url, title) == AppPrefs.MARK_LISTENED) return
        lastPromptedFinishedStoryId = story.id

        AlertDialog.Builder(this)
            .setTitle("Đã nghe xong truyện")
            .setMessage("Bạn đã nghe xong \"$title\". Có muốn đưa vào mục Truyện đã đọc không?")
            .setPositiveButton("Đưa vào Đã đọc") { _, _ ->
                prefs.setStoryMark(
                    url = url,
                    title = title,
                    coverUrl = coverUrl,
                    isFull = isFull,
                    genreLabel = genreLabel,
                    chapterCountText = chapterCountText,
                    mark = AppPrefs.MARK_LISTENED
                )
                val isEchop = isFreeSourceUrl(url)
                prefs.removeListeningStory(story.id, url, title)
                if (isEchop) {
                    cleanupEchopCacheIfNeeded(url, title)
                }
                loadOfflineLibrary()
                updateMarkedFilterChip()
                refreshActiveCatalogAfterMarkChange()
                val msg = if (isEchop) {
                    "Đã đưa vào mục Truyện đã đọc & xóa file tạm"
                } else {
                    "Đã đưa vào mục Truyện đã đọc"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun cleanupEchopCacheIfNeeded(url: String, title: String) {
        if (!isFreeSourceUrl(url)) return
        val storyDir = libraryManager.getStoryDir(title)
        val offlineStoryId = "app_${storyDir.name}"
        val echopStoryId = "free_${url.hashCode()}"
        if (activePlayingStory?.id == offlineStoryId ||
            activePlayingStory?.id == echopStoryId ||
            activePlayingCatalogStory?.url == url
        ) {
            mediaController?.let { c ->
                c.stop()
                c.clearMediaItems()
            }
            activePlayingStory = null
            activePlayingCatalogStory = null
            updatePlaybackUi()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { if (storyDir.exists()) storyDir.deleteRecursively() }
            echopCacheManager.deleteStoryCache(title)
            withContext(Dispatchers.Main) {
                loadOfflineLibrary()
                refreshRemoteDetailDownloadedState()
            }
        }
    }

    private fun restoreActivePlayingStoryIfNeeded(scanned: List<AudioStory>) {
        if (activePlayingStory != null || scanned.isEmpty()) return
        val storyId = mediaController?.currentMediaItem?.mediaMetadata?.extras
            ?.getString(OfflinePlaybackService.EXTRA_STORY_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        activePlayingStory = scanned.firstOrNull { it.id == storyId }
    }

    private fun playStoryFromIndex(
        story: AudioStory,
        startIndex: Int,
        startPosMs: Long,
        catalogMeta: CatalogStory? = null
    ) {
        val controller = mediaController
        if (controller == null) {
            Toast.makeText(this, "Đang khởi tạo trình phát, thử lại sau 1 giây", Toast.LENGTH_SHORT).show()
            return
        }
        if (story.chapters.isEmpty()) return

        activePlayingStory = story
        activePlayingCatalogStory = catalogMeta
        lastPromptedFinishedStoryId = null
        val safeIdx = startIndex.coerceIn(0, story.chapters.lastIndex)
        val safePosMs = startPosMs.coerceAtLeast(0L)
        val extras = Bundle().apply {
            putString(OfflinePlaybackService.EXTRA_STORY_ID, story.getIdCompat())
        }
        val mediaItems = story.chapters.map { chapter ->
            val metadata = MediaMetadata.Builder()
                .setTitle(chapter.title)
                .setAlbumTitle(story.title)
                .setArtist(story.title)
                .setExtras(extras)
                .build()
            MediaItem.Builder()
                .setMediaId(chapter.id)
                .setUri(chapter.uri)
                .setMediaMetadata(metadata)
                .build()
        }

        val targetChapter = story.chapters[safeIdx]
        prefs.saveProgress(story.id, targetChapter.id, targetChapter.title, safePosMs, 0L, sync = true)
        val listeningUrl = catalogMeta?.url
            ?: activeFreeDetail?.takeIf { it.title.equals(story.title, ignoreCase = true) }?.url
            ?: prefs.findStoryMeta(story.title)?.url
            .orEmpty()
        val listeningCover = catalogMeta?.coverUrl
            ?: story.coverUri?.toString()
        val listeningCount = catalogMeta?.chapterCountText
            ?: if (story.chapters.size > 1) "${story.chapters.size} tập" else story.sourceLabel
        prefs.addOrUpdateListeningStory(
            id = story.id,
            url = listeningUrl,
            title = story.title,
            coverUrl = listeningCover,
            sourceLabel = story.sourceLabel,
            chapterCountText = listeningCount
        )
        loadOfflineLibrary()

        controller.setMediaItems(mediaItems, safeIdx, safePosMs)
        controller.setPlaybackSpeed(prefs.playbackSpeed)
        controller.prepare()
        controller.play()

        binding.miniPlayerCard.visibility = View.VISIBLE
        chapterAdapter.setPlayingChapterId(targetChapter.id)
        updatePlaybackUi()
    }

    private fun AudioStory.getIdCompat(): String = id

    private fun saveCurrentPlaybackProgress(sync: Boolean = false, allowZero: Boolean = false) {
        val controller = mediaController ?: return
        if (controller.playbackState == Player.STATE_IDLE) return
        val item = controller.currentMediaItem ?: return
        val storyId = item.mediaMetadata.extras
            ?.getString(OfflinePlaybackService.EXTRA_STORY_ID)
            ?.takeIf { it.isNotBlank() }
            ?: activePlayingStory?.id
            ?: return
        val mediaId = item.mediaId
        if (mediaId.isBlank()) return
        val chapterTitle = item.mediaMetadata.title?.toString() ?: ""
        val pos = controller.currentPosition.coerceAtLeast(0L)
        val dur = controller.duration.coerceAtLeast(0L)
        if (allowZero || pos > 0L) {
            prefs.saveProgress(storyId, mediaId, chapterTitle, pos, dur, sync)
        }
    }

    private fun setupMiniPlayer() {
        binding.miniPlayerCard.setOnClickListener { showFullPlayerDialog() }
        binding.btnMiniPlayPause.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.isPlaying) c.pause() else c.play()
        }
        binding.btnMiniNext.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.hasNextMediaItem()) c.seekToNextMediaItem()
        }
    }

    private fun showFullPlayerDialog() {
        val controller = mediaController ?: return
        val dialog = BottomSheetDialog(this)
        val pb = DialogFullPlayerBinding.inflate(layoutInflater)
        dialog.setContentView(pb.root)
        fullPlayerDialog = dialog
        fullPlayerBinding = pb

        pb.btnClosePlayer.setOnClickListener { dialog.dismiss() }
        pb.btnPlayerPlayPause.setOnClickListener {
            if (controller.isPlaying) controller.pause() else controller.play()
        }
        pb.btnPlayerPrev.setOnClickListener {
            if (controller.hasPreviousMediaItem()) controller.seekToPreviousMediaItem()
        }
        pb.btnPlayerNext.setOnClickListener {
            if (controller.hasNextMediaItem()) controller.seekToNextMediaItem()
        }
        pb.btnPlayerReplay15.setOnClickListener {
            val target = (controller.currentPosition - 15_000L).coerceAtLeast(0L)
            controller.seekTo(target)
        }
        pb.btnPlayerForward15.setOnClickListener {
            val dur = controller.duration
            val target = if (dur > 0L) {
                (controller.currentPosition + 15_000L).coerceAtMost(dur)
            } else {
                controller.currentPosition + 15_000L
            }
            controller.seekTo(target)
        }

        pb.seekPlayer.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = controller.duration.coerceAtLeast(0L)
                    val target = (progress.toLong() * dur) / 1000L
                    pb.tvPlayerElapsed.text = formatDuration(target)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
                val dur = controller.duration.coerceAtLeast(0L)
                val target = ((seekBar?.progress ?: 0).toLong() * dur) / 1000L
                controller.seekTo(target)
            }
        })

        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val currentSpeed = prefs.playbackSpeed
        pb.chipGroupSpeed.removeAllViews()
        for (spd in speeds) {
            val chip = Chip(this).apply {
                text = "${spd}x"
                isCheckable = true
                isChecked = kotlin.math.abs(currentSpeed - spd) < 0.02f
                setOnClickListener {
                    prefs.playbackSpeed = spd
                    controller.setPlaybackSpeed(spd)
                }
            }
            pb.chipGroupSpeed.addView(chip)
        }

        pb.btnPlayerTimer.setOnClickListener { showSleepTimerDialog() }
        dialog.setOnDismissListener {
            fullPlayerDialog = null
            fullPlayerBinding = null
        }

        updatePlaybackUi()
        dialog.show()
    }

    private fun updatePlaybackUi() {
        val controller = mediaController
        val item = controller?.currentMediaItem
        if (controller == null || item == null) {
            binding.miniPlayerCard.visibility = View.GONE
            return
        }

        binding.miniPlayerCard.visibility = View.VISIBLE
        val chapterTitle = item.mediaMetadata.title?.toString() ?: "Audio"
        val storyTitle = item.mediaMetadata.albumTitle?.toString()
            ?: activePlayingStory?.title
            ?: "Truyện Offline"
        val pos = controller.currentPosition.coerceAtLeast(0L)
        val dur = controller.duration.coerceAtLeast(0L)

        binding.tvMiniChapter.text = chapterTitle
        binding.tvMiniStory.text = storyTitle
        binding.tvMiniTime.text = formatDuration(pos)
        binding.btnMiniPlayPause.setImageResource(
            if (controller.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )

        fullPlayerBinding?.let { pb ->
            pb.tvPlayerStory.text = storyTitle
            pb.tvPlayerChapter.text = chapterTitle
            pb.tvPlayerDuration.text = formatDuration(dur)
            pb.btnPlayerPlayPause.setImageResource(
                if (controller.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
            if (!isSeeking) {
                pb.tvPlayerElapsed.text = formatDuration(pos)
                pb.seekPlayer.max = 1000
                pb.seekPlayer.progress = if (dur > 0L) {
                    ((1000L * pos) / dur).toInt().coerceIn(0, 1000)
                } else {
                    0
                }
            }
            pb.btnPlayerTimer.text = "Hẹn giờ tắt: ${sleepTimerLabel()}"
        }
    }

    private fun showSleepTimerDialog() {
        val options = arrayOf(
            "Tắt hẹn giờ",
            "15 phút",
            "30 phút",
            "45 phút",
            "60 phút",
            "Hết tập hiện tại"
        )
        AlertDialog.Builder(this)
            .setTitle("Hẹn giờ tắt")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> cancelSleepTimer()
                    1 -> startMinuteTimer(15)
                    2 -> startMinuteTimer(30)
                    3 -> startMinuteTimer(45)
                    4 -> startMinuteTimer(60)
                    5 -> {
                        sleepTimerEndMs = 0L
                        sleepAfterCurrentChapter = true
                        Toast.makeText(
                            this,
                            "Sẽ tự dừng khi hết tập hiện tại",
                            Toast.LENGTH_SHORT
                        ).show()
                        updateSleepTimerBadges()
                    }
                }
            }
            .show()
    }

    private fun startMinuteTimer(minutes: Int) {
        sleepAfterCurrentChapter = false
        sleepTimerEndMs = System.currentTimeMillis() + minutes * 60_000L
        Toast.makeText(this, "Đã hẹn giờ tắt sau $minutes phút", Toast.LENGTH_SHORT).show()
        updateSleepTimerBadges()
    }

    private fun cancelSleepTimer() {
        sleepTimerEndMs = 0L
        sleepAfterCurrentChapter = false
        updateSleepTimerBadges()
    }

    private fun updateSleepTimerTick() {
        if (sleepTimerEndMs > 0L) {
            val remaining = sleepTimerEndMs - System.currentTimeMillis()
            if (remaining <= 0L) {
                sleepTimerEndMs = 0L
                mediaController?.pause()
                Toast.makeText(this, "Hết giờ hẹn — đã dừng phát truyện", Toast.LENGTH_LONG).show()
            }
        }
        updateSleepTimerBadges()
    }

    private fun sleepTimerLabel(): String {
        if (sleepAfterCurrentChapter) return "Hết tập này"
        if (sleepTimerEndMs <= 0L) return "Đang tắt"
        val remSec = ((sleepTimerEndMs - System.currentTimeMillis()).coerceAtLeast(0L) / 1000L).toInt()
        return String.format("%02d:%02d", remSec / 60, remSec % 60)
    }

    private fun updateSleepTimerBadges() {
        val label = sleepTimerLabel()
        binding.tvSettingsTimerStatus.text = "Trạng thái: $label"
        fullPlayerBinding?.btnPlayerTimer?.text = "Hẹn giờ tắt: $label"
    }

    private fun checkAppUpdate(silent: Boolean) {
        if (!silent) {
            binding.tvSettingsUpdateStatus.text = "Đang kiểm tra bản cập nhật..."
        }
        lifecycleScope.launch {
            val info = runCatching { appUpdater.checkForUpdate() }.getOrNull()
            if (info != null) {
                binding.tvSettingsUpdateStatus.text = "Có bản mới: v${info.versionName} (hiện tại v${BuildConfig.VERSION_NAME.substringBefore('-')})"
                showUpdateDialog(info)
            } else if (!silent) {
                binding.tvSettingsUpdateStatus.text = "Bạn đang dùng bản mới nhất (v${BuildConfig.VERSION_NAME.substringBefore('-')})"
                Toast.makeText(this@MainActivity, "Bạn đang dùng bản mới nhất!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        val notes = info.releaseNotes.ifBlank { "Cải thiện hiệu năng và sửa lỗi." }
        AlertDialog.Builder(this)
            .setTitle("Có bản cập nhật mới v${info.versionName}")
            .setMessage(notes)
            .setPositiveButton("Cập nhật ngay") { _, _ ->
                binding.batchDownloadBar.visibility = View.VISIBLE
                binding.progressBatch.max = 100
                binding.progressBatch.progress = 0
                binding.tvBatchStatus.text = "Đang tải bản cập nhật v${info.versionName}..."
                lifecycleScope.launch {
                    try {
                        val apkFile = appUpdater.downloadApk(info.apkDownloadUrl) { pct ->
                            binding.progressBatch.progress = pct
                            binding.tvBatchStatus.text = "Đang tải cập nhật v${info.versionName}: $pct%"
                        }
                        binding.batchDownloadBar.visibility = View.GONE
                        appUpdater.installApk(this@MainActivity, apkFile)
                    } catch (t: Throwable) {
                        binding.batchDownloadBar.visibility = View.GONE
                        Toast.makeText(
                            this@MainActivity,
                            "Lỗi tải cập nhật: ${t.message ?: "Không xác định"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun refreshDeviceStats(sendHeartbeat: Boolean, showToast: Boolean = false) {
        if (BuildConfig.TELEMETRY_URL.isBlank()) {
            binding.tvSettingsDevicesSummary.text = "Chưa cấu hình liên kết thống kê thiết bị."
            binding.tvSettingsDevicesList.visibility = View.GONE
            return
        }
        lifecycleScope.launch {
            val stats = runCatching {
                if (sendHeartbeat) deviceTelemetry.sendHeartbeatAndFetchStats()
                else deviceTelemetry.fetchStatsOnly()
            }.getOrNull()
            if (stats != null) {
                binding.tvSettingsDevicesSummary.text =
                    "Đang hoạt động (3 ngày qua): ${stats.activeCount} máy\nTổng máy từng cài: ${stats.totalCount} máy"
                binding.tvSettingsDevicesList.visibility = View.GONE
                if (showToast) {
                    Toast.makeText(this@MainActivity, "Đã cập nhật số thiết bị", Toast.LENGTH_SHORT).show()
                }
            } else if (showToast) {
                Toast.makeText(this@MainActivity, "Không tải được thống kê thiết bị", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupSettingsUi() {
        val ver = BuildConfig.VERSION_NAME.substringBefore('-')
        binding.tvSettingsUpdateStatus.text = "Phiên bản hiện tại: v$ver"
        binding.tvVersionInfo.text = "Truyện Audio v$ver • github.com/${BuildConfig.GITHUB_REPO}"
        binding.btnRefreshDevices.setOnClickListener { refreshDeviceStats(sendHeartbeat = true, showToast = true) }
        binding.btnCheckUpdate.setOnClickListener { checkAppUpdate(silent = false) }
        binding.btnSettingsTimer.setOnClickListener { showSleepTimerDialog() }
        binding.btnSettingsAddFolder.setOnClickListener { folderPickerLauncher.launch(null) }
        refreshSettingsSummary()
        refreshSettingsFolders()
    }

    private fun refreshSettingsSummary() {
        val rootPath = libraryManager.getAppDownloadRoot().absolutePath
        binding.tvAppDownloadPath.text = "Thư mục tải trong app:\n$rootPath"
        updateAuthStatusUi()
        updateSleepTimerBadges()
    }

    private fun refreshSettingsFolders() {
        binding.layoutSafFolders.removeAllViews()
        val extraFolderUris = prefs.extraFolderUris
        if (extraFolderUris.isEmpty()) {
            val tv = TextView(this).apply {
                text = "Chưa thêm thư mục ngoài nào."
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                textSize = 12f
            }
            binding.layoutSafFolders.addView(tv)
            return
        }

        for (uriStr in extraFolderUris) {
            val docName = runCatching {
                DocumentFile.fromTreeUri(this, Uri.parse(uriStr))?.name
            }.getOrNull() ?: uriStr

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 6, 0, 6)
            }
            val label = TextView(this).apply {
                text = "• $docName"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            val removeBtn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "Gỡ"
                textSize = 11f
                setOnClickListener {
                    prefs.removeExtraFolderUri(uriStr)
                    refreshSettingsFolders()
                    loadOfflineLibrary()
                }
            }
            row.addView(label)
            row.addView(removeBtn)
            binding.layoutSafFolders.addView(row)
        }
    }
}
