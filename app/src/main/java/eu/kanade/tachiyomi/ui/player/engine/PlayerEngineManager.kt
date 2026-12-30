package eu.kanade.tachiyomi.ui.player.engine

import android.content.Context
import eu.kanade.tachiyomi.ui.player.AniyomiMPVView
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import uy.kohesive.injekt.injectLazy

/**
 * Owns the single playback engine of the player screen: it builds the engine the user selected,
 * keeps it for the lifetime of the screen and releases it when the screen goes away.
 */
class PlayerEngineManager(
    private val context: Context,
    private val mpvView: () -> AniyomiMPVView,
) {
    private val playerPreferences: PlayerPreferences by injectLazy()

    private var createdEngine: PlayerEngine? = null

    val engine: PlayerEngine
        get() = createdEngine ?: createEngine().also { createdEngine = it }

    private fun createEngine(): PlayerEngine = PlayerEngineFactory.create(
        type = playerPreferences.playerEngine().get(),
        context = context,
        mpvView = mpvView,
    )

    /** True when the engine that is running is not the one the preference asks for any more. */
    fun needsRebuild(): Boolean = createdEngine?.type != playerPreferences.playerEngine().get()

    fun rebuild(host: PlayerEngineHost?): PlayerEngine {
        release()
        val engine = createEngine().also { createdEngine = it }
        host?.attach(engine)
        return engine
    }

    fun release() {
        createdEngine?.release()
        createdEngine = null
    }
}
