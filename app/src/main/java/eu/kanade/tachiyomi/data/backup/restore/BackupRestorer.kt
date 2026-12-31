package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.BackupDecoder
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupCustomButtons
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionRepos
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.restore.restorers.AnimeCategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.AnimeExtensionStoreRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.AnimeRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.CustomButtonRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionsRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaCategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaExtensionRepoRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.util.system.createFileInCacheDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class BackupRestorer(
    private val context: Context,
    private val notifier: BackupNotifier,
    private val isSync: Boolean,

    private val animeCategoriesRestorer: AnimeCategoriesRestorer = AnimeCategoriesRestorer(),
    private val mangaCategoriesRestorer: MangaCategoriesRestorer = MangaCategoriesRestorer(),
    private val preferenceRestorer: PreferenceRestorer = PreferenceRestorer(context),
    private val animeExtensionStoreRestorer: AnimeExtensionStoreRestorer = AnimeExtensionStoreRestorer(),
    private val mangaExtensionRepoRestorer: MangaExtensionRepoRestorer = MangaExtensionRepoRestorer(),
    private val customButtonRestorer: CustomButtonRestorer = CustomButtonRestorer(),
    private val animeRestorer: AnimeRestorer = AnimeRestorer(),
    private val mangaRestorer: MangaRestorer = MangaRestorer(),
    private val extensionsRestorer: ExtensionsRestorer = ExtensionsRestorer(context),
) {

    private var restoreAmount = 0

    /**
     * How many steps have finished.
     *
     * The steps run concurrently and every one of them moves this, so it is atomic: a plain Int lost
     * increments and reported a restore that never reached its total.
     */
    private val restoreProgress = AtomicInteger(0)

    /**
     * What failed, as it happened. Written from every concurrent step and read at the end, so it is
     * a list that takes concurrent adds: a plain ArrayList can drop an entry or throw, and a throw
     * there cancels the whole restore.
     */
    private val errors = CopyOnWriteArrayList<Pair<Date, String>>()

    /**
     * Mapping of source ID to source name from backup data
     */
    private var animeSourceMapping: Map<Long, String> = emptyMap()
    private var mangaSourceMapping: Map<Long, String> = emptyMap()

    suspend fun restore(uri: Uri, options: RestoreOptions) {
        val startTime = System.currentTimeMillis()

        restoreFromFile(uri, options)

        val time = System.currentTimeMillis() - startTime

        val logFile = writeErrorLog()

        notifier.showRestoreComplete(
            time,
            errors.size,
            logFile.parent,
            logFile.name,
            isSync,
        )
    }

    private suspend fun restoreFromFile(uri: Uri, options: RestoreOptions) {
        val backup = BackupDecoder(context).decode(uri)

        // Source names for the error log, one map per side. The anime map was assigned to the manga
        // field and then overwritten a line later, so every anime entry that failed to restore named
        // the wrong source - or a bare id - in the log he would read to find out what was missing.
        animeSourceMapping = backup.backupAnimeSources.associate { it.sourceId to it.name }
        mangaSourceMapping = backup.backupSources.associate { it.sourceId to it.name }

        if (options.libraryEntries) {
            // Counted the way the steps count themselves down: once per anime *root*, because a
            // season is restored inside its parent's own step, and once per manga. Counting every
            // anime row made the total larger than the work, so the bar stopped short and the
            // notification then said the restore had finished.
            val animeRoots = backup.backupAnime.count { anime ->
                anime.parentId == null || backup.backupAnime.none { parent -> parent.id == anime.parentId }
            }
            restoreAmount += backup.backupManga.size + animeRoots
        }
        if (options.categories) {
            // One step, not two: the category restorer writes the anime and manga categories in one
            // step and reports once when both are done.
            restoreAmount += 1
        }
        if (options.appSettings) {
            restoreAmount += 1
        }
        if (options.extensionStores) {
            restoreAmount += backup.backupAnimeExtensionStores.size + backup.backupMangaExtensionRepo.size
        }
        if (options.customButtons) {
            restoreAmount += 1
        }
        if (options.sourceSettings) {
            restoreAmount += 1
        }
        if (options.extensions) {
            restoreAmount += 1
        }

        coroutineScope {
            if (options.categories) {
                // Waited for, not launched beside the rest. The app settings map the default
                // category and every category-id preference by the *name* of a category in the
                // backup, and the library entries hang themselves off categories by name too - so
                // whichever of them won the race found no categories and skipped itself in silence,
                // and the restore then reported a clean run over settings it had not written.
                restoreCategories(
                    backupAnimeCategories = backup.backupAnimeCategories,
                    backupMangaCategories = backup.backupCategories,
                ).join()
            }
            if (options.appSettings) {
                restoreAppPreferences(backup.backupPreferences, backup.backupCategories.takeIf { options.categories })
            }
            if (options.sourceSettings) {
                restoreSourcePreferences(backup.backupSourcePreferences)
            }
            if (options.libraryEntries) {
                restoreAnime(backup.backupAnime, if (options.categories) backup.backupAnimeCategories else emptyList())
                restoreManga(backup.backupManga, if (options.categories) backup.backupCategories else emptyList())
            }
            if (options.extensionStores) {
                restoreExtensionStores(backup.backupAnimeExtensionStores, backup.backupMangaExtensionRepo)
            }
            if (options.customButtons) {
                restoreCustomButtons(backup.backupCustomButton)
            }
            if (options.extensions) {
                restoreExtensions(backup.backupExtensions)
            }

            // TODO: optionally trigger online library + tracker update
        }
    }

    private fun CoroutineScope.restoreCategories(
        backupAnimeCategories: List<BackupCategory>,
        backupMangaCategories: List<BackupCategory>,
    ) = launch {
        ensureActive()
        animeCategoriesRestorer(backupAnimeCategories)
        mangaCategoriesRestorer(backupMangaCategories)

        restoreProgress.incrementAndGet()
        notifier.showRestoreProgress(
            context.stringResource(MR.strings.categories),
            restoreProgress.get(),
            restoreAmount,
            isSync,
        )
    }

    private fun CoroutineScope.restoreAnime(
        backupAnimes: List<BackupAnime>,
        backupAnimeCategories: List<BackupCategory>,
    ) = launch {
        // Roots only. A season is restored inside its parent's own loop, where its parentId is set
        // to the row that parent became here; run again as a top-level entry it would be written
        // with the raw id from the backup file - the row id on the device the backup came from -
        // and would hang off whatever anime holds that id on this one, or off nothing.
        val roots = backupAnimes.filter { anime ->
            anime.parentId == null || backupAnimes.none { parent -> parent.id == anime.parentId }
        }
        animeRestorer.sortByNew(roots)
            .forEach {
                ensureActive()

                val seasons = backupAnimes.filter { s -> s.parentId == it.id }
                try {
                    animeRestorer.restore(it, backupAnimeCategories, seasons)
                } catch (e: Exception) {
                    val sourceName = animeSourceMapping[it.source] ?: it.source.toString()
                    errors.add(Date() to "${it.title} [$sourceName]: ${e.message}")
                }

                restoreProgress.incrementAndGet()
                notifier.showRestoreProgress(it.title, restoreProgress.get(), restoreAmount, isSync)
            }
    }

    private fun CoroutineScope.restoreManga(
        backupMangas: List<BackupManga>,
        backupMangaCategories: List<BackupCategory>,
    ) = launch {
        mangaRestorer.sortByNew(backupMangas)
            .forEach {
                ensureActive()

                try {
                    mangaRestorer.restore(it, backupMangaCategories)
                } catch (e: Exception) {
                    val sourceName = mangaSourceMapping[it.source] ?: it.source.toString()
                    errors.add(Date() to "${it.title} [$sourceName]: ${e.message}")
                }

                restoreProgress.incrementAndGet()
                notifier.showRestoreProgress(it.title, restoreProgress.get(), restoreAmount, isSync)
            }
    }

    private fun CoroutineScope.restoreAppPreferences(
        preferences: List<BackupPreference>,
        categories: List<BackupCategory>?,
    ) = launch {
        ensureActive()
        preferenceRestorer.restoreApp(
            preferences,
            categories,
        )

        restoreProgress.incrementAndGet()
        notifier.showRestoreProgress(
            context.stringResource(MR.strings.app_settings),
            restoreProgress.get(),
            restoreAmount,
            isSync,
        )
    }

    private fun CoroutineScope.restoreSourcePreferences(preferences: List<BackupSourcePreferences>) = launch {
        ensureActive()
        preferenceRestorer.restoreSource(preferences)

        restoreProgress.incrementAndGet()
        notifier.showRestoreProgress(
            context.stringResource(MR.strings.source_settings),
            restoreProgress.get(),
            restoreAmount,
            isSync,
        )
    }

    private fun CoroutineScope.restoreExtensionStores(
        backupAnimeExtensionStores: List<BackupExtensionStore>,
        backupMangaExtensionRepo: List<BackupExtensionRepos>,
    ) = launch {
        backupAnimeExtensionStores
            .forEach {
                ensureActive()

                try {
                    animeExtensionStoreRestorer(it)
                } catch (e: Exception) {
                    errors.add(Date() to "Error Adding Anime Repo: ${it.name} : ${e.message}")
                }

                restoreProgress.incrementAndGet()
                notifier.showRestoreProgress(
                    context.stringResource(MR.strings.extensionStores),
                    restoreProgress.get(),
                    restoreAmount,
                    isSync,
                )
            }

        backupMangaExtensionRepo
            .forEach {
                ensureActive()

                try {
                    mangaExtensionRepoRestorer(it)
                } catch (e: Exception) {
                    errors.add(Date() to "Error Adding Manga Repo: ${it.name} : ${e.message}")
                }

                restoreProgress.incrementAndGet()
                notifier.showRestoreProgress(
                    context.stringResource(MR.strings.extensionRepo_settings),
                    restoreProgress.get(),
                    restoreAmount,
                    isSync,
                )
            }
    }

    private fun CoroutineScope.restoreCustomButtons(customButtons: List<BackupCustomButtons>) = launch {
        ensureActive()
        customButtonRestorer(customButtons)

        restoreProgress.incrementAndGet()
        notifier.showRestoreProgress(
            context.stringResource(AYMR.strings.custom_button_settings),
            restoreProgress.get(),
            restoreAmount,
            isSync,
        )
    }

    private fun CoroutineScope.restoreExtensions(extensions: List<BackupExtension>) = launch {
        ensureActive()
        extensionsRestorer.restoreExtensions(extensions)

        restoreProgress.incrementAndGet()
        notifier.showRestoreProgress(
            // Its own name: it reported under the source settings label, so the bar said the wrong
            // step was running while the extensions were being restored.
            context.stringResource(MR.strings.label_extensions),
            restoreProgress.get(),
            restoreAmount,
            isSync,
        )
    }

    private fun writeErrorLog(): File {
        try {
            if (errors.isNotEmpty()) {
                val file = context.createFileInCacheDir("aniyomi_restore_error.txt")
                val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())

                file.bufferedWriter().use { out ->
                    errors.forEach { (date, message) ->
                        out.write("[${sdf.format(date)}] $message\n")
                    }
                }
                return file
            }
        } catch (e: Exception) {
            // Empty
        }
        return File("")
    }
}
