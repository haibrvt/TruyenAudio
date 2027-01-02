package com.personal.truyenaudio.data

import android.content.Context
import android.content.SharedPreferences
import com.personal.truyenaudio.BuildConfig
import org.json.JSONObject
import java.util.Locale

data class ListeningStoryEntry(
    val id: String,
    val url: String,
    val title: String,
    val coverUrl: String?,
    val sourceLabel: String,
    val chapterCountText: String,
    val updatedAtMs: Long,
    val isVideo: Boolean = false
)

data class StoryProgress(
    val chapterId: String,
    val chapterTitle: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtMs: Long
)

data class CachedStoryMeta(
    val url: String,
    val title: String,
    val coverUrl: String?,
    val isFull: Boolean,
    val genreSlug: String,
    val genreLabel: String,
    val chapterCountText: String,
    val description: String = ""
)

data class MarkedStoryEntry(
    val key: String,
    val mark: String,
    val url: String,
    val title: String,
    val coverUrl: String?,
    val isFull: Boolean,
    val genreLabel: String,
    val chapterCountText: String,
    val markedAtMs: Long
)

class AppPrefs(context: Context) {

    private val appPrefs: SharedPreferences =
        context.getSharedPreferences("truyen_app_state", Context.MODE_PRIVATE)
    private val progressPrefs: SharedPreferences =
        context.getSharedPreferences("truyen_progress", Context.MODE_PRIVATE)
    private val storyMetaPrefs: SharedPreferences =
        context.getSharedPreferences("truyen_story_meta", Context.MODE_PRIVATE)
    private val storyMarksPrefs: SharedPreferences =
        context.getSharedPreferences("truyen_story_marks", Context.MODE_PRIVATE)
    private val listeningPrefs: SharedPreferences =
        context.getSharedPreferences("truyen_listening_list", Context.MODE_PRIVATE)

    init {
        migrateLegacyStoryMarks()
    }

    val vipLogin: String
        get() = DEFAULT_VIP_LOGIN

    val vipPassword: String
        get() = DEFAULT_VIP_PASSWORD

    fun hasCredentials(): Boolean = true

    val autoLoginEnabled: Boolean
        get() = true

    var sessionWatchdogEnabled: Boolean
        get() = appPrefs.getBoolean(KEY_SESSION_WATCHDOG, true)
        set(value) = appPrefs.edit().putBoolean(KEY_SESSION_WATCHDOG, value).apply()

    var lastContentUrl: String
        get() = appPrefs.getString(KEY_LAST_CONTENT_URL, BASE_URL) ?: BASE_URL
        set(value) = appPrefs.edit().putString(KEY_LAST_CONTENT_URL, value).apply()

    var playbackSpeed: Float
        get() = appPrefs.getFloat(KEY_PLAYBACK_SPEED, 1.0f).coerceIn(0.5f, 2.5f)
        set(value) = appPrefs.edit().putFloat(KEY_PLAYBACK_SPEED, value.coerceIn(0.5f, 2.5f)).apply()

    var autoDownloadWhenListening: Boolean
        get() = appPrefs.getBoolean(KEY_AUTO_DOWNLOAD_WHEN_LISTENING, false)
        set(value) = appPrefs.edit().putBoolean(KEY_AUTO_DOWNLOAD_WHEN_LISTENING, value).apply()

    var darkThemeEnabled: Boolean
        get() = appPrefs.getBoolean(KEY_DARK_THEME, true)
        set(value) = appPrefs.edit().putBoolean(KEY_DARK_THEME, value).apply()

    var extraFolderUris: Set<String>
        get() = appPrefs.getStringSet(KEY_EXTRA_FOLDERS, emptySet())?.toSet() ?: emptySet()
        set(value) = appPrefs.edit().putStringSet(KEY_EXTRA_FOLDERS, value.toSet()).apply()

