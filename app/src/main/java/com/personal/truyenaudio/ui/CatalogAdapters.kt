package com.personal.truyenaudio.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.personal.truyenaudio.R
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.data.StoryProgress
import com.personal.truyenaudio.databinding.ItemCatalogStoryBinding
import com.personal.truyenaudio.databinding.ItemRemoteChapterBinding
import com.personal.truyenaudio.download.DownloadableChapter
import com.personal.truyenaudio.network.CatalogStory

class CatalogStoryAdapter(
    private val downloadedCountProvider: (CatalogStory) -> Int,
    private val markProvider: (CatalogStory) -> String,
    private val onMenuClick: (CatalogStory) -> Unit,
    private val onClick: (CatalogStory) -> Unit
) : RecyclerView.Adapter<CatalogStoryAdapter.VH>() {

    private var items: List<CatalogStory> = emptyList()

    fun submitList(newItems: List<CatalogStory>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun refreshBadges() {
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemCatalogStoryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class VH(private val b: ItemCatalogStoryBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(story: CatalogStory) {
            b.tvCatalogTitle.text = story.title
            if (story.coverUrl != null) {
                b.ivCatalogCover.load(story.coverUrl) {
                    crossfade(true)
                    placeholder(R.drawable.ic_book_audio)
                    error(R.drawable.ic_book_audio)
                }
            } else {
                b.ivCatalogCover.setImageResource(R.drawable.ic_book_audio)
            }

            if (story.isFull) {
                b.tvCatalogStatusBadge.text = "FULL"
                b.tvCatalogStatusBadge.setBackgroundColor(
                    ContextCompat.getColor(b.root.context, R.color.accent_emerald)
                )
            } else {
                b.tvCatalogStatusBadge.text = "ĐANG RA"
                b.tvCatalogStatusBadge.setBackgroundColor(
                    ContextCompat.getColor(b.root.context, R.color.accent_amber)
                )
            }

            val metaParts = listOfNotNull(
                story.genreLabel.takeIf { it.isNotBlank() },
                story.chapterCountText.takeIf { it.isNotBlank() }
            )
            b.tvCatalogMeta.text = metaParts.joinToString(" • ")

            val dlCount = downloadedCountProvider(story)
            if (dlCount > 0) {
                b.tvCatalogDownloadedBadge.visibility = View.VISIBLE
                b.tvCatalogDownloadedBadge.text = "Đã tải $dlCount tập"
            } else {
                b.tvCatalogDownloadedBadge.visibility = View.GONE
            }

            when (markProvider(story)) {
                AppPrefs.MARK_LISTENED -> {
                    b.tvCatalogMarkBadge.visibility = View.VISIBLE
                    b.tvCatalogMarkBadge.text = "ĐÃ NGHE"
                    b.tvCatalogMarkBadge.setBackgroundColor(
                        ContextCompat.getColor(b.root.context, R.color.accent_purple)
                    )
                }
                AppPrefs.MARK_IGNORED -> {
                    b.tvCatalogMarkBadge.visibility = View.VISIBLE
                    b.tvCatalogMarkBadge.text = "KHÔNG NGHE"
                    b.tvCatalogMarkBadge.setBackgroundColor(
                        ContextCompat.getColor(b.root.context, R.color.accent_red)
                    )
                }
                else -> {
                    b.tvCatalogMarkBadge.visibility = View.GONE
                }
            }

            b.btnCatalogStoryMenu.setOnClickListener { onMenuClick(story) }
            b.root.setOnLongClickListener {
                onMenuClick(story)
                true
            }
            b.root.setOnClickListener { onClick(story) }
        }
    }
}

class RemoteChapterAdapter(
    private val onSelectionChanged: (Int) -> Unit,
    private val onQuickDownload: (DownloadableChapter) -> Unit,
    private val onPlayDownloaded: (DownloadableChapter) -> Unit
) : RecyclerView.Adapter<RemoteChapterAdapter.VH>() {

    private var items: List<DownloadableChapter> = emptyList()
    private var downloadedIds: Set<Long> = emptySet()
    private val selectedIds = LinkedHashSet<Long>()
    private var watchMode: Boolean = false
    private var watchProgress: StoryProgress? = null
    private var activeChapterId: Long? = null
    private var activePositionMs: Long = 0L

    fun submitChapters(
        chapters: List<DownloadableChapter>,
        downloaded: Set<Long>,
        watchMode: Boolean = false,
        watchProgress: StoryProgress? = null,
        activeAudioChapterId: Long? = null,
        activeAudioPosMs: Long = 0L
    ) {
        items = chapters
        this.watchMode = watchMode
        this.watchProgress = watchProgress
        this.activeChapterId = activeAudioChapterId
        this.activePositionMs = activeAudioPosMs
        if (watchMode) {
            downloadedIds = emptySet()
            selectedIds.clear()
        } else {
            downloadedIds = downloaded
            selectedIds.removeAll(downloaded)
        }
        notifyDataSetChanged()
        onSelectionChanged(selectedIds.size)
    }

    fun updateWatchProgress(progress: StoryProgress?) {
        watchProgress = progress
        if (watchMode) {
            notifyDataSetChanged()
        }
    }

    fun updateDownloadedIds(downloaded: Set<Long>) {
        downloadedIds = downloaded
        selectedIds.removeAll(downloaded)
        notifyDataSetChanged()
        onSelectionChanged(selectedIds.size)
    }

    fun updateListeningState(downloaded: Set<Long>, activeAudioChapterId: Long?, activeAudioPosMs: Long) {
        downloadedIds = downloaded
        selectedIds.removeAll(downloaded)
        activeChapterId = activeAudioChapterId
        activePositionMs = activeAudioPosMs
        notifyDataSetChanged()
        onSelectionChanged(selectedIds.size)
    }

    fun getSelectedChapters(): List<DownloadableChapter> =
        items.filter { selectedIds.contains(it.id) }

    fun getUndownloadedCount(): Int =
        items.count { !downloadedIds.contains(it.id) }

    fun areAllUndownloadedSelected(): Boolean {
        val undownloaded = items.filter { !downloadedIds.contains(it.id) }
        return undownloaded.isNotEmpty() && undownloaded.all { selectedIds.contains(it.id) }
    }

    fun toggleSelectAllUndownloaded() {
        if (areAllUndownloadedSelected()) {
            selectedIds.clear()
        } else {
            selectedIds.clear()
            items.filter { !downloadedIds.contains(it.id) }.forEach {
                selectedIds.add(it.id)
            }
        }
        notifyDataSetChanged()
        onSelectionChanged(selectedIds.size)
    }

    fun selectRange(fromChapterNum: Int, toChapterNum: Int): Int {
        val lo = minOf(fromChapterNum, toChapterNum)
        val hi = maxOf(fromChapterNum, toChapterNum)
        selectedIds.clear()
        for (ch in items) {
            if (ch.chapterNumber in lo..hi && !downloadedIds.contains(ch.id)) {
                selectedIds.add(ch.id)
            }
        }
        notifyDataSetChanged()
        onSelectionChanged(selectedIds.size)
        return selectedIds.size
    }

    fun clearSelection() {
        selectedIds.clear()
        notifyDataSetChanged()
        onSelectionChanged(0)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemRemoteChapterBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class VH(private val b: ItemRemoteChapterBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(ch: DownloadableChapter) {
            b.tvRemoteChapterTitle.text = "${ch.chapterNumber}. ${ch.title}"
            if (watchMode) {
                b.cbChapterSelect.setOnCheckedChangeListener(null)
                b.cbChapterSelect.isChecked = false
                b.cbChapterSelect.visibility = View.GONE
                b.btnDownloadOne.visibility = View.GONE
                b.btnDownloadOne.setOnClickListener(null)
                b.btnPlayDownloaded.visibility = View.VISIBLE

                val cleanUrl = ch.downloadUrl.removePrefix("yt://")
                val isCurrentWatched = watchProgress?.let { p ->
                    p.chapterId == cleanUrl || p.chapterId == ch.downloadUrl
                } == true

                if (isCurrentWatched) {
                    val posMs = watchProgress?.positionMs ?: 0L
                    val timePart = if (posMs > 0L) " (${formatDuration(posMs)})" else ""
                    b.tvRemoteChapterState.text = "Đang xem dở$timePart"
                    b.tvRemoteChapterState.setTextColor(
                        ContextCompat.getColor(b.root.context, R.color.accent_purple_light)
                    )
                    b.btnPlayDownloaded.text = "Xem tiếp"
                } else {
                    b.tvRemoteChapterState.text = "Xem trực tuyến"
                    b.tvRemoteChapterState.setTextColor(
                        ContextCompat.getColor(b.root.context, R.color.accent_emerald)
                    )
                    b.btnPlayDownloaded.text = "Xem"
                }

                b.root.setOnClickListener { onPlayDownloaded(ch) }
                b.btnPlayDownloaded.setOnClickListener { onPlayDownloaded(ch) }
                return
            }

            b.cbChapterSelect.visibility = View.VISIBLE
            b.btnPlayDownloaded.visibility = View.VISIBLE
            val isDownloaded = downloadedIds.contains(ch.id)
            val isActive = activeChapterId == ch.id
            val timePart = if (isActive && activePositionMs > 0L) " (${formatDuration(activePositionMs)})" else ""
            if (isDownloaded) {
                b.btnDownloadOne.visibility = View.GONE
                b.tvRemoteChapterState.text = if (isActive) "Đã tải • Đang nghe dở$timePart" else "Đã tải về máy"
                b.tvRemoteChapterState.setTextColor(
                    ContextCompat.getColor(
                        b.root.context,
                        if (isActive) R.color.accent_purple_light else R.color.accent_emerald
                    )
                )
            } else {
                b.btnDownloadOne.visibility = View.VISIBLE
                b.tvRemoteChapterState.text = if (isActive) "Đang nghe dở$timePart" else "Nghe trực tuyến"
                b.tvRemoteChapterState.setTextColor(
                    ContextCompat.getColor(
                        b.root.context,
                        if (isActive) R.color.accent_purple_light else R.color.text_muted
                    )
                )
            }
            b.btnPlayDownloaded.text = if (isActive) "Nghe tiếp" else "Nghe"

            b.cbChapterSelect.setOnCheckedChangeListener(null)
            b.cbChapterSelect.isChecked = selectedIds.contains(ch.id)
            b.cbChapterSelect.isEnabled = !isDownloaded
            b.cbChapterSelect.setOnCheckedChangeListener { _, checked ->
                if (checked) selectedIds.add(ch.id) else selectedIds.remove(ch.id)
                onSelectionChanged(selectedIds.size)
            }

            b.root.setOnClickListener { onPlayDownloaded(ch) }
            b.btnDownloadOne.setOnClickListener { onQuickDownload(ch) }
            b.btnPlayDownloaded.setOnClickListener { onPlayDownloaded(ch) }
        }
    }
}
