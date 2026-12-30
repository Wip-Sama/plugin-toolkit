package org.wip.plugintoolkit.core

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SystemConfigDetectorTest {
    private lateinit var tempRoot: File

    @BeforeTest
    fun setup() {
        tempRoot = Files.createTempDirectory("plugintoolkit_sysconfig_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun testCwdPortableMarkerIsRejectedWithoutExplicitOptIn() {
        val untrustedCwd = File(tempRoot, "untrusted_cwd").apply { mkdirs() }
        File(untrustedCwd, ".portable").writeText("portable=true\n")
        val appJar = File(tempRoot, "install/app/core.jar").apply {
            parentFile.mkdirs()
            writeText("fake-jar")
        }

        val config = SystemConfigDetector.detectInternal(
            args = emptyArray(),
            explicitPortable = false,
            explicitPortableDir = null,
            userDirProvider = { untrustedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { appJar }
        )

        assertFalse(config.isPortable, "Untrusted CWD .portable marker must NOT enable portable mode silently")
        assertIs<DefaultSystemConfig>(config)
    }

    @Test
    fun testPublicDetectIgnoresCwdPortableMarker() {
        val untrustedCwd = File(tempRoot, "public_untrusted_cwd").apply { mkdirs() }
        File(untrustedCwd, ".portable").writeText("portable=true\n")

        val originalUserDir = System.getProperty("user.dir")
        val originalPortable = System.getProperty(SystemConfigDetector.PROP_PORTABLE)
        val originalPortableDir = System.getProperty(SystemConfigDetector.PROP_PORTABLE_DIR)
        try {
            System.setProperty("user.dir", untrustedCwd.absolutePath)
            System.clearProperty(SystemConfigDetector.PROP_PORTABLE)
            System.clearProperty(SystemConfigDetector.PROP_PORTABLE_DIR)

            val config = SystemConfigDetector.detect(args = emptyArray())
            assertFalse(config.isPortable, "SystemConfigDetector.detect() must ignore .portable in user.dir")
        } finally {
            System.setProperty("user.dir", originalUserDir)
            if (originalPortable != null) {
                System.setProperty(SystemConfigDetector.PROP_PORTABLE, originalPortable)
            } else {
                System.clearProperty(SystemConfigDetector.PROP_PORTABLE)
            }
            if (originalPortableDir != null) {
                System.setProperty(SystemConfigDetector.PROP_PORTABLE_DIR, originalPortableDir)
            } else {
                System.clearProperty(SystemConfigDetector.PROP_PORTABLE_DIR)
            }
        }
    }

    @Test
    fun testExplicitCliAndPropertyOptInsEnablePortableMode() {
        val cwd = File(tempRoot, "cwd").apply { mkdirs() }
        val customDir = File(tempRoot, "custom_portable").apply { mkdirs() }

        val viaExplicitFlag = SystemConfigDetector.detectInternal(
            explicitPortable = true,
            userDirProvider = { cwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { null }
        )
        assertIs<PortableSystemConfig>(viaExplicitFlag)
        assertEquals(cwd.absolutePath, viaExplicitFlag.baseDir)

        val viaCliFlag = SystemConfigDetector.detectInternal(
            args = arrayOf("--portable"),
            userDirProvider = { cwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { null }
        )
        assertIs<PortableSystemConfig>(viaCliFlag)
        assertEquals(cwd.absolutePath, viaCliFlag.baseDir)

        val viaJvmFlag = SystemConfigDetector.detectInternal(
            userDirProvider = { cwd },
            systemPropertyProvider = { key ->
                if (key == SystemConfigDetector.PROP_PORTABLE) "true" else null
            },
            executableFileProvider = { null },
            codeSourceFileProvider = { null }
        )
        assertIs<PortableSystemConfig>(viaJvmFlag)
        assertEquals(cwd.absolutePath, viaJvmFlag.baseDir)

        val viaCliDir = SystemConfigDetector.detectInternal(
            args = arrayOf("--portable-dir", customDir.absolutePath),
            userDirProvider = { cwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { null }
        )
        assertIs<PortableSystemConfig>(viaCliDir)
        assertEquals(customDir.absolutePath, viaCliDir.baseDir)

        val viaCliDirEquals = SystemConfigDetector.detectInternal(
            args = arrayOf("--portable-dir=${customDir.absolutePath}"),
            userDirProvider = { cwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { null }
        )
        assertIs<PortableSystemConfig>(viaCliDirEquals)
        assertEquals(customDir.absolutePath, viaCliDirEquals.baseDir)

        val viaJvmDir = SystemConfigDetector.detectInternal(
            userDirProvider = { cwd },
            systemPropertyProvider = { key ->
                if (key == SystemConfigDetector.PROP_PORTABLE_DIR) customDir.absolutePath else null
            },
            executableFileProvider = { null },
            codeSourceFileProvider = { null }
        )
        assertIs<PortableSystemConfig>(viaJvmDir)
        assertEquals(customDir.absolutePath, viaJvmDir.baseDir)
    }

    @Test
    fun testAdjacentCodeSourcePortableMarkerIsDetected() {
        val unrelatedCwd = File(tempRoot, "unrelated_cwd").apply { mkdirs() }

        // Marker in codeSource grandparent (e.g. <appRoot>/app/core.jar + <appRoot>/.portable)
        val appRoot = File(tempRoot, "portable_app_root").apply { mkdirs() }
        val appJar = File(appRoot, "app/shared-core.jar").apply {
            parentFile.mkdirs()
            writeText("fake-jar")
        }
        File(appRoot, ".portable").writeText("portable=true\n")

        val fromGrandParent = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { appJar }
        )
        assertTrue(fromGrandParent.isPortable)
        assertIs<PortableSystemConfig>(fromGrandParent)
        assertEquals(appRoot.absolutePath, fromGrandParent.baseDir)

        // Marker in codeSource parent directory directly
        val flatAppDir = File(tempRoot, "portable_flat_dir").apply { mkdirs() }
        val flatJar = File(flatAppDir, "shared-core.jar").apply { writeText("fake-jar") }
        File(flatAppDir, ".portable").writeText("portable=true\n")

        val fromParent = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { flatJar }
        )
        assertTrue(fromParent.isPortable)
        assertIs<PortableSystemConfig>(fromParent)
        assertEquals(flatAppDir.absolutePath, fromParent.baseDir)
    }

    @Test
    fun testAdjacentExecutablePortableMarkerIsDetected() {
        val unrelatedCwd = File(tempRoot, "cwd").apply { mkdirs() }
        val exeRoot = File(tempRoot, "jpackage_root").apply { mkdirs() }
        val linuxExe = File(exeRoot, "bin/PluginToolkit").apply {
            parentFile.mkdirs()
            writeText("fake-bin")
        }
        File(exeRoot, ".portable").writeText("portable=true\n")

        val config = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { linuxExe },
            codeSourceFileProvider = { null }
        )
        assertTrue(config.isPortable)
        assertIs<PortableSystemConfig>(config)
        assertEquals(exeRoot.absolutePath, config.baseDir)
    }

    @Test
    fun testLinuxMacBundledCliAndDirectoryCodeSourceLayoutsAreDetectedWithoutArbitraryWalkUp() {
        val unrelatedCwd = File(tempRoot, "unrelated_cwd").apply { mkdirs() }

        // 1. Linux jpackage lib/app/*.jar when jpackage.app-path is unset
        val linuxRoot = File(tempRoot, "linux_jpackage").apply { mkdirs() }
        val linuxJar = File(linuxRoot, "lib/app/shared-core.jar").apply {
            parentFile.mkdirs()
            writeText("jar")
        }
        File(linuxRoot, ".portable").writeText("portable=true\n")
        val linuxCfg = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { linuxJar }
        )
        assertIs<PortableSystemConfig>(linuxCfg, "Linux lib/app/*.jar bundle should detect <appRoot>/.portable")
        assertEquals(linuxRoot.absolutePath, linuxCfg.baseDir)

        // 2. macOS .app Contents/app/*.jar and Contents/MacOS/PluginToolkit
        val macAppRoot = File(tempRoot, "PluginToolkit.app").apply { mkdirs() }
        val macJar = File(macAppRoot, "Contents/app/shared-core.jar").apply {
            parentFile.mkdirs()
            writeText("jar")
        }
        val macExe = File(macAppRoot, "Contents/MacOS/PluginToolkit").apply {
            parentFile.mkdirs()
            writeText("bin")
        }
        File(macAppRoot, ".portable").writeText("portable=true\n")
        val macJarCfg = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { macJar }
        )
        assertIs<PortableSystemConfig>(macJarCfg, "macOS Contents/app/*.jar should detect .app/.portable")
        assertEquals(macAppRoot.absolutePath, macJarCfg.baseDir)

        val macExeCfg = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { macExe },
            codeSourceFileProvider = { null }
        )
        assertIs<PortableSystemConfig>(macExeCfg, "macOS Contents/MacOS/PluginToolkit should detect .app/.portable")
        assertEquals(macAppRoot.absolutePath, macExeCfg.baseDir)

        // 3. Bundled CLI cli/lib/*.jar
        val cliBundleRoot = File(tempRoot, "cli_portable_bundle").apply { mkdirs() }
        val cliJar = File(cliBundleRoot, "cli/lib/shared-core.jar").apply {
            parentFile.mkdirs()
            writeText("jar")
        }
        File(cliBundleRoot, ".portable").writeText("portable=true\n")
        val cliCfg = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { cliJar }
        )
        assertIs<PortableSystemConfig>(cliCfg, "Bundled CLI cli/lib/*.jar should detect <appRoot>/.portable")
        assertEquals(cliBundleRoot.absolutePath, cliCfg.baseDir)

        // 4. Untrusted arbitrary 3-level ancestor must NOT be detected
        val arbitraryRoot = File(tempRoot, "untrusted_downloads").apply { mkdirs() }
        val arbitraryJar = File(arbitraryRoot, "sub1/sub2/shared-core.jar").apply {
            parentFile.mkdirs()
            writeText("jar")
        }
        File(arbitraryRoot, ".portable").writeText("portable=true\n")
        val arbitraryCfg = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { arbitraryJar }
        )
        assertIs<DefaultSystemConfig>(arbitraryCfg, "Arbitrary 3-level ancestor .portable must NOT trigger portable mode")

        // 5. Exploded directory codeSource containing .portable directly
        val explodedDir = File(tempRoot, "exploded_portable").apply { mkdirs() }
        File(explodedDir, ".portable").writeText("portable=true\n")
        val explodedCfg = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { null },
            codeSourceFileProvider = { explodedDir }
        )
        assertIs<PortableSystemConfig>(explodedCfg, "Exploded directory codeSource with .portable directly inside should be detected")
        assertEquals(explodedDir.absolutePath, explodedCfg.baseDir)

        // 6. Relative executable file path without parent component must not crash
        val relativeExeCfg = SystemConfigDetector.detectInternal(
            userDirProvider = { unrelatedCwd },
            systemPropertyProvider = { null },
            executableFileProvider = { File("PluginToolkit.exe") },
            codeSourceFileProvider = { null }
        )
        assertIs<DefaultSystemConfig>(relativeExeCfg)
    }
}
