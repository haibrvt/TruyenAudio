package com.personal.truyenaudio.network

import android.content.Context
import android.content.SharedPreferences
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.download.DownloadableChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GenreOption(
    val slug: String,
    val name: String,
    val count: Int = -1
)

data class CatalogStory(
    val url: String,
    val title: String,
    val coverUrl: String?,
    val isFull: Boolean,
    val chapterCountText: String,
    val genreLabel: String,
    val genreSlugs: List<String> = emptyList()
)

data class CatalogPage(
    val stories: List<CatalogStory>,
    val genres: List<GenreOption>,
    val currentPage: Int,
    val hasNextPage: Boolean,
    val totalCount: Int = -1
)

data class RemoteStoryDetail(
    val url: String,
    val title: String,
    val coverUrl: String?,
    val statusLabel: String,
    val genresLabel: String,
    val listensLabel: String,
    val description: String,
    val chapters: List<DownloadableChapter>
)

class PersistentCookieJar(context: Context) : CookieJar {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("truyen_cookies", Context.MODE_PRIVATE)
    private val lock = Any()
    private val cookieStore = LinkedHashMap<String, Cookie>()

    init {
        loadFromPrefs()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            for (cookie in cookies) {
                val key = cookieKey(cookie)
                if (cookie.expiresAt <= now) {
                    cookieStore.remove(key)
                } else {
                    cookieStore[key] = cookie
                }
            }
            saveToPrefs()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            var removed = false
            val it = cookieStore.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.expiresAt <= now) {
                    it.remove()
                    removed = true
                }
            }
            if (removed) saveToPrefs()
            return cookieStore.values.filter { it.matches(url) }
        }
    }

    fun hasSessionCookie(): Boolean {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            return cookieStore.values.any {
                it.expiresAt > now && (
                    it.name.contains("remember_web", ignoreCase = true) ||
                        it.name.contains("session", ignoreCase = true)
                    )
            }
        }
    }

    fun cookieHeaderFor(url: String): String {
        val httpUrl = runCatching { url.toHttpUrl() }.getOrNull() ?: return ""
        val cookies = loadForRequest(httpUrl)
        if (cookies.isEmpty()) return ""
        return cookies.joinToString("; ") { "${it.name}=${it.value}" }
    }

    private fun cookieKey(c: Cookie): String = "${c.domain}|${c.path}|${c.name}"

    private fun loadFromPrefs() {
        val raw = prefs.getString("cookies_json", null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val expiresAt = o.optLong("expiresAt", 0L)
                if (expiresAt <= now) continue
                val builder = Cookie.Builder()
                    .name(o.getString("name"))
                    .value(o.getString("value"))
                    .expiresAt(expiresAt)
                    .path(o.optString("path", "/"))
                val domain = o.getString("domain")
                if (o.optBoolean("hostOnly", false)) {
                    builder.hostOnlyDomain(domain)
                } else {
                    builder.domain(domain)
                }
                if (o.optBoolean("secure", false)) builder.secure()
                if (o.optBoolean("httpOnly", false)) builder.httpOnly()
                val cookie = builder.build()
                cookieStore[cookieKey(cookie)] = cookie
            }
        }
    }

    private fun saveToPrefs() {
        val arr = JSONArray()
        for (c in cookieStore.values) {
            if (!c.persistent) continue
            arr.put(
                JSONObject().apply {
                    put("name", c.name)
                    put("value", c.value)
                    put("expiresAt", c.expiresAt)
                    put("domain", c.domain)
                    put("path", c.path)
                    put("secure", c.secure)
                    put("httpOnly", c.httpOnly)
                    put("hostOnly", c.hostOnly)
                }
            )
        }
        prefs.edit().putString("cookies_json", arr.toString()).apply()
    }
}

