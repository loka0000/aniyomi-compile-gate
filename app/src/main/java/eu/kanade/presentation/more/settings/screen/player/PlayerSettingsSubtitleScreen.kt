package eu.kanade.presentation.more.settings.screen.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.tachiyomi.data.subtitle.ArabicSubtitles
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale
import java.util.MissingResourceException

object PlayerSettingsSubtitleScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = AYMR.strings.pref_player_subtitle

    @Composable
    override fun getPreferences(): List<Preference> {
        val subtitlePreferences = remember { Injekt.get<SubtitlePreferences>() }
        val scope = rememberCoroutineScope()
        val context = LocalContext.current

        val langPref = subtitlePreferences.preferredSubLanguages()
        val whitelist = subtitlePreferences.subtitleWhitelist()
        val blacklist = subtitlePreferences.subtitleBlacklist()

        return listOf(
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = langPref,
                dialogSubtitle = stringResource(AYMR.strings.pref_player_subtitle_lang_info),
                title = stringResource(AYMR.strings.pref_player_subtitle_lang),
                validate = { pref ->
                    val langs = pref.split(",").filter(String::isNotEmpty).map(String::trim)
                    langs.forEach {
                        try {
                            val locale = Locale(it)
                            if (locale.isO3Language == locale.language &&
                                locale.language == locale.getDisplayName(Locale.ENGLISH)
                            ) {
                                throw MissingResourceException("", "", "")
                            }
                        } catch (_: MissingResourceException) {
                            return@EditTextInfoPreference false
                        }
                    }

                    true
                },
                errorMessage = { pref ->
                    val langs = pref.split(",").filter(String::isNotEmpty).map(String::trim)
                    langs.forEach {
                        try {
                            val locale = Locale(it)
                            if (locale.isO3Language == locale.language &&
                                locale.language == locale.getDisplayName(Locale.ENGLISH)
                            ) {
                                throw MissingResourceException("", "", "")
                            }
                        } catch (_: MissingResourceException) {
                            return@EditTextInfoPreference stringResource(
                                AYMR.strings.pref_player_subtitle_invalid_lang,
                                it,
                            )
                        }
                    }
                    ""
                },
            ),
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = whitelist,
                dialogSubtitle = stringResource(AYMR.strings.pref_player_subtitle_whitelist_info),
                title = stringResource(AYMR.strings.pref_player_subtitle_whitelist),
            ),
            Preference.PreferenceItem.EditTextInfoPreference(
                preference = blacklist,
                dialogSubtitle = stringResource(AYMR.strings.pref_player_subtitle_blacklist_info),
                title = stringResource(AYMR.strings.pref_player_subtitle_blacklist),
            ),
            // Arabic, without asking: the language is not a choice here, and the key is what makes
            // the search possible at all.
            Preference.PreferenceItem.SwitchPreference(
                preference = subtitlePreferences.autoArabicSubtitles(),
                title = stringResource(AYMR.strings.pref_auto_arabic_subtitles),
                subtitle = stringResource(AYMR.strings.pref_auto_arabic_subtitles_summary),
            ),
            Preference.PreferenceItem.EditTextPreference(
                preference = subtitlePreferences.openSubtitlesApiKey(),
                title = stringResource(AYMR.strings.pref_opensubtitles_key),
                subtitle = stringResource(AYMR.strings.pref_opensubtitles_key_summary),
                password = true,
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(AYMR.strings.pref_opensubtitles_test),
                subtitle = stringResource(AYMR.strings.pref_opensubtitles_test_summary),
                onClick = {
                    scope.launch {
                        val result = ArabicSubtitles.testKey(subtitlePreferences.openSubtitlesApiKey().get())
                        context.toast(
                            context.stringResource(
                                when (result) {
                                    true -> AYMR.strings.pref_opensubtitles_test_ok
                                    false -> AYMR.strings.pref_opensubtitles_test_fail
                                    null -> AYMR.strings.pref_opensubtitles_test_network
                                },
                            ),
                        )
                    }
                },
            ),
        )
    }
}
