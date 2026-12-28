package com.tanakosam.downloader.data.engine

import android.text.Html
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class MediaKind { HLS, DASH, MP4 }

data class MediaCandidate(
    val url: String,
    val kind: MediaKind
)

data class SniffedPage(
    val title: String?,
    val thumbnail: String?,
    val durationSeconds: Long?,
    val candidates: List<MediaCandidate>
)

/**
 * Fallback for pages that yt-dlp's generic extractor cannot parse (JS-rendered sites,
 * Next.js/React pages, embedded JSON players, ...). Fetches the HTML and looks for direct
 * media URLs (.m3u8 / .mpd / .mp4) embedded in attributes, scripts or JSON payloads.
 *
 * This only discovers plain (non-DRM) stream URLs; it does not bypass logins or DRM.
 */
class StreamSniffer(private val cookiesFile: File?) {

    suspend fun sniff(pageUrl: String): SniffedPage? = withContext(Dispatchers.IO) {
        try {
            val fetched = fetchHtml(pageUrl) ?: return@withContext null
            val html = fetched.first
            if (html.isBlank()) return@withContext null

            val metas = parseMetas(html)
            val normalized = normalizeHtml(html)
            val boost = HashSet<String>()

            val baseUrl = fetched.second.ifBlank { pageUrl }

            // URLs referenced directly by <video>/<source>/og:video tags get a ranking boost.
            for (m in VIDEO_TAG.findAll(html)) {
                val tag = m.value
                val src = attr(tag, "src") ?: attr(tag, "data-src") ?: continue
                resolveUrl(baseUrl, decodeEntities(src))?.let { boost += cleanUrl(it) ?: it }
            }
            metas["og:video"]?.let { v ->
                resolveUrl(baseUrl, v)?.let { boost += cleanUrl(it) ?: it }
                cleanUrl(v)?.let { if (it.startsWith("http")) boost += it }
            }
            metas["og:video:url"]?.let { v ->
                resolveUrl(baseUrl, v)?.let { boost += cleanUrl(it) ?: it }
            }
            metas["og:video:secure_url"]?.let { v ->
                cleanUrl(v)?.let { if (it.startsWith("http")) boost += it }
            }

            val counts = LinkedHashMap<String, Int>()
            fun add(candidate: String?) {
                val c = cleanUrl(candidate) ?: return
                counts[c] = (counts[c] ?: 0) + 1
            }

            for (m in ABS_MEDIA.findAll(normalized)) add(m.value)
            for (m in REL_MEDIA.findAll(normalized)) {
                val rel = m.groupValues[1]
                add(resolveUrl(baseUrl, rel))
            }
            for (m in PROTO_REL_MEDIA.findAll(normalized)) {
                add("https:" + m.value)
            }

            val candidates = counts.keys
                .map { url -> MediaCandidate(url, kindOf(url)) }
                .sortedByDescending { scoreCandidate(it, counts[it.url] ?: 1, boost) }
                .take(MAX_CANDIDATES)

            if (candidates.isEmpty()) return@withContext null

            val title = metas["og:title"]
                ?: metas["twitter:title"]
                ?: extractTitle(html)
            val thumbnailRaw = metas["og:image"]
                ?: metas["og:image:url"]
                ?: metas["twitter:image"]
                ?: metas["thumbnailurl"]
            val thumbnail = thumbnailRaw?.let { resolveUrl(baseUrl, it) ?: cleanUrl(it) }
            val duration = extractDuration(html, metas)

            SniffedPage(
                title = title,
                thumbnail = thumbnail,
                durationSeconds = duration,
                candidates = candidates
            )
        } catch (e: Exception) {
            Log.w(TAG, "sniff failed for $pageUrl: ${e.message}")
            null
        }
    }

