package com.personal.truyenaudio.network

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.personal.truyenaudio.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

data class DeviceStats(
    val activeCount: Int,
    val totalCount: Int,
    val activeModels: List<String>
)

class DeviceTelemetryManager(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun getDeviceId(): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.trim().orEmpty()
        if (androidId.isNotBlank()) return androidId

        val prefs = context.getSharedPreferences("truyen_device_prefs", Context.MODE_PRIVATE)
        val cached = prefs.getString("fallback_device_id", null)
        if (!cached.isNullOrBlank()) return cached
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString("fallback_device_id", generated).apply()
        return generated
    }

    private fun getDeviceModel(): String {
        val mfg = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val raw = if (model.lowercase(Locale.ROOT).startsWith(mfg.lowercase(Locale.ROOT))) {
            model
        } else {
            "$mfg $model".trim()
        }
        return raw.ifBlank { "Android" }
    }

    suspend fun sendHeartbeatAndFetchStats(): DeviceStats? = withContext(Dispatchers.IO) {
        val url = BuildConfig.TELEMETRY_URL.trim()
        if (url.isBlank()) return@withContext null

        val payload = JSONObject().apply {
            put("deviceId", getDeviceId())
            put("model", getDeviceModel())
            put("version", BuildConfig.VERSION_NAME.substringBefore('-'))
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "TruyenAudio/${BuildConfig.VERSION_NAME}")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@withContext null
            val body = resp.body?.string() ?: return@withContext null
            parseStats(body)
        }
    }

    suspend fun fetchStatsOnly(): DeviceStats? = withContext(Dispatchers.IO) {
        val url = BuildConfig.TELEMETRY_URL.trim()
        if (url.isBlank()) return@withContext null

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "TruyenAudio/${BuildConfig.VERSION_NAME}")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@withContext null
            val body = resp.body?.string() ?: return@withContext null
            parseStats(body)
        }
    }

    private fun parseStats(rawJson: String): DeviceStats? {
        return try {
            val obj = JSONObject(rawJson)
            if (!obj.optBoolean("ok", false)) return null
            val modelsArr = obj.optJSONArray("activeModels")
            val models = mutableListOf<String>()
            if (modelsArr != null) {
                for (i in 0 until modelsArr.length()) {
                    val m = modelsArr.optString(i, "").trim()
                    if (m.isNotBlank()) models.add(m)
                }
            }
            DeviceStats(
                activeCount = obj.optInt("activeCount", 0),
                totalCount = obj.optInt("totalCount", 0),
                activeModels = models
            )
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val WORK_NAME = "truyen_audio_daily_heartbeat"

        fun scheduleDailyHeartbeat(context: Context) {
            if (BuildConfig.TELEMETRY_URL.isBlank()) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<DeviceHeartbeatWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}

class DeviceHeartbeatWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        runCatching {
            DeviceTelemetryManager(applicationContext).sendHeartbeatAndFetchStats()
        }
        return Result.success()
    }
}
