package com.tanakosam.downloader.data.engine

import java.net.URL
import java.util.Locale

/**
 * Hosts that are web pages handled by yt-dlp or a site-specific fast analyzer.
 *
 * Keeping these in one place prevents the generic direct-link probe and generic MP4 sniffing
 * from grabbing thumbnail/preview files on sites that expose multiple real qualities.
 */
internal object KnownSiteHosts {

    private val PAGE_HOST_SUFFIXES = setOf(
        "youtube.com", "youtu.be", "youtube-nocookie.com",
        "instagram.com", "instagr.am",
        "facebook.com", "fb.com", "fb.watch", "messenger.com",
        "twitter.com", "x.com", "t.co",
        "tiktok.com", "threads.net", "threads.com", "reddit.com", "redd.it",
        "vimeo.com", "dailymotion.com", "dai.ly",
        "twitch.tv", "soundcloud.com", "spotify.com", "bandcamp.com",
        "pinterest.com", "snapchat.com", "linkedin.com", "bilibili.com",
        "rumble.com", "odysee.com", "streamable.com", "imgur.com",
        "vk.com", "ok.ru", "rutube.ru", "sharechat.com",
        "xhday.com", "xhvid.com"
    )

    fun isKnownPageHost(host: String): Boolean {
        val normalized = normalize(host)
        if (normalized.isBlank()) return false
        if (PAGE_HOST_SUFFIXES.any { normalized == it || normalized.endsWith(".$it") }) return true
        return isXHamsterHost(normalized)
    }

    fun isKnownPageUrl(url: String): Boolean {
        val host = runCatching { URL(url.trim()).host.orEmpty() }.getOrDefault("")
        return isKnownPageHost(host)
    }

    /** Matches xhamster.com, m.xhamster.com, xhamster.desi, xhamster46.desi, etc. */
    fun isXHamsterHost(host: String): Boolean {
        val normalized = normalize(host)
        val labels = normalized.split('.')
        if (labels.size < 2) return false
        return labels.dropLast(1).any { label ->
            label.startsWith("xhamster") &&
                label.removePrefix("xhamster").all { it.isDigit() }
        }
    }

    private fun normalize(host: String): String =
        host.trim().lowercase(Locale.US).removePrefix("www.")
}
