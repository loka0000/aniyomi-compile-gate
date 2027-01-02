package eu.kanade.tachiyomi.cloudstream

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.PROVIDER_STATUS_DOWN
import eu.kanade.tachiyomi.animesource.AnimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import logcat.logcat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * CloudStream repositories, beside Aniyomi's own extensions and never inside them.
 *
 * A repository link is pasted, its manifest is read, and each plugin it lists is downloaded into a
 * folder of the bridge's own, loaded by its own classloader, and turned into one source per provider
 * it registers. Nothing here touches Aniyomi's extension manager, its installed-extension list or
 * its settings: a bridge source is a source like any other once it exists, and when the bridge is
 * turned off or its plugins are removed, the sources simply stop existing.
 */
object CloudStreamBridge {

    private const val PLUGIN_FOLDER = "cloudstream-plugins"
    private const val USER_AGENT = "Aniyomi CloudStream bridge"

    private val context: Context get() = Injekt.get<Application>()

    private val preferences by lazy { CloudStreamPreferences(Injekt.get()) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private val _sources = MutableStateFlow<List<AnimeSource>>(emptyList())

    /** Every provider of every installed plugin, as sources the app can use. */
    val sources: StateFlow<List<AnimeSource>> = _sources.asStateFlow()

    private val _iconUrls = MutableStateFlow<Map<Long, String>>(emptyMap())

    /**
     * Each provider's icon url by source id.
     *
     * The browse page draws a source it read off the database - an id, a name and a language - and
     * not the provider object, so asking that row to cast itself back to [CloudStreamSource] answered
     * nothing and every provider kept the default book. An extension's icon is looked up by id for
     * the same reason; this is the bridge's half of that lookup.
     */
    val iconUrls: StateFlow<Map<Long, String>> = _iconUrls.asStateFlow()

    private val _repositories = MutableStateFlow<List<CloudStreamRepo>>(emptyList())
    val repositories: StateFlow<List<CloudStreamRepo>> = _repositories.asStateFlow()

    private val _installed = MutableStateFlow<List<InstalledCloudStreamPlugin>>(emptyList())

    /** Why a repository's plugin list could not be read, by repository url. */
    private val _pluginFailures = MutableStateFlow<Map<String, PluginProblem>>(emptyMap())
    val pluginFailures: StateFlow<Map<String, PluginProblem>> = _pluginFailures

    /** The repository whose plugin list is being read right now, or null. */
    private val _readingRepository = MutableStateFlow<String?>(null)
    val readingRepository: StateFlow<String?> = _readingRepository
    val installed: StateFlow<List<InstalledCloudStreamPlugin>> = _installed.asStateFlow()

    private val _providerCounts = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** How many providers each installed plugin registered, by internal name. */
    val providerCounts: StateFlow<Map<String, Int>> = _providerCounts.asStateFlow()

    private val _loadProblems = MutableStateFlow<Map<String, PluginProblem>>(emptyMap())

    /** Why a plugin registered nothing, by internal name. Empty for a plugin that loaded. */
    val loadProblems: StateFlow<Map<String, PluginProblem>> = _loadProblems.asStateFlow()

    private var started = false

    /**
     * Repositories already asked for their icons in this run, so a dead one is asked once. Two reloads
     * can run at the same time, and a plain set let both of them ask the same repository.
     */
    private val iconRepositoriesTried: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Held while the installed plugins are read, changed and written back. An install, a removal and
     * the icon backfill all rewrite the same list, and a write built on a stale read loses whatever
     * the other one added.
     */
    private val pluginsLock = Any()

    val isEnabled: Boolean get() = preferences.enabled().get()

    /** Reads what was saved and loads what is installed. Safe to call more than once. */
    fun start() {
        if (started) return
        started = true
        trackScreen()
        _repositories.value = readRepositories()
        _installed.value = InstalledCloudStreamPlugin.parseList(preferences.plugins().get())
        scope.launch { reload() }
    }

    fun setEnabled(enabled: Boolean) {
        preferences.enabled().set(enabled)
        scope.launch { reload() }
    }

    /** Reads one repository's manifest and remembers it. */
    suspend fun addRepository(url: String): CloudStreamRepositoryResult = withContext(Dispatchers.IO) {
        val typed = url.trim()
        if (typed.isEmpty()) {
            return@withContext CloudStreamRepositoryResult.Failed(
                CloudStreamRepositoryResult.Failed.Cause.NotJson,
            )
        }
        // What he types is not always the manifest's own link: it can be one of CloudStream's short
        // codes («cspr», «megarepo»), one of its install links, or the repository's web page, which is
        // the link its list prints and the one he pasted. Each of those is turned into the file links
        // it could mean, and the first one that parses as a manifest is the repository.
        val input = repositoryInput(typed)
            ?: return@withContext CloudStreamRepositoryResult.Failed(
                CloudStreamRepositoryResult.Failed.Cause.CodeUnknown,
            )
        var lastFailure = CloudStreamRepositoryResult.Failed(
            CloudStreamRepositoryResult.Failed.Cause.NotJson,
        )
        for (candidate in input.urls) {
            val fetched = fetch(candidate)
            if (fetched is Fetch.Failed) {
                lastFailure = CloudStreamRepositoryResult.Failed(fetched.cause, fetched.detail)
                continue
            }
            val text = (fetched as Fetch.Ok).text
            val repo = CloudStreamRepo.parse(candidate, text) ?: continue
            if (repo.pluginLists.isEmpty()) {
                lastFailure = CloudStreamRepositoryResult.Failed(
                    CloudStreamRepositoryResult.Failed.Cause.NoPlugins,
                )
                continue
            }
            // Two addresses for one manifest - a page resolved to HEAD and its install link to
            // refs/heads/master - used to sit in the list as two rows, and the second drew «٠ إضافة»
            // with nothing installable, because the plugins it lists are already held by the first.
            val repositories = readRepositories().filterNot { existing ->
                existing.url == repo.url || sameManifest(existing, repo)
            } + repo
            saveRepositories(repositories)
            _repositories.value = repositories
            // A repository removed and added again in the same run is asked for its plugins' icons
            // again: the record of the ones already asked for outlived the removal.
            iconRepositoriesTried.remove(repo.url)
            return@withContext CloudStreamRepositoryResult.Added(repo)
        }
        // A page was found and no manifest in it, which is a different thing to say than a code that
        // leads nowhere or an address that answered nothing.
        if (input.form == RepositoryInput.Form.Page) {
            CloudStreamRepositoryResult.Failed(CloudStreamRepositoryResult.Failed.Cause.NoManifest)
        } else {
            lastFailure
        }
    }

    /** Whether two rows are the same repository, by what its manifest says rather than by its address. */
    private fun sameManifest(a: CloudStreamRepo, b: CloudStreamRepo): Boolean =
        a.name == b.name && a.pluginLists.sorted() == b.pluginLists.sorted()

    /** What the text in the field turned out to be, and every address it could name. */
    private data class RepositoryInput(
        val urls: List<String>,
        val form: Form,
    ) {
        enum class Form {
            /** A link to a file, an install link, or a short code that led somewhere. */
            Link,

            /** One of CloudStream's short codes. */
            Code,

            /** A repository's own page, whose manifest is a file inside it. */
            Page,
        }
    }

    /**
     * Every address the text in the repository field could mean, the most likely first.
     *
     * CloudStream's own field takes three shapes: a plain http(s) link, one of its install links
     * (`cloudstreamrepo://…` or `https://cs.repo/?…`), and a short code it looks up on cutt.ly - or on
     * py.md for a code written with a leading `!`. It has no handling for a repository's web page,
     * which is the link the published list prints beside each code: that page is HTML, so the field
     * fetched it and refused it as «not a CloudStream repository». A page's manifest is a file in the
     * same repository, so a page link becomes the file links that hold it.
     *
     * A code is resolved by following its one redirect, exactly as CloudStream does, and not from a
     * table written here: the codes are made and changed by the people publishing the repositories.
     * Null means the code itself leads nowhere, which is not the same answer as a repository that
     * could not be read.
     */
    private suspend fun repositoryInput(typed: String): RepositoryInput? {
        val input = typed.trim()
        if (input.isEmpty()) return null
        val unwrapped = when {
            input.startsWith("cloudstreamrepo://", ignoreCase = true) -> input.substringAfter("://")
            input.contains("cs.repo/?") -> runCatching {
                java.net.URLDecoder.decode(input.substringAfter("cs.repo/?"), "UTF-8")
            }.getOrDefault(input.substringAfter("cs.repo/?"))
            else -> input
        }.trim()
        if (unwrapped.isEmpty()) return null
        if (unwrapped.matches(Regex("^[a-zA-Z0-9!_-]+$"))) {
            val landed = shortCodeTarget(unwrapped) ?: return null
            val page = candidatesFor(landed)
            return RepositoryInput(page.first, if (page.second) RepositoryInput.Form.Page else RepositoryInput.Form.Code)
        }
        val page = candidatesFor(unwrapped)
        return RepositoryInput(page.first, if (page.second) RepositoryInput.Form.Page else RepositoryInput.Form.Link)
    }

    /** Where one of CloudStream's short codes leads, or null when it leads nowhere. */
    private fun shortCodeTarget(code: String): String? = runCatching {
        val link = if (code.startsWith("!")) {
            "https://py.md/${code.removePrefix("!")}"
        } else {
            "https://cutt.ly/$code"
        }
        client.newCall(Request.Builder().url(link).header("User-Agent", USER_AGENT).build())
            .execute().use { response ->
                if (!response.isSuccessful) return null
                val landed = response.request.url.toString()
                // A code the shortener does not know answers with its own page, and a link that
                // leads back to the shortener itself is not a repository either.
                if (landed.contains("py.md/404") || landed.removeSuffix("/") == "https://py.md") return null
                if (landed.contains("cutt.ly/404") || landed.removeSuffix("/") == "https://cutt.ly") return null
                landed
            }
    }.getOrNull()

    /**
     * The manifest addresses one link could name, the one it names first, and whether the link was a
     * repository's page rather than a file.
     */
    private fun candidatesFor(link: String): Pair<List<String>, Boolean> {
        val withScheme = if (link.startsWith("http://", true) || link.startsWith("https://", true)) {
            link
        } else {
            "https://$link"
        }
        // A copied address bar carries the page's own query and fragment, and a host written with a
        // capital letter is the same host: neither used to match the page form at all.
        val url = runCatching {
            val uri = java.net.URI(withScheme.trim())
            val host = uri.host?.lowercase()
            if (host == null) {
                withScheme.trim()
            } else {
                java.net.URI(uri.scheme, uri.userInfo, host, uri.port, uri.path, null, null).toString()
            }
        }.getOrDefault(withScheme.trim()).trimEnd('/')
        val github = Regex(
            "^https?://(?:www\\.)?github\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)(?:/(?:blob|raw|tree)/(.+))?$",
        ).find(url) ?: return listOf(url) to false
        val owner = github.groupValues[1]
        val repo = github.groupValues[2].removeSuffix(".git")
        val rest = github.groupValues[3]
        // A file inside the repository is that file, read raw.
        if (rest.isNotEmpty() && !url.contains("/tree/")) {
            return listOf("https://raw.githubusercontent.com/$owner/$repo/$rest") to false
        }
        // The page itself. A repository's manifest sits in the root of the branch it publishes from,
        // or on the `builds` branch the install links point at, or in a folder beside the plugin
        // lists it builds - the three places the repositories on the published list actually keep
        // it. Only the first was tried, so eighteen of that list's pages found nothing.
        return listOf(
            "https://raw.githubusercontent.com/$owner/$repo/HEAD/repo.json",
            "https://raw.githubusercontent.com/$owner/$repo/builds/repo.json",
            "https://raw.githubusercontent.com/$owner/$repo/main/repo.json",
            "https://raw.githubusercontent.com/$owner/$repo/master/repo.json",
            "https://raw.githubusercontent.com/$owner/$repo/HEAD/repo/repo.json",
            "https://cdn.jsdelivr.net/gh/$owner/$repo@HEAD/repo.json",
        ) to true
    }

    /**
     * Takes a repository away, and the plugins that came from it with it.
     *
     * Dropping only the entry left its plugins installed and loaded - their sources stayed in browse
     * and search - while the screen can only draw a plugin under a repository, so they were
     * unreachable and could not be uninstalled from the app at all. A repository owns what came from
     * it, so both go together; the screen asks before either does.
     */
    suspend fun removeRepository(url: String) {
        iconRepositoriesTried.remove(url)
        val repositories = readRepositories().filterNot { it.url == url }
        saveRepositories(repositories)
        _repositories.value = repositories

        val plugins = InstalledCloudStreamPlugin.parseList(preferences.plugins().get())
        val fromThisRepository = plugins.filter { it.repoUrl == url }
        fromThisRepository.forEach { runCatching { File(it.path).delete() } }
        if (fromThisRepository.isNotEmpty()) {
            savePlugins(plugins.filterNot { it.repoUrl == url })
            // The reload only forgets the plugins that are still installed, so a removed
            // repository's providers stayed registered in CloudStream's holder and kept answering
            // under a repository that was gone. Their own files are named here, the way remove()
            // does it for a single plugin.
            forgetLoaded(fromThisRepository.map { it.path }.toSet())
        }
        reload()
    }

    /**
     * Every plugin the given repositories offer, each read from its own plugin list.
     *
     * A list that cannot be read is recorded against its repository and published in
     * [pluginFailures], so the row says why it is empty instead of «٠ إضافة», and the repository being
     * read is published in [readingRepository] so a slow one is visible while it happens.
     */
    suspend fun availablePlugins(): List<CloudStreamPluginInfo> = withContext(Dispatchers.IO) {
        try {
            val repositories = readRepositories()
            val failures = mutableMapOf<String, PluginProblem>()
            val found = repositories.flatMap { repo ->
                _readingRepository.value = repo.url
                // A list that will not parse is that repository's problem, not the screen's: the
                // parse had no catch, so one badly written plugin list threw out of the whole read
                // and the line saying «reading this repository» stayed on screen for ever.
                runCatching {
                    repo.pluginLists.flatMap { list ->
                        // A repository may write its lists, and its plugins' downloads, relative to itself.
                        val listUrl = resolve(repo.url, list)
                        when (val text = fetch(listUrl)) {
                            is Fetch.Ok -> {
                                val plugins = CloudStreamPluginInfo.parseList(repo.url, text.text)
                                // An answer that is not a JSON array is not a plugin list. An empty array is
                                // a repository with nothing in it, which is not a failure.
                                if (plugins.isEmpty() && !text.text.trimStart().startsWith("[")) {
                                    failures[repo.url] = PluginProblem(PluginProblem.NOT_A_LIST)
                                }
                                plugins
                            }
                            is Fetch.Failed -> {
                                failures[repo.url] = when (text.cause) {
                                    CloudStreamRepositoryResult.Failed.Cause.Http ->
                                        PluginProblem(PluginProblem.HTTP, text.detail)
                                    else -> PluginProblem(PluginProblem.UNREACHABLE, text.detail)
                                }
                                emptyList()
                            }
                        }
                    }
                }.getOrElse { throwable ->
                    logcat(LogPriority.WARN, throwable) { "${repo.url}: its plugin list could not be read" }
                    failures[repo.url] = PluginProblem(PluginProblem.NOT_A_LIST)
                    emptyList()
                }
            }
            _pluginFailures.value = failures
            found.distinctBy { it.internalName }
        } finally {
            // Cleared however the read ended, so nothing is left saying a repository is still being
            // read when nothing is reading it.
            _readingRepository.value = null
        }
    }

    /** What came of an install, with the reason kept so the row he pressed can say it. */
    sealed interface InstallResult {
        data class Installed(val plugin: InstalledCloudStreamPlugin) : InstallResult
        data class Failed(val problem: PluginProblem) : InstallResult
    }

    /** Downloads one plugin and loads it. */
    suspend fun install(info: CloudStreamPluginInfo): InstallResult =
        withContext(Dispatchers.IO) {
            // Both of these are refused before a byte is downloaded, where the row can still say why.
            // Installed anyway, a plugin for a newer CloudStream loads nothing and leaves a class
            // name in English on the row, and a plugin its repository has disabled is one its own
            // repository is telling every app not to run.
            if (info.apiVersion > CLOUDSTREAM_PLUGIN_API_VERSION) {
                return@withContext InstallResult.Failed(PluginProblem(PluginProblem.API_TOO_NEW))
            }
            if (info.status == PROVIDER_STATUS_DOWN) {
                return@withContext InstallResult.Failed(PluginProblem(PluginProblem.DISABLED))
            }
            val file = File(pluginFolder(), "${info.internalName}.cs3")
            if (!download(resolve(info.repoUrl, info.url), file)) {
                return@withContext InstallResult.Failed(PluginProblem(PluginProblem.DOWNLOAD))
            }
            // A file that is not a plugin would fail at load time with nothing to show for it, so it
            // is checked here, where the failure can still be reported.
            if (!isPluginFile(file)) {
                file.delete()
                return@withContext InstallResult.Failed(PluginProblem(PluginProblem.NOT_A_PLUGIN))
            }

            val plugin = InstalledCloudStreamPlugin(
                internalName = info.internalName,
                name = info.name,
                version = info.version,
                language = info.language,
                repoUrl = info.repoUrl,
                path = file.absolutePath,
                iconUrl = info.iconUrl,
            )
            synchronized(pluginsLock) {
                val plugins = InstalledCloudStreamPlugin.parseList(preferences.plugins().get())
                    .filterNot { it.internalName == plugin.internalName } +
                    plugin
                savePlugins(plugins)
            }
            reload()
            InstallResult.Installed(plugin)
        }

    fun remove(internalName: String) {
        synchronized(pluginsLock) {
            val plugins = InstalledCloudStreamPlugin.parseList(preferences.plugins().get())
            val removed = plugins.firstOrNull { it.internalName == internalName }
            removed?.let {
                runCatching { File(it.path).delete() }
                // The reload only forgets the plugins that are still installed, so the removed one's
                // providers stayed registered in CloudStream's holder and kept answering.
                forgetLoaded(setOf(it.path))
            }
            savePlugins(plugins.filterNot { it.internalName == internalName })
        }
        scope.launch { reload() }
    }

    /**
     * Loads every installed plugin again and publishes the providers as sources.
     *
     * The providers are published before anything is asked of a repository, so a slow or dead one
     * cannot hold the list back, and the icons a plugin was installed without are filled in
     * afterwards and published on their own.
     */
    suspend fun reload() = withContext(Dispatchers.IO) {
        loadSources()
        if (fillMissingIcons()) loadSources()
    }

    /** Reads the installed plugins, loads them, and publishes their providers and their icons. */
    private suspend fun loadSources() = withContext(Dispatchers.IO) {
        val plugins = InstalledCloudStreamPlugin.parseList(preferences.plugins().get())
        _installed.value = plugins
        if (!isEnabled) {
            // Turned off means its providers stop answering: left in CloudStream's holder they kept
            // being asked under a bridge that was off.
            forgetLoaded(plugins.map { it.path }.toSet())
            _sources.value = emptyList()
            _iconUrls.value = emptyMap()
            _providerCounts.value = emptyMap()
            _loadProblems.value = emptyMap()
            return@withContext
        }

        // Every load registers its providers in CloudStream's holder, so the ones from the previous
        // load are taken out first: a reload must not leave the old instances behind.
        forgetLoaded(plugins.map { it.path }.toSet())

        val loaded = mutableListOf<AnimeSource>()
        val counts = mutableMapOf<String, Int>()
        val problems = mutableMapOf<String, PluginProblem>()
        plugins.forEach { plugin ->
            val result = runCatching {
                CloudStreamPluginLoader.load(context, File(plugin.path))
            }.getOrElse {
                CloudStreamPluginLoader.Loaded(
                    emptyList(),
                    PluginProblem(PluginProblem.LOAD_THREW, it.javaClass.simpleName),
                )
            }
            result.providers.forEach { provider -> loaded += CloudStreamSource(plugin, provider) }
            counts[plugin.internalName] = result.providers.size
            result.problem?.let { problems[plugin.internalName] = it }
        }
        _sources.value = loaded
        _iconUrls.value = loaded
            .mapNotNull { source ->
                val provider = source as? CloudStreamSource ?: return@mapNotNull null
                provider.iconUrl?.let { url -> provider.id to url }
            }
            .toMap()
        _providerCounts.value = counts
        _loadProblems.value = problems
    }

    /**
     * Writes down the icon each installed plugin's repository states, for the plugins that have none.
     *
     * A plugin installed before the bridge kept its icon has no icon url on record, and nothing ever
     * asked the repository again, so its row kept the default book for good. Only the missing ones are
     * asked for, once, and only a repository's plugin list is read: nothing is installed, removed or
     * published here, and a repository that will not answer leaves its plugins exactly as they were
     * rather than raising a failure the store screen would have to explain.
     *
     * @return whether anything was written down, so the caller can publish the providers again.
     */
    private fun fillMissingIcons(): Boolean {
        // A bridge that is off asks nothing of anybody: reload is called whether it is on or not.
        if (!isEnabled) return false
        val plugins = InstalledCloudStreamPlugin.parseList(preferences.plugins().get())
        val missing = plugins.filter { it.iconUrl.isNullOrBlank() }
        if (missing.isEmpty()) return false
        val repositories = readRepositories()
        val found = mutableMapOf<String, String>()
        missing.map { it.repoUrl }.distinct().forEach { repoUrl ->
            if (!iconRepositoriesTried.add(repoUrl)) return@forEach
            val repo = repositories.firstOrNull { it.url == repoUrl } ?: return@forEach
            repo.pluginLists.forEach { list ->
                runCatching {
                    val text = (fetch(resolve(repo.url, list)) as? Fetch.Ok)?.text ?: return@runCatching
                    CloudStreamPluginInfo.parseList(repo.url, text).forEach { info ->
                        info.iconUrl?.let { url -> found[info.internalName] = url }
                    }
                }.onFailure { throwable ->
                    logcat(LogPriority.DEBUG, throwable) { "${repo.url}: no icon list" }
                }
            }
        }
        if (found.isEmpty()) return false
        // The list is read again here, after the network has taken its time, and the icons are merged
        // into what is on record now: writing back the list read before the fetch would drop the
        // record of a plugin he installed while it was running - its files on disk, and gone from the
        // store with nothing to explain it. The same lock the install and the removal take, so no
        // write is built on a read another one has already replaced.
        synchronized(pluginsLock) {
            val current = InstalledCloudStreamPlugin.parseList(preferences.plugins().get())
            val updated = current.map { plugin ->
                if (!plugin.iconUrl.isNullOrBlank()) {
                    plugin
                } else {
                    found[plugin.internalName]?.let { url -> plugin.copy(iconUrl = url) } ?: plugin
                }
            }
            if (updated == current) return false
            savePlugins(updated)
        }
        return true
    }

    /** Whether this provider was registered by one of these plugin files. */
    private fun MainAPI.from(paths: Set<String>): Boolean {
        val path = sourcePlugin
        return path != null && path in paths
    }

    /** Takes the providers of these plugin files out of CloudStream's holder. */
    private fun forgetLoaded(paths: Set<String>) {
        if (paths.isEmpty()) return
        APIHolder.allProviders.withLock {
            val stale = APIHolder.allProviders.filter { provider -> provider.from(paths) }
            stale.forEach { provider ->
                runCatching { APIHolder.removePluginMapping(provider) }
            }
            APIHolder.allProviders.removeAll { provider -> provider.from(paths) }
        }
    }

    /**
     * Keeps CloudStream's screen handle up to date.
     *
     * Six of the plugins in his repository ask CloudStream whether a screen is in front before they
     * show something. Nothing in this app sets that handle, so the bridge watches the app's own
     * activity lifecycle and sets it: no activity of the app is modified for this, and when no
     * screen is in front the handle is null, which is what those plugins already handle.
     */
    private fun trackScreen() {
        val application = context as? Application ?: return
        CommonActivity.context = application
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    CommonActivity.activity = activity
                    CommonActivity.context = activity
                }

                override fun onActivityPaused(activity: Activity) {
                    if (CommonActivity.activity === activity) {
                        CommonActivity.activity = null
                        CommonActivity.context = application
                    }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

                override fun onActivityStarted(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    // ---- storage ----

    private fun pluginFolder(): File = File(context.filesDir, PLUGIN_FOLDER).apply { mkdirs() }

    private fun readRepositories(): List<CloudStreamRepo> = runCatching {
        val array = JSONArray(preferences.repositories().get())
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { CloudStreamRepo.fromJson(it) }
        }.filter { it.url.isNotBlank() && it.pluginLists.isNotEmpty() }
    }.getOrDefault(emptyList())

    private fun saveRepositories(repositories: List<CloudStreamRepo>) {
        val array = JSONArray()
        repositories.forEach { array.put(it.toJson()) }
        preferences.repositories().set(array.toString())
    }

    private fun savePlugins(plugins: List<InstalledCloudStreamPlugin>) {
        preferences.plugins().set(InstalledCloudStreamPlugin.toListJson(plugins))
        _installed.value = plugins
    }

    // ---- network ----

    /**
     * An address a repository wrote, made absolute against the repository's own url.
     *
     * A repository that names its plugin lists or its plugin downloads relatively was fetched as a
     * path that belongs to nothing, and the row said it could not be read.
     */
    private fun resolve(base: String, path: String): String {
        if (path.isBlank()) return base
        return runCatching { java.net.URI(base).resolve(path).toString() }.getOrDefault(path)
    }

    /** The body of a URL, or why there was none, so the screen can say what happened. */
    private fun fetch(url: String): Fetch = try {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Fetch.Failed(CloudStreamRepositoryResult.Failed.Cause.Http, response.code.toString())
            } else {
                Fetch.Ok(response.body.string())
            }
        }
    } catch (throwable: Throwable) {
        // No class name here: what went wrong is the app's business, and the screen says in his own
        // words that nothing answered.
        logcat(LogPriority.DEBUG, throwable) { "cloudstream: fetch $url" }
        Fetch.Failed(CloudStreamRepositoryResult.Failed.Cause.Unreachable)
    }

