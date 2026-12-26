package org.wip.plugintoolkit.features.plugin.logic

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginLifecycleStatus
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PluginScannerHardeningTest {

    private lateinit var tempDir: File
    private lateinit var pluginsDir: File

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private class FakeSettingsPersistence(private val settingsDir: String) : SettingsPersistence {
        var settings = AppSettings()
        override suspend fun load(): AppSettings = settings
        override suspend fun save(settings: AppSettings) {
            this.settings = settings
        }

        override fun getSettingsDir(): String = settingsDir
        override fun getJobsDir(): String = "$settingsDir/jobs"
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("plugin_scanner_hardening_").toFile()
        pluginsDir = File(tempDir, "plugins").apply { mkdirs() }
    }

    @AfterTest
    fun tearDown() {
        deleteFileOrDirectoryQuietly(tempDir.absolutePath)
    }

    private fun writePluginJar(target: File, pkg: String, payload: String) {
        target.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            zos.putNextEntry(ZipEntry("META-INF/manifest.json"))
            zos.write(
                """
                {
                  "manifestVersion": "1.0",
                  "plugin": {
                    "id": "$pkg",
                    "name": "Scanner Test Plugin",
                    "version": "1.0.0",
                    "description": "Test"
                  },
                  "requirements": {
                    "minMemoryMb": 0,
                    "minExecutionTimeMs": 0
                  }
                }
                """.trimIndent().toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("data.txt"))
            zos.write(payload.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
    }

    @Test
    fun `rescanManagedFolders preserves isValidated when JAR hash and size match and resets on swap`() = runTest {
        val persistence = FakeSettingsPersistence(tempDir.absolutePath)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val appConfig = mockk<SystemConfig>(relaxed = true)
        every { appConfig.PLUGINS_DIR_NAME } returns "plugins"
        every { appConfig.INSTALLED_PLUGINS_FILE_NAME } returns "installed_plugins.json"

        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, appConfig)
        val scanner = PluginScanner(registry, appConfig, RealFileSystem())

        val pkg = "org.scanner.sample"
        val pluginDir = File(pluginsDir, pkg).apply { mkdirs() }
        val jarFile = File(pluginDir, "sample.jar")
        writePluginJar(jarFile, pkg, "original-content-v1")

        val originalSha = PluginSecurity.computeFileSha256(jarFile.absolutePath)
        assertNotNull(originalSha)
        PluginTrustStore.write(
            pluginDir = pluginDir.absolutePath,
            metadata = PluginTrustMetadata(
                pkg = pkg,
                repoUrl = "https://repo.example/index.json",
                pinnedPublicKey = "pinned-key",
                pinnedKeyFingerprint = PluginSecurity.publicKeyFingerprint("pinned-key"),
                jarFileName = jarFile.name,
                jarSha256 = originalSha,
                jarSizeBytes = jarFile.length()
            ),
            fileSystem = RealFileSystem()
        )

        val initialInstalled = InstalledPlugin(
            pkg = pkg,
            name = "Scanner Test Plugin",
            version = "1.0.0",
            installPath = pluginDir.absolutePath.replace('\\', '/'),
            jarFileName = jarFile.name,
            repoUrl = "https://repo.example/index.json",
            isEnabled = true,
            isValidated = true,
            status = PluginLifecycleStatus.VALIDATED
        )
        File(pluginsDir, "installed_plugins.json").writeText(
            json.encodeToString(listOf(initialInstalled))
        )

        // 1. Unchanged repo-backed JAR preserves isValidated = true
        scanner.rescanManagedFolders()
        val afterCleanScan = registry.getPlugin(pkg)
        assertNotNull(afterCleanScan)
        assertTrue(afterCleanScan.isValidated, "Unchanged JAR must preserve isValidated = true")

        // 2. Same-size / in-place JAR content swap on a repo-backed plugin MUST reset isValidated = false
        // AND MUST preserve the original trusted SHA-256 & pinned key (never blessing the tampered JAR).
        writePluginJar(jarFile, pkg, "TAMPERED-content-v1")
        scanner.rescanManagedFolders()
        val afterHashSwap = registry.getPlugin(pkg)
        assertNotNull(afterHashSwap)
        assertFalse(afterHashSwap.isValidated, "Swapped JAR with changed SHA-256 must reset isValidated = false")
        assertEquals(PluginLifecycleStatus.PENDING_SETUP, afterHashSwap.status)

        val preservedRepoTrust = PluginTrustStore.read(pluginDir.absolutePath, RealFileSystem())
        assertNotNull(preservedRepoTrust)
        assertEquals("pinned-key", preservedRepoTrust.pinnedPublicKey)
        assertEquals(
            originalSha,
            preservedRepoTrust.jarSha256,
            "Repo-backed trust metadata must keep original installed JAR hash so LifecycleManager rejects the swap"
        )

        // 3. Unpinned local plugin swap resets isValidated = false and updates local baseline for subsequent scans
        val localPkg = "org.scanner.local"
        val localDir = File(pluginsDir, localPkg).apply { mkdirs() }
        val localJar = File(localDir, "local.jar")
        writePluginJar(localJar, localPkg, "local-v1")
        val localShaV1 = PluginSecurity.computeFileSha256(localJar.absolutePath)
        assertNotNull(localShaV1)
        PluginTrustStore.write(
            pluginDir = localDir.absolutePath,
            metadata = PluginTrustMetadata(
                pkg = localPkg,
                repoUrl = null,
                pinnedPublicKey = null,
                pinnedKeyFingerprint = null,
                jarFileName = localJar.name,
                jarSha256 = localShaV1,
                jarSizeBytes = localJar.length()
            ),
            fileSystem = RealFileSystem()
        )
        val localInstalled = InstalledPlugin(
            pkg = localPkg,
            name = "Scanner Test Plugin",
            version = "1.0.0",
            installPath = localDir.absolutePath.replace('\\', '/'),
            jarFileName = localJar.name,
            repoUrl = null,
            isEnabled = true,
            isValidated = true,
            status = PluginLifecycleStatus.VALIDATED
        )
        File(pluginsDir, "installed_plugins.json").writeText(
            json.encodeToString(listOf(afterHashSwap, localInstalled))
        )

        // Clean scan keeps local plugin validated
        scanner.rescanManagedFolders()
        assertTrue(registry.getPlugin(localPkg)!!.isValidated)

        // Different-size swap resets isValidated = false and refreshes local baseline
        writePluginJar(localJar, localPkg, "much-larger-swapped-payload-".repeat(20))
        scanner.rescanManagedFolders()
        val afterLocalSizeSwap = registry.getPlugin(localPkg)
        assertNotNull(afterLocalSizeSwap)
        assertFalse(afterLocalSizeSwap.isValidated, "Swapped local JAR with changed size must reset isValidated = false")
        assertEquals(
            PluginSecurity.computeFileSha256(localJar.absolutePath),
            PluginTrustStore.read(localDir.absolutePath, RealFileSystem())?.jarSha256
        )

        // 4. Trust sidecar copied from another package (pkg mismatch) must reset isValidated = false
        val spoofedInstalled = afterLocalSizeSwap.copy(isValidated = true, status = PluginLifecycleStatus.VALIDATED)
        File(pluginsDir, "installed_plugins.json").writeText(
            json.encodeToString(listOf(afterHashSwap, spoofedInstalled))
        )
        PluginTrustStore.write(
            pluginDir = localDir.absolutePath,
            metadata = PluginTrustMetadata(
                pkg = "org.different.other",
                repoUrl = null,
                pinnedPublicKey = null,
                pinnedKeyFingerprint = null,
                jarFileName = localJar.name,
                jarSha256 = PluginSecurity.computeFileSha256(localJar.absolutePath),
                jarSizeBytes = localJar.length()
            ),
            fileSystem = RealFileSystem()
        )
        scanner.rescanManagedFolders()
        assertFalse(
            registry.getPlugin(localPkg)!!.isValidated,
            "Trust metadata with mismatched pkg must reset isValidated = false"
        )
    }
}
