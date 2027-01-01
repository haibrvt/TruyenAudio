package com.personal.truyenaudio.network

import com.personal.truyenaudio.download.DownloadableChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class TruyenAudioOrgRepository {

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
        val safePage = page.coerceAtLeast(1)

        if (query.isNotBlank()) {
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            val req = Request.Builder()
                .url("$BASE_URL/tim-kiem/goi-y?q=$encoded")
                .header("User-Agent", CatalogRepository.MOBILE_UA)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Accept", "application/json")
                .header("Referer", "$BASE_URL/")
                .build()
            val body = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                resp.body?.string() ?: throw IllegalStateException("Phản hồi rỗng")
            }
            val arr = JSONObject(body).optJSONArray("stories")
            val stories = mutableListOf<CatalogStory>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optString("url", "").trim()
                    val name = o.optString("name", "").trim()
                    if (url.isBlank() || name.isBlank()) continue
                    val image = o.optString("image", "").trim().takeIf { it.isNotBlank() }
                    val by = o.optString("by", "").trim()
                    stories.add(
                        CatalogStory(
                            url = url,
                            title = name,
                            coverUrl = image,
                            isFull = true,
                            chapterCountText = "",
                            genreLabel = by
                        )
                    )
                }
            }
            return@withContext CatalogPage(
                stories = stories,
                genres = DEFAULT_GENRES,
                currentPage = 1,
                hasNextPage = false
            )
        }

        val path = genreSlug.ifBlank { "all" }.trim('/')
        val url = "$BASE_URL/$path/?page=$safePage"
        val html = fetchPageHtml(url)
        val doc = Jsoup.parse(html, BASE_URL)

        val seenUrls = HashSet<String>()
        val stories = mutableListOf<CatalogStory>()
        val genreName = DEFAULT_GENRES.firstOrNull { it.slug == path }?.name ?: ""

        val cards = doc.select("article.card")
        if (cards.isNotEmpty()) {
            for (card in cards) {
                val linkEl = card.selectFirst("a.cover[href]") ?: card.selectFirst("a[href]") ?: continue
                val href = linkEl.absUrl("href").substringBefore('?').substringBefore('#')
                if (!href.startsWith(BASE_URL) || !seenUrls.add(href)) continue

                val img = card.selectFirst("img")
                val coverUrl = img?.absUrl("src")
                    ?.ifBlank { img.absUrl("data-src") }
                    ?.takeIf { it.isNotBlank() }

                val rawTitle = card.selectFirst("h2, h3, h4, .title, a:not(.cover)")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: img?.attr("alt")?.trim()?.removePrefix("Bìa truyện ")?.trim().orEmpty()
                if (rawTitle.isBlank() || rawTitle.length < 2) continue

                stories.add(
                    CatalogStory(
                        url = href,
                        title = rawTitle,
                        coverUrl = coverUrl,
                        isFull = true,
                        chapterCountText = "",
                        genreLabel = genreName
                    )
                )
            }
        } else {
            val skipPaths = setOf(
                "all", "truyen-ma", "ngon-tinh", "truyen-doi-thuc", "kiem-hiep",
                "tien-hiep", "lich-su", "trinh-tham", "van-hoc", "blog", "lien-he",
                "chinh-sach-quyen-rieng-tu", "giong-doc", "tac-gia", "bang-xep-hang", "bang-vang"
            )

            for (a in doc.select("a[href]")) {
                val img = a.selectFirst("img") ?: continue
                val href = a.absUrl("href").substringBefore('?').substringBefore('#')
                if (!href.startsWith(BASE_URL)) continue
                val slug = href.removePrefix(BASE_URL).trim('/')
                if (slug.isBlank() || slug in skipPaths || slug.contains('/')) continue
                if (!seenUrls.add(href)) continue

                val coverUrl = img.absUrl("src")
                    .ifBlank { img.absUrl("data-src") }
                    .takeIf { it.isNotBlank() }

                val title = a.selectFirst("h2, h3, h4, b, strong")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: img.attr("alt").trim().removePrefix("Bìa truyện ").trim()
                        .takeIf { it.isNotBlank() }
                    ?: a.text().trim()
                if (title.isBlank() || title.length < 2) continue

                stories.add(
                    CatalogStory(
                        url = href,
                        title = title,
                        coverUrl = coverUrl,
                        isFull = true,
                        chapterCountText = "",
                        genreLabel = genreName
                    )
                )
            }
        }

        val hasNext = doc.selectFirst("a[href*=page=${safePage + 1}]") != null
        CatalogPage(
            stories = stories,
            genres = DEFAULT_GENRES,
            currentPage = safePage,
            hasNextPage = hasNext
        )
    }

    suspend fun fetchStoryDetail(
        storyUrl: String,
        fallbackCoverUrl: String? = null
    ): RemoteStoryDetail = withContext(Dispatchers.IO) {
        val html = fetchPageHtml(storyUrl)
        val doc = Jsoup.parse(html, storyUrl)

        val playId = doc.selectFirst("[data-play]")?.attr("data-play")?.trim()
            ?: Regex("data-play=\"(\\d+)\"").find(html)?.groupValues?.getOrNull(1)
            ?: throw IllegalStateException("Không tìm thấy ID phát audio")

        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").trim().ifBlank { "Truyện Audio" }

        val coverUrl = doc.selectFirst("[data-img]")?.attr("data-img")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("article img, main img")?.absUrl("src")?.takeIf { it.isNotBlank() }
            ?: fallbackCoverUrl

        val description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.select("article p, main p").map { it.text().trim() }.filter { it.length > 20 }.joinToString("\n\n")

        val apiReq = Request.Builder()
            .url("$BASE_URL/nghe/$playId")
            .header("User-Agent", CatalogRepository.MOBILE_UA)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Accept", "application/json")
            .header("Referer", storyUrl)
            .build()

        val apiBody = httpClient.newCall(apiReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body?.string() ?: throw IllegalStateException("Phản hồi rỗng")
        }

        val obj = JSONObject(apiBody)
        val by = obj.optString("by", "").trim()
        val finalCover = obj.optString("image", "").trim().takeIf { it.isNotBlank() } ?: coverUrl
        val parts = obj.optJSONArray("parts")
        val chapters = mutableListOf<DownloadableChapter>()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val p = parts.optJSONArray(i) ?: continue
                val partId = p.optLong(0, (i + 1).toLong())
                val partTitle = p.optString(1, "Phần ${i + 1}").ifBlank { "Phần ${i + 1}" }
                val audioPath = p.optString(2, "").trim()
                if (audioPath.isBlank()) continue
                val fullAudioUrl = if (audioPath.startsWith("http")) audioPath else "$BASE_URL$audioPath"
                chapters.add(
                    DownloadableChapter(
                        id = partId,
                        chapterNumber = i + 1,
                        title = partTitle,
                        downloadUrl = fullAudioUrl
                    )
                )
            }
        }

        RemoteStoryDetail(
            url = storyUrl,
            title = title,
            coverUrl = finalCover,
            statusLabel = "FREE",
            genresLabel = by,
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

    companion object {
        const val BASE_URL = "https://truyenaudio.org"
        val DEFAULT_GENRES = listOf(
            GenreOption("all", "Tất cả"),
            GenreOption("truyen-ma", "Truyện ma"),
            GenreOption("ngon-tinh", "Ngôn tình"),
            GenreOption("truyen-doi-thuc", "Đời thực"),
            GenreOption("kiem-hiep", "Kiếm hiệp"),
            GenreOption("tien-hiep", "Tiên hiệp"),
            GenreOption("lich-su", "Lịch sử"),
            GenreOption("trinh-tham", "Trinh thám"),
            GenreOption("van-hoc", "Văn học")
        )
    }
}
