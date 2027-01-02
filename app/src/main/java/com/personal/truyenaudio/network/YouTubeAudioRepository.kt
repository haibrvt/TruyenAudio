package com.personal.truyenaudio.network

import com.personal.truyenaudio.download.DownloadableChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.ListExtractor
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import okhttp3.OkHttpClient as RawOkHttpClient
import okhttp3.Request as RawRequest
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ResolvedVideoStream(
    val videoUrl: String,
    val audioUrl: String?
)

data class ShortDramaCategory(
    val slug: String,
    val name: String,
    val searchQuery: String
)

class YouTubeAudioRepository {

    private val nextPageCache = ConcurrentHashMap<String, Page>()

    suspend fun fetchCatalog(
        query: String,
        genreSlug: String,
        page: Int
    ): CatalogPage = withContext(Dispatchers.IO) {
        ensureInit()
        val trimmedQuery = query.trim()

        // Allow pasting a direct YouTube video or playlist URL into the search box.
        if (isYouTubeUrl(trimmedQuery)) {
            return@withContext if (trimmedQuery.contains("list=")) {
                val info = PlaylistInfo.getInfo(ServiceList.YouTube, trimmedQuery)
                val story = CatalogStory(
                    url = info.url ?: trimmedQuery,
                    title = info.name.ifBlank { "Playlist YouTube" },
                    coverUrl = info.thumbnails.lastOrNull()?.url,
                    isFull = true,
                    chapterCountText = if (info.streamCount > 0) "${info.streamCount} Tập" else "Danh sách phát",
                    genreLabel = "YouTube • ${info.uploaderName.orEmpty()}".trimEnd(' ', '•')
                )
                CatalogPage(listOf(story), DEFAULT_GENRES, 1, false)
            } else {
                val info = StreamInfo.getInfo(ServiceList.YouTube, trimmedQuery)
                val story = CatalogStory(
                    url = info.url ?: trimmedQuery,
                    title = info.name.ifBlank { "Audio YouTube" },
                    coverUrl = info.thumbnails.lastOrNull()?.url,
                    isFull = true,
                    chapterCountText = formatDurationShort(info.duration),
                    genreLabel = "YouTube • ${info.uploaderName.orEmpty()}".trimEnd(' ', '•')
                )
                CatalogPage(listOf(story), DEFAULT_GENRES, 1, false)
            }
        }

        val searchQuery = when {
            trimmedQuery.isNotBlank() -> trimmedQuery
            genreSlug.isNotBlank() -> {
                if (genreSlug.equals("thao-lac", ignoreCase = true)) {
                    "Thảo Lác truyện audio"
                } else {
                    "truyện audio $genreSlug full"
                }
            }
            else -> "truyện audio full hay"
        }

        val safePage = page.coerceAtLeast(1)
        var effectiveQuery = searchQuery
        var infoPage = fetchSearchItemsPage(searchQuery, safePage)
        var stories = if (infoPage == null) {
            emptyList()
        } else if (trimmedQuery.isNotBlank()) {
            mapSearchItemsDirect(infoPage.items, minDurationSec = 30L, labelPrefix = "YouTube")
        } else {
            groupSearchItems(infoPage.items, minDurationSec = 60L, labelPrefix = "YouTube")
        }

        if (trimmedQuery.isNotBlank() &&
            safePage == 1 &&
            stories.isEmpty() &&
            !trimmedQuery.contains("audio", ignoreCase = true) &&
            !trimmedQuery.contains("truyện", ignoreCase = true) &&
            !trimmedQuery.contains("truyen", ignoreCase = true)
        ) {
            val fallbackQuery = "$trimmedQuery truyện audio"
            val fallbackPage = fetchSearchItemsPage(fallbackQuery, 1)
            if (fallbackPage != null) {
                infoPage = fallbackPage
                effectiveQuery = fallbackQuery
                stories = mapSearchItemsDirect(fallbackPage.items, minDurationSec = 30L, labelPrefix = "YouTube")
            }
        }

        val next = infoPage?.nextPage
        if (next != null && Page.isValid(next)) {
            nextPageCache[effectiveQuery] = next
        } else {
            nextPageCache.remove(effectiveQuery)
        }

        CatalogPage(
            stories = stories,
            genres = DEFAULT_GENRES,
            currentPage = safePage,
            hasNextPage = infoPage?.hasNextPage() == true
        )
    }

