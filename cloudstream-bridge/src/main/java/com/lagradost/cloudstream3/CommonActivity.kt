package com.lagradost.cloudstream3

import android.app.Activity
import android.content.Context

/**
 * The screen CloudStream keeps a handle on, as much of it as these extensions use.
 *
 * The original is CloudStream's own activity wrapper and is six hundred lines of its UI; an
 * extension reaches for it for one thing - `CommonActivity.activity`, to check that the screen is
 * still alive before showing something. This is that handle and nothing else, so a plugin that asks
 * for it links, and a plugin that asks for the rest of the original fails on the call it made rather
 * than at load time.
 */
object CommonActivity {
    var activity: Activity? = null
    var context: Context? = null
}
