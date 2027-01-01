package com.personal.truyenaudio.offline

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import com.personal.truyenaudio.data.AppPrefs
import java.io.File
import java.util.Locale

data class AudioChapter(
    val id: String,
    val title: String,
    val uri: Uri,
    val sizeBytes: Long,
    val filePath: String? = null
)

data class AudioStory(
    val id: String,
    val title: String,
    val sourceLabel: String,
    val coverUri: Uri?,
    val chapters: List<AudioChapter>,
    val isAppManaged: Boolean,
    val appFolderPath: String? = null
)

object NaturalSortComparator : Comparator<String> {
    private val chunkRegex = Regex("(\\d+|\\D+)")

    override fun compare(a: String, b: String): Int {
        val partsA = chunkRegex.findAll(a.lowercase(Locale.ROOT)).map { it.value }.toList()
        val partsB = chunkRegex.findAll(b.lowercase(Locale.ROOT)).map { it.value }.toList()
        val count = minOf(partsA.size, partsB.size)
        for (i in 0 until count) {
            val pA = partsA[i]
            val pB = partsB[i]
            val numA = pA.toBigIntegerOrNull()
            val numB = pB.toBigIntegerOrNull()
            val cmp = if (numA != null && numB != null) {
                numA.compareTo(numB)
            } else {
                pA.compareTo(pB)
            }
            if (cmp != 0) return cmp
        }
        return partsA.size.compareTo(partsB.size)
    }
}

class OfflineLibraryManager(private val context: Context) {

    private val audioExtensions = setOf("mp3", "m4a", "aac", "ogg", "wav", "flac", "opus", "webm")
    private val imageNames = setOf(
        "cover.jpg", "cover.jpeg", "cover.png", "cover.webp",
        "folder.jpg", "folder.png", "folder.webp"
    )

