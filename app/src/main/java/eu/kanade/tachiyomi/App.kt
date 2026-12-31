package eu.kanade.tachiyomi

import android.annotation.SuppressLint
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Looper
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.util.DebugLogger
import dev.mihon.injekt.patchInjekt
import eu.kanade.domain.DomainModule
import eu.kanade.domain.SYDomainModule
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.entries.anime.interactor.EnsureAnimeVideosLibrary
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.domain.ui.model.setAppCompatDelegateThemeMode
import eu.kanade.tachiyomi.crash.CrashActivity
import eu.kanade.tachiyomi.crash.GlobalExceptionHandler
import eu.kanade.tachiyomi.data.cloudflare.CloudflareBypass
import eu.kanade.tachiyomi.data.library.LibraryUpdateScheduler
import eu.kanade.tachiyomi.data.coil.AnimeCoverKeyer
import eu.kanade.tachiyomi.data.coil.AnimeImageFetcher
import eu.kanade.tachiyomi.data.coil.AnimeKeyer
import eu.kanade.tachiyomi.data.coil.BufferedSourceFetcher
import eu.kanade.tachiyomi.data.coil.MangaCoverFetcher
import eu.kanade.tachiyomi.data.coil.MangaCoverKeyer
import eu.kanade.tachiyomi.data.coil.MangaKeyer
import eu.kanade.tachiyomi.data.coil.TachiyomiImageDecoder
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.di.AppModule
import eu.kanade.tachiyomi.di.PreferenceModule
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.ui.base.delegate.SecureActivityDelegate
import eu.kanade.tachiyomi.ui.player.cast.CastController
import eu.kanade.tachiyomi.ui.player.cast.CastNotificationService
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.GLUtil
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import logcat.AndroidLogcatLogger
import logcat.LogPriority
import logcat.LogcatLogger
import mihon.core.migration.Migrator
import mihon.core.migration.migrations.migrations
import org.conscrypt.Conscrypt
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.i18n.MR
import tachiyomi.presentation.widget.entries.anime.AnimeWidgetManager
import tachiyomi.presentation.widget.entries.manga.MangaWidgetManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.security.Security

class App : Application(), DefaultLifecycleObserver, SingletonImageLoader.Factory {

    private val basePreferences: BasePreferences by injectLazy()
    private val networkPreferences: NetworkPreferences by injectLazy()

    private val disableIncognitoReceiver = DisableIncognitoReceiver()

    @SuppressLint("LaunchActivityFromNotification")
    override fun onCreate() {
        super<Application>.onCreate()
        patchInjekt()

        GlobalExceptionHandler.initialize(applicationContext, CrashActivity::class.java)

        // TLS 1.3 support for Android < 10. Conscrypt carries native code, and a device whose ABI
        // cannot load it would otherwise die here, before the first frame: the app starts without
        // TLS 1.3 instead, which is a missing feature and not a dead app.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runCatching { Security.insertProviderAt(Conscrypt.newProvider(), 1) }
                .onFailure { logcat(LogPriority.WARN, it) { "Could not install Conscrypt" } }
        }

