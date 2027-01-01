package com.personal.truyenaudio.network

import com.personal.truyenaudio.download.DownloadableChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.jsoup.Jsoup
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

private data class EchopRawStory(
    val id: Int,
    val title: String,
    val code: String,
    val url: String,
    val coverUrl: String?,
    val episodeCount: Int,
    val listensLabel: String,
    val listensCount: Long,
    val dateIso: String
)

class EchopRepository {

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var cachedStories: List<EchopRawStory> = emptyList()

    suspend fun fetchCatalog(
        query: String,
        sort: String,
        page: Int,
        forceRefresh: Boolean = false
    ): CatalogPage = withContext(Dispatchers.IO) {
        if (forceRefresh || cachedStories.isEmpty()) {
            cachedStories = loadAllStories()
        }

        val cleanQuery = normalizeVietnamese(query)
        val queryTokens = cleanQuery.split(' ').filter { it.isNotBlank() }

        val filtered = if (queryTokens.isEmpty()) {
            cachedStories
        } else {
            cachedStories.filter { item ->
                val haystack = normalizeVietnamese("${item.title} ${item.code}")
                queryTokens.all { haystack.contains(it) }
            }
        }

        val sorted = when (sort) {
            "listens", "views" -> filtered.sortedByDescending { it.listensCount }
            "chapters" -> filtered.sortedByDescending { it.episodeCount }
            "title_az" -> filtered.sortedWith { a, b -> a.title.compareTo(b.title, ignoreCase = true) }
            else -> filtered
        }

        val safePage = page.coerceAtLeast(1)
        val fromIdx = (safePage - 1) * PAGE_SIZE
        val toIdx = (fromIdx + PAGE_SIZE).coerceAtMost(sorted.size)
        val pageItems = if (fromIdx < sorted.size) sorted.subList(fromIdx, toIdx) else emptyList()

        val stories = pageItems.map { item ->
            val episodeText = if (item.episodeCount > 1) "${item.episodeCount} Tập" else "1 Tập (Full)"
            val metaText = listOfNotNull(
                item.code.takeIf { it.isNotBlank() },
                item.listensLabel.takeIf { it.isNotBlank() }
            ).joinToString(" • ")

            CatalogStory(
                url = item.url,
                title = item.title,
                coverUrl = item.coverUrl,
                isFull = true,
                chapterCountText = episodeText,
                genreLabel = metaText
            )
        }

        CatalogPage(
            stories = stories,
            genres = emptyList(),
            currentPage = safePage,
            hasNextPage = toIdx < sorted.size
        )
    }

    suspend fun fetchStoryDetail(
        storyUrl: String,
        fallbackCoverUrl: String? = null
    ): RemoteStoryDetail = withContext(Dispatchers.IO) {
        val html = fetchPageHtml(storyUrl)
        val doc = Jsoup.parse(html, storyUrl)

        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().replace("– Ếch Ộp Audio", "").replace("- Ếch Ộp Audio", "").trim()
                .ifBlank { "Truyện Audio" }

        val coverUrl = doc.selectFirst("article figure img, .entry-content img, img.wp-post-image")
            ?.absUrl("src")
            ?.takeIf { it.isNotBlank() }
            ?: fallbackCoverUrl

        val genreFromP = doc.select("article p, .entry-content p, main p")
            .firstOrNull { it.text().contains("Thể loại:", ignoreCase = true) }
            ?.text()
            ?.substringAfter(":", "")
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        val genresLabel = genreFromP ?: doc.select("a[rel=tag]")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" • ")

        val description = doc.select("article p, .entry-content p, main p")
            .filter { p ->
                val txt = p.text().trim()
                txt.isNotBlank() &&
                    !txt.contains("Thể loại:", ignoreCase = true) &&
                    !p.hasClass("mp-eyebrow")
            }
            .map { it.text().trim() }
            .joinToString("\n\n")

        val audioTags = doc.select("audio")
        val chapters = mutableListOf<DownloadableChapter>()
        val urlHashBase = (storyUrl.hashCode().toLong() and 0xFFFFFFFFL) shl 16

