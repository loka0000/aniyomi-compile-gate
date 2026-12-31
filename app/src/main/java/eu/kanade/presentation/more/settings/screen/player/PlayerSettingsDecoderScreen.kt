package eu.kanade.presentation.more.settings.screen.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.tachiyomi.ui.player.Debanding
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import eu.kanade.tachiyomi.ui.player.settings.DecoderPreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import kotlinx.collections.immutable.toImmutableMap
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

object PlayerSettingsDecoderScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = AYMR.strings.pref_player_decoder

    @Composable
    override fun getPreferences(): List<Preference> {
        val decoderPreferences = remember { Injekt.get<DecoderPreferences>() }
        // Every switch on this screen is a libmpv property: hardware decoding, gpu-next, debanding and
        // the pixel format mean nothing to Media3, which has its own decoder. Rather than offering four
        // switches that change nothing, the screen says so - and switching back to mpv brings them all
        // back with the values they already hold, because nothing is removed or reset.
        val engine by remember { Injekt.get<PlayerPreferences>() }.playerEngine().collectAsState()
        if (engine == PlayerEngineType.MEDIA3) {
            return listOf(Preference.PreferenceItem.InfoPreference(stringResource(AYMR.strings.pref_player_mpv_only)))
        }

        val tryHw = decoderPreferences.tryHWDecoding()
        val useGpuNext = decoderPreferences.gpuNext()
        val debanding = decoderPreferences.videoDebanding()
        val yuv420p = decoderPreferences.useYUV420P()

        return listOf(
            Preference.PreferenceItem.SwitchPreference(
                preference = tryHw,
                title = stringResource(AYMR.strings.pref_try_hw),
            ),
            Preference.PreferenceItem.SwitchPreference(
                preference = useGpuNext,
                title = stringResource(AYMR.strings.pref_gpu_next_title),
                subtitle = stringResource(AYMR.strings.pref_gpu_next_subtitle),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = debanding,
                // Translated, not the enum's own name: the list read «None / CPU / GPU» in Latin in
                // an Arabic screen while the three sentences for them already existed.
                entries = Debanding.entries.associateWith {
                    stringResource(
                        when (it) {
                            Debanding.None -> AYMR.strings.pref_debanding_none
                            Debanding.CPU -> AYMR.strings.pref_debanding_cpu
                            Debanding.GPU -> AYMR.strings.pref_debanding_gpu
                        },
                    )
                }.toImmutableMap(),
                title = stringResource(AYMR.strings.pref_debanding_title),
            ),
            Preference.PreferenceItem.SwitchPreference(
                preference = yuv420p,
                title = stringResource(AYMR.strings.pref_use_yuv420p_title),
                subtitle = stringResource(AYMR.strings.pref_use_yuv420p_subtitle),
            ),
        )
    }
}
