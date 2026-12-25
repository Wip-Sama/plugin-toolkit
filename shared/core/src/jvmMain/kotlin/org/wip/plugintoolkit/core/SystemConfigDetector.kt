package org.wip.plugintoolkit.core

import co.touchlab.kermit.Logger
import java.io.File

/**
 * Resolves the active [SystemConfig] (standard installation vs. portable mode)
 * consistently across Desktop GUI, CLI, and future MCP/daemon entrypoints.
 */
object SystemConfigDetector {
    const val PROP_PORTABLE: String = "plugintoolkit.portable"
    const val PROP_PORTABLE_DIR: String = "plugintoolkit.portable.dir"

    /**
     * Extracts all values supplied for [flag], supporting both `--flag=value` and `--flag value`.
     */
    fun resolveCliOptionValues(args: Array<String>, flag: String): List<String> {
        val values = mutableListOf<String>()
        val prefix = "$flag="
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg.startsWith(prefix) -> {
                    val value = arg.substringAfter(prefix).trim()
                    if (value.isNotEmpty()) values.add(value)
                }
                arg == flag && i + 1 < args.size -> {
                    val next = args[i + 1].trim()
                    if (next.isNotEmpty() && !next.startsWith("--")) {
                        values.add(next)
                        i++
                    }
                }
            }
            i++
        }
        return values
    }

    /**
     * Detects whether PluginToolkit should run in portable mode or standard installation mode.
     *
     * Priority:
     * 1. [explicitPortableDir]
     * 2. CLI `--portable-dir`
     * 3. JVM property `plugintoolkit.portable.dir`
     * 4. [explicitPortable], CLI `--portable`, JVM property `plugintoolkit.portable=true`, or `.portable` in `user.dir`
     * 5. `.portable` marker beside the running JAR/binary (parent or grandparent directory)
     * 6. [DefaultSystemConfig]
     */
    fun detect(
        args: Array<String> = emptyArray(),
        explicitPortable: Boolean = false,
        explicitPortableDir: String? = null
    ): SystemConfig {
        val defaults = DefaultSystemConfig()
        val userDir = File(System.getProperty("user.dir"))

        if (!explicitPortableDir.isNullOrBlank()) {
            val resolvedDir = File(explicitPortableDir).absolutePath
            Logger.i { "Startup: Portable mode forced via explicit portable directory ($resolvedDir)" }
            return PortableSystemConfig(resolvedDir)
        }

        val cliPortableDir = resolveCliOptionValues(args, defaults.STARTUP_FLAG_PORTABLE_DIR).lastOrNull()
        if (!cliPortableDir.isNullOrBlank()) {
            val resolvedDir = File(cliPortableDir).absolutePath
            Logger.i { "Startup: Portable mode forced via CLI --portable-dir ($resolvedDir)" }
            return PortableSystemConfig(resolvedDir)
        }

        val propPortableDir = System.getProperty(PROP_PORTABLE_DIR)?.trim()
        if (!propPortableDir.isNullOrBlank()) {
            val resolvedDir = File(propPortableDir).absolutePath
            Logger.i { "Startup: Portable mode forced via JVM property $PROP_PORTABLE_DIR ($resolvedDir)" }
            return PortableSystemConfig(resolvedDir)
        }

        val cliPortableFlag = args.contains(defaults.STARTUP_FLAG_PORTABLE)
        val propPortableFlag = System.getProperty(PROP_PORTABLE)?.equals("true", ignoreCase = true) == true
        if (explicitPortable || cliPortableFlag || propPortableFlag) {
            Logger.i { "Startup: Portable mode enabled via flag/property in user.dir (${userDir.absolutePath})" }
            return PortableSystemConfig(userDir.absolutePath)
        }

        if (File(userDir, ".portable").exists()) {
            Logger.i { "Startup: Portable marker found in user.dir (${userDir.absolutePath})" }
            return PortableSystemConfig(userDir.absolutePath)
        }

        try {
            val location = SystemConfig::class.java.protectionDomain.codeSource?.location
            if (location != null) {
                val file = File(location.toURI())
                val parent = file.parentFile
                if (parent != null) {
                    if (File(parent, ".portable").exists()) {
                        Logger.i { "Startup: Portable marker found in JAR parent dir (${parent.absolutePath})" }
                        return PortableSystemConfig(parent.absolutePath)
                    }
                    val grandParent = parent.parentFile
                    if (grandParent != null && File(grandParent, ".portable").exists()) {
                        Logger.i { "Startup: Portable marker found in app root dir (${grandParent.absolutePath})" }
                        return PortableSystemConfig(grandParent.absolutePath)
                    }
                }
            }
        } catch (e: Throwable) {
            Logger.w(e) { "Startup: Failed to inspect codeSource location for .portable marker" }
        }

        Logger.i { "Startup: Running in standard system installation mode" }
        return defaults
    }
}
