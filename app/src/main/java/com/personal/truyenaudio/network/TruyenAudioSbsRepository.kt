package com.personal.truyenaudio.network

import com.personal.truyenaudio.download.DownloadableChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

class TruyenAudioSbsRepository {

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun fetchCatalog(
        query: String,
        genreSlug: String,
        page: Int
    ): CatalogPage = withContext(Dispatchers.IO) {
        val path = genreSlug.ifBlank { "/danh-sach/truyen-moi" }
        val url = if (path.startsWith("http")) path else "$BASE_URL$path"
        val html = fetchPageHtml(url)
        val doc = Jsoup.parse(html, BASE_URL)

        val seen = HashSet<String>()
        val stories = mutableListOf<CatalogStory>()
        for (a in doc.select("a[href^=/truyen/]")) {
            val href = a.absUrl("href").substringBefore('?').substringBefore('#')
            if (!seen.add(href)) continue
            val img = a.selectFirst("img")
            val coverUrl = img?.absUrl("src")?.takeIf { it.isNotBlank() }
            val title = a.selectFirst("h2, h3, h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: a.text().trim()
            if (title.isBlank() || title.length < 2) continue

            stories.add(
                CatalogStory(
                    url = href,
                    title = title,
                    coverUrl = coverUrl,
                    isFull = true,
                    chapterCountText = "",
                    genreLabel = DEFAULT_GENRES.firstOrNull { it.slug == path }?.name ?: ""
                )
            )
        }

        val filtered = if (query.isBlank()) {
            stories
        } else {
            val tokens = normalizeVietnamese(query).split(' ').filter { it.isNotBlank() }
            stories.filter { s ->
                val hay = normalizeVietnamese(s.title)
                tokens.all { hay.contains(it) }
            }
        }

        CatalogPage(
            stories = filtered,
            genres = DEFAULT_GENRES,
            currentPage = page.coerceAtLeast(1),
            hasNextPage = false
        )
    }

    suspend fun fetchStoryDetail(
        storyUrl: String,
        fallbackCoverUrl: String? = null
    ): RemoteStoryDetail = withContext(Dispatchers.IO) {
        val html = fetchPageHtml(storyUrl)
        val doc = Jsoup.parse(html, storyUrl)

        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").trim().ifBlank { "Truyện Audio" }

        val coverUrl = doc.selectFirst("img[src*=covers/], article img, main img")
            ?.absUrl("src")
            ?.takeIf { it.isNotBlank() }
            ?: fallbackCoverUrl

        val description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim().orEmpty()

        // Next.js __next_f payload contains escaped JSON objects with server1 mp3 URLs
        val unescaped = html.replace("\\\"", "\"")
        val regex = Regex(
            "\"id\":(\\d+),\"novelId\":\\d+,\"name\":\"([^\"]+)\",\"server1\":\"(https?://[^\"]+)\""
        )
        val seenIds = HashSet<Long>()
        val chapters = mutableListOf<DownloadableChapter>()
        var idx = 0
        for (m in regex.findAll(unescaped)) {
            val id = m.groupValues[1].toLongOrNull() ?: continue
            if (!seenIds.add(id)) continue
            val name = m.groupValues[2].trim()
            val mp3Url = m.groupValues[3].replace("\\u0026", "&").trim()
            if (mp3Url.isBlank()) continue
            idx++
            chapters.add(
                DownloadableChapter(
                    id = id,
                    chapterNumber = idx,
                    title = name.ifBlank { "Tập $idx" },
                    downloadUrl = mp3Url
                )
            )
        }

        if (chapters.isEmpty()) {
            doc.select("audio[src], audio source[src]").forEachIndexed { i, el ->
                val src = el.absUrl("src").trim()
                if (src.isNotBlank()) {
                    chapters.add(
                        DownloadableChapter(
                            id = ((storyUrl.hashCode().toLong() and 0xFFFFFFFFL) shl 16) + (i + 1),
                            chapterNumber = i + 1,
                            title = "Tập ${i + 1}",
                            downloadUrl = src
                        )
                    )
                }
            }
        }

        RemoteStoryDetail(
            url = storyUrl,
            title = title,
            coverUrl = coverUrl,
            statusLabel = "FREE",
            genresLabel = "archive.org",
            listensLabel = "",
            description = description,
            chapters = chapters
        )
    }

    private fun fetchPageHtml(url: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", CatalogRepository.MOBILE_UA)
            .header("Referer", "$BASE_URL/")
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
        const val BASE_URL = "https://truyenaudio.sbs"
        val DEFAULT_GENRES = listOf(
            GenreOption("/danh-sach/truyen-moi", "Mới cập nhật"),
            GenreOption("/danh-sach/truyen-hot", "Truyện Hot"),
            GenreOption("/the-loai/tat-ca", "Tất cả"),
            GenreOption("/the-loai/audio-dai", "Audio dài"),
            GenreOption("/the-loai/audio-ngan", "Audio ngắn"),
            GenreOption("/the-loai/ngon-tinh", "Ngôn tình"),
            GenreOption("/the-loai/truyen-ma", "Truyện ma"),
            GenreOption("/the-loai/drama-audio", "Drama Audio")
        )
    }
}
