package org.wip.plugintoolkit.core.utils

import kotlinx.io.files.Path
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StartupManagerTest {

    @Test
    fun testResolveRegExePathUsesAbsoluteSystemRootPath() {
        val customPath = StartupManager.resolveRegExePath("D:\\CustomWindows")
        assertTrue(customPath.endsWith("System32\\reg.exe") || customPath.endsWith("System32/reg.exe"))
        assertTrue(customPath.startsWith("D:\\CustomWindows"))

        val defaultPath = StartupManager.resolveRegExePath(null)
        assertTrue(defaultPath.startsWith("C:\\Windows"))
        assertTrue(defaultPath.endsWith("reg.exe"))

        // Relative, traversal, or control-character SystemRoot values must fall back safely
        val relativeFallback = StartupManager.resolveRegExePath("..\\evil")
        assertTrue(relativeFallback.startsWith("C:\\Windows"))
        val traversalFallback = StartupManager.resolveRegExePath("D:\\Windows\\..\\evil")
        assertTrue(traversalFallback.startsWith("C:\\Windows"))
        val controlFallback = StartupManager.resolveRegExePath("D:\\Windows\n")
        assertTrue(controlFallback.startsWith("C:\\Windows"))
        val driveRelativeFallback = StartupManager.resolveRegExePath("C:")
        assertTrue(driveRelativeFallback.startsWith("C:\\Windows"), "Bare drive-relative 'C:' must fall back to absolute path, got: $driveRelativeFallback")
    }

    @Test
    fun testFormatDesktopExecArgQuotesAndEscapesSpecialCharacters() {
        val pathWithSpacesAndSpecials = "/opt/Plugin Toolkit/bin/app \$HOME %u \"quoted\" `tick` \\slash"
        val formatted = StartupManager.formatDesktopExecArg(pathWithSpacesAndSpecials)

        assertTrue(formatted.startsWith("\""))
        assertTrue(formatted.endsWith("\""))
        assertTrue(formatted.contains("%%u"))
        assertTrue(formatted.contains("\\\\\$HOME"))
        assertTrue(formatted.contains("\\\\\"quoted\\\\\""))
        assertTrue(formatted.contains("\\\\`tick\\\\`"))
        assertTrue(formatted.contains("\\\\\\\\slash"))
    }

    @Test
    fun testFormatDesktopExecArgRejectsControlCharacters() {
        assertFailsWith<IllegalArgumentException> {
            StartupManager.formatDesktopExecArg("/opt/app\nExec=/bin/evil")
        }
        assertFailsWith<IllegalArgumentException> {
            StartupManager.formatDesktopExecArg("/opt/app\r--flag")
        }
        assertFailsWith<IllegalArgumentException> {
            StartupManager.formatDesktopExecArg("/opt/app\u0000")
        }
        assertFailsWith<IllegalArgumentException> {
            StartupManager.formatDesktopExecArg("/opt/app\t--arg")
        }
    }

    @Test
    fun testWriteLinuxDesktopEntryFlushesCompleteContentToDisk() {
        val tempDir = createTempDirectory("startup-desktop-test-").toFile()
        try {
            val desktopFile = File(tempDir, "plugintoolkit.desktop")
            StartupManager.writeLinuxDesktopEntry(
                desktopFile = Path(desktopFile.absolutePath),
                appName = "PluginToolkit",
                exePath = "/opt/My Apps/plugin-toolkit %u",
                minimized = true,
                backgroundFlag = "--background"
            )
            assertTrue(desktopFile.exists(), "Desktop entry file must exist on disk")
            val written = desktopFile.readText()
            assertTrue(written.isNotEmpty(), "Desktop entry file must not be 0 bytes (buffered sink must be flushed)")
            assertTrue(written.contains("[Desktop Entry]"))
            assertTrue(written.contains("Exec=\"/opt/My Apps/plugin-toolkit %%u\" \"--background\""))
            assertTrue(written.contains("Name=PluginToolkit"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testBuildLinuxDesktopEntryContentQuotesExecAndMinimizedFlag() {
        val content = StartupManager.buildLinuxDesktopEntryContent(
            appName = "PluginToolkit",
            exePath = "/home/user/My Apps/plugin-toolkit %f",
            minimized = true,
            backgroundFlag = "--background"
        )
        assertTrue(content.contains("Exec=\"/home/user/My Apps/plugin-toolkit %%f\" \"--background\""))
        assertTrue(content.contains("Name=PluginToolkit"))

        val normalContent = StartupManager.buildLinuxDesktopEntryContent(
            appName = "PluginToolkit",
            exePath = "/usr/bin/plugin-toolkit",
            minimized = false,
            backgroundFlag = "--background"
        )
        assertTrue(normalContent.contains("Exec=\"/usr/bin/plugin-toolkit\""))
        assertFalse(normalContent.contains("--background"))

        val escapedAppNameContent = StartupManager.buildLinuxDesktopEntryContent(
            appName = "My\\App",
            exePath = "/usr/bin/plugin-toolkit",
            minimized = false,
            backgroundFlag = "--background"
        )
        assertTrue(escapedAppNameContent.contains("Name=My\\\\App"))
        assertTrue(escapedAppNameContent.contains("Comment=Start My\\\\App at login"))
    }

    @Test
    fun testRunProcessBoundedDrainsOutputAndEnforcesTimeout() {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val versionResult = StartupManager.runProcessBounded(
            command = listOf(javaBin, "-version"),
            timeoutSeconds = 10L
        )
        assertFalse(versionResult.timedOut)
        assertEquals(0, versionResult.exitCode)
        assertTrue(versionResult.output.isNotBlank())

        // Verify a hung subprocess is forcefully terminated when exceeding timeout
        val sleepCmd = if (FileUtils.isWindows) {
            listOf(File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32\\ping.exe").path, "-n", "15", "127.0.0.1")
        } else {
            listOf("/bin/sleep", "15")
        }
        val timeoutResult = StartupManager.runProcessBounded(
            command = sleepCmd,
            timeoutSeconds = 1L
        )
        assertTrue(timeoutResult.timedOut)
        assertNull(timeoutResult.exitCode)
    }

    @Test
    fun testBuildWindowsStartupCommandRejectsAllControlCharacters() {
        val regExe = "C:\\Windows\\System32\\reg.exe"
        val registryPath = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"

        val valid = StartupManager.buildWindowsStartupCommand(
            regExe = regExe,
            registryPath = registryPath,
            appName = "PluginToolkit",
            exePath = "C:\\Program Files\\PluginToolkit\\app.exe",
            minimized = true,
            backgroundFlag = "--background"
        )
        assertNotNull(valid)
        assertEquals("\"C:\\Program Files\\PluginToolkit\\app.exe\" --background", valid[8])

        val controlPaths = listOf(
            "C:\\app\n.exe",
            "C:\\app\r.exe",
            "C:\\app\u0000.exe",
            "C:\\app\t.exe",
            "C:\\app\u001B.exe",
            "C:\\app\u007F.exe"
        )
        controlPaths.forEach { badPath ->
            assertNull(
                StartupManager.buildWindowsStartupCommand(
                    regExe = regExe,
                    registryPath = registryPath,
                    appName = "PluginToolkit",
                    exePath = badPath,
                    minimized = false,
                    backgroundFlag = "--background"
                ),
                "Expected control-character exePath to be rejected: $badPath"
            )
        }

        assertNull(
            StartupManager.buildWindowsStartupCommand(
                regExe = regExe,
                registryPath = registryPath,
                appName = "PluginToolkit",
                exePath = "C:\\app.exe",
                minimized = true,
                backgroundFlag = "--bg\u001B"
            )
        )
        assertNull(
            StartupManager.buildWindowsStartupCommand(
                regExe = regExe,
                registryPath = registryPath,
                appName = "PluginToolkit",
                exePath = "   ",
                minimized = false,
                backgroundFlag = "--background"
            )
        )
        assertNull(
            StartupManager.buildWindowsStartupCommand(
                regExe = regExe,
                registryPath = registryPath,
                appName = "PluginToolkit",
                exePath = "C:\\bad\"path.exe",
                minimized = false,
                backgroundFlag = "--background"
            )
        )
        assertNull(
            StartupManager.buildWindowsStartupCommand(
                regExe = regExe,
                registryPath = registryPath,
                appName = "Plugin\nToolkit",
                exePath = "C:\\app.exe",
                minimized = false,
                backgroundFlag = "--background"
            )
        )
        assertNull(
            StartupManager.buildWindowsStartupCommand(
                regExe = regExe,
                registryPath = "HKCU\\Run\r\n",
                appName = "PluginToolkit",
                exePath = "C:\\app.exe",
                minimized = false,
                backgroundFlag = "--background"
            )
        )
    }
}
