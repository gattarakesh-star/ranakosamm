package com.tanakosam.downloader.data.engine

import android.net.Uri
import android.util.Log
import com.tanakosam.downloader.domain.model.FormatOption
import com.tanakosam.downloader.domain.model.VideoMeta
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.Dispatchers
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

    private fun analyzeTwitter(url: String): VideoMeta? {
        val match = TWITTER_STATUS_REGEX.find(url) ?: return null
        val user = match.groupValues[1].takeIf { it.isNotBlank() }
        val id = match.groupValues[2]
        val endpoint = if (user != null) {
            "https://api.fxtwitter.com/$user/status/$id"
        } else {
            "https://api.fxtwitter.com/status/$id"
        }
        val body = httpGet(endpoint, accept = "application/json") ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.optInt("code", 200) !in 200..299) return null
        val tweet = root.optJSONObject("tweet") ?: return null
        val author = tweet.optJSONObject("author")
        val media = tweet.optJSONObject("media")

        val options = ArrayList<FormatOption>()
        val videos = media?.optJSONArray("videos")
        if (videos != null) {
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val videoUrl = v.optString("url")
                if (!videoUrl.startsWith("http")) continue
                val h = v.optInt("height", 0).takeIf { it > 0 }
                options += FormatOption(
                    formatId = "direct:$videoUrl",
                    label = buildString {
                        append(if (videos.length() > 1) "Video ${i + 1}" else "Video")
                        append(" • ")
                        if (h != null) append("${h}p • ")
                        append("MP4")
                    },
                    ext = "mp4",
                    height = h,
                    vcodec = null,
                    acodec = null,
                    fileSizeBytes = null,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = true
                )
            }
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
        val thumbnail = videos?.optJSONObject(0)?.optString("thumbnail_url")?.takeIf { it.startsWith("http") }
            ?: photos?.optJSONObject(0)?.optString("url")?.takeIf { it.startsWith("http") }
        return meta(
            url = url,
            id = id,
            title = title,
            thumbnail = thumbnail,
            uploader = author?.optString("screen_name")?.takeIf { it.isNotBlank() }
                ?: author?.optString("name")?.takeIf { it.isNotBlank() },
            durationSeconds = null,
            formats = options
        )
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
        maxBytes: Int = MAX_HTML_BYTES
    ): String? {
        val deadline = System.currentTimeMillis() + TOTAL_BUDGET_MS
        var current = urlStr
        var redirects = 0
        while (redirects <= 3) {
            val remaining = (deadline - System.currentTimeMillis()).toInt()
            if (remaining < 150) return null
            val conn = try {
                (URL(current).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = minOf(CONNECT_TIMEOUT_MS, remaining)
                    readTimeout = minOf(READ_TIMEOUT_MS, remaining)
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("User-Agent", BROWSER_UA)
                    setRequestProperty("Accept", accept)
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                    setRequestProperty("Accept-Encoding", "identity")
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
}