    suspend fun fetchShortDramaCatalog(
        query: String,
        genreSlug: String,
        page: Int
    ): CatalogPage = withContext(Dispatchers.IO) {
        val trimmedQuery = query.trim()
        if (isTikTokUrl(trimmedQuery)) {
            val resolved = resolveTikTokUrl(trimmedQuery)
            val videoId = extractTikTokVideoId(resolved)
            val handle = TIKTOK_HANDLE_REGEX.find(resolved)?.groupValues?.getOrNull(1)
            val title = when {
                !handle.isNullOrBlank() && !videoId.isNullOrBlank() -> "TikTok @$handle ($videoId)"
                !handle.isNullOrBlank() -> "TikTok @$handle"
                !videoId.isNullOrBlank() -> "TikTok Video $videoId"
                else -> "Video TikTok"
            }
            val story = CatalogStory(
                url = resolved,
                title = title,
                coverUrl = null,
                isFull = true,
                chapterCountText = "Xem trực tiếp",
                genreLabel = "TikTok"
            )
            return@withContext CatalogPage(listOf(story), SHORT_DRAMA_GENRES, 1, false)
        }

        ensureInit()
        if (isYouTubeUrl(trimmedQuery)) {
            val cat = fetchCatalog(trimmedQuery, "", 1)
            val tagged = cat.stories.map { story ->
                val cleanGenre = story.genreLabel.trim()
                val newGenre = when {
                    cleanGenre.startsWith("YouTube", ignoreCase = true) ->
                        "Phim ngắn" + cleanGenre.substring("YouTube".length)
                    cleanGenre.isBlank() -> "Phim ngắn"
                    else -> cleanGenre
                }
                story.copy(genreLabel = newGenre)
            }
            return@withContext cat.copy(stories = tagged, genres = SHORT_DRAMA_GENRES)
        }

        val selectedCategory = if (genreSlug.isNotBlank()) {
            SHORT_DRAMA_CATEGORIES.firstOrNull { it.slug.equals(genreSlug, ignoreCase = true) }
        } else {
            null
        }
        val searchQuery = when {
            trimmedQuery.isNotBlank() -> trimmedQuery
            selectedCategory != null -> selectedCategory.searchQuery
            genreSlug.isNotBlank() -> "phim ngắn $genreSlug thuyết minh full"
            else -> "phim ngắn trung quốc thuyết minh full"
        }

        val safePage = page.coerceAtLeast(1)
        val labelPrefix = if (selectedCategory != null) {
            "Phim ngắn • ${selectedCategory.name}"
        } else {
            "Phim ngắn"
        }
        var effectiveQuery = searchQuery
        var infoPage = fetchSearchItemsPage(searchQuery, safePage)
        var stories = if (infoPage == null) {
            emptyList()
        } else if (trimmedQuery.isNotBlank()) {
            mapSearchItemsDirect(infoPage.items, minDurationSec = 20L, labelPrefix = "Phim ngắn")
        } else {
            groupSearchItems(infoPage.items, minDurationSec = 30L, labelPrefix = labelPrefix)
        }

        if (trimmedQuery.isNotBlank() &&
            safePage == 1 &&
            stories.isEmpty() &&
            !trimmedQuery.contains("phim", ignoreCase = true) &&
            !trimmedQuery.contains("drama", ignoreCase = true)
        ) {
            val fallbackQuery = "$trimmedQuery phim ngắn"
            val fallbackPage = fetchSearchItemsPage(fallbackQuery, 1)
            if (fallbackPage != null) {
                infoPage = fallbackPage
                effectiveQuery = fallbackQuery
                stories = mapSearchItemsDirect(fallbackPage.items, minDurationSec = 20L, labelPrefix = "Phim ngắn")
            }
        }

        val next = infoPage?.nextPage
        if (next != null && Page.isValid(next)) {
            nextPageCache[effectiveQuery] = next
        } else {
            nextPageCache.remove(effectiveQuery)
        }

        CatalogPage(
            stories = stories,
            genres = SHORT_DRAMA_GENRES,
            currentPage = safePage,
            hasNextPage = infoPage?.hasNextPage() == true
        )
    }

