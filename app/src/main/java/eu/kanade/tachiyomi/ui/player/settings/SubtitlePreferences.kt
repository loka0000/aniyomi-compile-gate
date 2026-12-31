package eu.kanade.tachiyomi.ui.player.settings

import android.app.Application
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatAlignLeft
import androidx.compose.material.icons.automirrored.filled.FormatAlignRight
import androidx.compose.material.icons.filled.FormatAlignCenter
import androidx.compose.material.icons.filled.FormatAlignJustify
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import eu.kanade.tachiyomi.ui.player.controls.components.panels.SubtitlesBorderStyle
import eu.kanade.tachiyomi.ui.player.engine.PlayerBufferCache
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest

class SubtitlePreferences(
    private val preferenceStore: PreferenceStore,
) {
    fun preferredSubLanguages() = preferenceStore.getString("pref_subtitle_lang", "")
    fun subtitleWhitelist() = preferenceStore.getString("pref_subtitle_whitelist", "")
    fun subtitleBlacklist() = preferenceStore.getString("pref_subtitle_blacklist", "")

    // Non-preferences

    fun screenshotSubtitles() = preferenceStore.getBoolean("pref_screenshot_subtitles", false)

    fun subtitleFont() = preferenceStore.getString("pref_subtitle_font", "Sans Serif")
    fun subtitleFontSize() = preferenceStore.getInt("pref_subtitles_font_size", 55)
    fun subtitleFontScale() = preferenceStore.getFloat("pref_sub_scale", 1f)
    fun subtitleBorderSize() = preferenceStore.getInt("pref_sub_border_size", 3)
    fun boldSubtitles() = preferenceStore.getBoolean("pref_bold_subtitles", false)
    fun italicSubtitles() = preferenceStore.getBoolean("pref_italic_subtitles", false)

    fun textColorSubtitles() = preferenceStore.getInt("pref_text_color_subtitles", Color.White.toArgb())

    fun borderColorSubtitles() = preferenceStore.getInt("pref_border_color_subtitles", Color.Black.toArgb())
    fun borderStyleSubtitles() = preferenceStore.getEnum(
        "pref_border_style_subtitles",
        SubtitlesBorderStyle.OutlineAndShadow,
    )
    fun shadowOffsetSubtitles() = preferenceStore.getInt("sub_shadow_offset", 0)
    fun backgroundColorSubtitles() = preferenceStore.getInt(
        "pref_background_color_subtitles",
        Color.Transparent.toArgb(),
    )

    fun subtitleJustification() = preferenceStore.getEnum("pref_sub_justify", SubtitleJustification.Auto)
    fun subtitlePos() = preferenceStore.getInt("pref_sub_pos", 100)

    fun overrideSubsASS() = preferenceStore.getBoolean("pref_override_subtitles_ass", false)

    /**
     * Whether an Arabic subtitle is fetched for an episode that has none, without asking. The
     * language is not a setting: it is Arabic, which is what he watches in.
     */
    fun autoArabicSubtitles() = preferenceStore.getBoolean("pref_auto_arabic_subtitles", true)

    /** The key the subtitle site needs. Without it nothing is fetched, and nothing else changes. */
    // A private key: the backup leaves it out unless he asks for private preferences, the same way
    // the tracker logins and the TMDB key are left out.
    fun openSubtitlesApiKey() = preferenceStore.getString(
        tachiyomi.core.common.preference.Preference.privateKey("pref_opensubtitles_api_key"),
        "",
    )

    /**
     * Where a fetched subtitle is written, so the player can open it and the same one is not
     * fetched twice.
     *
     * It used to sit in the cache directory, which the system empties whenever it wants the room:
     * an episode he streams again then has no subtitle, and with no connection it cannot fetch one.
     * A downloaded episode's subtitle is kept beside the episode itself, so a fetched one is kept in
     * the app's own files now, with a ceiling of its own below so the folder cannot grow for ever.
     */
    fun arabicSubtitleDir(): File = File(
        // Application is what AppModule registers; nothing binds a plain Context, and Injekt
        // resolves by exact type, so asking for Context threw here and crashed the player the
        // moment an OpenSubtitles key was set.
        Injekt.get<Application>().filesDir,
        "arabic-subtitles",
    ).apply { mkdirs() }

    /**
     * Keeps the newest fetched subtitles, by count, by age and by the room they take.
     *
     * A subtitle is a few kilobytes, so these numbers are generous; what matters is that the folder
     * has a ceiling at all, the same shape the episode frame cache uses.
     */
    fun pruneArabicSubtitles() {
        runCatching {
            val files = arabicSubtitleDir().listFiles()?.sortedByDescending { it.lastModified() }
                ?: return
            val now = System.currentTimeMillis()
            var kept = 0L
            files.forEachIndexed { index, file ->
                val old = now - file.lastModified() > KEEP_MS
                if (old || index >= KEEP_FILES || kept + file.length() > KEEP_BYTES) {
                    file.delete()
                } else {
                    kept += file.length()
                }
            }
        }
    }

    fun arabicSubtitleFile(videoUrl: String, episodeId: Long): File {
        // Keyed on the address without its signature, the same key the buffer cache uses: a signed
        // link changes on every play, so hashing the whole URL made every play a new file, and the
        // site was asked again each time until the free quota was gone.
        //
        // The episode is part of the key as well. Dropping the query takes the episode with it on
        // any host that names the episode there, and two episodes of one series then shared a file:
        // the second played the first one's Arabic subtitle, with no request and no error, for good.
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$episodeId|${PlayerBufferCache.keyOf(videoUrl)}".toByteArray())
            .joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it) }
            .take(16)
        return File(arabicSubtitleDir(), "$digest.ar.srt")
    }

    /**
     * Where a translated track is kept for one episode and one source track.
     *
     * Beside the fetched Arabic subtitles, in the same folder and under the same pruning: a
     * translated track is a few kilobytes of text and nothing more. The source track is part of the
     * name, so a translation made from the English track is never handed to a track in another
     * language - a cache that answered the wrong question would be worse than no cache.
     */
    fun translatedSubtitleFile(videoUrl: String, sourceKey: String, episodeId: Long): File {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$sourceKey|$episodeId|${PlayerBufferCache.keyOf(videoUrl)}".toByteArray())
            .joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it) }
            .take(16)
        return File(arabicSubtitleDir(), "$digest.mt-ar.srt")
    }

    fun subtitlesDelay() = preferenceStore.getInt("pref_subtitles_delay", 0)
    fun subtitlesSpeed() = preferenceStore.getFloat("pref_subtitles_speed", 1f)
    fun subtitlesSecondaryDelay() = preferenceStore.getInt("pref_subtitles_secondary_delay", 0)

    private companion object {
        const val KEEP_FILES = 500
        const val KEEP_BYTES = 64L * 1024 * 1024
        const val KEEP_MS = 90L * 24 * 60 * 60 * 1000
    }
}

enum class SubtitleJustification(
    val value: String,
    val icon: ImageVector,
) {
    Left("left", Icons.AutoMirrored.Default.FormatAlignLeft),
    Center("center", Icons.Default.FormatAlignCenter),
    Right("right", Icons.AutoMirrored.Default.FormatAlignRight),
    Auto("auto", Icons.Default.FormatAlignJustify),
}
