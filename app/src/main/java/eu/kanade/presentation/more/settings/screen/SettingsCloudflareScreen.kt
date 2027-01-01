package eu.kanade.presentation.more.settings.screen

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.data.cloudflare.CloudflareBypass
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.toPersistentList
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.isolateLtr
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Date

/**
 * Which sites the automatic Cloudflare bypass runs on: one switch per installed extension, all on
 * unless he turns one off, and beside every switch what the last check found there.
 *
 * The bypass is silent by design - it works in a small window and says nothing when it succeeds - so
 * this screen is where it becomes visible: when the last pass ran, what each site answered, and a
 * button to run a pass now instead of waiting for the next app open.
 */
object SettingsCloudflareScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = AYMR.strings.pref_cloudflare_sites_title

    @Composable
    override fun getPreferences(): List<Preference> {
        val features = remember { Injekt.get<FeaturePreferences>() }
        // Collected, not remembered: an extension installed while this screen is open appears in it.
        val sites by CloudflareBypass.sites.collectAsState()
        val statuses by CloudflareBypass.statuses.collectAsState()
        val lastRunAt by CloudflareBypass.lastRunAt.collectAsState()
        val context = LocalContext.current
        val lastRun = if (lastRunAt > 0L) {
            DateFormat.getTimeFormat(context).format(Date(lastRunAt))
        } else {
            stringResource(AYMR.strings.pref_cloudflare_status_never)
        }

        val items = sites.map { site ->
            val status = statuses[site.host]
            Preference.PreferenceItem.SwitchPreference(
                preference = features.cloudflareSite(site.host),
                title = site.name,
                // The host runs left to right inside an Arabic sentence; the dot and the result
                // label stay in the sentence's own direction.
                subtitle = if (status == null) {
                    isolateLtr(site.host)
                } else {
                    "${isolateLtr(site.host)} · ${resultLabel(status.result)}"
                },
            )
        }

        return listOf(
            Preference.PreferenceItem.TextPreference(
                title = stringResource(AYMR.strings.pref_cloudflare_check_now),
                subtitle = stringResource(AYMR.strings.pref_cloudflare_status_last, lastRun),
                // A press that does nothing has to say why: the switch off, or a pass already
                // running. A pass that cannot start for want of internet says so itself, from where
                // the check would have run.
                onClick = {
                    when (CloudflareBypass.checkNow()) {
                        CloudflareBypass.CheckStart.STARTED -> Unit
                        CloudflareBypass.CheckStart.SWITCH_OFF -> context.toast(
                            AYMR.strings.pref_cloudflare_check_off,
                        )
                        CloudflareBypass.CheckStart.ALREADY_RUNNING -> context.toast(
                            AYMR.strings.pref_cloudflare_check_running,
                        )
                    }
                },
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(AYMR.strings.pref_cloudflare_sites_info),
            ),
            Preference.PreferenceGroup(
                title = stringResource(AYMR.strings.pref_cloudflare_sites_group),
                preferenceItems = items.toPersistentList(),
            ),
        )
    }

    @Composable
    private fun resultLabel(result: CloudflareBypass.Result): String = stringResource(
        when (result) {
            CloudflareBypass.Result.NORMAL -> AYMR.strings.pref_cloudflare_result_normal
            CloudflareBypass.Result.CLEARED -> AYMR.strings.pref_cloudflare_result_cleared
            CloudflareBypass.Result.CHALLENGE -> AYMR.strings.pref_cloudflare_result_challenge
            CloudflareBypass.Result.SOLVED -> AYMR.strings.pref_cloudflare_result_solved
            CloudflareBypass.Result.FAILED -> AYMR.strings.pref_cloudflare_result_failed
            CloudflareBypass.Result.UNKNOWN -> AYMR.strings.pref_cloudflare_result_unknown
        },
    )
}
