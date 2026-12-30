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
        "twitch.tv", "kick.com", "soundcloud.com", "spotify.com", "bandcamp.com",
        "pinterest.com", "snapchat.com", "linkedin.com", "bilibili.com",
        "rumble.com", "odysee.com", "streamable.com", "imgur.com",
        "vk.com", "ok.ru", "rutube.ru", "sharechat.com",
        "xhday.com", "xhvid.com",
        "pornhub.com", "pornhub.org", "xvideos.com", "xvideos2.com", "xnxx.com",
        "eporner.com", "spankbang.com", "redtube.com", "youporn.com", "tube8.com",
        "beeg.com", "drtuber.com", "tnaflix.com", "motherless.com", "rule34video.com",
        "hanime.tv", "extremetube.com", "gaytube.com",
        "likee.video", "kwai.com", "kwai-video.com", "weibo.com", "xiaohongshu.com",
        "tumblr.com", "flickr.com",
        "bitchute.com", "brighteon.com", "nicovideo.jp", "youku.com", "iqiyi.com",
        "douyin.com", "kuaishou.com",
        "imdb.com", "ted.com", "archive.org", "mixcloud.com", "audiomack.com",
        "deezer.com", "tidal.com", "udemy.com", "skillshare.com", "naver.com",
        "weverse.io"
    )

    fun isKnownPageHost(host: String): Boolean {
        val normalized = host.trim().lowercase(Locale.US).removePrefix("www.")
        if (normalized.isBlank()) return false
        if (PAGE_HOST_SUFFIXES.any { normalized == it || normalized.endsWith(".$it") }) return true
        return isXHamsterMirror(normalized)
    }

    fun isKnownPageUrl(url: String): Boolean {
        val host = runCatching { URL(url.trim()).host.orEmpty() }.getOrDefault("")
        return isKnownPageHost(host)
    }

    /** Matches xhamster.com, m.xhamster.com, xhamster.desi, xhamster46.desi, etc. */
    private fun isXHamsterMirror(host: String): Boolean {
        val labels = host.split('.')
        if (labels.size < 2) return false
        return labels.dropLast(1).any { label ->
            label.startsWith("xhamster") &&
                label.removePrefix("xhamster").all { it.isDigit() }
        }
    }
}
