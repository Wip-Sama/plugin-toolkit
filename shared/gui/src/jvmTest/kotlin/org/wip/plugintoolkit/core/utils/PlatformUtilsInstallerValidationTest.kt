package org.wip.plugintoolkit.core.utils

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlatformUtilsInstallerValidationTest {

    private lateinit var rootTempDir: File
    private lateinit var verifiedUpdateDir: File
    private lateinit var outsideDir: File

    @BeforeTest
    fun setUp() {
        rootTempDir = Files.createTempDirectory("platform_utils_installer_test_").toFile()
        verifiedUpdateDir = File(rootTempDir, "updates").apply { mkdirs() }
        outsideDir = File(rootTempDir, "outside").apply { mkdirs() }
    }

    @AfterTest
    fun tearDown() {
        rootTempDir.deleteRecursively()
    }

    @Test
    fun validateInstallerPathAcceptsCanonicalWindowsInstallersInsideUpdateDir() {
        val msi = File(verifiedUpdateDir, "PluginToolkit-5.1.0.msi").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val exe = File(verifiedUpdateDir, "PluginToolkit-5.1.0.EXE").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }

        val validatedMsi = PlatformUtils.validateInstallerPath(
            path = msi.absolutePath,
            verifiedUpdateDir = verifiedUpdateDir,
            isWindowsPlatform = true,
            isLinuxPlatform = false,
            isMacPlatform = false
        )
        assertEquals(msi.canonicalFile, validatedMsi)

        val validatedExe = PlatformUtils.validateInstallerPath(
            path = exe.absolutePath,
            verifiedUpdateDir = verifiedUpdateDir,
            isWindowsPlatform = true,
            isLinuxPlatform = false,
            isMacPlatform = false
        )
        assertEquals(exe.canonicalFile, validatedExe)
    }

    @Test
    fun validateInstallerPathRejectsOutsidePathsNestedSubdirsSiblingPrefixTraversalAndBadFiles() {
        val outsideMsi = File(outsideDir, "evil.msi").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val nestedPluginDir = File(verifiedUpdateDir, "plugins/untrusted/files").apply { mkdirs() }
        val nestedPluginMsi = File(nestedPluginDir, "evil.msi").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val siblingPrefixDir = File(rootTempDir, "updates_evil").apply { mkdirs() }
        val siblingPrefixMsi = File(siblingPrefixDir, "evil.msi").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val traversalPath = File(verifiedUpdateDir, "../outside/evil.msi").path
        val emptyMsi = File(verifiedUpdateDir, "empty.msi").apply { writeBytes(ByteArray(0)) }
        val disallowedBat = File(verifiedUpdateDir, "installer.bat").apply { writeText("@echo off") }
        val leadingDashMsi = File(verifiedUpdateDir, "-flag.msi").apply { writeBytes(byteArrayOf(1, 2)) }

        assertNull(
            PlatformUtils.validateInstallerPath(outsideMsi.absolutePath, verifiedUpdateDir, true, false, false),
            "Installer outside verified update dir must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath(nestedPluginMsi.absolutePath, verifiedUpdateDir, true, false, false),
            "Installer nested inside plugin/job subdirectory of appDataDir must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath(siblingPrefixMsi.absolutePath, verifiedUpdateDir, true, false, false),
            "Sibling directory sharing path prefix must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath(traversalPath, verifiedUpdateDir, true, false, false),
            "Parent directory traversal must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath(emptyMsi.absolutePath, verifiedUpdateDir, true, false, false),
            "Empty installer file must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath(disallowedBat.absolutePath, verifiedUpdateDir, true, false, false),
            "Disallowed file extension must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath(leadingDashMsi.absolutePath, verifiedUpdateDir, true, false, false),
            "Leading-dash filename must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath(verifiedUpdateDir.absolutePath, verifiedUpdateDir, true, false, false),
            "Directory path must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath("   ", verifiedUpdateDir, true, false, false),
            "Blank path must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath("${verifiedUpdateDir.absolutePath}/a\u0000.msi", verifiedUpdateDir, true, false, false),
            "Null byte in path must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath("${verifiedUpdateDir.absolutePath}/a\n.msi", verifiedUpdateDir, true, false, false),
            "Control char in path must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath("${verifiedUpdateDir.absolutePath}/a\u0085.msi", verifiedUpdateDir, true, false, false),
            "C1 ISO control char in path must be rejected"
        )
        assertNull(
            PlatformUtils.validateInstallerPath("${verifiedUpdateDir.absolutePath}/installer.msi:stream", verifiedUpdateDir, true, false, false),
            "NTFS alternate data stream syntax must be rejected"
        )
    }

    @Test
    fun validateInstallerPathRejectsSymlinkWhenSupported() {
        val target = File(outsideDir, "target.msi").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val symlinkPath = verifiedUpdateDir.toPath().resolve("linked.msi")
        val created = runCatching { Files.createSymbolicLink(symlinkPath, target.toPath()) }.isSuccess
        if (!created) {
            return
        }

        assertNull(
            PlatformUtils.validateInstallerPath(
                path = symlinkPath.toString(),
                verifiedUpdateDir = verifiedUpdateDir,
                isWindowsPlatform = true,
                isLinuxPlatform = false,
                isMacPlatform = false
            ),
            "Symlink installer must be rejected"
        )
    }

    @Test
    fun validateInstallerPathValidatesLinuxDebHeaderAndMacDmg() {
        val validDeb = File(verifiedUpdateDir, "plugintoolkit_5.1.0_amd64.deb").apply {
            writeBytes("!<arch>\ndebian-binary   ".encodeToByteArray())
        }
        val malformedDeb = File(verifiedUpdateDir, "corrupt.deb").apply {
            writeText("#!/bin/sh\necho pwned\n")
        }
        val appImage = File(verifiedUpdateDir, "PluginToolkit-5.1.0.AppImage").apply {
            writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
        }
        val dmg = File(verifiedUpdateDir, "PluginToolkit-5.1.0.dmg").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }

        assertEquals(
            validDeb.canonicalFile,
            PlatformUtils.validateInstallerPath(validDeb.absolutePath, verifiedUpdateDir, false, true, false)
        )
        assertNull(
            PlatformUtils.validateInstallerPath(malformedDeb.absolutePath, verifiedUpdateDir, false, true, false),
            "Malformed .deb without ar magic header must fail closed"
        )
        assertEquals(
            appImage.canonicalFile,
            PlatformUtils.validateInstallerPath(appImage.absolutePath, verifiedUpdateDir, false, true, false)
        )
        assertNull(
            PlatformUtils.validateInstallerPath(validDeb.absolutePath, verifiedUpdateDir, false, false, true),
            ".deb must not be accepted on macOS"
        )
        assertEquals(
            dmg.canonicalFile,
            PlatformUtils.validateInstallerPath(dmg.absolutePath, verifiedUpdateDir, false, false, true)
        )
    }

    @Test
    fun windowsArgumentQuotingAndCommandBuilderEscapeSpacesQuotesAndTrailingBackslashes() {
        assertEquals("\"C:\\Program Files\\App\\setup.msi\"", PlatformUtils.quoteWindowsArgument("C:\\Program Files\\App\\setup.msi"))
        assertEquals("\"C:\\\\\"", PlatformUtils.quoteWindowsArgument("C:\\"))
        assertEquals("\"C:\\dir\\\\\"", PlatformUtils.quoteWindowsArgument("C:\\dir\\"))
        assertEquals("\"foo\\\"bar\"", PlatformUtils.quoteWindowsArgument("foo\"bar"))
        assertFailsWith<IllegalArgumentException> {
            PlatformUtils.quoteWindowsArgument("bad\narg")
        }

        assertEquals(
            "INSTALLDIR=\"C:\\Program Files\\PluginToolkit\"",
            PlatformUtils.formatWindowsMsiProperty("INSTALLDIR", "C:\\Program Files\\PluginToolkit\\")
        )
        assertEquals(
            "INSTALLDIR=\"C:\\Program Files\\PluginToolkit\"",
            PlatformUtils.formatWindowsMsiProperty("INSTALLDIR", "C:\\Program Files\\PluginToolkit\\\\")
        )
        assertEquals(
            "INSTALLDIR=\"C:\\\\\"",
            PlatformUtils.formatWindowsMsiProperty("INSTALLDIR", "C:\\")
        )
        assertEquals(
            "INSTALLDIR=\"C:\\\\\"",
            PlatformUtils.formatWindowsMsiProperty("INSTALLDIR", "C:\\\\")
        )
        assertNull(
            PlatformUtils.formatWindowsMsiProperty("INSTALLDIR", "C:\\Bad\" /qn TRANSFORMS=evil.mst"),
            "Embedded quotes in MSI property value must fail closed"
        )
        assertNull(
            PlatformUtils.formatWindowsMsiProperty("INSTALLDIR", "C:\\Bad\r\nDir"),
            "Control characters in MSI property value must fail closed"
        )

        val spacedDir = File(verifiedUpdateDir, "dir with spaces").apply { mkdirs() }
        val msi = File(spacedDir, "Plugin Toolkit 5.1.0.MSI").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val installDir = File(rootTempDir, "Program Files Install").apply { mkdirs() }
        val fakeSystemRoot = File(rootTempDir, "FakeWindows").apply { mkdirs() }
        val fakeMsiexec = File(fakeSystemRoot, "System32/msiexec.exe").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(0x4D, 0x5A))
        }

        assertNull(
            PlatformUtils.buildWindowsInstallerCommand(
                canonicalInstaller = msi.canonicalFile,
                currentInstallDir = installDir.absolutePath,
                systemRoot = null
            ),
            "MSI command must fail closed when SystemRoot/msiexec.exe cannot be resolved"
        )

        val msiCmd = PlatformUtils.buildWindowsInstallerCommand(
            canonicalInstaller = msi.canonicalFile,
            currentInstallDir = installDir.absolutePath,
            systemRoot = fakeSystemRoot.absolutePath
        )
        assertNotNull(msiCmd)
        assertEquals(fakeMsiexec.canonicalPath, msiCmd.executable)
        assertTrue(msiCmd.parameters.startsWith("/i \""))
        assertTrue(msiCmd.parameters.contains(msi.canonicalFile.path.replace('/', '\\')))
        assertTrue(msiCmd.parameters.contains("INSTALLDIR=\"${installDir.canonicalFile.path.replace('/', '\\')}\""))

        val exe = File(spacedDir, "PluginToolkit.exe").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val exeCmd = PlatformUtils.buildWindowsInstallerCommand(
            canonicalInstaller = exe.canonicalFile,
            currentInstallDir = installDir.absolutePath,
            systemRoot = null
        )
        assertNotNull(exeCmd)
        assertEquals(exe.canonicalFile.path.replace('/', '\\'), exeCmd.executable)
        assertEquals("INSTALLDIR=\"${installDir.canonicalFile.path.replace('/', '\\')}\"", exeCmd.parameters)
    }

    @Test
    fun linuxDebCommandBuilderUsesAbsoluteBinariesAndEndOfOptionsSeparator() {
        val validDeb = File(verifiedUpdateDir, "plugintoolkit.deb").apply {
            writeBytes("!<arch>\ncontent".encodeToByteArray())
        }
        val malformedDeb = File(verifiedUpdateDir, "bad.deb").apply {
            writeText("not-a-deb")
        }
        val fakePkexec = File(rootTempDir, "pkexec").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        val fakeDpkg = File(rootTempDir, "dpkg").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }

        val command = PlatformUtils.buildLinuxDebInstallCommand(
            canonicalInstaller = validDeb,
            pkexecBinary = fakePkexec,
            dpkgBinary = fakeDpkg
        )
        assertNotNull(command)
        assertEquals(
            listOf(fakePkexec.absolutePath, fakeDpkg.absolutePath, "-i", "--", validDeb.canonicalPath),
            command
        )
        assertFalse(command.any { it.contains("\n") || it.contains("\r") })

        assertNull(
            PlatformUtils.buildLinuxDebInstallCommand(malformedDeb, fakePkexec, fakeDpkg),
            "Malformed .deb must be rejected"
        )
        assertNull(
            PlatformUtils.buildLinuxDebInstallCommand(validDeb, null, fakeDpkg),
            "Missing pkexec must fail closed"
        )
        assertNull(
            PlatformUtils.buildLinuxDebInstallCommand(validDeb, fakePkexec, null),
            "Missing dpkg must fail closed"
        )
    }
}
