package eu.kanade.tachiyomi.ui.player.controls.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.player.PlayerOwnDropdown
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.Visibility
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The series and the extension a list of servers or qualities belongs to.
 *
 * The player's lists are drawn by composables that only know their own names, and a hide is decided
 * for this series, this extension or everything. The screen that knows the series writes it here, so
 * every list can offer the same three choices without being handed two more parameters.
 */
object VisibilityScope {
    @Volatile
    var animeId: Long? = null

    @Volatile
    var sourceId: Long? = null
}

/**
 * The eye beside a server or a quality: what is hidden, and where it was hidden.
 *
 * Hiding asks where it should apply - this series, every series of this extension, or everywhere -
 * because those are three different wishes and one switch cannot carry all three. Showing is one
 * press, and it is written at the most specific level, so it undoes a wider hide for this one name.
 */
@Composable
fun VisibilityButton(
    name: String,
    kind: String,
    modifier: Modifier = Modifier,
) {
    val preference = remember { Injekt.get<PlayerPreferences>().visibilityRules() }
    val rules by preference.collectAsState()
    val animeId = VisibilityScope.animeId
    val sourceId = VisibilityScope.sourceId
    val hidden = Visibility.isHidden(rules, kind, name, animeId, sourceId)
    var open by remember { mutableStateOf(false) }

    Box {
        IconButton(
            onClick = { open = true },
            modifier = modifier.size(28.dp),
        ) {
            Icon(
                imageVector = if (hidden) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                contentDescription = stringResource(AYMR.strings.visibility_toggle),
                tint = if (hidden) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        PlayerOwnDropdown(expanded = open)
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (hidden) {
                DropdownMenuItem(
                    text = { Text(stringResource(AYMR.strings.visibility_show)) },
                    onClick = {
                        preference.set(
                            Visibility.setRule(
                                rules,
                                Visibility.Level.ANIME,
                                animeId,
                                kind,
                                name,
                                hidden = false,
                            ),
                        )
                        open = false
                    },
                )
            }
            Visibility.Level.entries.forEach { level ->
                val scope = when (level) {
                    Visibility.Level.ANIME -> animeId
                    Visibility.Level.EXTENSION -> sourceId
                    Visibility.Level.GLOBAL -> null
                }
                // A level with nothing to point at is not offered: there is no series id to hide
                // this name for, so a line written there would mean nothing.
                if (level != Visibility.Level.GLOBAL && scope == null) return@forEach
                val already = Visibility.state(rules, level, scope, kind, name) == true
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                when (level) {
                                    Visibility.Level.ANIME -> AYMR.strings.visibility_hide_anime
                                    Visibility.Level.EXTENSION -> AYMR.strings.visibility_hide_extension
                                    Visibility.Level.GLOBAL -> AYMR.strings.visibility_hide_global
                                },
                            ),
                        )
                    },
                    enabled = !already,
                    onClick = {
                        preference.set(
                            Visibility.setRule(rules, level, scope, kind, name, hidden = true),
                        )
                        open = false
                    },
                )
            }
        }
    }
}

/**
 * The names hidden from this list, each with the press that brings it back.
 *
 * A list that only dropped what was hidden would have no way back to it, so the hidden ones are kept
 * together at the end, in one thin row that opens into them.
 */
@Composable
fun HiddenItemsRow(
    kind: String,
    modifier: Modifier = Modifier,
) {
    val preference = remember { Injekt.get<PlayerPreferences>().visibilityRules() }
    val rules by preference.collectAsState()
    val hidden = Visibility.hiddenNames(rules, kind, VisibilityScope.animeId, VisibilityScope.sourceId)
        .sorted()
    if (hidden.isEmpty()) return
    var open by remember { mutableStateOf(false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = MaterialTheme.padding.extraSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
    ) {
        TextButton(onClick = { open = !open }) {
            Text(
                text = stringResource(AYMR.strings.visibility_hidden_count, hidden.size),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
    if (open) {
        hidden.forEach { name ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                VisibilityButton(name = name, kind = kind)
            }
        }
    }
}
