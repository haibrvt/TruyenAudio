package com.personal.truyenaudio.network

import com.personal.truyenaudio.download.DownloadableChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class AudioStoryStoreRepository {

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun fetchCatalog(
        query: String,
        page: Int
    ): CatalogPage = withContext(Dispatchers.IO) {
        val safePage = page.coerceAtLeast(1)
        val searchPart = if (query.isNotBlank()) {
            "&search=${URLEncoder.encode(query.trim(), "UTF-8")}"
        } else {
            ""
        }
        val url = "$BASE_URL/wp-json/wp/v2/audio?per_page=20&page=$safePage&_fields=id,title,link$searchPart"

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", CatalogRepository.MOBILE_UA)
            .header("Accept", "application/json")
            .build()

        val body = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body?.string() ?: throw IllegalStateException("Phản hồi rỗng")
        }

        val arr = JSONArray(body)
        val stories = mutableListOf<CatalogStory>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val link = o.optString("link", "").trim()
            val rawTitle = o.optJSONObject("title")?.optString("rendered", "") ?: ""
            val title = Jsoup.parse(rawTitle).text().trim()
            if (link.isBlank() || title.isBlank()) continue
            stories.add(
                CatalogStory(
                    url = link,
                    title = title,
                    coverUrl = null,
                    isFull = true,
                    chapterCountText = "",
                    genreLabel = "AudioStory"
                )
            )
        }

        CatalogPage(
            stories = stories,
            genres = emptyList(),
            currentPage = safePage,
            hasNextPage = arr.length() >= 20
        )
    }

    suspend fun fetchStoryDetail(
        storyUrl: String,
        fallbackCoverUrl: String? = null
    ): RemoteStoryDetail = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(storyUrl)
            .header("User-Agent", CatalogRepository.MOBILE_UA)
            .header("Referer", "$BASE_URL/")
            .build()
        val html = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body?.string() ?: throw IllegalStateException("Phản hồi rỗng")
        }

        val doc = Jsoup.parse(html, storyUrl)
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").trim().ifBlank { "Truyện Audio" }

        val coverUrl = doc.selectFirst("img.wp-post-image, article img, main img")
            ?.absUrl("src")
            ?.takeIf { it.isNotBlank() }
            ?: fallbackCoverUrl

        val description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.select("article p").map { it.text().trim() }.filter { it.length > 20 }.joinToString("\n\n")

        val mp3Regex = Regex(
            "https?://[^\\s\"'<>\\\\]+\\.(?:mp3|m4a)(?:\\?[^\\s\"'<>\\\\]*)?",
            RegexOption.IGNORE_CASE
        )
        val seenUrls = LinkedHashSet<String>()
        for (m in mp3Regex.findAll(html.replace("\\/", "/"))) {
            seenUrls.add(m.value)
        }

        val urlHashBase = (storyUrl.hashCode().toLong() and 0xFFFFFFFFL) shl 16
        val chapters = seenUrls.mapIndexed { idx, mp3Url ->
            val rawName = mp3Url.substringBefore('?').substringAfterLast('/')
                .substringBeforeLast('.')
                .replace('-', ' ')
                .replace('_', ' ')
                .trim()
            val chNum = idx + 1
            DownloadableChapter(
                id = urlHashBase + chNum,
                chapterNumber = chNum,
                title = rawName.ifBlank { "Tập $chNum" },
                downloadUrl = mp3Url
            )
        }

        RemoteStoryDetail(
            url = storyUrl,
            title = title,
            coverUrl = coverUrl,
            statusLabel = "FREE",
            genresLabel = "AudioStory",
            listensLabel = "",
            description = description,
            chapters = chapters
        )
    }

    companion object {
        const val BASE_URL = "https://audiostory.store"
    }
}