class CatalogRepository(
    context: Context,
    private val prefs: AppPrefs
) {
    val cookieJar = PersistentCookieJar(context)
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val loginMutex = Mutex()

    init {
        sharedCookieJar = cookieJar
    }

    @Volatile
    private var cachedGenres: List<GenreOption> = emptyList()

    @Volatile
    var isAuthenticatedSession: Boolean = false
        private set

    suspend fun ensureLoggedIn(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        loginMutex.withLock {
            if (!force && isAuthenticatedSession && cookieJar.hasSessionCookie()) {
                return@withLock true
            }

            val loginPageReq = Request.Builder()
                .url(AppPrefs.LOGIN_URL)
                .header("User-Agent", MOBILE_UA)
                .build()

            val loginPage = runCatching {
                httpClient.newCall(loginPageReq).execute().use { resp ->
                    Triple(resp.code, resp.request.url.toString(), resp.body?.string() ?: "")
                }
            }.getOrNull() ?: return@withLock false

            val (_, finalUrl, html) = loginPage
            if (!finalUrl.contains("/login", ignoreCase = true) && html.isNotBlank()) {
                isAuthenticatedSession = true
                return@withLock true
            }

            val doc = Jsoup.parse(html, AppPrefs.LOGIN_URL)
            if (doc.selectFirst(".g-recaptcha, .cf-turnstile, .h-captcha, iframe[src*=recaptcha], iframe[src*=turnstile]") != null) {
                isAuthenticatedSession = false
                return@withLock false
            }

            val csrfToken = doc.selectFirst("form[action*=/login] input[name=_token], input[name=_token]")
                ?.attr("value")
                .orEmpty()
            if (csrfToken.isBlank()) {
                isAuthenticatedSession = false
                return@withLock false
            }

            val formBody = FormBody.Builder()
                .add("_token", csrfToken)
                .add("login", prefs.vipLogin)
                .add("password", prefs.vipPassword)
                .add("remember", "on")
                .build()

            val loginReq = Request.Builder()
                .url(AppPrefs.LOGIN_URL)
                .header("User-Agent", MOBILE_UA)
                .header("Referer", AppPrefs.LOGIN_URL)
                .header("Origin", "https://www.truyenreviewhay.com")
                .post(formBody)
                .build()

            val loggedIn = runCatching {
                httpClient.newCall(loginReq).execute().use { resp ->
                    val afterUrl = resp.request.url.toString()
                    val afterHtml = resp.body?.string() ?: ""
                    val afterDoc = Jsoup.parse(afterHtml, afterUrl)
                    val stillOnLogin = afterUrl.contains("/login", ignoreCase = true)
                    val hasLoginLink = afterDoc.selectFirst("a[href$=/login]") != null
                    val hasLogout = afterDoc.selectFirst("form[action*=logout], a[href*=logout]") != null
                    !stillOnLogin && (hasLogout || !hasLoginLink)
                }
            }.getOrDefault(false)

            isAuthenticatedSession = loggedIn
            loggedIn
        }
    }

    suspend fun fetchCatalog(
        query: String,
        genreSlug: String,
        status: String,
        sort: String,
        page: Int
    ): CatalogPage = withContext(Dispatchers.IO) {
        val urlBuilder = AppPrefs.STORIES_URL.toHttpUrl().newBuilder()
        if (query.isNotBlank()) urlBuilder.addQueryParameter("search", query.trim())
        if (genreSlug.isNotBlank()) urlBuilder.addQueryParameter("genre", genreSlug)
        if (status.isNotBlank()) urlBuilder.addQueryParameter("status", status)
        if (sort.isNotBlank()) urlBuilder.addQueryParameter("sort", sort)
        if (page > 1) urlBuilder.addQueryParameter("page", page.toString())

        val req = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", MOBILE_UA)
            .build()

        val html = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body?.string() ?: throw IllegalStateException("Phản hồi rỗng")
        }

        val doc = Jsoup.parse(html, AppPrefs.BASE_URL)
        val hasLogout = doc.selectFirst("form[action*=logout], a[href*=logout]") != null
        val hasGuestLogin = doc.selectFirst("a[href$=/login]") != null
        if (hasLogout || !hasGuestLogin) {
            isAuthenticatedSession = true
        }

        val parsedGenres = mutableListOf<GenreOption>()
        doc.select("select[name=genre]").firstOrNull()?.select("option")?.forEach { opt ->
            val value = opt.attr("value").trim()
            val label = opt.text().trim()
            if (value.isNotBlank() && label.isNotBlank()) {
                parsedGenres.add(GenreOption(value, label))
            }
        }
        if (parsedGenres.isNotEmpty()) {
            cachedGenres = parsedGenres
        }

        val seenUrls = HashSet<String>()
        val stories = mutableListOf<CatalogStory>()
        val chapterCountRegex = Regex("(\\d+\\s*Chương)", RegexOption.IGNORE_CASE)
        val fullRegex = Regex("\\bFULL\\b", RegexOption.IGNORE_CASE)

        for (card in doc.select("a[href*=/stories/]")) {
            val href = card.absUrl("href").substringBefore('?').substringBefore('#')
            if (!href.contains("/stories/") || href.contains("/chapters/")) continue
            val img = card.selectFirst("img") ?: continue
            if (!seenUrls.add(href)) continue

            val coverUrl = img.absUrl("src")
                .ifBlank { img.attr("data-src") }
                .takeIf { it.isNotBlank() }

            val title = card.selectFirst("h3, h2, h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: img.attr("alt").trim()
            if (title.isBlank()) continue

            val fullText = card.text()
            val isFull = fullRegex.containsMatchIn(fullText)
            val chapterCount = chapterCountRegex.find(fullText)?.groupValues?.getOrNull(1) ?: ""
            val genreLabel = card.selectFirst("span.text-blue-400")?.text()?.trim() ?: ""

            stories.add(CatalogStory(href, title, coverUrl, isFull, chapterCount, genreLabel))
        }

        val nextPageHref = doc.selectFirst("a[href*=page=${page + 1}]")
        val nextRel = doc.selectFirst("a[rel=next]")
        CatalogPage(
            stories = stories,
            genres = cachedGenres,
            currentPage = page,
            hasNextPage = nextPageHref != null || nextRel != null
        )
    }

    suspend fun fetchStoryDetail(
        storyUrl: String,
        fallbackCoverUrl: String? = null
    ): RemoteStoryDetail = withContext(Dispatchers.IO) {
        ensureLoggedIn(false)
        var doc = Jsoup.parse(fetchPageHtml(storyUrl), storyUrl)

        if (doc.selectFirst("a[href$=/login]") != null &&
            doc.selectFirst("form[action*=logout], a[href*=logout]") == null
        ) {
            if (ensureLoggedIn(true)) {
                doc = Jsoup.parse(fetchPageHtml(storyUrl), storyUrl)
            }
        }

        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().replace(" - Truyện Review Hay", "").trim().ifBlank { "Truyện Audio" }

        val coverUrl = doc.selectFirst("img[src*=/covers/]")?.absUrl("src")?.takeIf { it.isNotBlank() }
            ?: fallbackCoverUrl

        val badgeText = doc.select("span").firstOrNull {
            val t = it.text().trim().uppercase(Locale.ROOT)
            t == "FULL" || t == "ĐANG RA"
        }?.text()?.trim() ?: ""

        val genresLabel = parseGenresFromDetail(doc)

        val listensRegex = Regex("^\\d[\\d.,\\s]*lượt nghe$", RegexOption.IGNORE_CASE)
        val listensLabel = doc.select("span").firstOrNull {
            listensRegex.matches(it.text().trim())
        }?.text()?.trim() ?: ""

        val chapters = parseChaptersFromDoc(doc)
        val description = parseDescriptionFromDetail(doc)
            .ifBlank { parseFirstChapterShortDescription(doc) }

        RemoteStoryDetail(
            url = storyUrl,
            title = title,
            coverUrl = coverUrl,
            statusLabel = badgeText,
            genresLabel = genresLabel,
            listensLabel = listensLabel,
            description = description,
            chapters = chapters
        )
    }

    private fun fetchPageHtml(url: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_UA)
            .build()
        return httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body?.string() ?: throw IllegalStateException("Phản hồi rỗng")
        }
    }

    private fun parseGenresFromDetail(doc: Document): String {
        return doc.select("div.flex.flex-wrap.gap-2.mb-8 a")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" • ")
    }

    private fun parseDescriptionFromDetail(doc: Document): String {
        val sec = doc.select("section").firstOrNull { s ->
            val heading = s.selectFirst("h3, h2")?.text()?.lowercase(Locale.ROOT) ?: ""
            heading.contains("nội dung tóm tắt") ||
                heading.contains("giới thiệu") ||
                heading.contains("mô tả")
        } ?: return ""

        val contentDiv = sec.selectFirst("div.text-gray-300")
            ?: sec.selectFirst("div")
            ?: return ""

        val clone = contentDiv.clone()
        clone.select("div[x-show], button, script, style").remove()
        clone.select("br").append("\\n")
        clone.select("p").append("\\n\\n")

        val rawText = clone.text()
            .replace("\\n", "\n")
            .lines()
            .map { it.trim() }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()

        return if (rawText.isBlank() || rawText == "..." || rawText == "…") "" else rawText
    }

    private fun parseFirstChapterShortDescription(doc: Document): String {
        val section = doc.getElementById("chapters") ?: return ""
        val jsonArrayStr = extractBalancedJsonArray(section.attr("x-data")) ?: return ""
        return runCatching {
            val arr = JSONArray(jsonArrayStr)
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                if (c.isNull("short_description")) continue
                val desc = c.optString("short_description", "").trim()
                if (desc.isNotBlank() && desc != "null" && desc != "..." && desc != "…") {
                    return@runCatching desc
                }
            }
            ""
        }.getOrDefault("")
    }

    private fun parseChaptersFromDoc(doc: Document): List<DownloadableChapter> {
        val result = mutableListOf<DownloadableChapter>()
        val section = doc.getElementById("chapters")
        val jsonArrayStr = extractBalancedJsonArray(section?.attr("x-data"))

        if (!jsonArrayStr.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(jsonArrayStr)
                for (i in 0 until arr.length()) {
                    val c = arr.optJSONObject(i) ?: continue
                    val allowDownload = c.optBoolean("allow_download", false)
                    val hasAudio = c.optBoolean("has_audio", true)
                    val dlUrl = c.optString("download_url", "").trim()
                    if (allowDownload && hasAudio && dlUrl.isNotBlank()) {
                        val chNum = c.optInt("chapter_number", i + 1)
                        val chId = c.optLong("id", chNum.toLong())
                        val chTitle = c.optString("title", "Tập $chNum").ifBlank { "Tập $chNum" }
                        result.add(DownloadableChapter(chId, chNum, chTitle, dlUrl))
                    }
                }
            }
        }

        if (result.isEmpty()) {
            doc.select("#chapters a[href*=/download]").forEachIndexed { idx, a ->
                val href = a.absUrl("href").trim()
                if (href.isNotBlank()) {
                    val title = a.text().trim().ifBlank { "Tập ${idx + 1}" }
                    result.add(DownloadableChapter((idx + 1).toLong(), idx + 1, title, href))
                }
            }
        }

        return result.sortedBy { it.chapterNumber }
    }

    private fun extractBalancedJsonArray(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val start = raw.indexOf('[')
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until raw.length) {
            val ch = raw[i]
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
                        if (depth == 0) return raw.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    companion object {
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        @Volatile
        var sharedCookieJar: PersistentCookieJar? = null
    }
}
