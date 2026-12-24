package eu.kanade.tachiyomi.data.track

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.track.anime.model.AnimeTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The extra entries he linked for one series on a service that is already linked once.
 *
 * The tracking table holds one row per service and series, and it stays that way: this keeps the
 * second, third and further entries beside it, on this device only, in the same shape a TMDB link is
 * kept. Each one is its own entry on the service, with its own remote id, its own total and its own
 * progress, so a season linked as a second AniList entry counts on its own and is updated on its own.
 *
 * One line per entry: "trackerId|remoteId|totalEpisodes|lastEpisodeSeen|title". Nothing here is
 * matched for him; an entry exists only because he picked it.
 */
object ExtraTrackLink {

    /** One extra entry: which service, which entry on it, and what it counts. */
    data class Entry(
        val trackerId: Long,
        val remoteId: Long,
        val totalEpisodes: Long,
        val lastEpisodeSeen: Double,
        val title: String,
        /**
         * The season the guide says this entry is, which is the only trustworthy one.
         *
         * A service's own title is not: «Attack on Titan 2», «Overlord II» and «Shingeki no Kyojin: The
         * Final Season» name no season a parser can read, and ordering the entries by what the title
         * says put those after everything else - so the numbering went to the wrong season. Null on a
         * record written before this field existed, and then the title is the fallback.
         */
        val season: Int? = null,
    ) {
        /** The season to count by: the guide's, or the title's when the record predates the field. */
        val resolvedSeason: Int? get() = season ?: seasonInTitle(title)

        /** The line this entry is stored as. A title is one line, so a break in it becomes a space. */
        val encoded: String
            get() = V2 +
                "$trackerId|$remoteId|$totalEpisodes|$lastEpisodeSeen|${season ?: NO_SEASON}|" +
                title.replace('\n', ' ')
    }

    private val revisionFlow = MutableStateFlow(0)

    /**
     * Serialises every change to one series' entry list.
     *
     * Each change reads the list, edits it and writes it back, and TrackEpisode drives them from one
     * async per due entry: two writes landing together lost one of them, and a lost total leaves the
     * offset of every entry after it wrong - a wrong number on the service. The lock is taken for the
     * whole read-edit-write, not only for the write, because the read is the other half of it.
     */
    private val lock = Any()

    /** Changes whenever an entry does, so a page that is already open picks the change up. */
    val revision: StateFlow<Int> = revisionFlow.asStateFlow()

    private fun preference(animeId: Long): Preference<String> =
        Injekt.get<PreferenceStore>().getString(Preference.appStateKey("extra_tracks_$animeId"), "")

    /** Every extra entry of this series, oldest first. */
    fun get(animeId: Long): List<Entry> = decode(preference(animeId).get())

    /** The extra entries of one service only. */
    fun get(animeId: Long, trackerId: Long): List<Entry> = get(animeId).filter { it.trackerId == trackerId }

    /**
     * The entries that still have [episodeNumber] to take, each with the number it would carry.
     *
     * An entry counts from where the entry before it ends: the service's own row first, then the
     * entries in the order he linked them. An entry takes the number only when it lands inside its
     * own total and only when this episode is further than the one it already holds. The sheet asks
     * the same question before it offers an update, so it never offers one the update would refuse.
     */
    fun due(
        entries: List<Entry>,
        rowTotals: Map<Long, Long>,
        episodeNumber: Double,
    ): List<Pair<Entry, Double>> {
        val due = mutableListOf<Pair<Entry, Double>>()
        entries.groupBy { it.trackerId }.forEach { (trackerId, ofService) ->
            // Where the service's own row ends. A row that states no total cannot place the entries
            // after it, and a number guessed from it would be sent to the service as if it were
            // right, so those entries wait rather than move on a wrong number.
            //
            // No row at all is the same case, and it used to be read as a base of zero: an orphaned
            // entry's number then landed outside its own total, insideEntry refused it, and it was
            // never due again on that service. Nothing is sent until the row is back - and a press
            // puts one back.
            val rowTotal = rowTotals[trackerId] ?: return@forEach
            if (rowTotal <= 0L) return@forEach
            // Counted in season order, not in store order: a row that was demoted to an extra is
            // appended, so a store holding [season 3, season 2] gave season 3 the numbers from the
            // row's total and season 2 the ones after season 3 - a 12-episode entry that was never due
            // until episode 35, and then carried numbers belonging to the season before it. Sorting
            // here closes the whole class, including a one-off stored as season 1 part 1.
            var offset = rowTotal
            // An entry that states no total cannot place the ones after it: they used to be counted
            // from an offset that treated it as zero, so their number was wrong - the same harm the
            // confirmation exists to prevent, one level down from the row.
            var unplaceable = false
            ofService.sortedBy { it.resolvedSeason ?: Int.MAX_VALUE }.forEach { entry ->
                // The episode number keeps its fraction: 12.5 counted from an offset of 12 used to
                // be sent as 0, and the entry never moved past its first episode.
                val number = episodeNumber - offset
                // Never past the entry's own last episode: the service would reject it, and an
                // entry that states no total takes what the series gives it.
                val insideEntry = entry.totalEpisodes <= 0L || number <= entry.totalEpisodes
                if (!unplaceable && number >= 1 && insideEntry && episodeNumber > entry.lastEpisodeSeen) {
                    due += entry to number
                }
                if (entry.totalEpisodes <= 0L) unplaceable = true
                offset += entry.totalEpisodes
            }
        }
        return due
    }

