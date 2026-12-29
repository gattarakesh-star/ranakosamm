package com.tanakosam.downloader.data.engine

import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class InstagramImagePost(
    val shortcode: String,
    val title: String,
    val uploader: String?,
    val images: List<String>
)

data class InstagramVideo(
    val url: String,
    val width: Int,
    val height: Int
)

/** All downloadable media of an Instagram post: photos and/or videos (mixed carousels too). */
data class InstagramMediaPost(
    val shortcode: String,
    val title: String,
    val uploader: String?,
    val images: List<String>,
    val videos: List<InstagramVideo>
)

/**
 * Extracts photos from Instagram image posts (single photo or photo carousel) that yt-dlp
 * refuses with "There is no video in this post".
 *
 * Instagram embeds the post's media JSON inside a `<script data-sjs>` tag when the request
 * looks like a real desktop Chrome browser (the Sec-Fetch / sec-ch-ua headers matter). This
 * parser reads that JSON, keeps only non-video slides and picks the largest image from each.
 * A legacy `shortcode_media` structure and a public oEmbed fallback are also supported.
 */
object InstagramImageExtractor {
    private const val TAG = "InstagramImageExtractor"
    private const val MAX_HTML_BYTES = 4 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 15000
    private const val READ_TIMEOUT_MS = 25000
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val SHORTCODE_REGEX = Regex(
        "instagram\\.com/(?:[^/?#]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)",
        RegexOption.IGNORE_CASE
    )
    private val SJS_SCRIPT_REGEX = Regex(
        "<script\\b[^>]*\\bdata-sjs\\b[^>]*>([\\s\\S]*?)</script>",
        RegexOption.IGNORE_CASE
    )
    private val ANY_SCRIPT_REGEX = Regex(
        "<script\\b[^>]*>([\\s\\S]*?)</script>",
        RegexOption.IGNORE_CASE
    )
    private val META_REGEX = Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val TITLE_REGEX = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)

    fun isInstagramUrl(url: String): Boolean {
        val host = runCatching { URL(url.trim()).host?.lowercase(Locale.US) }.getOrNull() ?: return false
        return host == "instagram.com" || host.endsWith(".instagram.com") ||
            host == "instagr.am" || host.endsWith(".instagr.am")
    }

    fun extractShortcode(url: String): String? =
        SHORTCODE_REGEX.find(url)?.groupValues?.getOrNull(1)

    /** Returns the photo(s) of an Instagram post, or null when the post has no photos. */
    suspend fun fetch(url: String): InstagramImagePost? = withContext(Dispatchers.IO) {
        fetchMediaSync(url, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)?.takeIf { it.images.isNotEmpty() }?.let {
            InstagramImagePost(it.shortcode, it.title, it.uploader, it.images)
        }
    }

    /**
     * Fast Instagram extractor for single photos, videos, reels and mixed carousels.
     * Returns null when the page JSON cannot be parsed so callers can fall back to yt-dlp.
     */
    suspend fun fetchMedia(
        url: String,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): InstagramMediaPost? = withContext(Dispatchers.IO) {
        fetchMediaSync(url, connectTimeoutMs, readTimeoutMs)
    }

    private fun fetchMediaSync(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): InstagramMediaPost? {
        var shortcode = extractShortcode(url)
        val pageUrl = if (shortcode != null) {
            "https://www.instagram.com/p/$shortcode/"
        } else {
            url.trim()
        }

        // 1. Page HTML with browser-like headers: includes the full post JSON (all carousel slides).
        val page = runCatching { fetchPage(pageUrl, DESKTOP_UA, connectTimeoutMs, readTimeoutMs) }.getOrNull()
        if (page != null) {
            if (shortcode == null) shortcode = extractShortcode(page.finalUrl) ?: extractShortcode(page.html)
            val code = shortcode
            if (code != null) {
                val parsed = runCatching { parseHtmlMedia(page.html, code) }.getOrNull()
                if (parsed != null) return parsed
                // Looking at the raw markup for a direct video URL is a cheap last resort for
                // video posts whose structured payload shape changed.
                parseRawVideoUrls(page.html, code)?.let { return it }
            }
        }

        val code = shortcode ?: return null

        // 2. Public oEmbed endpoint (no login needed, single image URL).
        val oembed = runCatching { fetchOEmbed(code, connectTimeoutMs, readTimeoutMs) }.getOrNull()
        if (oembed != null) {
            return InstagramMediaPost(
                shortcode = code,
                title = oembed.title,
                uploader = oembed.uploader,
                images = oembed.images,
                videos = emptyList()
            )
        }

        // 3. Last resort: browser page parsed only for og:image / og:video.
        if (page != null) {
            runCatching { parseOpenGraphMedia(page.html, code) }.getOrNull()?.let { return it }
        }
        return null
    }

    // ---- HTML parsing -------------------------------------------------------

    private fun parseHtmlMedia(html: String, shortcode: String): InstagramMediaPost? {
        // Prefer structured JSON. If structured media data exists, trust it even when the
        // post is video-only (we must not mistake a video cover for a photo post).
        val structured = findStructuredMedia(html)
        if (structured != null) {
            return parseStructuredMedia(structured, shortcode)
        }
        return null
    }

    private fun parseOpenGraphMedia(html: String, shortcode: String): InstagramMediaPost? {
        val image = metaContent(html, "og:image") ?: metaContent(html, "twitter:image")
        val videoUrl = listOf(
            "og:video",
            "og:video:url",
            "og:video:secure_url",
            "twitter:player:stream"
        ).firstNotNullOfOrNull { key ->
            metaContent(html, key)?.takeIf { it.startsWith("http") }
        }
        if (image?.startsWith("http") != true && videoUrl == null) return null
        val rawTitle = metaContent(html, "og:title") ?: metaContent(html, "twitter:title")
            ?: TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
        val title = buildTitle(rawTitle.orEmpty(), null, shortcode, image == null && videoUrl != null)
        return InstagramMediaPost(
            shortcode = shortcode,
            title = title,
            uploader = null,
            images = listOfNotNull(image?.takeIf { it.startsWith("http") }),
            videos = listOfNotNull(videoUrl?.let { InstagramVideo(it, 0, 0) })
        )
    }

    private fun parseRawVideoUrls(html: String, shortcode: String): InstagramMediaPost? {
        val decoded = html.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        val regex = Regex("""https://[^"'<>\\\s]+\.mp4(?:\?[^"'<>\\\s]*)?""")
        val urls = regex.findAll(decoded).map { it.value }.distinct().take(4).toList()
        if (urls.isEmpty()) return null
        val image = metaContent(html, "og:image") ?: metaContent(html, "twitter:image")
        val rawTitle = metaContent(html, "og:title") ?: metaContent(html, "twitter:title")
        val title = buildTitle(rawTitle.orEmpty(), null, shortcode, true)
        return InstagramMediaPost(
            shortcode = shortcode,
            title = title,
            uploader = null,
            images = listOfNotNull(image?.takeIf { it.startsWith("http") }),
            videos = urls.map { InstagramVideo(it, 0, 0) }
        )
    }

    private fun findStructuredMedia(html: String): JSONObject? {
        // Modern pages: many <script data-sjs> JSON payloads; the media block is nested.
        for (m in SJS_SCRIPT_REGEX.findAll(html)) {
            val text = m.groupValues[1].trim()
            if (!text.startsWith("{") || text.length > 2_000_000) continue
            if (!text.contains("xig_polaris_media") && !text.contains("shortcode_media")) continue
            val root = runCatching { JSONObject(text) }.getOrNull() ?: continue
            findMediaRecursive(root)?.let { return it }
        }
        // Some variants drop data-sjs; scan other JSON-looking scripts containing the keys.
        for (m in ANY_SCRIPT_REGEX.findAll(html)) {
            val text = m.groupValues[1].trim()
            if (text.length > 2_000_000 || !text.startsWith("{")) continue
            if (!text.contains("xig_polaris_media") && !text.contains("shortcode_media")) continue
            val root = runCatching { JSONObject(text) }.getOrNull() ?: continue
            findMediaRecursive(root)?.let { return it }
        }
        return null
    }

    private fun findMediaRecursive(node: Any?): JSONObject? {
        when (node) {
            is JSONObject -> {
                if (node.has("xig_polaris_media")) {
                    val media = node.optJSONObject("xig_polaris_media")
                    val product = media?.optJSONObject("if_not_gated_logged_out")
                    if (product != null) return product
                }
                if (node.has("shortcode_media")) {
                    node.optJSONObject("shortcode_media")?.let { return it }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val found = findMediaRecursive(node.opt(keys.next()))
                    if (found != null) return found
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = findMediaRecursive(node.opt(i))
                    if (found != null) return found
                }
            }
        }
        return null
    }

    private fun parseStructuredMedia(json: JSONObject, shortcode: String): InstagramMediaPost? {
        // Modern Polaris product info vs legacy GraphQL shortcode_media.
        val isLegacy = !json.has("image_versions2") && !json.has("carousel_media") &&
            !json.has("video_versions") &&
            (json.has("display_url") || json.has("edge_sidecar_to_children") || json.has("is_video"))
        return if (isLegacy) parseLegacyMedia(json, shortcode) else parseModernMedia(json, shortcode)
    }

    private fun parseModernMedia(product: JSONObject, shortcode: String): InstagramMediaPost? {
        val carousel = product.optJSONArray("carousel_media")
        val items: List<JSONObject> = if (carousel != null && carousel.length() > 0) {
            (0 until carousel.length()).mapNotNull { carousel.optJSONObject(it) }
        } else {
            listOf(product)
        }

        val images = ArrayList<String>()
        val videos = ArrayList<InstagramVideo>()
        for (item in items) {
            if (isVideoItem(item)) {
                pickModernVideo(item)?.let { videos += it }
            } else {
                pickModernImage(item)?.let { images += it }
            }
        }
        if (images.isEmpty() && videos.isEmpty()) return null

        val user = product.optJSONObject("user")
        val username = user?.optString("username")?.takeIf { it.isNotBlank() }
        val fullName = user?.optString("full_name")?.takeIf { it.isNotBlank() }
        val caption = product.optJSONObject("caption")?.optString("text").orEmpty().trim()
        val title = buildTitle(caption, username, shortcode, images.isEmpty() && videos.isNotEmpty())
        return InstagramMediaPost(
            shortcode = shortcode,
            title = title,
            uploader = username ?: fullName,
            images = images.distinct(),
            videos = dedupeVideos(videos)
        )
    }

    private fun dedupeVideos(videos: List<InstagramVideo>): List<InstagramVideo> {
        val seen = HashSet<String>()
        return videos.filter { seen.add(it.url) }
    }

    private fun isVideoItem(item: JSONObject): Boolean {
        val videoVersions = item.optJSONArray("video_versions")
        if (videoVersions != null && videoVersions.length() > 0) return true
        if (item.optInt("media_type", 0) == 2) return true
        if (item.optBoolean("is_video", false)) return true
        if (item.optString("video_url").startsWith("http")) return true
        val typename = item.optString("__typename")
        return typename.contains("Video", ignoreCase = true)
    }

    private fun pickModernVideo(item: JSONObject): InstagramVideo? {
        val versions = item.optJSONArray("video_versions")
        var best: InstagramVideo? = null
        var bestArea = -1L
        if (versions != null) {
            for (i in 0 until versions.length()) {
                val v = versions.optJSONObject(i) ?: continue
                val url = v.optString("url")
                if (!url.startsWith("http")) continue
                val w = v.optInt("width", 0)
                val h = v.optInt("height", 0)
                val area = if (w > 0 && h > 0) w.toLong() * h.toLong() else 1L
                if (area > bestArea) {
                    bestArea = area
                    best = InstagramVideo(url, w, h)
                }
            }
        }
        if (best != null) return best
        val direct = item.optString("video_url")
        if (direct.startsWith("http")) {
            return InstagramVideo(direct, item.optInt("width", 0), item.optInt("height", 0))
        }
        return null
    }

    private fun pickModernImage(item: JSONObject): String? {
        val candidates = item.optJSONObject("image_versions2")?.optJSONArray("candidates")
        if (candidates != null && candidates.length() > 0) {
            var bestUrl: String? = null
            var bestArea = -1L
            for (i in 0 until candidates.length()) {
                val c = candidates.optJSONObject(i) ?: continue
                val url = c.optString("url")
                if (!url.startsWith("http")) continue
                val area = c.optInt("width", 0).toLong() * c.optInt("height", 0).toLong()
                if (area > bestArea) {
                    bestArea = area
                    bestUrl = url
                }
            }
            if (bestUrl != null) return bestUrl
        }
        // Older embedded formats use display_url / display_src / thumbnail_src.
        for (key in listOf("display_url", "display_src", "thumbnail_src")) {
            val url = item.optString(key)
            if (url.startsWith("http")) return url
        }
        return null
    }

    private fun parseLegacyMedia(media: JSONObject, shortcode: String): InstagramMediaPost? {
        val images = ArrayList<String>()
        val videos = ArrayList<InstagramVideo>()
        val children = media.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
        if (children != null && children.length() > 0) {
            for (i in 0 until children.length()) {
                val node = children.optJSONObject(i)?.optJSONObject("node") ?: continue
                if (node.optBoolean("is_video", false) || node.optString("video_url").startsWith("http")) {
                    pickLegacyVideo(node)?.let { videos += it }
                } else {
                    pickLegacyImage(node)?.let { images += it }
                }
            }
        } else if (media.optBoolean("is_video", false) || media.optString("video_url").startsWith("http")) {
            pickLegacyVideo(media)?.let { videos += it }
        } else {
            pickLegacyImage(media)?.let { images += it }
        }
        if (images.isEmpty() && videos.isEmpty()) return null

        val username = media.optJSONObject("owner")?.optString("username")?.takeIf { it.isNotBlank() }
        val caption = media.optJSONObject("edge_media_to_caption")
            ?.optJSONArray("edges")
            ?.optJSONObject(0)
            ?.optJSONObject("node")
            ?.optString("text")
            .orEmpty()
            .trim()
        val title = buildTitle(caption, username, shortcode, images.isEmpty() && videos.isNotEmpty())
        return InstagramMediaPost(
            shortcode = shortcode,
            title = title,
            uploader = username,
            images = images.distinct(),
            videos = dedupeVideos(videos)
        )
    }

    private fun pickLegacyVideo(node: JSONObject): InstagramVideo? {
        val url = node.optString("video_url")
        if (!url.startsWith("http")) return null
        val dims = node.optJSONObject("dimensions")
        val w = dims?.optInt("width", 0) ?: node.optInt("width", 0)
        val h = dims?.optInt("height", 0) ?: node.optInt("height", 0)
        return InstagramVideo(url, w, h)
    }

    private fun pickLegacyImage(node: JSONObject): String? {
        val resources = node.optJSONArray("display_resources")
        var bestUrl: String? = null
        var bestArea = -1L
        if (resources != null) {
            for (i in 0 until resources.length()) {
                val res = resources.optJSONObject(i) ?: continue
                val url = res.optString("src").takeIf { it.isNotEmpty() } ?: res.optString("url")
                if (!url.startsWith("http")) continue
                val area = res.optInt("config_width", 0).toLong() * res.optInt("config_height", 0).toLong()
                if (area > bestArea) {
                    bestArea = area
                    bestUrl = url
                }
            }
        }
        if (bestUrl != null) return bestUrl
        for (key in listOf("display_url", "display_src", "thumbnail_src")) {
            val url = node.optString(key)
            if (url.startsWith("http")) return url
        }
        return null
    }

    private fun buildTitle(
        caption: String,
        username: String?,
        shortcode: String,
        videoOnly: Boolean = false
    ): String {
        val firstLine = caption.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }
        if (firstLine != null) {
            return if (firstLine.length > 90) firstLine.take(90).trimEnd() + "…" else firstLine
        }
        val kind = if (videoOnly) "Video" else "Photo"
        if (!username.isNullOrBlank()) return "$kind by @$username"
        return "Instagram post $shortcode"
    }

    // ---- oEmbed fallback ----------------------------------------------------

    private fun fetchOEmbed(shortcode: String, connectTimeoutMs: Int, readTimeoutMs: Int): InstagramImagePost? {
        val pageUrl = "https://www.instagram.com/p/$shortcode/"
        val endpoint = "https://www.instagram.com/api/v1/oembed/?url=" +
            URLEncoder.encode(pageUrl, "UTF-8")
        val text = httpGet(endpoint, connectTimeoutMs, readTimeoutMs) ?: return null
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val thumb = obj.optString("thumbnail_url")
        if (!thumb.startsWith("http")) return null
        val author = obj.optString("author_name").takeIf { it.isNotBlank() }
        val title = buildTitle(obj.optString("title").trim(), author, shortcode)
        return InstagramImagePost(shortcode, title, author, listOf(thumb))
    }

    // ---- HTTP helpers -------------------------------------------------------

    private data class Page(val html: String, val finalUrl: String)

    private fun fetchPage(
        urlStr: String,
        userAgent: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): Page? {
        var current = urlStr
        var redirects = 0
        while (redirects <= 5) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9," +
                        "image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7"
                )
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty(
                    "sec-ch-ua",
                    "\"Chromium\";v=\"124\", \"Google Chrome\";v=\"124\", \"Not-A.Brand\";v=\"99\""
                )
                setRequestProperty("sec-ch-ua-mobile", if (userAgent == MOBILE_UA) "?1" else "?0")
                setRequestProperty(
                    "sec-ch-ua-platform",
                    if (userAgent == MOBILE_UA) "\"Android\"" else "\"Windows\""
                )
                setRequestProperty("Sec-Fetch-Dest", "document")
                setRequestProperty("Sec-Fetch-Mode", "navigate")
                setRequestProperty("Sec-Fetch-Site", "none")
                setRequestProperty("Sec-Fetch-User", "?1")
                setRequestProperty("Upgrade-Insecure-Requests", "1")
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
                val html = conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(32 * 1024)
                    while (out.size() < MAX_HTML_BYTES) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, minOf(n, MAX_HTML_BYTES - out.size()))
                    }
                    out.toString("UTF-8")
                }
                return Page(html, conn.url?.toString() ?: current)
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun httpGet(urlStr: String, connectTimeoutMs: Int, readTimeoutMs: Int): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", DESKTOP_UA)
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            setRequestProperty("Referer", "https://www.instagram.com/")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (t: Throwable) {
            Log.w(TAG, "HTTP request failed: ${t.message}")
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun metaContent(html: String, key: String): String? {
        for (m in META_REGEX.findAll(html)) {
            val tag = m.value
            val name = attr(tag, "property") ?: attr(tag, "name") ?: continue
            if (name.equals(key, ignoreCase = true)) {
                return attr(tag, "content")?.let { decodeEntities(it) }?.takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    private fun attr(tag: String, name: String): String? {
        val regex = Regex("(?:^|\\s)$name\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
        return regex.find(tag)?.groupValues?.getOrNull(1)
    }

    private fun decodeEntities(value: String): String = value
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
}
