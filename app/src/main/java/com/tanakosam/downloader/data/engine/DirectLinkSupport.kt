package com.tanakosam.downloader.data.engine

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

/**
 * Info about a link that points straight at an image / video / audio file
 * (for example a Telegram/TeleDrive `?dl=1` photo link with no file extension in the path).
 */
data class DirectLinkInfo(
    val url: String,
    val contentType: String,
    val contentLength: Long,
    val fileName: String?,
    val ext: String,
    val kind: Kind
) {
    enum class Kind { IMAGE, VIDEO, AUDIO }

    val title: String
        get() {
            val base = fileName?.substringBeforeLast('.')?.trim().orEmpty()
            if (base.isNotBlank()) return base
            return when (kind) {
                Kind.IMAGE -> "photo"
                Kind.VIDEO -> "video"
                Kind.AUDIO -> "audio"
            }
        }
}

/**
 * Detects direct media links quickly with a tiny ranged GET, so they can be analyzed and
 * downloaded natively with exact byte-based progress instead of going through yt-dlp's
 * generic extractor (which is slow to start and fails post-processing for plain images).
 */
object DirectLinkSupport {

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0 Mobile Safari/537.36"

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "jpe", "jfif", "png", "webp", "gif", "bmp", "heic", "heif", "avif")
    private val VIDEO_EXTS = setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "3gp", "ts", "m2ts", "mpg", "mpeg", "wmv")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "opus", "ogg", "oga", "wav", "flac", "weba")
    private val GENERIC_BINARY = setOf(
        "application/octet-stream",
        "binary/octet-stream",
        "application/download",
        "application/force-download",
        "application/x-download"
    )
    private val PAGE_TYPES = listOf("text/", "html", "json", "xml", "javascript")
    /** Hosts whose links are web pages (handled by yt-dlp / site extractors), not media files. */
    private val PAGE_HOSTS = setOf(
        "youtube.com", "youtu.be", "youtube-nocookie.com",
        "instagram.com", "facebook.com", "fb.com", "fb.watch", "messenger.com",
        "twitter.com", "x.com", "t.co", "tiktok.com", "threads.net", "threads.com",
        "reddit.com", "redd.it", "vimeo.com", "dailymotion.com", "dai.ly",
        "twitch.tv", "soundcloud.com", "spotify.com", "bandcamp.com",
        "pinterest.com", "snapchat.com", "linkedin.com", "bilibili.com",
        "rumble.com", "odysee.com", "streamable.com", "imgur.com",
        "vk.com", "ok.ru", "rutube.ru", "sharechat.com"
    )

    /** True when [rawUrl] is an http(s) link on a host that might serve a direct media file. */
    fun shouldProbe(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) return false
        val host = runCatching {
            URL(trimmed).host?.lowercase(Locale.US)?.removePrefix("www.")
        }.getOrNull() ?: return false
        return PAGE_HOSTS.none { host == it || host.endsWith(".$it") }
    }

    /**
     * Extension for a downloaded media file: prefers the MIME type, then Content-Disposition,
     * then the URL path, and finally [fallback].
     */
    fun resolveExtension(
        contentType: String?,
        contentDisposition: String?,
        url: String,
        fallback: String
    ): String {
        val type = contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.US)
        extFromContentType(type)?.let { return it }
        val name = parseContentDispositionFilename(contentDisposition) ?: fileNameFromUrl(url)
        val nameExt = name?.substringAfterLast('.', "")?.trim()?.lowercase(Locale.US).orEmpty()
        if (nameExt.matches(Regex("[a-z0-9]{2,5}"))) return nameExt
        return fallback
    }

    /**
     * Probes [rawUrl] with a `Range: bytes=0-0` GET. Returns null for normal web pages or
     * whenever the response is not clearly an image/video/audio file.
     */
    fun probe(rawUrl: String): DirectLinkInfo? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) return null
        var current = trimmed
        var redirects = 0
        while (redirects <= 5) {
            val conn = try {
                (URL(current).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = PROBE_CONNECT_TIMEOUT_MS
                    readTimeout = PROBE_READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("User-Agent", BROWSER_UA)
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("Range", "bytes=0-0")
                }
            } catch (_: Throwable) {
                return null
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                    if (location.isNullOrBlank()) return null
                    current = URL(URL(current), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) return null
                val contentType = conn.contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.US)
                if (PAGE_TYPES.any { contentType.contains(it) }) return null
                val dispositionName = parseContentDispositionFilename(conn.getHeaderField("Content-Disposition"))
                val urlName = fileNameFromUrl(current)
                val fileName = dispositionName ?: urlName
                val length = when (code) {
                    206 -> parseContentRangeTotal(conn.getHeaderField("Content-Range")) ?: -1L
                    else -> conn.contentLengthLong.takeIf { it > 0 } ?: -1L
                }
                return classify(trimmed, contentType, fileName, length)
            } catch (_: Throwable) {
                return null
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        return null
    }

    private fun classify(
        originalUrl: String,
        contentType: String,
        fileName: String?,
        contentLength: Long
    ): DirectLinkInfo? {
        val nameExt = fileName?.substringAfterLast('.', "")?.trim()?.lowercase(Locale.US)
            ?.takeIf { it.matches(Regex("[a-z0-9]{2,5}")) }
            .orEmpty()
        val kind = when {
            contentType.startsWith("image/") -> DirectLinkInfo.Kind.IMAGE
            contentType.startsWith("video/") -> DirectLinkInfo.Kind.VIDEO
            contentType.startsWith("audio/") -> DirectLinkInfo.Kind.AUDIO
            contentType in GENERIC_BINARY -> when (nameExt) {
                in IMAGE_EXTS -> DirectLinkInfo.Kind.IMAGE
                in VIDEO_EXTS -> DirectLinkInfo.Kind.VIDEO
                in AUDIO_EXTS -> DirectLinkInfo.Kind.AUDIO
                else -> null
            }
            else -> null
        } ?: return null

        val validExts = when (kind) {
            DirectLinkInfo.Kind.IMAGE -> IMAGE_EXTS
            DirectLinkInfo.Kind.VIDEO -> VIDEO_EXTS
            DirectLinkInfo.Kind.AUDIO -> AUDIO_EXTS
        }
        val ext = when {
            nameExt in validExts -> nameExt
            else -> extFromContentType(contentType) ?: when (kind) {
                DirectLinkInfo.Kind.IMAGE -> "jpg"
                DirectLinkInfo.Kind.VIDEO -> "mp4"
                DirectLinkInfo.Kind.AUDIO -> "mp3"
            }
        }
        return DirectLinkInfo(
            url = originalUrl,
            contentType = contentType,
            contentLength = contentLength,
            fileName = fileName,
            ext = ext,
            kind = kind
        )
    }

    private fun extFromContentType(contentType: String): String? = when (contentType) {
        "image/jpeg", "image/jpg", "image/pjpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/bmp" -> "bmp"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        "image/avif" -> "avif"
        "video/mp4" -> "mp4"
        "video/webm" -> "webm"
        "video/quicktime" -> "mov"
        "video/x-matroska" -> "mkv"
        "video/3gpp" -> "3gp"
        "video/x-flv" -> "flv"
        "video/mpeg" -> "mpeg"
        "audio/mpeg", "audio/mp3" -> "mp3"
        "audio/mp4", "audio/x-m4a" -> "m4a"
        "audio/aac" -> "aac"
        "audio/opus" -> "opus"
        "audio/ogg" -> "ogg"
        "audio/webm" -> "weba"
        "audio/wav", "audio/x-wav" -> "wav"
        "audio/flac" -> "flac"
        else -> null
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        // "bytes 0-0/24662" or "bytes 0-0/*"
        val total = header.substringAfter('/', "").trim()
        return total.toLongOrNull()?.takeIf { it > 0 }
    }

    private fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val star = Regex("""filename\*\s*=\s*([^']*)'[^']*'([^;]+)""", RegexOption.IGNORE_CASE)
            .find(header)
        if (star != null) {
            val name = decodePercent(star.groupValues[2].trim().trim('"'))
            return cleanFileName(name)
        }
        val plain = Regex("""filename\s*=\s*(?:"([^"]+)"|([^;]+))""", RegexOption.IGNORE_CASE)
            .find(header)
        if (plain != null) {
            val raw = plain.groupValues[1].ifBlank { plain.groupValues[2] }.trim().trim('"')
            return cleanFileName(decodePercent(raw))
        }
        return null
    }

    private fun fileNameFromUrl(url: String): String? {
        val segment = runCatching {
            URL(url).path.substringAfterLast('/').takeIf { it.isNotBlank() }
        }.getOrNull() ?: return null
        return cleanFileName(decodePercent(segment))
    }

    private fun decodePercent(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    private fun cleanFileName(value: String): String? =
        value.substringAfterLast('/').substringAfterLast('\\').trim().takeIf { it.isNotBlank() }

    private const val PROBE_CONNECT_TIMEOUT_MS = 3500
    private const val PROBE_READ_TIMEOUT_MS = 4500
}