    private sealed interface Fetch {
        data class Ok(val text: String) : Fetch
        data class Failed(
            val cause: CloudStreamRepositoryResult.Failed.Cause,
            val detail: String? = null,
        ) : Fetch
    }

    private fun download(url: String, target: File): Boolean = runCatching {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return false
            target.parentFile?.mkdirs()
            val temporary = File(target.absolutePath + ".part")
            // A plugin installed before this rule was applied is read-only, and a read-only target
            // cannot be replaced in place: it is removed first, which the app may do because the
            // directory is its own.
            target.delete()
            temporary.delete()
            temporary.outputStream().use { output ->
                response.body.byteStream().copyTo(output)
            }
            temporary.renameTo(target).also { moved ->
                // Android 14 refuses to load code from a file the app can still write, and says so
                // only as a SecurityException from the classloader. The plugin is made read-only
                // here, before anything tries to load it.
                if (moved) target.setReadOnly()
            }
        }
    }.getOrDefault(false)

    /** A plugin is a zip holding its manifest and its code, which is what the loader needs. */
    private fun isPluginFile(file: File): Boolean = runCatching {
        ZipFile(file).use { zip ->
            zip.getEntry("manifest.json") != null && zip.getEntry("classes.dex") != null
        }
    }.getOrDefault(false)
}
