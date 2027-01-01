package eu.kanade.presentation.track.anime

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.presentation.entries.anime.FACT_SEPARATOR
import eu.kanade.presentation.track.components.TrackLogoIcon
import eu.kanade.tachiyomi.data.anime.AnimeGuide
import eu.kanade.tachiyomi.data.anime.AnimeParts
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.util.AppLocale
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * One service the guide searches.
 *
 * Its own identity, not a tracker's: TMDB is a catalogue with no tracker behind it at all, so the
 * guide carries a key and a name of its own and fills in the tracker only where there is one - the
 * logo comes from it when it does.
 */
data class GuideService(
    val key: String,
    val name: String,
    val tracker: Tracker? = null,
    /** True when the catalogue cannot be asked until something is set up: TMDB's API key. */
    val needsSetup: Boolean = false,
)

/** One service's block of results, in the order the services were handed to the guide. */
private data class GuideBlock(
    val service: GuideService,
    val results: List<AnimeParts.Candidate>,
)

/** How long one service gets to answer before the guide goes on without it. */
private const val SERVICE_TIMEOUT_MS = 12_000L

/**
 * How long a confirm waits for every ticked entry together.
 *
 * One budget for the whole tap, not one per entry: the entries are read at the same time, so the wait
 * is this long however many he ticked, and a catalogue that is slow costs him eight seconds once
 * rather than eight seconds each. What misses the budget is said on the screen and not saved, because
 * a line saved without its counts and dates is a line that says nothing and looks like a fact.
 */
private const val CONFIRM_BUDGET_MS = 8_000L

/**
 * What the guide has on screen: the field, the results, what he ticked, and which services could not
 * be reached.
 *
 * It is kept whole so a rebuilt screen - the phone turned, the app brought back from the background -
 * finds the same search he was looking at instead of an empty dialog. Results are stored as they were
 * read, because searching again would cost every service another request and might not find the same
 * list a second time.
 */
private data class GuideSearch(
    val query: String = "",
    val searchedFor: String = "",
    val blocks: List<GuideBlock> = emptyList(),
    val selected: Set<String> = emptySet(),
    val failed: Set<String> = emptySet(),
) {
    /**
     * The search as one plain string.
     *
     * A saver writes during composition, and a JSON library on that path took the home screen down
     * once. Every field is written length first, so a title that holds a space, a quote or a newline
     * still reads back whole, and nothing here can call into a library the device may not have.
     */
    fun toSaved(): String = buildString {
        field(SAVED_VERSION)
        field(query)
        field(searchedFor)
        field(selected.size.toString())
        selected.forEach { field(it) }
        field(failed.size.toString())
        failed.forEach { field(it) }
        field(blocks.size.toString())
        blocks.forEach { block ->
            field(block.service.key)
            field(block.results.size.toString())
            block.results.forEach { result ->
                field(result.id.toString())
                field(result.title)
                field(result.episodes?.toString())
                field(result.year)
                field(result.cover)
                field(result.type)
                field(result.aired?.toString())
                field(result.nextAirDate)
            }
        }
    }
}

/** The version [GuideSearch.toSaved] writes; a string that does not start with it is not read. */
private const val SAVED_VERSION = "1"

/** One field, its length first, so its content can hold any character at all. */
private fun StringBuilder.field(value: String?) {
    if (value == null) {
        append("-1 ")
    } else {
        append(value.length).append(' ').append(value)
    }
}

/** Reads back the fields [GuideSearch.toSaved] wrote, in the same order. */
private class SavedFields(private val raw: String) {
    private var at = 0

    /** The next field, or null when it was written as null. */
    fun next(): String? {
        val space = raw.indexOf(' ', at)
        if (space < 0) error("saved search is damaged")
        val length = raw.substring(at, space).toIntOrNull() ?: error("saved search is damaged")
        at = space + 1
        if (length < 0) return null
        if (at + length > raw.length) error("saved search ended early")
        val value = raw.substring(at, at + length)
        at += length
        return value
    }

    /** A count followed by that many values. */
    fun readSet(): Set<String> {
        val count = next()?.toIntOrNull() ?: 0
        return (0 until count).mapNotNull { next()?.takeIf(String::isNotBlank) }.toSet()
    }

