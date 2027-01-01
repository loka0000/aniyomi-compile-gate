package eu.kanade.tachiyomi.data.download.anime

import eu.kanade.tachiyomi.animesource.model.Video

/**
 * What a quality row says: the quality first, then the link's own name.
 *
 * Every extension's links go through the same row, so the row reads the quality from the one place
 * the link may carry it - [Video.resolution] - and then from the two places it is written down when
 * that is empty: the link's own title ("1080p", "FHD", "4K") and the last piece of its address
 * ("master_720.m3u8", "/1080/index.m3u8"). Nothing is invented: when none of them says a height, the
 * row keeps the title alone.
 */
object VideoRowLabel {

    /** The player's own word for a downloaded episode, which is not a quality. */
    private const val DOWNLOADED_MARKER = "download"

    private val HEIGHT = Regex("""(?i)(\d{3,4})\s*p\b""")
    private val NAMED = listOf(
        "2160p" to Regex("""(?i)\b(4k|uhd|2160p)\b"""),
        "1080p" to Regex("""(?i)\b(fhd|fullhd|full-hd|1080p)\b"""),
        "720p" to Regex("""(?i)\b(hd|720p)\b"""),
        "480p" to Regex("""(?i)\b(sd|480p)\b"""),
        "360p" to Regex("""(?i)\b(360p)\b"""),
    )

    /** The height the link itself names, or null when it names none. */
    fun quality(video: Video): String? {
        video.resolution?.takeIf { it > 0 }?.let { return "${it}p" }
        fromText(video.videoTitle)?.let { return it }
        return fromText(video.videoUrl.substringAfterLast('/').substringBefore('?'))
    }

    /**
     * The name a quality is arranged and hidden by.
     *
     * Its own title whenever it has one, so every arrangement he already made keeps working. A link
     * with no title at all used to be stored under the empty name: several of them collapsed into one
     * entry, and hiding it wrote a rule that dropped every untitled quality at once. Such a link is
     * named by its quality, and by its address when it has neither.
     */
    fun key(video: Video): String {
        val title = video.videoTitle
        if (title.isNotBlank()) return title
        val quality = quality(video)
        if (!quality.isNullOrBlank()) return quality
        return video.videoUrl
    }

    /**
     * The row's name. A title that already carries its quality keeps its own wording, so a link that
     * says "1080p · stmruby" is not made to say the height twice.
     */
    fun name(video: Video, quality: String? = quality(video)): String {
        val title = video.videoTitle
        if (quality == null) return title
        if (title.isBlank()) return quality
        if (fromText(title) != null) return title
        return "$quality · $title"
    }

    /**
     * The whole row: quality, the link's own name, and the size.
     *
     * [size] is null both while it is being asked and when the answer was unknown, so [sizeAsked]
     * separates the two: a row is never left bare once the answer is in, and never says «غير معروف»
     * before anything was asked.
     */
    fun row(
        video: Video,
        quality: String?,
        size: Long?,
        sizeAsked: Boolean,
        sizeFormat: (Long) -> String,
        unknown: String,
        downloadedLabel: String,
    ): String {
        val title = video.videoTitle
        val parts = mutableListOf<String>()
        // The downloaded episode is one file on this phone with one shape; a quality would be a guess
        // about it, so its row says what it is and how big, and nothing about a height. The word is
        // the app's own: the marker itself is English, and the row read «download · 350 MB» in an
        // Arabic app.
        if (title == DOWNLOADED_MARKER) {
            parts.add(downloadedLabel)
            if (size != null) parts.add(sizeFormat(size))
            return parts.joinToString(" · ")
        }
        if (fromText(title) == null) {
            parts.add(quality ?: unknown)
            if (title.isNotBlank()) parts.add(title)
        } else {
            parts.add(title)
        }
        when {
            size != null -> parts.add(sizeFormat(size))
            sizeAsked -> parts.add(unknown)
        }
        return parts.joinToString(" · ")
    }

    private fun fromText(text: String): String? {
        if (text.isBlank()) return null
        HEIGHT.find(text)?.let { return "${it.groupValues[1]}p" }
        NAMED.forEach { (label, pattern) -> if (pattern.containsMatchIn(text)) return label }
        return null
    }
}
