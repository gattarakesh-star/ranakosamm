package com.tanakosam.downloader.data.live

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** One live TV channel parsed from the public iptv-org Telugu playlist. */
data class IptvChannel(
    /** Channel name without the trailing quality marker, e.g. "ETV Telugu HD". */
    val name: String,
    /** Quality marker from the playlist, e.g. "1080p", when present. */
    val quality: String?,
    /** Normalised category used for grouping in the dropdown. */
    val category: String,
    val url: String,
    val userAgent: String? = null
)

data class IptvLoadResult(
    val channels: List<IptvChannel>,
    val fromCache: Boolean = false,
    val updatedAt: Long = 0L,
    val error: String? = null
)

/**
 * Downloads and parses the public Telugu IPTV playlist maintained by iptv-org.
 *
 * News and Religious channels are removed; the remaining channels are grouped category-wise
 * for the "Record live channels" dropdown on the Home screen. Channel URLs are always taken
 * from the live playlist (with the last successful copy cached only as an offline fallback),
 * so link updates in the upstream playlist show up on the next refresh.
 */
object IptvPlaylist {
    const val PLAYLIST_URL = "https://iptv-org.github.io/iptv/languages/tel.m3u"

    private const val PREFS_NAME = "tanakosam_iptv_playlist"
    private const val KEY_RAW = "raw"
    private const val KEY_UPDATED = "updated_at"
    private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val EXCLUDED_CATEGORIES = setOf("news", "religious")
    private val KNOWN_CATEGORIES = listOf(
        "Entertainment",
        "Sports",
        "Movies",
        "General",
        "Music",
        "Lifestyle",
        "Comedy",
        "Kids",
        "Documentary"
    )
    /** Display order for the dropdown. Unknown non-excluded categories land in "Other". */
    val CATEGORY_ORDER = KNOWN_CATEGORIES + "Other"

    private val QUALITY_REGEX = Regex("""^(.*)\s*\((\d{3,4}[pi])\)\s*$""", RegexOption.IGNORE_CASE)

    fun categoryRank(category: String): Int =
        CATEGORY_ORDER.indexOf(category).let { if (it < 0) CATEGORY_ORDER.lastIndex else it }

    /** Blocking network + parse call; invoke from Dispatchers.IO. */
    fun load(context: Context): IptvLoadResult {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedRaw = prefs.getString(KEY_RAW, null)?.takeIf { it.contains("#EXTM3U") }
        val cachedAt = prefs.getLong(KEY_UPDATED, 0L)
        return try {
            val raw = fetch(PLAYLIST_URL)
            val channels = parse(raw)
            if (channels.isEmpty()) throw IOException("No channels found in playlist")
            val now = System.currentTimeMillis()
            prefs.edit().putString(KEY_RAW, raw).putLong(KEY_UPDATED, now).apply()
            IptvLoadResult(channels = channels, fromCache = false, updatedAt = now)
        } catch (t: Throwable) {
            val fallback = cachedRaw?.let { runCatching { parse(it) }.getOrNull() }
            if (!fallback.isNullOrEmpty()) {
                IptvLoadResult(
                    channels = fallback,
                    fromCache = true,
                    updatedAt = cachedAt,
                    error = null
                )
            } else {
                IptvLoadResult(
                    channels = emptyList(),
                    fromCache = false,
                    updatedAt = 0L,
                    error = "Couldn't load the channel list. Check your connection and try again."
                )
            }
        }
    }

    private fun fetch(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", BROWSER_UA)
            setRequestProperty(
                "Accept",
                "audio/mpegurl,application/vnd.apple.mpegurl,text/plain,*/*"
            )
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("Playlist HTTP $code")
            val bytes = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_PLAYLIST_BYTES) throw IOException("Playlist too large")
                }
                out.toByteArray()
            }
            return String(bytes, Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Parses an extended M3U playlist. Handles both standard entries and iptv-org's occasional
     * malformed user-agent lines (e.g. duplicated `#EXTVLCOPT:http-user-agent=` prefixes).
     */
    fun parse(raw: String): List<IptvChannel> {
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val channels = ArrayList<IptvChannel>()
        var index = 0
        while (index < lines.size) {
            val line = lines[index].trim()
            if (!line.startsWith("#EXTINF", ignoreCase = true)) {
                index++
                continue
            }
            val categoryRaw = findAttribute(line, "group-title").orEmpty().trim()
            val title = titleAfterAttributes(line)
            var userAgent = findAttribute(line, "http-user-agent")?.let(::cleanUserAgent)

            var url = ""
            index++
            while (index < lines.size &&
                !lines[index].trim().startsWith("#EXTINF", ignoreCase = true)
            ) {
                val next = lines[index].trim()
                if (next.startsWith("#EXTVLCOPT:http-user-agent=", ignoreCase = true)) {
                    val rawUa = next.substringAfter("=").trim()
                    cleanUserAgent(rawUa)?.let { userAgent = it }
                } else if (url.isEmpty() && next.isNotEmpty() && !next.startsWith("#") &&
                    (next.startsWith("http://", ignoreCase = true) ||
                        next.startsWith("https://", ignoreCase = true))
                ) {
                    url = next
                }
                index++
            }

            if (url.isEmpty() || title.isBlank()) continue
            val category = normalizeCategory(categoryRaw) ?: continue
            val match = QUALITY_REGEX.matchEntire(title)
            val name = match?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() } ?: title
            val quality = match?.groupValues?.get(2)?.lowercase(Locale.US)
            channels += IptvChannel(
                name = name,
                quality = quality,
                category = category,
                url = url,
                userAgent = userAgent
            )
        }
        return channels
            .distinctBy { it.url }
            .sortedWith(
                compareBy<IptvChannel> { categoryRank(it.category) }
                    .thenBy { it.name.lowercase(Locale.US) }
            )
    }

    private fun normalizeCategory(raw: String): String? {
        val lower = raw.trim().lowercase(Locale.US)
        if (lower in EXCLUDED_CATEGORIES) return null
        if (lower.isBlank()) return "Other"
        return KNOWN_CATEGORIES.firstOrNull { it.lowercase(Locale.US) == lower } ?: "Other"
    }

    private fun findAttribute(line: String, key: String): String? {
        val regex = Regex("""(?:^|\s)${Regex.escape(key)}="([^"]*)"""")
        return regex.find(line)?.groupValues?.get(1)
    }

    /** Returns the channel title after the first comma that is outside quoted attributes. */
    private fun titleAfterAttributes(line: String): String {
        var inQuotes = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') {
                inQuotes = !inQuotes
            } else if (c == ',' && !inQuotes) {
                return line.substring(i + 1).trim()
            }
        }
        return line.substringAfterLast(',', "").trim()
    }

    private fun cleanUserAgent(raw: String): String? {
        var value = raw.trim().trim('"')
        var guard = 0
        while (guard++ < 4) {
            val marker = value.indexOf("http-user-agent=", ignoreCase = true)
            if (marker < 0) break
            value = value.substring(marker + "http-user-agent=".length).trim()
        }
        value = value.trim().trim('"').trim()
        if (value.isEmpty() || value.startsWith("#")) return null
        return value
    }
}