    fun readCandidate(): AnimeParts.Candidate? {
        val id = next()?.toLongOrNull()
        val title = next().orEmpty()
        val episodes = next()?.toIntOrNull()
        val year = next()
        val cover = next()
        val type = next()
        val aired = next()?.toIntOrNull()
        val nextAirDate = next()
        if (id == null) return null
        return AnimeParts.Candidate(
            id = id,
            title = title,
            episodes = episodes,
            year = year,
            cover = cover,
            type = type,
            aired = aired,
            nextAirDate = nextAirDate,
        )
    }
}

/** The search back from what was saved, with each block tied to its service again by its key. */
private fun searchFromSaved(raw: String, services: List<GuideService>): GuideSearch = runCatching {
    val fields = SavedFields(raw)
    if (fields.next() != SAVED_VERSION) return@runCatching GuideSearch()
    val query = fields.next().orEmpty()
    val searchedFor = fields.next().orEmpty()
    val selected = fields.readSet()
    val failed = fields.readSet()
    val blockCount = fields.next()?.toIntOrNull() ?: 0
    val blocks = buildList {
        repeat(blockCount) {
            val key = fields.next().orEmpty()
            val count = fields.next()?.toIntOrNull() ?: 0
            // Every entry is read even when its service is not on screen yet, so one dropped block
            // cannot shift the fields that follow it.
            val results = (0 until count).mapNotNull { fields.readCandidate() }
            val service = services.firstOrNull { it.key == key } ?: return@repeat
            add(GuideBlock(service, results))
        }
    }
    // What was ticked and what had failed are kept only where they can still be seen: a block whose
    // service has not been handed to the dialog yet is dropped above, and a tick or a failure left
    // behind by that block would be a tick on nothing - an empty list, ticks he cannot see, and a
    // confirm that saves nothing.
    val visible = blocks.flatMap { block -> block.results.map { "${block.service.key}|${it.id}" } }.toSet()
    GuideSearch(
        query = query,
        searchedFor = searchedFor,
        blocks = blocks,
        selected = selected intersect visible,
        failed = failed.filter { key -> services.any { it.key == key } }.toSet(),
    )
}.getOrElse { GuideSearch() }

/**
 * «دليل المسلسلات»: every linked service's catalogue searched at once, and the lines he picks from
 * any of them kept for this series.
 *
 * One search goes to all of them in parallel and each block is drawn as soon as its own service
 * answers, so a service that is slow or down never holds up the rest. Every result shows its poster
 * and what it is, and he can tick as many as he wants across every block in one go: what he confirms
 * is stored per series and drawn on the golden strip of the series page.
 */
