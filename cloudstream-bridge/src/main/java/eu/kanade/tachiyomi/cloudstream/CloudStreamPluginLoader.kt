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
     * [problem] is why there are no providers, in words the screen can show: a plugin that downloads
     * and installs but registers nothing used to look exactly like a working one, and the only thing
     * he could see was «متثبّت».
     */
    data class Loaded(val providers: List<MainAPI>, val problem: String?)

    fun load(context: Context, file: File): Loaded {
        if (!file.exists()) return Loaded(emptyList(), "the file is gone")

        // Android 14 will not load code out of a file the app can still write: a plugin installed
        // before this was handled is made read-only here, and a file that refuses to become
        // read-only is reported as such instead of as a classloader failure.
        if (file.canWrite() && !file.setReadOnly()) {
            return Loaded(emptyList(), "the plugin file is still writable")
        }

        val loader = runCatching { PathClassLoader(file.absolutePath, context.classLoader) }
            .getOrElse { return Loaded(emptyList(), "classloader: ${it.javaClass.simpleName}") }

        val manifest = runCatching {
            loader.getResourceAsStream("manifest.json")?.use { stream ->
                stream.bufferedReader().readText()
            }
        }.getOrElse { return Loaded(emptyList(), "manifest: ${it.javaClass.simpleName}") }
            ?: return Loaded(emptyList(), "no manifest.json")

        val className = runCatching { JSONObject(manifest).optString("pluginClassName") }
            .getOrElse { return Loaded(emptyList(), "manifest: ${it.javaClass.simpleName}") }
            .takeIf { it.isNotBlank() }
            ?: return Loaded(emptyList(), "the manifest names no class")

        val pluginClass = runCatching { loader.loadClass(className) }
            .getOrElse { return Loaded(emptyList(), "class: ${it.javaClass.simpleName}") }
        val plugin = runCatching {
            pluginClass.getDeclaredConstructor().newInstance() as? Plugin
        }.getOrElse { return Loaded(emptyList(), "create: ${it.javaClass.simpleName}") }
            ?: return Loaded(emptyList(), "the class is not a plugin")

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
                thrown != null -> "load: ${thrown.javaClass.simpleName}"
                else -> "no provider was registered"
            },
        )
    }
}