    private fun fetchHtml(pageUrl: String): Pair<String, String>? {
        var current = pageUrl
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty("Accept-Encoding", "identity")
                cookieHeaderFor(current)?.let { setRequestProperty("Cookie", it) }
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

                val contentType = conn.contentType.orEmpty().lowercase(Locale.US)
                // Skip obvious non-page responses (direct media, images, JSON APIs are fine if
                // they contain media URLs, but huge binary files are not useful).
                if (contentType.startsWith("image/") || contentType.startsWith("audio/") ||
                    contentType.startsWith("video/") || contentType.contains("octet-stream")
                ) {
                    return null
                }

                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        val keep = minOf(n, MAX_HTML_BYTES - total)
                        if (keep > 0) {
                            out.write(buf, 0, keep)
                            total += keep
                        }
                        if (total >= MAX_HTML_BYTES) break
                    }
                }
                return out.toString("UTF-8") to current
            } catch (e: Exception) {
                Log.w(TAG, "fetch failed for $current: ${e.message}")
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun cookieHeaderFor(url: String): String? {
        val file = cookiesFile ?: return null
        if (!file.exists() || file.length() == 0L || file.length() > 2_000_000L) return null
        val host = runCatching { URL(url).host.lowercase(Locale.US) }.getOrNull() ?: return null
        val now = System.currentTimeMillis() / 1000L
        val pairs = ArrayList<String>()
        runCatching {
            file.forEachLine { rawLine ->
                val line = rawLine.trimEnd('\r')
                if (line.isBlank()) return@forEachLine
                val httpOnly = line.startsWith("#HttpOnly_")
                if (line.startsWith("#") && !httpOnly) return@forEachLine
                val body = if (httpOnly) line.removePrefix("#HttpOnly_") else line
                val parts = body.split('\t')
                if (parts.size < 7) return@forEachLine
                val domain = parts[0].trim().removePrefix(".").lowercase(Locale.US)
                if (domain.isEmpty()) return@forEachLine
                val secure = parts[3].trim().equals("TRUE", ignoreCase = true)
                val expires = parts[4].trim().toLongOrNull() ?: 0L
                if (expires in 1 until now) return@forEachLine
                if (host == domain || host.endsWith(".$domain")) {
                    if (secure && !url.startsWith("https", ignoreCase = true)) return@forEachLine
                    pairs += "${parts[5]}=${parts[6]}"
                }
            }
        }
        return pairs.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    private fun parseMetas(html: String): Map<String, String> {
        val result = HashMap<String, String>()
        for (m in META_TAG.findAll(html)) {
            val tag = m.value
            val attrs = parseAttrs(tag)
            val key = (attrs["property"] ?: attrs["name"] ?: attrs["itemprop"])
                ?.lowercase(Locale.US) ?: continue
            val content = attrs["content"] ?: continue
            if (content.isNotBlank() && !result.containsKey(key)) {
                result[key] = decodeEntities(content)
            }
        }
        return result
    }

    private fun parseAttrs(tag: String): Map<String, String> {
        val attrs = HashMap<String, String>()
        for (m in ATTR.findAll(tag)) {
            val name = m.groupValues[1].lowercase(Locale.US)
            val value = m.groupValues[2].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[4] } }
            attrs[name] = value
        }
        return attrs
    }

    private fun attr(tag: String, name: String): String? =
        parseAttrs(tag)[name.lowercase(Locale.US)]?.takeIf { it.isNotBlank() }

    private fun extractTitle(html: String): String? {
        val m = TITLE_TAG.find(html) ?: return null
        return decodeEntities(m.groupValues[1]).trim().takeIf { it.isNotBlank() }
    }

    private fun extractDuration(html: String, metas: Map<String, String>): Long? {
        metas["duration"]?.let { parseIsoDuration(it) }?.let { return it }
        ISO_DURATION.find(html)?.value?.let { parseIsoDuration(it) }?.let { return it }
        return null
    }

    private fun parseIsoDuration(value: String): Long? {
        val m = ISO_DURATION_EXACT.matchEntire(value.trim()) ?: return null
        val days = m.groupValues[1].toLongOrNull() ?: 0L
        val hours = m.groupValues[2].toLongOrNull() ?: 0L
        val minutes = m.groupValues[3].toLongOrNull() ?: 0L
        val seconds = m.groupValues[4].toLongOrNull() ?: 0L
        val total = days * 86400L + hours * 3600L + minutes * 60L + seconds
        return total.takeIf { it > 0 }
    }

    private fun normalizeHtml(html: String): String {
        // Decode escapes commonly used inside Next.js/React JSON payloads and HTML attributes.
        var s = html
        s = s.replace("\\/", "/")
        s = s.replace("\\u0026", "&").replace("\\u0026", "&")
        s = s.replace("\\u003d", "=").replace("\\u003d", "=")
        s = s.replace("\\u003f", "?").replace("\\u003f", "?").replace("\\u003F", "?")
        s = s.replace("\\u003a", ":").replace("\\u003A", ":")
        s = s.replace("&amp;", "&")
        return s
    }

    private fun resolveUrl(base: String, value: String): String? {
        val v = value.trim()
        if (v.isBlank()) return null
        return runCatching {
            val resolved = URL(URL(base), v).toString()
            if (resolved.startsWith("http://") || resolved.startsWith("https://")) resolved else null
        }.getOrNull()
    }

    private fun cleanUrl(raw: String?): String? {
        if (raw == null) return null
        var u = decodeEntities(raw.trim())
        u = u.trimEnd('.', ',', ';', ')', ']', '}', '"', '\'')
        if (u.startsWith("//")) u = "https:$u"
        if (!u.startsWith("http://") && !u.startsWith("https://")) return null
        return u
    }

    private fun kindOf(url: String): MediaKind {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> MediaKind.HLS
            path.endsWith(".mpd") -> MediaKind.DASH
            else -> MediaKind.MP4
        }
    }

    private fun scoreCandidate(c: MediaCandidate, count: Int, boost: Set<String>): Int {
        var score = when (c.kind) {
            MediaKind.HLS -> 300
            MediaKind.DASH -> 200
            MediaKind.MP4 -> 100
        }
        val host = runCatching { URL(c.url).host.lowercase(Locale.US) }.getOrNull().orEmpty()
        if (host == "stream.mux.com" || host.endsWith(".mux.com")) score += 120
        if (c.url in boost) score += 60
        score += count.coerceAtMost(5) * 8

        val lower = c.url.lowercase(Locale.US)
        val path = lower.substringBefore('?')
        if (path.contains("master")) score += 30
        if (path.contains("playlist")) score += 20
        if (path.contains("hls")) score += 10
        if (path.contains("video")) score += 10
        if (path.contains("main")) score += 10
        if (path.contains("1080") || path.contains("720")) score += 5

        if (lower.contains("preview")) score -= 60
        if (lower.contains("trailer")) score -= 40
        if (lower.contains("teaser")) score -= 40
        if (lower.contains("sample")) score -= 40
        if (lower.contains("thumb")) score -= 60
        if (lower.contains("sprite")) score -= 80
        if (lower.contains("storyboard")) score -= 80
        if (lower.contains("poster")) score -= 60
        if (lower.contains("vast")) score -= 60
        if (lower.contains("/ads/") || lower.contains("advert")) score -= 50
        if (lower.contains("audio")) score -= 40
        return score
    }

    private fun decodeEntities(value: String): String = runCatching {
        Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString()
    }.getOrDefault(value)

    companion object {
        private const val TAG = "StreamSniffer"
        private const val MAX_HTML_BYTES = 4 * 1024 * 1024
        private const val MAX_CANDIDATES = 8
        private const val MAX_REDIRECTS = 5
        private const val CONNECT_TIMEOUT_MS = 8000
        private const val READ_TIMEOUT_MS = 10000

        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        private val ABS_MEDIA = Regex(
            "(?i)https?://[^\\s\"'<>\\\\,;)}\\]]+?\\.(?:m3u8|mpd|mp4)(?:\\?[^\\s\"'<>\\\\,;)}\\]]*)?"
        )
        private val REL_MEDIA = Regex(
            "(?i)[\"'(=\\s](/[^\\s\"'<>\\\\,;)}\\]]+?\\.(?:m3u8|mpd|mp4)(?:\\?[^\\s\"'<>\\\\,;)}\\]]*)?)"
        )
        private val PROTO_REL_MEDIA = Regex(
            "(?i)(?<![\\w:])//[a-z0-9.-]+\\.[a-z]{2,}/[^\\s\"'<>\\\\,;)}\\]]+?\\.(?:m3u8|mpd|mp4)(?:\\?[^\\s\"'<>\\\\,;)}\\]]*)?"
        )
        private val META_TAG = Regex("(?is)<meta\\b[^>]*>")
        private val VIDEO_TAG = Regex("(?is)<(?:video|source)\\b[^>]*>")
        private val TITLE_TAG = Regex("(?is)<title[^>]*>(.*?)</title>")
        private val ATTR = Regex(
            "([a-zA-Z_:][-a-zA-Z0-9_:.]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))"
        )
        private val ISO_DURATION = Regex(
            "P(?:\\d+D)?T(?:\\d+H(?:\\d+M)?(?:\\d+(?:\\.\\d+)?S)?|\\d+M(?:\\d+(?:\\.\\d+)?S)?|\\d+(?:\\.\\d+)?S)"
        )
        private val ISO_DURATION_EXACT = Regex(
            "(?i)^P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)(?:\\.\\d+)?S)?)?$"
        )
    }
}
