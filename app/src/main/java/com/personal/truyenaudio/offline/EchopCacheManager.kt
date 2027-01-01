package com.personal.truyenaudio.offline

import android.content.Context
import android.net.Uri
import com.personal.truyenaudio.network.RemoteStoryDetail
import java.io.File
import java.util.Locale

/**
 * Manages temporary audio cache strictly for https://echop.site/.
 * Stored under context.cacheDir/echop_cache so these files NEVER appear
 * inside the user's "Nghe Offline" library (Music/TruyenOffline).
 */
class EchopCacheManager(private val context: Context) {

    private val audioExtensions = setOf("mp3", "m4a", "aac", "ogg", "wav", "flac", "opus", "webm")

    fun getCacheRoot(): File =
        File(context.cacheDir, "echop_cache").apply {
            if (!exists()) mkdirs()
        }

    fun getStoryCacheDir(storyTitle: String): File {
        val raw = storyTitle.ifBlank { "echop_story" }
        val safeStory = sanitizeName(raw, "echop_story")
        return File(getCacheRoot(), safeStory)
    }

    fun buildChapterBaseName(chapterNumber: Int, chapterTitle: String): String {
        val fallback = if (chapterNumber > 0) "Tập $chapterNumber" else "Audio"
        val raw = chapterTitle.ifBlank { fallback }
        val cleanTitle = sanitizeName(raw, fallback)
        return if (chapterNumber > 0) {
            String.format("%03d - %s", chapterNumber, cleanTitle)
        } else {
            cleanTitle
        }
    }

    fun findCachedChapterFile(
        storyTitle: String,
        chapterNumber: Int,
        chapterTitle: String
    ): File? {
        val dir = getStoryCacheDir(storyTitle)
        if (!dir.exists() || !dir.isDirectory) return null
        val prefix = buildChapterBaseName(chapterNumber, chapterTitle).lowercase(Locale.ROOT)
        val files = dir.listFiles() ?: return null
        return files.firstOrNull { file ->
            file.isFile &&
                !file.name.startsWith(".tmp_") &&
                isAudioFile(file.name) &&
                file.length() > 0L &&
                file.name.lowercase(Locale.ROOT).startsWith(prefix)
        }
    }

    fun isChapterCached(storyTitle: String, chapterNumber: Int, chapterTitle: String): Boolean =
        findCachedChapterFile(storyTitle, chapterNumber, chapterTitle) != null

    fun getExactChapterCacheFile(
        storyTitle: String,
        chapterNumber: Int,
        chapterTitle: String,
        ext: String
    ): File {
        val dir = getStoryCacheDir(storyTitle).apply {
            if (!exists()) mkdirs()
        }
        val cleanExt = ext.trimStart('.').ifBlank { "mp3" }
        val base = buildChapterBaseName(chapterNumber, chapterTitle)
        return File(dir, "$base.$cleanExt")
    }

    fun buildCachedAudioStory(
        detail: RemoteStoryDetail,
        sourceLabel: String = "Nguồn Free"
    ): AudioStory? {
        val cachedChapters = detail.chapters.mapNotNull { ch ->
            val file = findCachedChapterFile(detail.title, ch.chapterNumber, ch.title)
                ?: return@mapNotNull null
            AudioChapter(
                id = file.absolutePath,
                title = if (ch.title.isNotBlank()) "${ch.chapterNumber}. ${ch.title}" else "Tập ${ch.chapterNumber}",
                uri = Uri.fromFile(file),
                sizeBytes = file.length(),
                filePath = file.absolutePath
            )
        }
        if (cachedChapters.isEmpty()) return null
        return AudioStory(
            id = "free_${detail.url.hashCode()}",
            title = detail.title,
            sourceLabel = sourceLabel,
            coverUri = null,
            chapters = cachedChapters,
            isAppManaged = false,
            appFolderPath = null
        )
    }

    fun deleteStoryCache(storyTitle: String): Boolean {
        val dir = getStoryCacheDir(storyTitle)
        if (!dir.exists()) return false
        return runCatching { dir.deleteRecursively() }.getOrDefault(false)
    }

    private fun isAudioFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return audioExtensions.contains(ext)
    }

    private fun sanitizeName(raw: String, fallback: String): String {
        val cleaned = Regex("\\s+")
            .replace(Regex("[\\\\/:*?\"<>|]").replace(raw, "_"), " ")
            .trim()
            .take(80)
        return cleaned.ifBlank { fallback }
    }
}
