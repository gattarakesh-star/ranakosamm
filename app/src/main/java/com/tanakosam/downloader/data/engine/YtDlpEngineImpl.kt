package com.tanakosam.downloader.data.engine

import android.content.Context
import android.util.Log
import com.tanakosam.downloader.domain.model.FormatOption
import com.tanakosam.downloader.domain.model.VideoMeta
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import kotlin.io.copyTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class YtDlpEngineImpl(private val appContext: Context) : YtDlpEngine {

    private val initMutex = Mutex()
    @Volatile private var initialized = false
    private val cookiesFile: File = File(appContext.filesDir, "ytdlp_cookies.txt")
    private val jsRuntimeFile: File = File(appContext.filesDir, "qjs")

    override fun isInitialized(): Boolean = initialized

    override fun version(): String? = try {
        YoutubeDL.getInstance().versionName(appContext)
    } catch (_: Throwable) {
        null
    }

    override suspend fun initialize(): Result<Unit> = withContext(Dispatchers.IO) {
        initMutex.withLock {
            if (initialized) return@withContext Result.success(Unit)
            runCatching {
                extractAssetIfNeeded("qjs", jsRuntimeFile)
                jsRuntimeFile.setReadable(true, false)
                jsRuntimeFile.setExecutable(true, false)
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                initialized = true
                Log.i(TAG, "Engine initialized. yt-dlp=${version()}, js=${jsRuntimeFile.exists()}")
                Unit
            }.onFailure {
                Log.e(TAG, "Engine init failed", it)
            }
        }
    }

    private fun extractAssetIfNeeded(assetName: String, dest: File) {
        if (dest.exists() && dest.length() > 0) return
        appContext.assets.open(assetName).use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
            }
        }
    }

    override suspend fun getVideoMeta(url: String): Result<VideoMeta> = withContext(Dispatchers.IO) {
        runCatching {
            if (!initialized) {
                val init = initialize()
                init.getOrThrow()
            }
            val request = YoutubeDLRequest(url)
            request.addOption("--dump-single-json")
            request.addOption("--no-playlist")
            request.addOption("--no-warnings")
            request.addOption("--skip-download")
            addCookies(request)
            addJsRuntime(request)
            val info = YoutubeDL.getInstance().getInfo(request)
            mapToMeta(url, info)
        }.onFailure {
            Log.e(TAG, "getVideoMeta failed for $url", it)
        }
    }

    override suspend fun download(
        request: YoutubeDLRequest,
        processId: String,
        onProgress: (DownloadProgress) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (!initialized) {
                initialize().getOrThrow()
            }
            addCookies(request)
            addJsRuntime(request)
            val response = YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                onProgress(
                    DownloadProgress(
                        percent = progress,
                        eta = if (etaInSeconds > 0) formatEta(etaInSeconds) else "",
                        line = line ?: "",
                        speed = extractSpeed(line ?: "")
                    )
                )
            }
            val out = response.out.ifBlank { "Download completed" }
            Log.i(TAG, "Download done: $out")
            out
        }.onFailure {
            Log.e(TAG, "Download failed", it)
        }
    }

    override fun cancel(processId: String): Boolean {
        return runCatching {
            YoutubeDL.getInstance().destroyProcessById(processId)
            true
        }.getOrElse { false }
    }

    override fun setCookies(content: String): Result<Unit> = runCatching {
        cookiesFile.bufferedWriter().use { it.write(content) }
        Log.i(TAG, "Cookies saved to ${cookiesFile.absolutePath}")
    }

    override fun hasCookies(): Boolean = cookiesFile.exists() && cookiesFile.length() > 0

    private fun addCookies(request: YoutubeDLRequest) {
        if (hasCookies()) {
            request.addOption("--cookies", cookiesFile.absolutePath)
        }
    }

    private fun addJsRuntime(request: YoutubeDLRequest) {
        if (jsRuntimeFile.exists() && jsRuntimeFile.length() > 0) {
            request.addOption("--js-runtimes", "quickjs:${jsRuntimeFile.absolutePath}")
        }
    }

    private fun mapToMeta(url: String, info: VideoInfo): VideoMeta {
        val formats = (info.formats ?: emptyList()).mapNotNull { f -> mapFormat(f) }
            .distinctBy { it.formatId }
            .sortedWith(
                compareByDescending<FormatOption> { if (it.isAudioOnly) 0 else 1 }
                    .thenByDescending { it.height ?: 0 }
                    .thenByDescending { it.fileSizeBytes ?: 0L }
            )
        return VideoMeta(
            url = url,
            id = info.id,
            title = info.title?.takeIf { it.isNotBlank() } ?: "Untitled",
            thumbnail = info.thumbnail,
            uploader = info.uploader,
            durationSeconds = info.duration?.toLong(),
            formats = formats
        )
    }

    private fun mapFormat(f: VideoFormat): FormatOption? {
        val formatId = f.formatId ?: return null
        val acodec = f.acodec?.takeIf { it != "none" }
        val vcodec = f.vcodec?.takeIf { it != "none" }
        val isAudioOnly = vcodec == null && acodec != null
        val isVideoOnly = vcodec != null && acodec == null
        val height = f.height
        val ext = f.ext
        val size = f.fileSize ?: f.fileSizeApproximate
        val label = buildLabel(height, ext, isAudioOnly, isVideoOnly, f.formatNote, acodec, vcodec)
        return FormatOption(
            formatId = formatId,
            label = label,
            ext = ext,
            height = height,
            vcodec = vcodec,
            acodec = acodec,
            fileSizeBytes = size?.toLong(),
            isAudioOnly = isAudioOnly,
            isVideoOnly = isVideoOnly
        )
    }

    private fun buildLabel(
        height: Int?,
        ext: String?,
        isAudioOnly: Boolean,
        isVideoOnly: Boolean,
        note: String?,
        acodec: String?,
        vcodec: String?
    ): String {
        val quality = when {
            isAudioOnly -> "Audio only"
            height != null -> "${height}p"
            !note.isNullOrBlank() -> note
            else -> "Unknown quality"
        }
        val parts = mutableListOf(quality)
        if (!ext.isNullOrBlank()) parts += ext.uppercase()
        when {
            isAudioOnly && !acodec.isNullOrBlank() -> parts += acodec
            isVideoOnly -> parts += "video only"
            !vcodec.isNullOrBlank() && !acodec.isNullOrBlank() -> parts += "video+audio"
        }
        return parts.joinToString(" • ")
    }

    private fun formatEta(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun extractSpeed(line: String): String {
        val m = Regex("(\\d+\\.?\\d*\\s*[KMG]i?B/s)").find(line)
        return m?.groupValues?.getOrNull(1).orEmpty()
    }

    companion object {
        private const val TAG = "YtDlpEngine"
    }
}
