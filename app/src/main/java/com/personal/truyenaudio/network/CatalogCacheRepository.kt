package com.personal.truyenaudio.network

import android.content.Context
import com.personal.truyenaudio.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

data class CachedSourceData(
    val total: Int,
    val genres: List<GenreOption>,
    val stories: List<CatalogStory>
)

data class DailyCatalogSnapshot(
    val updatedAt: String,
    val updatedAtDisplay: String,
    val totalStories: Int,
    val originLabel: String,
    val sources: Map<String, CachedSourceData>
)

data class CachedQueryResult(
    val page: CatalogPage,
    val genresWithCounts: List<GenreOption>,
    val totalMatchingCount: Int,
    val originLabel: String,
    val updatedAtDisplay: String
)

data class CatalogSyncSummary(
    val isLoaded: Boolean,
    val originLabel: String,
    val updatedAtDisplay: String,
    val totalStories: Int
)

class CatalogCacheRepository(context: Context) {

    private val appContext = context.applicationContext
    private val cacheFile = File(appContext.filesDir, "daily_catalog_cache.json")
    private val cachePrefs = appContext.getSharedPreferences("truyen_catalog_cache", Context.MODE_PRIVATE)
    private val loadMutex = Mutex()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var memorySnapshot: DailyCatalogSnapshot? = null

    suspend fun ensureLoaded(forceRefresh: Boolean = false): DailyCatalogSnapshot? =
        withContext(Dispatchers.IO) {
            loadMutex.withLock {
                val now = System.currentTimeMillis()
                val cachedAtMs = cachePrefs.getLong(KEY_CACHED_AT_MS, 0L)
                val isFresh = cachedAtMs > 0L && (now - cachedAtMs) < CACHE_TTL_MS

                if (!forceRefresh) {
                    memorySnapshot?.let { mem ->
                        if (isFresh) return@withLock mem
                    }
                    if (isFresh && cacheFile.exists()) {
                        val parsed = runCatching {
                            parseSnapshot(
                                cacheFile.readText(Charsets.UTF_8),
                                cachePrefs.getString(KEY_ORIGIN_LABEL, "Bộ nhớ đệm") ?: "Bộ nhớ đệm"
                            )
                        }.getOrNull()
                        if (parsed != null && parsed.totalStories > 0) {
                            memorySnapshot = parsed
                            return@withLock parsed
                        }
                    }
                }

                // 1. Try Google Sheet Web App first (if configured & updated with ?action=catalog)
                val sheetBase = BuildConfig.TELEMETRY_URL.trim()
                if (sheetBase.isNotBlank()) {
                    val sep = if (sheetBase.contains('?')) '&' else '?'
                    val sheetUrl = "${sheetBase}${sep}action=catalog"
                    val sheetRaw = fetchText(sheetUrl)
                    val parsedSheet = sheetRaw?.let { parseSnapshot(it, "Google Sheet") }
                    if (parsedSheet != null && parsedSheet.totalStories > 0) {
                        saveToDisk(sheetRaw, parsedSheet)
                        memorySnapshot = parsedSheet
                        return@withLock parsedSheet
                    }
                }

                // 2. Fallback: daily GitHub Actions snapshot on catalog-data branch
                val ghRaw = fetchText(GITHUB_SNAPSHOT_URL)
                val parsedGh = ghRaw?.let { parseSnapshot(it, "Kho đồng bộ hằng ngày") }
                if (parsedGh != null && parsedGh.totalStories > 0) {
                    saveToDisk(ghRaw, parsedGh)
                    memorySnapshot = parsedGh
                    return@withLock parsedGh
                }

                // 3. Offline/error fallback: return stale disk cache if available
                memorySnapshot?.let { return@withLock it }
                if (cacheFile.exists()) {
                    val stale = runCatching {
                        parseSnapshot(
                            cacheFile.readText(Charsets.UTF_8),
                            cachePrefs.getString(KEY_ORIGIN_LABEL, "Bộ nhớ đệm") ?: "Bộ nhớ đệm"
                        )
                    }.getOrNull()
                    if (stale != null && stale.totalStories > 0) {
                        memorySnapshot = stale
                        return@withLock stale
                    }
                }
                null
            }
        }

    fun getLoadedSnapshot(): DailyCatalogSnapshot? = memorySnapshot

