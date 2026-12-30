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

    fun load(context: Context, file: File): List<MainAPI> {
        if (!file.exists()) return emptyList()

        val loader = runCatching { PathClassLoader(file.absolutePath, context.classLoader) }.getOrNull()
            ?: return emptyList()

        val manifest = runCatching {
            loader.getResourceAsStream("manifest.json")?.use { stream ->
                stream.bufferedReader().readText()
            }
        }.getOrNull() ?: return emptyList()

        val className = runCatching { JSONObject(manifest).optString("pluginClassName") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return emptyList()

        val pluginClass = runCatching { loader.loadClass(className) }.getOrNull() ?: return emptyList()
        val plugin = runCatching {
            pluginClass.getDeclaredConstructor().newInstance() as? Plugin
        }.getOrNull() ?: return emptyList()

        plugin.filename = file.absolutePath
        runCatching { plugin.load(context) }.getOrElse { return emptyList() }

        return APIHolder.allProviders.filter { it.sourcePlugin == file.absolutePath }
    }
}
