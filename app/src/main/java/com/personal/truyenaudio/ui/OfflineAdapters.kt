package com.personal.truyenaudio.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.personal.truyenaudio.R
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.databinding.ItemChapterBinding
import com.personal.truyenaudio.databinding.ItemStoryBinding
import com.personal.truyenaudio.offline.AudioChapter
import com.personal.truyenaudio.offline.AudioStory
import com.personal.truyenaudio.offline.OfflineLibraryManager

fun formatDuration(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val hours = totalSec / 3600
    val minutes = (totalSec % 3600) / 60
    val seconds = totalSec % 60
    return if (hours > 0) {
        String.format("%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format("%02d:%02d", minutes, seconds)
    }
}

class StoryAdapter(
    private val prefs: AppPrefs,
    private val onClick: (AudioStory) -> Unit,
    private val onDelete: (AudioStory) -> Unit
) : RecyclerView.Adapter<StoryAdapter.VH>() {

    private var items: List<AudioStory> = emptyList()

    fun submitList(newItems: List<AudioStory>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemStoryBinding.inflate(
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

    inner class VH(private val b: ItemStoryBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(story: AudioStory) {
            val isVideo = story.appFolderPath?.startsWith("video://") == true
            val isOnlineOnly = story.appFolderPath?.startsWith("online://") == true

            b.tvStoryTitle.text = story.title
            b.tvStoryMeta.text = if (isVideo || isOnlineOnly) {
                val countLabel = story.chapters.firstOrNull()?.title?.takeIf {
                    it.isNotBlank() && !it.equals(story.sourceLabel, ignoreCase = true)
                }
                if (countLabel != null) {
                    "$countLabel • ${story.sourceLabel}"
                } else {
                    story.sourceLabel
                }
            } else {
                "${story.chapters.size} tập • ${story.sourceLabel}"
            }

            if (story.coverUri != null) {
                b.ivStoryCover.setPadding(0, 0, 0, 0)
                b.ivStoryCover.imageTintList = null
                b.ivStoryCover.load(story.coverUri) {
                    crossfade(true)
                    placeholder(R.drawable.bg_poster_placeholder)
                    error(R.drawable.bg_poster_placeholder)
                }
            } else {
                val pad = (12 * b.root.resources.displayMetrics.density).toInt()
                b.ivStoryCover.setPadding(pad, pad, pad, pad)
                b.ivStoryCover.setImageResource(R.drawable.ic_book_audio)
                b.ivStoryCover.imageTintList = ContextCompat.getColorStateList(
                    b.root.context,
                    R.color.accent_crimson_light
                )
            }

            val progress = prefs.getProgress(story.id)
            if (progress != null && progress.chapterTitle.isNotBlank()) {
                b.tvStoryResume.visibility = View.VISIBLE
                b.tvStoryResume.text = if (isVideo) {
                    val timePart = if (progress.positionMs > 0L) " (${formatDuration(progress.positionMs)})" else ""
                    "Xem dở: ${progress.chapterTitle}$timePart"
                } else {
                    "Nghe dở: ${progress.chapterTitle} (${formatDuration(progress.positionMs)})"
                }
            } else {
                b.tvStoryResume.visibility = View.GONE
            }

            val canDelete = story.isAppManaged || isOnlineOnly || isVideo
            b.btnDeleteStory.visibility = if (canDelete) View.VISIBLE else View.GONE
            b.btnDeleteStory.setOnClickListener { onDelete(story) }
            b.root.setOnClickListener { onClick(story) }
        }
    }
}

class ChapterAdapter(
    private val onClick: (Int, AudioChapter) -> Unit,
    private val onDelete: (AudioChapter) -> Unit
) : RecyclerView.Adapter<ChapterAdapter.VH>() {

    private var items: List<AudioChapter> = emptyList()
    private var isAppManaged: Boolean = false
    private var playingChapterId: String? = null

    fun submitList(
        newItems: List<AudioChapter>,
        appManaged: Boolean,
        currentChapterId: String?
    ) {
        items = newItems
        isAppManaged = appManaged
        playingChapterId = currentChapterId
        notifyDataSetChanged()
    }

    fun setPlayingChapterId(id: String?) {
        if (playingChapterId != id) {
            playingChapterId = id
            notifyDataSetChanged()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemChapterBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(position, items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class VH(private val b: ItemChapterBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(index: Int, chapter: AudioChapter) {
            val ctx = b.root.context
            val isCurrent = chapter.id == playingChapterId
            b.chapterItemCard.setBackgroundResource(
                if (isCurrent) R.drawable.bg_card_active else R.drawable.bg_card
            )
            b.tvChapterIndex.text = (index + 1).toString()
            b.tvChapterIndex.setBackgroundResource(
                if (isCurrent) R.drawable.bg_crimson_pill else R.drawable.bg_surface_alt_rounded
            )
            b.tvChapterIndex.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isCurrent) R.color.on_accent else R.color.text_secondary
                )
            )
            b.tvChapterTitle.text = chapter.title
            b.tvChapterTitle.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isCurrent) R.color.accent_crimson_light else R.color.text_primary
                )
            )

            val sizeText = OfflineLibraryManager.formatSize(chapter.sizeBytes)
            b.tvChapterMeta.text = when {
                isCurrent && sizeText.isNotBlank() -> "Đang phát • $sizeText"
                isCurrent -> "Đang phát"
                sizeText.isNotBlank() -> sizeText
                else -> "Audio"
            }

            b.btnDeleteChapter.visibility = if (isAppManaged) View.VISIBLE else View.GONE
            b.btnDeleteChapter.setOnClickListener { onDelete(chapter) }
            b.root.setOnClickListener { onClick(index, chapter) }
        }
    }
}