    fun getSyncSummary(): CatalogSyncSummary {
        val snap = memorySnapshot
        if (snap != null && snap.totalStories > 0) {
            return CatalogSyncSummary(
                isLoaded = true,
                originLabel = snap.originLabel,
                updatedAtDisplay = snap.updatedAtDisplay,
                totalStories = snap.totalStories
            )
        }
        val storedTotal = cachePrefs.getInt(KEY_TOTAL_STORIES, 0)
        return if (storedTotal > 0 && cacheFile.exists()) {
            CatalogSyncSummary(
                isLoaded = true,
                originLabel = cachePrefs.getString(KEY_ORIGIN_LABEL, "Bộ nhớ đệm") ?: "Bộ nhớ đệm",
                updatedAtDisplay = cachePrefs.getString(KEY_UPDATED_DISPLAY, "") ?: "",
                totalStories = storedTotal
            )
        } else {
            CatalogSyncSummary(
                isLoaded = false,
                originLabel = "",
                updatedAtDisplay = "",
                totalStories = 0
            )
        }
    }

    fun querySourcePage(
        sourceKey: String,
        genreSlug: String,
        status: String,
        sort: String,
        page: Int,
        pageSize: Int = 24,
        isHidden: (CatalogStory) -> Boolean
    ): CachedQueryResult? {
        val snap = memorySnapshot ?: return null
        val src = snap.sources[sourceKey] ?: return null
        if (src.stories.isEmpty()) return null

        val baseStories = src.stories.filter { story ->
            !isHidden(story) && matchesStatus(story, status)
        }

        val genreNames = LinkedHashMap<String, String>()
        for (g in src.genres) {
            if (g.slug.isNotBlank() && g.name.isNotBlank()) {
                genreNames[g.slug] = g.name
            }
        }

        val countsBySlug = LinkedHashMap<String, Int>()
        for (story in baseStories) {
            val seen = HashSet<String>()
            for (slug in story.genreSlugs) {
                val clean = slug.trim()
                if (clean.isBlank() || !seen.add(clean)) continue
                countsBySlug[clean] = (countsBySlug[clean] ?: 0) + 1
            }
        }

        val sortedGenres = countsBySlug.entries
            .filter { it.value > 0 }
            .map { (slug, cnt) ->
                GenreOption(slug = slug, name = genreNames[slug] ?: slug, count = cnt)
            }
            .sortedWith(compareByDescending<GenreOption> { it.count }.thenBy { it.name.lowercase(Locale.ROOT) })

        val genresWithCounts = ArrayList<GenreOption>(sortedGenres.size + 1)
        genresWithCounts.add(GenreOption("", "Tất cả", baseStories.size))
        genresWithCounts.addAll(sortedGenres)

        val selectedGenreName = if (genreSlug.isNotBlank()) {
            genreNames[genreSlug] ?: sortedGenres.firstOrNull { it.slug == genreSlug }?.name.orEmpty()
        } else {
            ""
        }

        val matching = if (genreSlug.isBlank()) {
            baseStories
        } else {
            baseStories.filter { story ->
                story.genreSlugs.any { it.equals(genreSlug, ignoreCase = true) } ||
                    (selectedGenreName.isNotBlank() && story.genreLabel.contains(selectedGenreName, ignoreCase = true))
            }
        }

        val sorted = when (sort) {
            "title_az" -> matching.sortedWith { a, b -> a.title.compareTo(b.title, ignoreCase = true) }
            "chapters" -> matching.sortedByDescending { extractLeadingNumber(it.chapterCountText) }
            else -> matching
        }

        val safePage = page.coerceAtLeast(1)
        val fromIdx = (safePage - 1) * pageSize
        val toIdx = (fromIdx + pageSize).coerceAtMost(sorted.size)
        val pageStories = if (fromIdx < sorted.size) sorted.subList(fromIdx, toIdx) else emptyList()

        val catalogPage = CatalogPage(
            stories = pageStories,
            genres = genresWithCounts,
            currentPage = safePage,
            hasNextPage = toIdx < sorted.size,
            totalCount = sorted.size
        )

        return CachedQueryResult(
            page = catalogPage,
            genresWithCounts = genresWithCounts,
            totalMatchingCount = sorted.size,
            originLabel = snap.originLabel,
            updatedAtDisplay = snap.updatedAtDisplay
        )
    }

    fun searchAllCached(
        query: String,
        isHidden: (CatalogStory) -> Boolean
    ): List<Pair<String, CatalogStory>> {
        val snap = memorySnapshot ?: return emptyList()
        val normQuery = normalizeSearch(query)
        val tokens = normQuery.split(' ').filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()

        val matches = mutableListOf<Pair<String, CatalogStory>>()
        for ((srcKey, srcData) in snap.sources) {
            for (story in srcData.stories) {
                if (isHidden(story)) continue
                val hay = normalizeSearch("${story.title} ${story.genreLabel} ${story.genreSlugs.joinToString(" ")}")
                if (tokens.all { hay.contains(it) }) {
                    matches.add(srcKey to story)
                }
            }
        }
        return matches
    }

    private fun matchesStatus(story: CatalogStory, status: String): Boolean = when (status) {
        "completed" -> story.isFull
        "ongoing" -> !story.isFull
        else -> true
    }

