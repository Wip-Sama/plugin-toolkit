package org.wip.plugintoolkit.features.plugin.viewmodel

import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader

/**
 * Injected read-only catalog of currently loaded [PluginEntry] instances for GUI ViewModels.
 *
 * Isolates `:shared:gui` ViewModels from direct static [PluginLoader] calls until
 * `PluginManager` in `:shared:logic` exposes loaded [PluginEntry] instances directly as a flow.
 */
interface LoadedPluginCatalog {
    /** Returns all currently loaded plugin entries. */
    fun getLoadedPlugins(): List<PluginEntry>

    /** Returns the loaded plugin entry matching [pluginId], or `null` if not loaded. */
    fun getPluginById(pluginId: String): PluginEntry?
}

/**
 * Default adapter delegating to [PluginLoader] behind the [LoadedPluginCatalog] seam.
 */
internal object DefaultLoadedPluginCatalog : LoadedPluginCatalog {
    override fun getLoadedPlugins(): List<PluginEntry> = PluginLoader.getPlugins()

    override fun getPluginById(pluginId: String): PluginEntry? = PluginLoader.getPluginById(pluginId)
}
