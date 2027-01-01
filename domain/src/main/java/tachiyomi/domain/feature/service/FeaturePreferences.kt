package tachiyomi.domain.feature.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * The on/off switch of every feature this build adds, each one read where that feature lives.
 * Every switch starts on, so the app behaves the same until someone turns something off.
 */
class FeaturePreferences(
    private val preferenceStore: PreferenceStore,
) {
    /** The cast button in the player. A running cast keeps its bar so it can always be stopped. */
    fun cast() = preferenceStore.getBoolean("pref_feature_cast", true)

    /**
     * Carrying the subtitle to the TV by burning it into a copy of the episode. Off by default: it is
     * a full re-encode of the picture, so it is a cast of its own and not the way every cast runs.
     */
    fun castSubtitles() = preferenceStore.getBoolean("pref_feature_cast_subtitles", false)

    /**
     * The two numbers that decide how fast downloads run - connections per download and downloads at
     * once - shown at the top of the downloads page, where they are read.
     */
    fun downloadTuningRow() = preferenceStore.getBoolean("pref_feature_download_tuning_row", true)

    /**
     * The «Aniyomi videos» folder as one series in the library. Off stops the app making that entry;
     * the videos already in the folder are left where they are.
     */
    fun animeVideosFolder() = preferenceStore.getBoolean("pref_feature_anime_videos_folder", true)

    /**
     * Set when he removes the «Aniyomi videos» entry from the library. The entry is made on the
     * first launch, and putting it back after he removed it is not the app's decision to make: a
     * removed entry stays removed until he turns the folder off and on again.
     */
    fun animeVideosLibraryRemoved() =
        preferenceStore.getBoolean("pref_feature_anime_videos_library_removed", false)

    /** Downloading from a pasted or shared link. Local files and downloads are untouched. */
    fun socialDownloads() = preferenceStore.getBoolean("pref_feature_social_downloads", true)

    /** The season counter card on a series page. */
    fun seasonCard() = preferenceStore.getBoolean("pref_feature_season_card", true)

    /** The continue watching bar on a series page. */
    fun continueWatching() = preferenceStore.getBoolean("pref_feature_continue_watching", true)

    /** The thin progress line under an episode that was started. */
    fun episodeProgress() = preferenceStore.getBoolean("pref_feature_episode_progress", true)

    /** The episode list drawn as a grid of cards instead of one full-width row per episode. */
    fun episodeGrid() = preferenceStore.getBoolean("pref_feature_episode_grid", true)

    /** The picture beside an episode, taken from the episode itself. */
    fun episodeFrames() = preferenceStore.getBoolean("pref_feature_episode_frames", true)

    /** The seasons and parts of a series, read from AniList and MyAnimeList instead of TMDB. */
    fun trackerParts() = preferenceStore.getBoolean("pref_feature_tracker_parts", true)

    /** Tapping an episode opens the servers and qualities sheet instead of playing at once. */
    fun serversSheet() = preferenceStore.getBoolean("pref_feature_servers_sheet", false)

    /** The episode size next to each server in the player's quality sheet. */
    fun sizes() = preferenceStore.getBoolean("pref_feature_sizes", true)

    /** Volume, brightness, seek and double tap gestures in the player. Tapping still shows the controls. */
    fun gestures() = preferenceStore.getBoolean("pref_feature_gestures", true)

    /**
     * Taking the sound of a cast down on this phone for a stream that comes as one file, by making
     * a copy of it with the level already in it. Off leaves that stream at the set's own volume.
     */
    fun castGainProgressive() = preferenceStore.getBoolean("pref_feature_cast_gain_progressive", true)

    /**
     * Whether the cast bar was left open. It is the state he left it in, not a state the app picks:
     * a bar he opened stays open on the next series, and one he closed stays closed.
     */
    fun castBarExpanded() = preferenceStore.getBoolean("pref_feature_cast_bar_expanded", false)

    /**
     * Dragging the subtitle cover bar to a new place. Off leaves the bar exactly where it is, and
     * hands the taps in its area back to the video underneath.
     */
    fun subtitleCoverBarMovable() = preferenceStore.getBoolean("pref_feature_subtitle_cover_bar_movable", true)

    /** The automatic Cloudflare bypass. The manual WebView bypass stays as it is either way. */
    fun cloudflareBypass() = preferenceStore.getBoolean("pref_feature_cloudflare_bypass", true)

    /** Ask each installed extension's site for its page when the app opens. */
    fun cloudflareOnAppOpen() = preferenceStore.getBoolean("pref_feature_cloudflare_on_open", true)

    /**
     * The sites the bypass leaves alone, by host. Empty by default, so every extension is covered,
     * including one installed later.
     */
    fun cloudflareExcludedHosts() =
        preferenceStore.getStringSet("pref_feature_cloudflare_excluded_hosts", emptySet())

    /**
     * The sites that answered normally at some point. Nothing reads this list any more: the pass on
     * app open asks every site except one whose attempt just failed or that could not be reached at
     * all, and «check now» asks every site. Kept for the record only, so an old list is not silently
     * rewritten.
     */
    fun cloudflareKnownSites() =
        preferenceStore.getStringSet("pref_feature_cloudflare_known", emptySet())

    /**
     * Clearance cookies the bypass earned, so they survive the app being closed: one line per site,
     * "url<TAB>value<TAB>userAgent<TAB>when it was kept". The value is stored as the site gave it and
     * is put back on the next start, under the host of the line that carries it. A clearance the site
     * no longer accepts is refused the next time that site is asked, and solved then: nothing here
     * decides that a saved clearance is still good.
     */
    fun cloudflareSavedClearance() =
        preferenceStore.getString("pref_feature_cloudflare_clearance", "")

    /**
     * Present a browser a site accepts instead of the WebView's own user agent. The WebView agent
     * says `wv` and `Version/4.0`, which Cloudflare reads as an unsupported browser and answers with
     * a challenge that fails with error 600010.
     */
    fun cloudflareRealBrowser() = preferenceStore.getBoolean("pref_feature_cloudflare_real_browser", true)

    /** Tap the challenge box for him when it is drawn: one tap every few seconds, no more. */
    fun cloudflareAutoTap() = preferenceStore.getBoolean("pref_feature_cloudflare_auto_tap", true)

    /**
     * Open the site's main page first, then the page the app asked for. On by default: a site can
     * want its main page before it lets the page the app asked for through. A reload while a
     * challenge is running is what makes Turnstile fail, so it only runs when no challenge was seen.
     */
    fun cloudflareMainPageFirst() =
        preferenceStore.getBoolean("pref_feature_cloudflare_main_page_first", true)

    /**
     * Play an episode that is being downloaded from the part already on the phone, and follow the
     * download as it grows, instead of streaming it from the site.
     */
    fun downloadWhileWatching() = preferenceStore.getBoolean("pref_feature_download_while_watching", true)

    /**
     * Play an HLS episode that is being downloaded from the segments already on the phone, and
     * follow the download as it grows, instead of streaming it from the site.
     */
    fun hybridHls() = preferenceStore.getBoolean("pref_feature_hybrid_hls", true)

    /** The switch of one site in the per-site list: on means the bypass runs there. */
    fun cloudflareSite(host: String): Preference<Boolean> =
        CloudflareSitePreference(cloudflareExcludedHosts(), host)
}

/** One site's switch, stored as the host being in or out of the excluded set. */
private class CloudflareSitePreference(
    private val excluded: Preference<Set<String>>,
    private val host: String,
) : Preference<Boolean> {

    override fun key(): String = "pref_feature_cloudflare_site_$host"

    override fun get(): Boolean = host !in excluded.get()

    override fun set(value: Boolean) {
        val current = excluded.get()
        excluded.set(if (value) current - host else current + host)
    }

    override fun isSet(): Boolean = true

    override fun delete() {
        excluded.set(excluded.get() - host)
    }

    override fun defaultValue(): Boolean = true

    override fun changes(): Flow<Boolean> = excluded.changes().map { host !in it }

    override fun stateIn(scope: CoroutineScope): StateFlow<Boolean> =
        changes().stateIn(scope, SharingStarted.Eagerly, get())
}
