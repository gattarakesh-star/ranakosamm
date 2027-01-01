package com.tanakosam.downloader.data.engine

import android.net.Uri
import android.util.Log
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.domain.model.FormatOption
import com.tanakosam.downloader.domain.model.VideoMeta
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    private const val TWITTER_CONNECT_TIMEOUT_MS = 1200
    private const val TWITTER_READ_TIMEOUT_MS = 1500
    private const val TWITTER_GRAPHQL_TOTAL_BUDGET_MS = 2600L
    private const val TWITTER_ATTEMPT_BUDGET_MS = 2200L
    private const val TWITTER_TOTAL_BUDGET_MS = 4000L
    private const val TWITTER_PROBE_BUDGET_MS = 750L
    private const val TWITTER_PROBE_TIMEOUT_MS = 700
    private const val TWITTER_SIZE_CACHE_MAX = 240
    private const val TWITTER_GUEST_ACTIVATE_URL = "https://api.x.com/1.1/guest/activate.json"
    private const val TWITTER_GRAPHQL_ENDPOINT =
        "https://x.com/i/api/graphql/2ICDjqPd81tulZcYrtpTuQ/TweetResultByRestId"
    private const val TWITTER_GUEST_TOKEN_FILE = "twitter_guest_token.txt"
    private const val TWITTER_PUBLIC_BEARER =
        "AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"
    private const val TWITTER_GRAPHQL_FEATURES =
        "{\"creator_subscriptions_tweet_preview_api_enabled\":true,\"tweetypie_unmention_optimization_enabled\":true,\"responsive_web_edit_tweet_api_enabled\":true,\"graphql_is_translatable_rweb_tweet_is_translatable_enabled\":true,\"view_counts_everywhere_api_enabled\":true,\"longform_notetweets_consumption_enabled\":true,\"responsive_web_twitter_article_tweet_consumption_enabled\":false,\"tweet_awards_web_tipping_enabled\":false,\"freedom_of_speech_not_reach_fetch_enabled\":true,\"standardized_nudges_misinfo\":true,\"tweet_with_visibility_results_prefer_gql_limited_actions_policy_enabled\":true,\"longform_notetweets_rich_text_read_enabled\":true,\"longform_notetweets_inline_media_enabled\":true,\"responsive_web_graphql_exclude_directive_enabled\":true,\"verified_phone_label_enabled\":false,\"responsive_web_media_download_video_enabled\":false,\"responsive_web_graphql_skip_user_profile_image_extensions_enabled\":false,\"responsive_web_graphql_timeline_navigation_enabled\":true,\"responsive_web_enhance_cards_enabled\":false}"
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
    private val TWITTER_TOKEN_REGEX = Regex("[A-Za-z0-9_-]{8,128}")
    private val twitterSizeCache = ConcurrentHashMap<String, Long>()
    private val twitterGuestTokenLock = Any()
    @Volatile private var cachedTwitterGuestToken: String? = null
    @Volatile private var twitterGuestTokenLoaded = false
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

    private data class HttpText(val url: String, val body: String)

    private data class HlsStreamVariant(
        val url: String,
        val bandwidth: Long,
        val height: Int?,
        val codecs: String?
    )

    /** True for direct HLS playlist links (`.m3u8` / `.m3u`). */
    fun looksLikeHlsUrl(rawUrl: String): Boolean {
        val lower = rawUrl.trim().substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return lower.endsWith(".m3u8") || lower.endsWith(".m3u")
    }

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
                looksLikeHlsUrl(url) -> analyzeHls(url)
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

    // ---- Direct HLS (live m3u8) ---------------------------------------------

    /**
     * Reads a direct HLS playlist (live m3u8/m3u): detects whether it is live, and exposes
     * each master-playlist variant as a quality option backed by the native ffmpeg pipeline.
     * The first variant is checked for `#EXT-X-ENDLIST` so VOD playlists stay download-only
     * while live playlists can be scheduled for recording.
     */
    private fun analyzeHls(url: String): VideoMeta? {
        val master = httpGetText(
            url,
            accept = "application/vnd.apple.mpegurl,application/x-mpegURL,text/plain,*/*",
            maxBytes = 2 * 1024 * 1024,
            headers = mapOf("Referer" to url)
        ) ?: return null
        val body = master.body.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!body.startsWith("#EXTM3U")) return null
        val finalUrl = master.url.ifBlank { url }

        val variants = parseHlsStreamVariants(body, finalUrl)
        val externalAudio = hasExternalHlsAudio(body)

        // Verify liveness from a media playlist (either the direct media playlist or the first
        // variant under a master playlist).
        val sampleTexts = ArrayList<String>()
        if (variants.isEmpty()) {
            sampleTexts += body
        } else {
            for (variant in variants.take(3)) {
                val media = httpGetText(
                    variant.url,
                    accept = "application/vnd.apple.mpegurl,application/x-mpegURL,text/plain,*/*",
                    maxBytes = 2 * 1024 * 1024,
                    headers = mapOf("Referer" to finalUrl)
                )
                if (media != null && media.body.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                        .startsWith("#EXTM3U")
                ) {
                    sampleTexts += media.body
                    break
                }
            }
        }
        val sampleText = sampleTexts.firstOrNull() ?: ""
        val live = sampleText.isNotEmpty() && isLiveHlsPlaylist(sampleText)
        val durationSeconds = if (live) null else hlsDurationSeconds(sampleText)

        val options = ArrayList<FormatOption>()
        if (variants.isNotEmpty() && !externalAudio) {
            val sorted = variants
                .filterNot { isAudioOnlyHlsVariant(it) }
                .distinctBy { it.url }
                .sortedWith(
                    compareByDescending<HlsStreamVariant> { it.height ?: 0 }
                        .thenByDescending { it.bandwidth }
                )
                .take(12)
            sorted.forEachIndexed { index, variant ->
                val mbps = variant.bandwidth.coerceAtLeast(0) / 1_000_000.0
                val parts = ArrayList<String>()
                if (variant.height != null && variant.height > 0) {
                    parts += "${variant.height}p"
                } else if (hasHlsVideoCodec(variant.codecs)) {
                    parts += "Video"
                } else {
                    parts += "Stream"
                }
                if (mbps >= 0.1) {
                    parts += String.format(Locale.US, "%.1f Mbps", mbps)
                }
                parts += if (live) "HLS live" else "HLS"
                val codecList = variant.codecs.orEmpty().split(',').map { it.trim() }
                options += FormatOption(
                    formatId = "hls-${if (live) "live" else "vod"}-${index}-${variant.height ?: 0}-${variant.bandwidth}",
                    label = parts.joinToString(" • "),
                    ext = "mp4",
                    height = variant.height,
                    vcodec = codecList.firstOrNull {
                        it.startsWith("avc1", true) || it.startsWith("hvc1", true) ||
                            it.startsWith("hev1", true) || it.startsWith("vp09", true) ||
                            it.startsWith("av01", true)
                    },
                    acodec = codecList.firstOrNull { it.startsWith("mp4a", true) },
                    fileSizeBytes = null,
                    isAudioOnly = false,
                    isVideoOnly = false,
                    sizeIsEstimate = true,
                    mediaUrl = variant.url,
                    mediaIsHls = true,
                    mediaUserAgent = BROWSER_UA
                )
            }
        } else {
            // Single media playlist, or a master playlist with separate audio renditions.
            // Let ffmpeg read the master URL so it can mux the matching audio group.
            options += FormatOption(
                formatId = "hls-${if (live) "live" else "vod"}:auto",
                label = if (live) "Auto • Best available • HLS live" else "Auto • Best available • HLS",
                ext = "mp4",
                height = null,
                vcodec = null,
                acodec = null,
                fileSizeBytes = null,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = true,
                mediaUrl = finalUrl,
                mediaIsHls = true,
                mediaUserAgent = BROWSER_UA
            )
        }
        if (options.isEmpty()) return null

        val host = runCatching { URL(finalUrl).host?.removePrefix("www.") }.getOrNull()
            ?.takeIf { it.isNotBlank() }
        return meta(
            url = url,
            id = "hls-${Integer.toHexString(finalUrl.hashCode())}",
            title = hlsTitle(finalUrl, host) + if (live) " (Live)" else "",
            thumbnail = null,
            uploader = host,
            durationSeconds = durationSeconds,
            formats = options,
            isLive = live
        )
    }

    private fun parseHlsStreamVariants(text: String, baseUrl: String): List<HlsStreamVariant> {
        val variants = ArrayList<HlsStreamVariant>()
        var pendingAttrs: String? = null
        for (rawLine in text.lineSequence()) {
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
            val bandwidth = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                ?: attrs["BANDWIDTH"]?.toLongOrNull()
                ?: 0L
            val height = attrs["RESOLUTION"]?.substringAfter('x', "")?.toIntOrNull()
                ?.takeIf { it > 0 }
            val variantUrl = runCatching { URL(URL(baseUrl), line).toString() }.getOrNull()
                ?: continue
            if (!variantUrl.startsWith("http://", ignoreCase = true) &&
                !variantUrl.startsWith("https://", ignoreCase = true)
            ) continue
            variants += HlsStreamVariant(
                url = variantUrl,
                bandwidth = bandwidth.coerceAtLeast(0L),
                height = height,
                codecs = attrs["CODECS"]?.takeIf { it.isNotBlank() }
            )
        }
        return variants
    }

    private fun hasHlsVideoCodec(codecs: String?): Boolean {
        val lower = codecs?.lowercase(Locale.US) ?: return false
        return listOf("avc1", "hvc1", "hev1", "vp09", "av01", "mp4v").any { lower.contains(it) }
    }

    private fun isAudioOnlyHlsVariant(variant: HlsStreamVariant): Boolean {
        val codecs = variant.codecs?.trim().orEmpty()
        if (codecs.isEmpty()) return false
        return !hasHlsVideoCodec(codecs)
    }

    private fun hasExternalHlsAudio(text: String): Boolean {
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith("#EXT-X-MEDIA:")) continue
            val attrs = parseM3u8Attributes(line.substringAfter(':'))
            if (attrs["TYPE"].equals("AUDIO", ignoreCase = true) &&
                !attrs["URI"].isNullOrBlank()
            ) return true
        }
        return false
    }

    private fun isLiveHlsPlaylist(text: String): Boolean {
        val upper = text.uppercase(Locale.US)
        if (upper.contains("#EXT-X-ENDLIST")) return false
        if (upper.contains("#EXT-X-PLAYLIST-TYPE:VOD")) return false
        if (upper.contains("#EXT-X-STREAM-INF")) return false
        return upper.contains("#EXTINF") || upper.contains("#EXT-X-TARGETDURATION")
    }

    private fun hlsDurationSeconds(text: String): Long? {
        if (text.isBlank()) return null
        var total = 0.0
        for (match in HLS_EXTINF_REGEX.findAll(text)) {
            total += match.groupValues[1].toDoubleOrNull() ?: 0.0
        }
        return total.takeIf { it > 0.0 }?.let { (it + 0.5).toLong() }
    }

    private fun hlsTitle(url: String, host: String?): String {
        val segments = runCatching { Uri.parse(url).pathSegments }.getOrNull().orEmpty()
        val generic = setOf(
            "master", "index", "playlist", "chunklist", "live", "manifest", "stream",
            "video", "media", "main", "hls", "m3u8", "stable", "test", "k8s"
        )
        for (segment in segments.asReversed()) {
            val cleaned = segment.trim().trim('.')
                .removeSuffix(".m3u8").removeSuffix(".m3u")
                .removeSuffix(".isml").removeSuffix(".ism")
                .trim()
            if (cleaned.isBlank()) continue
            val lower = cleaned.lowercase(Locale.US)
            if (lower in generic || lower.matches(Regex("\\d+")) ||
                lower.startsWith("chunklist") || lower.startsWith("master")
            ) continue
            val decoded = runCatching {
                java.net.URLDecoder.decode(cleaned.replace("+", "%2B"), "UTF-8")
            }.getOrDefault(cleaned)
            val pretty = decoded.replace('_', ' ').replace('-', ' ').trim()
            if (pretty.isNotBlank()) return pretty.take(80)
        }
        return host?.ifBlank { "Live stream" } ?: "Live stream"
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

    private data class TwitterVideo(
        val variants: List<TwitterVariant>,
        val durationSeconds: Double?,
        val originalHeight: Int?,
        val thumbnail: String?
    )

    private data class TwitterPost(
        val text: String,
        val authorName: String?,
        val authorHandle: String?,
        val videos: List<TwitterVideo>,
        val photos: List<String>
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
        // X's own GraphQL endpoint answers in ~0.2s once a guest token is cached (the token
        // itself takes ~0.4s on first use and is persisted). fxtwitter is only a fallback:
        // its cold fetch can stall for several seconds.
        val post = fetchTwitterGraphql(id) ?: fetchTwitterFx(id, user) ?: return null
        return buildTwitterMeta(url, id, post)
    }

    private fun twitterGuestTokenFile(): File =
        File(TanaKosamApp.instance.filesDir, TWITTER_GUEST_TOKEN_FILE)

    private fun loadCachedTwitterGuestToken(): String? {
        if (twitterGuestTokenLoaded) return cachedTwitterGuestToken
        synchronized(twitterGuestTokenLock) {
            if (!twitterGuestTokenLoaded) {
                cachedTwitterGuestToken = runCatching {
                    val file = twitterGuestTokenFile()
                    if (!file.isFile) null else file.readText().trim().takeIf {
                        TWITTER_TOKEN_REGEX.matches(it)
                    }
                }.getOrNull()
                twitterGuestTokenLoaded = true
            }
        }
        return cachedTwitterGuestToken
    }

    private fun saveCachedTwitterGuestToken(token: String?) {
        synchronized(twitterGuestTokenLock) {
            cachedTwitterGuestToken = token
            twitterGuestTokenLoaded = true
            runCatching {
                val file = twitterGuestTokenFile()
                if (token == null) file.delete() else file.writeText(token)
            }
        }
    }

    private fun twitterGuestToken(forceRefresh: Boolean, deadline: Long): String? {
        if (!forceRefresh) loadCachedTwitterGuestToken()?.let { return it }
        synchronized(twitterGuestTokenLock) {
            if (!forceRefresh) loadCachedTwitterGuestToken()?.let { return it }
            val fresh = activateTwitterGuestToken(deadline) ?: return null
            cachedTwitterGuestToken = fresh
            twitterGuestTokenLoaded = true
            runCatching { twitterGuestTokenFile().writeText(fresh) }
            return fresh
        }
    }

    private fun activateTwitterGuestToken(deadline: Long): String? {
        val remaining = (deadline - System.currentTimeMillis()).toInt()
        if (remaining < 250) return null
        var conn: HttpURLConnection? = null
        return try {
            val connection = (URL(TWITTER_GUEST_ACTIVATE_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = minOf(1200, remaining)
                readTimeout = minOf(1200, remaining)
                instanceFollowRedirects = false
                useCaches = false
                doOutput = true
                setRequestProperty("User-Agent", BROWSER_UA)
                setRequestProperty("Authorization", "Bearer $TWITTER_PUBLIC_BEARER")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            conn = connection
            connection.outputStream.use { }
            if (connection.responseCode !in 200..299) return null
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(text).optString("guest_token").trim().takeIf {
                TWITTER_TOKEN_REGEX.matches(it)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** Warms the cached X guest token in the background so the first X analysis is fast. */
    fun prewarmTwitterGuestToken() {
        runCatching {
            twitterGuestToken(
                forceRefresh = false,
                deadline = System.currentTimeMillis() + TWITTER_GRAPHQL_TOTAL_BUDGET_MS
            )
        }
    }

    private fun fetchTwitterGraphql(id: String): TwitterPost? {
        val deadline = System.currentTimeMillis() + TWITTER_GRAPHQL_TOTAL_BUDGET_MS
        val token = twitterGuestToken(forceRefresh = false, deadline = deadline)
            ?: twitterGuestToken(forceRefresh = true, deadline = deadline)
            ?: return null
        var body = fetchTwitterGraphqlBody(id, token, deadline)
        if (body == null && System.currentTimeMillis() + 350L < deadline) {
            // Cached guest tokens can expire. Refresh once and retry the same request.
            val fresh = twitterGuestToken(forceRefresh = true, deadline = deadline)
            if (fresh != null && fresh != token) {
                body = fetchTwitterGraphqlBody(id, fresh, deadline)
            }
        }
        if (body == null) return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        return parseTwitterGraphql(root)
    }

    private fun fetchTwitterGraphqlBody(id: String, guestToken: String, deadline: Long): String? {
        val remaining = (deadline - System.currentTimeMillis()).toInt()
        if (remaining < 150) return null
        val variables = URLEncoder.encode(
            "{\"tweetId\":\"$id\",\"withCommunity\":false," +
                "\"includePromotedContent\":false,\"withVoice\":false}",
            "UTF-8"
        )
        val features = URLEncoder.encode(TWITTER_GRAPHQL_FEATURES, "UTF-8")
        val fieldToggles = URLEncoder.encode(
            "{\"withArticleRichContentState\":false}",
            "UTF-8"
        )
        val endpoint = "$TWITTER_GRAPHQL_ENDPOINT?variables=$variables" +
            "&features=$features&fieldToggles=$fieldToggles"
        return httpGet(
            endpoint,
            accept = "application/json",
            maxBytes = 1024 * 1024,
            headers = mapOf(
                "Authorization" to "Bearer $TWITTER_PUBLIC_BEARER",
                "x-guest-token" to guestToken
            ),
            connectTimeoutMs = minOf(TWITTER_CONNECT_TIMEOUT_MS, remaining),
            readTimeoutMs = minOf(TWITTER_READ_TIMEOUT_MS, remaining),
            totalBudgetMs = remaining.toLong()
        )
    }

    private fun parseTwitterGraphql(root: JSONObject): TwitterPost? {
        val data = root.optJSONObject("data") ?: return null
        val result = data.optJSONObject("tweetResult")?.optJSONObject("result") ?: return null
        val outerResult = unwrapTwitterResult(result)
        val outerLegacy = outerResult.optJSONObject("legacy") ?: return null
        val retweetedResult = outerLegacy.optJSONObject("retweeted_status_result")
            ?.optJSONObject("result")
            ?.let { unwrapTwitterResult(it) }
        val targetResult = if (twitterMediaArray(outerLegacy) != null || retweetedResult == null) {
            outerResult
        } else retweetedResult
        val targetLegacy = targetResult.optJSONObject("legacy") ?: outerLegacy
        val mediaArray = twitterMediaArray(targetLegacy) ?: twitterMediaArray(outerLegacy)
        val parsedMedia = parseGraphqlTwitterMedia(mediaArray)
        val videos = parsedMedia.first
        val photos = parsedMedia.second
        if (videos.isEmpty() && photos.isEmpty()) return null

        val userResult = targetResult.optJSONObject("core")
            ?.optJSONObject("user_results")?.optJSONObject("result")
            ?: outerResult.optJSONObject("core")
                ?.optJSONObject("user_results")?.optJSONObject("result")
        val userLegacy = userResult?.optJSONObject("legacy")
        val userCore = userResult?.optJSONObject("core")
        val authorName = userLegacy?.optString("name")?.trim()?.takeIf { it.isNotBlank() }
            ?: userCore?.optString("name")?.trim()?.takeIf { it.isNotBlank() }
        val authorHandle = userLegacy?.optString("screen_name")?.trim()?.takeIf { it.isNotBlank() }
            ?: userCore?.optString("screen_name")?.trim()?.takeIf { it.isNotBlank() }
        val text = targetLegacy.optString("full_text").trim()
            .ifBlank { outerLegacy.optString("full_text").trim() }
        return TwitterPost(text, authorName, authorHandle, videos, photos)
    }

    private fun unwrapTwitterResult(result: JSONObject): JSONObject {
        if (result.optString("__typename") == "TweetWithVisibilityResults") {
            result.optJSONObject("tweet")?.let { return it }
        }
        return result
    }

    private fun twitterMediaArray(legacy: JSONObject): JSONArray? {
        val extended = legacy.optJSONObject("extended_entities")?.optJSONArray("media")
        if (extended != null && extended.length() > 0) return extended
        val entities = legacy.optJSONObject("entities")?.optJSONArray("media")
        if (entities != null && entities.length() > 0) return entities
        return null
    }

    private fun parseGraphqlTwitterMedia(
        array: JSONArray?
    ): Pair<List<TwitterVideo>, List<String>> {
        val videos = ArrayList<TwitterVideo>()
        val photos = ArrayList<String>()
        if (array == null) return videos to photos
        for (i in 0 until array.length()) {
            val media = array.optJSONObject(i) ?: continue
            val type = media.optString("type").lowercase(Locale.US)
            val mediaUrl = media.optString("media_url_https").trim()
                .takeIf { it.startsWith("http") }
                ?: media.optString("media_url").trim().takeIf { it.startsWith("http") }
            if (type == "photo") {
                if (mediaUrl != null) photos += mediaUrl
                continue
            }
            val videoInfo = media.optJSONObject("video_info") ?: continue
            val durationSeconds = videoInfo.optLong("duration_millis", 0L)
                .takeIf { it > 0L }?.let { it / 1000.0 }
            val originalHeight = media.optJSONObject("original_info")
                ?.optInt("height", 0)?.takeIf { it > 0 }
            val byUrl = LinkedHashMap<String, TwitterVariant>()
            videoInfo.optJSONArray("variants")?.let { arr ->
                for (j in 0 until arr.length()) {
                    val variant = arr.optJSONObject(j) ?: continue
                    val variantUrl = variant.optString("url").trim()
                    if (!variantUrl.startsWith("http://") &&
                        !variantUrl.startsWith("https://")
                    ) continue
                    val contentType = variant.optString("content_type").lowercase(Locale.US)
                    val path = variantUrl.substringBefore('?').substringBefore('#')
                    val lowerPath = path.lowercase(Locale.US)
                    if (!contentType.contains("mp4") &&
                        !lowerPath.endsWith(".mp4") && !lowerPath.endsWith(".m4v")
                    ) continue
                    val dim = TWITTER_RESOLUTION_REGEX.find(path)
                    val height = dim?.groupValues?.getOrNull(2)?.toIntOrNull()?.takeIf { it > 0 }
                    byUrl.putIfAbsent(
                        variantUrl,
                        TwitterVariant(
                            url = variantUrl,
                            height = height,
                            bitrate = variant.optLong("bitrate", 0L).takeIf { it > 0L },
                            codec = null
                        )
                    )
                }
            }
            if (byUrl.isEmpty()) continue
            val variants = byUrl.values.map { variant ->
                if (variant.height == null && byUrl.size == 1) {
                    variant.copy(height = originalHeight)
                } else variant
            }.sortedWith(
                compareByDescending<TwitterVariant> { it.height ?: 0 }
                    .thenByDescending { it.bitrate ?: 0L }
            )
            videos += TwitterVideo(
                variants = variants,
                durationSeconds = durationSeconds,
                originalHeight = originalHeight,
                thumbnail = mediaUrl
            )
        }
        return videos to photos
    }

    private fun fetchTwitterFx(id: String, user: String?): TwitterPost? {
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
            val post = parseTwitterFx(root) ?: continue
            if (post.videos.isNotEmpty() || post.photos.isNotEmpty()) return post
        }
        return null
    }

    private fun parseTwitterFx(root: JSONObject): TwitterPost? {
        val tweet = root.optJSONObject("tweet") ?: root.optJSONObject("status") ?: return null
        val author = tweet.optJSONObject("author")
        val media = tweet.optJSONObject("media")
        val videos = ArrayList<TwitterVideo>()
        val seenVideos = HashSet<String>()
        fun addVideoObject(video: JSONObject) {
            val key = video.optString("id").trim().ifBlank { video.optString("url").trim() }
            if (key.isNotBlank() && !seenVideos.add(key)) return
            val variants = parseTwitterVariants(video)
            if (variants.isEmpty()) return
            val duration = video.optDouble("duration", 0.0)
                .takeIf { it.isFinite() && it > 0.0 }
            val height = video.optInt("height", 0).takeIf { it > 0 }
            val thumbnail = video.optString("thumbnail_url").trim()
                .takeIf { it.startsWith("http") }
            videos += TwitterVideo(
                variants = variants,
                durationSeconds = duration,
                originalHeight = height,
                thumbnail = thumbnail
            )
        }
        media?.optJSONArray("videos")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { addVideoObject(it) }
        }
        if (videos.isEmpty()) {
            media?.optJSONArray("all")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val type = item.optString("type").lowercase(Locale.US)
                    val format = item.optString("format").lowercase(Locale.US)
                    if (type == "video" || type == "gif" || format.startsWith("video/")) {
                        addVideoObject(item)
                    }
                }
            }
        }
        val photoUrls = LinkedHashSet<String>()
        media?.optJSONArray("photos")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val photoUrl = p.optString("url").trim()
                if (photoUrl.startsWith("http")) photoUrls += photoUrl
            }
        }
        if (photoUrls.isEmpty()) {
            media?.optJSONArray("all")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    if (item.optString("type").lowercase(Locale.US) == "photo") {
                        val photoUrl = item.optString("url").trim()
                        if (photoUrl.startsWith("http")) photoUrls += photoUrl
                    }
                }
            }
        }
        return TwitterPost(
            text = tweet.optString("text").trim(),
            authorName = author?.optString("name")?.trim()?.takeIf { it.isNotBlank() },
            authorHandle = author?.optString("screen_name")?.trim()?.takeIf { it.isNotBlank() },
            videos = videos,
            photos = photoUrls.toList()
        )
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
            if (variant.height == null && found.size == 1) {
                variant.copy(height = videoHeight)
            } else variant
        }.sortedWith(
            compareByDescending<TwitterVariant> { it.height ?: 0 }
                .thenByDescending { it.bitrate ?: 0L }
        )
        return variants
    }

    private suspend fun buildTwitterMeta(url: String, id: String, post: TwitterPost): VideoMeta? {
        val pending = ArrayList<PendingTwitterFormat>()
        val seenUrls = HashSet<String>()
        var durationSeconds: Double? = null
        for ((videoIndex, video) in post.videos.withIndex()) {
            if (durationSeconds == null && video.durationSeconds != null) {
                durationSeconds = video.durationSeconds
            }
            for (variant in video.variants) {
                if (!seenUrls.add(variant.url)) continue
                pending += PendingTwitterFormat(
                    url = variant.url,
                    videoIndex = videoIndex,
                    videoCount = post.videos.size,
                    height = variant.height ?: video.originalHeight,
                    bitrate = variant.bitrate,
                    durationSeconds = video.durationSeconds
                )
            }
        }

        // Twitter's metadata does not include MP4 file sizes. Probe all variants concurrently
        // with a tiny ranged request, but cap the total wait so a slow CDN never delays the
        // format list; any missed variant falls back to bitrate × duration.
        val sizes = probeTwitterSizes(pending.map { it.url }.distinct())
        val options = ArrayList<FormatOption>()
        for (item in pending) {
            val probedSize = sizes[item.url]
            val estimatedSize = if (probedSize == null) {
                estimateTwitterSize(item.bitrate, item.durationSeconds)
            } else null
            val size = probedSize ?: estimatedSize
            val height = item.height
            options += FormatOption(
                formatId = "direct:${item.url}",
                label = buildString {
                    if (item.videoCount > 1) append("Video ${item.videoIndex + 1} • ")
                    else append("Video • ")
                    if (height != null) append("${height}p • ")
                    append("MP4")
                },
                ext = "mp4",
                height = height,
                vcodec = null,
                acodec = null,
                fileSizeBytes = size,
                isAudioOnly = false,
                isVideoOnly = false,
                sizeIsEstimate = probedSize == null
            )
        }

        for ((index, photoUrl) in post.photos.withIndex()) {
            val ext = imageExtension(photoUrl)
            options += FormatOption(
                formatId = "image:$photoUrl",
                label = if (post.photos.size > 1) {
                    "Image ${index + 1} • ${ext.uppercase(Locale.US)}"
                } else {
                    "Image • ${ext.uppercase(Locale.US)}"
                },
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

        val textLine = post.text.lineSequence().firstOrNull()?.trim().orEmpty()
        val title = textLine.take(90).ifBlank {
            val name = post.authorName.orEmpty()
            if (name.isNotBlank()) "Video by $name" else "Twitter video $id"
        }
        val thumbnail = post.videos.firstOrNull()?.thumbnail?.takeIf { it.startsWith("http") }
            ?: post.photos.firstOrNull()
        return meta(
            url = url,
            id = id,
            title = title,
            thumbnail = thumbnail,
            uploader = post.authorHandle ?: post.authorName,
            durationSeconds = durationSeconds?.let { (it + 0.5).toLong() }?.takeIf { it > 0 },
            formats = options
        )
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
        val probed = withTimeoutOrNull(TWITTER_PROBE_BUDGET_MS) {
            coroutineScope {
                missing.map { url ->
                    async(Dispatchers.IO) { url to probeTwitterSize(url) }
                }.awaitAll()
            }
        }.orEmpty()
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
                connectTimeout = TWITTER_PROBE_TIMEOUT_MS
                readTimeout = TWITTER_PROBE_TIMEOUT_MS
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
                     durationSeconds: Long?, formats: List<FormatOption>,
                     isLive: Boolean = false): VideoMeta = VideoMeta(
        url = url,
        id = id,
        title = title.trim().ifBlank { if (isLive) "Live stream" else "Video" },
        thumbnail = thumbnail,
        uploader = uploader,
        durationSeconds = durationSeconds,
        formats = formats,
        isLive = isLive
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
    ): String? = httpGetText(
        urlStr = urlStr,
        accept = accept,
        maxBytes = maxBytes,
        headers = headers,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        totalBudgetMs = totalBudgetMs
    )?.body

    private fun httpGetText(
        urlStr: String,
        accept: String,
        maxBytes: Int = MAX_HTML_BYTES,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        totalBudgetMs: Long = TOTAL_BUDGET_MS
    ): HttpText? {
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
                    return HttpText(current, out.toString("UTF-8"))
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
    private val HLS_EXTINF_REGEX = Regex("""#EXTINF:\s*([0-9]+(?:\.[0-9]+)?)""")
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
