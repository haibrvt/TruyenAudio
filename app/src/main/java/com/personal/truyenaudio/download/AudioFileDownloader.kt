package com.personal.truyenaudio.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import com.personal.truyenaudio.R
import com.personal.truyenaudio.data.AppPrefs
import com.personal.truyenaudio.network.CatalogRepository
import com.personal.truyenaudio.network.YouTubeAudioRepository
import com.personal.truyenaudio.offline.EchopCacheManager
import com.personal.truyenaudio.offline.OfflineLibraryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class DownloadableChapter(
    val id: Long,
    val chapterNumber: Int,
    val title: String,
    val downloadUrl: String
)

class AudioFileDownloader(
    private val context: Context,
    private val libraryManager: OfflineLibraryManager,
    private val catalogRepo: CatalogRepository,
    private val echopCacheManager: EchopCacheManager? = null,
    private val youTubeRepo: YouTubeAudioRepository? = null
) {
    init {
        createChannel()
    }

    fun downloadStoryChapters(
        scope: CoroutineScope,
        storyTitle: String,
        coverUrl: String?,
        chapters: List<DownloadableChapter>,
        onProgress: (done: Int, total: Int, currentTitle: String) -> Unit,
        onChapterSaved: () -> Unit,
        onFinished: (savedCount: Int, skippedCount: Int, stopReason: String?) -> Unit,
        useEchopCache: Boolean = false
    ): Job {
        val total = chapters.size
        val activeCache = if (useEchopCache) echopCacheManager else null
        return scope.launch(Dispatchers.IO) {
            var savedCount = 0
            var skippedCount = 0
            var stopReason: String? = null
            var activeTemp: File? = null

            val isTruyenReviewHay = !useEchopCache && chapters.any {
                it.downloadUrl.contains("truyenreviewhay.com", ignoreCase = true)
            }

            try {
                if (isTruyenReviewHay) {
                    catalogRepo.ensureLoggedIn(true)
                }
                if (!useEchopCache) {
                    downloadCoverIfNeeded(storyTitle, coverUrl)
                }

                for ((index, chapter) in chapters.withIndex()) {
                    ensureActive()
                    val displayTitle = chapter.title.ifBlank { "Tập ${chapter.chapterNumber}" }
                    withContext(Dispatchers.Main) {
                        onProgress(index, total, displayTitle)
                    }
                    notifyBatch(
                        if (useEchopCache) {
                            "Đang tải về để phát (${index + 1}/$total): $displayTitle"
                        } else {
                            "Đang tải (${index + 1}/$total): $displayTitle"
                        },
                        index,
                        total,
                        true
                    )

                    val alreadyExists = if (activeCache != null) {
                        activeCache.isChapterCached(storyTitle, chapter.chapterNumber, chapter.title)
                    } else {
                        libraryManager.isChapterDownloaded(storyTitle, chapter.chapterNumber, chapter.title)
                    }
                    if (alreadyExists) {
                        skippedCount++
                        withContext(Dispatchers.Main) {
                            onProgress(index + 1, total, displayTitle)
                        }
                        continue
                    }

                    var attempt = 0
                    var chapterSaved = false
                    val isYtChapter = chapter.downloadUrl.startsWith("yt://")
                    var effectiveUrl = chapter.downloadUrl
                    var ytExtOverride: String? = null
                    if (isYtChapter) {
                        val yt = youTubeRepo
                            ?: throw IllegalStateException("Chưa khởi tạo nguồn YouTube Audio")
                        val (resolvedUrl, ytExt) = yt.resolveDirectAudioUrl(chapter.downloadUrl)
                        effectiveUrl = resolvedUrl
                        ytExtOverride = ytExt
                    }

                    while (attempt < 2 && !chapterSaved) {
                        attempt++
                        val isTrhChapter = effectiveUrl.contains("truyenreviewhay.com", ignoreCase = true)
                        val referer = when {
                            isYtChapter -> "https://www.youtube.com/"
                            isTrhChapter -> AppPrefs.BASE_URL
                            effectiveUrl.contains("truyenaudio.org", ignoreCase = true) -> "https://truyenaudio.org/"
                            effectiveUrl.contains("truyenaudio.sbs", ignoreCase = true) ||
                                effectiveUrl.contains("archive.org", ignoreCase = true) -> "https://truyenaudio.sbs/"
                            effectiveUrl.contains("audiostory.store", ignoreCase = true) -> "https://audiostory.store/"
                            else -> "https://echop.site/"
                        }
                        val req = Request.Builder()
                            .url(effectiveUrl)
                            .header("User-Agent", CatalogRepository.MOBILE_UA)
                            .header("Referer", referer)
                            .build()

                        var needRelogin = false
                        catalogRepo.httpClient.newCall(req).execute().use { resp ->
                            if (resp.code == 429) {
                                stopReason = "Máy chủ tạm giới hạn tải (HTTP 429)"
                                return@use
                            }
                            if (resp.code == 401 || resp.code == 403) {
                                if (isTrhChapter && attempt == 1) {
                                    needRelogin = true
                                } else {
                                    stopReason = if (isTrhChapter) {
                                        "Không có quyền tải (HTTP ${resp.code})"
                                    } else {
                                        "Lỗi tải file (HTTP ${resp.code})"
                                    }
                                }
                                return@use
                            }
                            if (!resp.isSuccessful) {
                                stopReason = "HTTP ${resp.code}"
                                return@use
                            }

                            val finalUrl = resp.request.url.toString()
                            val contentType = resp.header("Content-Type")?.lowercase(Locale.ROOT).orEmpty()
                            if (isTrhChapter && (finalUrl.contains("/login", ignoreCase = true) || contentType.contains("text/html"))) {
                                if (attempt == 1) {
                                    needRelogin = true
                                } else {
                                    stopReason = "Phiên đăng nhập hết hạn, hãy thử lại"
                                }
                                return@use
                            }
                            if (!isTrhChapter && contentType.contains("text/html")) {
                                stopReason = "Liên kết không phải file audio"
                                return@use
                            }

                            val body = resp.body ?: throw IllegalStateException("Nội dung rỗng")
                            val ext = ytExtOverride ?: resolveExtension(
                                effectiveUrl,
                                resp.header("Content-Disposition"),
                                contentType
                            )
                            val targetFile = if (activeCache != null) {
                                activeCache.getExactChapterCacheFile(
                                    storyTitle,
                                    chapter.chapterNumber,
                                    chapter.title,
                                    ext
                                )
                            } else {
                                libraryManager.getExactChapterFile(
                                    storyTitle,
                                    chapter.chapterNumber,
                                    chapter.title,
                                    ext
                                )
                            }
                            val tempFile = File(targetFile.parentFile, ".tmp_${targetFile.name}")
                            activeTemp = tempFile

                            body.byteStream().use { input ->
                                FileOutputStream(tempFile).use { output ->
                                    val buffer = ByteArray(16 * 1024)
                                    while (true) {
                                        ensureActive()
                                        val read = input.read(buffer)
                                        if (read == -1) break
                                        output.write(buffer, 0, read)
                                    }
                                    output.flush()
                                }
                            }

                            if (tempFile.length() == 0L) {
                                tempFile.delete()
                                throw IllegalStateException("Nội dung rỗng")
                            }
                            if (!tempFile.renameTo(targetFile)) {
                                tempFile.copyTo(targetFile, overwrite = true)
                                tempFile.delete()
                            }
                            activeTemp = null
                            chapterSaved = true
                        }

                        if (needRelogin) {
                            if (!catalogRepo.ensureLoggedIn(true)) {
                                stopReason = "Phiên đăng nhập VIP hết hạn"
                                break
                            }
                        } else if (stopReason != null) {
                            break
                        }
                    }

                    if (chapterSaved) {
                        savedCount++
                        withContext(Dispatchers.Main) {
                            onChapterSaved()
                            onProgress(index + 1, total, displayTitle)
                        }
                    } else if (stopReason != null) {
                        break
                    }
                }

                val summary = stopReason ?: "Hoàn tất: đã tải $savedCount tập"
                notifyBatch(summary, total, total, false)
                withContext(Dispatchers.Main) {
                    onFinished(savedCount, skippedCount, stopReason)
                }
            } catch (_: CancellationException) {
                activeTemp?.delete()
                notifyBatch("Đã dừng theo yêu cầu", savedCount, total, false)
                withContext(Dispatchers.Main) {
                    onFinished(savedCount, skippedCount, "Đã dừng theo yêu cầu")
                }
            } catch (t: Throwable) {
                activeTemp?.delete()
                val err = t.message ?: "Lỗi tải file"
                notifyBatch(err, savedCount, total, false)
                withContext(Dispatchers.Main) {
                    onFinished(savedCount, skippedCount, err)
                }
            }
        }
    }

    private fun downloadCoverIfNeeded(storyTitle: String, coverUrl: String?) {
        if (coverUrl.isNullOrBlank() || libraryManager.hasCoverImage(storyTitle)) return
        runCatching {
            val req = Request.Builder()
                .url(coverUrl)
                .header("User-Agent", CatalogRepository.MOBILE_UA)
                .build()
            catalogRepo.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val mime = resp.header("Content-Type")?.lowercase(Locale.ROOT).orEmpty()
                val ext = when {
                    mime.contains("webp") || coverUrl.contains(".webp", ignoreCase = true) -> "webp"
                    mime.contains("png") || coverUrl.contains(".png", ignoreCase = true) -> "png"
                    else -> "jpg"
                }
                val bytes = resp.body?.bytes() ?: return
                if (bytes.isNotEmpty()) {
                    libraryManager.getCoverTargetFile(storyTitle, ext).writeBytes(bytes)
                }
            }
        }
    }

    private fun resolveExtension(url: String, contentDisposition: String?, mimeType: String?): String {
        val fromDisp = contentDisposition?.let { disp ->
            Regex("filename\\*?=(?:UTF-8''|\"?)([^\";]+)", RegexOption.IGNORE_CASE)
                .find(disp)
                ?.groupValues
                ?.getOrNull(1)
                ?.substringAfterLast('.', "")
                ?.lowercase(Locale.ROOT)
        }
        if (!fromDisp.isNullOrBlank() && fromDisp.length in 2..5 && fromDisp != "bin") {
            return fromDisp
        }

        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        val fromMime = if (!mime.isNullOrBlank()) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        } else null
        if (!fromMime.isNullOrBlank() && fromMime != "bin") {
            return fromMime
        }

        val fromUrl = url.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.ROOT)
        val allowed = setOf("mp3", "m4a", "aac", "ogg", "wav", "flac", "opus")
        return if (allowed.contains(fromUrl)) fromUrl else "mp3"
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Tải truyện offline",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun notifyBatch(text: String, done: Int, total: Int, ongoing: Boolean) {
        val nm = context.getSystemService(NotificationManager::class.java)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Tải truyện về máy")
            .setContentText(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
        if (ongoing && total > 0) {
            builder.setProgress(total, done, false)
        } else {
            builder.setProgress(0, 0, false)
        }
        nm.notify(BATCH_NOTIF_ID, builder.build())
    }

    companion object {
        private const val BATCH_NOTIF_ID = 1999
        private const val CHANNEL_ID = "download_channel"
    }
}
