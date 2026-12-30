package com.tanakosam.downloader.data.cloud

import android.content.Context
import android.util.Log
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.data.download.DownloadManager
import com.tanakosam.downloader.data.download.DownloadNaming
import com.tanakosam.downloader.data.download.DownloadStatus
import com.tanakosam.downloader.data.download.DownloadTask
import com.tanakosam.downloader.data.download.service.DownloadService
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Upload to Google Drive (Cloud)" jobs.
 *
 * The phone only talks to the cloud worker configured in Settings (Oracle VM), sending the link,
 * the chosen yt-dlp format arguments, the estimated size and the user's Drive token. The worker
 * decides: small files -> GitHub Actions runners (parallel), big files -> its own Oracle queue.
 * The worker downloads, merges and uploads to the user's Google Drive; the phone only polls a
 * tiny JSON status endpoint, so mobile data usage stays near zero.
 */
object CloudManager {
    private const val TAG = "CloudManager"
    private const val PREFS = "tanakosam_cloud_jobs"
    private const val KEY_JOBS = "jobs"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        loadFromPrefs(ctx)
        _tasks.value
            .filter {
                it.isCloud && (it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING)
            }
            .forEach { t ->
                val jobId = t.cloudJobId
                if (jobId.isNullOrBlank()) {
                    updateTask(t.id) {
                        it.copy(
                            status = DownloadStatus.FAILED,
                            error = "Interrupted (app was closed). Tap Retry.",
                            cloudMessage = null
                        )
                    }
                } else {
                    scope.launch { pollJob(t.id, jobId) }
                }
            }
        persist()
    }

    fun submit(
        context: Context,
        url: String,
        title: String,
        thumbnail: String?,
        formatId: String?,
        formatLabel: String,
        isAudioOnly: Boolean,
        audioFormat: String?,
        sizeHintBytes: Long,
        directExt: String? = null
    ): DownloadTask {
        val ctx = appContext ?: context.applicationContext.also {
            appContext = it
            loadFromPrefs(it)
        }
        val task = DownloadTask(
            id = UUID.randomUUID().toString(),
            url = url,
            title = title,
            thumbnail = thumbnail,
            formatId = formatId,
            formatLabel = formatLabel,
            isAudioOnly = isAudioOnly,
            audioFormat = audioFormat,
            status = DownloadStatus.QUEUED,
            progress = 0f,
            speed = "",
            eta = "",
            createdAt = System.currentTimeMillis(),
            isCloud = true,
            cloudMessage = "Sending to cloud",
            cloudSizeHint = sizeHintBytes.coerceAtLeast(0L),
            cloudDirectExt = directExt
        )
        _tasks.update { listOf(task) + it }
        persist()
        DownloadService.start(ctx)
        scope.launch { startJob(ctx, task) }
        return task
    }

    fun retry(taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        if (!task.isCloud || task.status != DownloadStatus.FAILED) return
        val ctx = appContext ?: return
        val reset = task.copy(
            status = DownloadStatus.QUEUED,
            progress = 0f,
            error = null,
            speed = "",
            eta = "",
            outputPath = null,
            cloudJobId = null,
            cloudRoute = null,
            cloudMessage = "Sending to cloud"
        )
        updateTask(taskId) { reset }
        persist()
        DownloadService.start(ctx)
        scope.launch { startJob(ctx, reset) }
    }

    fun remove(taskId: String) {
        _tasks.update { list -> list.filter { it.id != taskId } }
        persist()
    }

    private suspend fun startJob(ctx: Context, task: DownloadTask) {
        try {
            val settings = TanaKosamApp.instance.settings
            val base = settings.cloudWorkerUrl.trim().trimEnd('/')
            val apiKey = settings.cloudApiKey.trim()
            if (base.isBlank() || !base.startsWith("http")) {
                failTask(task.id, "Cloud worker is not set up. Open Settings → Cloud upload.")
                return
            }
            val driveAuth = readDriveAuth(ctx)
            if (driveAuth == null) {
                failTask(task.id, "Connect Google Drive in Settings first.")
                return
            }
            val isThumbnail = task.formatId == DownloadManager.THUMBNAIL_FORMAT_ID
            if (isThumbnail && task.thumbnail.isNullOrBlank()) {
                failTask(task.id, "No thumbnail available for this video.")
                return
            }
            // Direct media (photo/direct link) is downloaded on the GitHub runner with a plain
            // HTTP request; regular videos/audio/thumbnails use yt-dlp.
            val directUrl = when {
                task.formatId?.startsWith("image:") == true ->
                    task.formatId.removePrefix("image:")
                task.formatId?.startsWith("direct:") == true ->
                    task.formatId.removePrefix("direct:")
                else -> null
            }
            val isDirect = !directUrl.isNullOrBlank()
            val formatArgs = if (isThumbnail || isDirect) {
                emptyList()
            } else {
                DownloadManager.buildYtDlpFormatArgs(
                    task.isAudioOnly, task.formatId, task.audioFormat
                )
            }
            val body = JSONObject().apply {
                put("url", if (isDirect) directUrl else task.url)
                put("title", task.title)
                put("thumbnail_url", task.thumbnail ?: "")
                put("format_id", task.formatId ?: "")
                put("format_label", task.formatLabel)
                put("is_thumbnail", isThumbnail)
                put("is_direct", isDirect)
                put("direct_ext", task.cloudDirectExt ?: "")
                put("audio_only", task.isAudioOnly)
                put("quality", if (task.isAudioOnly) "" else DownloadNaming.qualityFromLabel(task.formatLabel).orEmpty())
                put("cookies", readCookies(ctx))
                put("format_args", JSONArray(formatArgs))
                put("drive_token", JSONObject(driveAuth.tokenJson))
                put("drive_client_id", driveAuth.clientId)
                put("drive_client_secret", driveAuth.clientSecret)
                put("size_hint_bytes", task.cloudSizeHint)
            }
            val (code, obj) = httpJson("POST", "$base/api/jobs", apiKey, body)
            if (code != 200 || obj == null) {
                val msg = obj?.optString("error").orEmpty().ifBlank { "HTTP $code" }
                failTask(task.id, friendlyError(msg, code))
                return
            }
            val jobId = obj.optString("job_id")
            if (jobId.isBlank()) {
                failTask(task.id, "Cloud worker returned no job id")
                return
            }
            val route = obj.optString("route").ifBlank { "oracle" }
            updateTask(task.id) {
                it.copy(
                    cloudJobId = jobId,
                    cloudRoute = route,
                    status = DownloadStatus.QUEUED,
                    progress = maxOf(it.progress, 5f),
                    cloudMessage = if (route == "github") {
                        "Queued on GitHub cloud"
                    } else {
                        "Queued on Oracle cloud"
                    }
                )
            }
            persist()
            pollJob(task.id, jobId)
        } catch (e: Exception) {
            Log.w(TAG, "submit failed", e)
            failTask(task.id, "Cloud worker unreachable: ${e.message ?: "network error"}")
        }
    }

    private suspend fun pollJob(taskId: String, jobId: String) {
        val startedAt = System.currentTimeMillis()
        var notFound = 0
        while (true) {
            val current = _tasks.value.find { it.id == taskId }
            if (current == null || !current.isCloud) return
            if (current.status == DownloadStatus.COMPLETED ||
                current.status == DownloadStatus.FAILED ||
                current.status == DownloadStatus.CANCELED
            ) return
            if (System.currentTimeMillis() - startedAt > 12 * 3600 * 1000L) {
                failTask(taskId, "Cloud job timed out")
                return
            }
            val settings = TanaKosamApp.instance.settings
            val base = settings.cloudWorkerUrl.trim().trimEnd('/')
            val apiKey = settings.cloudApiKey.trim()
            try {
                val (code, obj) = httpJson("GET", "$base/api/jobs/$jobId", apiKey)
                if (code == 200 && obj != null) {
                    notFound = 0
                    applyStatus(taskId, obj)
                } else if (code == 404) {
                    notFound++
                    if (notFound >= 8) {
                        failTask(taskId, "Cloud job was lost (worker restarted?)")
                        return
                    }
                }
            } catch (e: Exception) {
                // transient network error: keep polling quietly
                Log.d(TAG, "poll error: ${e.message}")
            }
            delay(3000)
        }
    }

    private fun applyStatus(taskId: String, obj: JSONObject) {
        val status = obj.optString("status")
        val progress = obj.optDouble("progress", 0.0).toFloat().coerceIn(0f, 100f)
        val message = obj.optString("message")
        val remote = obj.optString("remote_path")
        val route = obj.optString("route")
        when (status) {
            "completed" -> {
                updateTask(taskId) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        progress = 100f,
                        outputPath = remote.ifBlank { "Google Drive: TanaKosam" },
                        error = null,
                        speed = "",
                        eta = "",
                        cloudMessage = message.ifBlank { "Uploaded to Google Drive" },
                        cloudRoute = route.ifBlank { it.cloudRoute }
                    )
                }
                persist()
            }
            "failed" -> {
                failTask(taskId, message.ifBlank { "Cloud job failed" })
            }
            "queued" -> {
                updateTask(taskId) {
                    it.copy(
                        status = DownloadStatus.QUEUED,
                        progress = progress,
                        cloudMessage = message.ifBlank { "Queued" },
                        cloudRoute = route.ifBlank { it.cloudRoute }
                    )
                }
            }
            "downloading", "uploading" -> {
                updateTask(taskId) {
                    // Cloud progress is best-effort: a transient relay fallback to an earlier
                    // status value must never pull the phone's bar backwards.
                    val smooth = if (it.status == DownloadStatus.RUNNING ||
                        it.status == DownloadStatus.QUEUED
                    ) maxOf(it.progress, progress) else progress
                    it.copy(
                        status = DownloadStatus.RUNNING,
                        progress = smooth,
                        cloudMessage = message,
                        cloudRoute = route.ifBlank { it.cloudRoute }
                    )
                }
            }
        }
    }

    private fun failTask(taskId: String, message: String) {
        updateTask(taskId) {
            it.copy(
                status = DownloadStatus.FAILED,
                error = friendlyCloudFailure(message),
                speed = "",
                eta = "",
                cloudMessage = null
            )
        }
        persist()
    }

    private fun friendlyCloudFailure(message: String): String {
        val lower = message.lowercase()
        return when {
            lower.contains("not a bot") || lower.contains("sign in to confirm") ->
                "YouTube blocked the cloud runner (bot check). Add cookies in Settings → Cookies and retry, or download locally."
            lower.contains("no supported javascript") ->
                "Cloud runner could not run YouTube's JavaScript check. Try again or download locally."
            else -> message
        }
    }

    private fun friendlyError(msg: String, code: Int): String = when {
        code == 401 -> "Wrong cloud invite key (Settings → Cloud upload)"
        msg.contains("invite key", true) -> "Wrong cloud invite key (Settings → Cloud upload)"
        msg.contains("WORKER_API_KEY", true) -> "Cloud worker is not configured yet"
        code == 413 || msg.contains("over 10 GB", true) ->
            "File is over 10 GB. Download it locally and upload from Downloads."
        else -> msg
    }

    private fun updateTask(taskId: String, block: (DownloadTask) -> DownloadTask) {
        _tasks.update { list -> list.map { if (it.id == taskId) block(it) else it } }
    }

    // ---- Drive token + persistence ------------------------------------------------

    private data class CloudDriveAuth(
        val tokenJson: String,
        val clientId: String,
        val clientSecret: String
    )

    /** Cookies saved from Settings → Cookies; encrypted and sent to the runner for YouTube. */
    private fun readCookies(ctx: Context): String = runCatching {
        val f = File(ctx.filesDir, "ytdlp_cookies.txt")
        if (!f.exists() || f.length() <= 0L || f.length() > 300_000L) return ""
        f.readText()
    }.getOrDefault("")

    private fun readDriveAuth(ctx: Context): CloudDriveAuth? = runCatching {
        val f = File(ctx.filesDir, "rclone/rclone.conf")
        if (!f.exists()) return null
        val lines = f.readLines()
        val clientId = lines.firstOrNull { it.trim().startsWith("client_id") }
            ?.substringAfter("=")?.trim().orEmpty()
        val clientSecret = lines.firstOrNull { it.trim().startsWith("client_secret") }
            ?.substringAfter("=")?.trim().orEmpty()
        val line = lines.firstOrNull { it.trim().startsWith("token") && it.contains("{") }
            ?: return null
        val json = line.substring(line.indexOf('{'), line.lastIndexOf('}') + 1)
        val obj = JSONObject(json)
        if (obj.optString("access_token").isBlank() && obj.optString("refresh_token").isBlank()) {
            null
        } else {
            CloudDriveAuth(obj.toString(), clientId, clientSecret)
        }
    }.getOrNull()

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun loadFromPrefs(ctx: Context) {
        val raw = prefs(ctx).getString(KEY_JOBS, null) ?: return
        val list = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DownloadTask(
                    id = o.optString("id"),
                    url = o.optString("url"),
                    title = o.optString("title"),
                    thumbnail = o.optString("thumbnail").takeIf { it.isNotBlank() },
                    formatId = o.optString("formatId").takeIf { it.isNotBlank() },
                    formatLabel = o.optString("formatLabel"),
                    isAudioOnly = o.optBoolean("isAudioOnly", false),
                    audioFormat = o.optString("audioFormat").takeIf { it.isNotBlank() },
                    status = runCatching {
                        DownloadStatus.valueOf(o.optString("status"))
                    }.getOrDefault(DownloadStatus.FAILED),
                    progress = o.optDouble("progress", 0.0).toFloat().coerceIn(0f, 100f),
                    speed = o.optString("speed"),
                    eta = o.optString("eta"),
                    downloadedText = o.optString("downloadedText"),
                    outputPath = o.optString("outputPath").takeIf { it.isNotBlank() },
                    error = o.optString("error").takeIf { it.isNotBlank() },
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    isCloud = true,
                    cloudJobId = o.optString("cloudJobId").takeIf { it.isNotBlank() },
                    cloudRoute = o.optString("cloudRoute").takeIf { it.isNotBlank() },
                    cloudMessage = o.optString("cloudMessage").takeIf { it.isNotBlank() },
                    cloudSizeHint = o.optLong("cloudSizeHint", 0L),
                    cloudDirectExt = o.optString("cloudDirectExt").takeIf { it.isNotBlank() }
                )
            }.filter { it.id.isNotBlank() && it.url.isNotBlank() }
        }.getOrDefault(emptyList())
        _tasks.value = list
    }

    private fun persist() {
        val ctx = appContext ?: return
        val arr = JSONArray()
        _tasks.value.forEach { t ->
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("url", t.url)
                    put("title", t.title)
                    put("thumbnail", t.thumbnail ?: "")
                    put("formatId", t.formatId ?: "")
                    put("formatLabel", t.formatLabel)
                    put("isAudioOnly", t.isAudioOnly)
                    put("audioFormat", t.audioFormat ?: "")
                    put("status", t.status.name)
                    put("progress", t.progress.toDouble())
                    put("outputPath", t.outputPath ?: "")
                    put("error", t.error ?: "")
                    put("createdAt", t.createdAt)
                    put("cloudJobId", t.cloudJobId ?: "")
                    put("cloudRoute", t.cloudRoute ?: "")
                    put("cloudMessage", t.cloudMessage ?: "")
                    put("cloudSizeHint", t.cloudSizeHint)
                    put("cloudDirectExt", t.cloudDirectExt ?: "")
                }
            )
        }
        prefs(ctx).edit().putString(KEY_JOBS, arr.toString()).apply()
    }

    private fun httpJson(
        method: String,
        urlStr: String,
        apiKey: String,
        body: JSONObject? = null
    ): Pair<Int, JSONObject?> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10000
            readTimeout = 20000
            if (apiKey.isNotBlank()) setRequestProperty("X-Api-Key", apiKey)
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val obj = runCatching {
                if (text.isNotBlank()) JSONObject(text) else null
            }.getOrNull()
            return code to obj
        } finally {
            conn.disconnect()
        }
    }
}