@Composable
fun AnimeGuideDialog(
    animeId: Long,
    services: List<GuideService>,
    guide: AnimeGuide,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
    initialQuery: String = "",
) {
    val scope = rememberCoroutineScope()
    // The series' own name is already known, so the search starts from it: he edits it only when the
    // catalogues spell it differently. The whole search is saved, so turning the phone does not throw
    // away what he found and what he ticked.
    var state by rememberSaveable(
        // A search that cannot be written or read back costs the search, not the screen: a saver
        // that throws takes the composition down with it, and this one runs on the home screen.
        stateSaver = Saver(
            save = { runCatching { it.toSaved() }.getOrNull() },
            restore = { raw -> runCatching { searchFromSaved(raw, services) }.getOrNull() },
        ),
    ) {
        mutableStateOf(GuideSearch(query = initialQuery))
    }
    var searching by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    // How many of the ticked entries a confirm could not read: said on the screen, and the dialog
    // stays open with the ticks still on them so one more tap tries again.
    var unread by remember { mutableStateOf(0) }
    // Whether a confirm was still reading when the screen was last saved. The reads take up to eight
    // seconds and the coroutine belongs to this dialog, so turning the phone mid-confirm cancels it.
    // The flag is saved, so the dialog can say the save was cut off instead of dropping it silently.
    var confirmInFlight by rememberSaveable { mutableStateOf(false) }
    var interrupted by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (confirmInFlight) {
            interrupted = true
            confirmInFlight = false
        }
    }
    val context = LocalContext.current

    // One service asked on its own: it either answers - with results or with none - or it is marked
    // as one that could not be reached, and the two are never drawn the same way.
    suspend fun ask(service: GuideService, asked: String) {
        val found = runCatching {
            withTimeoutOrNull(SERVICE_TIMEOUT_MS) { AnimeParts.search(service.key, asked) }
        }.getOrNull()
        if (found == null) {
            state = state.copy(failed = state.failed + service.key)
            return
        }
        // Every service that answered gets its block, even with nothing under it: he wants to see
        // that the search reached it, and a missing block read as a service that was never asked.
        state = state.copy(
            blocks = state.blocks + GuideBlock(service, found.distinctBy { it.id }),
            failed = state.failed - service.key,
        )
    }

    fun search() {
        val asked = state.query
        if (asked.isBlank() || searching || saving) return
        searching = true
        // The ticks are kept: a search for a better spelling must not throw away what he already
        // chose. A tick whose result the new answer no longer lists stays in the set and is never
        // drawn, and the confirm only reads the blocks that are on the screen.
        state = state.copy(
            searchedFor = asked,
            blocks = emptyList(),
            failed = emptySet(),
        )
        scope.launch {
            coroutineScope {
                services.filterNot { it.needsSetup }.forEach { service ->
                    // Each service answers on its own: a slow one is cut off at the timeout, a broken
                    // one is marked as broken, and neither keeps the blocks that did answer off the
                    // screen. A catalogue that needs a key is not asked - its row says what it needs.
                    launch { ask(service, asked) }
                }
            }
            searching = false
        }
    }

    fun retry(service: GuideService) {
        val asked = state.searchedFor
        if (searching || saving || asked.isBlank()) return
        // The rows on the screen belong to the query that was searched. If he has edited the field
        // since, asking again would put one service's answers for one query beside the others'
        // answers for another, so the retry waits for a search.
        if (state.query.trim() != asked.trim()) return
        searching = true
        state = state.copy(failed = state.failed - service.key)
        scope.launch {
            ask(service, asked)
            searching = false
        }
    }

    fun confirm() {
        if (saving) return
        val chosen = state.blocks
            .sortedBy { block -> services.indexOf(block.service) }
            .flatMap { block ->
                block.results
                    .filter { "${block.service.key}|${it.id}" in state.selected }
                    .map { block.service to it }
            }
        if (chosen.isEmpty()) {
            // Nothing ticked is not a reason to throw the guide away - and a confirm pressed while
            // the search is still running closed it and lost the search. The button is disabled in
            // both cases; this is the guard behind it.
            return
        }
        saving = true
        unread = 0
        interrupted = false
        confirmInFlight = true
        scope.launch {
            // Every ticked entry is read at once, under one budget for the whole tap. One after
            // another, three entries on a slow catalogue held the dialog on a spinner for half a
            // minute with nothing on the screen to say why.
            val answers = coroutineScope {
                chosen.map { pair ->
                    async {
                        pair to runCatching {
                            withTimeoutOrNull(CONFIRM_BUDGET_MS) {
                                // Read fresh, not from the six hour cache: a line he just picked has
                                // to carry the counts and dates the catalogue gives now.
                                // The variant that leaves a failure standing: an empty answer and
                                // one that never arrived are two different things to a write.
                                AnimeParts.seasonsOrNull(
                                    source = pair.first.key,
                                    remoteId = pair.second.id,
                                    title = pair.second.title,
                                    refresh = true,
                                )
                            }
                        }.getOrNull()
                    }
                }.awaitAll()
            }
            val picked = mutableListOf<AnimeGuide.Pick>()
            // What the series already holds, read once before anything is added: an entry that
            // answers with no seasons keeps whatever it had rather than being rewritten as one line.
            val stored = guide.picks(animeId)
            answers.forEach { (pair, answer) ->
                val (service, candidate) = pair
                if (answer == null || answer.partial) {
                    // Nothing came back inside the budget, or the chain came back cut: this entry is
                    // not written down. A partial answer saved here would look like the catalogue's
                    // last word on the series for ever.
                    unread++
                    return@forEach
                }
                val parts = answer.seasons.flatMap { season ->
                    season.parts.mapIndexed { index, part ->
                        AnimeGuide.Pick(
                            source = service.key,
                            remoteId = candidate.id,
                            season = season.number,
                            // The part's own number when its catalogue names one, and only the order
                            // it came in when nothing does: a season whose «Part 2» is the only one
                            // the catalogue lists was being stored as «Part 1».
                            part = part.partNumber ?: (index + 1),
                            title = part.title,
                            episodes = part.episodes,
                            kind = part.kind,
                            state = part.state.name,
                            startDate = part.startDate,
                            // A part the catalogue dated one episode at a time carries its own aired
                            // count, which is what a cour of a split season needs.
                            aired = part.aired,
                            nextAirDate = part.nextAirDate,
                            nextAirMillis = part.nextAirMillis,
                            // The entry he ticked is marked by its own id, not by its name: the search row
                            // and the entry come from different endpoints and do not always spell the title
                            // the same way (MAL is romaji on one and English on the other), and a title that
                            // never matched marked the chain's root instead of the line he chose.
                            chosen = part.remoteId == candidate.id,
                        )
                    }
                }
                // Nothing matched the title he ticked - two services spell the same entry differently -
                // so the first line is the entry itself and is marked as his rather than leaving the box
                // with no line he can recognise.
                val marked = if (parts.isEmpty() || parts.any { it.chosen }) {
                    parts
                } else {
                    listOf(parts.first().copy(chosen = true)) + parts.drop(1)
                }
                if (parts.isEmpty()) {
                    // The catalogue was read and had no seasons for this entry, which is what a film,
                    // an OVA or a one-off looks like: the entry itself is the line he picked. Only
                    // when the entry has nothing stored yet, though. An empty answer for an entry
                    // that already has its parts must never replace them with a single line, or a
                    // series he had picked in full would come back as one line carrying the entry's
                    // own episode count, with nothing on the screen to say what happened.
                    val alreadyStored = stored.any { it.source == service.key && it.remoteId == candidate.id }
                    if (alreadyStored) {
                        return@forEach
                    }
                    picked += AnimeGuide.Pick(
                        source = service.key,
                        remoteId = candidate.id,
                        season = 1,
                        part = 1,
                        title = candidate.title,
                        episodes = candidate.episodes,
                        kind = kindOf(candidate.type),
                        state = AnimeParts.State.UNKNOWN.name,
                        startDate = null,
                        aired = null,
                        nextAirDate = null,
                    )
                } else {
                    picked += marked
                }
            }
            // What he picks from another entry adds to the series: opening the guide again for one
            // more season must not wipe the seasons he already chose. What he picks from the same
            // entry replaces that entry's own older answer, and the new picks come first, so picking
            // a line again refreshes its counts and dates instead of leaving the older copy in
            // place.
            var wrote = false
            if (picked.isNotEmpty()) {
                // A catalogue entry picked again replaces what that entry left behind, whole: the
                // key is the entry, not the season and not the part. Neither number is enough to go
                // by, because both can move between two answers - a part the catalogue names
                // «Part 2» was stored as part one before the number was read, and a chain can be
                // renumbered - and the older copy then shares everything with the new one but a
                // number. Keeping both drew one part twice, each with its own count, and removing
                // one line left the other behind. Two real parts of one season are not touched by
                // this: one entry answers with its whole chain, so they come back together.
                //
                // «Complete» here means at least as many lines for that entry as are already stored
                // for it. The chain reader stops after a fixed number of entries and a relation
                // lookup can fail half way, so a thinner answer must never overwrite a fuller one:
                // that would delete seasons he already had. A thinner answer changes nothing.
                val freshByEntry = picked.groupBy { it.source to it.remoteId }
                val storedByEntry = stored.groupBy { it.source to it.remoteId }
                val replaced = freshByEntry
                    .filter { (entry, fresh) -> fresh.size >= storedByEntry[entry].orEmpty().size }
                    .keys
                val fresh = picked.filter { (it.source to it.remoteId) in replaced }
                if (fresh.isNotEmpty()) {
                    val kept = stored.filterNot { (it.source to it.remoteId) in replaced }
                    // One copy per drawn line as well, for the same season found on two services.
                    // In the order the box reads: season, then part. The chain's own order is the read
                    // order, and a pick added from another service came in after it.
                    // One line per season and part, as before - but when two entries of one chain both
                    // describe a line, the copy he ticked wins over the one that came with it. Keeping the
                    // first copy dropped the second entry's mark and its fresher counts on every line it
                    // shared with the first entry, which is all of them.
                    guide.save(
                        animeId,
                        (fresh + kept)
                            .groupBy { it.lineKey }
                            .map { (_, same) -> same.firstOrNull { it.chosen } ?: same.first() }
                            .sortedWith(compareBy({ it.season }, { it.part })),
                    )
                    onSaved()
                    wrote = true
                }
            }
            saving = false
            confirmInFlight = false
            // A confirm that could not read everything says so and leaves the dialog where it is,
            // with the ticks still on the entries, so one more tap asks again for the ones missing.
            if (unread > 0) return@launch
            // Nothing new came back for anything he ticked: say so before closing, or the tap looks
            // like it did nothing at all.
            if (!wrote) {
                context.toast(AYMR.strings.guide_confirm_nothing_new)
            }
            onDismiss()
        }
    }

    val ordered = state.blocks.sortedBy { block -> services.indexOf(block.service) }
    // The services that could not be reached, in the order he has them, each with its own way back.
    val unreachable = services.filter { it.key in state.failed }
    // The services that cannot be asked at all: their row says what they need, and no search of
    // theirs ever ran, so an empty result under them would be a claim that nothing was found.
    val setupNeeded = services.filter { it.needsSetup }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(AYMR.strings.guide_title)) },
        text = {
            Column(modifier = Modifier.heightIn(max = 480.dp)) {
                if (services.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = state.query,
                            onValueChange = { state = state.copy(query = it) },
                            singleLine = true,
                            label = { Text(text = stringResource(AYMR.strings.guide_search_hint)) },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { search() }) {
                            Text(text = stringResource(AYMR.strings.guide_search))
                        }
                    }
                }
                if (searching || saving) {
                    CircularProgressIndicator(modifier = Modifier.padding(8.dp))
                }
                if (interrupted && !saving) {
                    Text(
                        text = stringResource(AYMR.strings.guide_confirm_interrupted),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                if (unread > 0 && !saving) {
                    Text(
                        text = stringResource(AYMR.strings.guide_confirm_unread, unread),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    ordered.forEach { block ->
                        item(key = "service-${block.service.key}") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
                            ) {
                                GuideServiceMark(block.service)
                                Text(
                                    text = block.service.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                        if (block.results.isEmpty()) {
                            item(key = "none-${block.service.key}") {
                                Text(
                                    text = stringResource(AYMR.strings.guide_empty),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 32.dp, top = 2.dp),
                                )
                            }
                        }
                        items(block.results, key = { "${block.service.key}|${it.id}" }) { candidate ->
                            val key = "${block.service.key}|${candidate.id}"
                            GuideResultRow(
                                candidate = candidate,
                                selected = key in state.selected,
                                onToggle = {
                                    state = state.copy(
                                        selected = if (key in state.selected) {
                                            state.selected - key
                                        } else {
                                            state.selected + key
                                        },
                                    )
                                },
                            )
                        }
                    }
                    setupNeeded.forEach { service ->
                        item(key = "setup-${service.key}") {
                            GuideNeedsSetupRow(service)
                        }
                    }
                    unreachable.forEach { service ->
                        item(key = "unreachable-${service.key}") {
                            GuideUnreachableRow(
                                service = service,
                                canRetry = state.query.trim() == state.searchedFor.trim(),
                                onRetry = { retry(service) },
                            )
                        }
                    }
                    // A catalogue that needs a key was never asked, so «nothing found» under its
                    // setup row claimed a search that did not happen.
                    if (ordered.isEmpty() && unreachable.isEmpty() && setupNeeded.isEmpty() && !searching) {
                        item {
                            Text(
                                text = stringResource(
                                    if (services.isEmpty()) {
                                        AYMR.strings.guide_no_service
                                    } else {
                                        AYMR.strings.guide_empty
                                    },
                                ),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { confirm() },
                // Nothing to confirm yet: no tick, or a search still running. Pressed anyway it
                // used to close the whole guide and throw the search away.
                // A tick left over from an earlier search keeps its place in the set but has no row
                // on the screen: counting those made the button look live and then do nothing.
                enabled = state.blocks.any { block ->
                    block.results.any { "${block.service.key}|${it.id}" in state.selected }
                } && !searching && !saving,
            ) {
                Text(text = stringResource(AYMR.strings.guide_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(AYMR.strings.guide_close))
            }
        },
    )
}

/**
 * A service that could not be reached, said in its own row: its mark, its name, and the way to ask
 * it again.
 *
 * The row is not the same shape as an empty search on purpose: «nothing found» and «nothing came
 * back» are two different things, and only one of them is worth trying again.
 */

/** The mark of a service: its tracker's logo where it has one, a plain one where it has not. */
@Composable
private fun GuideServiceMark(service: GuideService) {
    val tracker = service.tracker
    if (tracker != null) {
        TrackLogoIcon(tracker = tracker, iconSize = 24.dp)
    } else {
        Icon(
            imageVector = Icons.Default.Movie,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
        )
    }
}

/**
 * A catalogue that cannot be asked yet, said in its own row.
 *
 * Not the same as a failure and not the same as an empty search: nothing is wrong, something is
 * simply not set up, and the row says where to set it.
 */
@Composable
private fun GuideNeedsSetupRow(service: GuideService) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp, bottom = 2.dp),
    ) {
        GuideServiceMark(service)
        Text(
            text = stringResource(AYMR.strings.guide_service_needs_key, service.name),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp),
        )
    }
}

