package eu.kanade.tachiyomi.data.cloudflare

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebSettings
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.cloudstream.CloudStreamBridge
import eu.kanade.tachiyomi.cloudstream.CloudStreamCloudflare
import eu.kanade.tachiyomi.cloudstream.CloudStreamSource
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.network.AutoInterceptors
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.lang.ref.WeakReference
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The automatic Cloudflare bypass.
 *
 * There are two ways in, both behind the same switch:
 *
 *  - When the app opens, the site of every installed extension is asked for its page in turn, and
 *    only a site that answers with a Cloudflare challenge is opened in the small window. A site that
 *    answered normally before is not asked again, and neither is one whose clearance is still in the
 *    cookie store.
 *  - When a request in the app meets a challenge later (a search, a page, a video), the same small
 *    window solves it and the request is sent once more.
 *
 * The cookies live in the one [CookieManager] the app's HTTP client already reads, so what the
 * WebView collects is what the app sends. They are only ever written and flushed, never removed, so
 * how long a clearance lasts is the site's decision and not the app's. The manual bypass in
 * CloudflareInterceptor is untouched: if this fails, the response is handed to it exactly as before.
 */
object CloudflareBypass {

    private const val PROBE_TIMEOUT_SECONDS = 8L

    /**
     * How long one attempt is given. A challenge is either solved in a few seconds or it is not
     * solved, and a request that waits half a minute for it holds up everything behind it.
     */
    private const val SOLVE_TIMEOUT_MS = 20_000L
    private const val MAX_SAVED_CLEARANCES = 100
    private const val CLEARANCE_COOKIE = "cf_clearance"

    private val CHROME_VERSION = Regex("""Chrome/([\d.]+)""")

    /** A site whose attempt just failed is not attempted again at once, so a dead site is not a loop. */
    private const val FAILED_RETRY_MS = 10_000L

    /**
     * A site that could not be reached at all is left alone for longer. It costs a probe's whole
     * timeout every time it is asked, and asking it on every open spent that on a site that was down.
     */
    private const val UNREACHABLE_RETRY_MS = 30L * 60L * 1000L

    /** How many sites the pass asks at once: one after another took minutes on every open. */
    private const val PROBES_AT_ONCE = 3

    private lateinit var app: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val solverLock = Mutex()

    @Volatile private var foreground = false

    /** Attempts in flight, so the window is only taken away when the last one is done with it. */
    private val activeSolves = AtomicInteger()

    @Volatile private var running = false

    @Volatile private var resumed: WeakReference<Activity>? = null

    private var panel: CloudflarePanel? = null

    /** When a site could not be reached at all, so a dead site is not probed on every open. */
    private val unreachableAt = ConcurrentHashMap<String, Long>()
    /**
     * When an attempt on a site failed, so a site that cannot be solved is not attempted again on
     * every request behind it. A site that was solved has no entry: the moment it challenges again
     * it is solved again, which is the whole point of keeping a clearance.
     */
    private val failedAt = ConcurrentHashMap<String, Long>()

    /** The browser the challenge is solved in, remembered once it has been asked for. */
    @Volatile private var cachedUserAgent: String? = null

    /**
     * The browser each site's clearance was earned with, by host.
     *
     * One agent for every site was the same as no agent at all: a site was given a browser its
     * clearance was not earned with, Cloudflare refused the cookie, and the panel came back. The
     * single value stays as the one used when a site has none of its own.
     */
    private val hostAgents = ConcurrentHashMap<String, String>()

    /**
     * The sites this bypass looks after: the ones an installed extension lives on, and any site it
     * has solved for. Nothing outside this set is touched, so the app's own traffic and every other
     * host keep the browser they always presented.
     */
    private val managedHosts = ConcurrentHashMap.newKeySet<String>()

    /**
     * The addresses that actually challenged the app, by host.
     *
     * The pass used to ask only each extension's base page, so a site that fronts its homepage and
     * challenges its API - or its api. subdomain - was recorded NORMAL and never solved, while every
     * request the extension made was challenged. Whatever address is challenged is kept here and
     * asked on the next pass.
     */
    private val learnedTargets = ConcurrentHashMap<String, Target>()

    private val solving = ConcurrentHashMap<String, CompletableFuture<Boolean>>()

