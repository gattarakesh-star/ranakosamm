package com.tanakosam.downloader.data.engine

import android.net.Uri
import android.util.Log
import com.tanakosam.downloader.domain.model.FormatOption
import com.tanakosam.downloader.domain.model.VideoMeta
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fast metadata extraction for non-YouTube links.
 *
 * Starting yt-dlp's bundled Python runtime costs ~3 seconds on a phone. For the common link
 * types below we can analyze directly with a single quick HTTP request and hand the existing
 * native download pipeline a `direct:<url>` option:
 *
 *  - Instagram photos / videos / reels / mixed carousels (page JSON)
 *  - Dailymotion (public player metadata API)
 *  - Twitter / X videos (best-effort public fxtwitter mirror)
 *  - Generic web pages exposing a direct MP4 via og:video, <video>/<source> or embedded JSON
 *
 * Any miss or timeout returns null and the caller falls back to yt-dlp as before. Known
 * multi-format sites (TikTok, Vimeo, Facebook, ...) are left to yt-dlp so we do not replace
 * their rich quality list with a single low-res preview file.
 */
object FastLinkAnalyzer {
    private const val TAG = "FastLinkAnalyzer"
    private const val CONNECT_TIMEOUT_MS = 2500
    private const val READ_TIMEOUT_MS = 3000
    private const val TOTAL_BUDGET_MS = 4500L
    private const val TWITTER_CONNECT_TIMEOUT_MS = 2200
    private const val TWITTER_READ_TIMEOUT_MS = 2600
    private const val TWITTER_ATTEMPT_BUDGET_MS = 3200L
    private const val TWITTER_TOTAL_BUDGET_MS = 6000L
    private const val TWITTER_SIZE_CACHE_MAX = 240
    private const val MAX_HTML_BYTES = 2 * 1024 * 1024
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val DM_ID_REGEX = Regex(
        "(?:dailymotion\\.com/(?:video|embed/video)|dai\\.ly)/([A-Za-z0-9]+)",
        RegexOption.IGNORE_CASE
    )
    private val TWITTER_STATUS_REGEX = Regex(
        "(?:twitter\\.com|x\\.com)/(?:([A-Za-z0-9_]+)/)?status(?:es)?/(\\d+)",
        RegexOption.IGNORE_CASE
    )
    private val TWITTER_RESOLUTION_REGEX = Regex("""(?:^|/)(\d{2,4})x(\d{2,4})(?:/|$)""")
    private val twitterSizeCache = ConcurrentHashMap<String, Long>()
    private val META_REGEX = Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val TITLE_REGEX = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
    private val VIDEO_TAG_REGEX = Regex("<video\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val SOURCE_TAG_REGEX = Regex("<source\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val DIRECT_MP4_REGEX = Regex(
        """https?://[^"'<>\\\s]+?\.(?:mp4|webm|mov|m4v)(?:\?[^"'<>\\\s]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val THUMB_DIMENSION_REGEX = Regex("""(?<![0-9])(\d{2,4})x(\d{2,4})(?![0-9])""")
    private val THUMB_FILENAME_REGEX = Regex("""(?:^|[_.-])t(?:\.av1)?\.(?:mp4|webm|mov|m4v)$""")

    /** HTML already fetched by the direct-link probe, so generic analysis avoids a second request. */
    data class PageHtml(val url: String, val html: String)

    suspend fun analyze(rawUrl: String, prefetchedPage: PageHtml? = null): VideoMeta? =
        withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) return@withContext null
        val host = runCatching { URL(url).host?.lowercase(Locale.US).orEmpty() }.getOrDefault("")
        if (host.isBlank()) return@withContext null

        val started = System.currentTimeMillis()
        val meta = try {
            when {
                InstagramImageExtractor.isInstagramUrl(url) -> analyzeInstagram(url)
                host == "dailymotion.com" || host.endsWith(".dailymotion.com") ||
                    host == "dai.ly" -> analyzeDailymotion(url)
                host == "twitter.com" || host.endsWith(".twitter.com") ||
                    host == "x.com" || host.endsWith(".x.com") -> analyzeTwitter(url)
                KnownSiteHosts.isXHamsterHost(host) -> analyzeXHamster(url)
                !KnownSiteHosts.isKnownPageHost(host) ->
                    analyzeGenericPage(url, prefetchedPage)
                else -> null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Fast analysis failed for $url: ${t.message}")
            null
        }
        if (meta != null) {
            Log.i(
                TAG,
                "Fast analyzed $url in ${System.currentTimeMillis() - started}ms " +
                    "(${meta.formats.size} options)"
            )
        }
        meta
    }

    // ---- Instagram ----------------------------------------------------------

    private suspend fun analyzeInstagram(url: String): VideoMeta? {
        val post = InstagramImageExtractor.fetchMedia(
            url,
            connectTimeoutMs = 1800,
            readTimeoutMs = 2200
        ) ?: return null
        val options = ArrayList<FormatOption>()
        val images = post.images.map { it.trim() }.filter { it.startsWith("http") }.distinct()
        if (images.size > 1 && post.videos.isEmpty()) {
            options += FormatOption(
                formatId = "images:" + JSONArray(images).toString(),
                label = "All ${images.size} images",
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
        post.videos.forEachIndexed { index, video ->
            val height = video.height.takeIf { it > 0 }
            val label = buildString {
                append(if (post.videos.size > 1) "Video ${index + 1}" else "Video")
                append(" • ")
                if (height != null) append("${height}p • ")
                append("Original quality • MP4")
            }
            options += FormatOption(
                formatId = "direct:${video.url}",
                label = label,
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
        images.forEachIndexed { index, imageUrl ->
            val ext = imageExtension(imageUrl)
            val label = when {
                post.videos.isNotEmpty() && images.size == 1 -> "Cover photo • ${ext.uppercase(Locale.US)}"
                images.size > 1 -> "Image ${index + 1} • ${ext.uppercase(Locale.US)}"
                else -> "Image • ${ext.uppercase(Locale.US)}"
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
        if (options.isEmpty()) return null
        return meta(
            url = url,
            id = post.shortcode,
            title = post.title,
            thumbnail = images.firstOrNull(),
            uploader = post.uploader,
            durationSeconds = null,
            formats = options
        )
    }

    // ---- Dailymotion --------------------------------------------------------

    private fun analyzeDailymotion(url: String): VideoMeta? {
        val id = DM_ID_REGEX.find(url)?.groupValues?.getOrNull(1) ?: return null
        if (!id.matches(Regex("[A-Za-z0-9]+"))) return null
        val endpoint = "https://www.dailymotion.com/player/metadata/video/$id"
        val body = httpGet(endpoint, accept = "application/json,text/plain,*/*") ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.has("error") && !root.has("qualities")) return null

        val found = LinkedHashMap<String, Int>()
        fun walk(node: Any?) {
            when (node) {
                is JSONObject -> {
                    val u = node.optString("url")
                    val type = (node.optString("type") + " " + node.optString("mime_type")).lowercase(Locale.US)
                    val lowerUrl = u.lowercase(Locale.US)
                    val direct = u.startsWith("http") && !lowerUrl.contains(".m3u8") &&
                        !lowerUrl.contains(".mpd") &&
                        (isDirectVideoUrl(u) || type.contains("mp4") || type.contains("video/") ||
                            lowerUrl.contains(".mp4"))
                    if (direct) {
                        val h = node.optInt("height", 0).let { if (it > 0) it else node.optInt("quality", 0) }
                        found[u] = maxOf(found[u] ?: 0, h)
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k.equals("subtitles", true) || k.equals("thumbnails", true)) continue
                        walk(node.opt(k))
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) walk(node.opt(i))
                }
            }
        }
        walk(root)
        if (found.isEmpty()) return null

        val options = found.entries
            .sortedByDescending { it.value }
            .take(6)
            .map { (videoUrl, height) ->
                FormatOption(
                    formatId = "direct:$videoUrl",
                    label = if (height > 0) "${height}p • MP4" else "Video • MP4",
                    ext = "mp4",
                    height = height.takeIf { it > 0 },
                    vcodec = null,
                    acodec = null,
                    fileSizeBytes = null,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = true
                )
            }
        val owner = when (val o = root.opt("owner")) {
            is JSONObject -> o.optString("screenname").ifBlank { o.optString("username") }
            is String -> o
            else -> null
        }
        val thumbnail = root.optString("thumbnail_url").takeIf { it.startsWith("http") }
            ?: root.optString("thumbnail_720_url").takeIf { it.startsWith("http") }
        val duration = root.optLong("duration", 0L).takeIf { it > 0 }
        val title = root.optString("title").trim().ifBlank { "Dailymotion video $id" }
        return meta(url, id, title, thumbnail, owner, duration, options)
    }

    // ---- Twitter / X --------------------------------------------------------

    private data class TwitterVariant(
        val url: String,
        val height: Int?,
        val bitrate: Long?,
        val codec: String?
    )

    private data class PendingTwitterFormat(
        val url: String,
        val videoIndex: Int,
        val videoCount: Int,
        val height: Int?,
        val bitrate: Long?,
        val durationSeconds: Double?
    )

    private suspend fun analyzeTwitter(url: String): VideoMeta? {
        val match = TWITTER_STATUS_REGEX.find(url) ?: return null
        val user = match.groupValues[1].takeIf { it.isNotBlank() }
        val id = match.groupValues[2]
        val root = fetchTwitterStatus(id, user) ?: return null
        if (root.optInt("code", 200) !in 200..299) return null
        val tweet = root.optJSONObject("tweet") ?: root.optJSONObject("status") ?: return null
        val author = tweet.optJSONObject("author")
        val media = tweet.optJSONObject("media")

        val videoObjects = ArrayList<JSONObject>()
        media?.optJSONArray("videos")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { videoObjects += it }
        }
        if (videoObjects.isEmpty()) {
            media?.optJSONArray("all")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val type = item.optString("type").lowercase(Locale.US)
                    val format = item.optString("format").lowercase(Locale.US)
                    if (type == "video" || type == "gif" || format.startsWith("video/")) {
                        videoObjects += item
                    }
                }
            }
        }

        val pending = ArrayList<PendingTwitterFormat>()
        val seenUrls = HashSet<String>()
        var durationSeconds: Double? = null
        for ((videoIndex, v) in videoObjects.withIndex()) {
            val duration = v.optDouble("duration", 0.0)
                .takeIf { it.isFinite() && it > 0.0 }
            if (durationSeconds == null && duration != null) durationSeconds = duration
            for (variant in parseTwitterVariants(v)) {
                if (!seenUrls.add(variant.url)) continue
                pending += PendingTwitterFormat(
                    url = variant.url,
                    videoIndex = videoIndex,
                    videoCount = videoObjects.size,
                    height = variant.height,
                    bitrate = variant.bitrate,
                    durationSeconds = duration
                )
            }
        }

        // Twitter exposes progressive MP4s whose exact sizes are not in the JSON. Probe all
        // variants concurrently with a tiny ranged request; this adds ~0.3-0.5s in parallel and
        // lets Details show exact sizes instead of "Size: unknown".
        val sizes = probeTwitterSizes(pending.map { it.url }.distinct())
        val options = ArrayList<FormatOption>()
        for (item in pending) {
            val probedSize = sizes[item.url]
            val estimatedSize = if (probedSize == null) {
                estimateTwitterSize(item.bitrate, item.durationSeconds)
            } else null
            val size = probedSize ?: estimatedSize
            val h = item.height
            options += FormatOption(
                formatId = "direct:${item.url}",
                label = buildString {
                    if (item.videoCount > 1) append("Video ${item.videoIndex + 1} • ")
                    else append("Video • ")
                    if (h != null) append("${h}p • ")
                    append("MP4")
                },
                ext = "mp4",
                height = h,
                vcodec = null,
                acodec = null,
                fileSizeBytes = size,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = probedSize == null
            )
        }

        val photos = media?.optJSONArray("photos")
        if (photos != null) {
            for (i in 0 until photos.length()) {
                val p = photos.optJSONObject(i) ?: continue
                val photoUrl = p.optString("url")
                if (!photoUrl.startsWith("http")) continue
                val ext = imageExtension(photoUrl)
                options += FormatOption(
                    formatId = "image:$photoUrl",
                    label = if (photos.length() > 1) "Image ${i + 1} • ${ext.uppercase(Locale.US)}"
                    else "Image • ${ext.uppercase(Locale.US)}",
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
        }
        if (options.isEmpty()) return null
        val text = tweet.optString("text").trim().lineSequence().firstOrNull()?.trim().orEmpty()
        val title = text.take(90).ifBlank {
            val name = author?.optString("name")?.trim().orEmpty()
            if (name.isNotBlank()) "Video by $name" else "Twitter video $id"
        }
        val thumbnail = videoObjects.firstOrNull()?.optString("thumbnail_url")
            ?.takeIf { it.startsWith("http") }
            ?: photos?.optJSONObject(0)?.optString("url")?.takeIf { it.startsWith("http") }
        return meta(
            url = url,
            id = id,
            title = title,
            thumbnail = thumbnail,
            uploader = author?.optString("screen_name")?.takeIf { it.isNotBlank() }
                ?: author?.optString("name")?.takeIf { it.isNotBlank() },
            durationSeconds = durationSeconds?.let { (it + 0.5).toLong() }?.takeIf { it > 0 },
            formats = options
        )
    }

    /**
     * Fetches fxtwitter metadata with short per-request deadlines and different API forms.
     * A single transient timeout must not drop the user into the ~6s yt-dlp startup path.
     */
    private fun fetchTwitterStatus(id: String, user: String?): JSONObject? {
        val endpoints = LinkedHashSet<String>()
        endpoints += "https://api.fxtwitter.com/2/status/$id"
        if (user != null) {
            endpoints += "https://api.fxtwitter.com/$user/status/$id"
            endpoints += "https://api.fxtwitter.com/status/$id"
        } else {
            endpoints += "https://api.fxtwitter.com/status/$id"
        }
        val deadline = System.currentTimeMillis() + TWITTER_TOTAL_BUDGET_MS
        for (endpoint in endpoints) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining < 500L) break
            val attemptBudget = minOf(TWITTER_ATTEMPT_BUDGET_MS, remaining)
            val body = httpGet(
                endpoint,
                accept = "application/json",
                maxBytes = 512 * 1024,
                connectTimeoutMs = minOf(TWITTER_CONNECT_TIMEOUT_MS, attemptBudget.toInt()),
                readTimeoutMs = minOf(TWITTER_READ_TIMEOUT_MS, attemptBudget.toInt()),
                totalBudgetMs = attemptBudget
            ) ?: continue
            val root = runCatching { JSONObject(body) }.getOrNull() ?: continue
            if (root.optInt("code", 200) !in 200..299) continue
            val tweet = root.optJSONObject("tweet") ?: root.optJSONObject("status") ?: continue
            if (tweet.length() > 0) return root
        }
        return null
    }

    private fun parseTwitterVariants(video: JSONObject): List<TwitterVariant> {
        val found = LinkedHashMap<String, TwitterVariant>()
        val videoHeight = video.optInt("height", 0).takeIf { it > 0 }
        fun add(rawUrl: String?, bitrateRaw: Long?, codecRaw: String?) {
            val mediaUrl = rawUrl?.trim().orEmpty()
            if (!mediaUrl.startsWith("http://") && !mediaUrl.startsWith("https://")) return
            if (found.containsKey(mediaUrl)) return
            val path = mediaUrl.substringBefore('?').substringBefore('#')
            val lowerPath = path.lowercase(Locale.US)
            if (lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".mpd")) return
            if (!lowerPath.endsWith(".mp4") && !lowerPath.endsWith(".m4v")) return
            val dim = TWITTER_RESOLUTION_REGEX.find(path)
            val height = dim?.groupValues?.getOrNull(2)?.toIntOrNull()?.takeIf { it > 0 }
            found[mediaUrl] = TwitterVariant(
                url = mediaUrl,
                height = height,
                bitrate = bitrateRaw?.takeIf { it > 0 },
                codec = codecRaw?.trim()?.takeIf { it.isNotBlank() && it != "none" }
            )
        }

        video.optJSONArray("formats")?.let { arr ->
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val container = f.optString("container").lowercase(Locale.US)
                val rawUrl = f.optString("url")
                val path = rawUrl.substringBefore('?').lowercase(Locale.US)
                if (container == "mp4" || path.endsWith(".mp4") || path.endsWith(".m4v")) {
                    add(rawUrl, f.optLong("bitrate", 0L), f.optString("codec"))
                }
            }
        }
        video.optJSONArray("variants")?.let { arr ->
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val contentType = f.optString("content_type").lowercase(Locale.US)
                val rawUrl = f.optString("url")
                val path = rawUrl.substringBefore('?').lowercase(Locale.US)
                if (contentType.contains("video/mp4") || path.endsWith(".mp4") || path.endsWith(".m4v")) {
                    add(rawUrl, f.optLong("bitrate", 0L), f.optString("codec"))
                }
            }
        }
        // Top-level url is the best progressive MP4; keep it even if formats/variants are absent.
        add(video.optString("url"), null, null)
        val variants = found.values.map { variant ->
            if (variant.height == null && found.size == 1) variant.copy(height = videoHeight) else variant
        }.sortedWith(
            compareByDescending<TwitterVariant> { it.height ?: 0 }
                .thenByDescending { it.bitrate ?: 0L }
        )
        return variants
    }

    private suspend fun probeTwitterSizes(urls: List<String>): Map<String, Long> {
        if (urls.isEmpty()) return emptyMap()
        val result = HashMap<String, Long>()
        val missing = ArrayList<String>()
        for (url in urls) {
            val cached = twitterSizeCache[url]?.takeIf { it > 0 }
            if (cached != null) result[url] = cached else missing += url
        }
        if (missing.isEmpty()) return result
        val probed = coroutineScope {
            missing.map { url ->
                async(Dispatchers.IO) { url to probeTwitterSize(url) }
            }.awaitAll()
        }
        for ((url, size) in probed) {
            if (size == null || size <= 0) continue
            if (twitterSizeCache.size >= TWITTER_SIZE_CACHE_MAX) twitterSizeCache.clear()
            twitterSizeCache[url] = size
            result[url] = size
        }
        return result
    }

    private fun probeTwitterSize(mediaUrl: String): Long? {
        val conn = try {
            (URL(mediaUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1400
                readTimeout = 1400
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("User-Agent", BROWSER_UA)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Range", "bytes=0-0")
            }
        } catch (_: Throwable) {
            return null
        }
        return try {
            when (conn.responseCode) {
                206 -> conn.getHeaderField("Content-Range")
                    ?.substringAfterLast('/')?.trim()?.toLongOrNull()?.takeIf { it > 0 }
                200 -> conn.contentLengthLong.takeIf { it > 0 }
                else -> null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun estimateTwitterSize(bitrate: Long?, durationSeconds: Double?): Long? {
        if (bitrate == null || bitrate <= 0 || durationSeconds == null || durationSeconds <= 0) {
            return null
        }
        return (bitrate.toDouble() * durationSeconds / 8.0).toLong().takeIf { it > 0 }
    }

    // ---- xHamster -----------------------------------------------------------

    private data class HlsVariant(
        val formatId: String,
        val url: String,
        val height: Int,
        val bandwidth: Long,
        val vcodec: String?,
        val acodec: String?
    )

    /**
     * Native fast xHamster analysis: parse the page's `window.initials` JSON, decrypt the
     * HLS master URL, and read the master playlist directly. The selected variant URL is
     * handed to the native ffmpeg downloader so playback starts immediately; any failure
     * falls back to the normal yt-dlp extractor.
     */
    private fun analyzeXHamster(url: String): VideoMeta? {
        val html = httpGet(url, accept = "text/html,application/xhtml+xml,*/*;q=0.8") ?: return null
        val initials = extractAssignedJson(html, "window.initials") ?: return null
        val root = runCatching { JSONObject(initials) }.getOrNull() ?: return null
        val video = root.optJSONObject("videoModel") ?: return null
        val hls = root.optJSONObject("xplayerSettings")
            ?.optJSONObject("sources")
            ?.optJSONObject("hls")
        val encodedUrl = hls?.optJSONObject("h264")?.optString("url")?.takeIf { it.isNotBlank() }
            ?: hls?.optJSONObject("av1")?.optString("url")?.takeIf { it.isNotBlank() }
            ?: return null
        val masterUrl = decipherXHamsterUrl(encodedUrl) ?: return null
        val master = httpGet(
            masterUrl,
            accept = "application/vnd.apple.mpegurl,application/x-mpegURL,*/*",
            maxBytes = 512 * 1024,
            headers = mapOf("Referer" to url)
        ) ?: return null

        val duration = video.optLong("duration", 0L).takeIf { it > 0 }
        val variants = parseCombinedHlsVariants(master, masterUrl).sortedByDescending { it.height }
        if (variants.isEmpty()) return null

        val options = ArrayList<FormatOption>()
        for (variant in variants) {
            val size = duration?.let { d ->
                (variant.bandwidth.toDouble() / 8.0 * d.toDouble()).toLong().takeIf { it > 0 }
            }
            options += FormatOption(
                formatId = "single:${variant.formatId}",
                label = "${variant.height}p • MP4 • Video + Audio",
                ext = "mp4",
                height = variant.height,
                vcodec = variant.vcodec,
                acodec = variant.acodec,
                fileSizeBytes = size,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = true,
                mediaUrl = variant.url,
                mediaIsHls = true,
                mediaUserAgent = BROWSER_UA,
                mediaSourceCodec = variant.acodec
            )
        }

        val audioSource = variants.minByOrNull { it.bandwidth } ?: return null
        options += audioOnlyOptionsFromCombined(audioSource, duration)

        val title = video.optString("title").trim().ifBlank { "xHamster video" }
        val uploader = video.optJSONObject("author")?.optString("name")?.trim()?.takeIf { it.isNotBlank() }
        val thumbnail = video.optString("thumbURL").takeIf { it.startsWith("http") }
            ?: video.optString("previewThumbURL").takeIf { it.startsWith("http") }
        val id = video.optString("idHashSlug").trim().takeIf { it.isNotBlank() }
            ?: video.optString("id").trim().takeIf { it.isNotBlank() }
        return meta(url, id, title.take(120), thumbnail, uploader, duration, options)
    }

    private fun audioOnlyOptionsFromCombined(source: HlsVariant, durationSec: Long?): List<FormatOption> {
        val sourceFormatId = source.formatId
        fun est(target: String): Pair<Long?, Boolean> {
            if (durationSec == null || durationSec <= 0) return null to true
            val kbps = when (target) {
                "mp3" -> 245L
                "m4a" -> 128L
                "opus" -> 128L
                else -> 192L
            }
            return ((kbps * 1000L / 8L * durationSec) to true)
        }
        val mp3Size = est("mp3")
        val m4aSize = est("m4a")
        val opusSize = est("opus")
        val url = source.url
        val codec = source.acodec
        return listOf(
            FormatOption(
                formatId = "audiomp3:$sourceFormatId",
                label = "Audio only • MP3",
                ext = "mp3",
                height = null,
                vcodec = null,
                acodec = "mp3",
                fileSizeBytes = mp3Size.first,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = mp3Size.second,
                mediaUrl = url,
                mediaIsHls = true,
                mediaUserAgent = BROWSER_UA,
                mediaSourceCodec = codec
            ),
            FormatOption(
                formatId = "audiom4a:$sourceFormatId",
                label = "Audio only • M4A (original)",
                ext = "m4a",
                height = null,
                vcodec = null,
                acodec = "mp4a",
                fileSizeBytes = m4aSize.first,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = m4aSize.second,
                mediaUrl = url,
                mediaIsHls = true,
                mediaUserAgent = BROWSER_UA,
                mediaSourceCodec = codec
            ),
            FormatOption(
                formatId = "audioopus:$sourceFormatId",
                label = "Audio only • Opus",
                ext = "opus",
                height = null,
                vcodec = null,
                acodec = "opus",
                fileSizeBytes = opusSize.first,
                isAudioOnly = true,
                isVideoOnly = false,
                sizeIsEstimate = opusSize.second,
                mediaUrl = url,
                mediaIsHls = true,
                mediaUserAgent = BROWSER_UA,
                mediaSourceCodec = codec
            )
        )
    }

    private fun parseCombinedHlsVariants(master: String, masterUrl: String): List<HlsVariant> {
        val variants = ArrayList<HlsVariant>()
        var pendingAttrs: String? = null
        for (rawLine in master.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingAttrs = line.substringAfter(':')
                continue
            }
            if (line.startsWith("#")) continue
            val attrText = pendingAttrs ?: continue
            pendingAttrs = null
            val attrs = parseM3u8Attributes(attrText)
            val codecs = attrs["CODECS"].orEmpty().lowercase(Locale.US)
            if (!codecs.contains("mp4a") ||
                (!codecs.contains("avc1") && !codecs.contains("h264"))
            ) continue
            val bandwidth = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                ?: attrs["BANDWIDTH"]?.toLongOrNull()
                ?: continue
            if (bandwidth <= 0) continue
            val height = attrs["RESOLUTION"]?.substringAfter('x', "")?.toIntOrNull() ?: continue
            val variantUrl = runCatching { URL(URL(masterUrl), line).toString() }.getOrNull() ?: continue
            if (!variantUrl.startsWith("http://") && !variantUrl.startsWith("https://")) continue
            val tbr = bandwidth / 1000.0
            val codecParts = codecs.split(',')
            variants += HlsVariant(
                formatId = "hls-${tbr.toInt()}",
                url = variantUrl,
                height = height,
                bandwidth = bandwidth,
                vcodec = codecParts.firstOrNull { it.contains("avc1") || it.contains("h264") }?.trim(),
                acodec = codecParts.firstOrNull { it.contains("mp4a") }?.trim()
            )
        }
        return variants
    }

    private fun parseM3u8Attributes(raw: String): Map<String, String> {
        val result = HashMap<String, String>()
        for (m in M3U8_ATTR_REGEX.findAll(raw)) {
            val key = m.groupValues[1].uppercase(Locale.US)
            val value = m.groupValues[2].trim().trim('"')
            result[key] = value
        }
        return result
    }

    private fun extractAssignedJson(html: String, marker: String): String? {
        var searchFrom = 0
        while (true) {
            val markerIdx = html.indexOf(marker, searchFrom)
            if (markerIdx < 0) return null
            val eqIdx = html.indexOf('=', markerIdx + marker.length)
            if (eqIdx < 0) return null
            val start = html.indexOf('{', eqIdx)
            if (start < 0) return null
            if (html.substring(eqIdx + 1, start).isNotBlank()) {
                searchFrom = markerIdx + marker.length
                continue
            }
            var depth = 0
            var inString = false
            var escaped = false
            for (i in start until html.length) {
                val c = html[i]
                if (inString) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') inString = false
                } else {
                    when (c) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) return html.substring(start, i + 1)
                        }
                    }
                }
            }
            return null
        }
    }

    private fun decipherXHamsterUrl(encoded: String): String? {
        if (encoded.isBlank()) return null
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < encoded.length) {
            val end = minOf(i + 4, encoded.length)
            val group = encoded.substring(i, end)
            val padded = group.padEnd(4, XH_TABLE[0])
            var value = 0L
            for (ch in padded) {
                val idx = XH_TABLE_INDEX[ch] ?: return null
                value = value * 64L + idx
            }
            val bytes = byteArrayOf(
                ((value ushr 16) and 0xFF).toByte(),
                ((value ushr 8) and 0xFF).toByte(),
                (value and 0xFF).toByte()
            )
            val keep = group.length - 1
            if (keep > 0) out.write(bytes, 0, keep)
            i += 4
        }
        val data = out.toByteArray()
        if (data.size <= 4) return null
        val tailSeed = (data[data.size - 4].toLong() and 0xFFL) or
            ((data[data.size - 3].toLong() and 0xFFL) shl 8) or
            ((data[data.size - 2].toLong() and 0xFFL) shl 16) or
            ((data[data.size - 1].toLong() and 0xFFL) shl 24)
        val seed = tailSeed xor XH_KEY
        val algoIndex = ((xhMul32(seed, 0xe8980ba3L) ushr 16) % 6L).toInt()
        val algoId = XH_ORDER[algoIndex]
        val generator = XhByteGenerator(algoId, (seed + XH_KEY) and XH_MASK32)
        val plain = ByteArray(data.size - 5)
        for (j in plain.indices) {
            plain[j] = (data[j].toInt() xor generator.next()).toByte()
        }
        val decoded = String(plain, Charsets.UTF_8).trim()
        return decoded.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    // ---- Generic HTML page with a direct video URL --------------------------

    private fun analyzeGenericPage(url: String, prefetchedPage: PageHtml? = null): VideoMeta? {
        val html = prefetchedPage?.html?.takeIf { it.isNotBlank() }
            ?: httpGet(url, accept = "text/html,application/xhtml+xml,*/*;q=0.8")
            ?: return null
        val decoded = decodeHtmlEntities(html)
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u0025", "%")

        val candidates = LinkedHashMap<String, String>() // url -> ext
        fun addCandidate(raw: String?) {
            val cleaned = decodeHtmlEntities(raw.orEmpty()).trim()
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .trim('"', '\'', ' ')
            if (!cleaned.startsWith("http://") && !cleaned.startsWith("https://")) return
            val ext = directVideoExt(cleaned) ?: return
            if (isPreviewOrThumbnailMedia(cleaned)) return
            candidates.putIfAbsent(cleaned, ext)
        }

        // Highest priority: explicit social/OpenGraph video fields.
        for (key in listOf("og:video:secure_url", "og:video:url", "og:video", "twitter:player:stream")) {
            val value = metaContent(decoded, key)
            if (value != null) addCandidate(value)
        }
        // <video src="..."> and <source src="...">
        for (m in VIDEO_TAG_REGEX.findAll(decoded)) {
            addCandidate(attrValue(m.value, "src"))
            addCandidate(attrValue(m.value, "data-src"))
        }
        for (m in SOURCE_TAG_REGEX.findAll(decoded)) {
            val tag = m.value
            val type = attrValue(tag, "type").orEmpty()
            if (type.isBlank() || type.contains("video/", true)) addCandidate(attrValue(tag, "src"))
        }
        // Embedded JSON players / scripts with a plain MP4 URL.
        for (m in DIRECT_MP4_REGEX.findAll(decoded)) {
            addCandidate(m.value)
        }
        if (candidates.isEmpty()) return null

        val options = candidates.entries.take(6).mapIndexed { index, (videoUrl, ext) ->
            val prefix = if (candidates.size > 1) "Video ${index + 1}" else "Video"
            FormatOption(
                formatId = "direct:$videoUrl",
                label = "$prefix • Original quality • ${ext.uppercase(Locale.US)}",
                ext = ext,
                height = null,
                vcodec = null,
                acodec = null,
                fileSizeBytes = null,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = true
            )
        }
        val rawTitle = metaContent(decoded, "og:title")
            ?: metaContent(decoded, "twitter:title")
            ?: TITLE_REGEX.find(decoded)?.groupValues?.getOrNull(1)?.let { decodeHtmlEntities(it).trim() }
        val title = rawTitle?.trim().orEmpty().ifBlank {
            runCatching { Uri.parse(url).lastPathSegment?.substringBeforeLast('.') }.getOrNull()
                ?.ifBlank { null } ?: "Video"
        }
        val thumbnail = (metaContent(decoded, "og:image")
            ?: metaContent(decoded, "twitter:image"))?.takeIf { it.startsWith("http") }
        val duration = metaContent(decoded, "video:duration")?.toLongOrNull()
        val site = runCatching { URL(url).host?.removePrefix("www.") }.getOrNull()
        return meta(url, null, title.take(120), thumbnail, site, duration, options)
    }

    // ---- HTTP + parsing helpers --------------------------------------------

    private fun meta(url: String, id: String?, title: String, thumbnail: String?, uploader: String?,
                     durationSeconds: Long?, formats: List<FormatOption>): VideoMeta = VideoMeta(
        url = url,
        id = id,
        title = title.trim().ifBlank { "Video" },
        thumbnail = thumbnail,
        uploader = uploader,
        durationSeconds = durationSeconds,
        formats = formats
    )

    private fun imageExtension(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return when {
            path.endsWith(".png") -> "png"
            path.endsWith(".webp") -> "webp"
            path.endsWith(".gif") -> "gif"
            else -> "jpg"
        }
    }

    /**
     * Rejects short thumbnail/preview MP4s that many tube sites embed in their HTML. Treating
     * one of those as the main video hides the real multi-quality streams in yt-dlp.
     */
    private fun isPreviewOrThumbnailMedia(raw: String): Boolean {
        val lower = raw.lowercase(Locale.US)
        val host = runCatching { URL(raw).host.lowercase(Locale.US) }.getOrDefault("")
        val path = lower.substringBefore('?').substringBefore('#')
        val query = lower.substringAfter('?', "")
        if (host.split('.').any { part ->
                part.contains("thumb") || part.contains("preview") || part.contains("poster") ||
                    part.contains("sprite") || part.contains("storyboard")
            }
        ) return true
        if (path.contains("thumbnail") || path.contains("/thumb") || path.contains("preview") ||
            path.contains("storyboard") || path.contains("sprite") ||
            query.contains("thumbnail") || query.contains("preview")
        ) return true
        if (THUMB_FILENAME_REGEX.containsMatchIn(path.substringAfterLast('/'))) return true
        for (m in THUMB_DIMENSION_REGEX.findAll(path)) {
            val w = m.groupValues[1].toIntOrNull() ?: continue
            val h = m.groupValues[2].toIntOrNull() ?: continue
            if (w in 1..640 && h in 1..360 && w >= h) return true
        }
        return false
    }

    private fun isDirectVideoUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        if (lower.contains(".m3u8") || lower.contains(".mpd")) return false
        return directVideoExt(url) != null || lower.contains("video/mp4") ||
            lower.contains("=m22") || lower.contains("=m18")
    }

    private fun directVideoExt(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return when {
            path.endsWith(".mp4") || path.endsWith(".m4v") -> "mp4"
            path.endsWith(".webm") -> "webm"
            path.endsWith(".mov") -> "mov"
            else -> null
        }
    }

    private fun httpGet(
        urlStr: String,
        accept: String,
        maxBytes: Int = MAX_HTML_BYTES,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        totalBudgetMs: Long = TOTAL_BUDGET_MS
    ): String? {
        val deadline = System.currentTimeMillis() + totalBudgetMs
        var current = urlStr
        var redirects = 0
        while (redirects <= 3) {
            val remaining = (deadline - System.currentTimeMillis()).toInt()
            if (remaining < 150) return null
            val conn = try {
                (URL(current).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = minOf(connectTimeoutMs, remaining)
                    readTimeout = minOf(readTimeoutMs, remaining)
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("User-Agent", BROWSER_UA)
                    setRequestProperty("Accept", accept)
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                    setRequestProperty("Accept-Encoding", "identity")
                    headers.forEach { (key, value) -> runCatching { setRequestProperty(key, value) } }
                }
            } catch (_: Throwable) {
                return null
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return null
                    current = runCatching { URL(URL(current), location).toString() }.getOrNull() ?: return null
                    redirects++
                    continue
                }
                if (code !in 200..299) return null
                conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (out.size() < maxBytes) {
                        if (System.currentTimeMillis() > deadline) return null
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, minOf(n, maxBytes - out.size()))
                    }
                    return out.toString("UTF-8")
                }
            } catch (_: Throwable) {
                return null
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        return null
    }

    private fun metaContent(html: String, key: String): String? {
        for (m in META_REGEX.findAll(html)) {
            val tag = m.value
            val name = attrValue(tag, "property") ?: attrValue(tag, "name") ?: continue
            if (name.equals(key, ignoreCase = true)) {
                return attrValue(tag, "content")?.let { decodeHtmlEntities(it) }?.takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    private fun attrValue(tag: String, name: String): String? {
        val regex = Regex("(?:^|\\s)$name\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
        return regex.find(tag)?.groupValues?.getOrNull(1)
    }

    private fun decodeHtmlEntities(value: String): String = value
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    private val M3U8_ATTR_REGEX = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")
    private const val XH_TABLE = "mK5kEwoGMevnTQcqLdYz-jt394J6xy_10hSIPAROBW8lCUrZiHVDp2gNufsbX7aF"
    private const val XH_KEY = 1237489019L
    private val XH_ORDER = intArrayOf(4, 5, 1, 0, 2, 3)
    private val XH_TABLE_INDEX: Map<Char, Int> = XH_TABLE.withIndex().associate { it.value to it.index }
}

// ---- xHamster HLS URL decryption helpers (port of yt-dlp's XHamster extractor) ----

private const val XH_MASK32 = 0xFFFFFFFFL

private fun xhMul32(a: Long, b: Long): Long =
    ((a and XH_MASK32) * (b and XH_MASK32)) and XH_MASK32

private fun xhRotl32(x: Long, n: Int): Long {
    val value = x and XH_MASK32
    val shift = ((n % 32) + 32) % 32
    if (shift == 0) return value
    return ((value shl shift) or (value ushr (32 - shift))) and XH_MASK32
}

private class XhByteGenerator(private val algoId: Int, seed: Long) {
    private var s: Long = seed and XH_MASK32

    fun next(): Int = when (algoId) {
        0 -> {
            s = (s + 0x8164d35dL) and XH_MASK32
            var e = xhMul32(s xor (s ushr 15), 0x37c82373L)
            e = xhMul32(e xor (e ushr 13), 0x0a4955d1L)
            ((e xor (e ushr 16)) and 0xFFL).toInt()
        }
        1 -> {
            s = (xhMul32(s, 0xc2569a5dL) + 0x0299b133L) and XH_MASK32
            val shift = (((s ushr 28) + 8L) % 32L).toInt()
            (((s xor (s ushr 17)) ushr shift) and 0xFFL).toInt()
        }
        2 -> {
            s = (s + 0x697d0bb7L) and XH_MASK32
            val e = ((s xor (s shl 7)) and XH_MASK32)
            ((xhMul32(e xor (e ushr 11), 0xfb43a483L) ushr 19) and 0xFFL).toInt()
        }
        3 -> {
            s = (s + 0xe5939839L) and XH_MASK32
            val e = ((xhRotl32(s, 11) xor s) + 0x2965c351L) and XH_MASK32
            ((xhMul32(e xor (e ushr 12), 0x0228ce65L) ushr 21) and 0xFFL).toInt()
        }
        4 -> {
            s = (xhMul32(s, 0xaadad1e9L) + 0xec5e86a1L) and XH_MASK32
            val n = 32 - (s ushr 27).toInt()
            (xhRotl32(s xor (s ushr 13), n) and 0xFFL).toInt()
        }
        else -> {
            s = (s + 0xa645b893L) and XH_MASK32
            var e = xhMul32(s, 0x6a077c9dL)
            e = xhMul32(e xor (e ushr 16), 0xd6ea4269L)
            ((((e xor (e ushr 12)) + (s ushr 7)) ushr 8) and 0xFFL).toInt()
        }
    }
}
