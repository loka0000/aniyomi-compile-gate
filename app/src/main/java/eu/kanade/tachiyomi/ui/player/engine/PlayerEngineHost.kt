package eu.kanade.tachiyomi.ui.player.engine

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout

/**
 * The surface the active [PlayerEngine] renders into.
 *
 * The layout keeps the original libmpv view inside this host, so the MPV engine simply uses the view
 * that is already there, while the Media3 engine swaps in its own view.
 */
class PlayerEngineHost @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var attachedEngine: PlayerEngine? = null
        private set

    /** Adds the engine's view on top of the host and records which engine owns it. */
    fun attach(engine: PlayerEngine) {
        val engineView = engine.view
        if (engineView.parent === this) {
            attachedEngine = engine
            return
        }
        (engineView.parent as? FrameLayout)?.removeView(engineView)
        addView(
            engineView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        attachedEngine = engine
    }

    /** Removes the engine's view, leaving the host's original children untouched. */
    fun detach() {
        val engineView: View? = attachedEngine?.view
        if (engineView != null && engineView.parent === this) {
            removeView(engineView)
        }
        attachedEngine = null
    }
}
