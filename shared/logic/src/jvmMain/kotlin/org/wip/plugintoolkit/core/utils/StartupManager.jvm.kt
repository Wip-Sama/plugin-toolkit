package org.wip.plugintoolkit.core.utils

import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import org.wip.plugintoolkit.core.SystemConfig
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

actual object StartupManager {
    private const val REG_COMMAND_TIMEOUT_SECONDS: Long = 10L
    private const val OUTPUT_DRAIN_JOIN_MS: Long = 1_000L
    private const val MAX_CAPTURED_OUTPUT_CHARS: Int = 4_096
    private const val DEFAULT_WINDOWS_SYSTEM_ROOT: String = "C:\\Windows"
    private const val ASCII_FIRST_PRINTABLE: Int = 0x20
    private const val ASCII_DEL: Int = 0x7F

    private val osName = System.getProperty("os.name").lowercase(Locale.ENGLISH)
    private val isWindows = osName.contains("win")
    private val isLinux = osName.contains("linux")

    actual suspend fun setLaunchAtStartup(appConfig: SystemConfig, enabled: Boolean, minimized: Boolean) {
        if (appConfig.isPortable) return
        withContext(Dispatchers.IO) {
            if (isWindows) {
                setWindowsStartup(appConfig, enabled, minimized)
            } else if (isLinux) {
                setLinuxStartup(appConfig, enabled, minimized)
            }
        }
    }

    actual suspend fun isLaunchAtStartupEnabled(appConfig: SystemConfig): Boolean {
        if (appConfig.isPortable) return false
        return withContext(Dispatchers.IO) {
            if (isWindows) {
                isWindowsStartupEnabled(appConfig)
            } else if (isLinux) {
                isLinuxStartupEnabled(appConfig)
            } else {
                false
            }
        }
    }

    private fun getExecutablePath(): String? {
        val command = ProcessHandle.current().info().command().orElse(null)
        if (command != null && SystemFileSystem.exists(Path(command))) {
            return command
        }
        return null
    }

    private val WINDOWS_DRIVE_ROOT_REGEX = Regex("^[a-zA-Z]:[\\\\/].*")

    private fun String.containsControlChars(): Boolean =
        any { it.code < ASCII_FIRST_PRINTABLE || it.code == ASCII_DEL }

    internal fun resolveRegExePath(systemRootEnv: String? = System.getenv("SystemRoot")): String {
        val candidate = if (systemRootEnv == null || systemRootEnv.containsControlChars()) {
            null
        } else {
            systemRootEnv.trim()
        }
        val root = if (
            !candidate.isNullOrEmpty() &&
            WINDOWS_DRIVE_ROOT_REGEX.matches(candidate) &&
            !candidate.contains("..")
        ) {
            candidate
        } else {
            DEFAULT_WINDOWS_SYSTEM_ROOT
        }
        return File(root, "System32\\reg.exe").path
    }

    /**
     * Quotes and escapes a single argument for the `Exec=` key of a Freedesktop `.desktop` file.
     * Rejects control characters to prevent key injection, doubles `%` field codes,
     * and applies both Desktop Entry string escaping and Exec double-quote escaping.
     */
    internal fun formatDesktopExecArg(arg: String): String {
        require(arg.isNotEmpty()) { "Exec argument must not be empty" }
        require(!arg.containsControlChars()) {
            "Exec argument must not contain control characters"
        }
        val escaped = buildString(arg.length + 8) {
            append('"')
            for (ch in arg) {
                when (ch) {
                    '\\' -> append("\\\\\\\\")
                    '"' -> append("\\\\\"")
                    '`' -> append("\\\\`")
                    '$' -> append("\\\\$")
                    '%' -> append("%%")
                    else -> append(ch)
                }
            }
            append('"')
        }
        return escaped
    }

    internal fun buildLinuxDesktopEntryContent(
        appName: String,
        exePath: String,
        minimized: Boolean,
        backgroundFlag: String
    ): String {
        require(appName.isNotBlank() && !appName.containsControlChars()) {
            "Desktop entry appName must be non-blank and free of control characters"
        }
        val escapedAppName = appName.replace("\\", "\\\\")
        val quotedExe = formatDesktopExecArg(exePath)
        val execCommand = if (minimized && backgroundFlag.isNotBlank()) {
            "$quotedExe ${formatDesktopExecArg(backgroundFlag)}"
        } else {
            quotedExe
        }
        return """
            [Desktop Entry]
            Type=Application
            Exec=$execCommand
            Hidden=false
            NoDisplay=false
            X-GNOME-Autostart-enabled=true
            Name=$escapedAppName
            Comment=Start $escapedAppName at login
        """.trimIndent()
    }

    internal data class ProcessExecutionResult(
        val exitCode: Int?,
        val timedOut: Boolean,
        val output: String
    )

    internal fun runProcessBounded(
        command: List<String>,
        timeoutSeconds: Long = REG_COMMAND_TIMEOUT_SECONDS
    ): ProcessExecutionResult {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val outputLock = Any()
        val capturedOutput = StringBuilder()
        val drainer = Thread(
            {
                try {
                    InputStreamReader(process.inputStream, StandardCharsets.UTF_8).use { reader ->
                        val buffer = CharArray(512)
                        while (true) {
                            val read = reader.read(buffer)
                            if (read == -1) break
                            synchronized(outputLock) {
                                if (capturedOutput.length < MAX_CAPTURED_OUTPUT_CHARS) {
                                    val remaining = MAX_CAPTURED_OUTPUT_CHARS - capturedOutput.length
                                    capturedOutput.append(buffer, 0, minOf(read, remaining))
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Stream closed on process termination/destroy
                }
            },
            "ptk-startup-proc-drain"
        ).apply {
            isDaemon = true
            start()
        }

        val completed = try {
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            runCatching { process.inputStream.close() }
            drainer.join(OUTPUT_DRAIN_JOIN_MS)
            Thread.currentThread().interrupt()
            throw e
        }
        if (!completed) {
            process.destroyForcibly()
            runCatching { process.inputStream.close() }
            drainer.join(OUTPUT_DRAIN_JOIN_MS)
            val snapshot = synchronized(outputLock) { capturedOutput.toString().trim() }
            return ProcessExecutionResult(
                exitCode = null,
                timedOut = true,
                output = snapshot
            )
        }
        drainer.join(OUTPUT_DRAIN_JOIN_MS)
        val snapshot = synchronized(outputLock) { capturedOutput.toString().trim() }
        return ProcessExecutionResult(
            exitCode = process.exitValue(),
            timedOut = false,
            output = snapshot
        )
    }

    internal fun buildWindowsStartupCommand(
        regExe: String,
        registryPath: String,
        appName: String,
        exePath: String,
        minimized: Boolean,
        backgroundFlag: String
    ): List<String>? {
        if (exePath.isBlank() || exePath.containsControlChars() || '"' in exePath) {
            Logger.e { "StartupManager: Refusing to register invalid startup executable path" }
            return null
        }
        if (appName.isBlank() || appName.containsControlChars()) {
            Logger.e { "StartupManager: Refusing to register startup entry with invalid app name" }
            return null
        }
        if (registryPath.isBlank() || registryPath.containsControlChars()) {
            Logger.e { "StartupManager: Refusing to register startup entry with invalid registry path" }
            return null
        }
        if (minimized && backgroundFlag.containsControlChars()) {
            Logger.e { "StartupManager: Refusing to register startup background flag containing control characters" }
            return null
        }
        val commandLine = if (minimized && backgroundFlag.isNotBlank()) {
            "\"$exePath\" $backgroundFlag"
        } else {
            "\"$exePath\""
        }
        return listOf(
            regExe,
            "add",
            registryPath,
            "/v",
            appName,
            "/t",
            "REG_SZ",
            "/d",
            commandLine,
            "/f"
        )
    }

    private fun setWindowsStartup(appConfig: SystemConfig, enabled: Boolean, minimized: Boolean) {
        val registryPath = appConfig.WINDOWS_STARTUP_REGISTRY_PATH ?: return
        val appName = appConfig.STARTUP_APP_NAME
        val backgroundFlag = appConfig.STARTUP_FLAG_BACKGROUND
        val regExe = resolveRegExePath()
        val command = if (enabled) {
            val exePath = getExecutablePath() ?: return
            buildWindowsStartupCommand(
                regExe = regExe,
                registryPath = registryPath,
                appName = appName,
                exePath = exePath,
                minimized = minimized,
                backgroundFlag = backgroundFlag
            ) ?: return
        } else {
            listOf(regExe, "delete", registryPath, "/v", appName, "/f")
        }

        try {
            val result = runProcessBounded(command)
            if (result.timedOut) {
                Logger.w {
                    "StartupManager: Windows reg.exe timed out after ${REG_COMMAND_TIMEOUT_SECONDS}s (enabled=$enabled)"
                }
            } else if (result.exitCode != 0) {
                val logMsg = "StartupManager: Windows reg.exe exited with code ${result.exitCode} " +
                    "(enabled=$enabled): ${result.output}"
                if (enabled) {
                    Logger.w { logMsg }
                } else {
                    Logger.d { logMsg }
                }
            }
        } catch (e: Exception) {
            Logger.e(e) { "StartupManager: Failed to update Windows startup registry entry (enabled=$enabled)" }
        }
    }

    private fun isWindowsStartupEnabled(appConfig: SystemConfig): Boolean {
        val registryPath = appConfig.WINDOWS_STARTUP_REGISTRY_PATH ?: return false
        val appName = appConfig.STARTUP_APP_NAME
        val regExe = resolveRegExePath()
        return try {
            val result = runProcessBounded(listOf(regExe, "query", registryPath, "/v", appName))
            if (result.timedOut) {
                Logger.w {
                    "StartupManager: Windows reg.exe query timed out after ${REG_COMMAND_TIMEOUT_SECONDS}s"
                }
                false
            } else {
                result.exitCode == 0
            }
        } catch (e: Exception) {
            Logger.e(e) { "StartupManager: Failed to query Windows startup registry entry" }
            false
        }
    }

    private fun setLinuxStartup(appConfig: SystemConfig, enabled: Boolean, minimized: Boolean) {
        val autostartDirName = appConfig.LINUX_AUTOSTART_DIR ?: return
        val desktopFilename = appConfig.LINUX_DESKTOP_FILENAME ?: return
        val appName = appConfig.STARTUP_APP_NAME
        val backgroundFlag = appConfig.STARTUP_FLAG_BACKGROUND
        val autostartDirPath = "${System.getProperty("user.home")}/$autostartDirName"
        val autostartDir = Path(autostartDirPath)
        val desktopFile = Path("$autostartDirPath/$desktopFilename")

        try {
            if (enabled) {
                val exePath = getExecutablePath() ?: return
                if (!SystemFileSystem.exists(autostartDir)) {
                    SystemFileSystem.createDirectories(autostartDir)
                }
                writeLinuxDesktopEntry(
                    desktopFile = desktopFile,
                    appName = appName,
                    exePath = exePath,
                    minimized = minimized,
                    backgroundFlag = backgroundFlag
                )
            } else {
                if (SystemFileSystem.exists(desktopFile)) {
                    SystemFileSystem.delete(desktopFile)
                }
            }
        } catch (e: Exception) {
            Logger.e(e) { "StartupManager: Failed to update Linux autostart entry '$desktopFile' (enabled=$enabled)" }
        }
    }

    internal fun writeLinuxDesktopEntry(
        desktopFile: Path,
        appName: String,
        exePath: String,
        minimized: Boolean,
        backgroundFlag: String
    ) {
        val content = buildLinuxDesktopEntryContent(
            appName = appName,
            exePath = exePath,
            minimized = minimized,
            backgroundFlag = backgroundFlag
        )
        SystemFileSystem.sink(desktopFile).buffered().use { it.writeString(content) }
    }

    private fun isLinuxStartupEnabled(appConfig: SystemConfig): Boolean {
        val autostartDirName = appConfig.LINUX_AUTOSTART_DIR ?: return false
        val desktopFilename = appConfig.LINUX_DESKTOP_FILENAME ?: return false
        val autostartDirPath = "${System.getProperty("user.home")}/$autostartDirName"
        val desktopFile = Path("$autostartDirPath/$desktopFilename")
        return SystemFileSystem.exists(desktopFile)
    }
}