    /**
     * Adds one entry, or replaces the one already held for the same entry on the same service. The
     * other entries of that service stay exactly as they are.
     */
    fun add(animeId: Long, entry: Entry) = synchronized(lock) {
        val kept = get(animeId).filterNot { it.trackerId == entry.trackerId && it.remoteId == entry.remoteId }
        save(animeId, kept + entry)
    }

    /** Drops one entry and leaves every other entry of that service alone. */
    fun remove(animeId: Long, entry: Entry) = synchronized(lock) {
        val kept = get(animeId).filterNot { it.trackerId == entry.trackerId && it.remoteId == entry.remoteId }
        save(animeId, kept)
    }

    /** Records how far this one entry has been watched, so the next episode moves it forward. */
    fun setProgress(animeId: Long, entry: Entry, lastEpisodeSeen: Double) = synchronized(lock) {
        save(
            animeId,
            get(animeId).map {
                if (it.trackerId == entry.trackerId && it.remoteId == entry.remoteId) {
                    it.copy(lastEpisodeSeen = lastEpisodeSeen)
                } else {
                    it
                }
            },
        )
    }

    /** Records the total the service states for this one entry, when it states one. */
    fun setTotal(animeId: Long, entry: Entry, totalEpisodes: Long) = synchronized(lock) {
        if (totalEpisodes <= 0L) return
        save(
            animeId,
            get(animeId).map {
                if (it.trackerId == entry.trackerId && it.remoteId == entry.remoteId) {
                    it.copy(totalEpisodes = totalEpisodes)
                } else {
                    it
                }
            },
        )
    }

    fun clear(animeId: Long) = synchronized(lock) {
        preference(animeId).delete()
        revisionFlow.value++
    }

    private fun save(animeId: Long, entries: List<Entry>) {
        preference(animeId).set(entries.joinToString("\n") { it.encoded })
        revisionFlow.value++
    }

    /** What a record with no season says in the season field. Never an empty field. */
    private const val NO_SEASON = "-"

    /** The marker a record written with a season field starts with. */
    private const val V2 = "v2|"

