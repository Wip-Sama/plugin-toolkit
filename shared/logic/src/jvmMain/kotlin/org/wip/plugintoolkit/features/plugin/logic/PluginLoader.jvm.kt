package org.wip.plugintoolkit.features.plugin.logic

import co.touchlab.kermit.Logger
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.JsonElement
import org.koin.dsl.koinApplication
import org.wip.plugintoolkit.api.ManifestLoader
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginModuleProvider
import java.io.File
import java.net.URLClassLoader
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap

private class ResilientPluginEntry(
    private val delegate: PluginEntry,
    private val fallbackManifest: PluginManifest
) : PluginEntry by delegate {
    override fun getManifest(): Result<PluginManifest> {
        return runCatching { delegate.getManifest().getOrThrow() }
            .recover { fallbackManifest }
    }
}

private data class LoadedPlugin(
    val id: String,
    val jarPath: String,
    val entry: PluginEntry,
    val classLoader: URLClassLoader,
    val koinApp: org.koin.core.KoinApplication,
    val lastModified: Long,
    val installPath: String? = null
)

actual object PluginLoader {
    private val loadedPlugins = ConcurrentHashMap<String, LoadedPlugin>()
    private val directPlugins = ConcurrentHashMap<String, PluginEntry>()
    private val directPluginsInstallPath = ConcurrentHashMap<String, String>()
    private val idToJarPath = ConcurrentHashMap<String, String>()
    private class RefCountedLock(var count: Int = 0)
    private val jarLocks = ConcurrentHashMap<String, RefCountedLock>()
    private val unloadedClassLoaders = ConcurrentHashMap<String, java.lang.ref.WeakReference<ClassLoader>>()

    private fun acquireJarLock(path: String): RefCountedLock {
        return synchronized(jarLocks) {
            val lock = jarLocks.getOrPut(path) { RefCountedLock() }
            lock.count++
            lock
        }
    }

    private fun releaseJarLock(path: String) {
        synchronized(jarLocks) {
            val lock = jarLocks[path] ?: return
            lock.count--
            if (lock.count <= 0) {
                jarLocks.remove(path)
            }
        }
    }

    private fun normalizePath(path: String): String {
        return try {
            File(path).canonicalPath
        } catch (e: Exception) {
            Logger.w { "Failed to get canonical path for $path, using absolute path instead" }
            File(path).absolutePath
        }
    }

    actual fun loadPlugin(
        jarPath: String,
        settings: Map<String, JsonElement>,
        forceReload: Boolean,
        installPath: String?
    ): Result<PluginEntry> {
        val normalizedPath = normalizePath(jarPath)
        var pathToUnloadAfterLock: String? = null
        val loadResult: Result<PluginEntry>

        val lock = acquireJarLock(normalizedPath)
        try {
            loadResult = synchronized(lock) {
                val path = Path(normalizedPath)
                val file = File(normalizedPath)
                val currentLastModified = if (file.exists()) file.lastModified() else 0L

                val normalizedInstallPath = installPath?.trim()?.takeIf { it.isNotEmpty() }

                if (forceReload) {
                    Logger.i { "Force reloading plugin: $normalizedPath" }
                    unloadPluginLocked(normalizedPath)
                } else {
                    // If already loaded, return it (unless it was modified)
                    loadedPlugins[normalizedPath]?.let { existing ->
                        if (existing.lastModified == currentLastModified) {
                            if (normalizedInstallPath != null && existing.installPath != normalizedInstallPath) {
                                loadedPlugins[normalizedPath] = existing.copy(installPath = normalizedInstallPath)
                            }
                            Logger.d { "Plugin already loaded and up to date: $normalizedPath" }
                            return@synchronized Result.success(existing.entry)
                        } else {
                            Logger.i { "Plugin jar was modified, reloading: $normalizedPath" }
                            unloadPluginLocked(normalizedPath) // Unload the old version first
                        }
                    }
                }

                if (!SystemFileSystem.exists(path)) {
                    Logger.e { "Plugin JAR file not found: $normalizedPath (original: $jarPath)" }
                    return@synchronized Result.failure(Exception("File not found: $normalizedPath"))
                }

                Logger.i { "Loading plugin from $normalizedPath" }
                val url = File(normalizedPath).toURI().toURL()
                var newClassLoader: ChildFirstClassLoader? = null
                var koinApp: org.koin.core.KoinApplication? = null
                var registered = false

                try {
                    val classLoader = ChildFirstClassLoader(arrayOf(url), this.javaClass.classLoader)
                    newClassLoader = classLoader

                    // Use ServiceLoader to find the PluginModuleProvider implementation
                    val loader = ServiceLoader.load(PluginModuleProvider::class.java, classLoader)
                    val moduleProvider =
                        loader.firstOrNull()
                            ?: throw Exception("No PluginModuleProvider implementation found in $normalizedPath")

                    // Create an isolated Koin application for this plugin
                    val createdKoinApp = koinApplication {
                        modules(moduleProvider.getKoinModule(settings))
                    }
                    koinApp = createdKoinApp

                    // Retrieve the real PluginEntry from Koin
                    val rawPluginEntry = createdKoinApp.koin.get<PluginEntry>()

                    // Safely retrieve manifest with fallback to manifest.json if linkage or static init fails
                    val manifestResult = runCatching { rawPluginEntry.getManifest().getOrThrow() }
                    val manifest = manifestResult.getOrElse { e ->
                        Logger.w(e) { "rawPluginEntry.getManifest() failed for $normalizedPath; attempting fallback to manifest.json" }
                        val loadedFromResource = runCatching {
                            ManifestLoader.loadFromResources(rawPluginEntry::class.java)
                        }.getOrNull()

                        loadedFromResource ?: runCatching {
                            java.util.jar.JarFile(File(normalizedPath)).use { jar ->
                                val entry = jar.getJarEntry("META-INF/manifest.json")
                                    ?: jar.getJarEntry("/META-INF/manifest.json")
                                    ?: jar.getJarEntry("manifest.json")
                                    ?: jar.getJarEntry("/manifest.json")
                                entry?.let { jarEntry ->
                                    jar.getInputStream(jarEntry).bufferedReader().use { it.readText() }
                                }
                            }?.let { jsonContent ->
                                ManifestLoader.loadFromString(jsonContent)
                            }
                        }.getOrNull() ?: throw Exception(
                            "Failed to retrieve manifest from plugin entry or fallback manifest.json in $normalizedPath",
                            e
                        )
                    }

                    // Wrap pluginEntry in ResilientPluginEntry if getManifest() had failed so all subsequent calls succeed
                    val pluginEntry = if (manifestResult.isFailure) {
                        ResilientPluginEntry(rawPluginEntry, manifest)
                    } else {
                        rawPluginEntry
                    }

                    val pluginId = manifest.plugin.id
                    val loadedPlugin = LoadedPlugin(
                        id = pluginId,
                        jarPath = normalizedPath,
                        entry = pluginEntry,
                        classLoader = classLoader,
                        koinApp = createdKoinApp,
                        lastModified = currentLastModified,
                        installPath = normalizedInstallPath
                    )
                    loadedPlugins[normalizedPath] = loadedPlugin
                    val previousJarPath = idToJarPath.put(pluginId, normalizedPath)
                    unloadedClassLoaders.remove(normalizedPath)
                    registered = true

                    // Defer unloading the previous JAR path until after releasing this JAR lock to prevent AB-BA deadlocks.
                    if (previousJarPath != null && previousJarPath != normalizedPath) {
                        Logger.i { "Plugin $pluginId was previously loaded from $previousJarPath, scheduling unload after releasing lock" }
                        pathToUnloadAfterLock = previousJarPath
                    }

                    Logger.i { "Successfully loaded plugin $pluginId from $normalizedPath (Total tracked: ${loadedPlugins.size})" }
                    Result.success(pluginEntry)
                } finally {
                    if (!registered) {
                        runCatching { koinApp?.close() }
                            .onFailure { Logger.w(it) { "Failed to close Koin application after failed load of $normalizedPath" } }
                        runCatching { newClassLoader?.close() }
                            .onFailure { Logger.w(it) { "Failed to close classloader after failed load of $normalizedPath" } }
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.e(e) { "Failed to load plugin from $normalizedPath" }
            return Result.failure(Exception(e.message, e))
        } finally {
            releaseJarLock(normalizedPath)
        }

        pathToUnloadAfterLock?.let { previousPath ->
            unloadPluginIfSuperseded(previousPath, loadResult.getOrNull()?.getManifest()?.getOrNull()?.plugin?.id)
        }

        return loadResult
    }

    private fun unloadPluginIfSuperseded(previousJarPath: String, currentPluginId: String?) {
        val normalizedPrev = normalizePath(previousJarPath)
        val lock = acquireJarLock(normalizedPrev)
        try {
            synchronized(lock) {
                val activePath = currentPluginId?.let { idToJarPath[it] }
                if (activePath == normalizedPrev) {
                    Logger.d { "Skipping superseded unload for $normalizedPrev because plugin $currentPluginId is now active there" }
                    return
                }
                unloadPluginLocked(normalizedPrev)
            }
        } finally {
            releaseJarLock(normalizedPrev)
        }
    }

    actual fun registerPlugin(entry: PluginEntry, installPath: String?) {
        val pluginId = entry.getManifest().getOrNull()?.plugin?.id
            ?: throw IllegalArgumentException("Cannot register plugin without a valid manifest or plugin ID")
        directPlugins[pluginId] = entry
        val normalizedInstallPath = installPath?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedInstallPath != null) {
            directPluginsInstallPath[pluginId] = normalizedInstallPath
        } else {
            directPluginsInstallPath.remove(pluginId)
        }
        Logger.i { "Registered direct plugin in PluginLoader: $pluginId" }
    }

    actual fun unloadPluginById(pluginId: String) {
        val jarPath = idToJarPath.remove(pluginId)
        if (jarPath != null) {
            unloadPlugin(jarPath)
        } else {
            val matchingPath = loadedPlugins.entries.find { it.value.id == pluginId }?.key
            if (matchingPath != null) {
                unloadPlugin(matchingPath)
            }
        }
    }

    actual fun unloadPlugin(jarPath: String) {
        val normalizedPath = normalizePath(jarPath)
        val lock = acquireJarLock(normalizedPath)
        try {
            synchronized(lock) {
                if (!unloadPluginLocked(normalizedPath)) {
                    Logger.w { "Attempted to unload plugin but it was not found in cache: $normalizedPath (original: $jarPath). Current keys: ${loadedPlugins.keys}" }
                }
            }
        } finally {
            releaseJarLock(normalizedPath)
        }
    }

    private fun unloadPluginLocked(normalizedPath: String): Boolean {
        val loaded = loadedPlugins.remove(normalizedPath) ?: return false
        Logger.i { "Unloading plugin ${loaded.id}: $normalizedPath" }
        // Only remove the id mapping if it still points to this JAR path (prevents clobbering a newer relocated load).
        idToJarPath.remove(loaded.id, normalizedPath)

        // Isolate each teardown step so a throwing shutdown() never skips closing Koin or the classloader.
        runCatching { loaded.entry.shutdown() }
            .onFailure { Logger.e(it) { "Error during entry.shutdown() of plugin ${loaded.id} at $normalizedPath" } }

        runCatching { loaded.koinApp.close() }
            .onFailure { Logger.e(it) { "Error closing Koin application for plugin ${loaded.id} at $normalizedPath" } }

        runCatching { loaded.classLoader.close() }
            .onFailure { Logger.e(it) { "Error closing classloader for plugin ${loaded.id} at $normalizedPath" } }

        unloadedClassLoaders[normalizedPath] = java.lang.ref.WeakReference(loaded.classLoader)
        Logger.i { "Finished unloading plugin ${loaded.id} at $normalizedPath" }
        return true
    }

    actual fun unloadAll() {
        Logger.i { "Unloading all plugins (${loadedPlugins.size + directPlugins.size} currently loaded)" }
        directPlugins.values.forEach {
            try { it.shutdown() } catch (e: Throwable) { Logger.e(e) { "Error during shutdown of direct plugin" } }
        }
        directPlugins.clear()
        directPluginsInstallPath.clear()
        loadedPlugins.keys.toList().forEach { unloadPlugin(it) }
    }

    actual fun getPlugins(): List<PluginEntry> =
        (directPlugins.values + loadedPlugins.values.map { it.entry })
            .distinctBy { it.getManifest().getOrNull()?.plugin?.id }

    actual fun getPlugin(jarPath: String): PluginEntry? = loadedPlugins[normalizePath(jarPath)]?.entry

    actual fun getPluginById(pluginId: String): PluginEntry? {
        val direct = directPlugins[pluginId]
        if (direct != null) return direct
        val jarPath = idToJarPath[pluginId] ?: return null
        return loadedPlugins[jarPath]?.entry
    }

    actual fun getPluginInstallPath(pluginId: String, explicitInstallDir: String?): String? {
        val normalizedExplicit = explicitInstallDir?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedExplicit != null) return normalizedExplicit
        val directPath = directPluginsInstallPath[pluginId]
        if (directPath != null) return directPath
        val jarPath = idToJarPath[pluginId] ?: return null
        val plugin = loadedPlugins[jarPath] ?: return null
        return plugin.installPath ?: File(plugin.jarPath).parent
    }

    actual fun getPluginJarPath(pluginId: String): String? {
        return idToJarPath[pluginId]
    }
}
