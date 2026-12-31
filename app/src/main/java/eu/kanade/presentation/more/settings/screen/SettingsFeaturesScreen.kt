package eu.kanade.presentation.more.settings.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableMap
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.tmdb.service.TmdbPreferences
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Every feature this build adds with its own on/off switch. Each switch is the setting the feature
 * itself reads, so turning one off really turns that feature off.
 *
 * A setting that is a number is shown as that number, on the page, and changed there: a row that only
 * opens another screen hides the value it stands for, so this page keeps its own values.
 */
object SettingsFeaturesScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = AYMR.strings.pref_features_title

    @Composable
    override fun getPreferences(): List<Preference> {
        val navigator = LocalNavigator.currentOrThrow
        val playerPreferences = remember { Injekt.get<PlayerPreferences>() }
        val downloadPreferences = remember { Injekt.get<DownloadPreferences>() }
        val tmdbPreferences = remember { Injekt.get<TmdbPreferences>() }
        val features = remember { Injekt.get<FeaturePreferences>() }

        // Observed, so a number changed here shows here at once instead of after the page is opened
        // again.
        val progress by playerPreferences.progressPreference().collectAsState()
        val threshold = (progress * 100).toInt()
        val tmdbKey by tmdbPreferences.apiKey().collectAsState()
        // What TMDB says about the key, asked once per key rather than read off the preference: a
        // stored key that TMDB refuses used to read as fine here, which is how a dead key looked
        // healthy.
        var keyState by remember(tmdbKey) { mutableStateOf<TmdbClient.KeyState?>(null) }
        LaunchedEffect(tmdbKey) {
            keyState = if (tmdbKey.isBlank()) null else TmdbClient.checkKey(tmdbKey)
        }
        val checkedKey = keyState
        val keyLabel = when {
            tmdbKey.isBlank() -> stringResource(AYMR.strings.pref_features_tmdb_key_unset)
            checkedKey == null -> stringResource(AYMR.strings.pref_features_tmdb_key_checking)
            checkedKey is TmdbClient.KeyState.Ok -> stringResource(AYMR.strings.pref_features_tmdb_key_set)
            checkedKey is TmdbClient.KeyState.Malformed ->
                stringResource(AYMR.strings.pref_features_tmdb_key_malformed)
            checkedKey is TmdbClient.KeyState.Rejected ->
                stringResource(AYMR.strings.pref_features_tmdb_key_rejected, checkedKey.code.toString())
            checkedKey is TmdbClient.KeyState.Unreachable ->
                stringResource(AYMR.strings.pref_features_tmdb_key_unreachable, checkedKey.exception)
            else -> stringResource(AYMR.strings.pref_features_tmdb_key_checking)
        }

        // The title the key's own row carries on متقدم, resolved here so the tap can open that
        // screen already scrolled to it: the highlight matches the row by its title.
        val tmdbKeyTitle = stringResource(AYMR.strings.pref_tmdb_api_key)

        return listOf(
            Preference.PreferenceGroup(
                title = stringResource(AYMR.strings.pref_features_player_group),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.gestures(),
                        title = stringResource(AYMR.strings.pref_features_gestures_title),
                        subtitle = stringResource(AYMR.strings.pref_features_gestures_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.sizes(),
                        title = stringResource(AYMR.strings.pref_features_sizes_title),
                        subtitle = stringResource(AYMR.strings.pref_features_sizes_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.cast(),
                        title = stringResource(AYMR.strings.pref_features_cast_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cast_summary),
                    ),
                    // The bar's own switch is the same preference the bar button in the player
                    // flips, so the two can never say different things. Moving the bar is a row of
                    // its own here and a checkbox inside the bar's dialog in the player, and both
                    // write the same preference.
                    Preference.PreferenceItem.SwitchPreference(
                        preference = playerPreferences.subtitleCoverBarEnabled(),
                        title = stringResource(AYMR.strings.player_cover_bar_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cover_bar_summary),
                    ),
                    // The same preference the checkbox inside the bar's own dialog writes, so the
                    // two can never disagree about whether the bar can be moved.
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.subtitleCoverBarMovable(),
                        title = stringResource(AYMR.strings.pref_features_cover_bar_movable_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cover_bar_movable_summary),
                    ),
                    // The bar opens the way this switch says, and the button inside the bar flips
                    // the same preference, so opening it once by hand is remembered here.
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.castBarExpanded(),
                        title = stringResource(AYMR.strings.pref_features_cast_bar_expanded_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cast_bar_expanded_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.castGainProgressive(),
                        title = stringResource(AYMR.strings.pref_features_gain_title),
                        subtitle = stringResource(AYMR.strings.pref_features_gain_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.castSubtitles(),
                        title = stringResource(AYMR.strings.pref_features_cast_subtitles_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cast_subtitles_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = playerPreferences.rememberPlayerBrightness(),
                        title = stringResource(AYMR.strings.pref_features_remember_brightness_title),
                        subtitle = stringResource(AYMR.strings.pref_features_remember_brightness_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = playerPreferences.rememberPlayerVolume(),
                        title = stringResource(AYMR.strings.pref_features_remember_volume_title),
                        subtitle = stringResource(AYMR.strings.pref_features_remember_volume_summary),
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(AYMR.strings.visibility_show_all),
                        subtitle = stringResource(AYMR.strings.visibility_show_all_summary),
                        onClick = { playerPreferences.visibilityRules().set(emptySet()) },
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        value = threshold,
                        title = stringResource(AYMR.strings.pref_features_watched_title),
                        valueRange = 1..100,
                        steps = 98,
                        // The sentence that belongs here already existed and was never used, so
                        // the row showed a bare percentage instead of saying what it means.
                        subtitle = stringResource(AYMR.strings.pref_features_watched_summary, threshold),
                        onValueChanged = {
                            playerPreferences.progressPreference().set(it / 100f)
                            true
                        },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(AYMR.strings.pref_features_series_group),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.continueWatching(),
                        title = stringResource(AYMR.strings.pref_features_continue_title),
                        subtitle = stringResource(AYMR.strings.pref_features_continue_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.seasonCard(),
                        title = stringResource(AYMR.strings.pref_features_season_card_title),
                        subtitle = stringResource(AYMR.strings.pref_features_season_card_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.episodeProgress(),
                        title = stringResource(AYMR.strings.pref_features_progress_title),
                        subtitle = stringResource(AYMR.strings.pref_features_progress_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.episodeFrames(),
                        title = stringResource(AYMR.strings.pref_features_frames_title),
                        subtitle = stringResource(AYMR.strings.pref_features_frames_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.trackerParts(),
                        title = stringResource(AYMR.strings.pref_features_parts_title),
                        subtitle = stringResource(AYMR.strings.pref_features_parts_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.serversSheet(),
                        title = stringResource(AYMR.strings.pref_features_servers_title),
                        subtitle = stringResource(AYMR.strings.pref_features_servers_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.episodeGrid(),
                        title = stringResource(AYMR.strings.pref_features_episode_grid_title),
                        subtitle = stringResource(AYMR.strings.pref_features_episode_grid_summary),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(AYMR.strings.pref_features_downloads_group),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = downloadPreferences.removeAfterMarkedAsRead(),
                        title = stringResource(AYMR.strings.pref_features_auto_delete_title),
                        subtitle = stringResource(AYMR.strings.pref_features_auto_delete_summary),
                    ),
                    // The same preference as the switch in Downloads: this is where he looks for
                    // what happens to a file after watching, so the guard on that deletion lives
                    // here too and both switches read and write the one key.
                    Preference.PreferenceItem.SwitchPreference(
                        preference = downloadPreferences.confirmBeforeDeleteDownloads(),
                        title = stringResource(AYMR.strings.pref_confirm_before_delete_downloads),
                        subtitle = stringResource(AYMR.strings.pref_confirm_before_delete_downloads_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.socialDownloads(),
                        title = stringResource(AYMR.strings.pref_features_social_title),
                        subtitle = stringResource(AYMR.strings.pref_features_social_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.animeVideosFolder(),
                        title = stringResource(AYMR.strings.pref_features_anime_folder_title),
                        subtitle = stringResource(AYMR.strings.pref_features_anime_folder_summary),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = downloadPreferences.downloadConnections(),
                        entries = (1..20).associateWith { it.toString() }.toImmutableMap(),
                        title = stringResource(AYMR.strings.pref_features_parallel_title),
                        subtitleProvider = { value, _ ->
                            stringResource(AYMR.strings.pref_features_parallel_summary, value)
                        },
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = downloadPreferences.downloadSlots(),
                        entries = (1..10).associateWith { it.toString() }.toImmutableMap(),
                        title = stringResource(AYMR.strings.pref_download_slots),
                        subtitleProvider = { value, _ ->
                            stringResource(AYMR.strings.pref_features_slots_summary, value)
                        },
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.downloadTuningRow(),
                        title = stringResource(AYMR.strings.pref_features_tuning_row_title),
                        subtitle = stringResource(AYMR.strings.pref_features_tuning_row_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.downloadWhileWatching(),
                        title = stringResource(AYMR.strings.pref_features_download_while_watching_title),
                        subtitle = stringResource(AYMR.strings.pref_features_download_while_watching_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.hybridHls(),
                        title = stringResource(AYMR.strings.pref_features_hybrid_hls_title),
                        subtitle = stringResource(AYMR.strings.pref_features_hybrid_hls_summary),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(AYMR.strings.pref_features_cloudflare_group),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.cloudflareBypass(),
                        title = stringResource(AYMR.strings.pref_features_cloudflare_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cloudflare_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.cloudflareOnAppOpen(),
                        title = stringResource(AYMR.strings.pref_features_cloudflare_on_open_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cloudflare_on_open_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.cloudflareRealBrowser(),
                        title = stringResource(AYMR.strings.pref_features_cloudflare_real_browser_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cloudflare_real_browser_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.cloudflareAutoTap(),
                        title = stringResource(AYMR.strings.pref_features_cloudflare_auto_tap_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cloudflare_auto_tap_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = features.cloudflareMainPageFirst(),
                        title = stringResource(AYMR.strings.pref_features_cloudflare_main_page_first_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cloudflare_main_page_first_summary),
                    ),
                    // One switch per installed extension lives on its own screen, so this list stays
                    // as long as the extensions he has and every one of them can be turned off.
                    // Drawn once: it used to be in the player group as well, with the bypass
                    // sentence under it, and both opened this same screen.
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(AYMR.strings.pref_features_cloudflare_sites_title),
                        subtitle = stringResource(AYMR.strings.pref_features_cloudflare_sites_summary),
                        onClick = { navigator.push(SettingsCloudflareScreen) },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(AYMR.strings.pref_features_tmdb_title),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = tmdbPreferences.enabled(),
                        title = stringResource(AYMR.strings.pref_tmdb_enabled),
                        subtitle = stringResource(AYMR.strings.pref_features_tmdb_summary),
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(AYMR.strings.pref_features_tmdb_key_title),
                        subtitle = keyLabel,
                        onClick = {
                            // The row says the key is set or cleared on that screen, and opening it
                            // at the top left him scrolling past three groups to reach the field.
                            // The key row is the one that opens highlighted, the way a search result
                            // opens on its own row.
                            SearchableSettings.highlightKey = tmdbKeyTitle
                            navigator.push(SettingsAdvancedScreen)
                        },
                    ),
                ),
            ),
        )
    }
}
