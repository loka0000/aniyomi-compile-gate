package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.track.TrackerManager
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class BackupFileValidator(
    private val context: Context,
    private val animeSourceManager: AnimeSourceManager = Injekt.get(),
    private val mangaSourceManager: MangaSourceManager = Injekt.get(),
    private val trackerManager: TrackerManager = Injekt.get(),
) {

    /**
     * Checks for critical backup file data.
     *
     * @return List of missing sources or missing trackers.
     */
    fun validate(uri: Uri): Results {
        val backup = try {
            BackupDecoder(context).decode(uri)
        } catch (e: Exception) {
            throw IllegalStateException(e)
        }

        val sources = backup.backupSources.associate { it.sourceId to it.name }
        val animesources = backup.backupAnimeSources.associate { it.sourceId to it.name }
        val missingSources = sources
            .filter { mangaSourceManager.get(it.key) == null }
            .values.map {
                val id = it.toLongOrNull()
                if (id == null) {
                    it
                } else {
                    mangaSourceManager.getOrStub(id).toString()
                }
            }
            .distinct()
            .sorted() +
            animesources
                .filter { animeSourceManager.get(it.key) == null }
                .values.map {
                    val id = it.toLongOrNull()
                    if (id == null) {
                        it
                    } else {
                        animeSourceManager.getOrStub(id).toString()
                    }
                }
                .distinct()
                .sorted()

        val animeTrackers = backup.backupAnime
            .flatMap { it.tracking }
            .map { it.syncId }
        val mangaTrackers = backup.backupManga
            .flatMap { it.tracking }
            .map { it.syncId }
        val trackers = (animeTrackers + mangaTrackers).distinct()
        // Two different things were one list: a tracker this app does not have at all, and one it has
        // that he has not signed into. The second is not missing, and it has an answer - sign in
        // before restoring - so it is said separately.
        val missingTrackers = mutableListOf<String>()
        val signedOutTrackers = mutableListOf<String>()
        trackers.forEach { id ->
            val tracker = trackerManager.get(id.toLong())
            when {
                // The id is all a tracker this app does not have can be named by.
                tracker == null -> missingTrackers += id.toString()
                !tracker.isLoggedIn -> signedOutTrackers += tracker.name
            }
        }

        return Results(
            missingSources = missingSources,
            missingTrackers = missingTrackers.sorted(),
            signedOutTrackers = signedOutTrackers.sorted(),
        )
    }

    data class Results(
        val missingSources: List<String>,
        /** Trackers the backup carries that this app has no tracker for at all. */
        val missingTrackers: List<String>,
        /** Trackers this app has, that he has not signed into: their progress is skipped. */
        val signedOutTrackers: List<String>,
    )
}
