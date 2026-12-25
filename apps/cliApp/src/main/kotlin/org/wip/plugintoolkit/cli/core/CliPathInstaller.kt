package org.wip.plugintoolkit.cli.core

import java.io.File
import java.util.Locale

/**
 * Resolves the bundled CLI `bin` directory and builds/executes user-PATH registration commands.
 */
object CliPathInstaller {

    data class InstallPlan(
        val binDir: String,
        val osFamily: OsFamily,
        val alreadyOnPath: Boolean,
        val shellInstruction: String
    )

    enum class OsFamily {
        WINDOWS,
        MACOS,
        LINUX
    }

    fun detectOsFamily(osName: String = System.getProperty("os.name", "")): OsFamily {
        val normalized = osName.lowercase(Locale.ROOT)
        return when {
            normalized.contains("win") -> OsFamily.WINDOWS
            normalized.contains("mac") || normalized.contains("darwin") -> OsFamily.MACOS
            else -> OsFamily.LINUX
        }
    }

    /**
     * Attempts to resolve the `bin` directory adjacent to the running CLI JARs (`lib/` -> `../bin`).
     */
    fun detectBinDir(): File? {
        return runCatching {
            val location = CliPathInstaller::class.java.protectionDomain.codeSource?.location ?: return null
            val jarFile = File(location.toURI())
            val libDir = jarFile.parentFile ?: return null
            val binDir = File(libDir.parentFile, "bin")
            if (binDir.isDirectory) binDir else null
        }.getOrNull()
    }

    fun isDirectoryOnPath(
        binDir: String,
        pathEnv: String = System.getenv("PATH").orEmpty(),
        pathSeparator: String = File.pathSeparator,
        caseInsensitive: Boolean = detectOsFamily() == OsFamily.WINDOWS
    ): Boolean {
        val normalizedTarget = normalizeDir(binDir, caseInsensitive)
        return pathEnv.split(pathSeparator)
            .filter { it.isNotBlank() }
            .any { normalizeDir(it, caseInsensitive) == normalizedTarget }
    }

    fun buildInstallPlan(
        binDir: String,
        osFamily: OsFamily = detectOsFamily(),
        pathEnv: String = System.getenv("PATH").orEmpty()
    ): InstallPlan {
        val normalized = File(binDir).absolutePath
        val pathSeparator = if (osFamily == OsFamily.WINDOWS) ";" else ":"
        val already = isDirectoryOnPath(
            binDir = normalized,
            pathEnv = pathEnv,
            pathSeparator = pathSeparator,
            caseInsensitive = osFamily == OsFamily.WINDOWS
        )
        val instruction = when (osFamily) {
            OsFamily.WINDOWS ->
                "[Environment]::SetEnvironmentVariable('Path', ([Environment]::GetEnvironmentVariable('Path', 'User') + ';${normalized}').Trim(';'), 'User')"
            OsFamily.MACOS ->
                "echo 'export PATH=\"$normalized:\$PATH\"' >> ~/.zshrc"
            OsFamily.LINUX ->
                "echo 'export PATH=\"$normalized:\$PATH\"' >> ~/.bashrc"
        }
        return InstallPlan(
            binDir = normalized,
            osFamily = osFamily,
            alreadyOnPath = already,
            shellInstruction = instruction
        )
    }

    /**
     * Registers [binDir] on the current Windows user's PATH via PowerShell.
     * On Unix-like systems, returns the shell profile instruction so the user controls dotfiles.
     */
    fun applyUserPath(plan: InstallPlan): Result<String> = runCatching {
        if (plan.alreadyOnPath) {
            return@runCatching "Directory '${plan.binDir}' is already on PATH."
        }
        when (plan.osFamily) {
            OsFamily.WINDOWS -> {
                val escaped = plan.binDir.replace("'", "''")
                val script =
                    "\$current = [Environment]::GetEnvironmentVariable('Path', 'User'); " +
                        "if ([string]::IsNullOrWhiteSpace(\$current)) { \$next = '$escaped' } " +
                        "else { \$parts = \$current -split ';' | Where-Object { \$_ -ne '' }; " +
                        "if (\$parts -contains '$escaped') { exit 0 }; " +
                        "\$next = (\$parts + '$escaped') -join ';' }; " +
                        "[Environment]::SetEnvironmentVariable('Path', \$next, 'User')"
                val process = ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command", script)
                    .redirectErrorStream(true)
                    .start()
                val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
                val exit = process.waitFor()
                if (exit != 0) {
                    error("PowerShell exited with code $exit: $output")
                }
                "Added '${plan.binDir}' to your user PATH. Open a new terminal to use 'plugin-toolkit' or 'ptk'."
            }
            OsFamily.MACOS, OsFamily.LINUX ->
                "Run the following command to add '${plan.binDir}' to your PATH:\n  ${plan.shellInstruction}"
        }
    }

    private fun normalizeDir(raw: String, caseInsensitive: Boolean): String {
        val trimmed = raw.trim().trimEnd('/', '\\')
        return if (caseInsensitive) trimmed.lowercase(Locale.ROOT) else trimmed
    }
}
