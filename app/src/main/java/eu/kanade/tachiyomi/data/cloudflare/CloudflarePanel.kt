package eu.kanade.tachiyomi.data.cloudflare

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import kotlinx.coroutines.delay
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The small window the automatic bypass shows while a challenge is solved: a card with the site
 * name and the challenge page under it, kept small and out of the way so the app stays usable
 * underneath. It never covers the app, never blocks a tap outside it, and closes itself.
 */
class CloudflarePanel {

    private var dialog: Dialog? = null
    private var webView: WebView? = null
    private var status: TextView? = null
    private var owner: Activity? = null

    /** The one-line strip it starts as, and the card it opens into. */
    private var card: LinearLayout? = null
    private var header: LinearLayout? = null
    private var expandedHeight = 0
    private var collapsed = true

    /** When the box was last tapped, so a challenge that is still working is left alone. */
    private var lastTapAt = 0L

    /** Whether the window is really on screen, so an attempt never waits on one that is not. */
    private var shown = false

    /** When the page being waited on was asked for, and how it ended. */
    private var loadStartedAt = 0L
    private var pageFinished = false

    /**
     * Whether the page finished and had no challenge on it.
     *
     * A site whose clearance is still good answers the WebView with the real page and writes no new
     * cookie: judging success by a changed cookie alone called that a failure, deleted a working
     * clearance and flipped the site to FAILED. A page that finished with no challenge on it is the
     * success it looks like.
     */
    private var cleanPage = false

    /**
     * Bumped on every show and on every dismiss. A dismissed dialog hands its listener to the main
     * thread's queue, so without this a dialog that is already gone clears the window that replaced
     * it a moment later, and the next attempt finds no window to solve in.
     */
    private var generation = 0

    private val features by lazy { Injekt.get<FeaturePreferences>() }

