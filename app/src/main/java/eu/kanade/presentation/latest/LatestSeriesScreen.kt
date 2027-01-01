package eu.kanade.presentation.latest

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.data.catalog.CatalogFailure
import eu.kanade.tachiyomi.data.catalog.CatalogItem
import eu.kanade.tachiyomi.data.catalog.CatalogSection
import eu.kanade.tachiyomi.ui.latest.LatestSeriesScreenModel
import eu.kanade.tachiyomi.util.AppLocale
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val POSTER_WIDTH = 116.dp
private val POSTER_HEIGHT = 168.dp

/**
 * «آخر المسلسلات»: his sections, each its own row, in the order he put them in.
 *
 * A row that could not be read says so in its own place, so an empty row and a broken one never look
 * the same.
 */
@Composable
fun LatestSeriesScreen(
    state: LatestSeriesScreenModel.State,
    onRefresh: () -> Unit,
    onMove: (CatalogSection, Boolean) -> Unit,
    onReorderingChange: (Boolean) -> Unit,
    onClickItem: (CatalogItem) -> Unit,
) {
    Scaffold(
        topBar = {
            AppBar(
                title = stringResource(AYMR.strings.latest_series_title),
                actions = {
                    // The press shows that it did something: the model has always set and cleared
                    // `refreshing`, and nothing read it, so a refresh looked like a tap that did
                    // nothing until the rows changed under it.
                    IconButton(onClick = onRefresh, enabled = !state.refreshing) {
                        if (state.refreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = stringResource(AYMR.strings.latest_refresh),
                            )
                        }
                    }
                    IconButton(onClick = { onReorderingChange(!state.reordering) }) {
                        Icon(
                            imageVector = if (state.reordering) Icons.Outlined.Check else Icons.Outlined.SwapVert,
                            contentDescription = stringResource(AYMR.strings.latest_reorder),
                        )
                    }
                },
            )
        },
    ) { contentPadding ->
        if (state.loading) {
            LoadingScreen(modifier = Modifier.padding(contentPadding))
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                state.order.forEach { section ->
                    val row = state.rows[section]

                    item(key = "header-${section.key}") {
                        SectionHeader(
                            section = section,
                            reordering = state.reordering,
                            canMoveUp = state.order.indexOf(section) > 0,
                            canMoveDown = state.order.indexOf(section) < state.order.lastIndex,
                            onMoveUp = { onMove(section, true) },
                            onMoveDown = { onMove(section, false) },
                        )
                    }

                    when {
                        row == null -> Unit
                        row.items.isEmpty() -> item(key = "message-${section.key}") {
                            // The row says why it is empty: a key that was never set, an error code,
                            // or the exception that stopped the read. One sentence for all of them
                            // left him unable to tell a broken row from an empty one.
                            val fallback = if (row.failed) {
                                AYMR.strings.latest_section_failed
                            } else {
                                AYMR.strings.latest_section_empty
                            }
                            val message = row.reason?.let { reasonText(it) } ?: stringResource(fallback)
                            SectionMessage(message)
                        }
                        else -> item(key = "row-${section.key}") {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                items(row.items, key = { it.key }) { entry ->
                                    CatalogCard(entry, onClick = { onClickItem(entry) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(
    section: CatalogSection,
    reordering: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
) {
    Row(
        modifier = Modifier
            .padding(start = 12.dp, end = 12.dp, top = 16.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(section.label),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        if (reordering) {
            IconButton(onClick = onMoveUp, enabled = canMoveUp) {
                Icon(
                    imageVector = Icons.Outlined.KeyboardArrowUp,
                    contentDescription = stringResource(AYMR.strings.latest_move_up),
                )
            }
            IconButton(onClick = onMoveDown, enabled = canMoveDown) {
                Icon(
                    imageVector = Icons.Outlined.KeyboardArrowDown,
                    contentDescription = stringResource(AYMR.strings.latest_move_down),
                )
            }
        }
    }
}

/** One row's reason, said in the row's own place. */
@Composable
private fun reasonText(failure: CatalogFailure): String = when (failure) {
    CatalogFailure.MissingTmdbKey -> stringResource(AYMR.strings.latest_section_no_tmdb_key)
    is CatalogFailure.Http ->
        stringResource(AYMR.strings.latest_section_http, sourceLabel(failure.source), failure.code.toString())
    // A key the source refused is not a network problem: the sentence says which it is.
    is CatalogFailure.RejectedKey ->
        stringResource(AYMR.strings.latest_section_key_rejected, sourceLabel(failure.source))
    // The exception's own class name is not a sentence for him: the source is named, and that is
    // what he can act on.
    is CatalogFailure.Unreachable ->
        stringResource(AYMR.strings.latest_section_unreachable, sourceLabel(failure.source))
}

@Composable
private fun SectionMessage(message: String) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Start,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 8.dp),
    )
}

@Composable
private fun CatalogCard(entry: CatalogItem, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(POSTER_WIDTH)
            .clickable(onClick = onClick),
    ) {
        // A poster that does not come is drawn as a card with the title on it, not as an empty hole:
        // a tracker entry with no poster, a dead link and a host that refuses the request all used to
        // look like the same grey rectangle, which is what «الصور ما بتجيش» looked like. The title
        // card is drawn under the poster and stays there when the poster never arrives, so there is
        // no state to get wrong.
        Box(
            modifier = Modifier
                .width(POSTER_WIDTH)
                .height(POSTER_HEIGHT)
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            PosterFallback(entry.title)
            AsyncImage(
                model = entry.posterUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(
            text = entry.title,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 6.dp),
        )
        dateLine(entry)?.let { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The date the tracker gave, written the way the phone writes a date; the raw value if it cannot be read. */
private fun dateLine(entry: CatalogItem): String? {
    val raw = entry.airDate ?: entry.year ?: return null
    if (raw.length != 10) return raw
    return runCatching {
        LocalDate.parse(raw).format(DateTimeFormatter.ofPattern("d MMM yyyy", AppLocale.current()))
    }.getOrDefault(raw)
}

/** What a card draws when its poster is missing or will not load: the title, in the poster's place. */
@Composable
private fun PosterFallback(title: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(8.dp),
        )
    }
}
