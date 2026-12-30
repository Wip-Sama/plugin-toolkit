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
    private const val PROP_JPACKAGE_APP_PATH: String = "jpackage.app-path"
    private const val PORTABLE_MARKER_FILE: String = ".portable"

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
     * 4. [explicitPortable], CLI `--portable`, or JVM property `plugintoolkit.portable=true`
     * 5. `.portable` marker adjacent to the application's own executable or codeSource location
     *    (directory itself if exploded, parent, grandparent, or known bundle root for
     *    `lib/app`, `Contents/app`, `Contents/MacOS`, `cli/lib`)
     * 6. [DefaultSystemConfig]
     *
     * Security note: A `.portable` marker located solely in the current working directory (`user.dir`)
     * is intentionally ignored unless portable mode is explicitly requested via flag or JVM property.
     */
    fun detect(
        args: Array<String> = emptyArray(),
        explicitPortable: Boolean = false,
        explicitPortableDir: String? = null
    ): SystemConfig = detectInternal(
        args = args,
        explicitPortable = explicitPortable,
        explicitPortableDir = explicitPortableDir
    )

    internal fun detectInternal(
        args: Array<String> = emptyArray(),
        explicitPortable: Boolean = false,
        explicitPortableDir: String? = null,
        userDirProvider: () -> File = { File(System.getProperty("user.dir")) },
        systemPropertyProvider: (String) -> String? = { System.getProperty(it) },
        executableFileProvider: () -> File? = {
            systemPropertyProvider(PROP_JPACKAGE_APP_PATH)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { File(it) }
        },
        codeSourceFileProvider: () -> File? = { resolveDefaultCodeSourceFile() }
    ): SystemConfig {
        val defaults = DefaultSystemConfig()
        val userDir = userDirProvider()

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

        val propPortableDir = systemPropertyProvider(PROP_PORTABLE_DIR)?.trim()
        if (!propPortableDir.isNullOrBlank()) {
            val resolvedDir = File(propPortableDir).absolutePath
            Logger.i { "Startup: Portable mode forced via JVM property $PROP_PORTABLE_DIR ($resolvedDir)" }
            return PortableSystemConfig(resolvedDir)
        }

        val cliPortableFlag = args.contains(defaults.STARTUP_FLAG_PORTABLE)
        val propPortableFlag = systemPropertyProvider(PROP_PORTABLE)?.equals("true", ignoreCase = true) == true
        if (explicitPortable || cliPortableFlag || propPortableFlag) {
            Logger.i { "Startup: Portable mode enabled via flag/property in user.dir (${userDir.absolutePath})" }
            return PortableSystemConfig(userDir.absolutePath)
        }

        val executablePortableDir = findPortableDirFromAnchor(executableFileProvider(), "application executable")
        if (executablePortableDir != null) {
            return PortableSystemConfig(executablePortableDir.absolutePath)
        }

        val codeSourcePortableDir = findPortableDirFromAnchor(codeSourceFileProvider(), "codeSource location")
        if (codeSourcePortableDir != null) {
            return PortableSystemConfig(codeSourcePortableDir.absolutePath)
        }

        if (File(userDir, PORTABLE_MARKER_FILE).exists()) {
            Logger.w {
                "Startup: Ignoring untrusted $PORTABLE_MARKER_FILE marker in working directory " +
                    "(${userDir.absolutePath}); pass --portable or --portable-dir to opt in explicitly."
            }
        }

        Logger.i { "Startup: Running in standard system installation mode" }
        return defaults
    }

    private fun resolveDefaultCodeSourceFile(): File? {
        return try {
            val location = SystemConfig::class.java.protectionDomain.codeSource?.location ?: return null
            File(location.toURI())
        } catch (e: Throwable) {
            Logger.w(e) { "Startup: Failed to inspect codeSource location for $PORTABLE_MARKER_FILE marker" }
            null
        }
    }

    private val KNOWN_NESTED_BUNDLE_SUBDIRS: Set<Pair<String, String>> = setOf(
        "lib" to "app",        // Linux jpackage: <appRoot>/lib/app/*.jar
        "Contents" to "app",   // macOS jpackage: <appRoot>.app/Contents/app/*.jar
        "Contents" to "MacOS", // macOS jpackage: <appRoot>.app/Contents/MacOS/<exe>
        "cli" to "lib"         // Portable bundled CLI: <appRoot>/cli/lib/*.jar
    )

    private fun findPortableDirFromAnchor(anchorFile: File?, anchorDescription: String): File? {
        if (anchorFile == null) return null
        val absAnchor = anchorFile.absoluteFile
        if (absAnchor.isDirectory && File(absAnchor, PORTABLE_MARKER_FILE).exists()) {
            Logger.i { "Startup: Portable marker found in $anchorDescription dir (${absAnchor.absolutePath})" }
            return absAnchor
        }
        val parent = absAnchor.parentFile ?: return null
        if (File(parent, PORTABLE_MARKER_FILE).exists()) {
            Logger.i { "Startup: Portable marker found in $anchorDescription parent dir (${parent.absolutePath})" }
            return parent
        }
        val grandParent = parent.parentFile ?: return null
        if (File(grandParent, PORTABLE_MARKER_FILE).exists()) {
            Logger.i { "Startup: Portable marker found in $anchorDescription root dir (${grandParent.absolutePath})" }
            return grandParent
        }
        val greatGrandParent = grandParent.parentFile
        if (
            greatGrandParent != null &&
            (grandParent.name to parent.name) in KNOWN_NESTED_BUNDLE_SUBDIRS &&
            File(greatGrandParent, PORTABLE_MARKER_FILE).exists()
        ) {
            Logger.i {
                "Startup: Portable marker found in $anchorDescription bundle root dir (${greatGrandParent.absolutePath})"
            }
            return greatGrandParent
        }
        return null
    }
}
