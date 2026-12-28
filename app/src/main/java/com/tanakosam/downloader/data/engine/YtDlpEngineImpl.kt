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
import java.net.HttpURLConnection
import java.net.URL
import kotlin.io.copyTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class YtDlpEngineImpl(private val appContext: Context) : YtDlpEngine {

    private val initMutex = Mutex()
    @Volatile private var initialized = false
    private val cookiesFile: File = File(appContext.filesDir, "ytdlp_cookies.txt")
    private val versionMarkerFile: File = File(appContext.filesDir, "ytdlp_version.txt")
    private val installedYtDlpFile: File = File(
        File(appContext.noBackupFilesDir, "youtubedl-android"),
        "yt-dlp/yt-dlp"
    )
    private val jsRuntimeFile: File = File(appContext.applicationInfo.nativeLibraryDir, "libqjs.so")

    override fun isInitialized(): Boolean = initialized

    override fun version(): String? = runCatching {
        versionMarkerFile.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    override suspend fun initialize(): Result<Unit> = withContext(Dispatchers.IO) {
        initMutex.withLock {
            if (initialized) return@withContext Result.success(Unit)
            runCatching {
                YoutubeDL.getInstance().init(appContext)
                installBundledYtDlpIfNeeded()
                FFmpeg.getInstance().init(appContext)
                initialized = true
                Log.i(
                    TAG,
                    "Engine initialized. yt-dlp=${version()} (${installedYtDlpFile.length()} bytes), " +
                        "js=${jsRuntimeFile.absolutePath} exists=${jsRuntimeFile.exists()}"
                )
                Unit
            }.onFailure {
                Log.e(TAG, "Engine init failed", it)
            }
        }
    }

    /**
     * youtubedl-android 0.17.2 ships yt-dlp 2024.09.27, which predates YouTube JS challenge
     * support (--js-runtimes). Replace the library-extracted zipapp with the newer release
     * bundled in assets/ytdlp. A newer version installed through the in-app updater (tracked
     * in ytdlp_version.txt) is left untouched.
     */
    private fun installBundledYtDlpIfNeeded() {
        val installedVersion = version()
        val needsInstall = !installedYtDlpFile.exists() ||
            installedYtDlpFile.length() < 1_000_000L ||
            installedVersion.isNullOrBlank() ||
            isVersionNewer(BUNDLED_YTDLP_VERSION, installedVersion)
        if (!needsInstall) {
            Log.i(TAG, "Keeping installed yt-dlp $installedVersion (bundled $BUNDLED_YTDLP_VERSION)")
            return
        }
        installedYtDlpFile.parentFile?.mkdirs()
        val tmp = File(installedYtDlpFile.parentFile, "yt-dlp.new")
        appContext.assets.open(BUNDLED_YTDLP_ASSET).use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output) }
        }
        if (installedYtDlpFile.exists()) installedYtDlpFile.delete()
        if (!tmp.renameTo(installedYtDlpFile)) {
            tmp.copyTo(installedYtDlpFile, overwrite = true)
            tmp.delete()
        }
        versionMarkerFile.writeText(BUNDLED_YTDLP_VERSION)
        Log.i(TAG, "Installed bundled yt-dlp $BUNDLED_YTDLP_VERSION (${installedYtDlpFile.length()} bytes)")
    }

    private fun isVersionNewer(candidate: String, current: String): Boolean {
        val a = candidate.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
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
            request.addOption("--no-js-runtimes")
            request.addOption("--js-runtimes", "quickjs:${jsRuntimeFile.absolutePath}")
        }
    }

    private fun mapToMeta(url: String, info: VideoInfo): VideoMeta {
        val durationSec = info.duration?.toLong()?.takeIf { it > 0 }
        val raw = info.formats ?: emptyList()
        val formats = resolveUnknownSizes(buildDownloadOptions(raw, durationSec), raw)
        return VideoMeta(
            url = url,
            id = info.id,
            title = info.title?.takeIf { it.isNotBlank() } ?: "Untitled",
            thumbnail = info.thumbnail,
            uploader = info.uploader,
            durationSeconds = durationSec,
            formats = formats
        )
    }

    /**
     * Turns yt-dlp's raw formats into ready-to-download options:
     *  - for every resolution: one MP4 option (H.264 + AAC when available) plus, when a
     *    separate WebM video stream exists, one WebM option (VP9/AV1 + Opus). Every video
     *    option contains both video and audio, either as a single combined format or as an
     *    explicit video + audio merge pair.
     *  - one audio-only option (converted to the preferred audio format at download time)
     * fileSizeBytes is the size of the final file (actual, or estimated from bitrate/duration).
     */
    private fun buildDownloadOptions(raw: List<VideoFormat>, durationSec: Long?): List<FormatOption> {
        val usable = raw.filter { !it.formatId.isNullOrBlank() }
        val audioOnly = usable.filter { isAudioOnlyFormat(it) }
        val combined = usable.filter { isCombinedFormat(it) }
        val videoOnly = usable.filter { isVideoOnlyFormat(it) }
        val bestAudio = pickBestAudio(audioOnly)
        val bestWebmAudio = pickBestWebmAudio(audioOnly)

        val heights = (combined + videoOnly)
            .mapNotNull { heightOf(it) }
            .distinct()
            .sortedDescending()

        val options = mutableListOf<FormatOption>()
        for (height in heights) {
            val videosAtHeight = videoOnly.filter { heightOf(it) == height }
            val bestVideo = pickBestVideo(videosAtHeight)
            val bestCombined = pickBestVideo(combined.filter { heightOf(it) == height })

            if (bestVideo != null && bestAudio != null) {
                val useWebm = isWebm(bestVideo) && isWebm(bestAudio)
                val (size, estimated) = mergedSize(bestVideo, bestAudio, durationSec)
                options += FormatOption(
                    formatId = (if (useWebm) "mergewebm:" else "merge:") + "${bestVideo.formatId}+${bestAudio.formatId}",
                    label = "${height}p • ${if (useWebm) "WebM" else "MP4"} • Video + Audio",
                    ext = if (useWebm) "webm" else "mp4",
                    height = height,
                    vcodec = bestVideo.vcodec,
                    acodec = bestAudio.acodec,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = estimated
                )
            } else if (bestCombined != null) {
                val (size, estimated) = rawSize(bestCombined, durationSec)
                options += FormatOption(
                    formatId = "single:${bestCombined.formatId}",
                    label = "${height}p • ${containerLabel(bestCombined.ext)} • Video + Audio",
                    ext = bestCombined.ext,
                    height = height,
                    vcodec = bestCombined.vcodec,
                    acodec = bestCombined.acodec,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = estimated
                )
            }

            // Extra WebM option (VP9/AV1 + Opus) when a distinct WebM video stream exists.
            val bestWebmVideo = pickBestWebmVideo(videosAtHeight)
            if (bestWebmVideo != null && bestWebmAudio != null &&
                bestWebmVideo.formatId != bestVideo?.formatId
            ) {
                val (size, estimated) = mergedSize(bestWebmVideo, bestWebmAudio, durationSec)
                options += FormatOption(
                    formatId = "mergewebm:${bestWebmVideo.formatId}+${bestWebmAudio.formatId}",
                    label = "${height}p • WebM • Video + Audio",
                    ext = "webm",
                    height = height,
                    vcodec = bestWebmVideo.vcodec,
                    acodec = bestWebmAudio.acodec,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = estimated
                )
            }
        }

        // Sites that do not report a height: fall back to the best combined or video + audio pair.
        if (options.isEmpty()) {
            val bestCombined = pickBestVideo(combined)
            if (bestCombined != null) {
                val (size, estimated) = rawSize(bestCombined, durationSec)
                options += FormatOption(
                    formatId = "single:${bestCombined.formatId}",
                    label = "Best quality • ${containerLabel(bestCombined.ext)} • Video + Audio",
                    ext = bestCombined.ext,
                    height = bestCombined.height?.takeIf { it > 0 },
                    vcodec = bestCombined.vcodec,
                    acodec = bestCombined.acodec,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = estimated
                )
            } else {
                val bestVideo = pickBestVideo(videoOnly)
                if (bestVideo != null && bestAudio != null) {
                    val useWebm = isWebm(bestVideo) && isWebm(bestAudio)
                    val (size, estimated) = mergedSize(bestVideo, bestAudio, durationSec)
                    options += FormatOption(
                        formatId = (if (useWebm) "mergewebm:" else "merge:") + "${bestVideo.formatId}+${bestAudio.formatId}",
                        label = "Best quality • ${if (useWebm) "WebM" else "MP4"} • Video + Audio",
                        ext = if (useWebm) "webm" else "mp4",
                        height = bestVideo.height?.takeIf { it > 0 },
                        vcodec = bestVideo.vcodec,
                        acodec = bestAudio.acodec,
                        fileSizeBytes = size,
                        isAudioOnly = false,
                        isVideoOnly = false,
                        sizeIsEstimate = estimated
                    )
                }
            }
        }

        if (bestAudio != null) {
            val (size, _) = rawSize(bestAudio, durationSec)
            options += FormatOption(
                formatId = "audio:${bestAudio.formatId}",
                label = "Audio only",
                ext = null,
                height = null,
                vcodec = null,
                acodec = bestAudio.acodec,
                fileSizeBytes = size,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = true // converting to mp3/m4a changes the size slightly
            )
        } else if (options.isEmpty()) {
            // Last resort: formats whose codec fields are missing/unusual (some sites report
            // neither vcodec nor acodec). Treat the best video-ish file as a single option.
            val loose = pickLooseFormat(usable)
            if (loose != null) {
                val h = loose.height?.takeIf { it > 0 }
                val (size, estimated) = rawSize(loose, durationSec)
                options += FormatOption(
                    formatId = "single:${loose.formatId}",
                    label = (if (h != null) "${h}p" else "Best quality") +
                        " • ${containerLabel(loose.ext)} • Video + Audio",
                    ext = loose.ext,
                    height = h,
                    vcodec = loose.vcodec,
                    acodec = loose.acodec,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = estimated
                )
            } else {
                options += FormatOption(
                    formatId = "best",
                    label = "Best available • Video + Audio",
                    ext = null,
                    height = null,
                    vcodec = null,
                    acodec = null,
                    fileSizeBytes = null,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = true
                )
            }
        }
        return options
    }

    /**
     * Some sites (e.g. Instagram) report no size or bitrate at all. For such formats a
     * lightweight HEAD (then ranged GET) request to the direct media URL is made to read
     * Content-Length, so the UI can still show a real file size.
     */
    private fun resolveUnknownSizes(options: List<FormatOption>, raw: List<VideoFormat>): List<FormatOption> {
        if (options.none { it.fileSizeBytes == null }) return options
        val byId = raw.mapNotNull { f -> f.formatId?.let { it to f } }.toMap()
        val cache = HashMap<String, Long?>()

        fun probe(f: VideoFormat): Long? {
            val key = f.url ?: return null
            if (cache.containsKey(key)) return cache[key]
            val len = probeContentLength(f)
            cache[key] = len
            return len
        }

        return options.map { opt ->
            if (opt.fileSizeBytes != null) return@map opt
            val ids = optionFormatIds(opt.formatId)
            if (ids.isEmpty()) return@map opt
            val sizes = ids.map { id -> byId[id]?.let { probe(it) } }
            if (sizes.any { it == null }) {
                opt
            } else {
                opt.copy(
                    fileSizeBytes = sizes.filterNotNull().sum(),
                    // Content-Length is exact for direct files; audio conversion changes the size.
                    sizeIsEstimate = if (opt.isAudioOnly) true else false
                )
            }
        }
    }

    private fun optionFormatIds(formatId: String): List<String> = when {
        formatId.startsWith("mergewebm:") -> formatId.removePrefix("mergewebm:").split("+")
        formatId.startsWith("merge:") -> formatId.removePrefix("merge:").split("+")
        formatId.startsWith("single:") -> listOf(formatId.removePrefix("single:"))
        formatId.startsWith("audio:") -> listOf(formatId.removePrefix("audio:"))
        else -> emptyList()
    }

    private fun openMediaConnection(url: String, f: VideoFormat, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = true
            var hasUserAgent = false
            f.httpHeaders?.forEach { (key, value) ->
                if (key.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
                runCatching { setRequestProperty(key, value) }
            }
            if (!hasUserAgent) {
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
                )
            }
        }

    private fun probeContentLength(f: VideoFormat): Long? {
        val mediaUrl = f.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        // HLS/DASH manifests are not direct files; Content-Length would be meaningless.
        if (!f.manifestUrl.isNullOrBlank()) return null
        return runCatching {
            val head = openMediaConnection(mediaUrl, f, "HEAD")
            try {
                if (head.responseCode in 200..299) {
                    val len = head.contentLengthLong
                    if (len > 0) return@runCatching len
                }
            } finally {
                head.disconnect()
            }
            val get = openMediaConnection(mediaUrl, f, "GET")
            get.setRequestProperty("Range", "bytes=0-0")
            try {
                val code = get.responseCode
                if (code == 206 || code == 200) {
                    val total = get.getHeaderField("Content-Range")
                        ?.substringAfterLast('/')?.trim()?.toLongOrNull()
                    if (total != null && total > 0) return@runCatching total
                    val len = get.contentLengthLong
                    if (code == 200 && len > 0) return@runCatching len
                }
                null
            } finally {
                runCatching { get.inputStream?.close() }
                get.disconnect()
            }
        }.getOrNull()
    }

    private fun codecValue(codec: String?): String? =
        codec?.takeIf { it.isNotBlank() && it != "none" }

    private fun isAudioOnlyFormat(f: VideoFormat): Boolean =
        codecValue(f.vcodec) == null && codecValue(f.acodec) != null

    private fun isCombinedFormat(f: VideoFormat): Boolean =
        codecValue(f.vcodec) != null && codecValue(f.acodec) != null

    private fun isVideoOnlyFormat(f: VideoFormat): Boolean =
        codecValue(f.vcodec) != null && codecValue(f.acodec) == null

    private fun heightOf(f: VideoFormat): Int? = f.height.takeIf { it > 0 }

    private fun containerLabel(ext: String?): String =
        ext?.uppercase()?.takeIf { it.isNotBlank() } ?: "MP4"

    /**
     * Prefers direct (non-HLS) streams (faster and report real file sizes), then H.264/MP4
     * for playback compatibility, then the highest bitrate.
     */
    private fun pickBestVideo(candidates: List<VideoFormat>): VideoFormat? =
        candidates.maxWithOrNull(
            compareBy<VideoFormat> { if (it.manifestUrl.isNullOrBlank()) 1 else 0 }
                .thenBy { containerScore(it.ext) }
                .thenBy { codecScore(it.vcodec) }
                .thenBy { it.tbr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    private fun containerScore(ext: String?): Int = when (ext?.lowercase()) {
        "mp4" -> 3
        "webm" -> 2
        "mov" -> 1
        else -> 0
    }

    private fun codecScore(vcodec: String?): Int {
        val v = vcodec.orEmpty().lowercase()
        return when {
            v.startsWith("avc") || v.startsWith("h264") -> 4
            v.startsWith("hev") || v.startsWith("hvc") || v.startsWith("h265") -> 3
            v.startsWith("vp9") || v.startsWith("vp09") -> 2
            v.startsWith("av01") || v.startsWith("av1") -> 1
            else -> 0
        }
    }

    /** Prefers direct m4a/AAC audio (merges cleanly into MP4), then highest bitrate. */
    private fun pickBestAudio(candidates: List<VideoFormat>): VideoFormat? =
        candidates.maxWithOrNull(
            compareBy<VideoFormat> { if (it.manifestUrl.isNullOrBlank()) 1 else 0 }
                .thenBy { if (it.ext?.lowercase() == "m4a") 1 else 0 }
                .thenBy { if (it.tbr > 0) it.tbr else it.abr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    private val VIDEO_EXTS = setOf("mp4", "webm", "mov", "mkv", "flv", "3gp")

    /** Fallback for sites whose formats lack codec metadata: best real video container. */
    private fun pickLooseFormat(candidates: List<VideoFormat>): VideoFormat? =
        candidates.filter { it.ext?.lowercase() in VIDEO_EXTS && !isAudioOnlyFormat(it) }
            .maxWithOrNull(
                compareBy<VideoFormat> { if (it.manifestUrl.isNullOrBlank()) 1 else 0 }
                    .thenBy { containerScore(it.ext) }
                    .thenBy { it.height }
                    .thenBy { it.tbr }
                    .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
            )

    private fun isWebm(f: VideoFormat): Boolean = f.ext?.lowercase() == "webm"

    /** Best WebM (VP9/AV1) video-only stream, preferring direct streams and VP9. */
    private fun pickBestWebmVideo(candidates: List<VideoFormat>): VideoFormat? =
        candidates.filter { isWebm(it) }.maxWithOrNull(
            compareBy<VideoFormat> { if (it.manifestUrl.isNullOrBlank()) 1 else 0 }
                .thenBy { codecScore(it.vcodec) }
                .thenBy { it.tbr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    /** Best WebM (Opus) audio stream, preferring direct streams and highest bitrate. */
    private fun pickBestWebmAudio(candidates: List<VideoFormat>): VideoFormat? =
        candidates.filter { isWebm(it) }.maxWithOrNull(
            compareBy<VideoFormat> { if (it.manifestUrl.isNullOrBlank()) 1 else 0 }
                .thenBy { if (it.tbr > 0) it.tbr else it.abr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    private fun rawSize(f: VideoFormat, durationSec: Long?): Pair<Long?, Boolean> {
        if (f.fileSize > 0L) return f.fileSize to false
        if (f.fileSizeApproximate > 0L) return f.fileSizeApproximate to true
        val kbps = when {
            f.tbr > 0 -> f.tbr
            f.abr > 0 -> f.abr
            else -> 0
        }
        if (kbps > 0 && durationSec != null && durationSec > 0) {
            return (kbps.toLong() * 1000L / 8L * durationSec) to true
        }
        return null to true
    }

    private fun mergedSize(video: VideoFormat, audio: VideoFormat, durationSec: Long?): Pair<Long?, Boolean> {
        if (video.fileSize > 0L && audio.fileSize > 0L) {
            return (video.fileSize + audio.fileSize) to false
        }
        val v = rawSize(video, durationSec).first
        val a = rawSize(audio, durationSec).first
        if (v != null && a != null) return (v + a) to true
        val totalKbps = (if (video.tbr > 0) video.tbr else 0) +
            (if (audio.tbr > 0) audio.tbr else audio.abr)
        if (totalKbps > 0 && durationSec != null && durationSec > 0) {
            return (totalKbps.toLong() * 1000L / 8L * durationSec) to true
        }
        return null to true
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
        const val BUNDLED_YTDLP_VERSION = "2026.12.12"
        private const val BUNDLED_YTDLP_ASSET = "ytdlp"
    }
}