        audioTags.forEachIndexed { idx, audio ->
            val src = audio.absUrl("src").takeIf { it.isNotBlank() }
                ?: audio.selectFirst("source")?.absUrl("src")?.takeIf { it.isNotBlank() }
                ?: return@forEachIndexed

            val container = audio.closest("figure.wp-block-audio") ?: audio
            var epName = ""
            var prev = container.previousElementSibling()
            var steps = 0
            while (prev != null && steps < 3) {
                if (prev.`is`("figure.wp-block-audio") || prev.selectFirst("audio") != null) {
                    break
                }
                val btnText = prev.selectFirst(".wp-block-button__link, button, a")
                    ?.text()?.trim()
                    ?: if (prev.`is`(".wp-block-button__link, button, a")) prev.text().trim() else ""
                if (btnText.isNotBlank()) {
                    epName = btnText
                    break
                }
                if (prev.`is`("h2, h3, h4, p") && prev.text().trim().isNotBlank()) {
                    epName = prev.text().trim()
                    break
                }
                prev = prev.previousElementSibling()
                steps++
            }

            if (epName.isBlank()) {
                epName = if (audioTags.size == 1) "FULL" else "Tập ${idx + 1}"
            }

            val chNum = idx + 1
            chapters.add(
                DownloadableChapter(
                    id = urlHashBase + chNum,
                    chapterNumber = chNum,
                    title = epName,
                    downloadUrl = src
                )
            )
        }

        RemoteStoryDetail(
            url = storyUrl,
            title = title,
            coverUrl = coverUrl,
            statusLabel = "FULL",
            genresLabel = genresLabel,
            listensLabel = "",
            description = description,
            chapters = chapters
        )
    }

    private fun loadAllStories(): List<EchopRawStory> {
        val html = fetchPageHtml(CATALOG_URL)

        val primaryJson = extractAssignedJsonArray(html, "ECHOP_STORIES")
        if (!primaryJson.isNullOrBlank()) {
            val parsed = runCatching { parseEchopStoriesArray(primaryJson) }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }

        val fallbackJson = extractAssignedJsonArray(html, "ECHOP_SEARCH_STORIES")
        if (!fallbackJson.isNullOrBlank()) {
            return runCatching { parseSearchStoriesArray(fallbackJson) }.getOrDefault(emptyList())
        }

        return emptyList()
    }

    private fun parseEchopStoriesArray(jsonStr: String): List<EchopRawStory> {
        val arr = JSONArray(jsonStr)
        val result = ArrayList<EchopRawStory>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("u", "").trim()
            val title = o.optString("t", "").trim()
            if (url.isBlank() || title.isBlank()) continue
            val cover = o.optString("m", "").trim().takeIf { it.isNotBlank() }
            result.add(
                EchopRawStory(
                    id = o.optInt("i", i),
                    title = title,
                    code = o.optString("c", "").trim(),
                    url = url,
                    coverUrl = cover,
                    episodeCount = o.optInt("e", 1).coerceAtLeast(1),
                    listensLabel = o.optString("l", "").trim(),
                    listensCount = o.optLong("lc", 0L),
                    dateIso = o.optString("d", "").trim()
                )
            )
        }
        return result
    }

    private fun parseSearchStoriesArray(jsonStr: String): List<EchopRawStory> {
        val arr = JSONArray(jsonStr)
        val result = ArrayList<EchopRawStory>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("link", "").trim()
            val title = o.optString("title", "").trim()
            if (url.isBlank() || title.isBlank()) continue
            val cover = o.optString("image", "").trim().takeIf { it.isNotBlank() }
            result.add(
                EchopRawStory(
                    id = o.optInt("id", i),
                    title = title,
                    code = "",
                    url = url,
                    coverUrl = cover,
                    episodeCount = 1,
                    listensLabel = "",
                    listensCount = 0L,
                    dateIso = ""
                )
            )
        }
        return result
    }

    private fun extractAssignedJsonArray(html: String, varName: String): String? {
        val markerIdx = html.indexOf(varName)
        if (markerIdx < 0) return null
        val start = html.indexOf('[', markerIdx)
        if (start < 0) return null

        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until html.length) {
            val ch = html[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    ch == '\\' -> esc = true
                    ch == '"' -> inStr = false
                }
            } else {
                when (ch) {
                    '"' -> inStr = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return html.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun fetchPageHtml(url: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", CatalogRepository.MOBILE_UA)
            .build()
        return httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body?.string() ?: throw IllegalStateException("Phản hồi rỗng")
        }
    }

    private fun normalizeVietnamese(input: String): String {
        val nfd = Normalizer.normalize(input.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return nfd
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace('đ', 'd')
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    companion object {
        const val BASE_URL = "https://echop.site/"
        const val CATALOG_URL = "https://echop.site/kho-truyen/"
        private const val PAGE_SIZE = 24
    }
}
