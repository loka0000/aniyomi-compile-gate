package eu.kanade.presentation.latest

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AdaptiveSheet
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Which extension the search should run in.
 *
 * "All extensions" searches every one he has, the same way the global search does; picking one
 * narrows the search to it. Nothing here decides for him.
 */
@Composable
fun ExtensionChooser(
    onDismiss: () -> Unit,
    onPick: (String?) -> Unit,
) {
    val extensions = remember {
        Injekt.get<AnimeExtensionManager>().installedExtensionsFlow.value
            .filterIsInstance<AnimeExtension.Installed>()
            .sortedWith(compareBy({ it.lang }, { it.name.lowercase() }))
    }

    AdaptiveSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(AYMR.strings.latest_item_search),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
            )
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                item(key = "all") {
                    Choice(
                        label = stringResource(AYMR.strings.latest_search_all),
                        onClick = { onPick(null) },
                    )
                }
                items(extensions, key = { it.pkgName }) { extension ->
                    Choice(
                        label = "${extension.name} (${extension.lang})",
                        onClick = { onPick(extension.pkgName) },
                    )
                }
            }
        }
    }
}

@Composable
private fun Choice(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    )
}