    internal fun decode(raw: String): List<Entry> {
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').mapNotNull { line ->
            val body = line.removePrefix(V2)
            if (!line.startsWith(V2)) {
                // An old record: five fields and no season field at all, so none is read out of it.
                // The title is everything after the fourth separator - a title can hold a '|', and
                // guessing a season from the first segment of one fabricated a season for any title
                // that began with a small number.
                val parts = line.split('|', limit = 5)
                if (parts.size < 5) return@mapNotNull null
                val trackerId = parts[0].toLongOrNull() ?: return@mapNotNull null
                val remoteId = parts[1].toLongOrNull() ?: return@mapNotNull null
                if (remoteId <= 0L) return@mapNotNull null
                return@mapNotNull Entry(
                    trackerId = trackerId,
                    remoteId = remoteId,
                    totalEpisodes = parts[2].toLongOrNull() ?: 0L,
                    lastEpisodeSeen = parts[3].toDoubleOrNull() ?: 0.0,
                    title = parts[4],
                )
            }
            // A versioned record: the season is either "-" or a plain number, and the title is
            // everything after it, joined back rather than guessed at.
            val fields = body.split('|', limit = 6)
            if (fields.size < 5) return@mapNotNull null
            val trackerId = fields[0].toLongOrNull() ?: return@mapNotNull null
            val remoteId = fields[1].toLongOrNull() ?: return@mapNotNull null
            if (remoteId <= 0L) return@mapNotNull null
            val season = fields[4].takeIf { it != NO_SEASON }?.toIntOrNull()?.takeIf { it in 1..99 }
            Entry(
                trackerId = trackerId,
                remoteId = remoteId,
                totalEpisodes = fields[2].toLongOrNull() ?: 0L,
                lastEpisodeSeen = fields[3].toDoubleOrNull() ?: 0.0,
                title = fields.getOrNull(5) ?: "",
                season = season,
            )
        }
    }

    private fun save(animeId: Long, entries: List<Entry>) {
        preference(animeId).set(entries.joinToString("\n") { it.encoded })
        revisionFlow.value++
    }

    /** What a record with no season says in the season field. Never an empty field. */
    private const val NO_SEASON = "-"

    internal fun decode(raw: String): List<Entry> {
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').mapNotNull { line ->
            // The season is a field of its own, before the title, and a record written before it
            // existed has one field fewer: the season then reads as null and the title answers for it.
            val parts = line.split('|', limit = 6)
            if (parts.size < 5) return@mapNotNull null
            val trackerId = parts[0].toLongOrNull() ?: return@mapNotNull null
            val remoteId = parts[1].toLongOrNull() ?: return@mapNotNull null
            if (remoteId <= 0L) return@mapNotNull null
            val raw = parts.getOrNull(4)
            val season = raw?.toIntOrNull()?.takeIf { it in 1..99 }
            val title = when {
                parts.size < 6 -> parts[4]
                // A record with no season says so with a sentinel, never with an empty field: an
                // empty one was read as an old title holding a '|' and grew a '|' at the front on
                // every write - every episode and every refresh rewrites the list.
                raw == NO_SEASON -> parts[5]
                season != null -> parts[5]
                // Six fields, no season and no sentinel: an old record whose title held a '|'.
                else -> parts[4] + "|" + parts[5]
            }
            Entry(
                trackerId = trackerId,
                remoteId = remoteId,
                totalEpisodes = parts[2].toLongOrNull() ?: 0L,
                lastEpisodeSeen = parts[3].toDoubleOrNull() ?: 0.0,
                title = title,
                season = season,
            )
        }
    }
}

/**
 * The entry as a track the rest of the app can read: its own remote id, its own total and its own
 * progress. The id is negative and built from the service and the entry, so it never meets a row the
 * tracking table holds.
 */
fun ExtraTrackLink.Entry.toTrack(animeId: Long): AnimeTrack = AnimeTrack(
    id = -(trackerId * 1_000_000_000L + remoteId),
    animeId = animeId,
    trackerId = trackerId,
    remoteId = remoteId,
    libraryId = null,
    title = title,
    lastEpisodeSeen = lastEpisodeSeen,
    totalEpisodes = totalEpisodes,
    status = 0,
    score = 0.0,
    remoteUrl = "",
    startDate = 0,
    finishDate = 0,
    private = false,
)

/** The season a service's own title names, such as «Show Season 2», «Show S2» or «الموسم ٢». */
fun seasonInTitle(title: String): Int? {
    // Arabic and Persian digits are read as the numbers they are, so «الموسم ٢» is season two.
    val text = buildString(title.length) {
        title.lowercase().forEach { ch ->
            append(
                when (ch) {
                    in '\u0660'..'\u0669' -> '0' + (ch - '\u0660')
                    in '\u06F0'..'\u06F9' -> '0' + (ch - '\u06F0')
                    else -> ch
                },
            )
        }
    }
    val patterns = listOf(
        Regex("\\b(?:season|s)\\s*0*(\\d{1,2})\\b"),
        Regex("\\b0*(\\d{1,2})(?:st|nd|rd|th)\\s+season"),
        Regex("الموسم\\s*0*(\\d{1,2})"),
    )
    for (pattern in patterns) {
        val value = pattern.find(text)?.groupValues?.get(1)?.toIntOrNull()
        if (value != null && value in 1..99) return value
    }
    return null
}
