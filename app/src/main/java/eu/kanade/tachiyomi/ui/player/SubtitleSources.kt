package eu.kanade.tachiyomi.ui.player

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Where every subtitle in the player's list came from, so the list can say it beside the name: the
 * extension that brought it, OpenSubtitles, the file he picked, or the episode file itself.
 */
object SubtitleSources {
    // The names beside a subtitle in the list, from the resource set rather than written here: a
    // label in the code is a label only one language can read.
    val EMBEDDED: String get() = label(AYMR.strings.subtitle_source_embedded)
    val OPEN_SUBTITLES: String get() = label(AYMR.strings.subtitle_source_opensubtitles)
    val SIDECAR: String get() = label(AYMR.strings.subtitle_source_sidecar)
    val DEVICE_FILE: String get() = label(AYMR.strings.subtitle_source_device)

    /** A track translated on the phone itself, so he can tell it from a fetched or a sidecar one. */
    val MACHINE: String get() = label(AYMR.strings.subtitle_source_machine)

    /**
     * The name of a translated track, carrying the track it was made from.
     *
     * One fixed name for every translation in an episode made the second one dedupe onto the first:
     * its file was written and never handed to the player, while the sheet hid the action as though
     * the second track had been translated.
     */
    fun machineLabel(sourceLabel: String): String = MACHINE + " · " + sourceLabel

    private fun label(resource: dev.icerock.moko.resources.StringResource): String =
        Injekt.get<Application>().stringResource(resource)

    private val sources = MutableStateFlow<Map<String, String>>(emptyMap())
    val state: StateFlow<Map<String, String>> = sources.asStateFlow()

    fun note(name: String?, source: String) {
        val key = name?.trim().orEmpty()
        if (key.isEmpty()) return
        sources.update { it + (key to source) }
    }

    fun of(name: String?): String? = sources.value[name?.trim()]

    fun clear() {
        sources.value = emptyMap()
    }
}
