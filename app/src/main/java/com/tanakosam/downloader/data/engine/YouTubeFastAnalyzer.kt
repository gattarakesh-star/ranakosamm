package com.tanakosam.downloader.data.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.mapper.VideoInfo
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Direct YouTube InnerTube ("visionos" client) metadata extraction for single videos.
 *
 * Starting the bundled Python/yt-dlp runtime plus fetching the watch page takes ~3.5s on a
 * phone. A single signed-out InnerTube player request returns the same title, uploader and
 * direct HTTPS formats in a few hundred milliseconds. The result is converted into the same
 * yt-dlp [VideoInfo] shape so all existing format selection / size logic is reused.
 *
 * Downloads still run through yt-dlp with the same client and format ids. Any failure
 * (age/region restricted, members-only, live, network error, ...) returns null and lets the
 * caller fall back to the regular yt-dlp path.
 */
class YouTubeFastAnalyzer(private val appContext: Context) {

    private val visitorFile = File(appContext.filesDir, "yt_visitor_id.txt")

    @Volatile
    private var cachedVisitor: String? = null

    /** Extracts the 11-character video id from single-video YouTube links. */
    fun extractVideoId(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) trimmed else "https://$trimmed"
        val uri = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        val youTubeHost = host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtu.be" || host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com")
        if (!youTubeHost) return null
        val path = uri.path.orEmpty()
        val candidate: String? = when {
            host == "youtu.be" || host.endsWith(".youtu.be") ->
                path.trim('/').substringBefore('/')
            path.startsWith("/shorts/") || path.startsWith("/embed/") ||
                path.startsWith("/live/") || path.startsWith("/v/") ->
                path.trim('/').split('/').getOrNull(1)
            else -> uri.getQueryParameter("v")
        }
        return candidate?.trim()?.takeIf { VIDEO_ID.matches(it) }
    }

    /**
     * Fetches metadata + direct formats for [rawUrl]. Returns null when this fast path cannot
     * produce a usable result; callers should fall back to yt-dlp.
     */
    fun fetchVideoInfo(rawUrl: String): VideoInfo? {
        val videoId = extractVideoId(rawUrl) ?: return null
        val cached = loadVisitorData()
        var response = postPlayer(videoId, cached) ?: return null
        var status = playabilityStatus(response)
        if (status != "OK") {
            // A signed-out request without (or with an expired) visitor id answers
            // LOGIN_REQUIRED but includes a fresh visitor id in responseContext. Retry once.
            val fresh = response.optJSONObject("responseContext")?.let { string(it, "visitorData") }
            if (!fresh.isNullOrBlank() && fresh != cached) {
                saveVisitorData(fresh)
                response = postPlayer(videoId, fresh) ?: return null
                status = playabilityStatus(response)
                val newer = response.optJSONObject("responseContext")?.let { string(it, "visitorData") }
                if (!newer.isNullOrBlank() && newer != fresh) saveVisitorData(newer)
            }
        }
        if (status != "OK") {
            val reason = response.optJSONObject("playabilityStatus")?.let { string(it, "reason") }
            Log.i(TAG, "InnerTube unavailable for $videoId: $status $reason")
            return null
        }
        return toVideoInfo(videoId, response)
    }

    private fun playabilityStatus(response: JSONObject): String =
        response.optJSONObject("playabilityStatus")?.let { string(it, "status") }.orEmpty()

    private fun loadVisitorData(): String? {
        cachedVisitor?.let { return it }
        val stored = runCatching {
            if (visitorFile.exists()) visitorFile.readText().trim().takeIf { it.isNotEmpty() } else null
        }.getOrNull()
        cachedVisitor = stored
        return stored
    }

    private fun saveVisitorData(value: String) {
        cachedVisitor = value
        runCatching { visitorFile.writeText(value) }
    }

    private fun postPlayer(videoId: String, visitorData: String?): JSONObject? {
        val client = JSONObject().apply {
            put("clientName", CLIENT_NAME)
            put("clientVersion", CLIENT_VERSION)
            put("deviceMake", "Apple")
            put("deviceModel", "RealityDevice17,1")
            put("userAgent", USER_AGENT)
            put("osName", "visionOS")
            put("osVersion", "26.5.23O471")
            put("hl", "en")
            put("timeZone", "UTC")
            put("utcOffsetMinutes", 0)
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
        val body = JSONObject().apply {
            put("context", JSONObject().put("client", client))
            put("videoId", videoId)
            put(
                "playbackContext",
                JSONObject().put(
                    "contentPlaybackContext",
                    JSONObject().put("html5Preference", "HTML5_PREF_WANTS")
                )
            )
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }

        val connection = (URL(PLAYER_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            useCaches = false
            instanceFollowRedirects = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            setRequestProperty("Accept-Language", "en-us,en;q=0.5")
            setRequestProperty("Sec-Fetch-Mode", "navigate")
            setRequestProperty("X-Youtube-Client-Name", CLIENT_ID)
            setRequestProperty("X-Youtube-Client-Version", CLIENT_VERSION)
            setRequestProperty("Origin", "https://www.youtube.com")
            if (!visitorData.isNullOrBlank()) setRequestProperty("X-Goog-Visitor-Id", visitorData)
        }
        return try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (connection.responseCode !in 200..299) return null
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(text)
        } catch (e: Throwable) {
            Log.w(TAG, "InnerTube request failed: ${e.message}")
            null
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private fun toVideoInfo(videoId: String, response: JSONObject): VideoInfo? {
        val details = response.optJSONObject("videoDetails") ?: return null
        val streaming = response.optJSONObject("streamingData") ?: return null
        val formats = JSONArray()
        val seenStreams = HashSet<String>()

        for (group in listOf("formats", "adaptiveFormats")) {
            val arr = streaming.optJSONArray(group) ?: continue
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                // Skip DRM protected and OTF (fragmented init) streams, same as yt-dlp.
                if (f.has("drmFamilies") && !f.isNull("drmFamilies")) continue
                if (f.optInt("type", 0) == 1) continue
                val itag = string(f, "itag") ?: continue
                val url = string(f, "url") ?: continue
                if (!url.startsWith("http://") && !url.startsWith("https://")) continue

                val audioTrack = f.optJSONObject("audioTrack")
                val trackId = audioTrack?.let { string(it, "id") }.orEmpty()
                val isDrc = f.optBoolean("isDrc", false)
                // yt-dlp keeps only the first stream per (itag, audio track, DRC).
                if (!seenStreams.add("$itag|$trackId|$isDrc")) continue

                val mime = string(f, "mimeType").orEmpty()
                val ext = extFromMime(mime)
                val (vcodec, acodec) = parseCodecs(mime)

                val fpsRaw = int(f, "fps") ?: 0
                val fps = if (fpsRaw > 1) fpsRaw else 0
                val height = int(f, "height") ?: 0
                val width = int(f, "width") ?: 0

                val qualityRaw = string(f, "quality").orEmpty()
                val qualityName = if (qualityRaw.isBlank() || qualityRaw == "tiny") {
                    string(f, "audioQuality").orEmpty().lowercase(Locale.US)
                        .replace("audio_quality_", "")
                        .ifBlank { qualityRaw }
                } else qualityRaw
                val label = string(f, "qualityLabel")?.takeIf { it.isNotBlank() } ?: qualityName

                val displayName = audioTrack?.let { string(it, "displayName") }.orEmpty()
                val isDefault = audioTrack?.optBoolean("audioIsDefault", false) == true
                val noteParts = ArrayList<String>()
                val langPart = if (isDefault && displayName.isNotBlank()) {
                    "$displayName (default)"
                } else displayName
                if (langPart.isNotBlank()) noteParts += langPart.trim()
                if (label.isNotBlank()) noteParts += label
                if (isDrc) noteParts += "DRC"
                val projection = string(f, "projectionType").orEmpty()
                if (projection.isNotBlank() && projection != "RECTANGULAR") {
                    noteParts += projection.lowercase(Locale.US)
                }
                val formatNote = noteParts.joinToString(", ")

                val bitrate = double(f, "averageBitrate")?.takeIf { it > 0 }
                    ?: double(f, "bitrate")
                val tbrKbps = ((bitrate ?: 0.0) / 1000.0).toInt()
                val audioOnly = vcodec == "none" ||
                    (vcodec == null && mime.trim().lowercase(Locale.US).startsWith("audio/"))
                val contentLength = long(f, "contentLength") ?: 0L
                val approxDurationMs = double(f, "approxDurationMs") ?: 0.0
                val filesizeApprox = if (contentLength > 0L) {
                    contentLength
                } else if (bitrate != null && approxDurationMs > 0.0) {
                    (bitrate / 8.0 * (approxDurationMs / 1000.0)).toLong()
                } else 0L

                val json = JSONObject().apply {
                    put("format_id", itag + if (isDrc) "-drc" else "")
                    put("url", url)
                    if (ext != null) put("ext", ext)
                    if (vcodec != null) put("vcodec", vcodec)
                    if (acodec != null) put("acodec", acodec)
                    if (width > 0) put("width", width)
                    if (height > 0) put("height", height)
                    if (fps > 0) put("fps", fps)
                    put("format_note", formatNote)
                    put("tbr", tbrKbps)
                    if (audioOnly) put("abr", tbrKbps)
                    int(f, "audioSampleRate")?.let { put("asr", it) }
                    put("filesize", contentLength)
                    put("filesize_approx", filesizeApprox)
                    put("protocol", "https")
                }
                formats.put(json)
            }
        }
        if (formats.length() == 0) return null

        val duration = int(details, "lengthSeconds") ?: 0
        val title = string(details, "title")?.takeIf { it.isNotBlank() } ?: return null
        val uploader = string(details, "author")?.takeIf { it.isNotBlank() }
        val root = JSONObject().apply {
            put("id", string(details, "videoId") ?: videoId)
            put("title", title)
            put("duration", duration)
            if (uploader != null) put("uploader", uploader)
            put("thumbnail", "https://i.ytimg.com/vi/$videoId/hqdefault.jpg")
            put("webpage_url", "https://www.youtube.com/watch?v=$videoId")
            put("formats", formats)
        }
        return try {
            YoutubeDL.getInstance().objectMapper.readValue(root.toString(), VideoInfo::class.java)
        } catch (e: Throwable) {
            Log.w(TAG, "InnerTube JSON mapping failed: ${e.message}")
            null
        }
    }

    private data class Codecs(val vcodec: String?, val acodec: String?)

    private fun parseCodecs(mime: String): Codecs {
        val codecPart = CODECS_QUOTED.find(mime)?.groupValues?.getOrNull(1)
            ?: CODECS_BARE.find(mime)?.groupValues?.getOrNull(1)
        val parts = codecPart.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val videoMime = mime.trim().lowercase(Locale.US).startsWith("video/")
        return when {
            parts.size >= 2 -> Codecs(parts[0], parts[1])
            parts.size == 1 -> if (videoMime) Codecs(parts[0], "none") else Codecs("none", parts[0])
            else -> if (videoMime) Codecs(null, null) else Codecs("none", null)
        }
    }

    private fun extFromMime(mime: String): String? =
        when (mime.substringBefore(';').trim().lowercase(Locale.US)) {
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "video/3gpp" -> "3gp"
            "video/quicktime" -> "mov"
            "video/x-flv" -> "flv"
            "audio/mp4" -> "m4a"
            "audio/webm" -> "webm"
            "audio/mpeg" -> "mp3"
            else -> null
        }

    private fun string(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return when (val v = obj.opt(key)) {
            is String -> v.takeIf { it.isNotBlank() && it != "null" }
            is Number, is Boolean -> v.toString()
            else -> null
        }
    }

    private fun int(obj: JSONObject, key: String): Int? =
        string(obj, key)?.toDoubleOrNull()?.toInt()

    private fun long(obj: JSONObject, key: String): Long? =
        string(obj, key)?.toDoubleOrNull()?.toLong()

    private fun double(obj: JSONObject, key: String): Double? =
        string(obj, key)?.toDoubleOrNull()

    companion object {
        private const val TAG = "YouTubeFastAnalyzer"
        private const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
        private const val CLIENT_NAME = "VISIONOS"
        private const val CLIENT_VERSION = "1.02"
        private const val CLIENT_ID = "101"
        private const val USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        private const val CONNECT_TIMEOUT_MS = 3500
        private const val READ_TIMEOUT_MS = 6000
        private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
        private val CODECS_QUOTED = Regex("codecs=\"([^\"]+)\"")
        private val CODECS_BARE = Regex("codecs=([^;\\s]+)")
    }
}