    fun getAppDownloadRoot(): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
        return File(base, "TruyenOffline").apply {
            if (!exists()) mkdirs()
        }
    }

    fun getStoryDir(storyTitle: String): File {
        val raw = storyTitle.ifBlank { "Đã tải về" }
        val safeStory = sanitizeName(raw, "Đã tải về")
        return File(getAppDownloadRoot(), safeStory)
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

    fun findDownloadedChapterFile(
        storyTitle: String,
        chapterNumber: Int,
        chapterTitle: String
    ): File? {
        val dir = getStoryDir(storyTitle)
        if (!dir.exists() || !dir.isDirectory) return null
        val prefix = buildChapterBaseName(chapterNumber, chapterTitle).lowercase(Locale.ROOT)
        val files = dir.listFiles() ?: return null
        return files.firstOrNull { file ->
            file.isFile &&
                !file.name.startsWith(".tmp_") &&
                isAudioFile(file.name) &&
                file.length() > 0 &&
                file.name.lowercase(Locale.ROOT).startsWith(prefix)
        }
    }

    fun isChapterDownloaded(storyTitle: String, chapterNumber: Int, chapterTitle: String): Boolean =
        findDownloadedChapterFile(storyTitle, chapterNumber, chapterTitle) != null

    fun buildDownloadedAudioStory(
        storyTitle: String,
        sourceLabel: String = "Đã tải trong app"
    ): AudioStory? {
        val dir = getStoryDir(storyTitle)
        if (!dir.exists() || !dir.isDirectory) return null
        val files = dir.listFiles()?.toList() ?: return null
        val chapters = files
            .filter { it.isFile && !it.name.startsWith(".tmp_") && isAudioFile(it.name) && it.length() > 0 }
            .sortedWith { a, b -> NaturalSortComparator.compare(a.name, b.name) }
            .map { fileToChapter(it) }
        if (chapters.isEmpty()) return null
        val coverFile = files.firstOrNull {
            it.isFile && imageNames.contains(it.name.lowercase(Locale.ROOT))
        }
        return AudioStory(
            id = "app_${dir.name}",
            title = storyTitle,
            sourceLabel = sourceLabel,
            coverUri = coverFile?.let { Uri.fromFile(it) },
            chapters = chapters,
            isAppManaged = true,
            appFolderPath = dir.absolutePath
        )
    }

    fun hasCoverImage(storyTitle: String): Boolean {
        val dir = getStoryDir(storyTitle)
        if (!dir.exists() || !dir.isDirectory) return false
        val files = dir.listFiles() ?: return false
        return files.any { file ->
            file.isFile &&
                imageNames.contains(file.name.lowercase(Locale.ROOT)) &&
                file.length() > 0
        }
    }

    fun getCoverTargetFile(storyTitle: String, ext: String): File {
        val dir = getStoryDir(storyTitle).apply {
            if (!exists()) mkdirs()
        }
        val cleanExt = ext.trimStart('.').lowercase(Locale.ROOT).ifBlank { "jpg" }
        return File(dir, "cover.$cleanExt")
    }

    fun getExactChapterFile(
        storyTitle: String,
        chapterNumber: Int,
        chapterTitle: String,
        ext: String
    ): File {
        val dir = getStoryDir(storyTitle).apply {
            if (!exists()) mkdirs()
        }
        val cleanExt = ext.trimStart('.').ifBlank { "mp3" }
        val base = buildChapterBaseName(chapterNumber, chapterTitle)
        return File(dir, "$base.$cleanExt")
    }

    fun getTargetFile(storyTitle: String, fileName: String): File {
        val raw = fileName.ifBlank { "audio_${System.currentTimeMillis()}.mp3" }
        val safeFile = sanitizeName(raw, "audio.mp3")
        val dir = getStoryDir(storyTitle).apply {
            if (!exists()) mkdirs()
        }
        var candidate = File(dir, safeFile)
        if (candidate.exists()) {
            val dot = safeFile.lastIndexOf('.')
            val base = if (dot > 0) safeFile.substring(0, dot) else safeFile
            val ext = if (dot > 0) safeFile.substring(dot) else ""
            var idx = 1
            while (candidate.exists() && idx < 999) {
                candidate = File(dir, "${base}_$idx$ext")
                idx++
            }
        }
        return candidate
    }

    fun scanLibrary(prefs: AppPrefs): List<AudioStory> {
        val stories = mutableListOf<AudioStory>()
        val appRoot = getAppDownloadRoot()
        val rootChildren = appRoot.listFiles()?.toList() ?: emptyList()

        // 1. Root-level audio files inside app download folder
        val rootAudioFiles = rootChildren
            .filter { it.isFile && isAudioFile(it.name) && it.length() > 0 }
            .sortedWith { a, b -> NaturalSortComparator.compare(a.name, b.name) }
        if (rootAudioFiles.isNotEmpty()) {
            stories.add(
                AudioStory(
                    id = "app_root",
                    title = "Đã tải về",
                    sourceLabel = "Thư mục ứng dụng",
                    coverUri = null,
                    chapters = rootAudioFiles.map { fileToChapter(it) },
                    isAppManaged = true,
                    appFolderPath = appRoot.absolutePath
                )
            )
        }

        // 2. Story subdirectories inside app download folder
        val subDirs = rootChildren
            .filter { it.isDirectory }
            .sortedWith { a, b -> NaturalSortComparator.compare(a.name, b.name) }
        for (dir in subDirs) {
            val files = dir.listFiles()?.toList() ?: emptyList()
            val chapters = files
                .filter { it.isFile && isAudioFile(it.name) && it.length() > 0 }
                .sortedWith { a, b -> NaturalSortComparator.compare(a.name, b.name) }
                .map { fileToChapter(it) }
            if (chapters.isEmpty()) continue

            val coverFile = files.firstOrNull {
                it.isFile && imageNames.contains(it.name.lowercase(Locale.ROOT))
            }
            val cachedMeta = prefs.findStoryMeta(dir.name)
            val resolvedTitle = cachedMeta?.title?.takeIf { it.isNotBlank() } ?: dir.name
            stories.add(
                AudioStory(
                    id = "app_${dir.name}",
                    title = resolvedTitle,
                    sourceLabel = "Đã tải trong app",
                    coverUri = coverFile?.let { Uri.fromFile(it) },
                    chapters = chapters,
                    isAppManaged = true,
                    appFolderPath = dir.absolutePath
                )
            )
        }

        // 3. User-added external SAF folders
        for (uriStr in prefs.extraFolderUris) {
            val treeUri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: continue
            val rootDoc = DocumentFile.fromTreeUri(context, treeUri) ?: continue
            if (!rootDoc.exists() || !rootDoc.isDirectory) continue

            val rootLabel = rootDoc.name ?: "Thư mục máy"
            val children = rootDoc.listFiles().toList()

            val directAudios = children
                .filter { it.isFile && isAudioFile(it.name ?: "") }
                .sortedWith { a, b -> NaturalSortComparator.compare(a.name ?: "", b.name ?: "") }
                .map { docToChapter(it) }
            if (directAudios.isNotEmpty()) {
                val coverDoc = children.firstOrNull {
                    it.isFile && imageNames.contains(it.name?.lowercase(Locale.ROOT))
                }
                stories.add(
                    AudioStory(
                        id = "saf_${treeUri.toString().hashCode()}",
                        title = rootLabel,
                        sourceLabel = "Thư mục trên máy",
                        coverUri = coverDoc?.uri,
                        chapters = directAudios,
                        isAppManaged = false
                    )
                )
            }

            val childDirs = children
                .filter { it.isDirectory }
                .sortedWith { a, b -> NaturalSortComparator.compare(a.name ?: "", b.name ?: "") }
            for (sub in childDirs) {
                val subFiles = sub.listFiles().toList()
                val chapters = subFiles
                    .filter { it.isFile && isAudioFile(it.name ?: "") }
                    .sortedWith { a, b -> NaturalSortComparator.compare(a.name ?: "", b.name ?: "") }
                    .map { docToChapter(it) }
                if (chapters.isEmpty()) continue

                val coverDoc = subFiles.firstOrNull {
                    it.isFile && imageNames.contains(it.name?.lowercase(Locale.ROOT))
                }
                stories.add(
                    AudioStory(
                        id = "saf_${sub.uri.toString().hashCode()}",
                        title = sub.name ?: "Truyện",
                        sourceLabel = rootLabel,
                        coverUri = coverDoc?.uri,
                        chapters = chapters,
                        isAppManaged = false
                    )
                )
            }
        }

        return stories
    }

    fun deleteChapter(chapter: AudioChapter): Boolean {
        val path = chapter.filePath ?: return false
        return runCatching { File(path).delete() }.getOrDefault(false)
    }

    fun deleteStory(story: AudioStory): Boolean {
        if (!story.isAppManaged) return false
        val path = story.appFolderPath ?: return false
        val target = File(path)
        if (!target.exists()) return false
        return if (story.id == "app_root") {
            story.chapters.all { deleteChapter(it) }
        } else {
            runCatching { target.deleteRecursively() }.getOrDefault(false)
        }
    }

    private fun fileToChapter(file: File): AudioChapter {
        return AudioChapter(
            id = file.absolutePath,
            title = stripExtension(file.name),
            uri = Uri.fromFile(file),
            sizeBytes = file.length(),
            filePath = file.absolutePath
        )
    }

    private fun docToChapter(doc: DocumentFile): AudioChapter {
        val name = doc.name ?: "Audio"
        return AudioChapter(
            id = doc.uri.toString(),
            title = stripExtension(name),
            uri = doc.uri,
            sizeBytes = doc.length(),
            filePath = null
        )
    }

    private fun isAudioFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return audioExtensions.contains(ext)
    }

    private fun stripExtension(name: String): String {
        val idx = name.lastIndexOf('.')
        return if (idx <= 0) name else name.substring(0, idx)
    }

    private fun sanitizeName(raw: String, fallback: String): String {
        val cleaned = Regex("\\s+")
            .replace(Regex("[\\\\/:*?\"<>|]").replace(raw, "_"), " ")
            .trim()
            .take(80)
        return cleaned.ifBlank { fallback }
    }

    companion object {
        fun formatSize(bytes: Long): String {
            if (bytes <= 0L) return ""
            val mb = bytes / 1048576.0
            return if (mb < 1.0) {
                "${bytes / 1024L} KB"
            } else {
                String.format("%.1f MB", mb)
            }
        }
    }
}