    fun attach(activity: Activity) {
        if (owner === activity && dialog?.isShowing == true) return
        dismiss()

        val gen = ++generation
        owner = activity
        val metrics = activity.resources.displayMetrics
        val density = metrics.density
        val width = minOf(metrics.widthPixels - (24 * density).toInt(), (360 * density).toInt())
        val height = minOf(metrics.heightPixels / 2, (420 * density).toInt())
        val padding = (12 * density).toInt()

        expandedHeight = height
        // A new card starts as a strip whatever the last one was doing: the object outlives the
        // window, so a flag left open here made every later attempt in this process a strip whose
        // tap did nothing and whose page was never shown.
        collapsed = true
        cleanPage = false
        pageFinished = false
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD_COLOR)
            setPadding(padding, padding, padding, padding)
            // A strip by default: one line, out of the way, and a tap opens the card he knows.
            setOnClickListener { expand() }
        }
        this.card = card

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // The title and the ✕ belong to the open card: a strip is one line of state.
            visibility = android.view.View.GONE
        }
        this.header = header
        header.addView(
            TextView(activity).apply {
                text = activity.stringResource(AYMR.strings.pref_cloudflare_panel_title)
                setTextColor(Color.WHITE)
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        header.addView(
            TextView(activity).apply {
                text = "✕"
                setTextColor(Color.WHITE)
                textSize = 16f
                setPadding(padding, 0, padding, 0)
                setOnClickListener { dismiss() }
            },
        )
        card.addView(
            header,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val statusView = TextView(activity).apply {
            setTextColor(STATUS_COLOR)
            textSize = 11f
            setPadding(0, (2 * density).toInt(), 0, (6 * density).toInt())
        }
        status = statusView
        card.addView(
            statusView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val web = WebView(activity).apply {
            setDefaultSettings()
            setBackgroundColor(Color.TRANSPARENT)
            // The challenge page is laid out at the window's own width instead of being zoomed out
            // to fit, so the check is drawn at its real size and a tap lands where it is drawn.
            settings.useWideViewPort = false
            settings.loadWithOverviewMode = false
            setInitialScale(100)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, pageUrl: String) {
                    pageFinished = true
                    tickChallengeBox(view) {}
                }
            }
        }
        webView = web
        // Laid out but not drawn while it is a strip: a view that is GONE has no geometry, and the
        // probe that decides whether a challenge is on the page needs some. It used to be GONE with
        // no height, so a box that only announces itself in the page could never be found and the
        // strip never opened itself. One pixel of real layout, invisible and transparent, keeps the
        // measurements honest and covers nothing.
        web.visibility = android.view.View.INVISIBLE
        web.alpha = 0f
        card.addView(
            web,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1),
        )

        val newDialog = Dialog(activity).apply {
            setContentView(card)
            setCanceledOnTouchOutside(false)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
                // A strip that took input focus would stop him using the app under it, which is the
                // whole point of it. It is focusable again once he opens it, so a challenge that
                // wants typing can have the keyboard.
                addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                setDimAmount(0f)
                setGravity(Gravity.BOTTOM or Gravity.END)
            }
            setOnDismissListener { if (gen == generation) clear() }
        }
        dialog = newDialog
        shown = try {
            newDialog.show()
            newDialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            true
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "cloudflare: the window could not be shown" }
            false
        }
        if (!shown) {
            dialog = null
            clear()
        }
    }

    /**
     * Opens [url] in the small window until the site hands over its clearance cookie, or the time
     * runs out. [before] is the clearance that was already there, so an old one is not mistaken for
     * a new one.
     */
    suspend fun solve(
        url: String,
        userAgent: String,
        before: String?,
        label: String,
        timeoutMs: Long,
    ): Boolean {
        val activity = owner ?: return false
        val web = webView ?: return false

        status?.let {
            it.text = activity.stringResource(AYMR.strings.pref_cloudflare_panel_checking, label)
        }
        if (userAgent.isNotBlank()) web.settings.userAgentString = userAgent

        var challengeSeen = false
        val tapHint = activity.stringResource(AYMR.strings.pref_cloudflare_panel_tap)
        load(web, url)
        val solved = awaitClearance(url, before, timeoutMs * 3 / 4, tapHint) { seen ->
            challengeSeen = challengeSeen || seen
        }
        if (solved) return true

        // Nothing that looked like a challenge ever appeared: some sites want their main page first
        // and only then let the page the app asked for through. On by default, and the setting is
        // there to turn it off - a reload while a challenge is running is what makes Turnstile fail
        // with error 600010, and the probe can miss a challenge that is drawn a moment later.
        if (!challengeSeen && features.cloudflareMainPageFirst().get()) {
            load(web, originOf(url))
            delay(1_500)
            load(web, url)
            return awaitClearance(url, before, timeoutMs / 4, null) {}
        }

        // The challenge is up and waiting for a hand. The window stays a few seconds more so he can
        // tap it, and then closes on its own.
        return awaitClearance(url, before, 10_000, null) {}
    }

    /** Opens the strip into the card, which is what a tap on it, or a box needing a tap, does. */
    private fun expand() {
        if (!collapsed) return
        collapsed = false
        card?.setOnClickListener(null)
        header?.visibility = android.view.View.VISIBLE
        webView?.apply {
            visibility = android.view.View.VISIBLE
            alpha = 1f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        dialog?.window?.apply {
            setLayout(
                minOf(
                    owner?.resources?.displayMetrics?.widthPixels ?: 0,
                    (360 * (owner?.resources?.displayMetrics?.density ?: 1f)).toInt(),
                ).takeIf { it > 0 } ?: ViewGroup.LayoutParams.MATCH_PARENT,
                expandedHeight,
            )
            clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
    }

    /** Whether the window is on screen and usable, so an attempt never waits on one that is not. */
    fun isShown(): Boolean = shown && dialog?.isShowing == true && webView != null

    fun dismiss() {
        generation++
        shown = false
        collapsed = true
        val current = dialog
        dialog = null
        current?.let { runCatching { it.dismiss() } }
        clear()
    }

    private fun clear() {
        val web = webView
        webView = null
        status = null
        owner = null
        runCatching { web?.stopLoading() }
        runCatching { web?.destroy() }
    }

    /** Whether the page the window is on belongs to the site that was asked for. */
    private fun sameSite(current: String?, wanted: String): Boolean {
        if (current.isNullOrBlank()) return false
        val here = runCatching { android.net.Uri.parse(current).host }.getOrNull() ?: return false
        val there = runCatching { android.net.Uri.parse(wanted).host }.getOrNull() ?: return false
        if (here.equals(there, ignoreCase = true)) return true
        // The challenge itself lives on a subdomain of the site's own name, or under /cdn-cgi/.
        return here.endsWith(".$there", ignoreCase = true) || there.endsWith(".$here", ignoreCase = true)
    }

    private fun load(web: WebView, url: String) {
        loadStartedAt = System.currentTimeMillis()
        pageFinished = false
        cleanPage = false
        runCatching { web.loadUrl(url) }
    }

    private suspend fun awaitClearance(
        url: String,
        before: String?,
        timeoutMs: Long,
        tapHint: String?,
        onSeen: (Boolean) -> Unit,
    ): Boolean {
        val started = System.currentTimeMillis()
        var ticks = 0
        var hinted = false
        while (System.currentTimeMillis() - started < timeoutMs) {
            if (clearance(url)?.let { it != before } == true) return true
            val web = webView ?: return false
            if (ticks % 8 == 0) tickChallengeBox(web, onSeen)
            // A clean page is the success it looks like only on the site's own address: a page that
            // finished on a challenge address, or a login or error page, is not a clearance.
            if (cleanPage && sameSite(web.url, url)) return true
            if (!hinted && tapHint != null && System.currentTimeMillis() - started > 9_000) {
                hinted = true
                status?.let { it.text = tapHint }
            }
            ticks++
            delay(250)
        }
        return false
    }

    /**
     * Looks at what is on the page and helps it along. A managed challenge ticks its own box once the
     * WebView looks like a browser; when the box is drawn, one real tap is sent to where it is. The
     * box is never clicked from script: a synthetic click is `isTrusted=false`, which Turnstile reads
     * as automation and answers with error 600010, and a tap while it is verifying cuts it short.
     */
    private fun tickChallengeBox(web: WebView, onSeen: (Boolean) -> Unit) {
        runCatching {
            web.evaluateJavascript(PROBE_JS) { result ->
                val value = result?.trim()?.trim('"').orEmpty()
                when {
                    value.startsWith("pt:") -> {
                        cleanPage = false
                        onSeen(true)
                        // A picture grid or a slider cannot be answered without a hand: the strip
                        // opens itself for this site rather than failing in silence.
                        expand()
                        val point = value.removePrefix("pt:").split(",")
                        val x = point.getOrNull(0)?.toFloatOrNull()
                        val y = point.getOrNull(1)?.toFloatOrNull()
                        if (x != null && y != null) tap(web, x, y)
                    }
                    value == "page" -> {
                        cleanPage = false
                        onSeen(true)
                    }
                    else -> {
                        // No box and no challenge page. A page that has finished like that and has
                        // had a moment to settle is the real page: the clearance was good.
                        if (pageFinished && System.currentTimeMillis() - loadStartedAt > 1_500) {
                            cleanPage = true
                        }
                        onSeen(false)
                    }
                }
            }
        }
    }

    private fun tap(web: WebView, x: Float, y: Float) {
        if (!features.cloudflareAutoTap().get()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastTapAt < TAP_INTERVAL_MS) return
        lastTapAt = now
        // The point comes from getBoundingClientRect in CSS pixels; a touch event wants the view's
        // own pixels, so the zoom and the screen density both go in. Without the density the tap
        // lands at a fraction of where the box is drawn and misses it every time.
        val factor = web.scale * web.resources.displayMetrics.density
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x * factor, y * factor, 0)
        val up = MotionEvent.obtain(now, now + 80, MotionEvent.ACTION_UP, x * factor, y * factor, 0)
        runCatching {
            web.dispatchTouchEvent(down)
            web.dispatchTouchEvent(up)
        }
        down.recycle()
        up.recycle()
    }

    private fun clearance(url: String): String? = runCatching {
        CookieManager.getInstance()
            .getCookie(url)
            ?.split(";")
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("cf_clearance=") }
    }.getOrNull()

    private fun originOf(url: String): String {
        val uri = Uri.parse(url)
        return "${uri.scheme}://${uri.authority}/"
    }

    companion object {
        private val CARD_COLOR = 0xF2181B1F.toInt()
        private val STATUS_COLOR = Color.parseColor("#B3FFFFFF")

        /** One tap every few seconds at most, so a challenge that is still working is left alone. */
        private const val TAP_INTERVAL_MS = 3_000L

        /**
         * Answers "pt:x,y" with the box's point when the challenge frame or a box is drawn, "page"
         * when the page itself is a challenge, "no" otherwise. Nothing is clicked from here.
         */
        private const val PROBE_JS =
            "(function(){try{" +
                "var f=document.querySelector('iframe[src*=\\\"challenges.cloudflare.com\\\"]');" +
                "if(f){var r=f.getBoundingClientRect();" +
                "if(r.width>40&&r.height>20&&r.top>-10&&r.left>-10){" +
                "return 'pt:'+(r.left+30)+','+(r.top+Math.min(32,r.height/2))}}" +
                "var b=document.querySelector('input[type=checkbox]');" +
                "if(b&&!b.checked){var q=b.getBoundingClientRect();" +
                "if(q.width>10&&q.height>10){return 'pt:'+(q.left+q.width/2)+','+(q.top+q.height/2)}}" +
                "var t=document.title||'';" +
                // Anchored to the interstitials' own wording: a bare «moment» or «Verifying» also
                // matches a real page, and a page matched here is never taken as clean, so the
                // attempt would wait out its timeout and lose a good clearance.
                "if(/Just a moment|Attention Required|Verifying you are human" +
                "|security verification|Checking your browser|cf-browser-verification/i.test(t))" +
                "return 'page';" +
                "if(document.querySelector('#challenge-form,#cf-challenge-running,.cf-browser-verification'))" +
                "return 'page';" +
                "return 'no'}catch(e){return 'no'}})()"
    }
}
