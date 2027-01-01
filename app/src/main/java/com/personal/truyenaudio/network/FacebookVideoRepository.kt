package com.personal.truyenaudio.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class FacebookVideoInfo(
    val canonicalUrl: String,
    val title: String,
    val coverUrl: String?,
    val videoId: String?
)

class FacebookVideoRepository {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun resolveVideoInfo(rawUrl: String): FacebookVideoInfo = withContext(Dispatchers.IO) {
        val cleanUrl = extractFirstUrl(rawUrl) ?: rawUrl.trim()
        val fallbackId = extractFacebookVideoId(cleanUrl)
        try {
            val req = Request.Builder()
                .url(cleanUrl)
                .header("User-Agent", DESKTOP_UA)
                .header(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )
                .header("Accept-Language", "vi-VN,vi;q=0.9,en;q=0.8")
                .header("Sec-Fetch-Mode", "navigate")
                .build()

            client.newCall(req).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val html = if (resp.isSuccessful) {
                    resp.body?.string().orEmpty()
                } else {
                    ""
                }
                if (html.isBlank()) {
                    val id = extractFacebookVideoId(finalUrl) ?: fallbackId
                    return@withContext FacebookVideoInfo(
                        canonicalUrl = finalUrl,
                        title = fallbackTitle(id, finalUrl),
                        coverUrl = null,
                        videoId = id
                    )
                }

                val doc = Jsoup.parse(html)
                val ogUrl = doc.selectFirst("meta[property=og:url]")?.attr("content")?.trim().orEmpty()
                val canonicalLink = doc.selectFirst("link[rel=canonical]")?.attr("href")?.trim().orEmpty()
                val canonicalUrl = when {
                    isFacebookVideoUrl(ogUrl) -> ogUrl
                    isFacebookVideoUrl(canonicalLink) -> canonicalLink
                    else -> finalUrl
                }
                val videoId = extractFacebookVideoId(canonicalUrl)
                    ?: extractFacebookVideoId(finalUrl)
                    ?: fallbackId
                val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
                val ogDesc = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim().orEmpty()
                val title = cleanFacebookTitle(ogTitle, ogDesc, videoId, canonicalUrl)
                val coverUrl = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                    ?.takeIf { it.startsWith("http") && !it.contains("rsrc.php", ignoreCase = true) }

                FacebookVideoInfo(
                    canonicalUrl = canonicalUrl,
                    title = title,
                    coverUrl = coverUrl,
                    videoId = videoId
                )
            }
        } catch (_: Throwable) {
            FacebookVideoInfo(
                canonicalUrl = cleanUrl,
                title = fallbackTitle(fallbackId, cleanUrl),
                coverUrl = null,
                videoId = fallbackId
            )
        }
    }

    suspend fun resolveDirectVideoUrl(rawUrl: String): ResolvedVideoStream? = withContext(Dispatchers.IO) {
        val cleanUrl = extractFirstUrl(rawUrl) ?: rawUrl.trim()
        val canonicalUrl = if (
            cleanUrl.contains("fb.watch/", ignoreCase = true) ||
            cleanUrl.contains("/share/", ignoreCase = true)
        ) {
            resolveVideoInfo(cleanUrl).canonicalUrl
        } else {
            cleanUrl
        }

        val embedUrl = buildEmbedUrl(canonicalUrl, autoplay = false)
        val req = Request.Builder()
            .url(embedUrl)
            .header("User-Agent", MOBILE_UA)
            .header("Accept-Language", "vi-VN,vi;q=0.9,en;q=0.8")
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val html = resp.body?.string().orEmpty()
                if (html.isBlank()) return@use null

                for (key in STREAM_PRIORITY_KEYS) {
                    val regex = Regex("\"$key\"\\s*:\\s*\"([^\"]+)\"")
                    val rawMatch = regex.find(html)?.groupValues?.getOrNull(1) ?: continue
                    val unescaped = unescapeJsonUrl(rawMatch)
                    if (unescaped.startsWith("http://", ignoreCase = true) ||
                        unescaped.startsWith("https://", ignoreCase = true)
                    ) {
                        return@use ResolvedVideoStream(unescaped, null)
                    }
                }
                null
            }
        }.getOrNull()
    }

    suspend fun fetchCatalogForUrl(rawUrl: String): CatalogPage {
        val info = resolveVideoInfo(rawUrl)
        val story = CatalogStory(
            url = info.canonicalUrl,
            title = info.title,
            coverUrl = info.coverUrl,
            isFull = true,
            chapterCountText = "Xem trực tiếp",
            genreLabel = "Facebook"
        )
        return CatalogPage(
            stories = listOf(story),
            genres = YouTubeAudioRepository.SHORT_DRAMA_GENRES,
            currentPage = 1,
            hasNextPage = false
        )
    }

    private fun unescapeJsonUrl(raw: String): String {
        return runCatching {
            JSONObject("{\"u\":\"$raw\"}").getString("u")
        }.getOrElse {
            raw.replace("\\/", "/")
                .replace("\\u0025", "%")
                .replace("\\u0026", "&")
        }
    }

    private fun cleanFacebookTitle(
        ogTitle: String,
        ogDesc: String,
        videoId: String?,
        url: String
    ): String {
        val parts = ogTitle.split('|')
            .map { it.trim() }
            .filter { piece ->
                if (piece.isBlank()) return@filter false
                val lower = piece.lowercase(Locale.ROOT)
                if (lower == "facebook" || lower == "watch" || lower == "reels" || lower == "facebook watch") {
                    return@filter false
                }
                !STATS_PATTERN.containsMatchIn(lower)
            }
        val picked = parts.firstOrNull { it.length >= 2 }
            ?: ogDesc.trim().takeIf { it.isNotBlank() && !it.equals("Facebook", ignoreCase = true) }
        return if (!picked.isNullOrBlank()) {
            picked.take(120)
        } else {
            fallbackTitle(videoId, url)
        }
    }

    private fun fallbackTitle(videoId: String?, url: String): String = when {
        url.contains("/reel", ignoreCase = true) && !videoId.isNullOrBlank() -> "Facebook Reel $videoId"
        !videoId.isNullOrBlank() -> "Video Facebook $videoId"
        else -> "Video Facebook"
    }

    companion object {
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val FIRST_URL_REGEX = Regex("https?://[^\\s<>\"']+")
        private val STATS_PATTERN = Regex(
            "lượt xem|\\bviews?\\b|cảm xúc|\\breactions?\\b|bình luận|\\bcomments?\\b|lượt thích|\\blikes?\\b",
            RegexOption.IGNORE_CASE
        )
        private val VIDEO_PATH_REGEX = Regex(
            "(fb\\.watch/|/reel/|/reels/|/videos/|/share/r/|/share/v/|video\\.php|[?&]v=\\d+)",
            RegexOption.IGNORE_CASE
        )
        private val ID_PATTERNS = listOf(
            Regex("/reel/(\\d+)", RegexOption.IGNORE_CASE),
            Regex("/reels/(\\d+)", RegexOption.IGNORE_CASE),
            Regex("/videos/(?:[^/]+/)?(\\d+)", RegexOption.IGNORE_CASE),
            Regex("[?&]v=(\\d+)", RegexOption.IGNORE_CASE),
            Regex("fb\\.watch/([A-Za-z0-9_-]+)", RegexOption.IGNORE_CASE),
            Regex("/share/[rv]/([A-Za-z0-9_-]+)", RegexOption.IGNORE_CASE)
        )
        private val STREAM_PRIORITY_KEYS = listOf(
            "hd_src_no_ratelimit",
            "hd_src",
            "browser_native_hd_url",
            "playable_url_quality_hd",
            "sd_src_no_ratelimit",
            "sd_src",
            "browser_native_sd_url",
            "playable_url"
        )

        fun extractFirstUrl(text: String): String? {
            val match = FIRST_URL_REGEX.find(text) ?: return null
            return match.value.trimEnd('.', ',', ')', ';', '!', '?', ']')
        }

        fun isFacebookUrl(url: String): Boolean {
            return url.contains("facebook.com/", ignoreCase = true) ||
                url.contains("fb.watch/", ignoreCase = true) ||
                url.contains("fb.com/", ignoreCase = true)
        }

        fun isFacebookVideoUrl(url: String): Boolean {
            return isFacebookUrl(url) && VIDEO_PATH_REGEX.containsMatchIn(url)
        }

        fun extractFacebookVideoId(url: String): String? {
            for (pattern in ID_PATTERNS) {
                val id = pattern.find(url)?.groupValues?.getOrNull(1)
                if (!id.isNullOrBlank()) return id
            }
            return null
        }

        fun buildEmbedUrl(canonicalUrl: String, autoplay: Boolean = true): String {
            val encoded = URLEncoder.encode(canonicalUrl, "UTF-8")
            val base = "https://www.facebook.com/plugins/video.php?href=$encoded&show_text=false"
            return if (autoplay) "$base&autoplay=true&mute=0" else base
        }
    }
}
