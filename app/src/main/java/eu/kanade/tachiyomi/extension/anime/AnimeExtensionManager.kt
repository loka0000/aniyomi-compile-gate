package eu.kanade.tachiyomi.extension.anime

import android.content.Context
import android.graphics.drawable.Drawable
import eu.kanade.domain.extension.anime.interactor.TrustAnimeExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionLoadError
import eu.kanade.tachiyomi.extension.ExtensionUpdateNotifier
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.anime.api.AnimeExtensionApi
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.anime.model.AnimeLoadResult
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionInstallReceiver
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionInstaller
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionLoader
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale

/**
 * The manager of anime extensions installed as another apk which extend the available sources. It handles
 * the retrieval of remotely available anime extensions as well as installing, updating and removing them.
 * To avoid malicious distribution, every anime extension must be signed and it will only be loaded if its
 * signature is trusted, otherwise the user will be prompted with a warning to trust it before being
 * loaded.
 *
 * @param context The application context.
 * @param preferences The application preferences.
 */
class AnimeExtensionManager(
    private val context: Context,
    private val preferences: SourcePreferences = Injekt.get(),
    private val trustExtension: TrustAnimeExtension = Injekt.get(),
) {

    val scope = CoroutineScope(SupervisorJob())

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    /**
     * API where all the available anime extensions can be found.
     */
    private val api = AnimeExtensionApi()

    /**
     * The installer which installs, updates and uninstalls the anime extensions.
     */
    private val installer by lazy { AnimeExtensionInstaller(context) }

    private val iconMap = mutableMapOf<String, Drawable>()

    private val installedExtensionsMapFlow = MutableStateFlow(emptyMap<String, AnimeExtension.Installed>())
    val installedExtensionsFlow = installedExtensionsMapFlow.mapExtensions(scope)

    private val availableExtensionsMapFlow = MutableStateFlow(emptyMap<String, AnimeExtension.Available>())
    val availableExtensionsFlow = availableExtensionsMapFlow.mapExtensions(scope)

    private val untrustedExtensionsMapFlow = MutableStateFlow(emptyMap<String, AnimeExtension.Untrusted>())
    val untrustedExtensionsFlow = untrustedExtensionsMapFlow.mapExtensions(scope)

    /**
     * The installed extensions that could not be loaded, with the reason each one gives.
     *
     * Kept apart from the loaded ones because nothing may use them as a source, and kept at all
     * because the installed list is the only place that offers remove: an extension that fails to
     * load has to appear there, or it can never be taken off.
     */
    private val failedExtensionsMapFlow = MutableStateFlow(emptyMap<String, AnimeLoadResult.Error>())
    val failedExtensionsFlow: StateFlow<Map<String, AnimeLoadResult.Error>> = failedExtensionsMapFlow.asStateFlow()

    /**
     * The extensions the app is set not to load - content for adults, with that switch off.
     *
     * They are not broken and must not be drawn as broken: turning a setting off does not make his
     * working extensions fail. They have a state of their own, with the reason and nothing to press.
     */
    private val disabledExtensionsMapFlow = MutableStateFlow(emptyMap<String, AnimeLoadResult.Error>())
    val disabledExtensionsFlow: StateFlow<Map<String, AnimeLoadResult.Error>> = disabledExtensionsMapFlow.asStateFlow()

    init {
        initAnimeExtensions()
        AnimeExtensionInstallReceiver(AnimeInstallationListener()).register(context)
        // The switch acts when it is touched. The loader read it once per process, and nothing here
        // watched it: turning it on did nothing until a restart, and turning it off left the sources
        // that were already registered answering for the rest of the session.
        scope.launch {
            preferences.showNsfwSource().changes().collect { initAnimeExtensions() }
        }
    }

    private var subLanguagesEnabledOnFirstRun = preferences.enabledLanguages().isSet()

    fun getExtensionPackage(sourceId: Long): String? {
        return installedExtensionsFlow.value.find { extension ->
            extension.sources.any { it.id == sourceId }
        }
            ?.pkgName
    }

    fun getExtensionPackageAsFlow(sourceId: Long): Flow<String?> {
        return installedExtensionsFlow.map { extensions ->
            extensions.find { extension ->
                extension.sources.any { it.id == sourceId }
            }
                ?.pkgName
        }
    }

    fun getAppIconForSource(sourceId: Long): Drawable? {
        // The installed map is the first answer, and it is not always there yet: right after an
        // install the package is on the phone while the map has not caught up, and the row drew the
        // generic icon for a source whose logo was sitting in the package. The store's own list names
        // the package that owns a source id as well, and it is filled from the moment the repository
        // is read - so a source whose package the installed map does not name yet is still resolved,
        // and the row gets its real logo on the first draw instead of after a restart.
        val pkgName = installedExtensionsMapFlow.value.values
            .find { ext ->
                ext.sources.any { it.id == sourceId }
            }
            ?.pkgName
            ?: availableExtensionsMapFlow.value.values
                .find { ext ->
                    ext.sources.any { it.id == sourceId }
                }
                ?.pkgName
            ?: return null

        iconMap[pkgName]?.let { return it }
        // An extension whose package info or application info cannot be read has no icon to give,
        // and this used to throw out of the manager for one bad package.
        val appInfo = AnimeExtensionLoader.getAnimeExtensionPackageInfoFromPkgName(context, pkgName)
            ?.applicationInfo
            ?: run {
                logcat(LogPriority.WARN) { "anime extension $pkgName has no package info to read an icon from" }
                return null
            }
        return appInfo.loadIcon(context.packageManager).also { iconMap[pkgName] = it }
    }

    private var availableAnimeExtensionsSourcesData: Map<Long, StubAnimeSource> = emptyMap()

    private fun setupAvailableAnimeExtensionsSourcesDataMap(
        animeextensions: List<AnimeExtension.Available>,
    ) {
        if (animeextensions.isEmpty()) return
        availableAnimeExtensionsSourcesData = animeextensions
            .flatMap { ext -> ext.sources.map { it.toStubSource() } }
            .associateBy { it.id }
    }

    fun getSourceData(id: Long) = availableAnimeExtensionsSourcesData[id]

    /**
     * Loads and registers the installed animeextensions.
     */
    private fun initAnimeExtensions() {
        val animeextensions = AnimeExtensionLoader.loadExtensions(context)

        installedExtensionsMapFlow.value = animeextensions
            .filterIsInstance<AnimeLoadResult.Success>()
            .associate { it.extension.pkgName to it.extension }

        untrustedExtensionsMapFlow.value = animeextensions
            .filterIsInstance<AnimeLoadResult.Untrusted>()
            .associate { it.extension.pkgName to it.extension }

        // An event with no package name in it is not a row: there is nothing there to remove.
        val loadErrors = animeextensions
            .filterIsInstance<AnimeLoadResult.Error>()
            .filter { it.pkgName.isNotBlank() }
        // What the switch turns off is not a failure, and it is not drawn as one.
        failedExtensionsMapFlow.value = loadErrors
            .filterNot { it.reason == ExtensionLoadError.NSFW }
            .associateBy { it.pkgName }
        disabledExtensionsMapFlow.value = loadErrors
            .filter { it.reason == ExtensionLoadError.NSFW }
            .associateBy { it.pkgName }

        _isInitialized.value = true
    }

    /**
     * Finds the available anime extensions in the [api] and updates [availableExtensionsMapFlow].
     */
    suspend fun findAvailableExtensions() {
        val extensions: List<AnimeExtension.Available> = try {
            api.findExtensions()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            withUIContext { context.toast(MR.strings.extension_api_error) }
            emptyList()
        }

        enableAdditionalSubLanguages(extensions)

        availableExtensionsMapFlow.value = extensions.associateBy { it.pkgName }
        updatedInstalledAnimeExtensionsStatuses(extensions)
        setupAvailableAnimeExtensionsSourcesDataMap(extensions)
    }

    /**
     * Enables the additional sub-languages in the app first run. This addresses
     * the issue where users still need to enable some specific languages even when
     * the device language is inside that major group. As an example, if a user
     * has a zh device language, the app will also enable zh-Hans and zh-Hant.
     *
     * If the user have already changed the enabledLanguages preference value once,
     * the new languages will not be added to respect the user enabled choices.
     */
    private fun enableAdditionalSubLanguages(animeextensions: List<AnimeExtension.Available>) {
        if (subLanguagesEnabledOnFirstRun || animeextensions.isEmpty()) {
            return
        }

        // Use the source lang as some aren't present on the animeextension level.
        val availableLanguages = animeextensions
            .flatMap(AnimeExtension.Available::sources)
            .distinctBy(AnimeExtension.Available.AnimeSource::lang)
            .map(AnimeExtension.Available.AnimeSource::lang)

        val deviceLanguage = Locale.getDefault().language
        val defaultLanguages = preferences.enabledLanguages().defaultValue()
        val languagesToEnable = availableLanguages.filter {
            it != deviceLanguage && it.startsWith(deviceLanguage)
        }

        preferences.enabledLanguages().set(defaultLanguages + languagesToEnable)
        subLanguagesEnabledOnFirstRun = true
    }

    /**
     * Sets the update field of the installed animeextensions with the given [availableExtensions].
     *
     * @param availableExtensions The list of animeextensions given by the [api].
     */
    private fun updatedInstalledAnimeExtensionsStatuses(
        availableExtensions: List<AnimeExtension.Available>,
    ) {
        if (availableExtensions.isEmpty()) {
            preferences.animeExtensionUpdatesCount().set(0)
            return
        }

        val installedExtensionsMap = installedExtensionsMapFlow.value.toMutableMap()
        var changed = false

        for ((pkgName, extension) in installedExtensionsMap) {
            val availableExt = availableExtensions.find { it.pkgName == pkgName }

            if (availableExt == null && !extension.isObsolete) {
                installedExtensionsMap[pkgName] = extension.copy(isObsolete = true)
                changed = true
            } else if (availableExt != null) {
                val hasUpdate = extension.updateExists(availableExt)
                if (extension.hasUpdate != hasUpdate) {
                    installedExtensionsMap[pkgName] = extension.copy(
                        hasUpdate = hasUpdate,
                        store = availableExt.store,
                    )
                } else {
                    installedExtensionsMap[pkgName] = extension.copy(
                        store = availableExt.store,
                    )
                }
                changed = true
            }
        }
        if (changed) {
            installedExtensionsMapFlow.value = installedExtensionsMap
        }
        updatePendingUpdatesCount()
    }

    /**
     * Returns a flow of the installation process for the given anime extension. It will complete
     * once the anime extension is installed or throws an error. The process will be canceled if
     * unsubscribed before its completion.
     *
     * @param extension The anime extension to be installed.
     */
    fun installExtension(extension: AnimeExtension.Available): Flow<InstallStep> {
        return installer.downloadAndInstall(extension.apkUrl, extension)
    }

    /**
     * The update of an installed extension, or null when there is nothing to update it to.
     *
     * It answered an empty flow in that case, so a press that came before the available list had
     * been read did nothing at all: no progress, no error, nothing on the screen.
     */
    fun updateExtension(extension: AnimeExtension.Installed): Flow<InstallStep>? {
        val availableExt = availableExtensionsMapFlow.value[extension.pkgName] ?: return null
        return installExtension(availableExt)
    }

    fun cancelInstallUpdateExtension(extension: AnimeExtension) {
        installer.cancelInstall(extension.pkgName)
    }

    /**
     * Sets to "installing" status of an anime extension installation.
     *
     * @param downloadId The id of the download.
     */
    fun setInstalling(downloadId: Long) {
        installer.updateInstallStep(downloadId, InstallStep.Installing)
    }

    fun updateInstallStep(downloadId: Long, step: InstallStep) {
        installer.updateInstallStep(downloadId, step)
    }

    /**
     * Uninstalls the anime extension that matches the given package name.
     *
     * @param extension The extension to uninstall.
     */

    /** @return false when the uninstall could not be started. */
    fun uninstallExtension(extension: AnimeExtension): Boolean = uninstallExtension(extension.pkgName)

    /** The same, for an extension that never loaded: there is only a package name to remove. */
    fun uninstallExtension(pkgName: String): Boolean {
        return installer.uninstallApk(pkgName)
    }

    /**
     * Adds the given extension to the list of trusted extensions. It also loads in background the
     * now trusted extensions.
     *
     * @param extension the extension to trust
     */
    suspend fun trust(extension: AnimeExtension.Untrusted) {
        untrustedExtensionsMapFlow.value[extension.pkgName] ?: return

        trustExtension.trust(extension.pkgName, extension.versionCode, extension.signatureHash)

        untrustedExtensionsMapFlow.value -= extension.pkgName

        AnimeExtensionLoader.loadExtensionFromPkgName(context, extension.pkgName)
            .let { it as? AnimeLoadResult.Success }
            ?.let { registerNewExtension(it.extension) }
    }

    /**
     * Registers the given anime extension in this and the source managers.
     *
     * @param extension The anime extension to be registered.
     */
    private fun registerNewExtension(extension: AnimeExtension.Installed) {
        // An extension that loads is not a broken one any more, whichever way it came back: an
        // update that fixed it left the old broken row in the list, and its X uninstalled the
        // working extension.
        clearLoadFailure(extension.pkgName)
        // A package that arrives now can bring a new logo with it, so the icon read for its name is
        // dropped: without this the row kept the icon of whatever version was on the phone first, for
        // as long as the process lived.
        iconMap.remove(extension.pkgName)
        installedExtensionsMapFlow.value += extension
    }

    /**
     * Registers the given updated anime extension in this and the source managers previously removing
     * the outdated ones.
     *
     * @param extension The anime extension to be registered.
     */
    private fun registerUpdatedExtension(extension: AnimeExtension.Installed) {
        clearLoadFailure(extension.pkgName)
        // An update replaces the package, so it replaces the logo too: the icon read for the old
        // version is dropped here rather than drawn for the rest of the process.
        iconMap.remove(extension.pkgName)
        installedExtensionsMapFlow.value += extension
    }

    /**
     * Unregisters the animeextension in this and the source managers given its package name. Note this
     * method is called for every uninstalled application in the system.
     *
     * @param pkgName The package name of the uninstalled application.
     */
    private fun unregisterAnimeExtension(pkgName: String) {
        iconMap.remove(pkgName)
        installedExtensionsMapFlow.value -= pkgName
        untrustedExtensionsMapFlow.value -= pkgName
        // The row goes with the package: a broken one left behind stays on the list until the next
        // start, and its X then presses a package that is already gone.
        clearLoadFailure(pkgName)
    }

    /** Records that a package is installed and cannot be loaded, as the list will draw it. */
    private fun recordLoadFailure(error: AnimeLoadResult.Error) {
        if (error.pkgName.isBlank()) return
        if (error.reason == ExtensionLoadError.NSFW) {
            disabledExtensionsMapFlow.value = disabledExtensionsMapFlow.value + (error.pkgName to error)
            return
        }
        failedExtensionsMapFlow.value = failedExtensionsMapFlow.value + (error.pkgName to error)
    }

    /** Forgets a package's broken row, because it loads now or it is gone. */
    private fun clearLoadFailure(pkgName: String) {
        if (pkgName.isBlank()) return
        failedExtensionsMapFlow.value = failedExtensionsMapFlow.value - pkgName
        disabledExtensionsMapFlow.value = disabledExtensionsMapFlow.value - pkgName
    }

    /**
     * Listener which receives events of the anime extensions being installed, updated or removed.
     */
    private inner class AnimeInstallationListener : AnimeExtensionInstallReceiver.Listener {

        override fun onExtensionInstalled(extension: AnimeExtension.Installed) {
            registerNewExtension(extension.withUpdateCheck())
            updatePendingUpdatesCount()
        }

        override fun onExtensionUpdated(extension: AnimeExtension.Installed) {
            registerUpdatedExtension(extension.withUpdateCheck())
            updatePendingUpdatesCount()
        }

        override fun onExtensionUntrusted(extension: AnimeExtension.Untrusted) {
            installedExtensionsMapFlow.value -= extension.pkgName
            untrustedExtensionsMapFlow.value += extension
            // Untrusted is not broken: it has its own row, with its own way to be trusted.
            clearLoadFailure(extension.pkgName)
            updatePendingUpdatesCount()
        }

        override fun onExtensionFailedToLoad(error: AnimeLoadResult.Error) {
            installedExtensionsMapFlow.value -= error.pkgName
            untrustedExtensionsMapFlow.value -= error.pkgName
            recordLoadFailure(error)
            updatePendingUpdatesCount()
        }

        override fun onPackageUninstalled(pkgName: String) {
            AnimeExtensionLoader.uninstallPrivateExtension(context, pkgName)
            unregisterAnimeExtension(pkgName)
            updatePendingUpdatesCount()
        }
    }

    /**
     * AnimeExtension method to set the update field of an installed anime extension.
     */
    private fun AnimeExtension.Installed.withUpdateCheck(): AnimeExtension.Installed {
        return if (updateExists()) {
            copy(hasUpdate = true)
        } else {
            this
        }
    }

    private fun AnimeExtension.Installed.updateExists(
        availableExtension: AnimeExtension.Available? = null,
    ): Boolean {
        val availableExt = availableExtension
            ?: availableExtensionsMapFlow.value[pkgName]
            ?: return false

        return (availableExt.versionCode > versionCode || availableExt.libVersion > libVersion)
    }

    private fun updatePendingUpdatesCount() {
        val pendingUpdateCount = installedExtensionsMapFlow.value.values.count { it.hasUpdate }
        preferences.animeExtensionUpdatesCount().set(pendingUpdateCount)
        if (pendingUpdateCount == 0) {
            ExtensionUpdateNotifier(context).dismiss()
        }
    }

    private operator fun <T : AnimeExtension> Map<String, T>.plus(extension: T) = plus(extension.pkgName to extension)

    private fun <T : AnimeExtension> StateFlow<Map<String, T>>.mapExtensions(
        scope: CoroutineScope,
    ): StateFlow<List<T>> {
        return map { it.values.toList() }.stateIn(scope, SharingStarted.Lazily, value.values.toList())
    }
}
