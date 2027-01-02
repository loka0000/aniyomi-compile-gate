package eu.kanade.tachiyomi.cloudstream

import org.json.JSONArray
import org.json.JSONObject

/**
 * A CloudStream repository, as its manifest states it.
 *
 * The manifest names the lists that hold the plugins; each list names the plugins themselves.
 */
data class CloudStreamRepo(
    val url: String,
    val name: String,
    val description: String?,
    val pluginLists: List<String>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("url", url)
        .put("name", name)
        .put("description", description ?: JSONObject.NULL)
        .put("pluginLists", JSONArray(pluginLists))

    companion object {
        fun fromJson(json: JSONObject): CloudStreamRepo = CloudStreamRepo(
            url = json.optString("url"),
            name = json.optString("name"),
            description = json.optString("description").takeIf { it.isNotBlank() },
            pluginLists = json.optJSONArray("pluginLists")?.let { array ->
                (0 until array.length()).mapNotNull { array.optString(it).takeIf { url -> url.isNotBlank() } }
            }.orEmpty(),
        )

        fun parse(url: String, text: String): CloudStreamRepo? = runCatching {
            val json = JSONObject(text)
            fromJson(
                JSONObject()
                    .put("url", url)
                    .put("name", json.optString("name"))
                    .put("description", json.optString("description"))
                    .put("pluginLists", json.optJSONArray("pluginLists") ?: JSONArray()),
            )
        }.getOrNull()
    }
}

/** One plugin a repository offers, before it is installed. */
data class CloudStreamPluginInfo(
    val repoUrl: String,
    val internalName: String,
    val name: String,
    val url: String,
    val version: Int,
    val apiVersion: Int,
    val language: String,
    val status: Int,
    /** The repository states an icon per plugin; it is what CloudStream itself draws. */
    val iconUrl: String? = null,
) {
    companion object {
        /** The list CloudStream reads: an array of plugins, each with its own download url. */
        fun parseList(repoUrl: String, text: String): List<CloudStreamPluginInfo> = runCatching {
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val internalName = item.optString("internalName").takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val url = item.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                CloudStreamPluginInfo(
                    repoUrl = repoUrl,
                    internalName = internalName,
                    name = item.optString("name").ifBlank { internalName },
                    url = url,
                    version = item.optInt("version"),
                    apiVersion = item.optInt("apiVersion", 1),
                    language = item.optString("language"),
                    status = item.optInt("status", 1),
                    iconUrl = item.optString("iconUrl").takeIf { it.isNotBlank() },
                )
            }
        }.getOrDefault(emptyList())
    }
}

/**
 * Why a repository's plugin list could not be read, as a code the screen turns into its own words.
 *
 * A failed list used to answer an empty list, which the row drew as «٠ إضافة» - the same thing a
 * repository with nothing in it draws, and nothing he could act on.
 */
data class PluginProblem(val code: String, val detail: String? = null) {
    companion object {
        const val HTTP = "http"
        const val UNREACHABLE = "unreachable"
        const val NOT_A_LIST = "not_a_list"

        // Why a plugin that is installed did not load. The screen turns each code into its own
        // Arabic sentence; an English sentence built here could never be translated.
        const val FILE_GONE = "file_gone"
        const val FILE_WRITABLE = "file_writable"
        const val CLASSLOADER = "classloader"
        const val MANIFEST = "manifest"
        const val NO_CLASS = "no_class"
        const val CLASS_LOAD = "class_load"
        const val CREATE = "create"
        const val NOT_A_PLUGIN = "not_a_plugin"

        /** The plugin was built for a newer CloudStream than the library this bridge carries. */
        const val API_TOO_NEW = "api_too_new"

        /** The plugin's own repository has it disabled. */
        const val DISABLED = "disabled"

        /**
         * The plugin calls into CloudStream's own application code, which this bridge does not carry.
         *
         * A repository-loading plugin (the one that adds every other repository) is written against
         * CloudStream's app module - its repository manager and its data classes - and this bridge is
         * built on the plugin library alone, so the plugin can never load here. Said plainly, instead
         * of a load that failed for a reason he cannot act on.
         */
        const val NEEDS_CLOUDSTREAM = "needs_cloudstream"
        const val LOAD_THREW = "load_threw"
        const val NO_PROVIDER = "no_provider"

        // Why an install did not happen.
        const val DOWNLOAD = "download"
    }
}

/**
 * The plugin API version this bridge carries.
 *
 * CloudStream's plugin list states one per plugin, and its own plugin documentation says a plugin
 * sets it to 1 against the library it was built with. This bridge carries the 4.8.0 library, so a
 * plugin stating more than this was built against a newer one: it installs here and then loads
 * nothing, and the row says a class name in English beside «مسجّلتش أي حاجة», which reads as this app
 * being broken rather than the plugin wanting a newer CloudStream.
 */
const val CLOUDSTREAM_PLUGIN_API_VERSION = 1

/** A plugin that is installed on this device. */
data class InstalledCloudStreamPlugin(
    val internalName: String,
    val name: String,
    val version: Int,
    val language: String,
    val repoUrl: String,
    val path: String,
    /** The icon the repository states for this plugin, so the source can draw its own. */
    val iconUrl: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("internalName", internalName)
        .put("name", name)
        .put("version", version)
        .put("language", language)
        .put("repoUrl", repoUrl)
        .put("path", path)
        .put("iconUrl", iconUrl ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject): InstalledCloudStreamPlugin? {
            val internalName = json.optString("internalName").takeIf { it.isNotBlank() } ?: return null
            val path = json.optString("path").takeIf { it.isNotBlank() } ?: return null
            return InstalledCloudStreamPlugin(
                internalName = internalName,
                name = json.optString("name").ifBlank { internalName },
                version = json.optInt("version"),
                language = json.optString("language"),
                repoUrl = json.optString("repoUrl"),
                path = path,
                iconUrl = json.optString("iconUrl").takeIf { it.isNotBlank() },
            )
        }

        fun parseList(text: String): List<InstalledCloudStreamPlugin> = runCatching {
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { fromJson(it) }
            }
        }.getOrDefault(emptyList())

        fun toListJson(plugins: List<InstalledCloudStreamPlugin>): String =
            JSONArray().apply { plugins.forEach { put(it.toJson()) } }.toString()
    }
}

/** What came of asking a repository for its plugins. */
sealed interface CloudStreamRepositoryResult {
    data class Added(val repository: CloudStreamRepo) : CloudStreamRepositoryResult

    data class Failed(
        val cause: Cause,
        val detail: String? = null,
    ) : CloudStreamRepositoryResult {
        /** Why a repository could not be read, so the screen can say which one it was. */
        enum class Cause {
            /** No response at all: a bad URL, a name that does not resolve, a TLS failure, a timeout. */
            Unreachable,

            /** A response came back but not with a success code. */
            Http,

            /** The text came back but is not a JSON object, so it is not a repository manifest. */
            NotJson,

            /** A manifest, but it names no plugin lists. */
            NoPlugins,

            /** A short code the shortener does not know, so it leads nowhere. */
            CodeUnknown,

            /** A repository's page was found, and no manifest file inside it. */
            NoManifest,
        }
    }
}

/** Why a provider had no video for an episode, as a code the player turns into its own words. */
enum class CloudStreamFailure {
    /** The provider's own call threw. */
    THREW,

    /** The provider answered, and its answer held nothing to play. */
    NO_LINK,

    /** The provider did not answer at all. */
    NO_ANSWER,
}