    fun addExtraFolderUri(uri: String) {
        val updated = extraFolderUris.toMutableSet()
        updated.add(uri)
        extraFolderUris = updated
    }

    fun removeExtraFolderUri(uri: String) {
        val updated = extraFolderUris.toMutableSet()
        updated.remove(uri)
        extraFolderUris = updated
    }

    var lastPlayedStoryId: String
        get() = appPrefs.getString(KEY_LAST_PLAYED_STORY_ID, "") ?: ""
        set(value) = appPrefs.edit().putString(KEY_LAST_PLAYED_STORY_ID, value).apply()

    fun saveProgress(
        storyId: String,
        chapterId: String,
        chapterTitle: String,
        positionMs: Long,
        durationMs: Long,
        sync: Boolean = false
    ) {
        val json = JSONObject().apply {
            put("chapterId", chapterId)
            put("chapterTitle", chapterTitle)
            put("positionMs", positionMs.coerceAtLeast(0L))
            put("durationMs", durationMs.coerceAtLeast(0L))
            put("updatedAtMs", System.currentTimeMillis())
        }
        val editor = progressPrefs.edit().putString(storyId, json.toString())
        if (sync) editor.commit() else editor.apply()
        appPrefs.edit().putString(KEY_LAST_PLAYED_STORY_ID, storyId).apply()
    }