    private val features by lazy { Injekt.get<FeaturePreferences>() }
    private val networkPreferences by lazy { Injekt.get<NetworkPreferences>() }

    private val probeClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(Injekt.get<NetworkHelper>().cookieJar)
            .connectTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** One line of the per-site list in the feature settings. */
    data class Site(val name: String, val host: String)

    /** What the last check found on a site, so the settings screen can say it out loud. */
    enum class Result { NORMAL, CLEARED, CHALLENGE, SOLVED, FAILED, UNKNOWN }

    data class SiteStatus(val name: String, val host: String, val result: Result, val at: Long)

    private val _statuses = MutableStateFlow<Map<String, SiteStatus>>(emptyMap())

    /** The last result of every site this bypass has looked at, by host. */
    val statuses: StateFlow<Map<String, SiteStatus>> = _statuses.asStateFlow()

    private val _lastRunAt = MutableStateFlow(0L)

    /** When the last pass over the sites finished, or 0 when there has never been one. */
    val lastRunAt: StateFlow<Long> = _lastRunAt.asStateFlow()

    private fun record(target: Target, result: Result) {
        _statuses.update { it + (target.host to SiteStatus(target.name, target.host, result, now())) }
    }

    private data class Target(val name: String, val url: String, val host: String, val userAgent: String)

    fun init(application: Application) {
        app = application
        AutoInterceptors.beforeCloudflare = AutoCloudflareInterceptor()
        // A bridge provider's challenge never reaches the app's interceptor: its requests go through
        // CloudStream's own stack. Its killer asks this pass instead, so the bridge and the extension
        // sources share one clearance store and one browser per site.
        // It answers the browser that earned the clearance, not only whether it was earned: the
        // killer has to present the same one, or the site hands a stranger with a stolen cookie a
        // fresh challenge.
        CloudStreamCloudflare.solve = { url ->
            url.toHttpUrlOrNull()
                ?.takeIf { solveBlocking(it, null) }
                ?.let { browserUserAgent(it.host) ?: defaultUserAgent() }
        }
        CloudStreamCloudflare.isChallenge = { response -> isChallenge(response) }
        // A site he solved by hand in the manual window is kept exactly like one solved here.
        AutoInterceptors.afterManualBypass = { url, userAgent -> saveManualClearance(url, userAgent) }
        // The window earns its clearance with the same browser every request after it presents, so
        // it asks for the site's own agent rather than the app-wide one.
        AutoInterceptors.browserUserAgent = { url -> browserUserAgent(url?.host) }
        // Before anything can make a request: put back the clearances the last run earned.
        restoreClearance()
        // An extension installed after the last pass is a site nothing knows: its requests present the
        // app's own browser while the window earns the clearance with the browser's, so the site
        // challenges again. The installed lists are watched, so a site is known the moment its
        // extension is - the pass on app open may have run minutes before he installed it.
        Injekt.get<AnimeExtensionManager>().installedExtensionsFlow
            .onEach { extensions ->
                managedHosts.addAll(animeHostsOf(extensions))
                refreshSites()
            }
            .launchIn(scope)
        Injekt.get<MangaExtensionManager>().installedExtensionsFlow
            .onEach { extensions ->
                managedHosts.addAll(mangaHostsOf(extensions))
                refreshSites()
            }
            .launchIn(scope)
        // A bridge provider's site is a site this pass looks after, and its list fills in later than
        // the installed extension lists do - so it is watched as well. A provider that appeared after
        // the app-open pass was never asked, and every request to its site met the challenge again.
        CloudStreamBridge.sources
            .onEach { sources ->
                managedHosts.addAll(bridgeHostsOf(sources))
                refreshSites()
            }
            .launchIn(scope)
        // A fingerprint switch that changes takes effect on the next attempt, not on the next run.
        features.cloudflareRealBrowser().changes()
            .onEach { cachedUserAgent = null }
            .launchIn(scope)
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    resumed = WeakReference(activity)
                }

