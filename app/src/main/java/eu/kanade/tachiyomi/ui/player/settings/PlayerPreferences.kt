package eu.kanade.tachiyomi.ui.player.settings

import eu.kanade.tachiyomi.ui.player.PlayerAction
import eu.kanade.tachiyomi.ui.player.PlayerOrientation
import eu.kanade.tachiyomi.ui.player.DecoderMode
import eu.kanade.tachiyomi.ui.player.VideoAspect
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum

class PlayerPreferences(
    private val preferenceStore: PreferenceStore,
) {
    fun preserveWatchingPosition() = preferenceStore.getBoolean(
        "pref_preserve_watching_position",
        false,
    )

    /** Whether «كمّل المشاهدة» on the library is open. The state he left it in is the state kept. */
    fun continueWatchingExpanded() = preferenceStore.getBoolean("pref_continue_watching_expanded", true)

    /**
     * The old list of episode ids he took out of the continue-watching row.
     *
     * Dismissal is per series and carries the history time it was made at, which is
     * [continueWatchingDismissed]. This one is kept only so it can be cleared: it keyed the row on
     * one episode, and the row moved to the next episode the moment that one counted as finished,
     * so the series came back on its own. Nothing reads it any more.
     */
    fun continueWatchingHidden() = preferenceStore.getStringSet("pref_continue_watching_hidden", emptySet())

    /**
     * The series he took out of the continue-watching row, each with the history time it had when he
     * took it out: «animeId:seenAt» entries.
     *
     * The row skips a series until its newest history line is newer than the time written here, so
     * the dismissal survives the app being restarted and survives the episode it was made on being
     * finished - and the series comes back by itself the moment he plays something from it again.
     * The history itself is never touched.
     */
    fun continueWatchingDismissed() =
        preferenceStore.getStringSet("pref_continue_watching_dismissed", emptySet())

    /**
     * The speed kept for one series, or 0 when that series has none of its own. A speed set while
     * watching one series stays with it and never becomes the speed every other series starts at.
     */
    fun seriesSpeed(animeId: Long) = preferenceStore.getFloat("pref_player_speed_series_$animeId", 0f)

    /**
     * The actions he keeps on the player's screen, by name.
     *
     * The default is the strip as it was before he could arrange it, so the update moves nothing
     * until he pins or hides something himself. Pinning and hiding write the same set: one press adds
     * a name, the next takes it out.
     */
    fun pinnedPlayerActions() = preferenceStore.getStringSet(
        "pref_player_pinned_actions",
        PlayerAction.DEFAULT_PINNED.map { it.name }.toSet(),
    )

    fun progressPreference() = preferenceStore.getFloat("pref_progress_preference", 0.85F)

    /**
     * Which decoder the Media3 engine asks for: whatever the phone offers, hardware only, or
     * software only.
     *
     * A phone's hardware decoder is faster and lighter, and on some devices it is also where a
     * washed-out or broken picture comes from - a profile it claims and does not really support.
     * Software decoding is slower and always draws the frame the stream describes, so it is the
     * switch that answers "the picture looks wrong on this episode". Automatic is the default: the
     * engine picks, with the decoder fallback on, which is how it already behaved.
     */
    fun decoderMode() = preferenceStore.getEnum("pref_player_decoder_mode", DecoderMode.Automatic)

    /**
     * The watched mark kept for one series, or null when it follows the app-wide one.
     *
     * A mark set on the seek bar belongs to the series he set it on: one series can be counted as
     * seen earlier than another, and the app-wide value is what a series without one uses.
     */
    /**
     * The mark this series counts as watched at: its own when it has one, the app-wide one after.
     *
     * One question, asked everywhere a watched decision is made - the player, the library's
     * continue-watching rows, the cast and the next-unseen search - so a series set to 50% does not
     * sit in two different states on two screens.
     */
    fun watchedFraction(animeId: Long?): Float =
        animeId?.let { seriesProgress(it) } ?: progressPreference().get()

    /**
     * The mark this series counts as watched at, or null when it follows the app-wide one.
     *
     * The range includes the very end: 100% is one of the app's own choices, so a series set to it is
     * a real choice and not a value to be discarded.
     */
    fun seriesProgress(animeId: Long): Float? =
        preferenceStore.getFloat("pref_series_progress_$animeId", -1f).get().takeIf { it in 0.01f..1f }

    /** The same value as a flow, so a screen that is alive when he sets it follows the change. */
    fun seriesProgressChanges(animeId: Long): kotlinx.coroutines.flow.Flow<Float> =
        preferenceStore.getFloat("pref_series_progress_$animeId", -1f).changes()

    fun setSeriesProgress(animeId: Long, fraction: Float?) =
        preferenceStore.getFloat("pref_series_progress_$animeId", -1f).set(fraction ?: -1f)
    fun defaultPlayerOrientationType() = preferenceStore.getEnum(
        "pref_default_player_orientation_type_key",
        PlayerOrientation.SensorLandscape,
    )

    /**
     * Which playback engine renders video.
     *
     * Media3 (ExoPlayer) is the default. libmpv stays selectable for the few settings that only it
     * provides, and its own controls are hidden while Media3 is active.
     */
    fun playerEngine() = preferenceStore.getEnum(
        "pref_player_engine",
        PlayerEngineType.MEDIA3,
    )

    // Controls

    fun allowGestures() = preferenceStore.getBoolean("pref_allow_gestures_in_panels", false)
    fun showLoadingCircle() = preferenceStore.getBoolean("pref_show_loading", true)

    /**
     * How many minutes of the episode the player keeps loaded ahead of the playhead, and keeps on
     * the phone so the same episode starts from what was already loaded.
     */
    fun preBufferMinutes() = preferenceStore.getInt("pref_player_pre_buffer_minutes", 4)
    fun showCurrentChapter() = preferenceStore.getBoolean("pref_show_current_chapter", true)
    fun rememberPlayerBrightness() = preferenceStore.getBoolean("pref_remember_brightness", true)
    fun playerBrightnessValue() = preferenceStore.getFloat("player_brightness_value", -1.0F)
    fun rememberPlayerVolume() = preferenceStore.getBoolean("pref_remember_volume", true)
    fun playerVolumeValue() = preferenceStore.getFloat("player_volume_value", -1.0F)

    // Hoster

    fun showFailedHosters() = preferenceStore.getBoolean("pref_show_failed_hosters", false)
    fun showEmptyHosters() = preferenceStore.getBoolean("pref_show_empty_hosters", false)

    /**
     * The order he put the servers in, and the order he put the qualities in, one name per line and
     * one order per network: [network] is [OrderNetwork.WIFI] or [OrderNetwork.MOBILE]. Empty means
     * nothing has been moved on that network yet and the source's own order stands. A name the list
     * no longer has is ignored, and a name it gained since goes after the ones he ordered.
     */

    /**
     * The server and the quality that last played for a series, as two names and not as indices.
     *
     * Indices move when he rearranges the order, and a name is what the sheet shows him, so the pair
     * is kept as two names with a unit separator between them. Empty means nothing has played yet.
     */
    fun lastPlayedVideo(animeId: Long) =
        preferenceStore.getString("pref_last_played_video_$animeId", "")

    fun serverOrder(network: String) = preferenceStore.getString("pref_player_server_order_$network", "")
    fun qualityOrder(network: String) = preferenceStore.getString("pref_player_quality_order_$network", "")

    /**
     * This site's own order. Servers differ from one extension to the next, so each site keeps its
     * own; the per-network key above is the one every site used before orders had a site, and a site
     * with no order of its own reads it, so nothing he already arranged is lost.
     */
    fun serverOrderAt(network: String, sourceId: Long?) =
        preferenceStore.getString("pref_player_server_order_${network}_${sourceId ?: 0L}", "")

    /** This site's own quality order, used only when he keeps qualities to this extension. */
    fun qualityOrderAt(network: String, sourceId: Long?) =
        preferenceStore.getString("pref_player_quality_order_${network}_${sourceId ?: 0L}", "")

    /**
     * Whether this site keeps its own quality order. Qualities are the same in every extension, so
     * the order he sets is for all of them unless he says otherwise here.
     */
    fun qualityOrderLocal(sourceId: Long?) =
        preferenceStore.getBoolean("pref_player_quality_order_local_${sourceId ?: 0L}", false)

    /** The server order in force for a site: its own, or the per-network one when it has none. */
    fun serverOrderInForce(network: String, sourceId: Long?): String =
        serverOrderAt(network, sourceId).get().ifEmpty { serverOrder(network).get() }

    /**
     * The quality order in force for a site: the shared one unless he saved this site's arrangement
     * for this extension only. The flag is what decides - reading the site key whenever it happens to
     * hold something kept playing an old arrangement after he saved one for all extensions.
     */
    fun qualityOrderInForce(network: String, sourceId: Long?): String =
        if (qualityOrderLocal(sourceId).get()) {
            qualityOrderAt(network, sourceId).get().ifEmpty { qualityOrder(network).get() }
        } else {
            qualityOrder(network).get()
        }

    /**
     * Which servers and qualities are hidden, one rule per line, at the level it was decided at.
     * [Visibility] reads and writes these.
     */
    fun visibilityRules() = preferenceStore.getStringSet("pref_player_visibility_rules", emptySet())

    /** The last network an order was written on, so a phone with no connection still has one. */
    fun lastOrderNetwork() = preferenceStore.getString("pref_player_order_last_network", OrderNetwork.WIFI)

    // Display

    fun playerFullscreen() = preferenceStore.getBoolean("player_fullscreen", true)
    fun hideControls() = preferenceStore.getBoolean("player_hide_controls", false)
    fun displayVolPer() = preferenceStore.getBoolean("pref_display_vol_as_per", true)
    fun showSystemStatusBar() = preferenceStore.getBoolean("pref_show_system_status_bar", false)
    fun reduceMotion() = preferenceStore.getBoolean("pref_reduce_motion", false)
    fun playerTimeToDisappear() = preferenceStore.getInt("pref_player_time_to_disappear", 4000)
    fun panelOpacity() = preferenceStore.getInt("pref_panel_opacity", 60)

    // Skip intro button

    fun enableSkipIntro() = preferenceStore.getBoolean("pref_enable_skip_intro", true)
    fun autoSkipIntro() = preferenceStore.getBoolean("pref_enable_auto_skip_ani_skip", false)
    fun enableNetflixStyleIntroSkip() = preferenceStore.getBoolean(
        "pref_enable_netflixStyle_aniskip",
        false,
    )
    fun waitingTimeIntroSkip() = preferenceStore.getInt("pref_waiting_time_aniskip", 5)
    fun aniSkipEnabled() = preferenceStore.getBoolean("pref_enable_ani_skip", false)
    fun disableAniSkipOnChapters() = preferenceStore.getBoolean("pref_disabled_ani_skip_chapters", true)

    // PiP

    fun enablePip() = preferenceStore.getBoolean("pref_enable_pip", true)
    fun pipEpisodeToasts() = preferenceStore.getBoolean("pref_pip_episode_toasts", true)
    fun pipOnExit() = preferenceStore.getBoolean("pref_pip_on_exit", false)
    fun pipReplaceWithPrevious() = preferenceStore.getBoolean("pip_replace_with_previous", false)

    // External player

    fun alwaysUseExternalPlayer() = preferenceStore.getBoolean(
        "pref_always_use_external_player",
        false,
    )
    fun externalPlayerPreference() = preferenceStore.getString("external_player_preference", "")

    // Non-preferences

    fun playerSpeed() = preferenceStore.getFloat("pref_player_speed", 1f)
    fun speedPresets() = preferenceStore.getStringSet(
        "default_speed_presets",
        setOf("0.25", "0.5", "0.75", "1.0", "1.25", "1.5", "1.75", "2.0", "2.5", "3.0", "3.5", "4.0"),
    )
    fun invertDuration() = preferenceStore.getBoolean("invert_duration", false)

    /**
     * The app-wide display mode for one orientation.
     *
     * Portrait and landscape keep their own mode, so one picked with the phone held one way does not
     * decide how the picture looks held the other way. Nothing picked in this orientation yet means
     * the other orientation's mode is still the last thing in force, and the built-in mode after it.
     */
    fun aspectState(landscape: Boolean): VideoAspect {
        migrateAspectToOrientations()
        storedAspect(landscape)?.let { return it }
        // Stretching the picture to the screen is the mode he wants without choosing it every time.
        // A series with a mode of its own never reaches this: the series is read first, so the
        // automatic mode cannot override a choice he made for one series.
        return storedAspect(!landscape) ?: VideoAspect.Stretch
    }

    fun setAspectState(landscape: Boolean, aspect: VideoAspect) =
        preferenceStore.getString(aspectKey(landscape), "").set(aspect.name)

    private fun storedAspect(landscape: Boolean): VideoAspect? =
        preferenceStore.getString(aspectKey(landscape), "").get()
            .takeIf { it.isNotEmpty() }
            ?.let { stored -> VideoAspect.entries.firstOrNull { it.name == stored } }

    /**
     * The display mode kept for one series in one orientation, or null when that series follows the
     * app-wide mode, which is what a single tap on the button leaves it at. Clearing one orientation
     * leaves the other one alone.
     */
    fun seriesAspect(animeId: Long, landscape: Boolean): VideoAspect? {
        migrateAspectToOrientations()
        return storedSeriesAspect(animeId, landscape)
    }

    private fun storedSeriesAspect(animeId: Long, landscape: Boolean): VideoAspect? =
        preferenceStore.getString(seriesAspectKey(animeId, landscape), "").get()
            .takeIf { it.isNotEmpty() }
            ?.let { stored -> VideoAspect.entries.firstOrNull { it.name == stored } }

    fun setSeriesAspect(animeId: Long, landscape: Boolean, aspect: VideoAspect?) =
        preferenceStore.getString(seriesAspectKey(animeId, landscape), "").set(aspect?.name ?: "")

    /**
     * Puts this series back on the app-wide mode, in both orientations and in the key from before the
     * split.
     *
     * Clearing one orientation was the only way out the UI offered, and it cleared the one he was
     * holding: a series set in portrait kept that override after he cleared it in landscape, with no
     * way left to reach it. The pre-split key goes with them, because it is another copy of the same
     * override - a migration that runs again would put the mode straight back.
     */
    fun clearSeriesAspect(animeId: Long) {
        setSeriesAspect(animeId, true, null)
        setSeriesAspect(animeId, false, null)
        preferenceStore.getString("$LEGACY_SERIES_ASPECT_PREFIX$animeId", "").set("")
    }

    private fun aspectKey(landscape: Boolean) =
        "pref_player_aspect_state_" + if (landscape) LANDSCAPE else PORTRAIT

    private fun seriesAspectKey(animeId: Long, landscape: Boolean) =
        "${LEGACY_SERIES_ASPECT_PREFIX}${animeId}_" + if (landscape) LANDSCAPE else PORTRAIT

    /**
     * Copies the one display mode stored before the split into both orientations, once, and leaves
     * the old keys alone from then on.
     *
     * Filling only the orientation he happens to be holding would make the other one depend on which
     * way the phone was turned when he updated the app, which is not a thing he chose. A series that
     * had a mode of its own is copied the same way, so nothing moves when he turns the phone.
     */
    private fun migrateAspectToOrientations() {
        // The first version of this split filled both orientations with Fit even when nothing had
        // ever been stored, so a phone that updated before stretching became the automatic mode
        // holds a Fit nobody chose. That value is put right once.
        if (!preferenceStore.getBoolean(ASPECT_DEFAULT_FIX_KEY, false).get()) {
            if (!preferenceStore.getEnum(LEGACY_ASPECT_KEY, VideoAspect.Stretch).isSet()) {
                if (storedAspect(true) == VideoAspect.Fit) setAspectState(true, VideoAspect.Stretch)
                if (storedAspect(false) == VideoAspect.Fit) setAspectState(false, VideoAspect.Stretch)
            }
            preferenceStore.getBoolean(ASPECT_DEFAULT_FIX_KEY, false).set(true)
        }
        if (preferenceStore.getBoolean(ASPECT_SPLIT_KEY, false).get()) return

        // Each orientation is filled only where it is still empty, so a re-run can never overwrite a
        // mode he has picked since - a lost flag over a restored backup, for one. A legacy value
        // that was really stored is what is copied; when there is none, the automatic mode is
        // stretching to the screen.
        val legacy = preferenceStore.getEnum(LEGACY_ASPECT_KEY, VideoAspect.Stretch)
        val appWide = if (legacy.isSet()) legacy.get() else VideoAspect.Stretch
        if (storedAspect(true) == null) setAspectState(true, appWide)
        if (storedAspect(false) == null) setAspectState(false, appWide)

        preferenceStore.getAll().keys
            .filter { it.startsWith(LEGACY_SERIES_ASPECT_PREFIX) }
            .mapNotNull { key -> key.removePrefix(LEGACY_SERIES_ASPECT_PREFIX).toLongOrNull() }
            .distinct()
            .forEach { animeId ->
                val stored = preferenceStore.getString("$LEGACY_SERIES_ASPECT_PREFIX$animeId", "").get()
                val aspect = VideoAspect.entries.firstOrNull { it.name == stored } ?: return@forEach
                if (storedSeriesAspect(animeId, true) == null) setSeriesAspect(animeId, true, aspect)
                if (storedSeriesAspect(animeId, false) == null) setSeriesAspect(animeId, false, aspect)
            }

        preferenceStore.getBoolean(ASPECT_SPLIT_KEY, false).set(true)
    }

    /**
     * The subtitle timing offset kept for one series, in milliseconds. Zero means the series has no
     * offset of its own, which is what the panel's reset leaves it at.
     */
    fun seriesSubtitleDelay(animeId: Long) =
        preferenceStore.getInt("pref_player_sub_delay_series_$animeId", SERIES_DELAY_UNSET)

    fun seriesOrientation(animeId: Long) =
        preferenceStore.getString("pref_player_orientation_series_$animeId", "")

    fun setSeriesOrientation(animeId: Long, orientation: PlayerOrientation?) =
        preferenceStore.getString("pref_player_orientation_series_$animeId", "")
            .set(orientation?.name ?: "")

    // The black bar over burned-in subtitles

    fun subtitleCoverBarEnabled() = preferenceStore.getBoolean("pref_subtitle_cover_bar", false)

    /**
     * Whether the cover bar is locked where he put it: locked it takes no drag and no resize, so a
     * touch meant for the video cannot move the bar he placed, and the lock button opens it again.
     */
    fun subtitleCoverBarLocked() = preferenceStore.getBoolean("pref_subtitle_cover_bar_locked", false)
    fun subtitleCoverBarWidth() = preferenceStore.getFloat("pref_subtitle_cover_bar_width", 0.6F)
    fun subtitleCoverBarHeight() = preferenceStore.getFloat("pref_subtitle_cover_bar_height", 0.12F)

    /**
     * Where the bar's centre sits, as a fraction of the screen. The default is the bottom edge with
     * the default height, so the bar opens exactly where it used to sit before it could be moved.
     */
    fun subtitleCoverBarCenterX() = preferenceStore.getFloat("pref_subtitle_cover_bar_x", 0.5F)
    fun subtitleCoverBarCenterY() = preferenceStore.getFloat("pref_subtitle_cover_bar_y", 0.94F)

    // Old

    fun autoplayEnabled() = preferenceStore.getBoolean("pref_auto_play_enabled", false)

    companion object {
        /**
         * What a series' own subtitle offset is when it has none of its own.
         *
         * Zero used to be both "no offset of its own" and "an offset of zero", so setting a series
         * back to zero stored the same value as never having set it, and the series opened at the
         * app-wide default instead. This is a number no real offset can be.
         */
        const val SERIES_DELAY_UNSET = Int.MIN_VALUE

        /** The one display mode every series used before portrait and landscape had their own. */
        private const val LEGACY_ASPECT_KEY = "pref_player_aspect_state"

        private const val LEGACY_SERIES_ASPECT_PREFIX = "pref_player_aspect_series_"

        /** Set once the old single mode has been copied into both orientations. */
        /** Set once the automatic mode was made stretching. */
    private const val ASPECT_DEFAULT_FIX_KEY = "pref_player_aspect_default_fix"

    private const val ASPECT_SPLIT_KEY = "pref_player_aspect_split_done"

        private const val PORTRAIT = "portrait"
        private const val LANDSCAPE = "landscape"
    }
}
