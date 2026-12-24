package eu.kanade.tachiyomi.ui.player.engine

import android.content.Context
import eu.kanade.tachiyomi.ui.player.AniyomiMPVView

/** Builds the playback engine the player preferences ask for. */
object PlayerEngineFactory {

    /**
     * @param type the engine to build.
     * @param context used by the Media3 engine to create its player.
     * @param mpvView supplies the libmpv view the MPV engine drives; only called for [PlayerEngineType.MPV].
     */
    fun create(
        type: PlayerEngineType,
        context: Context,
        mpvView: () -> AniyomiMPVView,
    ): PlayerEngine = when (type) {
        PlayerEngineType.MEDIA3 -> Media3PlayerEngine(context)
        PlayerEngineType.MPV -> MpvPlayerEngine(mpvView())
    }
}
