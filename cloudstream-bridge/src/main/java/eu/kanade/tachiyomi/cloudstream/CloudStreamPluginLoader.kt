package eu.kanade.tachiyomi.cloudstream

import android.content.Context
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.Plugin
import dalvik.system.PathClassLoader
import org.json.JSONObject
import java.io.File

/**
 * Loads one installed CloudStream plugin and returns the providers it registered.
 *
 * A CloudStream plugin is a zip holding `manifest.json` and `classes.dex`. The manifest names the
 * class to instantiate; that class extends [Plugin], and its `load` registers each provider into
 * CloudStream's own holder. The providers are read back by the file they came from, so two plugins
 * can never claim each other's.
 */
object CloudStreamPluginLoader {

    /**
     * What loading one plugin produced.
     *
     * [problem] is why there are no providers, as a code the screen turns into its own words: a
     * plugin that downloads and installs but registers nothing used to look exactly like a working
     * one, and the only thing he could see was «متثبّت».
     */
    data class Loaded(val providers: List<MainAPI>, val problem: PluginProblem?)

    fun load(context: Context, file: File): Loaded {
        if (!file.exists()) return Loaded(emptyList(), PluginProblem(PluginProblem.FILE_GONE))

        // Android 14 will not load code out of a file the app can still write: a plugin installed
        // before this was handled is made read-only here, and a file that refuses to become
        // read-only is reported as such instead of as a classloader failure.
        if (file.canWrite() && !file.setReadOnly()) {
            return Loaded(emptyList(), PluginProblem(PluginProblem.FILE_WRITABLE))
        }

        val loader = runCatching { PathClassLoader(file.absolutePath, context.classLoader) }
            .getOrElse {
                return Loaded(emptyList(), PluginProblem(PluginProblem.CLASSLOADER, it.javaClass.simpleName))
            }

        val manifest = runCatching {
            loader.getResourceAsStream("manifest.json")?.use { stream ->
                stream.bufferedReader().readText()
            }
        }.getOrElse {
            return Loaded(emptyList(), PluginProblem(PluginProblem.MANIFEST, it.javaClass.simpleName))
        } ?: return Loaded(emptyList(), PluginProblem(PluginProblem.MANIFEST))

        val className = runCatching { JSONObject(manifest).optString("pluginClassName") }
            .getOrElse {
                return Loaded(emptyList(), PluginProblem(PluginProblem.MANIFEST, it.javaClass.simpleName))
            }
            .takeIf { it.isNotBlank() }
            ?: return Loaded(emptyList(), PluginProblem(PluginProblem.NO_CLASS))

        val pluginClass = runCatching { loader.loadClass(className) }
            .getOrElse {
                // A class this bridge cannot see is a plugin written against CloudStream's own app
                // module, which is not here: that is not a broken plugin and not a mystery.
                if (it is LinkageError) {
                    return Loaded(emptyList(), PluginProblem(PluginProblem.NEEDS_CLOUDSTREAM))
                }
                return Loaded(emptyList(), PluginProblem(PluginProblem.CLASS_LOAD, it.javaClass.simpleName))
            }
        val plugin = runCatching {
            pluginClass.getDeclaredConstructor().newInstance() as? Plugin
        }.getOrElse {
            return Loaded(emptyList(), PluginProblem(PluginProblem.CREATE, it.javaClass.simpleName))
        } ?: return Loaded(emptyList(), PluginProblem(PluginProblem.NOT_A_PLUGIN))

        plugin.filename = file.absolutePath

        // What the plugin registers is what it adds to CloudStream's holder. The providers used to be
        // read back by the file they came from, which drops any provider added without CloudStream's
        // own registration; taking the difference catches every provider, and the ones that did not
        // stamp themselves are stamped here so a reload can still take them out again.
        val before = APIHolder.allProviders.withLock { APIHolder.allProviders.toSet() }
        val thrown = runCatching { plugin.load(context) }.exceptionOrNull()
        val added = APIHolder.allProviders.withLock {
            APIHolder.allProviders.filter { it !in before }
        }
        added.forEach { provider -> if (provider.sourcePlugin == null) provider.sourcePlugin = file.absolutePath }

        val providers = APIHolder.allProviders.withLock {
            APIHolder.allProviders.filter { it.sourcePlugin == file.absolutePath }
        }

        return Loaded(
            providers = providers,
            problem = when {
                providers.isNotEmpty() -> null
                // A repository-loading plugin reaches for CloudStream's own repository manager while
                // it loads, and that class lives in CloudStream's app module, not in the plugin
                // library this bridge carries.
                thrown is LinkageError -> PluginProblem(PluginProblem.NEEDS_CLOUDSTREAM)
                thrown != null -> PluginProblem(PluginProblem.LOAD_THREW, thrown.javaClass.simpleName)
                else -> PluginProblem(PluginProblem.NO_PROVIDER)
            },
        )
    }
}
