package com.tanakosam.downloader.data.download

/**
 * File naming shared by local downloads and cloud jobs.
 *
 * Video files are named "Original title 1080p.mp4" (original title + quality only).
 * Audio files are named "Original title.mp3" / ".opus" / ".m4a" (the audio extension is the
 * quality/format). Extra yt-dlp ids and codec labels are never added to the file name.
 */
object DownloadNaming {
    private val ILLEGAL = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")
    private val SPACES = Regex("\\s+")
    private val QUALITY_RE = Regex("(?:Up to\\s+)?(\\d{3,4})p\\b")

    fun sanitize(name: String, maxLen: Int = 100): String {
        val cleaned = name
            .replace(ILLEGAL, "_")
            .replace(SPACES, " ")
            .trim()
            .trim('.')
            .take(maxLen)
            .trim()
            .trim('.')
        return cleaned
    }

    fun baseName(title: String, fallback: String): String =
        sanitize(title).ifBlank { fallback }

    /** "1080p" from labels like "1080p • MP4 • Video + Audio" or "Up to 720p • ...". */
    fun qualityFromLabel(formatLabel: String?): String? {
        val height = QUALITY_RE.find(formatLabel.orEmpty())?.groupValues?.getOrNull(1)
            ?: return null
        return "${height}p"
    }

    /** Name used for the file before the real downloaded height is known. */
    fun initialStem(
        title: String,
        formatLabel: String,
        isAudioOnly: Boolean,
        fallback: String
    ): String {
        val base = baseName(title, fallback)
        if (isAudioOnly) return base
        val quality = qualityFromLabel(formatLabel) ?: return base
        return "$base $quality"
    }

    /** Final video stem: prefer the actual downloaded height over the label's height. */
    fun finalVideoStem(base: String, labelQuality: String?, actualHeight: Int?): String {
        val quality = actualHeight?.takeIf { it > 0 }?.let { "${it}p" } ?: labelQuality
        return if (quality.isNullOrBlank()) base else "$base $quality"
    }
}
