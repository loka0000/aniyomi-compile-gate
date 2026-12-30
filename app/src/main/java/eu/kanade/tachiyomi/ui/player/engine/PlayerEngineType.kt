package eu.kanade.tachiyomi.ui.player.engine

/**
 * Which playback engine renders the video.
 *
 * [MEDIA3] is the default: it is the ExoPlayer/Media3 stack that CloudStream uses, and it is the
 * engine every player feature in the merged list is built against. [MPV] keeps the original
 * Aniyomi player available for the settings that only libmpv can provide (mpv settings, gpu-next,
 * audio delay, video filters, HW+ decoder).
 */
enum class PlayerEngineType {
    MEDIA3,
    MPV,
    ;

    companion object {
        fun fromName(name: String?): PlayerEngineType =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: MEDIA3
    }
}
