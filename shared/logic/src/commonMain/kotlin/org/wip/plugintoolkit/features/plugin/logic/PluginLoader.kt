package org.wip.plugintoolkit.features.plugin.logic

import kotlinx.serialization.json.JsonElement
import org.wip.plugintoolkit.api.PluginEntry

expect object PluginLoader {
    fun loadPlugin(
        jarPath: String,
        settings: Map<String, JsonElement> = emptyMap(),
        forceReload: Boolean = false,
        installPath: String? = null
    ): Result<PluginEntry>

    fun registerPlugin(entry: PluginEntry, installPath: String? = null)
    fun unloadPlugin(jarPath: String)
    fun unloadPluginById(pluginId: String)
    fun unloadAll()
    fun getPlugins(): List<PluginEntry>
    fun getPlugin(jarPath: String): PluginEntry?
    fun getPluginById(pluginId: String): PluginEntry?
    fun getPluginInstallPath(pluginId: String, explicitInstallDir: String? = null): String?
    fun getPluginJarPath(pluginId: String): String?
}
