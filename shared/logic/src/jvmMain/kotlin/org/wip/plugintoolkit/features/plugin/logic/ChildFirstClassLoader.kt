package org.wip.plugintoolkit.features.plugin.logic

import org.wip.plugintoolkit.api.PluginEntry
import java.net.URL
import java.net.URLClassLoader

/**
 * Plugin classloader that enforces child-first loading and restricts parent delegation to an
 * explicit allowlist of JDK platform packages and `:plugin-api` runtime ABI packages.
 *
 * Host internal classes (such as `SecureStorage`, `AppLockManager`, `SettingsRepository`,
 * `PluginManager`, `JobManager`, `DynamicHostFileSystem`, and `org.koin.core.context.*`) are
 * never delegated to the parent or system classloader.
 */
class ChildFirstClassLoader(
    urls: Array<URL>,
    parent: ClassLoader
) : URLClassLoader(urls, parent) {

    private val platformClassLoader: ClassLoader = ClassLoader.getPlatformClassLoader()

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        synchronized(getClassLoadingLock(name)) {
            var loaded = findLoadedClass(name)

            if (loaded == null) {
                loaded = when {
                    isJdkPlatformClass(name) -> {
                        loadFromPlatformOrLocal(name)
                    }
                    isAllowedParentApiClass(name) -> {
                        loadFromParentOrLocal(name)
                    }
                    else -> {
                        // Never fall back to parent/system classloaders for non-allowlisted classes.
                        findClass(name)
                    }
                }
            }

            if (resolve) {
                resolveClass(loaded)
            }
            return loaded
        }
    }

    private fun loadFromPlatformOrLocal(name: String): Class<*> {
        return try {
            platformClassLoader.loadClass(name)
        } catch (_: ClassNotFoundException) {
            // Allow plugin-bundled javax/extension classes if not present on the JDK platform loader.
            findClass(name)
        }
    }

    private fun loadFromParentOrLocal(name: String): Class<*> {
        return try {
            super.loadClass(name, false)
        } catch (_: ClassNotFoundException) {
            findClass(name)
        }
    }

    companion object {
        private val API_PACKAGE_PREFIX: String =
            PluginEntry::class.java.name.substringBeforeLast('.') + "."

        private val JDK_PACKAGE_PREFIXES: List<String> = listOf(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "org.w3c.dom.",
            "org.xml.sax.",
            "org.ietf.jgss."
        )

        // Coverage instrumentation injected on the bootstrap classpath during test runs (e.g. Kover).
        // Delegates only to platformClassLoader (bootstrap + platform), never the host app classpath.
        private val BOOTSTRAP_AGENT_PREFIXES: List<String> = listOf(
            "com.intellij.rt.coverage."
        )

        private val ALLOWED_PARENT_API_PREFIXES: List<String> = listOf(
            API_PACKAGE_PREFIX,
            "kotlin.",
            "kotlinx.coroutines.",
            "kotlinx.serialization.",
            "org.jetbrains.annotations.",
            "org.koin."
        )

        private val BLOCKED_PARENT_API_PREFIXES: List<String> = listOf(
            "org.koin.core.context."
        )

        internal fun isJdkPlatformClass(name: String): Boolean {
            return JDK_PACKAGE_PREFIXES.any { name.startsWith(it) } ||
                BOOTSTRAP_AGENT_PREFIXES.any { name.startsWith(it) }
        }

        internal fun isAllowedParentApiClass(name: String): Boolean {
            if (BLOCKED_PARENT_API_PREFIXES.any { name.startsWith(it) }) {
                return false
            }
            return ALLOWED_PARENT_API_PREFIXES.any { name.startsWith(it) }
        }
    }
}
