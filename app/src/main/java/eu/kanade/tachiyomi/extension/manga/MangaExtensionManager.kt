package eu.kanade.tachiyomi.extension.manga

import android.content.Context
import android.graphics.drawable.Drawable
import eu.kanade.domain.extension.manga.interactor.TrustMangaExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionLoadError
import eu.kanade.tachiyomi.extension.ExtensionUpdateNotifier
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.manga.api.MangaExtensionApi
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.extension.manga.model.MangaLoadResult
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionInstallReceiver
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionInstaller
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionLoader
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
import tachiyomi.domain.source.manga.model.StubMangaSource
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale

/**
 * The manager of extensions installed as another apk which extend the available sources. It handles
 * the retrieval of remotely available extensions as well as installing, updating and removing them.
 * To avoid malicious distribution, every extension must be signed and it will only be loaded if its
 * signature is trusted, otherwise the user will be prompted with a warning to trust it before being
 * loaded.
 */
class MangaExtensionManager(
    private val context: Context,
    private val preferences: SourcePreferences = Injekt.get(),
    private val trustExtension: TrustMangaExtension = Injekt.get(),
) {

    val scope = CoroutineScope(SupervisorJob())

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    /**
     * API where all the available extensions can be found.
     */
    private val api = MangaExtensionApi()

    /**
     * The installer which installs, updates and uninstalls the extensions.
     */
    private val installer by lazy { MangaExtensionInstaller(context) }

    private val iconMap = mutableMapOf<String, Drawable>()

    private val installedExtensionsMapFlow = MutableStateFlow(emptyMap<String, MangaExtension.Installed>())
    val installedExtensionsFlow = installedExtensionsMapFlow.mapExtensions(scope)

    private val availableExtensionsMapFlow = MutableStateFlow(emptyMap<String, MangaExtension.Available>())
    val availableExtensionsFlow = availableExtensionsMapFlow.mapExtensions(scope)

    private val untrustedExtensionsMapFlow = MutableStateFlow(emptyMap<String, MangaExtension.Untrusted>())
    val untrustedExtensionsFlow = untrustedExtensionsMapFlow.mapExtensions(scope)

    /**
     * The installed extensions that could not be loaded, with the reason each one gives.
     *
     * Kept apart from the loaded ones because nothing may use them as a source, and kept at all
     * because the installed list is the only place that offers remove: an extension that fails to
     * load has to appear there, or it can never be taken off.
     */
    private val failedExtensionsMapFlow = MutableStateFlow(emptyMap<String, MangaLoadResult.Error>())
    val failedExtensionsFlow: StateFlow<Map<String, MangaLoadResult.Error>> = failedExtensionsMapFlow.asStateFlow()

    /**
     * The extensions the app is set not to load - content for adults, with that switch off.
     *
     * They are not broken and must not be drawn as broken: turning a setting off does not make his
     * working extensions fail. They have a state of their own, with the reason and nothing to press.
     */
    private val disabledExtensionsMapFlow = MutableStateFlow(emptyMap<String, MangaLoadResult.Error>())
    val disabledExtensionsFlow: StateFlow<Map<String, MangaLoadResult.Error>> = disabledExtensionsMapFlow.asStateFlow()

    init {
        initExtensions()
        MangaExtensionInstallReceiver(InstallationListener()).register(context)
        // The switch acts when it is touched, the same as the anime manager's: the loader read it
        // once per process and nothing watched it.
        scope.launch {
            preferences.showNsfwSource().changes().collect { initExtensions() }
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
        // install the package is on the phone while the map has not caught up. The store's own list
        // names the package that owns a source id as well, and it is filled from the moment the
        // repository is read, so the row gets its real logo on the first draw instead of the generic.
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
        // A package whose information cannot be read has no icon to give. This used to force-unwrap
        // it, so one unreadable package threw out of the manager for every row that asked.
        val appInfo = MangaExtensionLoader.getMangaExtensionPackageInfoFromPkgName(context, pkgName)
            ?.applicationInfo
            ?: run {
                logcat(LogPriority.WARN) { "manga extension $pkgName has no package info to read an icon from" }
                return null
            }
        return appInfo.loadIcon(context.packageManager).also { iconMap[pkgName] = it }
    }

    private var availableExtensionsSourcesData: Map<Long, StubMangaSource> = emptyMap()

    private fun setupAvailableExtensionsSourcesDataMap(extensions: List<MangaExtension.Available>) {
        if (extensions.isEmpty()) return
        availableExtensionsSourcesData = extensions
            .flatMap { ext -> ext.sources.map { it.toStubSource() } }
            .associateBy { it.id }
    }

    fun getSourceData(id: Long) = availableExtensionsSourcesData[id]

    /**
     * Loads and registers the installed extensions.
     */
    private fun initExtensions() {
        val extensions = MangaExtensionLoader.loadMangaExtensions(context)

        installedExtensionsMapFlow.value = extensions
            .filterIsInstance<MangaLoadResult.Success>()
            .associate { it.extension.pkgName to it.extension }

        untrustedExtensionsMapFlow.value = extensions
            .filterIsInstance<MangaLoadResult.Untrusted>()
            .associate { it.extension.pkgName to it.extension }

        // An event with no package name in it is not a row: there is nothing there to remove.
        val loadErrors = extensions
            .filterIsInstance<MangaLoadResult.Error>()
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
     * Finds the available extensions in the [api] and updates [availableExtensionsMapFlow].
     */
    suspend fun findAvailableExtensions() {
        val extensions: List<MangaExtension.Available> = try {
            api.findExtensions()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            withUIContext { context.toast(MR.strings.extension_api_error) }
            emptyList()
        }

        enableAdditionalSubLanguages(extensions)

        availableExtensionsMapFlow.value = extensions.associateBy { it.pkgName }
        updatedInstalledExtensionsStatuses(extensions)
        setupAvailableExtensionsSourcesDataMap(extensions)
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
    private fun enableAdditionalSubLanguages(extensions: List<MangaExtension.Available>) {
        if (subLanguagesEnabledOnFirstRun || extensions.isEmpty()) {
            return
        }

        // Use the source lang as some aren't present on the extension level.
        val availableLanguages = extensions
            .flatMap(MangaExtension.Available::sources)
            .distinctBy(MangaExtension.Available.MangaSource::lang)
            .map(MangaExtension.Available.MangaSource::lang)

        val deviceLanguage = Locale.getDefault().language
        val defaultLanguages = preferences.enabledLanguages().defaultValue()
        val languagesToEnable = availableLanguages.filter {
            it != deviceLanguage && it.startsWith(deviceLanguage)
        }

        preferences.enabledLanguages().set(defaultLanguages + languagesToEnable)
        subLanguagesEnabledOnFirstRun = true
    }

    /**
     * Sets the update field of the installed extensions with the given [availableExtensions].
     *
     * @param availableExtensions The list of extensions given by the [api].
     */
    private fun updatedInstalledExtensionsStatuses(
        availableExtensions: List<MangaExtension.Available>,
    ) {
        if (availableExtensions.isEmpty()) {
            preferences.mangaExtensionUpdatesCount().set(0)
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
                        repoUrl = availableExt.repoUrl,
                    )
                } else {
                    installedExtensionsMap[pkgName] = extension.copy(
                        repoUrl = availableExt.repoUrl,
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
     * Returns a flow of the installation process for the given extension. It will complete
     * once the extension is installed or throws an error. The process will be canceled if
     * unsubscribed before its completion.
     *
     * @param extension The extension to be installed.
     */
    fun installExtension(extension: MangaExtension.Available): Flow<InstallStep> {
        return installer.downloadAndInstall(api.getApkUrl(extension), extension)
    }

    /**
     * The update of an installed extension, or null when there is nothing to update it to.
     *
     * It answered an empty flow in that case, so a press that came before the available list had
     * been read did nothing at all: no progress, no error, nothing on the screen.
     */
    fun updateExtension(extension: MangaExtension.Installed): Flow<InstallStep>? {
        val availableExt = availableExtensionsMapFlow.value[extension.pkgName] ?: return null
        return installExtension(availableExt)
    }

    fun cancelInstallUpdateExtension(extension: MangaExtension) {
        installer.cancelInstall(extension.pkgName)
    }

    /**
     * Sets to "installing" status of an extension installation.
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
     * Uninstalls the extension that matches the given package name.
     *
     * @param extension The extension to uninstall.
     */

    /** @return false when the uninstall could not be started. */
    fun uninstallExtension(extension: MangaExtension): Boolean = uninstallExtension(extension.pkgName)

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
    suspend fun trust(extension: MangaExtension.Untrusted) {
        untrustedExtensionsMapFlow.value[extension.pkgName] ?: return

        trustExtension.trust(extension.pkgName, extension.versionCode, extension.signatureHash)

        untrustedExtensionsMapFlow.value -= extension.pkgName

        MangaExtensionLoader.loadMangaExtensionFromPkgName(context, extension.pkgName)
            .let { it as? MangaLoadResult.Success }
            ?.let { registerNewExtension(it.extension) }
    }

    /**
     * Registers the given extension in this and the source managers.
     *
     * @param extension The extension to be registered.
     */
    private fun registerNewExtension(extension: MangaExtension.Installed) {
        // An extension that loads is not a broken one any more, whichever way it came back: an
        // update that fixed it left the old broken row in the list, and its X uninstalled the
        // working extension.
        clearLoadFailure(extension.pkgName)
        // A package that arrives now can bring a new logo with it, so the icon read for its name is
        // dropped: without this the row kept the icon of whatever version was on the phone first.
        iconMap.remove(extension.pkgName)
        installedExtensionsMapFlow.value += extension
    }

    /**
     * Registers the given updated extension in this and the source managers previously removing
     * the outdated ones.
     *
     * @param extension The extension to be registered.
     */
    private fun registerUpdatedExtension(extension: MangaExtension.Installed) {
        clearLoadFailure(extension.pkgName)
        // An update replaces the package, so it replaces the logo too.
        iconMap.remove(extension.pkgName)
        installedExtensionsMapFlow.value += extension
    }

    /**
     * Unregisters the extension in this and the source managers given its package name. Note this
     * method is called for every uninstalled application in the system.
     *
     * @param pkgName The package name of the uninstalled application.
     */
    private fun unregisterExtension(pkgName: String) {
        iconMap.remove(pkgName)
        installedExtensionsMapFlow.value -= pkgName
        untrustedExtensionsMapFlow.value -= pkgName
        // The row goes with the package: a broken one left behind stays on the list until the next
        // start, and its X then presses a package that is already gone.
        clearLoadFailure(pkgName)
    }

    /** Records that a package is installed and cannot be loaded, as the list will draw it. */
    private fun recordLoadFailure(error: MangaLoadResult.Error) {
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
     * Listener which receives events of the extensions being installed, updated or removed.
     */
    private inner class InstallationListener : MangaExtensionInstallReceiver.Listener {

        override fun onExtensionInstalled(extension: MangaExtension.Installed) {
            registerNewExtension(extension.withUpdateCheck())
            updatePendingUpdatesCount()
        }

        override fun onExtensionUpdated(extension: MangaExtension.Installed) {
            registerUpdatedExtension(extension.withUpdateCheck())
            updatePendingUpdatesCount()
        }

        override fun onExtensionUntrusted(extension: MangaExtension.Untrusted) {
            installedExtensionsMapFlow.value -= extension.pkgName
            untrustedExtensionsMapFlow.value += extension
            // Untrusted is not broken: it has its own row, with its own way to be trusted.
            clearLoadFailure(extension.pkgName)
            updatePendingUpdatesCount()
        }

        override fun onExtensionFailedToLoad(error: MangaLoadResult.Error) {
            installedExtensionsMapFlow.value -= error.pkgName
            untrustedExtensionsMapFlow.value -= error.pkgName
            recordLoadFailure(error)
            updatePendingUpdatesCount()
        }

        override fun onPackageUninstalled(pkgName: String) {
            MangaExtensionLoader.uninstallPrivateExtension(context, pkgName)
            unregisterExtension(pkgName)
            updatePendingUpdatesCount()
        }
    }

    /**
     * Extension method to set the update field of an installed extension.
     */
    private fun MangaExtension.Installed.withUpdateCheck(): MangaExtension.Installed {
        return if (updateExists()) {
            copy(hasUpdate = true)
        } else {
            this
        }
    }

    private fun MangaExtension.Installed.updateExists(
        availableExtension: MangaExtension.Available? = null,
    ): Boolean {
        val availableExt = availableExtension
            ?: availableExtensionsMapFlow.value[pkgName]
            ?: return false

        return (availableExt.versionCode > versionCode || availableExt.libVersion > libVersion)
    }

    private fun updatePendingUpdatesCount() {
        val pendingUpdateCount = installedExtensionsMapFlow.value.values.count { it.hasUpdate }
        preferences.mangaExtensionUpdatesCount().set(pendingUpdateCount)
        if (pendingUpdateCount == 0) {
            ExtensionUpdateNotifier(context).dismiss()
        }
    }

    private operator fun <T : MangaExtension> Map<String, T>.plus(extension: T) = plus(extension.pkgName to extension)

    private fun <T : MangaExtension> StateFlow<Map<String, T>>.mapExtensions(
        scope: CoroutineScope,
    ): StateFlow<List<T>> {
        return map { it.values.toList() }.stateIn(scope, SharingStarted.Lazily, value.values.toList())
    }
}
