package com.tanakosam.downloader.data.engine

import android.content.Context
import android.util.Log
import com.tanakosam.downloader.data.settings.SettingsRepository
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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.copyTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    private val sniffer = StreamSniffer(cookiesFile)

    private data class CachedMeta(val at: Long, val meta: VideoMeta)

    private val metaCache = object : LinkedHashMap<String, CachedMeta>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedMeta>?): Boolean =
            size > META_CACHE_SIZE
    }
    private val cacheLock = Any()

    /** Probed Content-Length per media URL (-1 = probe failed), shared across analyses. */
    private val probeCache = ConcurrentHashMap<String, Long>()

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
        val cleanUrl = url.trim()
        val cacheKey = "$cleanUrl|${defaultAudioFormat()}"
        cacheGet(cacheKey)?.let { return@withContext Result.success(it) }
        runCatching {
            if (!initialized) {
                val init = initialize()
                init.getOrThrow()
            }
            try {
                analyzeWithYtDlp(cleanUrl)
            } catch (primary: Throwable) {
                // Fallback for pages yt-dlp cannot parse (Next.js/JS players with embedded
                // HLS/MP4 URLs, e.g. iplt20.com): sniff the page HTML for a media URL.
                val sniffed = if (cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
                    runCatching { sniffer.sniff(cleanUrl) }.getOrNull()
                } else null
                val fallback = if (sniffed != null && sniffed.candidates.isNotEmpty()) {
                    runCatching { analyzeSniffed(cleanUrl, sniffed) }
                        .onFailure { Log.w(TAG, "sniffed analysis failed: ${it.message}") }
                        .getOrNull()
                } else null
                if (fallback != null) {
                    Log.i(TAG, "Analyzed $cleanUrl via page stream sniffer (${sniffed?.candidates?.size} candidates)")
                    fallback
                } else {
                    throw primary
                }
            }
        }.onSuccess {
            cachePut(cacheKey, it)
        }.onFailure {
            Log.e(TAG, "getVideoMeta failed for $cleanUrl", it)
        }
    }

    private suspend fun analyzeWithYtDlp(targetUrl: String): VideoMeta {
        val info = fetchInfo(targetUrl)
        return mapToMeta(targetUrl, info)
    }

    private fun fetchInfo(targetUrl: String): VideoInfo {
        val request = YoutubeDLRequest(targetUrl)
        request.addOption("--dump-single-json")
        request.addOption("--no-playlist")
        request.addOption("--no-warnings")
        request.addOption("--skip-download")
        addCookies(request)
        addJsRuntime(request)
        return YoutubeDL.getInstance().getInfo(request)
    }

    /**
     * Analyzes a page whose media URL was found by [StreamSniffer]. Tries the top candidates
     * in rank order; the first one yt-dlp can extract wins. When sniffed, the page's own
     * title/thumbnail are preferred over generic playlist metadata.
     */
    private suspend fun analyzeSniffed(originalUrl: String, page: SniffedPage): VideoMeta? {
        var lastError: Throwable? = null
        for (cand in page.candidates) {
            try {
                val info = fetchInfo(cand.url)
                val base = mapToMeta(cand.url, info)
                return base.copy(
                    title = page.title?.takeIf { it.isNotBlank() } ?: base.title,
                    thumbnail = page.thumbnail?.takeIf { it.isNotBlank() } ?: base.thumbnail,
                    uploader = base.uploader?.takeIf { it.isNotBlank() } ?: hostOf(originalUrl),
                    durationSeconds = base.durationSeconds ?: page.durationSeconds
                )
            } catch (e: Throwable) {
                lastError = e
                Log.w(TAG, "sniffed candidate failed (${cand.kind}): ${cand.url.take(120)} -> ${e.message}")
            }
        }

        // Direct MP4 fallback: even when yt-dlp metadata extraction fails, a direct MP4 URL
        // can normally still be downloaded by the generic extractor.
        val directMp4 = page.candidates.firstOrNull { it.kind == MediaKind.MP4 } ?: return null
        val size = probeCachedUrl(directMp4.url)
        Log.w(TAG, "Using direct MP4 fallback for $originalUrl (${lastError?.message})")
        return VideoMeta(
            url = directMp4.url,
            id = null,
            title = page.title?.takeIf { it.isNotBlank() } ?: "Untitled",
            thumbnail = page.thumbnail,
            uploader = hostOf(originalUrl),
            durationSeconds = page.durationSeconds,
            formats = listOf(
                FormatOption(
                    formatId = "best",
                    label = "Best quality • MP4 • Video + Audio",
                    ext = "mp4",
                    height = null,
                    vcodec = null,
                    acodec = null,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = false
                )
            )
        )
    }

    private fun hostOf(url: String): String? = runCatching {
        URL(url).host?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    }.getOrNull()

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

    private suspend fun mapToMeta(url: String, info: VideoInfo): VideoMeta {
        val durationSec = info.duration?.toLong()?.takeIf { it > 0 }
        val raw = info.formats ?: emptyList()
        val options = buildDownloadOptions(raw, durationSec)
        val formats = resolveSizes(options, raw)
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
     *    explicit video + audio merge pair. Sites that omit codec metadata (Twitter/X's
     *    progressive "http-*" mp4 formats, for example) are still listed at every resolution.
     *  - one audio-only option converted to the preferred audio format at download time,
     *    plus a dedicated original-quality Opus option when an Opus stream exists.
     * fileSizeBytes is the size of the final file (actual, or estimated from bitrate/duration).
     */
    private suspend fun buildDownloadOptions(raw: List<VideoFormat>, durationSec: Long?): List<FormatOption> {
        val usable = raw.filter { !it.formatId.isNullOrBlank() }
        val audioOnly = usable.filter { isAudioOnlyFormat(it) }
        val combined = usable.filter { isCombinedFormat(it) }
        val videoOnly = usable.filter { isVideoOnlyFormat(it) }
        val loose = usable.filter { isLooseFormat(it) }
        val combinedLike = combined + loose

        val bestAudio = pickBestAudio(audioOnly)
        val bestWebmAudio = pickBestWebmAudio(audioOnly)
        val bestOpusAudio = pickBestOpusAudio(audioOnly)

        val heights = (combinedLike + videoOnly)
            .mapNotNull { heightOf(it) }
            .distinct()
            .sortedDescending()

        val options = mutableListOf<FormatOption>()
        for (height in heights) {
            val videosAtHeight = videoOnly.filter { heightOf(it) == height }
            val combinedAtHeight = combinedLike.filter { heightOf(it) == height }
            val bestVideo = pickBestVideo(videosAtHeight)
            val bestCombined = pickBestCombined(combinedAtHeight)

            val haveMerge = bestVideo != null && bestAudio != null
            val mergeIsDirect = haveMerge && !isAdaptive(bestVideo!!) && !isAdaptive(bestAudio!!)
            val combinedIsDirect = bestCombined != null && !isAdaptive(bestCombined)
            // Prefer a direct combined file over a merge that relies on adaptive (HLS) streams;
            // otherwise prefer merging separate video + audio streams (better quality/codecs).
            val useCombined = bestCombined != null && (!haveMerge || (combinedIsDirect && !mergeIsDirect))

            if (useCombined) {
                val (size, estimated) = rawSize(bestCombined!!, durationSec)
                val ext = effectiveExt(bestCombined) ?: "mp4"
                options += FormatOption(
                    formatId = "single:${bestCombined.formatId}",
                    label = "${height}p • ${containerLabel(ext)} • Video + Audio",
                    ext = ext,
                    height = height,
                    vcodec = bestCombined.vcodec,
                    acodec = bestCombined.acodec,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = estimated
                )
            } else if (haveMerge) {
                val (size, estimated) = mergedSize(bestVideo!!, bestAudio!!, durationSec)
                val useWebm = isWebm(bestVideo) && isWebm(bestAudio)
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
            }

            // Extra WebM option (VP9/AV1 + Opus) when a distinct WebM video stream exists.
            val bestWebmVideo = pickBestWebmVideo(videosAtHeight)
            if (bestWebmVideo != null && bestWebmAudio != null &&
                bestWebmVideo.formatId != bestVideo?.formatId &&
                !(useCombined && bestCombined?.formatId == bestWebmVideo.formatId)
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
            val bestCombined = pickBestCombined(combinedLike)
            if (bestCombined != null) {
                val (size, estimated) = rawSize(bestCombined, durationSec)
                val ext = effectiveExt(bestCombined) ?: "mp4"
                options += FormatOption(
                    formatId = "single:${bestCombined.formatId}",
                    label = "Best quality • ${containerLabel(ext)} • Video + Audio",
                    ext = ext,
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

        val audioTarget = defaultAudioFormat()
        if (bestAudio != null) {
            val (size, estimated) = audioOutputSize(bestAudio, durationSec, audioTarget)
            options += FormatOption(
                formatId = "audio:${bestAudio.formatId}",
                label = "Audio only • ${audioTarget.uppercase(Locale.US)}",
                ext = audioTarget,
                height = null,
                vcodec = null,
                acodec = bestAudio.acodec,
                fileSizeBytes = size,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = estimated
            )
        }
        if (bestOpusAudio != null) {
            val (size, estimated) = rawSize(bestOpusAudio, durationSec)
            options += FormatOption(
                formatId = "audioopus:${bestOpusAudio.formatId}",
                label = "Audio only • Opus (original)",
                ext = "opus",
                height = null,
                vcodec = null,
                acodec = bestOpusAudio.acodec,
                fileSizeBytes = size,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = estimated
            )
        }
        if (options.isEmpty()) {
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
        return options
    }

    /**
     * Makes displayed sizes as accurate as possible:
     *  - options with exact yt-dlp file sizes are already exact.
     *  - options whose size is missing or estimated (e.g. Twitter's progressive MP4s carry a
     *    bitrate guess that can be far off) are probed for the real Content-Length of their
     *    direct media URL. Probes run in parallel with short timeouts and are cached.
     *  - adaptive/HLS/DASH streams are left with their bitrate × duration estimate.
     *  - converted audio keeps its target-format estimate.
     */
    private suspend fun resolveSizes(options: List<FormatOption>, raw: List<VideoFormat>): List<FormatOption> {
        if (options.isEmpty()) return options
        val byId = raw.mapNotNull { f -> f.formatId?.let { it to f } }.toMap()

        data class Plan(val optIndex: Int, val formats: List<VideoFormat>)

        val plans = mutableListOf<Plan>()
        options.forEachIndexed { index, opt ->
            // Converted audio ("audio:<id>") is intentionally an estimate for the output format.
            if (opt.isAudioOnly && opt.formatId.startsWith("audio:")) return@forEachIndexed
            if (!opt.formatId.startsWith("audioopus:") && opt.fileSizeBytes != null && !opt.sizeIsEstimate) {
                return@forEachIndexed
            }
            val ids = optionFormatIds(opt.formatId)
            if (ids.isEmpty()) return@forEachIndexed
            val formats = ids.mapNotNull { byId[it] }
            if (formats.size != ids.size) return@forEachIndexed
            // Only resolve when every part is either exact already or directly probeable.
            if (formats.all { it.fileSize > 0L || canProbe(it) }) {
                plans += Plan(index, formats)
            }
        }
        if (plans.isEmpty()) return options

        val pending = LinkedHashMap<String, VideoFormat>()
        for (plan in plans) {
            for (f in plan.formats) {
                val url = f.url
                if (f.fileSize <= 0L && !url.isNullOrBlank() && !pending.containsKey(url) &&
                    !probeCache.containsKey(url)
                ) {
                    pending[url] = f
                }
            }
        }
        if (pending.isNotEmpty()) {
            coroutineScope {
                pending.values.map { f ->
                    async(Dispatchers.IO) { probeCached(f) }
                }.awaitAll()
            }
        }

        val result = options.toMutableList()
        for (plan in plans) {
            val sizes = plan.formats.map { f ->
                when {
                    f.fileSize > 0L -> f.fileSize
                    f.url != null -> probeCache[f.url]?.takeIf { it > 0 }
                    else -> null
                }
            }
            if (sizes.any { it == null }) continue
            val total = sizes.filterNotNull().sum()
            val opt = options[plan.optIndex]
            result[plan.optIndex] = opt.copy(fileSizeBytes = total, sizeIsEstimate = false)
        }
        return result
    }

    private fun optionFormatIds(formatId: String): List<String> = when {
        formatId.startsWith("mergewebm:") -> formatId.removePrefix("mergewebm:").split("+")
        formatId.startsWith("merge:") -> formatId.removePrefix("merge:").split("+")
        formatId.startsWith("single:") -> listOf(formatId.removePrefix("single:"))
        formatId.startsWith("audioopus:") -> listOf(formatId.removePrefix("audioopus:"))
        formatId.startsWith("audio:") -> listOf(formatId.removePrefix("audio:"))
        else -> emptyList()
    }

    private fun canProbe(f: VideoFormat): Boolean {
        val url = f.url ?: return false
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (!f.manifestUrl.isNullOrBlank()) return false
        if (isPlaylistUrl(url)) return false
        return true
    }

    private fun isPlaylistUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".mpd")
    }

    private fun isAdaptive(f: VideoFormat): Boolean =
        !f.manifestUrl.isNullOrBlank() || isPlaylistUrl(f.url.orEmpty())

    private fun probeCached(f: VideoFormat): Long? {
        val url = f.url ?: return null
        probeCache[url]?.let { return if (it > 0) it else null }
        val len = probeContentLength(f)
        if (probeCache.size > PROBE_CACHE_MAX) probeCache.clear()
        probeCache[url] = len ?: -1L
        return len
    }

    private fun probeCachedUrl(url: String): Long? {
        probeCache[url]?.let { return if (it > 0) it else null }
        val len = probeUrl(url, null)
        if (probeCache.size > PROBE_CACHE_MAX) probeCache.clear()
        probeCache[url] = len ?: -1L
        return len
    }

    private fun openMediaConnection(
        url: String,
        headers: Map<String, String>?,
        method: String
    ): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = PROBE_CONNECT_TIMEOUT_MS
            readTimeout = PROBE_READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept-Encoding", "identity")
            var hasUserAgent = false
            headers?.forEach { (key, value) ->
                if (key.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
                runCatching { setRequestProperty(key, value) }
            }
            if (!hasUserAgent) setRequestProperty("User-Agent", StreamSniffer.USER_AGENT)
        }

    private fun probeContentLength(f: VideoFormat): Long? {
        val mediaUrl = f.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        if (!canProbe(f)) return null
        return probeUrl(mediaUrl, f.httpHeaders)
    }

    private fun probeUrl(mediaUrl: String, headers: Map<String, String>?): Long? = runCatching {
        val head = openMediaConnection(mediaUrl, headers, "HEAD")
        try {
            if (head.responseCode in 200..299) {
                val len = head.contentLengthLong
                if (len > 0) return@runCatching len
            }
        } finally {
            head.disconnect()
        }
        val get = openMediaConnection(mediaUrl, headers, "GET")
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

    private fun codecValue(codec: String?): String? =
        codec?.takeIf { it.isNotBlank() && it != "none" }

    private fun looksLikeAudioOnly(f: VideoFormat): Boolean {
        val id = f.formatId.orEmpty().lowercase(Locale.US)
        val note = f.formatNote.orEmpty().lowercase(Locale.US)
        val format = f.format.orEmpty().lowercase(Locale.US)
        val url = f.url.orEmpty().lowercase(Locale.US)
        return id.contains("audio") || note.contains("audio") || format.contains("audio only") ||
            url.contains("/mp4a/") || url.contains("/audio/") || url.contains("audio-only")
    }

    private fun isAudioOnlyFormat(f: VideoFormat): Boolean =
        codecValue(f.vcodec) == null && (codecValue(f.acodec) != null || looksLikeAudioOnly(f))

    private fun isCombinedFormat(f: VideoFormat): Boolean =
        codecValue(f.vcodec) != null && codecValue(f.acodec) != null

    private fun isVideoOnlyFormat(f: VideoFormat): Boolean =
        codecValue(f.vcodec) != null && codecValue(f.acodec) == null

    /**
     * Formats with no codec metadata at all (e.g. Twitter/X's progressive http-* mp4 files).
     * They are treated as video + audio files so every resolution is still listed.
     */
    private fun isLooseFormat(f: VideoFormat): Boolean {
        if (codecValue(f.vcodec) != null || codecValue(f.acodec) != null) return false
        if (looksLikeAudioOnly(f)) return false
        val ext = effectiveExt(f)
        return ext in VIDEO_EXTS || (ext == null && heightOf(f) != null)
    }

    private fun heightOf(f: VideoFormat): Int? = f.height.takeIf { it > 0 }

    private fun effectiveExt(f: VideoFormat): String? {
        val direct = f.ext?.lowercase(Locale.US)?.takeIf { it.isNotBlank() && it != "none" }
        if (direct != null) return direct
        val url = f.url.orEmpty().substringBefore('?').substringBefore('#').lowercase(Locale.US)
        val ext = url.substringAfterLast('.', "")
        return ext.takeIf { it in VIDEO_EXTS || it == "m4v" }
    }

    private fun containerLabel(ext: String?): String =
        ext?.uppercase(Locale.US)?.takeIf { it.isNotBlank() } ?: "MP4"

    /**
     * Prefers direct (non-HLS) streams (faster and report real file sizes), then H.264/MP4
     * for playback compatibility, then the highest bitrate.
     */
    private fun pickBestVideo(candidates: List<VideoFormat>): VideoFormat? =
        candidates.maxWithOrNull(
            compareBy<VideoFormat> { if (!isAdaptive(it)) 1 else 0 }
                .thenBy { containerScore(effectiveExt(it)) }
                .thenBy { codecScore(it.vcodec) }
                .thenBy { it.tbr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    /** Best already-muxed option (known combined or codec-less progressive file) at a height. */
    private fun pickBestCombined(candidates: List<VideoFormat>): VideoFormat? =
        candidates.maxWithOrNull(
            compareBy<VideoFormat> { if (!isAdaptive(it)) 1 else 0 }
                .thenBy { if (isCombinedFormat(it)) 1 else 0 }
                .thenBy { containerScore(effectiveExt(it)) }
                .thenBy { codecScore(it.vcodec) }
                .thenBy { it.tbr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    private fun containerScore(ext: String?): Int = when (ext?.lowercase(Locale.US)) {
        "mp4" -> 3
        "webm" -> 2
        "mov" -> 1
        else -> 0
    }

    private fun codecScore(vcodec: String?): Int {
        val v = vcodec.orEmpty().lowercase(Locale.US)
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
                .thenBy { if (effectiveExt(it) == "m4a") 1 else 0 }
                .thenBy { if (it.tbr > 0) it.tbr else it.abr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    private val VIDEO_EXTS = setOf("mp4", "webm", "mov", "mkv", "flv", "3gp", "m4v")

    private fun isWebm(f: VideoFormat): Boolean = effectiveExt(f) == "webm"

    /** Best WebM (VP9/AV1) video-only stream, preferring direct streams and VP9. */
    private fun pickBestWebmVideo(candidates: List<VideoFormat>): VideoFormat? =
        candidates.filter { isWebm(it) }.maxWithOrNull(
            compareBy<VideoFormat> { if (!isAdaptive(it)) 1 else 0 }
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

    /** Best audio-only stream whose codec is Opus (YouTube formats 249/250/251, etc.). */
    private fun pickBestOpusAudio(candidates: List<VideoFormat>): VideoFormat? =
        candidates.filter { f ->
            val acodec = codecValue(f.acodec)?.lowercase(Locale.US).orEmpty()
            acodec.startsWith("opus") ||
                (acodec.isEmpty() && f.formatId.orEmpty().lowercase(Locale.US).contains("opus"))
        }.maxWithOrNull(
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
        val (v, vEst) = rawSize(video, durationSec)
        val (a, aEst) = rawSize(audio, durationSec)
        if (v != null && a != null) return (v + a) to (vEst || aEst)
        val totalKbps = (if (video.tbr > 0) video.tbr else 0) +
            (if (audio.tbr > 0) audio.tbr else audio.abr)
        if (totalKbps > 0 && durationSec != null && durationSec > 0) {
            return (totalKbps.toLong() * 1000L / 8L * durationSec) to true
        }
        return null to true
    }

    /**
     * Estimated size of the audio-only option after conversion to [target]. When the chosen
     * source stream already uses the target codec, yt-dlp only remuxes (copy), so the source
     * size is used. Otherwise the size is derived from typical bitrates for yt-dlp's settings.
     */
    private fun audioOutputSize(src: VideoFormat, durationSec: Long?, target: String): Pair<Long?, Boolean> {
        val codec = codecValue(src.acodec)?.lowercase(Locale.US).orEmpty()
        val copyable = when (target) {
            "m4a" -> codec.startsWith("mp4a") || codec.startsWith("aac")
            "opus" -> codec.startsWith("opus")
            else -> false
        }
        if (copyable) return rawSize(src, durationSec)
        if (durationSec != null && durationSec > 0) {
            val kbps = when (target) {
                "mp3" -> 245L // LAME -q:a 0 VBR (~245 kbps)
                "m4a" -> 128L // AAC -q:a 0.1
                "opus" -> 128L // libopus default stereo
                "wav" -> 1411L // 16-bit 44.1 kHz stereo PCM
                else -> 192L
            }
            return (kbps * 1000L / 8L * durationSec) to true
        }
        return rawSize(src, durationSec)
    }

    private fun defaultAudioFormat(): String {
        val raw = runCatching { SettingsRepository(appContext).defaultAudioFormat }
            .getOrNull().orEmpty().lowercase(Locale.US)
        return when (raw) {
            "mp3", "m4a", "wav", "opus" -> raw
            else -> "mp3"
        }
    }

    private fun cacheGet(key: String): VideoMeta? = synchronized(cacheLock) {
        val entry = metaCache[key] ?: return null
        if (System.currentTimeMillis() - entry.at > META_CACHE_TTL_MS) {
            metaCache.remove(key)
            null
        } else entry.meta
    }

    private fun cachePut(key: String, meta: VideoMeta) = synchronized(cacheLock) {
        metaCache[key] = CachedMeta(System.currentTimeMillis(), meta)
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
        private const val META_CACHE_SIZE = 8
        private const val META_CACHE_TTL_MS = 10 * 60 * 1000L
        private const val PROBE_CONNECT_TIMEOUT_MS = 4000
        private const val PROBE_READ_TIMEOUT_MS = 4000
        private const val PROBE_CACHE_MAX = 400
    }
}