@Composable
private fun GuideUnreachableRow(
    service: GuideService,
    canRetry: Boolean,
    onRetry: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp, bottom = 2.dp),
    ) {
        GuideServiceMark(service)
        Text(
            text = stringResource(AYMR.strings.guide_service_failed, service.name),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp),
        )
        // Only while the query on the screen is still the one these rows were searched for: asking
        // one service for a newer query would put its answers beside the others' answers for another.
        TextButton(onClick = onRetry, enabled = canRetry) {
            Text(text = stringResource(AYMR.strings.guide_retry))
        }
    }
}

/** One entry of a catalogue: its poster, its name, what it is and how many episodes it holds. */
@Composable
private fun GuideResultRow(
    candidate: AnimeParts.Candidate,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    val type = typeLabel(candidate.type)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 6.dp),
    ) {
        Checkbox(checked = selected, onCheckedChange = { onToggle() })
        AsyncImage(
            model = candidate.cover,
            contentDescription = null,
            placeholder = ColorPainter(Color(0x1F888888)),
            error = ColorPainter(Color(0x1F888888)),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(width = 40.dp, height = 56.dp)
                .clip(MaterialTheme.shapes.small),
        )
        Column(modifier = Modifier.padding(start = 10.dp)) {
            // No line limit and no dots: the rule for every line of this feature is that the
            // information shows in full, and the row grows with it.
            Text(
                text = if (type != null) "${candidate.title} ($type)" else candidate.title,
                style = MaterialTheme.typography.bodyMedium,
            )
            // What the row already knows, before anything is ticked: the count, the year, what has
            // aired of it and when the next episode lands. Read from the search answer itself, so the
            // row costs no request of its own; a service that does not carry one of them simply leaves
            // that fact out rather than holding the row back. Two lines, not one cut: a fact that does
            // not fit wraps.
            Text(
                text = listOfNotNull(
                    candidate.episodes?.toString() ?: "…",
                    candidate.year ?: "…",
                    candidate.aired?.let { aired ->
                        // A running entry can answer with a count and no total - Shikimori sends
                        // episodes 0 and episodes_aired 12 - and the row used to drop the whole fact
                        // because it needed both. The line builder has a string for exactly this.
                        candidate.episodes?.let { total ->
                            stringResource(AYMR.strings.parts_aired, aired, total)
                        } ?: stringResource(AYMR.strings.parts_aired_only, aired)
                    },
                    candidate.nextAirDate?.let {
                        stringResource(AYMR.strings.parts_next_episode, prettyShort(it))
                    },
                ).joinToString(FACT_SEPARATOR),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** The day a row's next episode lands, short enough for a search row. */
private fun prettyShort(date: String): String = runCatching {
    java.time.LocalDate.parse(date.take(10))
        .format(java.time.format.DateTimeFormatter.ofPattern("d MMM", AppLocale.current()))
}.getOrDefault(date)

/** What the entry is, in the app's own words: a season, a film, a special, an OVA and the like. */
@Composable
private fun typeLabel(type: String?): String? = when (type?.trim()?.lowercase()) {
    "tv", "tv_short", "tv short" -> stringResource(AYMR.strings.guide_type_season)
    "movie", "film", "剧场版" -> stringResource(AYMR.strings.guide_type_film)
    "special", "tv special", "スペシャル" -> stringResource(AYMR.strings.guide_type_special)
    "ova" -> stringResource(AYMR.strings.guide_type_ova)
    "ona", "web" -> stringResource(AYMR.strings.guide_type_ona)
    "music" -> stringResource(AYMR.strings.guide_type_music)
    else -> null
}

/**
 * The same distinction as [typeLabel], as the value a picked line is stored with. It speaks the same
 * vocabulary [AnimeParts] uses - «series», «movie», «special», «ova», «ona» - because that is what
 * the strip compares against when it decides whether a line is a cour of a season or a one-off.
 */
private fun kindOf(type: String?): String = when (type?.trim()?.lowercase()) {
    "tv", "tv_short", "tv short", "series" -> "series"
    "movie", "film", "剧场版" -> "movie"
    "special", "tv special", "スペシャル" -> "special"
    "ova", "oad" -> "ova"
    "ona", "web" -> "ona"
    else -> "part"
}
