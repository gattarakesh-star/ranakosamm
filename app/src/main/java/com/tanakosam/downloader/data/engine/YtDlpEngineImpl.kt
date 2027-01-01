package com.tanakosam.downloader.data.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import com.tanakosam.downloader.data.settings.SettingsRepository
import com.tanakosam.downloader.domain.model.FormatOption
import com.tanakosam.downloader.domain.model.PlaylistEntry
import com.tanakosam.downloader.domain.model.VideoMeta
import com.yausername.aria2c.Aria2c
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
    private val toolsMutex = Mutex()
    @Volatile private var initialized = false
    @Volatile private var toolsReady = false
    @Volatile private var aria2cReady = false
    private val cookiesFile: File = File(appContext.filesDir, "ytdlp_cookies.txt")
    private val versionMarkerFile: File = File(appContext.filesDir, "ytdlp_version.txt")
    private val installedYtDlpFile: File = File(
        File(appContext.noBackupFilesDir, "youtubedl-android"),
        "yt-dlp/yt-dlp"
    )
    private val jsRuntimeFile: File = File(appContext.applicationInfo.nativeLibraryDir, "libqjs.so")
    private val sniffer = StreamSniffer(cookiesFile)
    private val youTubeFast = YouTubeFastAnalyzer(appContext)
    private val sharedCookies = SharedCookieStore(appContext)
    private val toolProcesses = ConcurrentHashMap<String, Process>()

    private data class CachedMeta(val at: Long, val meta: VideoMeta)

    private val metaCache = object : LinkedHashMap<String, CachedMeta>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedMeta>?): Boolean =
            size > META_CACHE_SIZE
    }
    private val cacheLock = Any()

    /** Probed Content-Length per media URL (-1 = probe failed), shared across analyses. */
    private val probeCache = ConcurrentHashMap<String, Long>()

    override fun isInitialized(): Boolean = initialized

    override fun isAria2cAvailable(): Boolean = aria2cReady

    override fun version(): String? = runCatching {
        versionMarkerFile.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private suspend fun ensureCoreInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            YoutubeDL.getInstance().init(appContext)
            installBundledYtDlpIfNeeded()
            initialized = true
            Log.i(
                TAG,
                "Engine initialized. yt-dlp=${version()} (${installedYtDlpFile.length()} bytes), " +
                    "js=${jsRuntimeFile.absolutePath} exists=${jsRuntimeFile.exists()}"
            )
        }
    }

    /**
     * FFmpeg and aria2c are only needed for downloads. Initializing them separately keeps the
     * first link analysis from waiting on download tooling during app startup.
     */
    private suspend fun ensureDownloadTools() {
        if (toolsReady) return
        toolsMutex.withLock {
            if (toolsReady) return
            withContext(Dispatchers.IO) {
                FFmpeg.getInstance().init(appContext)
                runCatching { Aria2c.getInstance().init(appContext) }
                    .onSuccess { aria2cReady = true }
                    .onFailure {
                        aria2cReady = false
                        Log.w(TAG, "aria2c init failed; built-in downloader will be used", it)
                    }
                toolsReady = true
                Log.i(TAG, "Download tools ready (aria2c=$aria2cReady)")
            }
        }
    }

    override suspend fun initialize(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            ensureCoreInitialized()
            ensureDownloadTools()
            Unit
        }.onFailure {
            Log.e(TAG, "Engine init failed", it)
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
            if (isSitePlaylistUrl(cleanUrl)) {
                if (!initialized) ensureCoreInitialized()
                return@runCatching analyzePlaylist(cleanUrl)
            }
            // Direct file links (Telegram/TeleDrive `?dl=1`, CDN links, etc.): probe with a
            // tiny ranged request first. yt-dlp's generic extractor is slow to start (~3s) and
            // fails post-processing on plain images/videos with no extension. These links are
            // analyzed and downloaded natively with exact byte-based progress instead.
            var prefetchedPage: FastLinkAnalyzer.PageHtml? = null
            if (!FastLinkAnalyzer.looksLikeHlsUrl(cleanUrl) && DirectLinkSupport.shouldProbe(cleanUrl)) {
                when (val probe = runCatching { DirectLinkSupport.probeOrFetchPage(cleanUrl) }.getOrNull()) {
                    is LinkProbeResult.Direct -> {
                        val direct = probe.info
                        Log.i(
                            TAG,
                            "Direct ${direct.kind} link ${direct.contentType} ${direct.contentLength}B (${direct.fileName})"
                        )
                        return@runCatching directLinkMeta(cleanUrl, direct)
                    }
                    is LinkProbeResult.Page -> {
                        prefetchedPage = FastLinkAnalyzer.PageHtml(probe.url, probe.html)
                    }
                    null -> Unit
                }
            }
            // Instant YouTube analysis: a single InnerTube player request (~0.3-0.6s) gives
            // metadata and direct formats without starting yt-dlp's Python runtime (~3.4s).
            // Signed-in (cookie) users and any failure fall through to the yt-dlp path below.
            if (!hasCookies() && youTubeFast.extractVideoId(cleanUrl) != null) {
                val fastStarted = System.currentTimeMillis()
                val fastInfo = runCatching { youTubeFast.fetchVideoInfo(cleanUrl) }
                    .onFailure { Log.w(TAG, "InnerTube analysis failed: ${it.message}") }
                    .getOrNull()
                if (fastInfo != null && hasPlayableFormats(fastInfo)) {
                    val meta = mapToMeta(cleanUrl, fastInfo, attachPrepared = true)
                    Log.i(
                        TAG,
                        "Analyzed ${fastInfo.id} via InnerTube in ${System.currentTimeMillis() - fastStarted}ms " +
                            "(${meta.formats.size} options)"
                    )
                    return@runCatching meta
                }
            }
            // Fast non-YouTube paths: Instagram/Dailymotion/Twitter JSON APIs and plain HTML
            // pages exposing a direct MP4 are analyzed with one quick request instead of
            // starting yt-dlp's Python runtime (~3s). Any miss falls through to yt-dlp.
            val fastOther = runCatching { FastLinkAnalyzer.analyze(cleanUrl, prefetchedPage) }
                .onFailure { Log.w(TAG, "Fast link analysis failed: ${it.message}") }
                .getOrNull()
            if (fastOther != null && fastOther.formats.isNotEmpty()) {
                return@runCatching fastOther
            }
            if (!initialized) ensureCoreInitialized()
            val isInstagram = InstagramImageExtractor.isInstagramUrl(cleanUrl)
            val primary = runCatching { analyzeWithYtDlp(cleanUrl) }
            val primaryMeta = primary.getOrNull()
            if (primaryMeta != null) {
                // Instagram photo posts come back from yt-dlp with no real formats
                // ("There is no video in this post" is raised before this, but keep the
                // placeholder guard for carousels with only photos). Parse the post's
                // photos instead.
                if (isInstagram && looksLikePlaceholderMeta(primaryMeta)) {
                    val imagesMeta = analyzeInstagramImages(cleanUrl)
                    if (imagesMeta != null) {
                        Log.i(TAG, "Analyzed $cleanUrl via Instagram photo extractor (${imagesMeta.formats.size} image options)")
                        return@runCatching imagesMeta
                    }
                }
                return@runCatching primaryMeta
            }

            val primaryError = primary.exceptionOrNull() ?: RuntimeException("Failed to analyze this link.")
            // Instagram image posts / photo carousels: yt-dlp rejects them because there is
            // no video format. Extract the photos directly from the post page.
            if (isInstagram) {
                val imagesMeta = analyzeInstagramImages(cleanUrl)
                if (imagesMeta != null) {
                    Log.i(TAG, "Analyzed $cleanUrl via Instagram photo extractor (${imagesMeta.formats.size} image options)")
                    return@runCatching imagesMeta
                }
            }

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
                throw primaryError
            }
        }.onSuccess {
            cachePut(cacheKey, it)
        }.onFailure {
            Log.e(TAG, "getVideoMeta failed for $cleanUrl", it)
        }
    }

    private fun isYouTubeHost(host: String): Boolean =
        host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtu.be" || host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com")

    /** True for a playlist link (e.g. youtube.com/playlist?list=...) rather than a single video. */
    private fun isSitePlaylistUrl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url.trim()) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.US).orEmpty()
        val list = uri.getQueryParameter("list")?.takeIf { it.isNotBlank() }
        val path = uri.path.orEmpty().trimEnd('/').lowercase(Locale.US)
        val hasVideo = !uri.getQueryParameter("v").isNullOrBlank()
        if (isYouTubeHost(host)) {
            if (path == "/playlist" && list != null) return true
            // watch?list=... without a video id is a playlist; watch?v=...&list=... stays a single video.
            return list != null && !hasVideo
        }
        if (path.contains("playlist")) return true
        return list != null && !hasVideo && path.contains("watch")
    }

    private fun isYouTubeUrl(url: String): Boolean {
        val host = runCatching { URL(url.trim()).host?.lowercase(Locale.US) }.getOrNull() ?: return false
        return isYouTubeHost(host)
    }

    /**
     * Fast playlist analysis: `--flat-playlist` only asks the site for the list of entries
     * (id, title, duration, thumbnail) instead of resolving formats for every video, which
     * keeps analysis quick even for large playlists.
     */
    private suspend fun analyzePlaylist(targetUrl: String): VideoMeta {
        val request = YoutubeDLRequest(targetUrl)
        request.addOption("--flat-playlist")
        request.addOption("--dump-single-json")
        request.addOption("--skip-download")
        request.addOption("--no-warnings")
        request.addOption("--socket-timeout", ANALYSIS_SOCKET_TIMEOUT)
        request.addOption("--extractor-retries", ANALYSIS_EXTRACTOR_RETRIES)
        addCookies(request)
        addJsRuntime(request)
        val response = YoutubeDL.getInstance().execute(request, "analyze-playlist-${System.nanoTime()}")
        val out = response.out.orEmpty()
        val start = out.indexOf('{')
        val end = out.lastIndexOf('}')
        if (start < 0 || end <= start) {
            val detail = response.err.orEmpty().lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("WARNING") }
            throw RuntimeException(detail ?: "Could not read this playlist.")
        }
        val root = runCatching { org.json.JSONObject(out.substring(start, end + 1)) }.getOrElse {
            throw RuntimeException("Could not read this playlist.")
        }
        val youtubePlaylist = isYouTubeUrl(targetUrl)
        val entries = ArrayList<PlaylistEntry>()
        val entriesJson = root.optJSONArray("entries")
        if (entriesJson != null) {
            for (i in 0 until entriesJson.length()) {
                val item = entriesJson.optJSONObject(i) ?: continue
                val id = item.optString("id").trim().takeIf { it.isNotBlank() && it != "null" }
                val rawUrl = item.optString("url").trim().takeIf { it.startsWith("http://") || it.startsWith("https://") }
                val resolvedUrl = when {
                    youtubePlaylist && id != null -> "https://www.youtube.com/watch?v=$id"
                    rawUrl != null -> rawUrl
                    id != null && isYouTubeUrl(rawUrl.orEmpty()) -> "https://www.youtube.com/watch?v=$id"
                    else -> null
                } ?: continue
                val title = item.optString("title").trim().takeIf { it.isNotBlank() }
                    ?: "Video ${entries.size + 1}"
                val duration = item.optDouble("duration", 0.0).takeIf { it > 0.0 }?.toLong()
                val thumbnail = if (youtubePlaylist && id != null) {
                    "https://i.ytimg.com/vi/$id/hqdefault.jpg"
                } else {
                    bestThumbnail(item.optJSONArray("thumbnails"))
                }
                entries += PlaylistEntry(
                    id = id,
                    url = resolvedUrl,
                    title = title,
                    thumbnail = thumbnail,
                    durationSeconds = duration
                )
            }
        }
        if (entries.isEmpty()) {
            throw RuntimeException("No downloadable videos found in this playlist.")
        }
        val totalDuration = entries.sumOf { it.durationSeconds ?: 0L }.takeIf { it > 0L }
        val title = root.optString("title").trim().takeIf { it.isNotBlank() } ?: "Playlist"
        val uploader = root.optString("uploader").trim().takeIf { it.isNotBlank() }
            ?: root.optString("channel").trim().takeIf { it.isNotBlank() }
        val thumbnail = bestThumbnail(root.optJSONArray("thumbnails")) ?: entries.first().thumbnail
        Log.i(TAG, "Analyzed playlist $title (${entries.size} videos)")
        return VideoMeta(
            url = targetUrl,
            id = root.optString("id").trim().takeIf { it.isNotBlank() },
            title = title,
            thumbnail = thumbnail,
            uploader = uploader,
            durationSeconds = totalDuration,
            formats = playlistFormatOptions(),
            isPlaylist = true,
            playlistEntries = entries
        )
    }

    private fun bestThumbnail(arr: org.json.JSONArray?): String? {
        if (arr == null) return null
        var best: String? = null
        var bestArea = -1L
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url")
            if (!url.startsWith("http")) continue
            val area = obj.optInt("width", 0).toLong() * obj.optInt("height", 0).toLong()
            if (area >= bestArea) {
                bestArea = area
                best = url
            }
        }
        return best
    }

    /**
     * Synthetic quality options for playlists. They are applied per video (with a height cap)
     * instead of reusing one specific video's format ids, so every entry downloads cleanly.
     */
    private fun playlistFormatOptions(): List<FormatOption> {
        val options = mutableListOf<FormatOption>()
        options += FormatOption(
            formatId = "plvideo:best",
            label = "Best available • Video + Audio",
            ext = "mp4",
            height = null,
            vcodec = null,
            acodec = null,
            fileSizeBytes = null,
            isAudioOnly = false,
            isVideoOnly = false,
            sizeIsEstimate = true
        )
        for (height in listOf(2160, 1440, 1080, 720, 480, 360)) {
            options += FormatOption(
                formatId = "plvideo:$height",
                label = "Up to ${height}p • Video + Audio",
                ext = "mp4",
                height = height,
                vcodec = null,
                acodec = null,
                fileSizeBytes = null,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = true
            )
        }
        for ((fmt, label) in listOf(
            "mp3" to "MP3",
            "m4a" to "M4A",
            "opus" to "Opus"
        )) {
            options += FormatOption(
                formatId = "plaudio:$fmt",
                label = "Audio only • $label",
                ext = fmt,
                height = null,
                vcodec = null,
                acodec = fmt,
                fileSizeBytes = null,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = true
            )
        }
        return options
    }

    private fun looksLikePlaceholderMeta(meta: VideoMeta): Boolean {
        if (meta.formats.size != 1) return false
        val f = meta.formats[0]
        return f.formatId == "best" && f.ext == null && f.label.startsWith("Best available")
    }

    private suspend fun analyzeInstagramImages(url: String): VideoMeta? {
        val post = runCatching { InstagramImageExtractor.fetch(url) }
            .onFailure { Log.w(TAG, "Instagram photo extraction failed: ${it.message}") }
            .getOrNull()
            ?: return null
        val urls = post.images.map { it.trim() }.filter { it.startsWith("http") }.distinct()
        if (urls.isEmpty()) return null

        val options = mutableListOf<FormatOption>()
        if (urls.size > 1) {
            options += FormatOption(
                formatId = "images:" + org.json.JSONArray(urls).toString(),
                label = "All ${urls.size} images",
                ext = null,
                height = null,
                vcodec = null,
                acodec = null,
                fileSizeBytes = null,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = true,
                isImage = true
            )
        }
        urls.forEachIndexed { index, imageUrl ->
            val ext = imageExtension(imageUrl)
            val label = if (urls.size > 1) {
                "Image ${index + 1} • ${ext.uppercase(Locale.US)}"
            } else {
                "Image • ${ext.uppercase(Locale.US)}"
            }
            options += FormatOption(
                formatId = "image:$imageUrl",
                label = label,
                ext = ext,
                height = null,
                vcodec = null,
                acodec = null,
                fileSizeBytes = null,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = true,
                isImage = true
            )
        }

        return VideoMeta(
            url = url,
            id = post.shortcode,
            title = post.title,
            thumbnail = urls.first(),
            uploader = post.uploader,
            durationSeconds = null,
            formats = options
        )
    }

    private fun imageExtension(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return when {
            path.endsWith(".png") -> "png"
            path.endsWith(".webp") -> "webp"
            path.endsWith(".gif") -> "gif"
            else -> "jpg"
        }
    }

    private suspend fun analyzeWithYtDlp(targetUrl: String): VideoMeta {
        return try {
            mapToMeta(targetUrl, fetchInfo(targetUrl))
        } catch (e: Throwable) {
            if (!isYouTubeUrl(targetUrl) || hasCookies() || !isYouTubeAuthError(e)) throw e
            // Public YouTube videos can still be gated behind "sign in to confirm you're
            // not a bot" / age checks. Retry with server-managed burner session cookies
            // (fetched at runtime; never bundled in the APK). Manual Settings cookies have
            // already been tried above and always take precedence.
            Log.i(TAG, "YouTube requires sign-in; retrying analysis with shared session cookie")
            mapToMeta(targetUrl, fetchInfoWithSharedCookie(targetUrl, e))
        }
    }

    private suspend fun fetchInfoWithSharedCookie(targetUrl: String, originalError: Throwable): VideoInfo {
        val tried = HashSet<Int>()
        var lastError: Throwable = originalError

        suspend fun attempt(cookie: SharedCookieStore.SharedCookie): VideoInfo? {
            val request = buildInfoRequest(
                targetUrl,
                fastYouTube = false,
                cookieFile = sharedCookies.file
            )
            val result = runCatching { YoutubeDL.getInstance().getInfo(request) }
            val info = result.getOrNull()
            if (info != null && hasPlayableFormats(info)) return info
            val err = result.exceptionOrNull()
                ?: RuntimeException("Requested format is not available")
            lastError = err
            if (isYouTubeAuthError(err) || isFormatAvailabilityError(err)) {
                sharedCookies.invalidate(cookie.slot)
                return null
            }
            throw err
        }

        sharedCookies.cached()?.takeIf { it.slot !in tried }?.let { cookie ->
            tried += cookie.slot
            attempt(cookie)?.let { return it }
        }
        while (true) {
            val cookie = sharedCookies.fetchNext(tried) ?: break
            if (!tried.add(cookie.slot)) break
            attempt(cookie)?.let { return it }
        }
        throw lastError
    }

    private fun isYouTubeAuthError(error: Throwable): Boolean {
        var cur: Throwable? = error
        val seen = HashSet<Throwable>()
        while (cur != null && seen.add(cur)) {
            val msg = cur.message.orEmpty().lowercase(Locale.US)
            if (msg.contains("sign in to confirm") ||
                msg.contains("please sign in") ||
                msg.contains("login_required") ||
                msg.contains("not a bot") ||
                msg.contains("confirm your age") ||
                msg.contains("age-restricted")
            ) return true
            cur = cur.cause
        }
        return false
    }

    private fun fetchInfo(targetUrl: String): VideoInfo {
        val fastYouTube = isYouTubeUrl(targetUrl) && !hasCookies()
        if (!fastYouTube) {
            return YoutubeDL.getInstance().getInfo(buildInfoRequest(targetUrl, fastYouTube = false))
        }
        val fast = runCatching {
            YoutubeDL.getInstance().getInfo(buildInfoRequest(targetUrl, fastYouTube = true))
        }
        val fastInfo = fast.getOrNull()
        if (fastInfo != null && hasPlayableFormats(fastInfo)) return fastInfo
        val error = fast.exceptionOrNull()
        if (error != null && !isFormatAvailabilityError(error)) throw error
        Log.i(TAG, "Fast YouTube extraction had no usable formats; retrying with full extraction")
        return YoutubeDL.getInstance().getInfo(buildInfoRequest(targetUrl, fastYouTube = false))
    }

    private fun buildInfoRequest(
        targetUrl: String,
        fastYouTube: Boolean,
        cookieFile: File? = null
    ): YoutubeDLRequest {
        val request = YoutubeDLRequest(targetUrl)
        request.addOption("--dump-single-json")
        request.addOption("--no-playlist")
        request.addOption("--no-warnings")
        request.addOption("--skip-download")
        request.addOption("--socket-timeout", ANALYSIS_SOCKET_TIMEOUT)
        request.addOption("--extractor-retries", ANALYSIS_EXTRACTOR_RETRIES)
        val cookie = cookieFile ?: cookiesFile.takeIf { hasCookies() }
        if (cookie != null) request.addOption("--cookies", cookie.absolutePath)
        if (fastYouTube) {
            // Without this explicit client, merely having the bundled JS runtime available
            // makes yt-dlp try tv_samsung + a JS challenge chain first (15s+). The visionos
            // client needs no JS and returns all direct formats; HLS/DASH manifests are
            // skipped because those duplicate the direct HTTPS streams.
            request.addOption("--extractor-args", YOUTUBE_FAST_EXTRACTOR_ARGS)
        } else {
            addJsRuntime(request)
        }
        return request
    }

    private fun hasPlayableFormats(info: VideoInfo): Boolean =
        info.formats.orEmpty().any { f ->
            (codecValue(f.vcodec) != null || codecValue(f.acodec) != null) &&
                !f.url.isNullOrBlank()
        }

    private fun isFormatAvailabilityError(error: Throwable): Boolean {
        var cur: Throwable? = error
        val seen = HashSet<Throwable>()
        while (cur != null && seen.add(cur)) {
            val msg = cur.message.orEmpty().lowercase(Locale.US)
            if (msg.contains("requested format is not available") ||
                msg.contains("only images are available") ||
                msg.contains("no video formats found") ||
                msg.contains("no formats found")
            ) return true
            cur = cur.cause
        }
        return false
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

    /** Builds a single-option [VideoMeta] for a link that points straight at a media file. */
    private fun directLinkMeta(url: String, info: DirectLinkInfo): VideoMeta {
        val size = info.contentLength.takeIf { it > 0 }
        val extUpper = info.ext.uppercase(Locale.US)
        val isImage = info.kind == DirectLinkInfo.Kind.IMAGE
        val isAudio = info.kind == DirectLinkInfo.Kind.AUDIO
        val format = when (info.kind) {
            DirectLinkInfo.Kind.IMAGE -> FormatOption(
                formatId = "image:$url",
                label = "Photo • $extUpper",
                ext = info.ext,
                height = null,
                vcodec = null,
                acodec = null,
                fileSizeBytes = size,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = false,
                isImage = true
            )
            DirectLinkInfo.Kind.VIDEO -> FormatOption(
                formatId = "direct:$url",
                label = "Original quality • $extUpper • Video + Audio",
                ext = info.ext,
                height = null,
                vcodec = null,
                acodec = null,
                fileSizeBytes = size,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = false
            )
            DirectLinkInfo.Kind.AUDIO -> FormatOption(
                formatId = "direct:$url",
                label = "Original quality • $extUpper • Audio",
                ext = info.ext,
                height = null,
                vcodec = null,
                acodec = null,
                fileSizeBytes = size,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = false
            )
        }
        return VideoMeta(
            url = url,
            id = info.title,
            title = info.title,
            thumbnail = if (isImage) url else null,
            uploader = hostOf(url),
            durationSeconds = null,
            formats = listOf(format)
        )
    }

    override fun aria2cDownloaderPath(): String? {
        val bin = File(appContext.applicationInfo.nativeLibraryDir, "libaria2c.so")
        return bin.absolutePath.takeIf { bin.exists() }
    }

    override fun aria2cDownloaderArgs(): String? {
        // youtubedl-android only appends its aria2c args when --downloader is exactly
        // "libaria2c.so". We pass the absolute path (so it leaves our args alone and does not
        // overwrite them), which means we must supply the CA certificate ourselves: bundled
        // aria2c/gnutls has no system trust store on Android and HTTPS fails without it.
        val cert = File(
            File(appContext.noBackupFilesDir, "youtubedl-android/packages/python"),
            "usr/etc/tls/cert.pem"
        )
        val args = StringBuilder("aria2c:--summary-interval=1 --show-console-readout=false")
        if (cert.exists()) {
            args.append(" --ca-certificate=").append(cert.absolutePath)
        }
        return args.toString()
    }

    override suspend fun download(
        request: YoutubeDLRequest,
        processId: String,
        onProgress: (DownloadProgress) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            ensureCoreInitialized()
            ensureDownloadTools()
            addCookies(request)
            val baseCommand = runCatching { request.buildCommand() }.getOrDefault(emptyList())
            val isYt = baseCommand.any { isYouTubeUrl(it) }
            val fastYouTube = !hasCookies() && isYt
            if (fastYouTube) {
                // Use the same fast client that produced the chosen format ids during analysis,
                // and avoid yt-dlp's slow JS-client fallback chain on every download start.
                request.addOption("--extractor-args", YOUTUBE_DOWNLOAD_EXTRACTOR_ARGS)
            } else {
                addJsRuntime(request)
            }
            try {
                executeYtDlp(request, processId, onProgress)
            } catch (e: Throwable) {
                // A restricted video was analyzed with a shared session, so the signed-out
                // "visionos" fast attempt often fails first with "Requested format is not
                // available" rather than an explicit sign-in error. Retry both cases with
                // the shared session so the authed clients can resolve the chosen formats.
                if (isYt && !hasCookies() && (isYouTubeAuthError(e) || isFormatAvailabilityError(e))) {
                    Log.i(TAG, "YouTube download needs a signed-in session; retrying with shared cookie")
                    downloadWithSharedCookie(baseCommand, processId, onProgress, e)
                } else {
                    throw e
                }
            }
        }.onFailure {
            Log.e(TAG, "Download failed", it)
        }
    }

    private fun executeYtDlp(
        request: YoutubeDLRequest,
        processId: String,
        onProgress: (DownloadProgress) -> Unit
    ): String {
        val response = YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
            val text = line ?: ""
            // aria2c summary lines carry their own ETA ("ETA:9s" / "ETA:1m20s");
            // the library's ETA parser does not always understand them, so prefer ours.
            val eta = extractAria2cEta(text)
                ?: if (etaInSeconds > 0) formatEta(etaInSeconds) else ""
            onProgress(
                DownloadProgress(
                    // Parse the raw progress line ourselves as well as relying on the
                    // library: its regexes miss some aria2c / yt-dlp variants and then
                    // keep returning the previous value (or -1), leaving the bar at 0%.
                    percent = extractPercent(text) ?: progress,
                    eta = eta,
                    line = text,
                    speed = extractSpeed(text)
                )
            )
        }
        val out = response.out.ifBlank { "Download completed" }
        Log.i(TAG, "Download done: $out")
        return out
    }

    /**
     * Retries a YouTube download with server-managed shared cookies after a sign-in / bot-check
     * failure. The original request snapshot is rebuilt without the signed-out "visionos"
     * client override because authenticated extraction needs yt-dlp's normal client chain plus
     * the bundled QuickJS runtime for JS challenges.
     */
    private suspend fun downloadWithSharedCookie(
        baseCommand: List<String>,
        processId: String,
        onProgress: (DownloadProgress) -> Unit,
        originalError: Throwable
    ): String {
        val tried = HashSet<Int>()
        var lastError: Throwable = originalError

        suspend fun attempt(cookie: SharedCookieStore.SharedCookie): String? {
            val retry = YoutubeDLRequest(baseCommand)
            retry.addOption("--cookies", sharedCookies.file.absolutePath)
            addJsRuntime(retry)
            val result = runCatching { executeYtDlp(retry, processId, onProgress) }
            result.getOrNull()?.let { return it }
            val err = result.exceptionOrNull() ?: RuntimeException("Download failed")
            lastError = err
            if (isYouTubeAuthError(err) || isFormatAvailabilityError(err)) {
                sharedCookies.invalidate(cookie.slot)
                return null
            }
            throw err
        }

        sharedCookies.cached()?.takeIf { it.slot !in tried }?.let { cookie ->
            tried += cookie.slot
            attempt(cookie)?.let { return it }
        }
        while (true) {
            val cookie = sharedCookies.fetchNext(tried) ?: break
            if (!tried.add(cookie.slot)) break
            attempt(cookie)?.let { return it }
        }
        throw lastError
    }

    override suspend fun runFfmpeg(
        args: List<String>,
        processId: String,
        onLine: (String) -> Unit
    ): Result<Int> = runBundledTool("libffmpeg.so", "ffmpeg", args, processId, onLine)

    override suspend fun runAria2c(
        args: List<String>,
        processId: String,
        onLine: (String) -> Unit
    ): Result<Int> = runBundledTool("libaria2c.so", "aria2c", args, processId, onLine)

    /**
     * Runs a bundled native tool (ffmpeg / aria2c) with the same library and certificate
     * environment that youtubedl-android sets up. Bundled gnutls has no Android system trust
     * store, so SSL_CERT_FILE points at the bundled CA bundle.
     */
    private suspend fun runBundledTool(
        binaryName: String,
        label: String,
        args: List<String>,
        processId: String,
        onLine: (String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            ensureCoreInitialized()
            ensureDownloadTools()
            val binary = File(appContext.applicationInfo.nativeLibraryDir, binaryName)
            if (!binary.exists()) throw RuntimeException("$label is not available")
            val pkgRoot = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
            val pythonDir = File(pkgRoot, "python")
            val ffmpegDir = File(pkgRoot, "ffmpeg")
            val aria2cDir = File(pkgRoot, "aria2c")
            val command = ArrayList<String>(args.size + 1)
            command += binary.absolutePath
            command += args
            val pb = ProcessBuilder(command)
            val env = pb.environment()
            env["LD_LIBRARY_PATH"] =
                "${pythonDir.absolutePath}/usr/lib:${ffmpegDir.absolutePath}/usr/lib:${aria2cDir.absolutePath}/usr/lib"
            env["SSL_CERT_FILE"] = File(pythonDir, "usr/etc/tls/cert.pem").absolutePath
            env["PATH"] = (System.getenv("PATH") ?: "") + ":" + appContext.applicationInfo.nativeLibraryDir
            env["HOME"] = File(pythonDir, "usr").absolutePath
            env["TMPDIR"] = appContext.cacheDir.absolutePath
            pb.redirectErrorStream(true)
            val proc = pb.start()
            toolProcesses[processId] = proc
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        onLine(line)
                    }
                }
                val code = proc.waitFor()
                if (code != 0) throw RuntimeException("$label failed ($code)")
                code
            } catch (t: Throwable) {
                runCatching {
                    proc.destroy()
                    // Give aria2c a moment to flush its .aria2 resume control file.
                    if (!proc.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly()
                    }
                }
                throw t
            } finally {
                toolProcesses.remove(processId, proc)
            }
        }.onFailure {
            Log.w(TAG, "$label run failed for $processId: ${it.message}")
        }
    }

    override fun cancel(processId: String): Boolean {
        var cancelledTool = false
        toolProcesses.remove(processId)?.let { proc ->
            runCatching { proc.destroy() }
            cancelledTool = true
        }
        val cancelledYtDlp = runCatching {
            YoutubeDL.getInstance().destroyProcessById(processId)
            true
        }.getOrElse { false }
        return cancelledYtDlp || cancelledTool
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

    private suspend fun mapToMeta(
        url: String,
        info: VideoInfo,
        attachPrepared: Boolean = false
    ): VideoMeta {
        val durationSec = info.duration?.toLong()?.takeIf { it > 0 }
        val raw = info.formats ?: emptyList()
        val options = buildDownloadOptions(raw, durationSec)
        val resolved = resolveSizes(options, raw, durationSec)
        val formats = if (attachPrepared) {
            val byId = raw.mapNotNull { f -> f.formatId?.let { it to f } }.toMap()
            resolved.map { attachPreparedMedia(it, byId) }
        } else {
            resolved
        }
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
     * For InnerTube fast YouTube analysis, records the direct googlevideo URLs behind each
     * format option so DownloadManager can download them natively via HTTP without starting
     * yt-dlp's Python runtime. Options whose streams are HLS/DASH manifests or missing direct
     * URLs are left untouched and fall back to yt-dlp.
     */
    private fun attachPreparedMedia(
        opt: FormatOption,
        byId: Map<String, VideoFormat>
    ): FormatOption {
        fun directUrl(f: VideoFormat?): String? {
            val fmt = f ?: return null
            val u = fmt.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
            if (!fmt.manifestUrl.isNullOrBlank() || isPlaylistUrl(u)) return null
            return u
        }
        val fid = opt.formatId
        val mergeIds = when {
            fid.startsWith("mergewebm:") -> fid.removePrefix("mergewebm:").split("+")
            fid.startsWith("mergemp3:") -> fid.removePrefix("mergemp3:").split("+")
            fid.startsWith("mergeopus:") -> fid.removePrefix("mergeopus:").split("+")
            fid.startsWith("mergeopust:") -> fid.removePrefix("mergeopust:").split("+")
            fid.startsWith("merge:") -> fid.removePrefix("merge:").split("+")
            else -> null
        }
        if (mergeIds != null && mergeIds.size == 2) {
            val vid = byId[mergeIds[0]]
            val aud = byId[mergeIds[1]]
            val vUrl = directUrl(vid) ?: return opt
            val aUrl = directUrl(aud) ?: return opt
            return opt.copy(
                mediaUrl = vUrl,
                mediaAudioUrl = aUrl,
                mediaIsHls = false,
                mediaUserAgent = YouTubeFastAnalyzer.USER_AGENT,
                mediaSourceCodec = codecValue(aud?.acodec)
            )
        }
        val sourceId = when {
            fid.startsWith("single:") -> fid.removePrefix("single:")
            fid.startsWith("audiomp3:") -> fid.removePrefix("audiomp3:")
            fid.startsWith("audiom4a:") -> fid.removePrefix("audiom4a:")
            fid.startsWith("audioopus:") -> fid.removePrefix("audioopus:")
            fid.startsWith("audio:") -> fid.removePrefix("audio:")
            else -> null
        } ?: return opt
        val src = byId[sourceId] ?: return opt
        val srcUrl = directUrl(src) ?: return opt
        return opt.copy(
            mediaUrl = srcUrl,
            mediaIsHls = false,
            mediaUserAgent = YouTubeFastAnalyzer.USER_AGENT,
            mediaSourceCodec = codecValue(src.acodec)
        )
    }

    /**
     * Turns yt-dlp's raw formats into ready-to-download options:
     *  - for every resolution: one MP4 option (H.264 + AAC when available) plus, when a
     *    separate WebM video stream exists, one WebM option (VP9/AV1 + Opus). Every video
     *    option contains both video and audio, either as a single combined format or as an
     *    explicit video + audio merge pair. Sites that omit codec metadata (Twitter/X's
     *    progressive "http-*" mp4 formats, for example) are still listed at every resolution.
     *  - for 4K (2160p) and above: a "Highest quality" option with the best video stream
     *    plus untouched original audio, a 4K + MP3 option (audio transcoded to 320 kbps MP3
     *    while merging), a 4K + Opus option, and the standard MP4/WebM options.
     *  - three audio-only options always: MP3 (converted), M4A (original AAC when available,
     *    else converted) and Opus (original stream when available, else converted).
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
        val bestAacAudio = pickBestAacAudio(audioOnly)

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

            // 4K / 8K: dedicated highest-quality, 4K + MP3, 4K + Opus and original-audio options.
            if (height >= UHD_HEIGHT && videosAtHeight.isNotEmpty() && bestAudio != null) {
                addUhdOptions(
                    options = options,
                    height = height,
                    videos = videosAtHeight,
                    bestAudio = bestAudio,
                    bestOpusAudio = bestOpusAudio,
                    bestAacAudio = bestAacAudio,
                    bestWebmAudio = bestWebmAudio,
                    durationSec = durationSec
                )
                val bc = bestCombined
                if (bc != null) {
                    val (size, estimated) = rawSize(bc, durationSec)
                    val ext = effectiveExt(bc) ?: "mp4"
                    val fid = "single:${bc.formatId}"
                    if (options.none { it.formatId == fid }) {
                        options += FormatOption(
                            formatId = fid,
                            label = "${height}p • ${containerLabel(ext)} • Video + Audio",
                            ext = ext,
                            height = height,
                            vcodec = bc.vcodec,
                            acodec = bc.acodec,
                            fileSizeBytes = size,
                            isAudioOnly = false,
                            isVideoOnly = false,
                            sizeIsEstimate = estimated
                        )
                    }
                }
                continue
            }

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

        // Audio-only options: MP3 (converted), M4A (original AAC when available, else
        // converted) and Opus (original if an Opus stream exists, else converted).
        // Some sites (xHamster, many HLS-only pages) expose only muxed video+audio streams.
        // In that case use the smallest muxed stream as the audio source so MP3/M4A/Opus
        // options are still available.
        val combinedAudioFallback = if (bestAudio == null) pickCombinedAudioSource(combinedLike) else null
        val audioSource = bestAudio ?: combinedAudioFallback
        if (audioSource != null) {
            val (size, estimated) = if (combinedAudioFallback != null) {
                estimatedConvertedAudioSize(durationSec, "mp3")
            } else {
                audioOutputSize(audioSource, durationSec, "mp3")
            }
            options += FormatOption(
                formatId = "audiomp3:${audioSource.formatId}",
                label = "Audio only • MP3",
                ext = "mp3",
                height = null,
                vcodec = null,
                acodec = "mp3",
                fileSizeBytes = size,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = estimated
            )
        }
        val m4aSource = bestAacAudio ?: bestAudio ?: combinedAudioFallback
        if (m4aSource != null) {
            val fromCombined = bestAudio == null
            val (size, estimated) = if (fromCombined) {
                estimatedConvertedAudioSize(durationSec, "m4a")
            } else {
                audioOutputSize(m4aSource, durationSec, "m4a")
            }
            options += FormatOption(
                formatId = "audiom4a:${m4aSource.formatId}",
                label = "Audio only • M4A" + if (bestAacAudio != null || (fromCombined && isAacCodec(m4aSource.acodec))) " (original)" else "",
                ext = "m4a",
                height = null,
                vcodec = null,
                acodec = m4aSource.acodec,
                fileSizeBytes = size,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = estimated
            )
        }
        val opusSource = bestOpusAudio ?: bestAudio ?: combinedAudioFallback
        if (opusSource != null) {
            val fromCombined = bestAudio == null
            val isOriginal = bestOpusAudio != null
            val (size, estimated) = when {
                isOriginal -> rawSize(opusSource, durationSec)
                fromCombined -> estimatedConvertedAudioSize(durationSec, "opus")
                else -> audioOutputSize(opusSource, durationSec, "opus")
            }
            options += FormatOption(
                formatId = "audioopus:${opusSource.formatId}",
                label = "Audio only • Opus" + if (isOriginal) " (original)" else "",
                ext = "opus",
                height = null,
                vcodec = null,
                acodec = if (isOriginal) opusSource.acodec else "opus",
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
     * Options for 4K (2160p) and higher resolutions:
     *  - "Highest quality": best video stream (highest bitrate) + untouched best original audio.
     *  - 4K + MP3 audio: MP4 video + audio transcoded to 320 kbps MP3 while merging.
     *  - 4K + Opus audio: MP4 video + original Opus stream (or transcoded to Opus).
     *  - standard MP4 with original audio and WebM with Opus, when distinct.
     */
    private fun addUhdOptions(
        options: MutableList<FormatOption>,
        height: Int,
        videos: List<VideoFormat>,
        bestAudio: VideoFormat,
        bestOpusAudio: VideoFormat?,
        bestAacAudio: VideoFormat?,
        bestWebmAudio: VideoFormat?,
        durationSec: Long?
    ) {
        val added = HashSet<String>()
        fun add(opt: FormatOption) {
            if (added.add(opt.formatId)) options += opt
        }

        val p = "${height}p"
        val qualityVideo = pickBestQualityVideo(videos)
        val mp4Video = pickBestVideo(videos)
        val webmVideo = pickBestWebmVideo(videos)

        // 1. Highest quality: highest-bitrate 4K video + untouched original audio.
        if (qualityVideo != null) {
            val useWebm = isWebm(qualityVideo) && bestOpusAudio != null
            val audio = if (useWebm) bestOpusAudio!! else (bestAacAudio ?: bestAudio)
            val (size, est) = mergedSize(qualityVideo, audio, durationSec)
            add(
                FormatOption(
                    formatId = (if (useWebm) "mergewebm:" else "merge:") + "${qualityVideo.formatId}+${audio.formatId}",
                    label = "$p • Highest quality • ${if (useWebm) "WebM" else "MP4"} • Original audio",
                    ext = if (useWebm) "webm" else "mp4",
                    height = height,
                    vcodec = qualityVideo.vcodec,
                    acodec = audio.acodec,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = est
                )
            )
        }

        // 2. 4K + MP3 audio (transcoded to 320 kbps during merge).
        if (mp4Video != null) {
            val (vSize, _) = rawSize(mp4Video, durationSec)
            val (aSize, _) = audioOutputSize(bestAudio, durationSec, "mp3")
            val total = if (vSize != null && aSize != null) vSize + aSize else null
            add(
                FormatOption(
                    formatId = "mergemp3:${mp4Video.formatId}+${bestAudio.formatId}",
                    label = "$p • MP4 • Video + MP3 audio",
                    ext = "mp4",
                    height = height,
                    vcodec = mp4Video.vcodec,
                    acodec = "mp3",
                    fileSizeBytes = total,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = true
                )
            )
        }

        // 3. 4K + Opus audio (original Opus copied, or best audio transcoded to Opus).
        if (mp4Video != null) {
            val opusSrc = bestOpusAudio ?: bestAudio
            if (bestOpusAudio != null) {
                val (size, est) = mergedSize(mp4Video, opusSrc, durationSec)
                add(
                    FormatOption(
                        formatId = "mergeopus:${mp4Video.formatId}+${opusSrc.formatId}",
                        label = "$p • MP4 • Video + Opus audio",
                        ext = "mp4",
                        height = height,
                        vcodec = mp4Video.vcodec,
                        acodec = opusSrc.acodec,
                        fileSizeBytes = size,
                        isAudioOnly = false,
                        isVideoOnly = false,
                        sizeIsEstimate = est
                    )
                )
            } else {
                val (vSize, _) = rawSize(mp4Video, durationSec)
                val (aSize, _) = audioOutputSize(opusSrc, durationSec, "opus")
                val total = if (vSize != null && aSize != null) vSize + aSize else null
                add(
                    FormatOption(
                        formatId = "mergeopust:${mp4Video.formatId}+${opusSrc.formatId}",
                        label = "$p • MP4 • Video + Opus audio",
                        ext = "mp4",
                        height = height,
                        vcodec = mp4Video.vcodec,
                        acodec = "opus",
                        fileSizeBytes = total,
                        isAudioOnly = false,
                        isVideoOnly = false,
                        sizeIsEstimate = true
                    )
                )
            }
        }

        // 4. Standard MP4 with original audio (e.g. AV1/H.264 + AAC).
        if (mp4Video != null) {
            val audio = bestAacAudio ?: bestAudio
            val (size, est) = mergedSize(mp4Video, audio, durationSec)
            add(
                FormatOption(
                    formatId = "merge:${mp4Video.formatId}+${audio.formatId}",
                    label = "$p • MP4 • Video + Audio",
                    ext = "mp4",
                    height = height,
                    vcodec = mp4Video.vcodec,
                    acodec = audio.acodec,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = est
                )
            )
        }

        // 5. WebM with Opus when a distinct WebM video stream exists.
        if (webmVideo != null && bestWebmAudio != null) {
            val (size, est) = mergedSize(webmVideo, bestWebmAudio, durationSec)
            add(
                FormatOption(
                    formatId = "mergewebm:${webmVideo.formatId}+${bestWebmAudio.formatId}",
                    label = "$p • WebM • Video + Audio",
                    ext = "webm",
                    height = height,
                    vcodec = webmVideo.vcodec,
                    acodec = bestWebmAudio.acodec,
                    fileSizeBytes = size,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = est
                )
            )
        }
    }

    /**
     * Makes displayed sizes as accurate as possible:
     *  - options with exact yt-dlp file sizes are already exact.
     *  - options whose size is missing or estimated (e.g. Twitter's progressive MP4s carry a
     *    bitrate guess that can be far off) are probed for the real Content-Length of their
     *    direct media URL. Probes run in parallel with short timeouts and are cached.
     *  - adaptive/HLS/DASH streams are left with their bitrate × duration estimate.
     *  - converted audio keeps its target-format estimate; MP3/Opus or AAC audio that is
     *    only remuxed uses the probed source size; 4K+MP3 uses the probed video size plus
     *    the MP3 estimate.
     */
    private suspend fun resolveSizes(
        options: List<FormatOption>,
        raw: List<VideoFormat>,
        durationSec: Long?
    ): List<FormatOption> {
        if (options.isEmpty()) return options
        val byId = raw.mapNotNull { f -> f.formatId?.let { it to f } }.toMap()

        data class Plan(
            val optIndex: Int,
            val formats: List<VideoFormat>,
            val mixedTarget: String? = null,
            val mixedAudio: VideoFormat? = null
        )

        val plans = mutableListOf<Plan>()
        options.forEachIndexed { index, opt ->
            val fid = opt.formatId
            when {
                fid.startsWith("audiomp3:") -> return@forEachIndexed
                fid.startsWith("audiom4a:") -> {
                    val src = byId[fid.removePrefix("audiom4a:")] ?: return@forEachIndexed
                    // A muxed stream used only as an audio source must keep the audio-size
                    // estimate; probing it would count the video bytes too.
                    if (codecValue(src.vcodec) != null) return@forEachIndexed
                    // Only exact when the source already is AAC (remux); otherwise it is an estimate.
                    if (!isAacCodec(src.acodec)) return@forEachIndexed
                    if (src.fileSize > 0L || canProbe(src)) plans += Plan(index, listOf(src))
                    return@forEachIndexed
                }
                fid.startsWith("audioopus:") -> {
                    val src = byId[fid.removePrefix("audioopus:")] ?: return@forEachIndexed
                    if (codecValue(src.vcodec) != null) return@forEachIndexed
                    if (!isOpusCodec(src)) return@forEachIndexed
                    if (src.fileSize > 0L || canProbe(src)) plans += Plan(index, listOf(src))
                    return@forEachIndexed
                }
                fid.startsWith("mergemp3:") || fid.startsWith("mergeopust:") -> {
                    val ids = fid.substringAfter(':').split("+")
                    if (ids.size != 2) return@forEachIndexed
                    val vid = byId[ids[0]] ?: return@forEachIndexed
                    val aud = byId[ids[1]] ?: return@forEachIndexed
                    val target = if (fid.startsWith("mergemp3:")) "mp3" else "opus"
                    if (vid.fileSize > 0L || canProbe(vid)) {
                        plans += Plan(index, listOf(vid), mixedTarget = target, mixedAudio = aud)
                    }
                    return@forEachIndexed
                }
            }
            if (opt.fileSizeBytes != null && !opt.sizeIsEstimate) return@forEachIndexed
            val ids = optionFormatIds(fid)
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
            val opt = options[plan.optIndex]
            if (plan.mixedTarget != null && plan.mixedAudio != null) {
                val videoSize = sizes.firstOrNull() ?: continue
                val (audioSize, _) = audioOutputSize(plan.mixedAudio, durationSec, plan.mixedTarget)
                if (audioSize == null) continue
                result[plan.optIndex] = opt.copy(fileSizeBytes = videoSize + audioSize, sizeIsEstimate = true)
            } else {
                if (sizes.any { it == null }) continue
                val total = sizes.filterNotNull().sum()
                result[plan.optIndex] = opt.copy(fileSizeBytes = total, sizeIsEstimate = false)
            }
        }
        return result
    }

    private fun optionFormatIds(formatId: String): List<String> = when {
        formatId.startsWith("mergewebm:") -> formatId.removePrefix("mergewebm:").split("+")
        formatId.startsWith("mergemp3:") -> formatId.removePrefix("mergemp3:").split("+")
        formatId.startsWith("mergeopus:") -> formatId.removePrefix("mergeopus:").split("+")
        formatId.startsWith("mergeopust:") -> formatId.removePrefix("mergeopust:").split("+")
        formatId.startsWith("merge:") -> formatId.removePrefix("merge:").split("+")
        formatId.startsWith("single:") -> listOf(formatId.removePrefix("single:"))
        formatId.startsWith("audiomp3:") -> listOf(formatId.removePrefix("audiomp3:"))
        formatId.startsWith("audiom4a:") -> listOf(formatId.removePrefix("audiom4a:"))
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
        // A single ranged GET returns the total size via Content-Range on most CDNs and avoids
        // wasting a round trip on servers that reject HEAD or omit Content-Length on it.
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
        } finally {
            runCatching { get.inputStream?.close() }
            get.disconnect()
        }
        // Fallback for servers that answer HEAD with Content-Length but not a ranged GET.
        val head = openMediaConnection(mediaUrl, headers, "HEAD")
        try {
            if (head.responseCode in 200..299) {
                val len = head.contentLengthLong
                if (len > 0) return@runCatching len
            }
        } finally {
            head.disconnect()
        }
        null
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

    private fun heightOf(f: VideoFormat): Int? {
        val actual = f.height.takeIf { it > 0 }
        // Some YouTube clients report cropped or rotated dimensions (e.g. 1072 for 1080p,
        // 2068 for 2160p, 608 for 480p, or 1920-high vertical Shorts labelled 1080p) while
        // format_note still carries the standard quality label. Prefer that label whenever
        // present so options read "1080p"/"2160p" and 4K options still trigger.
        val noteHeight = RESOLUTION_NOTE.find(f.formatNote.orEmpty())
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
        if (noteHeight != null) return noteHeight
        return actual
    }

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

    /** True for the video's original/default audio track (yt-dlp marks it in format_note). */
    private fun isOriginalAudio(f: VideoFormat): Boolean {
        val note = f.formatNote.orEmpty().lowercase(Locale.US)
        return note.contains("original") || note.contains("(default)")
    }

    /** Prefers direct original-language m4a/AAC audio (merges cleanly into MP4), then bitrate. */
    private fun pickBestAudio(candidates: List<VideoFormat>): VideoFormat? =
        candidates.maxWithOrNull(
            compareBy<VideoFormat> { if (it.manifestUrl.isNullOrBlank()) 1 else 0 }
                .thenBy { if (isOriginalAudio(it)) 1 else 0 }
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

    /** Best WebM (Opus) audio stream, preferring direct original-language tracks then bitrate. */
    private fun pickBestWebmAudio(candidates: List<VideoFormat>): VideoFormat? =
        candidates.filter { isWebm(it) }.maxWithOrNull(
            compareBy<VideoFormat> { if (it.manifestUrl.isNullOrBlank()) 1 else 0 }
                .thenBy { if (isOriginalAudio(it)) 1 else 0 }
                .thenBy { if (it.tbr > 0) it.tbr else it.abr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    private fun isAacCodec(codec: String?): Boolean {
        val c = codecValue(codec)?.lowercase(Locale.US) ?: return false
        return c.startsWith("mp4a") || c.startsWith("aac")
    }

    private fun isOpusCodec(f: VideoFormat): Boolean {
        val c = codecValue(f.acodec)?.lowercase(Locale.US).orEmpty()
        return c.startsWith("opus") ||
            (c.isEmpty() && f.formatId.orEmpty().lowercase(Locale.US).contains("opus"))
    }

    /** Best audio-only stream whose codec is Opus (YouTube formats 249/250/251, etc.). */
    private fun pickBestOpusAudio(candidates: List<VideoFormat>): VideoFormat? =
        candidates.filter { isOpusCodec(it) }.maxWithOrNull(
            compareBy<VideoFormat> { if (it.manifestUrl.isNullOrBlank()) 1 else 0 }
                .thenBy { if (isOriginalAudio(it)) 1 else 0 }
                .thenBy { if (it.tbr > 0) it.tbr else it.abr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    /** Best AAC audio-only stream (YouTube format 140, etc.). */
    private fun pickBestAacAudio(candidates: List<VideoFormat>): VideoFormat? =
        candidates.filter { isAacCodec(it.acodec) }.maxWithOrNull(
            compareBy<VideoFormat> { if (it.manifestUrl.isNullOrBlank()) 1 else 0 }
                .thenBy { if (isOriginalAudio(it)) 1 else 0 }
                .thenBy { if (it.tbr > 0) it.tbr else it.abr }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    /** Best video stream by bitrate (used for the 4K "Highest quality" option). */
    private fun pickBestQualityVideo(candidates: List<VideoFormat>): VideoFormat? =
        candidates.maxWithOrNull(
            compareBy<VideoFormat> { if (!isAdaptive(it)) 1 else 0 }
                .thenBy { it.tbr }
                .thenBy { codecScore(it.vcodec) }
                .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
        )

    /** Smallest muxed (video+audio) stream, used for audio extraction when no audio-only stream exists. */
    private fun pickCombinedAudioSource(candidates: List<VideoFormat>): VideoFormat? =
        candidates.filter { isCombinedFormat(it) || isLooseFormat(it) }
            .minWithOrNull(
                compareBy<VideoFormat> { if (it.tbr > 0) 0 else 1 }
                    .thenBy { it.tbr }
                    .thenBy { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }
            )

    /** Typical converted-audio size estimate for an audio track extracted from a muxed stream. */
    private fun estimatedConvertedAudioSize(durationSec: Long?, target: String): Pair<Long?, Boolean> {
        if (durationSec == null || durationSec <= 0) return null to true
        val kbps = when (target) {
            "mp3" -> 245L
            "m4a" -> 128L
            "opus" -> 128L
            else -> 192L
        }
        return ((kbps * 1000L / 8L * durationSec) to true)
    }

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

    /** Parses the current percentage from yt-dlp or aria2c progress output lines. */
    private fun extractPercent(line: String): Float? {
        // Built-in yt-dlp: "[download]  10.3% of 614.43KiB at 990.35KiB/s ETA 00:00"
        Regex("""\[download]\s+(\d+(?:\.\d+)?)%""").find(line)?.let {
            return it.groupValues[1].toFloatOrNull()?.coerceIn(0f, 100f)
        }
        // aria2c console readout / summary: "[#e32f1e 96KiB/614KiB(15%) CN:1 DL:52KiB ETA:9s]"
        Regex("""\((\d+(?:\.\d+)?)%\)""").find(line)?.let {
            return it.groupValues[1].toFloatOrNull()?.coerceIn(0f, 100f)
        }
        return null
    }

    private fun extractSpeed(line: String): String {
        // Built-in yt-dlp progress: "[download]  10.3% of 614.43KiB at 990.35KiB/s ETA 00:00"
        Regex("(\\d+\\.?\\d*\\s*[KMGT]i?B/s)").find(line)?.let {
            return it.groupValues.getOrNull(1).orEmpty().trim()
        }
        // aria2c summary: "[#e32f1e 96KiB/614KiB(15%) CN:1 DL:52KiB ETA:9s]"
        Regex("DL:([0-9.]+\\s*[KMGT]?i?B)").find(line)?.let {
            return it.groupValues.getOrNull(1).orEmpty().trim() + "/s"
        }
        return ""
    }

    /** Extracts "ETA:9s" / "ETA:1m20s" from an aria2c progress line as mm:ss. */
    private fun extractAria2cEta(line: String): String? {
        val m = Regex("ETA:(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s)?").find(line) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val min = m.groupValues[2].toLongOrNull() ?: 0L
        val s = m.groupValues[3].toLongOrNull() ?: 0L
        val total = h * 3600 + min * 60 + s
        if (total <= 0) return null
        return formatEta(total)
    }

    companion object {
        private const val TAG = "YtDlpEngine"
        const val BUNDLED_YTDLP_VERSION = "2026.12.12"
        private const val BUNDLED_YTDLP_ASSET = "ytdlp"
        private const val META_CACHE_SIZE = 16
        private const val META_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val PROBE_CONNECT_TIMEOUT_MS = 3000
        private const val PROBE_READ_TIMEOUT_MS = 3000
        private const val PROBE_CACHE_MAX = 400
        private const val UHD_HEIGHT = 2160
        private const val YOUTUBE_FAST_EXTRACTOR_ARGS = "youtube:player_client=visionos;skip=hls,dash"
        private const val YOUTUBE_DOWNLOAD_EXTRACTOR_ARGS = "youtube:player_client=visionos"
        private const val ANALYSIS_SOCKET_TIMEOUT = "10"
        private const val ANALYSIS_EXTRACTOR_RETRIES = "1"
        private val RESOLUTION_NOTE = Regex("(\\d{3,4})p")
    }
}
