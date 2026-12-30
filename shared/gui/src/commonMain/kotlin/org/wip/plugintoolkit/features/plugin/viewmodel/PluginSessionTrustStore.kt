package org.wip.plugintoolkit.features.plugin.viewmodel

import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe session-scoped store tracking unsigned plugins explicitly allowed by the user
 * for the current application run, surviving [PluginManagerViewModel] lifecycle recreation.
 */
class PluginSessionTrustStore {
    private val allowedUnsignedPlugins: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun isAllowed(pkg: String): Boolean = pkg in allowedUnsignedPlugins

    fun allow(pkg: String) {
        allowedUnsignedPlugins.add(pkg)
    }

    fun revoke(pkg: String) {
        allowedUnsignedPlugins.remove(pkg)
    }

    fun clear() {
        allowedUnsignedPlugins.clear()
    }
}
