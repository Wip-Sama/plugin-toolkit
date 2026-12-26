package org.wip.plugintoolkit.features.plugin.logic

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.repository.model.ExtensionPlugin
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginInstallerHardeningTest {

    private lateinit var tempDir: File
    private lateinit var pluginsDir: File
    private lateinit var outsideDir: File

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private class FakeSettingsPersistence(
        var settings: AppSettings = AppSettings(),
        private val settingsDir: String
    ) : SettingsPersistence {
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
        tempDir = Files.createTempDirectory("plugin_installer_hardening_").toFile()
        pluginsDir = File(tempDir, "plugins").apply { mkdirs() }
        outsideDir = File(tempDir, "outside").apply { mkdirs() }
    }

    @AfterTest
    fun tearDown() {
        unmockkAll()
        deleteFileOrDirectoryQuietly(tempDir.absolutePath)
    }

    private fun createJarWithManifest(target: File, pluginId: String, version: String = "1.0.0", extraBytes: ByteArray = byteArrayOf()): File {
        target.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            zos.putNextEntry(ZipEntry("META-INF/manifest.json"))
            val manifestJson = """
                {
                  "manifestVersion": "1.0",
                  "plugin": {
                    "id": "$pluginId",
                    "name": "Demo $pluginId",
                    "version": "$version",
                    "description": "Test plugin"
                  },
                  "requirements": {
                    "minMemoryMb": 0,
                    "minExecutionTimeMs": 0
                  }
                }
            """.trimIndent()
            zos.write(manifestJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            if (extraBytes.isNotEmpty()) {
                zos.putNextEntry(ZipEntry("payload.bin"))
                zos.write(extraBytes)
                zos.closeEntry()
            }
        }
        return target
    }

    private fun TestScope.buildHarness(
        settings: AppSettings = AppSettings(),
        jarBytes: ByteArray = byteArrayOf(),
        repoPublicKey: String? = "pinned-key-1",
        maxPluginDownloadBytes: Long = PluginInstaller.DEFAULT_MAX_PLUGIN_DOWNLOAD_BYTES,
        includeContentLength: Boolean = true
    ): Harness {
        val mockEngine = MockEngine { request ->
            val url = request.url.toString()
            when {
                url == "https://repo.example/index.json" -> {
                    val keyLine = repoPublicKey?.let { "\"signPublicKey\": \"$it\"," } ?: ""
                    respond(
                        content = """
                            {
                              "name": "Secure Repo",
                              $keyLine
                              "plugins": [
                                {
                                  "name": "Demo Plugin",
                                  "pkg": "org.demo.safe",
                                  "version": "1.0.0",
                                  "fileName": "safe.jar"
                                }
                              ]
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                url.endsWith(".jar") -> {
                    val responseHeaders = if (includeContentLength) {
                        headersOf(
                            HttpHeaders.ContentType to listOf("application/java-archive"),
                            HttpHeaders.ContentLength to listOf(jarBytes.size.toString())
                        )
                    } else {
                        headersOf(HttpHeaders.ContentType, "application/java-archive")
                    }
                    respond(
                        content = jarBytes,
                        status = HttpStatusCode.OK,
                        headers = responseHeaders
                    )
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val persistence = FakeSettingsPersistence(settings = settings, settingsDir = tempDir.absolutePath)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val appConfig = mockk<SystemConfig>(relaxed = true)
        every { appConfig.PLUGINS_DIR_NAME } returns "plugins"
        every { appConfig.INSTALLED_PLUGINS_FILE_NAME } returns "installed_plugins.json"

        val fs = RealFileSystem()
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, appConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val repoManager = RepoManager(settingsRepo, client, json, backgroundScope, fs)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fs)
        val installer = PluginInstaller(
            registry = registry,
            repoManager = repoManager,
            lifecycleManager = lifecycleManager,
            settingsRepository = settingsRepo,
            jobManager = jobManager,
            client = client,
            fileSystem = fs,
            maxPluginDownloadBytes = maxPluginDownloadBytes
        )
        return Harness(installer, repoManager, registry, lifecycleManager, settingsRepo, jobManager)
    }

    private data class Harness(
        val installer: PluginInstaller,
        val repoManager: RepoManager,
        val registry: PluginRegistry,
        val lifecycleManager: PluginLifecycleManager,
        val settingsRepo: SettingsRepository,
        val jobManager: JobManager
    )

    @Test
    fun `installRemote rejects path traversal in pkg and fileName without touching outside directory`() = runTest {
        val sentinelFile = File(outsideDir, "important.txt").apply { writeText("DO NOT DELETE") }
        val validJar = createJarWithManifest(File(tempDir, "src.jar"), "org.demo.safe")
        val h = buildHarness(jarBytes = validJar.readBytes())
        h.repoManager.addRepository("https://repo.example/index.json")

        val maliciousPkgs = listOf("../outside", "a..b", "org/evil", "org\\evil", "C:evil", ".hidden", "pkg.")
        for (badPkg in maliciousPkgs) {
            val badPlugin = ExtensionPlugin(
                name = "Evil",
                fileName = "evil.jar",
                pkg = badPkg,
                version = "1.0.0",
                repoUrl = "https://repo.example/index.json"
            )
            val result = h.installer.installRemote(badPlugin, pluginsDir.absolutePath)
            assertTrue(result.isFailure, "Expected traversal pkg '$badPkg' to fail")
        }

        val maliciousFileNames = listOf("../important.txt", "sub/evil.jar", "sub\\evil.jar", "evil:ads.jar", "a..b.jar", "bad\u0000.jar")
        for (badFileName in maliciousFileNames) {
            val badPlugin = ExtensionPlugin(
                name = "Evil",
                fileName = badFileName,
                pkg = "org.demo.safe",
                version = "1.0.0",
                repoUrl = "https://repo.example/index.json"
            )
            val result = h.installer.installRemote(badPlugin, pluginsDir.absolutePath)
            assertTrue(result.isFailure, "Expected traversal fileName '$badFileName' to fail")
        }

        assertTrue(sentinelFile.exists(), "Sentinel outside file must not be deleted")
        assertEquals("DO NOT DELETE", sentinelFile.readText(), "Sentinel outside file must not be overwritten")
    }

    @Test
    fun `installRemote stages privately and rejects manifest ID mismatch before modifying existing pluginDir`() = runTest {
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), any()) } returns true

        val preExistingDir = File(pluginsDir, "org.demo.safe").apply { mkdirs() }
        val existingMarker = File(preExistingDir, "keep_me.txt").apply { writeText("existing-state") }

        val mismatchedJar = createJarWithManifest(File(tempDir, "mismatched.jar"), "org.other.attacker")
        val h = buildHarness(jarBytes = mismatchedJar.readBytes())
        h.repoManager.addRepository("https://repo.example/index.json")

        val plugin = ExtensionPlugin(
            name = "Demo",
            fileName = "safe.jar",
            pkg = "org.demo.safe",
            version = "1.0.0",
            repoUrl = "https://repo.example/index.json"
        )
        val result = h.installer.installRemote(plugin, pluginsDir.absolutePath)
        assertTrue(result.isFailure, "Mismatched manifest.plugin.id must fail")
        assertTrue(existingMarker.exists(), "Pre-existing pluginDir must remain untouched when staged validation fails")
        assertFalse(File(preExistingDir, "safe.jar").exists(), "Staged JAR must never be written to destFile on mismatch")
    }

    @Test
    fun `installRemote fails closed when strictSignatureChecking is true and repository has no public key`() = runTest {
        val validJar = createJarWithManifest(File(tempDir, "unsigned.jar"), "org.demo.safe")
        val h = buildHarness(
            settings = AppSettings(extensions = ExtensionSettings(strictSignatureChecking = true)),
            jarBytes = validJar.readBytes(),
            repoPublicKey = null
        )
        h.repoManager.addRepository("https://repo.example/index.json")
        val plugin = h.repoManager.plugins.value["https://repo.example/index.json"]!!.first()

        val result = h.installer.installRemote(plugin, pluginsDir.absolutePath)
        assertTrue(result.isFailure, "Strict checking with missing publicKey MUST fail closed")
        assertFalse(File(pluginsDir, "org.demo.safe").exists(), "Plugin directory must not be created on fail-closed rejection")
    }

    @Test
    fun `installRemote verifies actual downloaded JAR SHA-256 hash against plugin hash`() = runTest {
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), any()) } returns true

        val validJar = createJarWithManifest(File(tempDir, "hashed.jar"), "org.demo.safe")
        val jarBytes = validJar.readBytes()
        val realSha256 = PluginSecurity.computeSha256Hex(jarBytes)

        val h = buildHarness(jarBytes = jarBytes)
        h.repoManager.addRepository("https://repo.example/index.json")

        val wrongHashPlugin = ExtensionPlugin(
            name = "Demo",
            fileName = "safe.jar",
            pkg = "org.demo.safe",
            version = "1.0.0",
            repoUrl = "https://repo.example/index.json",
            hash = "0".repeat(64)
        )
        val badRes = h.installer.installRemote(wrongHashPlugin, pluginsDir.absolutePath)
        assertTrue(badRes.isFailure, "Mismatched SHA-256 hash must reject install before committing JAR")
        assertFalse(File(pluginsDir, "org.demo.safe/safe.jar").exists())

        val goodHashPlugin = wrongHashPlugin.copy(hash = "sha256:$realSha256")
        val goodRes = h.installer.installRemoteWithResult(goodHashPlugin, pluginsDir.absolutePath)
        assertTrue(goodRes.isSuccess, "Matching SHA-256 hash should succeed")
        assertEquals("org.demo.safe", goodRes.getOrThrow().pkg)
        assertTrue(File(pluginsDir, "org.demo.safe/safe.jar").exists())

        val trust = PluginTrustStore.read(File(pluginsDir, "org.demo.safe").absolutePath, RealFileSystem())
        assertNotNull(trust, "Pinned trust metadata sidecar must be persisted")
        assertEquals(PluginSecurity.publicKeyFingerprint("pinned-key-1"), trust.pinnedKeyFingerprint)
        assertEquals(realSha256, trust.jarSha256)
    }

    @Test
    fun `installRemote in non-strict mode with invalid signature returns null manifest to skip post-install setup`() = runTest {
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), any()) } returns false

        val validJar = createJarWithManifest(File(tempDir, "bad-sig.jar"), "org.demo.safe")
        val h = buildHarness(
            settings = AppSettings(extensions = ExtensionSettings(strictSignatureChecking = false)),
            jarBytes = validJar.readBytes(),
            repoPublicKey = "pinned-key-1"
        )
        h.repoManager.addRepository("https://repo.example/index.json")
        val plugin = h.repoManager.plugins.value["https://repo.example/index.json"]!!.first()

        val result = h.installer.installRemote(plugin, pluginsDir.absolutePath)
        assertTrue(result.isSuccess)
        assertNull(result.getOrNull(), "installRemote must return null manifest when !isSignatureValid so post-install setup is skipped")

        val installed = h.registry.getPlugin("org.demo.safe")
        assertNotNull(installed)
        assertFalse(installed.isEnabled)
        assertEquals("CONFIRM_SIGNATURE", installed.requiredAction)
        assertEquals("Invalid Signature", installed.loadError)

        // Direct loadPlugin on a quarantined CONFIRM_SIGNATURE plugin must also fail closed without overwriting loadError
        val loadAttempt = h.lifecycleManager.loadPlugin("org.demo.safe")
        assertTrue(loadAttempt.isFailure)
        assertEquals("Invalid Signature", h.registry.getPlugin("org.demo.safe")?.loadError)
    }

    @Test
    fun `installRemote enforces streaming download byte cap`() = runTest {
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), any()) } returns true

        val incompressible = ByteArray(4096)
        Random(42).nextBytes(incompressible)
        val oversizedJar = createJarWithManifest(
            File(tempDir, "large.jar"),
            "org.demo.safe",
            extraBytes = incompressible
        )
        assertTrue(oversizedJar.length() > 512L, "Test JAR must exceed 512-byte cap on the wire")

        val h = buildHarness(
            jarBytes = oversizedJar.readBytes(),
            maxPluginDownloadBytes = 512L
        )
        h.repoManager.addRepository("https://repo.example/index.json")
        val plugin = h.repoManager.plugins.value["https://repo.example/index.json"]!!.first()

        val result = h.installer.installRemote(plugin, pluginsDir.absolutePath)
        assertTrue(result.isFailure, "Oversized remote JAR download must be aborted at byte cap")
        assertFalse(File(pluginsDir, "org.demo.safe/safe.jar").exists())

        // Also verify mid-stream abort when Content-Length header is absent
        val chunkedHarness = buildHarness(
            jarBytes = oversizedJar.readBytes(),
            maxPluginDownloadBytes = 512L,
            includeContentLength = false
        )
        chunkedHarness.repoManager.addRepository("https://repo.example/index.json")
        val chunkedPlugin = chunkedHarness.repoManager.plugins.value["https://repo.example/index.json"]!!.first()
        val chunkedResult = chunkedHarness.installer.installRemote(chunkedPlugin, pluginsDir.absolutePath)
        assertTrue(chunkedResult.isFailure, "Chunked oversized remote JAR download must also be aborted at byte cap")
        assertFalse(File(pluginsDir, "org.demo.safe/safe.jar").exists())
    }

    @Test
    fun `installLocal rejects malicious manifest plugin id and uninstall enforces canonical containment`() = runTest {
        val h = buildHarness()

        val evilJar = createJarWithManifest(File(tempDir, "evil-local.jar"), "../outside")
        val localResult = h.installer.installLocal(evilJar.absolutePath, pluginsDir.absolutePath)
        assertTrue(localResult.isFailure, "installLocal must reject path-traversal manifest.plugin.id")

        // Valid local install returns pkg directly via installLocalWithResult
        val goodJar = createJarWithManifest(File(tempDir, "good-local.jar"), "org.local.ok")
        val goodRes = h.installer.installLocalWithResult(goodJar.absolutePath, pluginsDir.absolutePath)
        assertTrue(goodRes.isSuccess)
        assertEquals("org.local.ok", goodRes.getOrThrow().pkg)

        // Tampered registry record pointing outside managed folders must be rejected by uninstall()
        val sentinelFile = File(outsideDir, "precious.txt").apply { writeText("SAFE") }
        h.registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = "org.evil.escaped",
                name = "Escaped",
                version = "1.0.0",
                installPath = File(outsideDir, "org.evil.escaped").apply { mkdirs() }.absolutePath,
                jarFileName = "x.jar"
            )
        )
        val uninstallEscaped = h.installer.uninstall("org.evil.escaped")
        assertTrue(uninstallEscaped.isFailure, "uninstall must reject installPath outside managed folders")
        assertTrue(File(outsideDir, "org.evil.escaped").exists())
        assertTrue(sentinelFile.exists())

        // Valid uninstall inside managed folder succeeds
        val uninstallGood = h.installer.uninstall("org.local.ok")
        assertTrue(uninstallGood.isSuccess)
        assertFalse(File(pluginsDir, "org.local.ok").exists())
    }

    @Test
    fun `enqueueRemoteInstallReturningJobId returns exact job id directly`() = runTest {
        val h = buildHarness()
        val plugin = ExtensionPlugin(
            name = "Demo",
            fileName = "safe.jar",
            pkg = "org.demo.safe",
            version = "1.0.0",
            repoUrl = "https://repo.example/index.json"
        )
        val jobId1 = h.installer.enqueueRemoteInstallReturningJobId(plugin, pluginsDir.absolutePath)
        assertTrue(jobId1.startsWith("install_org.demo.safe_"))
        assertEquals(jobId1, h.jobManager.jobs.value.single().id)

        // Duplicate call returns the existing active job ID
        val jobId2 = h.installer.enqueueRemoteInstallReturningJobId(plugin, pluginsDir.absolutePath)
        assertEquals(jobId1, jobId2)
    }

    @Test
    fun `PluginLifecycleManager fails closed on missing key and keeps verifying pinned key after repo removal`() = runTest {
        val h = buildHarness(
            settings = AppSettings(extensions = ExtensionSettings(strictSignatureChecking = true))
        )

        // Case 1: Remote plugin with no repo and no pinned key must fail closed under strict checking
        val noKeyDir = File(pluginsDir, "org.demo.nokey").apply { mkdirs() }
        val noKeyJar = createJarWithManifest(File(noKeyDir, "nokey.jar"), "org.demo.nokey")
        h.registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = "org.demo.nokey",
                name = "NoKey",
                version = "1.0.0",
                installPath = noKeyDir.absolutePath,
                jarFileName = noKeyJar.name,
                repoUrl = "https://removed.example/index.json",
                isEnabled = true
            )
        )
        val noKeyResult = h.lifecycleManager.loadPlugin("org.demo.nokey")
        assertTrue(noKeyResult.isFailure, "Lifecycle load must fail closed when strict=true and publicKey=null")

        // Case 2: Pinned key stored in .plugin_trust.json still enforces verification even after repo removal
        val pinnedDir = File(pluginsDir, "org.demo.pinned").apply { mkdirs() }
        val pinnedJar = createJarWithManifest(File(pinnedDir, "pinned.jar"), "org.demo.pinned")
        val pinnedSha = PluginSecurity.computeFileSha256(pinnedJar.absolutePath)
        PluginTrustStore.write(
            pluginDir = pinnedDir.absolutePath,
            metadata = PluginTrustMetadata(
                pkg = "org.demo.pinned",
                repoUrl = "https://removed.example/index.json",
                pinnedPublicKey = "pinned-real-key",
                pinnedKeyFingerprint = PluginSecurity.publicKeyFingerprint("pinned-real-key"),
                jarFileName = pinnedJar.name,
                jarSha256 = pinnedSha,
                jarSizeBytes = pinnedJar.length()
            ),
            fileSystem = RealFileSystem()
        )
        h.registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = "org.demo.pinned",
                name = "Pinned",
                version = "1.0.0",
                installPath = pinnedDir.absolutePath,
                jarFileName = pinnedJar.name,
                repoUrl = "https://removed.example/index.json",
                isEnabled = true
            )
        )

        // Repo is NOT in settings; verify fails on unsigned jar -> must reject load using pinned key!
        val pinnedLoadFail = h.lifecycleManager.loadPlugin("org.demo.pinned")
        assertTrue(pinnedLoadFail.isFailure, "Pinned key must remain enforced after repository removal")

        // Case 3: Tampered repo key in settings that disagrees with pinned fingerprint must fail closed
        h.settingsRepo.updateSettings { s ->
            s.copy(
                extensions = s.extensions.copy(
                    repositories = listOf(
                        ExtensionRepo(
                            name = "Tampered",
                            url = "https://removed.example/index.json",
                            signPublicKey = "attacker-rotated-key"
                        )
                    )
                )
            )
        }
        val mismatchRes = h.lifecycleManager.loadPlugin("org.demo.pinned")
        assertTrue(mismatchRes.isFailure, "Pinned key mismatch against repo settings must fail closed")
        assertTrue(
            mismatchRes.exceptionOrNull()?.message?.contains("Pinned signing key mismatch") == true,
            "Expected pinned key mismatch diagnostic, got: ${mismatchRes.exceptionOrNull()?.message}"
        )

        // Case 4: On-disk JAR modified after trust metadata recorded -> digest mismatch rejected before classloading
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), any()) } returns true
        h.settingsRepo.updateSettings { s ->
            s.copy(
                extensions = s.extensions.copy(
                    repositories = listOf(
                        ExtensionRepo(
                            name = "Trusted",
                            url = "https://removed.example/index.json",
                            signPublicKey = "pinned-real-key"
                        )
                    )
                )
            )
        }
        createJarWithManifest(pinnedJar, "org.demo.pinned", version = "9.9.9", extraBytes = "swapped".toByteArray())
        val tamperedDigestRes = h.lifecycleManager.loadPlugin("org.demo.pinned")
        assertTrue(tamperedDigestRes.isFailure, "JAR modified on disk relative to pinned SHA-256 must fail closed")
        assertTrue(
            tamperedDigestRes.exceptionOrNull()?.message?.contains("digest mismatch") == true,
            "Expected digest mismatch error, got: ${tamperedDigestRes.exceptionOrNull()?.message}"
        )
    }

    @Test
    fun `installRemote downloadFile rejects HTTPS to HTTP localhost redirect downgrade even when allowInsecureLocalhost is true`() = runTest {
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), eq("pinned-key-1")) } returns true

        val validJar = createJarWithManifest(File(tempDir, "redirected.jar"), "org.demo.safe")
        val jarBytes = validJar.readBytes()
        val seenUrls = mutableListOf<String>()

        val mockEngine = MockEngine { request ->
            val url = request.url.toString()
            seenUrls.add(url)
            when (url) {
                "https://remote.example/index.json" -> respond(
                    content = """
                        {
                          "name": "Remote Repo",
                          "signPublicKey": "pinned-key-1",
                          "plugins": [
                            {
                              "name": "Demo Plugin",
                              "pkg": "org.demo.safe",
                              "version": "1.0.0",
                              "fileName": "downgrade.jar"
                            },
                            {
                              "name": "Safe Redirect Plugin",
                              "pkg": "org.demo.safe",
                              "version": "1.0.1",
                              "fileName": "https-redirect.jar"
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                "https://remote.example/plugins/org.demo.safe/downgrade.jar" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "http://127.0.0.1:8080/downgrade.jar")
                )
                "https://remote.example/plugins/org.demo.safe/https-redirect.jar" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "https://cdn.example/plugins/org.demo.safe/https-redirect.jar")
                )
                "https://cdn.example/plugins/org.demo.safe/https-redirect.jar" -> respond(
                    content = jarBytes,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentLength, jarBytes.size.toString())
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val client = HttpClient(mockEngine) { install(ContentNegotiation) { json(json) } }
        val persistence = FakeSettingsPersistence(settingsDir = tempDir.absolutePath)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val appConfig = mockk<SystemConfig>(relaxed = true)
        val fs = RealFileSystem()
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, appConfig)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val repoManager = RepoManager(
            settingsRepository = settingsRepo,
            client = client,
            jsonConfig = json,
            scope = backgroundScope,
            fileSystem = fs,
            allowInsecureLocalhost = true
        )
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fs)
        val installer = PluginInstaller(registry, repoManager, lifecycleManager, settingsRepo, jobManager, client, fs)

        repoManager.addRepository("https://remote.example/index.json")
        val plugins = repoManager.plugins.value["https://remote.example/index.json"]!!
        val downgradePlugin = plugins.first { it.fileName == "downgrade.jar" }
        val httpsRedirectPlugin = plugins.first { it.fileName == "https-redirect.jar" }

        val downgradeResult = installer.installRemote(downgradePlugin, pluginsDir.absolutePath)
        assertTrue(downgradeResult.isFailure, "HTTPS -> HTTP localhost redirect must fail even with allowInsecureLocalhost=true")
        assertTrue(
            downgradeResult.exceptionOrNull()?.message?.contains("downgrade", ignoreCase = true) == true,
            "Expected scheme downgrade rejection, got: ${downgradeResult.exceptionOrNull()?.message}"
        )
        assertTrue(
            seenUrls.none { it.startsWith("http://127.0.0.1") },
            "Downgraded plaintext localhost URL must never be requested; seen=$seenUrls"
        )
        assertFalse(File(pluginsDir, "org.demo.safe/downgrade.jar").exists())

        // Legitimate HTTPS -> HTTPS redirect continues to succeed
        val httpsResult = installer.installRemote(httpsRedirectPlugin, pluginsDir.absolutePath)
        assertTrue(httpsResult.isSuccess, "HTTPS -> HTTPS redirect should succeed: ${httpsResult.exceptionOrNull()}")
        assertTrue(File(pluginsDir, "org.demo.safe/https-redirect.jar").exists())
    }

    @Test
    fun `PluginLifecycleManager blocks tampered jarFileName in getManifest and detects pinnedPublicKey vs fingerprint mismatch`() = runTest {
        val h = buildHarness(
            settings = AppSettings(extensions = ExtensionSettings(strictSignatureChecking = true))
        )

        // Case 1: Tampered jarFileName escaping installPath must NOT be opened by getManifest()
        val outsideJar = createJarWithManifest(File(outsideDir, "secret.jar"), "org.outside.secret")
        val victimDir = File(pluginsDir, "org.demo.victim").apply { mkdirs() }
        h.registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = "org.demo.victim",
                name = "Victim",
                version = "1.0.0",
                installPath = victimDir.absolutePath,
                jarFileName = "../../outside/${outsideJar.name}",
                isEnabled = true
            )
        )
        assertNull(
            h.lifecycleManager.getManifest("org.demo.victim"),
            "getManifest must refuse jarFileName escaping plugin installPath"
        )

        // Case 2: .plugin_trust.json with mismatched pinnedPublicKey vs pinnedKeyFingerprint must fail closed even when repo is removed
        val mismatchDir = File(pluginsDir, "org.demo.corrupttrust").apply { mkdirs() }
        val mismatchJar = createJarWithManifest(File(mismatchDir, "corrupt.jar"), "org.demo.corrupttrust")
        val jarSha = PluginSecurity.computeFileSha256(mismatchJar.absolutePath)
        mockkObject(PluginSecurity)
        every { PluginSecurity.verify(any(), eq("attacker-key")) } returns true
        PluginTrustStore.write(
            pluginDir = mismatchDir.absolutePath,
            metadata = PluginTrustMetadata(
                pkg = "org.demo.corrupttrust",
                repoUrl = "https://removed.example/index.json",
                pinnedPublicKey = "attacker-key",
                pinnedKeyFingerprint = PluginSecurity.publicKeyFingerprint("original-trusted-key"),
                jarFileName = mismatchJar.name,
                jarSha256 = jarSha,
                jarSizeBytes = mismatchJar.length()
            ),
            fileSystem = RealFileSystem()
        )
        h.registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = "org.demo.corrupttrust",
                name = "CorruptTrust",
                version = "1.0.0",
                installPath = mismatchDir.absolutePath,
                jarFileName = mismatchJar.name,
                repoUrl = "https://removed.example/index.json",
                isEnabled = true
            )
        )
        val res = h.lifecycleManager.loadPlugin("org.demo.corrupttrust")
        assertTrue(res.isFailure, "Mismatched pinnedPublicKey vs pinnedKeyFingerprint must fail closed even if repo was removed")
    }

    @Test
    fun `updateLocal rejects mismatched manifest plugin id and updateRemote rejects installPath outside managed folders`() = runTest {
        val h = buildHarness()
        val origJar = createJarWithManifest(File(tempDir, "orig.jar"), "org.local.target", version = "1.0.0")
        assertTrue(h.installer.installLocal(origJar.absolutePath, pluginsDir.absolutePath).isSuccess)

        val wrongIdJar = createJarWithManifest(File(tempDir, "wrong.jar"), "org.other.hijack", version = "2.0.0")
        val badUpdate = h.installer.updateLocal("org.local.target", wrongIdJar.absolutePath)
        assertTrue(badUpdate.isFailure, "updateLocal must reject a JAR whose manifest ID differs from target pkg")
        assertNull(h.registry.getPlugin("org.other.hijack"), "Mismatched updateLocal must not install a different plugin")

        // updateRemote must refuse to write outside managed folders if registry installPath was tampered
        h.registry.addOrUpdatePlugin(
            InstalledPlugin(
                pkg = "org.demo.safe",
                name = "Escaped",
                version = "0.1.0",
                installPath = File(outsideDir, "org.demo.safe").apply { mkdirs() }.absolutePath,
                jarFileName = "old.jar",
                repoUrl = "https://repo.example/index.json"
            )
        )
        h.repoManager.addRepository("https://repo.example/index.json")
        val badRemoteUpdate = h.installer.updateRemote("org.demo.safe")
        assertTrue(badRemoteUpdate.isFailure, "updateRemote must refuse installPath outside managed folders")
    }
}
