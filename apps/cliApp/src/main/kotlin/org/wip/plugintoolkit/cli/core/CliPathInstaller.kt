package org.wip.plugintoolkit.cli.core

import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Resolves the bundled CLI `bin` directory and builds/executes user-PATH registration commands.
 */
object CliPathInstaller {

    internal const val PTK_BIN_DIR_ENV = "PTK_BIN_DIR"
    internal const val POWERSHELL_TIMEOUT_SECONDS = 15L
    private const val PROCESS_KILL_WAIT_SECONDS = 2L
    private const val STREAM_JOIN_TIMEOUT_MS = 2_000L
    private const val MAX_CAPTURED_OUTPUT_CHARS = 65_536
    private const val DEFAULT_WINDOWS_SYSTEM_ROOT = "C:\\Windows"
    private const val POWERSHELL_RELATIVE_PATH = "System32\\WindowsPowerShell\\v1.0\\powershell.exe"

    // Static script referencing $env:PTK_BIN_DIR — zero string interpolation of untrusted paths.
    internal val WINDOWS_SET_USER_PATH_SCRIPT: String =
        "\$binDir = \$env:$PTK_BIN_DIR_ENV; " +
            "if ([string]::IsNullOrWhiteSpace(\$binDir)) { exit 2 }; " +
            "\$current = [Environment]::GetEnvironmentVariable('Path', 'User'); " +
            "if ([string]::IsNullOrWhiteSpace(\$current)) { \$next = \$binDir } " +
            "else { " +
            "\$parts = @(\$current -split ';' | Where-Object { \$_ -ne '' }); " +
            "\$targetNorm = \$binDir.Trim().Trim('\"').Trim().TrimEnd('\\', '/'); " +
            "if (\$parts | Where-Object { \$_.Trim().Trim('\"').Trim().TrimEnd('\\', '/') -ieq \$targetNorm }) { exit 0 }; " +
            "\$next = (\$parts + \$binDir) -join ';' " +
            "}; " +
            "[Environment]::SetEnvironmentVariable('Path', \$next, 'User')"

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
        validateBinDirPath(binDir)
        val normalized = File(binDir).absolutePath
        validateBinDirPath(normalized)
        val pathSeparator = if (osFamily == OsFamily.WINDOWS) ";" else ":"
        val already = isDirectoryOnPath(
            binDir = normalized,
            pathEnv = pathEnv,
            pathSeparator = pathSeparator,
            caseInsensitive = osFamily == OsFamily.WINDOWS
        )
        val instruction = when (osFamily) {
            OsFamily.WINDOWS -> {
                val psDirLiteral = escapePowerShellSingleQuoted(normalized)
                "\$dir = $psDirLiteral; " +
                    "[Environment]::SetEnvironmentVariable('Path', " +
                    "([Environment]::GetEnvironmentVariable('Path', 'User') + ';' + \$dir).Trim(';'), 'User')"
            }
            OsFamily.MACOS -> buildPosixShellInstruction(normalized, "~/.zshrc")
            OsFamily.LINUX -> buildPosixShellInstruction(normalized, "~/.bashrc")
        }
        return InstallPlan(
            binDir = normalized,
            osFamily = osFamily,
            alreadyOnPath = already,
            shellInstruction = instruction
        )
    }

    /**
     * Registers [InstallPlan.binDir] on the current Windows user's PATH via PowerShell.
     * On Unix-like systems, returns the shell profile instruction so the user controls dotfiles.
     */
    fun applyUserPath(plan: InstallPlan): Result<String> = applyUserPath(
        plan = plan,
        timeoutSeconds = POWERSHELL_TIMEOUT_SECONDS,
        validateDirExists = true,
        processRunner = ::runProcessWithTimeout
    )

    internal fun applyUserPath(
        plan: InstallPlan,
        timeoutSeconds: Long = POWERSHELL_TIMEOUT_SECONDS,
        validateDirExists: Boolean = true,
        processRunner: (ProcessBuilder, Long) -> Pair<Int, String> = ::runProcessWithTimeout
    ): Result<String> = runCatching {
        validateBinDirPath(plan.binDir)
        if (plan.alreadyOnPath) {
            return@runCatching "Directory '${plan.binDir}' is already on PATH."
        }
        when (plan.osFamily) {
            OsFamily.WINDOWS -> {
                if (validateDirExists) {
                    val dir = File(plan.binDir)
                    require(dir.isDirectory) {
                        "CLI bin directory does not exist or is not a directory: '${plan.binDir}'"
                    }
                }
                val processBuilder = buildPowerShellProcessBuilder(plan.binDir)
                val (exit, output) = processRunner(processBuilder, timeoutSeconds)
                if (exit != 0) {
                    error("PowerShell exited with code $exit: $output")
                }
                "Added '${plan.binDir}' to your user PATH. Open a new terminal to use 'plugin-toolkit' or 'ptk'."
            }
            OsFamily.MACOS, OsFamily.LINUX ->
                "Run the following command to add '${plan.binDir}' to your PATH:\n  ${plan.shellInstruction}"
        }
    }

    internal fun resolveWindowsPowerShellExecutable(systemRoot: String? = System.getenv("SystemRoot")): String {
        val root = systemRoot?.takeIf { it.isNotBlank() } ?: DEFAULT_WINDOWS_SYSTEM_ROOT
        return File(root, POWERSHELL_RELATIVE_PATH).path
    }

    internal fun buildPowerShellProcessBuilder(
        binDir: String,
        systemRoot: String? = System.getenv("SystemRoot")
    ): ProcessBuilder {
        validateBinDirPath(binDir)
        return ProcessBuilder(
            resolveWindowsPowerShellExecutable(systemRoot),
            "-NoProfile",
            "-NonInteractive",
            "-Command",
            WINDOWS_SET_USER_PATH_SCRIPT
        ).apply {
            redirectErrorStream(true)
            environment()[PTK_BIN_DIR_ENV] = binDir
        }
    }

    internal fun runProcessWithTimeout(
        processBuilder: ProcessBuilder,
        timeoutSeconds: Long = POWERSHELL_TIMEOUT_SECONDS
    ): Pair<Int, String> {
        require(timeoutSeconds > 0L) { "Process timeout must be positive, got $timeoutSeconds." }
        val process = processBuilder.start()
        runCatching { process.outputStream.close() }
        val outputBuffer = StringBuffer()
        val readerThread = Thread({
            runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    val chunk = CharArray(1024)
                    while (true) {
                        val read = reader.read(chunk)
                        if (read == -1) break
                        synchronized(outputBuffer) {
                            val remaining = MAX_CAPTURED_OUTPUT_CHARS - outputBuffer.length
                            if (remaining > 0) {
                                outputBuffer.append(chunk, 0, minOf(read, remaining))
                            }
                        }
                    }
                }
            }
        }, "ptk-path-installer-drain").apply {
            isDaemon = true
            start()
        }

        val finished = try {
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } catch (ie: InterruptedException) {
            process.destroyForcibly()
            runCatching { process.waitFor(PROCESS_KILL_WAIT_SECONDS, TimeUnit.SECONDS) }
            Thread.currentThread().interrupt()
            throw ie
        }
        if (!finished) {
            process.destroyForcibly()
            runCatching { process.waitFor(PROCESS_KILL_WAIT_SECONDS, TimeUnit.SECONDS) }
            runCatching { readerThread.join(STREAM_JOIN_TIMEOUT_MS) }
            error("PowerShell timed out after ${timeoutSeconds}s while updating user PATH.")
        }
        runCatching { readerThread.join(STREAM_JOIN_TIMEOUT_MS) }
        val capturedOutput = synchronized(outputBuffer) { outputBuffer.toString().trim() }
        return process.exitValue() to capturedOutput
    }

    /**
     * Escapes a string as a PowerShell expression free of quote breakout, including Unicode
     * single-quote lookalikes (`U+2018`, `U+2019`, `U+201A`, `U+201B`) that PowerShell's parser
     * treats as single-quote delimiters.
     */
    internal fun escapePowerShellSingleQuoted(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('\'')
        for (ch in value) {
            when (ch) {
                '\'' -> sb.append("''")
                '\u2018' -> sb.append("'+[char]0x2018+'")
                '\u2019' -> sb.append("'+[char]0x2019+'")
                '\u201A' -> sb.append("'+[char]0x201A+'")
                '\u201B' -> sb.append("'+[char]0x201B+'")
                else -> sb.append(ch)
            }
        }
        sb.append('\'')
        return sb.toString()
    }

    internal fun buildPosixShellInstruction(binDir: String, profilePath: String): String {
        val innerDoubleQuoted = escapePosixDoubleQuoted(binDir)
        val exportLine = "export PATH=\"$innerDoubleQuoted:\$PATH\""
        val outerSingleQuoted = escapePosixSingleQuoted(exportLine)
        return "printf '%s\\n' '$outerSingleQuoted' >> $profilePath"
    }

    internal fun escapePosixDoubleQuoted(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '\\', '"', '$', '`' -> {
                    sb.append('\\')
                    sb.append(ch)
                }
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    internal fun escapePosixSingleQuoted(value: String): String =
        value.replace("'", "'\\''")

    private fun validateBinDirPath(binDir: String) {
        require(binDir.isNotBlank()) { "CLI bin directory path must not be blank." }
        require(binDir.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "CLI bin directory path must not contain control characters."
        }
    }

    private fun normalizeDir(raw: String, caseInsensitive: Boolean): String {
        val trimmed = raw.trim().trim('"').trim().trimEnd('/', '\\')
        return if (caseInsensitive) trimmed.lowercase(Locale.ROOT) else trimmed
    }
}