    private fun extractLeadingNumber(text: String): Int {
        val m = LEADING_NUMBER_REGEX.find(text) ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    private fun normalizeSearch(raw: String): String {
        val nfd = Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return COMBINING_REGEX.replace(nfd, "")
            .replace('đ', 'd')
            .replace(NON_ALNUM_REGEX, " ")
            .replace(WS_REGEX, " ")
            .trim()
    }

    private fun fetchText(url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "TruyenAudio/${BuildConfig.VERSION_NAME}")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    private fun saveToDisk(rawJson: String, parsed: DailyCatalogSnapshot) {
        runCatching {
            val tmp = File(appContext.filesDir, "daily_catalog_cache.json.tmp")
            tmp.writeText(rawJson, Charsets.UTF_8)
            if (cacheFile.exists()) cacheFile.delete()
            if (!tmp.renameTo(cacheFile)) {
                tmp.copyTo(cacheFile, overwrite = true)
                tmp.delete()
            }
            cachePrefs.edit()
                .putLong(KEY_CACHED_AT_MS, System.currentTimeMillis())
                .putString(KEY_ORIGIN_LABEL, parsed.originLabel)
                .putString(KEY_UPDATED_DISPLAY, parsed.updatedAtDisplay)
                .putInt(KEY_TOTAL_STORIES, parsed.totalStories)
                .apply()
        }
    }

    private fun parseSnapshot(rawJson: String, originLabel: String): DailyCatalogSnapshot? {
        return runCatching {
            val root = JSONObject(rawJson)
            if (!root.optBoolean("ok", false)) return@runCatching null
            val sourcesObj = root.optJSONObject("sources") ?: return@runCatching null
            val parsedSources = LinkedHashMap<String, CachedSourceData>()
            var totalCount = 0

            val keys = sourcesObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val sObj = sourcesObj.optJSONObject(key) ?: continue

                val genresList = mutableListOf<GenreOption>()
                val gArr = sObj.optJSONArray("genres") ?: JSONArray()
                for (i in 0 until gArr.length()) {
                    val gObj = gArr.optJSONObject(i) ?: continue
                    val slug = gObj.optString("slug", "").trim()
                    val name = gObj.optString("name", "").trim()
                    val cnt = gObj.optInt("count", -1)
                    if (name.isNotBlank()) {
                        genresList.add(GenreOption(slug, name, cnt))
                    }
                }

                val storiesList = mutableListOf<CatalogStory>()
                val stArr = sObj.optJSONArray("stories") ?: JSONArray()
                for (i in 0 until stArr.length()) {
                    val stObj = stArr.optJSONObject(i) ?: continue
                    val url = stObj.optString("u", "").trim()
                    val title = stObj.optString("t", "").trim()
                    if (url.isBlank() || title.isBlank()) continue
                    val cover = stObj.optString("c", "").trim().takeIf { it.isNotBlank() }
                    val isFull = stObj.optInt("f", 0) != 0 || stObj.optBoolean("f", false)
                    val chText = stObj.optString("ch", "").trim()
                    val genreLabel = stObj.optString("g", "").trim()
                    val slugs = mutableListOf<String>()
                    val gsArr = stObj.optJSONArray("gs")
                    if (gsArr != null) {
                        for (j in 0 until gsArr.length()) {
                            val gs = gsArr.optString(j, "").trim()
                            if (gs.isNotBlank()) slugs.add(gs)
                        }
                    }
                    storiesList.add(
                        CatalogStory(
                            url = url,
                            title = title,
                            coverUrl = cover,
                            isFull = isFull,
                            chapterCountText = chText,
                            genreLabel = genreLabel,
                            genreSlugs = slugs
                        )
                    )
                }

                parsedSources[key] = CachedSourceData(
                    total = storiesList.size,
                    genres = genresList,
                    stories = storiesList
                )
                totalCount += storiesList.size
            }

            if (totalCount <= 0) return@runCatching null
            DailyCatalogSnapshot(
                updatedAt = root.optString("updatedAt", ""),
                updatedAtDisplay = root.optString("updatedAtDisplay", ""),
                totalStories = totalCount,
                originLabel = originLabel,
                sources = parsedSources
            )
        }.getOrNull()
    }

    companion object {
        private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L
        private const val KEY_CACHED_AT_MS = "cached_at_ms"
        private const val KEY_ORIGIN_LABEL = "origin_label"
        private const val KEY_UPDATED_DISPLAY = "updated_display"
        private const val KEY_TOTAL_STORIES = "total_stories"

        private val GITHUB_SNAPSHOT_URL =
            "https://raw.githubusercontent.com/${BuildConfig.GITHUB_REPO}/catalog-data/catalog_index.json"

        private val LEADING_NUMBER_REGEX = Regex("(\\d+)")
        private val COMBINING_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9\\s]")
        private val WS_REGEX = Regex("\\s+")
    }
}