        // Avoid potential crashes
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val process = getProcessName()
            if (packageName != process) {
                // A device with no usable WebView provider, or one whose WebView is already
                // initialised, throws here - and this runs before the first frame, so the app died at
                // startup on hardware where the browser subsystem is broken. The suffix only keeps
                // processes apart, so failing to set it costs a shared directory and nothing else.
                runCatching { WebView.setDataDirectorySuffix(process) }
                    .onFailure { logcat(LogPriority.WARN, it) { "Could not set the WebView data directory" } }
            }
        }

        Injekt.importModule(PreferenceModule(this))
        Injekt.importModule(AppModule(this))
        Injekt.importModule(DomainModule())
        // SY -->
        Injekt.importModule(SYDomainModule())
        // SY <--

        // The automatic Cloudflare bypass. It reads its own feature switch and stays idle when it is off.
        CloudflareBypass.init(this)

        // An update that is already due runs now, and the alarm that carries it through Doze is
        // armed again: the periodic work alone is what a manufacturer's battery manager suspends.
        LibraryUpdateScheduler.onStart(this)

        setupNotificationChannels()

        ProcessLifecycleOwner.get().lifecycle.addObserver(this)

        val scope = ProcessLifecycleOwner.get().lifecycleScope

        // A new update interval has to reach the alarm as well as the periodic work.
        LibraryUpdateScheduler.watchInterval(scope, this)

        // Show notification to disable Incognito Mode when it's enabled
        basePreferences.incognitoMode().changes()
            .onEach { enabled ->
                if (enabled) {
                    disableIncognitoReceiver.register()
                    notify(
                        Notifications.ID_INCOGNITO_MODE,
                        Notifications.CHANNEL_INCOGNITO_MODE,
                    ) {
                        setContentTitle(stringResource(MR.strings.pref_incognito_mode))
                        setContentText(stringResource(MR.strings.notification_incognito_text))
                        setSmallIcon(R.drawable.ic_glasses_24dp)
                        setOngoing(true)

                        val pendingIntent = PendingIntent.getBroadcast(
                            this@App,
                            0,
                            Intent(ACTION_DISABLE_INCOGNITO_MODE),
                            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        setContentIntent(pendingIntent)
                    }
                } else {
                    disableIncognitoReceiver.unregister()
                    cancelNotification(Notifications.ID_INCOGNITO_MODE)
                }
            }
            .launchIn(ProcessLifecycleOwner.get().lifecycleScope)

        basePreferences.hardwareBitmapThreshold().let { preference ->
            if (!preference.isSet()) preference.set(GLUtil.DEVICE_TEXTURE_LIMIT)
        }

        basePreferences.hardwareBitmapThreshold().changes()
            .onEach { ImageUtil.hardwareBitmapThreshold = it }
            .launchIn(scope)

        setAppCompatDelegateThemeMode(Injekt.get<UiPreferences>().themeMode().get())

        // Updates widget update
        with(MangaWidgetManager(Injekt.get(), Injekt.get())) {
            init(ProcessLifecycleOwner.get().lifecycleScope)
        }

        with(AnimeWidgetManager(Injekt.get(), Injekt.get())) {
            init(ProcessLifecycleOwner.get().lifecycleScope)
        }

        if (!LogcatLogger.isInstalled && networkPreferences.verboseLogging().get()) {
            LogcatLogger.install(AndroidLogcatLogger(LogPriority.VERBOSE))
        }

        initializeMigrator()

        // Keep the «Aniyomi videos» category in the library, even after it was removed there.
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            Injekt.get<EnsureAnimeVideosLibrary>().await()
        }

        // The documented way back from «removed» is turning the folder off and on again, so turning
        // it off is where the removal is forgotten - the flag was written in one place and never
        // cleared, so the entry could never come back and every video downloaded afterwards stayed
        // invisible as a series. Turning it on puts the entry back without waiting for a restart.
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            val features = Injekt.get<FeaturePreferences>()
            features.animeVideosFolder().changes().collect { enabled ->
                if (!enabled) {
                    features.animeVideosLibraryRemoved().set(false)
                } else {
                    Injekt.get<EnsureAnimeVideosLibrary>().await()
                }
            }
        }

        // One cast session for the whole app, so the bar and the TV progress outlive the player.
        CastController.init(this)

        // An episode watched to its end is queued for deletion at that moment, and the queue is
        // carried across a process death on purpose - but the only thing that used to empty it was a
        // player closing. An episode finished through a cast whose process was then killed, or any
        // queued file left behind by a crash, waited for a screen that never came. Nothing is playing
        // at start-up, so no file in that queue can be one being read, and this is the one moment the
        // whole queue can go safely.
        //
        // Two limits worth knowing rather than assuming: on a cold start the extension sources may not
        // be loaded yet, and the manager skips a series whose source it cannot find, leaving that entry
        // in the queue for the next start; and this is an assumption about what else is running, not a
        // guard - an app started straight into the player from an external intent begins loading while
        // this is still going. The queue is safe either way: it only ever holds episodes already marked
        // watched, and unlinking a file does not break a reader that already holds it open.
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            runCatching { Injekt.get<AnimeDownloadManager>().deletePendingEpisodes() }
                .onFailure { logcat(LogPriority.ERROR, it) { "Could not empty the pending deletions" } }
        }
    }

    private fun initializeMigrator() {
        val preferenceStore = Injekt.get<PreferenceStore>()
        val preference = preferenceStore.getInt(Preference.appStateKey("last_version_code"), 0)
        logcat { "Migration from ${preference.get()} to ${BuildConfig.VERSION_CODE}" }
        Migrator.initialize(
            old = preference.get(),
            new = BuildConfig.VERSION_CODE,
            migrations = migrations,
            onMigrationComplete = {
                logcat { "Updating last version to ${BuildConfig.VERSION_CODE}" }
                preference.set(BuildConfig.VERSION_CODE)
            },
        )
    }

    override fun newImageLoader(context: Context): ImageLoader {
        return ImageLoader.Builder(this).apply {
            val callFactoryLazy = lazy { Injekt.get<NetworkHelper>().client }
            components {
                // NetworkFetcher.Factory
                add(OkHttpNetworkFetcherFactory(callFactoryLazy::value))
                // Decoder.Factory
                add(TachiyomiImageDecoder.Factory())
                // Fetcher.Factory
                add(BufferedSourceFetcher.Factory())
                add(MangaCoverFetcher.MangaFactory(callFactoryLazy))
                add(MangaCoverFetcher.MangaCoverFactory(callFactoryLazy))
                add(AnimeImageFetcher.AnimeFactory(callFactoryLazy))
                add(AnimeImageFetcher.AnimeCoverFactory(callFactoryLazy))
                // Keyer
                add(AnimeKeyer())
                add(MangaKeyer())
                add(AnimeCoverKeyer())
                add(MangaCoverKeyer())
            }

            crossfade((300 * this@App.animatorDurationScale).toInt())
            allowRgb565(DeviceUtil.isLowRamDevice(this@App))
            if (networkPreferences.verboseLogging().get()) logger(DebugLogger())

            // Coil spawns a new thread for every image load by default
            fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(8))
            decoderCoroutineContext(Dispatchers.IO.limitedParallelism(3))
        }
            .build()
    }

    override fun onStart(owner: LifecycleOwner) {
        SecureActivityDelegate.onApplicationStart()
        CloudflareBypass.onAppForeground()
        // A cast that is still running when the app comes back gets its card back: the card is the
        // only way to stop it from the phone, and it belongs to the session, not to the screen that
        // started it. This is done here rather than in onCreate for a reason: a foreground service
        // may only be started while the app is in the foreground. A process the system starts for a
        // background job runs onCreate in the background, where the service was refused the
        // foreground - which is the app going down with a
        // ForegroundServiceDidNotStartInTimeException instead of a card coming back.
        if (CastController.isConnected) {
            CastNotificationService.start(this)
        } else {
            // A cast that was running when the process died has nothing left to restore: the stream
            // came from here. It is said once, with the way back to the episode, instead of the app
            // opening as if nothing had been cast at all.
            Injekt.get<eu.kanade.tachiyomi.ui.player.cast.CastRecord>().last()?.let { last ->
                CastNotificationService.showStopped(this, last)
                Injekt.get<eu.kanade.tachiyomi.ui.player.cast.CastRecord>().clear()
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        SecureActivityDelegate.onApplicationStopped()
        CloudflareBypass.onAppBackground()
    }

    /** The call depth the Chromium answer below was computed at, and what it was. */
    @Volatile
    private var chromiumDepth = -1

    @Volatile
    private var chromiumAnswer = false

    override fun getPackageName(): String {
        try {
            // Override the value passed as X-Requested-With in WebView requests. The framework asks
            // this often, and walking the whole stack for every call was the cost: Chromium asks
            // from one fixed depth, so the answer is remembered per depth and the scan is skipped
            // for the calls that come back at the same one.
            val stackTrace = Looper.getMainLooper().thread.stackTrace
            val depth = stackTrace.size
            if (depth == chromiumDepth) {
                return if (chromiumAnswer) {
                    WebViewUtil.spoofedPackageName(
                        applicationContext,
                    )
                } else {
                    super.getPackageName()
                }
            }

            val isChromiumCall = stackTrace.any { trace ->
                trace.className.equals("org.chromium.base.BuildInfo", ignoreCase = true) &&
                    setOf("getAll", "getPackageName", "<init>").any { trace.methodName.equals(it, ignoreCase = true) }
            }
            chromiumDepth = depth
            chromiumAnswer = isChromiumCall

            if (isChromiumCall) return WebViewUtil.spoofedPackageName(applicationContext)
        } catch (_: Exception) {
        }

        return super.getPackageName()
    }

    private fun setupNotificationChannels() {
        try {
            Notifications.createChannels(this)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to modify notification channels" }
        }
    }

    private inner class DisableIncognitoReceiver : BroadcastReceiver() {
        private var registered = false

        override fun onReceive(context: Context, intent: Intent) {
            basePreferences.incognitoMode().set(false)
        }

        fun register() {
            if (!registered) {
                ContextCompat.registerReceiver(
                    this@App,
                    this,
                    IntentFilter(ACTION_DISABLE_INCOGNITO_MODE),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                registered = true
            }
        }

        fun unregister() {
            if (registered) {
                unregisterReceiver(this)
                registered = false
            }
        }
    }
}

private const val ACTION_DISABLE_INCOGNITO_MODE = "tachi.action.DISABLE_INCOGNITO_MODE"
