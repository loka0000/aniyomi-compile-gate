package eu.kanade.tachiyomi.ui.player.engine

import androidx.media3.common.MimeTypes

/**
 * What subtitle format a file name holds.
 *
 * The name is the only thing a picked file always has: a `content://` address carries no extension,
 * so guessing the format from the address alone read every picked file as SubRip - an .ass file
 * drawn as SubRip is a screen of timestamps and tags.
 */
object SubtitleMime {

    /** The format of [name] by its extension, or null when the name does not say. */
    fun of(name: String?): String? {
        val lower = name?.trim()?.lowercase() ?: return null
        return when {
            lower.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
            lower.endsWith(".ass") || lower.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            lower.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            lower.endsWith(".ttml") || lower.endsWith(".dfxp") || lower.endsWith(".xml") ->
                MimeTypes.APPLICATION_TTML
            else -> null
        }
    }
}
