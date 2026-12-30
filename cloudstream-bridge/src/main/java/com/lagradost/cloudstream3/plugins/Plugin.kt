package com.lagradost.cloudstream3.plugins

import android.content.Context
import android.content.res.Resources

/**
 * The base class a CloudStream extension extends.
 *
 * Copied from CloudStream's own app module, which is not part of the library artifact, so that a
 * plugin's class can be instantiated here. It is deliberately the same shape: the plugin's compiled
 * code calls [load], sets [resources] and [filename], and registers its providers through
 * [BasePlugin.registerMainAPI], which lives in the library.
 *
 * One member of the original is left out on purpose: `registerVideoClickAction`. It registers an
 * in-player button against CloudStream's own action classes, which this app does not have, and no
 * extension in the repository this was built for calls it.
 */
abstract class Plugin : BasePlugin() {

    /**
     * Called when the plugin is loaded.
     */
    open fun load(context: Context) {
        // A plugin that does not need the context overrides the other load().
        load()
    }

    /** This will contain the plugin's resources if it declared that it needs them. */
    var resources: Resources? = null

    /** CloudStream shows this as a settings button for the provider; this app does not. */
    var openSettings: ((context: Context) -> Unit)? = null
}