    fun getProgress(storyId: String): StoryProgress? {
        val raw = progressPrefs.getString(storyId, null) ?: return null
        return try {
            val json = JSONObject(raw)
            StoryProgress(
                chapterId = json.optString("chapterId", ""),
                chapterTitle = json.optString("chapterTitle", ""),
                positionMs = json.optLong("positionMs", 0L),
                durationMs = json.optLong("durationMs", 0L),
                updatedAtMs = json.optLong("updatedAtMs", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun saveStoryMeta(folderKey: String, meta: CachedStoryMeta) {
        val json = JSONObject().apply {
            put("url", meta.url)
            put("title", meta.title)
            put("coverUrl", meta.coverUrl ?: "")
            put("isFull", meta.isFull)
            put("genreSlug", meta.genreSlug)
            put("genreLabel", meta.genreLabel)
            put("chapterCountText", meta.chapterCountText)
            put("description", meta.description)
        }
        storyMetaPrefs.edit()
            .putString(folderKey.lowercase(Locale.ROOT), json.toString())
            .apply()
    }

    fun getStoryMeta(folderKey: String): CachedStoryMeta? {
        val raw = storyMetaPrefs.getString(folderKey.lowercase(Locale.ROOT), null) ?: return null
        return try {
            val json = JSONObject(raw)
            val cover = json.optString("coverUrl", "")
            CachedStoryMeta(
                url = json.optString("url", ""),
                title = json.optString("title", ""),
                coverUrl = cover.takeIf { it.isNotBlank() },
                isFull = json.optBoolean("isFull", false),
                genreSlug = json.optString("genreSlug", ""),
                genreLabel = json.optString("genreLabel", ""),
                chapterCountText = json.optString("chapterCountText", ""),
                description = json.optString("description", "")
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun findStoryMeta(folderName: String): CachedStoryMeta? {
        getStoryMeta(folderName)?.let { return it }
        val normalizedFolder = folderName.trim().lowercase(Locale.ROOT)
        if (normalizedFolder.isBlank()) return null

        val invalidCharsRegex = Regex("[\\\\/:*?\"<>|]")
        val whitespaceRegex = Regex("\\s+")

        for ((_, rawVal) in storyMetaPrefs.all) {
            val raw = rawVal as? String ?: continue
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val title = obj.optString("title", "").trim()
            val sanitizedTitle = whitespaceRegex
                .replace(invalidCharsRegex.replace(title, "_"), " ")
                .trim()
                .take(80)
                .lowercase(Locale.ROOT)
            if (title.lowercase(Locale.ROOT).startsWith(normalizedFolder) || sanitizedTitle == normalizedFolder) {
                val cover = obj.optString("coverUrl", "")
                return CachedStoryMeta(
                    url = obj.optString("url", ""),
                    title = title,
                    coverUrl = cover.takeIf { it.isNotBlank() },
                    isFull = obj.optBoolean("isFull", false),
                    genreSlug = obj.optString("genreSlug", ""),
                    genreLabel = obj.optString("genreLabel", ""),
                    chapterCountText = obj.optString("chapterCountText", ""),
                    description = obj.optString("description", "")
                )
            }
        }

        for ((_, rawVal) in storyMarksPrefs.all) {
            val raw = rawVal as? String ?: continue
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val title = obj.optString("title", "").trim()
            val sanitizedTitle = whitespaceRegex
                .replace(invalidCharsRegex.replace(title, "_"), " ")
                .trim()
                .take(80)
                .lowercase(Locale.ROOT)
            if (title.lowercase(Locale.ROOT).startsWith(normalizedFolder) || sanitizedTitle == normalizedFolder) {
                val cover = obj.optString("coverUrl", "")
                return CachedStoryMeta(
                    url = obj.optString("url", ""),
                    title = title,
                    coverUrl = cover.takeIf { it.isNotBlank() },
                    isFull = obj.optBoolean("isFull", false),
                    genreSlug = "",
                    genreLabel = obj.optString("genreLabel", ""),
                    chapterCountText = obj.optString("chapterCountText", ""),
                    description = ""
                )
            }
        }
        return null
    }

    private fun migrateLegacyStoryMarks() {
        val snapshot = storyMarksPrefs.all.toMap()
        if (snapshot.isEmpty()) return
        val editor = storyMarksPrefs.edit()
        var changed = false
        for ((key, rawVal) in snapshot) {
            val raw = rawVal as? String ?: continue
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            val storedUrl = obj?.optString("url", "").orEmpty()
            val storedTitle = obj?.optString("title", "").orEmpty()
            val isGeneric = key.lowercase(Locale.ROOT) in GENERIC_MARK_SLUGS
            val isSocialUrl = isYouTubeUrl(storedUrl) || isTikTokUrl(storedUrl)
            val newKey = storyMarkKey(storedUrl, storedTitle)
            if (isGeneric || (isSocialUrl && newKey != key)) {
                editor.remove(key)
                if (newKey.isNotBlank() &&
                    newKey.lowercase(Locale.ROOT) !in GENERIC_MARK_SLUGS &&
                    newKey != "title:"
                ) {
                    editor.putString(newKey, raw)
                }
                changed = true
            }
        }
        if (changed) {
            editor.commit()
        }
    }

    private fun isYouTubeUrl(url: String): Boolean =
        url.contains("youtube.com", ignoreCase = true) ||
            url.contains("youtu.be", ignoreCase = true)

    private fun isTikTokUrl(url: String): Boolean =
        url.contains("tiktok.com", ignoreCase = true)

    fun storyMarkKey(url: String, title: String): String {
        val trimmedUrl = url.trim()
        if (isYouTubeUrl(trimmedUrl)) {
            YT_VIDEO_ID_REGEX.find(trimmedUrl)?.groupValues?.getOrNull(1)?.let { videoId ->
                return "yt:$videoId"
            }
            YT_PLAYLIST_ID_REGEX.find(trimmedUrl)?.groupValues?.getOrNull(1)?.let { listId ->
                return "ytpl:$listId"
            }
        }
        if (isTikTokUrl(trimmedUrl)) {
            TIKTOK_VIDEO_ID_REGEX.find(trimmedUrl)?.groupValues?.getOrNull(1)?.let { videoId ->
                return "tt:$videoId"
            }
        }
        if (trimmedUrl.startsWith("http", ignoreCase = true)) {
            val slug = trimmedUrl
                .substringBefore('?')
                .substringBefore('#')
                .trimEnd('/')
                .substringAfterLast('/')
                .trim()
                .lowercase(Locale.ROOT)
            if (slug.isNotBlank() && slug !in GENERIC_MARK_SLUGS) return slug
        }
        return "title:${title.trim().lowercase(Locale.ROOT)}"
    }

    fun setStoryMark(
        url: String,
        title: String,
        coverUrl: String?,
        isFull: Boolean,
        genreLabel: String,
        chapterCountText: String,
        mark: String
    ) {
        val primaryKey = storyMarkKey(url, title)
        val normalizedTitle = title.trim().lowercase(Locale.ROOT)
        val editor = storyMarksPrefs.edit()

        for ((existingKey, rawVal) in storyMarksPrefs.all) {
            val raw = rawVal as? String ?: continue
            val parsedTitle = runCatching {
                JSONObject(raw).optString("title", "").trim().lowercase(Locale.ROOT)
            }.getOrNull()
            if (existingKey == primaryKey || (normalizedTitle.isNotBlank() && parsedTitle == normalizedTitle)) {
                editor.remove(existingKey)
            }
        }

        if (mark != MARK_NONE) {
            val json = JSONObject().apply {
                put("mark", mark)
                put("url", url)
                put("title", title)
                put("coverUrl", coverUrl ?: "")
                put("isFull", isFull)
                put("genreLabel", genreLabel)
                put("chapterCountText", chapterCountText)
                put("markedAtMs", System.currentTimeMillis())
            }
            editor.putString(primaryKey, json.toString())
        }
        editor.commit()
    }

    fun getStoryMark(url: String, title: String): String {
        val primaryKey = storyMarkKey(url, title)
        if (primaryKey.lowercase(Locale.ROOT) !in GENERIC_MARK_SLUGS) {
            storyMarksPrefs.getString(primaryKey, null)?.let { directRaw ->
                val mark = runCatching { JSONObject(directRaw).optString("mark", "") }.getOrNull()
                if (!mark.isNullOrBlank()) return mark
            }
        }

        val normalizedTitle = title.trim().lowercase(Locale.ROOT)
        if (normalizedTitle.isNotBlank()) {
            for ((_, rawVal) in storyMarksPrefs.all) {
                val raw = rawVal as? String ?: continue
                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                val objTitle = obj.optString("title", "").trim().lowercase(Locale.ROOT)
                if (objTitle == normalizedTitle) {
                    val mark = obj.optString("mark", "")
                    if (mark.isNotBlank()) return mark
                }
            }
        }
        return MARK_NONE
    }

    fun getMarkedStories(mark: String): List<MarkedStoryEntry> {
        val result = mutableListOf<MarkedStoryEntry>()
        for ((key, rawVal) in storyMarksPrefs.all) {
            val raw = rawVal as? String ?: continue
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            if (obj.optString("mark", "") != mark) continue
            val title = obj.optString("title", "").trim()
            if (title.isBlank()) continue
            val cover = obj.optString("coverUrl", "")
            result.add(
                MarkedStoryEntry(
                    key = key,
                    mark = mark,
                    url = obj.optString("url", ""),
                    title = title,
                    coverUrl = cover.takeIf { it.isNotBlank() },
                    isFull = obj.optBoolean("isFull", false),
                    genreLabel = obj.optString("genreLabel", ""),
                    chapterCountText = obj.optString("chapterCountText", ""),
                    markedAtMs = obj.optLong("markedAtMs", 0L)
                )
            )
        }
        return result.sortedByDescending { it.markedAtMs }
    }

    fun countMarkedStories(mark: String): Int = getMarkedStories(mark).size

    fun addOrUpdateListeningStory(
        id: String,
        url: String,
        title: String,
        coverUrl: String?,
        sourceLabel: String,
        chapterCountText: String,
        isVideo: Boolean = false
    ) {
        if (id.isBlank() || title.isBlank()) return
        val json = JSONObject().apply {
            put("id", id)
            put("url", url)
            put("title", title)
            put("coverUrl", coverUrl ?: "")
            put("sourceLabel", sourceLabel)
            put("chapterCountText", chapterCountText)
            put("updatedAtMs", System.currentTimeMillis())
            put("isVideo", isVideo)
        }
        listeningPrefs.edit().putString(id, json.toString()).apply()
    }

    fun removeListeningStory(id: String, url: String = "", title: String = "") {
        val editor = listeningPrefs.edit()
        if (id.isNotBlank()) editor.remove(id)
        val normUrl = url.trim().lowercase(Locale.ROOT)
        val normTitle = title.trim().lowercase(Locale.ROOT)
        for ((key, rawVal) in listeningPrefs.all) {
            val raw = rawVal as? String ?: continue
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val objUrl = obj.optString("url", "").trim().lowercase(Locale.ROOT)
            val objTitle = obj.optString("title", "").trim().lowercase(Locale.ROOT)
            if ((normUrl.isNotBlank() && objUrl == normUrl) ||
                (normTitle.isNotBlank() && objTitle == normTitle)
            ) {
                editor.remove(key)
            }
        }
        editor.apply()
    }

    fun getListeningStories(): List<ListeningStoryEntry> {
        val result = mutableListOf<ListeningStoryEntry>()
        for ((key, rawVal) in listeningPrefs.all) {
            val raw = rawVal as? String ?: continue
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val title = obj.optString("title", "").trim()
            if (title.isBlank()) continue
            val cover = obj.optString("coverUrl", "")
            result.add(
                ListeningStoryEntry(
                    id = obj.optString("id", key),
                    url = obj.optString("url", ""),
                    title = title,
                    coverUrl = cover.takeIf { it.isNotBlank() },
                    sourceLabel = obj.optString("sourceLabel", "Đang nghe"),
                    chapterCountText = obj.optString("chapterCountText", ""),
                    updatedAtMs = obj.optLong("updatedAtMs", 0L),
                    isVideo = obj.optBoolean("isVideo", false)
                )
            )
        }
        return result.sortedByDescending { it.updatedAtMs }
    }

    companion object {
        const val BASE_URL = "https://www.truyenreviewhay.com/"
        const val LOGIN_URL = "https://www.truyenreviewhay.com/login"
        const val STORIES_URL = "https://www.truyenreviewhay.com/stories"

        val DEFAULT_VIP_LOGIN: String
            get() = BuildConfig.VIP_LOGIN
        val DEFAULT_VIP_PASSWORD: String
            get() = BuildConfig.VIP_PASSWORD

        const val MARK_NONE = ""
        const val MARK_LISTENED = "listened"
        const val MARK_IGNORED = "ignored"

        private const val KEY_EXTRA_FOLDERS = "extra_folder_uris"
        private const val KEY_LAST_CONTENT_URL = "last_content_url"
        private const val KEY_LAST_PLAYED_STORY_ID = "last_played_story_id"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_AUTO_DOWNLOAD_WHEN_LISTENING = "auto_download_when_listening"
        private const val KEY_DARK_THEME = "dark_theme_enabled"
        private const val KEY_SESSION_WATCHDOG = "session_watchdog_enabled"

        private val YT_VIDEO_ID_REGEX =
            Regex("(?:[?&]v=|youtu\\.be/|youtube\\.com/shorts/)([A-Za-z0-9_-]{11})")
        private val YT_PLAYLIST_ID_REGEX =
            Regex("[?&]list=([A-Za-z0-9_-]+)")
        private val TIKTOK_VIDEO_ID_REGEX =
            Regex("/video/(\\d+)")
        private val GENERIC_MARK_SLUGS = setOf(
            "watch", "playlist", "video", "audio", "story", "stories",
            "index.php", "index.html", "nghe", "play"
        )
    }
}