                override fun onActivityDestroyed(activity: Activity) {
                    if (resumed?.get() === activity) resumed = null
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            },
        )
    }

    fun onAppForeground() {
        foreground = true
        if (!features.cloudflareBypass().get()) return
        if (!features.cloudflareOnAppOpen().get()) return
        if (running) return
        running = true
        scope.launch {
            try {
                if (hasInternet()) {
                    // The panel is not held up for the pass: it is shown by an attempt and taken away
                    // when the last one is done. A pass that ran for minutes with nothing being solved
                    // kept it in front of him for all of them.
                    try {
                        warmUp()
                    } finally {
                        if (activeSolves.get() <= 0) hidePanel()
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "cloudflare: the automatic check stopped" }
            } finally {
                running = false
            }
        }
    }

    fun onAppBackground() {
        foreground = false
    }

    /** The sites the per-site list offers: one line per installed extension. */
    private val _sites = MutableStateFlow<List<Site>>(emptyList())

    /**
     * The sites as they are now, for a screen that lists them.
     *
     * [siteOptions] reads the installed extensions once, so a screen that took it inside a
     * `remember` showed a list from the moment it was opened: an extension installed while the app
     * was open never appeared until the screen was recreated.
     */
    val sites: StateFlow<List<Site>> = _sites.asStateFlow()

    private fun refreshSites() {
        _sites.value = siteOptions()
    }

    fun siteOptions(): List<Site> {
        return installedTargets()
            .map { Site(it.name, it.host) }
            .sortedBy { it.name.lowercase() }
    }

    fun shouldRunOn(host: String): Boolean {
        if (!features.cloudflareBypass().get()) return false
        return !features.cloudflareExcludedHosts().get().contains(host)
    }

    /**
     * Called from the request path before the manual bypass: solve this site if it can be solved
     * quietly. False means nothing changed and the caller carries on as if this did not exist.
     */
    fun solveBlocking(url: HttpUrl, userAgent: String?): Boolean {
        if (!shouldRunOn(url.host)) return false
        // This address challenged us, so it is a site this bypass looks after from now on: the retried
        // request presents the browser the window earns the clearance with, and the next pass asks
        // this address rather than only the extension's base page.
        managedHosts.add(url.host)
        learnedTargets[url.host] = Target(
            name = url.host,
            url = url.toString(),
            host = url.host,
            userAgent = userAgent?.takeIf { it.isNotBlank() } ?: defaultUserAgent(),
        )
        // What a window needs is a screen, not the app being in front: a library update runs while
        // the app is open and its requests have to be able to open the window too. A job with no
        // screen at all is remembered, so the next time there is one the site is solved.
        if (resumed?.get() == null) {
            logcat { "cloudflare: ${url.host} is left for the next time there is a screen" }
            return false
        }
        // Only a failure holds a site back for a moment. A site that was solved before is solved
        // again the moment it challenges again: that is the site saying its clearance is spent.
        failedAt[url.host]?.let { if (now() - it < FAILED_RETRY_MS) return false }

        val target = Target(
            name = url.host,
            url = url.toString(),
            host = url.host,
            userAgent = userAgent?.takeIf { it.isNotBlank() } ?: browserUserAgent() ?: defaultUserAgent(),
        )

        val future = CompletableFuture<Boolean>()
        val pending = solving.putIfAbsent(url.host, future)
        if (pending != null) return await(pending)

        // This one is a request he is waiting on, and the queue serves it before the pass's next site:
        // the attempt in flight finishes, then this one runs, and the pass carries on after it.
        scope.launch {
            val solved = try {
                solve(target)
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "cloudflare: ${target.host} could not be opened" }
                false
            }
            future.complete(solved)
            solving.remove(url.host, future)
        }
        return await(future)
    }

    /**
     * One browser for a site, always: the one the challenge is solved in. A site ties a clearance to
     * the browser that earned it, so a request that presents a different user agent is a stranger
     * with a stolen cookie, and the site answers it with a challenge that breaks the session the
     * WebView had just built. Every request to a site this bypass looks after presents that browser,
     * before a clearance is earned as well as after it.
     */
    fun withBrowserUserAgent(request: Request): Request {
        val host = request.url.host
        if (host !in managedHosts) return request
        if (!shouldRunOn(host)) return request
        val userAgent = browserUserAgent(host) ?: return request
        if (request.header("User-Agent") == userAgent) return request
        return request.newBuilder().header("User-Agent", userAgent).build()
    }

    /** The page's own evidence that it is a challenge a browser window can solve. */
    private val challengeMarkers = listOf(
        "__cf_chl",
        "cf_chl_opt",
        "challenges.cloudflare.com",
    )

    /**
     * The page's own evidence that it is a hard block, which no browser can solve.
     *
     * A refusal by geo, IP or rate, and a maintenance page, all arrive as a 403 or a 503 behind
     * Cloudflare. Treated as challenges they held the request inside the solve path for its whole
     * timeout, flashed the panel over the app, and - worst - deleted a clearance that was working,
     * because solve() clears the cookie and the saved copy before it tries.
     */
    private val hardBlockMarkers = listOf(
        "Sorry, you have been blocked",
        "cf-error-details",
        "Error 1020",
        "Access denied",
    )

    fun isChallenge(response: Response): Boolean {
        if (response.header("cf-mitigated").equals("challenge", ignoreCase = true)) return true
        val body = runCatching { response.peekBody(16 * 1024).string() }.getOrDefault("")
        // A hard block is never a challenge, whatever else the page says: checked before every other
        // marker so a challenge string somewhere on a block page cannot pull it into the solve path.
        // The response is left untouched and its clearance is left alone.
        if (hardBlockMarkers.any { body.contains(it, ignoreCase = true) }) return false
        if (response.code == 403 || response.code == 503) {
            // The Server header alone proves nothing: it says Cloudflare fronts the site, not that
            // this page is solvable. Only the page's own markers are evidence of a challenge.
            return challengeMarkers.any { body.contains(it) }
        }
        // A challenge can also arrive as a normal page: the site answers 200 with «Verifying you are
        // human» in it, and the extension is handed a page it cannot read instead of an error. This
        // is what made the check at app open call a challenging site quiet and leave it alone for six
        // hours, while the same site challenged the app the moment an extension asked it something.
        if (response.code in 200..299) {
            // The page's own machinery, not a phrase from it: a forum thread about Cloudflare or a
            // help page that merely says «Just a moment...» is not a challenge, and solving it would
            // spend the clearance he already had on nothing.
            return challengeMarkers.any { body.contains(it) }
        }
        return false
    }

    /**
     * One pass over every site an extension lives on.
     *
     * Every site is asked, every time: a saved clearance is not evidence that the site still accepts
     * it. It used to skip a site cleared in the last eleven hours and record it as cleared without
     * asking anything - and a clearance earned from a challenge does not live eleven hours, so the
     * site answered the extension with a challenge while the pass said it was fine.
     */
    private suspend fun warmUp() {
        // Put back before every pass, not only from onCreate: that first call is the app's first
        // touch of the cookie store, before any WebView exists, and a store that was not ready then
        // left nothing restored for the whole run.
        restoreClearance()
        val targets = (awaitTargets() + learnedTargets.values).distinctBy { it.host }
        targets.forEach { managedHosts.add(it.host) }
        logcat { "cloudflare: ${targets.size} extension sites to check" }
        val due = targets.filter { target ->
            if (!shouldRunOn(target.host)) return@filter false
            // A site whose attempt just failed is left for a moment, so a dead site is not a loop.
            // That is the only skip: everything else is asked, every time.
            if (failedAt[target.host]?.let { now() - it < FAILED_RETRY_MS } == true) return@filter false
            // A site that could not be reached at all is asked far less often: it answers nothing and
            // costs the probe's whole timeout, and it was costing it on every single open.
            if (unreachableAt[target.host]?.let { now() - it < UNREACHABLE_RETRY_MS } == true) return@filter false
            true
        }
        // A few at a time rather than strictly one after another: a pass over twenty extensions was
        // minutes of the app being open, and nothing it does needs the sites asked in order.
        for (chunk in due.chunked(PROBES_AT_ONCE)) {
            val asked = coroutineScope {
                chunk.map { target ->
                    async {
                        target to needsChallenge(
                            target.url,
                            browserUserAgent(target.host) ?: target.userAgent,
                        )
                    }
                }.awaitAll()
            }
            for ((target, verdict) in asked) {
                when (verdict) {
                    null -> {
                        logcat { "cloudflare: ${target.host} could not be asked" }
                        unreachableAt[target.host] = now()
                        record(target, Result.UNKNOWN)
                    }
                    false -> {
                        logcat { "cloudflare: ${target.host} answers normally" }
                        unreachableAt.remove(target.host)
                        record(target, Result.NORMAL)
                    }
                    true -> {
                        logcat { "cloudflare: ${target.host} answers with a check" }
                        unreachableAt.remove(target.host)
                        record(target, Result.CHALLENGE)
                        // The same budget a request gets. A shorter one was what broke this: the
                        // panel's first window is three quarters of it, so eight seconds left six for
                        // the challenge to draw, and a slower phone then took the reload branch, which
                        // kills a challenge that was still running.
                        solve(target, fromWalk = true)
                    }
                }
            }
        }
        _lastRunAt.update { now() }
    }

    /** Why a press of «check now» did or did not start a pass. */
    enum class CheckStart { STARTED, SWITCH_OFF, ALREADY_RUNNING }

    /**
     * The «check now» button: one pass over every site, ignoring what was remembered about them.
     *
     * It used to return in silence - the switch off, a pass already running, no internet - and the
     * row went on looking pressable with the old «last check» time under it, so a press that did
     * nothing looked like a press that did nothing. Each of those says why now.
     */
    fun checkNow(): CheckStart {
        if (!features.cloudflareBypass().get()) return CheckStart.SWITCH_OFF
        if (running) return CheckStart.ALREADY_RUNNING
        running = true
        scope.launch {
            try {
                if (!hasInternet()) {
                    // Only known here, and the row cannot wait for it: said on the screen, from the
                    // same place the check itself would have run.
                    withUIContext {
                        Injekt.get<Application>().toast(AYMR.strings.pref_cloudflare_check_no_internet)
                    }
                    return@launch
                }
                try {
                    // A press is him asking for every site to be asked, window or no window.
                    warmUp()
                } finally {
                    if (activeSolves.get() <= 0) hidePanel()
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "cloudflare: the check stopped" }
            } finally {
                running = false
            }
        }
        return CheckStart.STARTED
    }

    /**
     * The extensions are read from disk in the background when the app starts, so the list of their
     * sites can still be empty on the first call. Wait for both source managers to say they are
     * ready, then take the list; if it is still empty, look again a couple of times before giving up.
     */
    private suspend fun awaitTargets(): List<Target> {
        awaitSourcesReady()
        var targets = installedTargets()
        if (targets.isNotEmpty()) return targets
        withTimeoutOrNull(20_000) {
            while (targets.isEmpty()) {
                delay(1_000)
                targets = installedTargets()
            }
        }
        return targets
    }

    private suspend fun awaitSourcesReady() {
        val anime = runCatching { Injekt.get<AnimeSourceManager>() }.getOrNull()
        val manga = runCatching { Injekt.get<MangaSourceManager>() }.getOrNull()
        withTimeoutOrNull(30_000) {
            anime?.isInitialized?.first { it }
            manga?.isInitialized?.first { it }
        }
    }

    private fun installedTargets(): List<Target> {
        val fallbackUserAgent = defaultUserAgent()
        val targets = mutableListOf<Target>()

        fun add(name: String, baseUrl: String, userAgent: String?) {
            val url = baseUrl.toHttpUrlOrNull() ?: return
            targets += Target(
                name = name,
                url = url.toString(),
                host = url.host,
                userAgent = userAgent?.takeIf { it.isNotBlank() } ?: fallbackUserAgent,
            )
        }

        runCatching {
            Injekt.get<AnimeSourceManager>().getOnlineSources().forEach { source ->
                add(source.name, source.baseUrl, runCatching { source.headers["User-Agent"] }.getOrNull())
            }
        }
        runCatching {
            Injekt.get<MangaSourceManager>().getOnlineSources().forEach { source ->
                add(source.name, source.baseUrl, runCatching { source.headers["User-Agent"] }.getOrNull())
            }
        }
        // The bridge providers are what he watches through, and none of them is an AnimeHttpSource:
        // asking only the extension sources meant the sites this whole pass exists for were never
        // checked, never managed and never given the browser user agent.
        runCatching {
            Injekt.get<AnimeSourceManager>().getAll()
                .filterIsInstance<CloudStreamSource>()
                .forEach { source ->
                    source.siteUrl?.let { add(source.name, it, null) }
                }
        }
        return targets.distinctBy { it.host }
    }

    /** The sites the installed anime extensions live on, so a new one is managed the moment it exists. */
    private fun animeHostsOf(
        extensions: List<eu.kanade.tachiyomi.extension.anime.model.AnimeExtension.Installed>,
    ): Set<String> =
        extensions.flatMap { extension ->
            extension.sources.mapNotNull { source ->
                (source as? AnimeHttpSource)?.baseUrl?.toHttpUrlOrNull()?.host
                    ?: (source as? CloudStreamSource)?.siteUrl?.toHttpUrlOrNull()?.host
            }
        }.toSet()

    /** The sites of the bridge providers, which are sources the extension lists never name. */
    private fun bridgeHostsOf(
        sources: List<eu.kanade.tachiyomi.animesource.AnimeSource>,
    ): Set<String> =
        sources.mapNotNull { source ->
            (source as? CloudStreamSource)?.siteUrl?.toHttpUrlOrNull()?.host
        }.toSet()

    /** The same for the manga extensions: the pass looks after their sites too. */
    private fun mangaHostsOf(
        extensions: List<eu.kanade.tachiyomi.extension.manga.model.MangaExtension.Installed>,
    ): Set<String> =
        extensions.flatMap { extension ->
            extension.sources.mapNotNull { source ->
                (source as? HttpSource)?.baseUrl?.toHttpUrlOrNull()?.host
            }
        }.toSet()

    /** Null when the site could not be asked at all, so it is not remembered either way. */
    private fun needsChallenge(url: String, userAgent: String): Boolean? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()
        return try {
            probeClient.newCall(request).execute().use { response -> isChallenge(response) }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "cloudflare: $url could not be reached" }
            null
        }
    }

    private suspend fun solve(
        target: Target,
        timeoutMs: Long = SOLVE_TIMEOUT_MS,
        fromWalk: Boolean = false,
    ): Boolean = solverLock.withLock {
        if (resumed?.get() == null) {
            logcat { "cloudflare: ${target.host} waits, there is no screen to open a window on" }
            return@withLock false
        }
        val activity = awaitActivity(8_000)
        if (activity == null) {
            logcat(LogPriority.WARN) { "cloudflare: ${target.host} found no screen to open the window on" }
            return@withLock false
        }
        // The clearance is kept for the attempt. It used to be deleted before it: the probe that
        // decided the site was challenging is an OkHttp request with a different fingerprint, and it
        // refuses a clearance that is still good inside the window - so a launch where the probe was
        // refused wiped a working clearance, showed the panel, and the next launch did it again.
        val before = clearance(target.url)
        val userAgent = browserUserAgent(target.host) ?: target.userAgent

        activeSolves.incrementAndGet()
        val solved = try {
            withContext(Dispatchers.Main) {
                val window = panel ?: CloudflarePanel().also { panel = it }
                // Attached once, and asked once more: a window that failed to come up the first
                // time is given a second chance, and the attempt runs either way. Refusing here is
                // what made a challenge look like it had never been noticed at all.
                window.attach(activity)
                if (!window.isShown()) window.attach(activity)
                if (!window.isShown()) {
                    logcat(LogPriority.WARN) { "cloudflare: ${target.host} has no window to show" }
                }
                window.solve(target.url, userAgent, before, target.name, timeoutMs)
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "cloudflare: ${target.host} could not be opened" }
            false
        } finally {
            activeSolves.decrementAndGet()
        }

        if (solved) {
            managedHosts.add(target.host)
            failedAt.remove(target.host)
            // Read first, written to disk after: the page sets its clearance as the attempt finishes,
            // so a flush before the read left a cookie that only ever lived in memory - and the window
            // is destroyed right after this.
            val kept = saveClearance(target.url, userAgent)
            flushCookies()
            if (kept) {
                logcat { "cloudflare: ${target.host} passed" }
                record(target, Result.SOLVED)
            } else {
                // A clean page is not a solved site: nothing was kept, so nothing says the next request
                // will be answered without a check, and the site is not recorded as passed.
                logcat { "cloudflare: ${target.host} answered without a check and kept no clearance" }
                record(target, Result.UNKNOWN)
            }
        } else {
            // The attempt failed, so the clearance it presented really is spent: it goes now, and
            // the window opens as a stranger next time instead of presenting a refused cookie.
            if (hasClearance(target.url)) {
                removeClearance(target.url)
                forgetClearance(target.url)
            }
            // Only an attempt a request was waiting on holds the site back for a moment. A failed
            // attempt from the pass must not put that wall in front of the request that comes right
            // after it: his own open of the site was refused for ten seconds because the pass had just
            // failed on it.
            if (!fromWalk) failedAt[target.host] = now()
            logcat { "cloudflare: ${target.host} is left to the manual bypass" }
            record(target, Result.FAILED)
        }

        // The window stays up while another attempt is still using it: a check of every site runs
        // beside the request that brought the app here, and one of them finishing is no reason to
        // take the window away from the other.
        if (activeSolves.get() <= 0) hidePanel()
        solved
    }

    private suspend fun awaitActivity(timeoutMs: Long): Activity? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val current = resumed?.get()
            if (current != null && !current.isFinishing && !current.isDestroyed) return current
            delay(100)
        }
        return null
    }

    private suspend fun hidePanel() {
        withContext(Dispatchers.Main) { panel?.dismiss() }
    }

    private fun await(future: CompletableFuture<Boolean>): Boolean {
        return try {
            future.get(SOLVE_TIMEOUT_MS + 2_000, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * The host a stored line or a request belongs to.
     *
     * The window is the site's, not one address's: a clearance earned on the page he was reading is
     * the same site's as one earned on its base address, and a dead clearance is dead for the whole
     * host. Matching whole URLs missed the first case - a site solved while he used the app had no
     * base-address line, so the next pass asked it again - and kept the second alive.
     */
    private fun hostOf(url: String): String? = runCatching {
        url.toHttpUrlOrNull()?.host ?: java.net.URI(url).host
    }.getOrNull()

    private fun clearance(url: String): String? = runCatching {
        CookieManager.getInstance()
            .getCookie(url)
            ?.split(";")
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$CLEARANCE_COOKIE=") }
    }.getOrNull()

    private fun hasClearance(url: String) = clearance(url) != null

    /** Takes the site's own clearance out of the store, so a refused one is not presented again. */
    private fun removeClearance(url: String) {
        runCatching {
            val manager = CookieManager.getInstance()
            manager.setCookie(url, "$CLEARANCE_COOKIE=; Max-Age=0; Path=/")
            manager.flush()
        }
    }

    /** Drops the app's own copy of a clearance the site has refused. */
    private fun forgetClearance(url: String) {
        runCatching {
            val host = hostOf(url)
            val kept = features.cloudflareSavedClearance().get()
                .split('\n')
                .filter { line ->
                    line.isNotBlank() && (host == null || hostOf(line.substringBefore('\t')) != host)
                }
            features.cloudflareSavedClearance().set(kept.joinToString("\n"))
        }
    }

    /** Writes what the WebView collected to disk, so the clearance survives the process. */
    private fun flushCookies() {
        runCatching { CookieManager.getInstance().flush() }
    }

    /**
     * Keeps the clearance the app just earned in the app's own storage, because the cookie store can
     * hand it back as a session cookie that dies with the process. The value is kept byte for byte.
     */
    private fun saveClearance(url: String, userAgent: String): Boolean {
        // The site's own browser, so every later request to it presents the one that earned this:
        // the stored line and the requests that present it have to name the same agent.
        url.toHttpUrlOrNull()?.host?.let { hostAgents[it] = userAgent }
        val value = clearance(url)?.substringAfter("$CLEARANCE_COOKIE=") ?: return false
        return runCatching {
            // One line per site, not per address: a site cleared again later replaces its own line
            // rather than adding a second one, so the window is measured from the clearance that is
            // in force now and the hundred-line budget is per site instead of per page he read.
            val host = hostOf(url)
            val stored = features.cloudflareSavedClearance().get()
                .split('\n')
                .filter { line ->
                    line.isNotBlank() && (host == null || hostOf(line.substringBefore('\t')) != host)
                }
                .toMutableList()
            stored += "$url\t$value\t$userAgent\t${now()}"
            features.cloudflareSavedClearance().set(stored.takeLast(MAX_SAVED_CLEARANCES).joinToString("\n"))
        }.isSuccess
    }

    /**
     * The manual bypass just solved a site by hand. Its clearance is read out of the cookie store and
     * kept the same way, with the user agent that window presented.
     */
    fun saveManualClearance(url: HttpUrl, userAgent: String?) {
        runCatching {
            val agent = userAgent?.takeIf { it.isNotBlank() } ?: defaultUserAgent()
            flushCookies()
            managedHosts.add(url.host)
            saveClearance(url.toString(), agent)
            logcat { "cloudflare: ${url.host} passed by hand, clearance kept" }
        }
    }

    /** Puts the saved clearances back into the cookie store, with their user agent, before any use. */
    private fun restoreClearance() {
        val stored = features.cloudflareSavedClearance().get()
        if (stored.isBlank()) return
        try {
            val manager = CookieManager.getInstance()
            stored.split('\n').forEach { line ->
                val parts = line.split('\t')
                if (parts.size < 2) return@forEach
                val url = parts[0]
                val value = parts[1]
                url.toHttpUrlOrNull()?.host?.let { managedHosts.add(it) }
                // The browser the clearance was earned with: presenting another one is presenting a
                // stranger with someone else's cookie, and the site answers with a challenge.
                // The browser this line was earned with, and every line has its own: applying only
                // the first one gave every other site the first site's agent after a restart, and
                // its clearance was refused as a stranger's cookie. The agent kept in memory is the
                // one the last line names, which is the one a solve will present.
                val agent = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
                if (agent != null) {
                    url.toHttpUrlOrNull()?.host?.let { hostAgents[it] = agent }
                    cachedUserAgent = agent
                }
                if (url.startsWith("https://", ignoreCase = true)) {
                    // Written as a session cookie: the app puts it back on every start, so nothing
                    // here claims a lifetime the site did not give it. A clearance the site has
                    // stopped accepting is refused the next time the site is asked, and then solved.
                    manager.setCookie(
                        url,
                        "$CLEARANCE_COOKIE=$value; Path=/; Secure; SameSite=None",
                    )
                }
            }
            manager.flush()
        } catch (e: Exception) {
            // Said rather than swallowed: this is the one call the whole survival of a clearance
            // across a restart rests on, and it used to fail in silence.
            logcat(LogPriority.WARN, e) { "cloudflare: the saved clearances could not be put back" }
        }
    }

    /**
     * The browser the challenge is solved in, and the one fingerprint every request to a managed
     * site presents, so the site sees one browser and one session.
     */
    private fun browserUserAgent(host: String? = null): String? {
        host?.let { hostAgents[it] }?.let { return it }
        cachedUserAgent?.let { return it }
        val agent = (if (features.cloudflareRealBrowser().get()) realBrowserUserAgent() else webViewUserAgent())
            ?: return null
        cachedUserAgent = agent
        return agent
    }

    /**
     * A browser a site accepts. The WebView's own agent says `wv` and `Version/4.0`, and Cloudflare
     * reads that as an unsupported browser: the challenge fails with error 600010 and the page never
     * leaves «Verifying you are human». The app's own agent is the base; when it is not a Chromium
     * browser (the default is a desktop Firefox string, which a WebView cannot honestly claim) a real
     * mobile Chrome agent is built from the WebView's own Chrome version, so the fingerprint and the
     * engine agree.
     */
    private fun realBrowserUserAgent(): String? {
        val fallback = defaultUserAgent()
        if (fallback.isNotBlank() && isCleanBrowserAgent(fallback)) return fallback
        val version = webViewUserAgent()?.let { CHROME_VERSION.find(it)?.groupValues?.get(1) }
        if (version.isNullOrBlank()) return fallback.takeIf { it.isNotBlank() }
        return "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; K) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$version Mobile Safari/537.36"
    }

    private fun isCleanBrowserAgent(agent: String): Boolean {
        return CHROME_VERSION.containsMatchIn(agent) && !agent.contains("; wv") && !agent.contains("Version/4.0")
    }

    /** The one fingerprint the app presents to a site it solves, for the manual window too. */
    fun browserAgent(url: HttpUrl? = null): String? = browserUserAgent(url?.host)

    /** The WebView's own agent, for the manual window and for the switch that keeps it. */
    fun webViewUserAgent(): String? {
        return runCatching { WebSettings.getDefaultUserAgent(app) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun defaultUserAgent(): String {
        return runCatching { networkPreferences.defaultUserAgent().get().trim() }.getOrDefault("")
    }

    private fun hasInternet(): Boolean {
        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return true
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun now() = System.currentTimeMillis()
}