    private fun fetchSearchItemsPage(
        searchQuery: String,
        safePage: Int
    ): ListExtractor.InfoItemsPage<InfoItem>? {
        val maxAttempts = if (safePage == 1) 2 else 1
        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            try {
                val extractor = ServiceList.YouTube.getSearchExtractor(searchQuery)
                return if (safePage == 1) {
                    extractor.fetchPage()
                    extractor.initialPage
                } else {
                    val prevNext = nextPageCache[searchQuery]
                    if (prevNext != null) {
                        extractor.getPage(prevNext)
                    } else {
                        extractor.fetchPage()
                        extractor.initialPage
                    }
                }
            } catch (_: SearchExtractor.NothingFoundException) {
                return null
            } catch (e: ReCaptchaException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < maxAttempts && (e is ExtractionException || e is IOException)) {
                    runCatching { YoutubeParsingHelper.resetClientVersion() }
                } else {
                    throw e
                }
            }
        }
        throw lastError ?: ExtractionException("Không thể tìm kiếm YouTube")
    }

    suspend fun resolveTikTokUrl(rawUrl: String): String = withContext(Dispatchers.IO) {
        val clean = rawUrl.trim()
        if (!clean.contains("vt.tiktok.com", ignoreCase = true) &&
            !clean.contains("vm.tiktok.com", ignoreCase = true)
        ) {
            return@withContext clean
        }
        runCatching {
            val client = RawOkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
            val req = RawRequest.Builder()
                .url(clean)
                .header("User-Agent", DESKTOP_UA)
                .build()
            client.newCall(req).execute().use { resp ->
                resp.request.url.toString()
            }
        }.getOrDefault(clean)
    }

    private fun mapSearchItemsDirect(
        items: List<InfoItem>,
        minDurationSec: Long = 30L,
        labelPrefix: String = "YouTube"
    ): List<CatalogStory> {
        val result = mutableListOf<CatalogStory>()
        for (item in items) {
            when (item) {
                is StreamInfoItem -> {
                    if (item.streamType == StreamType.LIVE_STREAM ||
                        item.streamType == StreamType.AUDIO_LIVE_STREAM
                    ) {
                        continue
                    }
                    if (item.duration > 0L && item.duration < minDurationSec) continue
                    val url = item.url?.takeIf { it.isNotBlank() } ?: continue
                    val title = item.name?.takeIf { it.isNotBlank() } ?: continue
                    result.add(
                        CatalogStory(
                            url = url,
                            title = title,
                            coverUrl = item.thumbnails.lastOrNull()?.url,
                            isFull = true,
                            chapterCountText = formatDurationShort(item.duration),
                            genreLabel = "$labelPrefix • ${item.uploaderName.orEmpty()}".trimEnd(' ', '•')
                        )
                    )
                }
                is PlaylistInfoItem -> {
                    mapItemToCatalogStory(item, minDurationSec, labelPrefix)?.let { result.add(it) }
                }
            }
        }
        return result
    }

    private fun groupSearchItems(
        items: List<InfoItem>,
        minDurationSec: Long = 60L,
        labelPrefix: String = "YouTube"
    ): List<CatalogStory> {
        val result = mutableListOf<CatalogStory>()
        val playlists = items.filterIsInstance<PlaylistInfoItem>()
        for (pl in playlists) {
            mapItemToCatalogStory(pl, minDurationSec, labelPrefix)?.let { result.add(it) }
        }

        val streams = items.filterIsInstance<StreamInfoItem>()
            .filter { it.duration > minDurationSec && !it.url.isNullOrBlank() && it.name.isNotBlank() }

        val groups = mutableListOf<MutableList<StreamInfoItem>>()
        for (s in streams) {
            val base = extractBaseStoryTitle(s.name)
            val uploader = s.uploaderName.orEmpty().trim().lowercase(Locale.ROOT)
            val matchedGroup = if (base.length >= 8) {
                groups.firstOrNull { grp ->
                    val first = grp.first()
                    val firstUploader = first.uploaderName.orEmpty().trim().lowercase(Locale.ROOT)
                    val sameUploader = uploader.isBlank() || firstUploader.isBlank() || uploader == firstUploader
                    sameUploader && isSameStory(base, extractBaseStoryTitle(first.name))
                }
            } else {
                null
            }
            if (matchedGroup != null) {
                matchedGroup.add(s)
            } else {
                groups.add(mutableListOf(s))
            }
        }

        for (grp in groups) {
            if (grp.size == 1) {
                mapItemToCatalogStory(grp[0], minDurationSec, labelPrefix)?.let { result.add(it) }
            } else {
                val sorted = grp.sortedWith(
                    compareBy<StreamInfoItem> { extractEpisodeNumber(it.name) }
                        .thenBy { it.name.lowercase(Locale.ROOT) }
                )
                val first = sorted.first()
                val baseTitle = extractBaseStoryTitle(first.name).ifBlank { first.name }
                result.add(
                    CatalogStory(
                        url = first.url!!,
                        title = baseTitle,
                        coverUrl = first.thumbnails.lastOrNull()?.url,
                        isFull = true,
                        chapterCountText = "${sorted.size}+ Tập",
                        genreLabel = "$labelPrefix • ${first.uploaderName.orEmpty()}".trimEnd(' ', '•')
                    )
                )
            }
        }
        return result
    }

    suspend fun fetchStoryDetail(
        storyUrl: String,
        fallbackCover: String?,
        labelPrefix: String = "YouTube"
    ): RemoteStoryDetail = withContext(Dispatchers.IO) {
        ensureInit()
        if (storyUrl.contains("list=")) {
            val info = PlaylistInfo.getInfo(ServiceList.YouTube, storyUrl)
            val chapters = mutableListOf<DownloadableChapter>()
            val seen = HashSet<String>()

            fun appendItems(items: List<StreamInfoItem>) {
                for (item in items) {
                    val url = item.url ?: continue
                    if (!seen.add(url)) continue
                    val idx = chapters.size + 1
                    chapters.add(
                        DownloadableChapter(
                            id = idx.toLong(),
                            chapterNumber = idx,
                            title = item.name.ifBlank { "Tập $idx" },
                            downloadUrl = "yt://$url"
                        )
                    )
                }
            }

            appendItems(info.relatedItems)
            var nextPage = info.nextPage
            var extraPages = 0
            while (nextPage != null && Page.isValid(nextPage) && extraPages < 2) {
                val more = runCatching {
                    PlaylistInfo.getMoreItems(ServiceList.YouTube, storyUrl, nextPage)
                }.getOrNull() ?: break
                appendItems(more.items)
                nextPage = more.nextPage
                extraPages++
            }

            RemoteStoryDetail(
                url = info.url ?: storyUrl,
                title = info.name.ifBlank { "Playlist YouTube" },
                coverUrl = info.thumbnails.lastOrNull()?.url ?: fallbackCover,
                statusLabel = "FULL",
                genresLabel = "$labelPrefix • ${info.uploaderName.orEmpty()}".trimEnd(' ', '•'),
                listensLabel = "${chapters.size} tập",
                description = info.description?.content.orEmpty(),
                chapters = chapters
            )
        } else {
            val info = StreamInfo.getInfo(ServiceList.YouTube, storyUrl)
            val canonicalUrl = info.url ?: storyUrl
            val uploader = info.uploaderName.orEmpty().trim()
            val uploaderLower = uploader.lowercase(Locale.ROOT)
            val baseTitle = extractBaseStoryTitle(info.name)
            val durationLabel = formatDurationShort(info.duration)

            val episodeByVideoId = LinkedHashMap<String, Pair<String, String>>()
            fun addEpisode(rawUrl: String?, rawTitle: String?) {
                val url = rawUrl?.trim()?.takeIf { it.isNotBlank() } ?: return
                val title = rawTitle?.trim()?.takeIf { it.isNotBlank() } ?: return
                val vid = extractVideoId(url) ?: url
                if (!episodeByVideoId.containsKey(vid)) {
                    episodeByVideoId[vid] = url to title
                }
            }

            addEpisode(canonicalUrl, info.name)

            if (baseTitle.length >= 8) {
                val relatedItems = info.relatedItems
                val matchingPlaylists = mutableListOf<PlaylistInfoItem>()
                val minDurationSec = if (labelPrefix == "Phim ngắn") 30L else 60L

                fun considerStream(item: StreamInfoItem) {
                    if (item.duration <= minDurationSec) return
                    val itemUploader = item.uploaderName.orEmpty().trim().lowercase(Locale.ROOT)
                    if (uploaderLower.isNotBlank() && itemUploader.isNotBlank() && itemUploader != uploaderLower) return
                    if (isSameStory(baseTitle, extractBaseStoryTitle(item.name))) {
                        addEpisode(item.url, item.name)
                    }
                }

                for (item in relatedItems) {
                    when (item) {
                        is StreamInfoItem -> considerStream(item)
                        is PlaylistInfoItem -> {
                            val plUploader = item.uploaderName.orEmpty().trim().lowercase(Locale.ROOT)
                            val sameUploader = uploaderLower.isBlank() || plUploader.isBlank() || plUploader == uploaderLower
                            if (sameUploader && isSameStory(baseTitle, extractBaseStoryTitle(item.name))) {
                                matchingPlaylists.add(item)
                            }
                        }
                    }
                }

                // Search YouTube for sibling episodes from the same channel.
                runCatching {
                    val q = if (uploader.isNotBlank()) "$baseTitle $uploader" else baseTitle
                    val extractor = ServiceList.YouTube.getSearchExtractor(q)
                    extractor.fetchPage()
                    val firstPage = extractor.initialPage
                    var matchCount = 0
                    for (item in firstPage.items) {
                        when (item) {
                            is StreamInfoItem -> {
                                val before = episodeByVideoId.size
                                considerStream(item)
                                if (episodeByVideoId.size > before) matchCount++
                            }
                            is PlaylistInfoItem -> {
                                val plUploader = item.uploaderName.orEmpty().trim().lowercase(Locale.ROOT)
                                val sameUploader = uploaderLower.isBlank() || plUploader.isBlank() || plUploader == uploaderLower
                                if (sameUploader && isSameStory(baseTitle, extractBaseStoryTitle(item.name))) {
                                    matchingPlaylists.add(item)
                                }
                            }
                        }
                    }
                    if (matchCount >= 5 && firstPage.hasNextPage()) {
                        val nextPage = firstPage.nextPage
                        if (nextPage != null && Page.isValid(nextPage)) {
                            val page2 = extractor.getPage(nextPage)
                            for (item in page2.items) {
                                if (item is StreamInfoItem) considerStream(item)
                            }
                        }
                    }
                }

                // Expand the first matching playlist if available (often has EVERY episode cleanly).
                val bestPlaylist = matchingPlaylists.firstOrNull { !it.url.isNullOrBlank() }
                if (bestPlaylist != null) {
                    runCatching {
                        val plUrl = bestPlaylist.url!!
                        val plInfo = PlaylistInfo.getInfo(ServiceList.YouTube, plUrl)
                        for (item in plInfo.relatedItems) {
                            addEpisode(item.url, item.name)
                        }
                        var np = plInfo.nextPage
                        var extra = 0
                        while (np != null && Page.isValid(np) && extra < 2) {
                            val more = PlaylistInfo.getMoreItems(ServiceList.YouTube, plUrl, np)
                            for (item in more.items) {
                                addEpisode(item.url, item.name)
                            }
                            np = more.nextPage
                            extra++
                        }
                    }
                }
            }

            val sortedEpisodes = episodeByVideoId.values.toList().sortedWith(
                compareBy<Pair<String, String>> { extractEpisodeNumber(it.second) }
                    .thenBy { it.second.lowercase(Locale.ROOT) }
            )
            val chapters = sortedEpisodes.mapIndexed { idx, (epUrl, epTitle) ->
                DownloadableChapter(
                    id = (idx + 1).toLong(),
                    chapterNumber = idx + 1,
                    title = epTitle,
                    downloadUrl = "yt://$epUrl"
                )
            }
            val displayTitle = if (chapters.size > 1 && baseTitle.length >= 8) {
                baseTitle
            } else {
                info.name.ifBlank { if (labelPrefix == "Phim ngắn") "Phim ngắn" else "Audio YouTube" }
            }
            val listensText = if (chapters.size > 1) "${chapters.size} tập" else durationLabel

            RemoteStoryDetail(
                url = canonicalUrl,
                title = displayTitle,
                coverUrl = info.thumbnails.lastOrNull()?.url ?: fallbackCover,
                statusLabel = "FULL",
                genresLabel = "$labelPrefix • $uploader".trimEnd(' ', '•'),
                listensLabel = listensText,
                description = info.description?.content.orEmpty(),
                chapters = chapters
            )
        }
    }

    suspend fun resolveDirectAudioUrl(ytUrl: String): Pair<String, String> = withContext(Dispatchers.IO) {
        ensureInit()
        val videoUrl = ytUrl.removePrefix("yt://").trim()
        val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
        val audioStreams = info.audioStreams.filter { !it.content.isNullOrBlank() }
        val preferred = audioStreams
            .filter { it.format?.suffix.equals("m4a", ignoreCase = true) }
            .maxByOrNull { it.averageBitrate }
            ?: audioStreams.maxByOrNull { it.averageBitrate }
            ?: throw IllegalStateException("Không tìm thấy luồng âm thanh YouTube cho video này")

        val ext = preferred.format?.suffix?.takeIf { it.isNotBlank() } ?: "m4a"
        Pair(preferred.content, ext)
    }

    suspend fun resolveDirectVideoStream(ytUrl: String): ResolvedVideoStream = withContext(Dispatchers.IO) {
        ensureInit()
        val videoUrl = ytUrl.removePrefix("yt://").trim()
        val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)

        val progressive = info.videoStreams.filter { !it.content.isNullOrBlank() }
        val goodProg = progressive
            .filter { it.height >= 720 || it.getResolution().contains("720") }
            .maxByOrNull { it.height }
        if (goodProg != null) {
            return@withContext ResolvedVideoStream(goodProg.content, null)
        }

        val videoOnly = info.videoOnlyStreams.filter { !it.content.isNullOrBlank() }
        val audioOnly = info.audioStreams.filter { !it.content.isNullOrBlank() }
        val bestVideo = videoOnly
            .filter { it.height in 360..720 }
            .sortedWith(
                compareByDescending<org.schabi.newpipe.extractor.stream.VideoStream> {
                    it.format?.suffix.equals("mp4", ignoreCase = true)
                }.thenByDescending { it.height }
            )
            .firstOrNull()
        val bestAudio = audioOnly
            .filter { it.format?.suffix.equals("m4a", ignoreCase = true) }
            .maxByOrNull { it.averageBitrate }
            ?: audioOnly.maxByOrNull { it.averageBitrate }
        if (bestVideo != null && bestAudio != null) {
            return@withContext ResolvedVideoStream(bestVideo.content, bestAudio.content)
        }

        val fallbackProg = progressive.maxByOrNull { it.height }
            ?: throw IllegalStateException("Không tìm thấy luồng video YouTube")
        ResolvedVideoStream(fallbackProg.content, null)
    }

    private fun mapItemToCatalogStory(
        item: InfoItem,
        minDurationSec: Long = 60L,
        labelPrefix: String = "YouTube"
    ): CatalogStory? {
        return when (item) {
            is StreamInfoItem -> {
                if (item.duration <= minDurationSec) return null
                val url = item.url ?: return null
                CatalogStory(
                    url = url,
                    title = item.name.ifBlank { return null },
                    coverUrl = item.thumbnails.lastOrNull()?.url,
                    isFull = true,
                    chapterCountText = formatDurationShort(item.duration),
                    genreLabel = "$labelPrefix • ${item.uploaderName.orEmpty()}".trimEnd(' ', '•')
                )
            }
            is PlaylistInfoItem -> {
                val url = item.url ?: return null
                val countText = if (item.streamCount > 0L) "${item.streamCount} Tập" else "Danh sách phát"
                CatalogStory(
                    url = url,
                    title = item.name.ifBlank { return null },
                    coverUrl = item.thumbnails.lastOrNull()?.url,
                    isFull = true,
                    chapterCountText = countText,
                    genreLabel = "$labelPrefix • ${item.uploaderName.orEmpty()}".trimEnd(' ', '•')
                )
            }
            else -> null
        }
    }

    private fun formatDurationShort(durationSec: Long): String {
        if (durationSec <= 0L) return "Audio"
        val hours = durationSec / 3600L
        val mins = (durationSec % 3600L) / 60L
        return when {
            hours > 0L && mins > 0L -> "${hours}g ${mins}p"
            hours > 0L -> "${hours}g"
            mins > 0L -> "${mins}p"
            else -> "${durationSec}s"
        }
    }

    private class OkHttpNewPipeDownloader : Downloader() {

        private val client = OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        override fun execute(request: Request): Response {
            val builder = okhttp3.Request.Builder()
                .url(request.url())

            var hasUserAgent = false
            for ((key, values) in request.headers()) {
                if (key.equals("User-Agent", ignoreCase = true)) {
                    hasUserAgent = true
                }
                for (value in values) {
                    builder.addHeader(key, value)
                }
            }
            if (!hasUserAgent) {
                builder.header("User-Agent", DESKTOP_UA)
            }

            val data = request.dataToSend()
            val method = request.httpMethod()
            when {
                data != null -> {
                    val contentType = request.headers()["Content-Type"]?.firstOrNull()
                        ?.toMediaTypeOrNull()
                    builder.method(method, data.toRequestBody(contentType))
                }
                method.equals("POST", ignoreCase = true) -> {
                    builder.post(ByteArray(0).toRequestBody(null, 0, 0))
                }
                else -> builder.method(method, null)
            }

            client.newCall(builder.build()).execute().use { resp ->
                if (resp.code == 429) {
                    throw ReCaptchaException("YouTube tạm giới hạn yêu cầu (HTTP 429)", resp.request.url.toString())
                }
                val body = resp.body?.string().orEmpty()
                return Response(
                    resp.code,
                    resp.message,
                    resp.headers.toMultimap(),
                    body,
                    resp.request.url.toString()
                )
            }
        }
    }

    companion object {
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        @Volatile
        private var initialized = false

        private fun ensureInit() {
            if (initialized) return
            synchronized(this) {
                if (!initialized) {
                    NewPipe.init(
                        OkHttpNewPipeDownloader(),
                        Localization.DEFAULT,
                        ContentCountry("VN")
                    )
                    initialized = true
                }
            }
        }

        fun isYouTubeUrl(url: String): Boolean {
            return url.contains("youtube.com/watch", ignoreCase = true) ||
                url.contains("youtu.be/", ignoreCase = true) ||
                url.contains("youtube.com/playlist", ignoreCase = true) ||
                url.contains("youtube.com/shorts/", ignoreCase = true) ||
                url.contains("m.youtube.com/", ignoreCase = true)
        }

        private val TIKTOK_VIDEO_ID_REGEX = Regex("/video/(\\d+)")
        private val TIKTOK_HANDLE_REGEX = Regex("tiktok\\.com/@([^/?#]+)", RegexOption.IGNORE_CASE)

        fun isTikTokUrl(url: String): Boolean {
            return url.contains("tiktok.com/", ignoreCase = true)
        }

        fun extractTikTokVideoId(url: String): String? =
            TIKTOK_VIDEO_ID_REGEX.find(url)?.groupValues?.getOrNull(1)

        val SHORT_DRAMA_CATEGORIES = listOf(
            ShortDramaCategory("tong-tai", "Tổng Tài", "phim ngắn tổng tài thuyết minh full"),
            ShortDramaCategory("ngon-tinh", "Ngôn Tình", "phim ngắn ngôn tình ngọt sủng thuyết minh full"),
            ShortDramaCategory("co-trang", "Cổ Trang", "phim ngắn cổ trang trung quốc thuyết minh full"),
            ShortDramaCategory("xuyen-khong", "Xuyên Không", "phim ngắn xuyên không thuyết minh full"),
            ShortDramaCategory("trung-sinh", "Trùng Sinh", "phim ngắn trùng sinh báo thù thuyết minh full"),
            ShortDramaCategory("nguoc-tam", "Ngược Tâm", "phim ngắn ngược tâm thuyết minh full"),
            ShortDramaCategory("bao-thu", "Báo Thù", "phim ngắn báo thù vả mặt thuyết minh full"),
            ShortDramaCategory("chien-than", "Chiến Thần", "phim ngắn chiến thần đô thị thuyết minh full"),
            ShortDramaCategory("hoc-duong", "Học Đường", "phim ngắn học đường thanh xuân thuyết minh full"),
            ShortDramaCategory("gia-dinh", "Gia Đình", "phim ngắn gia đình cảm động thuyết minh full"),
            ShortDramaCategory("hai-huoc", "Hài Hước", "phim ngắn hài hước vui nhộn full"),
            ShortDramaCategory("hanh-dong", "Hành Động", "phim ngắn hành động võ thuật thuyết minh full"),
            ShortDramaCategory("tien-hiep", "Tiên Hiệp", "phim ngắn tiên hiệp huyền huyễn thuyết minh full"),
            ShortDramaCategory("kinh-di", "Kinh Dị", "phim ngắn kinh dị trinh thám thuyết minh full"),
            ShortDramaCategory("phim-viet", "Phim Việt", "phim ngắn việt nam hay nhất full"),
            ShortDramaCategory("han-thai", "Hàn - Thái", "phim ngắn hàn quốc thái lan vietsub thuyết minh"),
            ShortDramaCategory("hoat-hinh", "Hoạt Hình 3D", "hoạt hình 3d trung quốc thuyết minh full"),
            ShortDramaCategory("silkendrama", "SilkenDrama", "silkendrama phim ngắn vietsub")
        )

        val SHORT_DRAMA_GENRES: List<GenreOption> = SHORT_DRAMA_CATEGORIES.map {
            GenreOption(it.slug, it.name)
        }

        private val EPISODE_NUM_REGEX = Regex(
            "(?:tập|tap|phần|phan|chương|chuong|ep\\.?|p\\.?)\\s*(\\d+)",
            RegexOption.IGNORE_CASE
        )
        private val VIDEO_ID_REGEX = Regex("(?:v=|youtu\\.be/|shorts/)([A-Za-z0-9_-]{11})")
        private val BRACKET_TAG_REGEX = Regex("\\[[^\\]]*]|\\([^)]*\\)")
        private val META_SEGMENT_REGEX = Regex(
            "^\\s*(?:full|truyện\\s*audio|truyen\\s*audio|audio|ngôn\\s*tình|ngon\\s*tinh|tiên\\s*hiệp|tien\\s*hiep|" +
                "xuyên\\s*không|xuyen\\s*khong|xuyên\\s*sách|xuyen\\s*sach|hết|het|end|cuối|cuoi|" +
                "\\d+(?:[.,]\\d+)?\\s*(?:giờ|gio|h|tiếng|tieng|phút|phut|p)|" +
                "(?:tập|tap|phần|phan|chương|chuong|ep\\.?|p\\.?)\\s*\\d+(?:\\s*[-–~]\\s*\\d+)?(?:\\s*(?:cuối|end|full))?)\\s*$",
            RegexOption.IGNORE_CASE
        )
        private val EPISODE_MARKER_REGEX = Regex(
            "\\b(?:tập|tap|phần|phan|chương|chuong|ep\\.?|p\\.?)\\s*\\d+(?:\\s*[-–~]\\s*\\d+)?(?:\\s*(?:cuối|end|full))?",
            RegexOption.IGNORE_CASE
        )
        private val TRAILING_NOISE_REGEX = Regex("\\b(?:full|truyện\\s*audio|truyen\\s*audio|hết|end)\\b", RegexOption.IGNORE_CASE)
        private val COMBINING_MARKS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")

        fun extractVideoId(url: String): String? =
            VIDEO_ID_REGEX.find(url)?.groupValues?.getOrNull(1)

        fun extractEpisodeNumber(rawTitle: String): Int {
            val match = EPISODE_NUM_REGEX.find(rawTitle)
            if (match != null) {
                return match.groupValues[1].toIntOrNull() ?: Int.MAX_VALUE
            }
            val lower = rawTitle.lowercase(Locale.ROOT)
            if (lower.contains("tập cuối") || lower.contains("tap cuoi") || lower.contains("phần cuối")) {
                return Int.MAX_VALUE - 1
            }
            return Int.MAX_VALUE
        }

        fun extractBaseStoryTitle(rawTitle: String): String {
            val withoutBrackets = BRACKET_TAG_REGEX.replace(rawTitle, " ")
            val segments = withoutBrackets.split('|', '•', '/')
                .map { it.trim() }
                .filter { it.isNotBlank() && !META_SEGMENT_REGEX.matches(it) }
            val joined = if (segments.isNotEmpty()) segments.joinToString(" ") else withoutBrackets
            val cleaned = TRAILING_NOISE_REGEX.replace(EPISODE_MARKER_REGEX.replace(joined, " "), " ")
            return cleaned
                .replace(Regex("\\s*[-–—:]+\\s*"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', '-', '–', '—', ':', ',', '.')
        }

        private fun normalizeToTokens(title: String): Pair<String, Set<String>> {
            val decomposed = Normalizer.normalize(title, Normalizer.Form.NFD)
            val ascii = COMBINING_MARKS_REGEX.replace(decomposed, "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            val stop = setOf("tap", "phan", "chuong", "full", "audio", "truyen", "cuoi", "end", "het")
            val tokens = ascii.split(' ').filter { it.length >= 2 && it !in stop }.toSet()
            return ascii to tokens
        }

        fun isSameStory(baseA: String, baseB: String): Boolean {
            if (baseA.isBlank() || baseB.isBlank()) return false
            val (normA, tokA) = normalizeToTokens(baseA)
            val (normB, tokB) = normalizeToTokens(baseB)
            if (normA.isBlank() || normB.isBlank()) return false
            if (normA == normB) return true
            if (normA.length >= 12 && normB.length >= 12 && (normA.contains(normB) || normB.contains(normA))) {
                return true
            }
            if (tokA.size < 3 || tokB.size < 3) return false
            val overlap = tokA.intersect(tokB).size
            if (overlap < 3) return false
            val union = tokA.union(tokB).size.toDouble()
            val minSize = minOf(tokA.size, tokB.size).toDouble()
            return (overlap / union >= 0.65) || (overlap / minSize >= 0.80)
        }

        val DEFAULT_GENRES = listOf(
            GenreOption("tiên hiệp", "Tiên Hiệp"),
            GenreOption("ngôn tình", "Ngôn Tình"),
            GenreOption("xuyên không", "Xuyên Không"),
            GenreOption("kiếm hiệp", "Kiếm Hiệp"),
            GenreOption("đô thị", "Đô Thị"),
            GenreOption("huyền huyễn", "Huyền Huyễn"),
            GenreOption("trinh thám", "Trinh Thám"),
            GenreOption("thao-lac", "Kênh Thảo Lác")
        )
    }
}
