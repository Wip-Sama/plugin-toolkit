package org.wip.plugintoolkit.features.plugin.logic

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.koin.core.module.Module
import org.koin.dsl.module
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.PluginAction
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginModuleProvider
import org.wip.plugintoolkit.api.PluginRequest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PluginSignal
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.RelativePath
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.MasterKeyStore
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.core.utils.SecureStorage
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// --- Minimal API-only plugin fixture classes packaged into test JARs ---

class W2B2TestStubProcessor : DataProcessor {
    override suspend fun process(request: PluginRequest, context: PluginContext): ExecutionResult =
        ExecutionResult.Success(PluginResponse(result = JsonNull))
}

class W2B2ThrowingShutdownModuleProvider : PluginModuleProvider {
    override fun getKoinModule(settings: Map<String, JsonElement>): Module = module {
        single<PluginEntry> { W2B2ThrowingShutdownPluginEntry() }
    }
}

class W2B2ThrowingShutdownPluginEntry : PluginEntry {
    override fun getManifest(): Result<PluginManifest> = Result.success(
        PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(
                id = "org.wip.w2b2.throwingshutdown",
                name = "Throwing Shutdown",
                version = "1.0.0",
                description = "Throws in shutdown()"
            ),
            requirements = Requirements(minMemoryMb = 16, minExecutionTimeMs = 10)
        )
    )

    override fun getProcessor(): Result<DataProcessor> = Result.success(W2B2TestStubProcessor())
    override fun setDebug(isDebug: Boolean) {}
    override fun shutdown() {
        throw IllegalStateException("Boom during shutdown()")
    }
}

class W2B2RelocatableModuleProvider : PluginModuleProvider {
    override fun getKoinModule(settings: Map<String, JsonElement>): Module = module {
        single<PluginEntry> { W2B2RelocatablePluginEntry() }
    }
}

class W2B2RelocatablePluginEntry : PluginEntry {
    override fun getManifest(): Result<PluginManifest> = Result.success(
        PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(
                id = "org.wip.w2b2.relocatable",
                name = "Relocatable Plugin",
                version = "1.0.0",
                description = "Used to test lock ordering and explicit installPath"
            ),
            requirements = Requirements(minMemoryMb = 16, minExecutionTimeMs = 10)
        )
    )

    override fun getProcessor(): Result<DataProcessor> = Result.success(W2B2TestStubProcessor())
    override fun setDebug(isDebug: Boolean) {}
}

class W2B2FailingModuleProvider : PluginModuleProvider {
    override fun getKoinModule(settings: Map<String, JsonElement>): Module {
        throw IllegalStateException("Simulated module creation failure")
    }
}

class W2B2AuditRegressionTest {

    private lateinit var tempDir: File

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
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

    private fun testKeyStore(): MasterKeyStore {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return object : MasterKeyStore {
            override fun loadOrCreateKey(): ByteArray = key.copyOf()
        }
    }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("w2b2_audit_regression_").toFile()
        SecureStorage.setMasterKeyStoreForTesting(testKeyStore())
    }

    @AfterTest
    fun tearDown() {
        PluginLoader.unloadAll()
        SecureStorage.setMasterKeyStoreForTesting(null)
        tempDir.deleteRecursively()
    }

    private fun buildPluginJar(
        jarFile: File,
        providerClass: Class<*>?,
        extraClasses: List<Class<*>> = emptyList(),
        resources: Map<String, ByteArray> = emptyMap()
    ) {
        jarFile.parentFile?.mkdirs()
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            if (providerClass != null) {
                jos.putNextEntry(JarEntry("META-INF/services/${PluginModuleProvider::class.java.name}"))
                jos.write(providerClass.name.toByteArray(Charsets.UTF_8))
                jos.closeEntry()
            }
            val classes = buildList {
                if (providerClass != null) add(providerClass)
                addAll(extraClasses)
            }
            for (clazz in classes) {
                val path = clazz.name.replace('.', '/') + ".class"
                val bytes = clazz.classLoader.getResourceAsStream(path)?.readBytes()
                    ?: error("Missing bytecode resource for ${clazz.name}")
                jos.putNextEntry(JarEntry(path))
                jos.write(bytes)
                jos.closeEntry()
            }
            for ((name, bytes) in resources) {
                jos.putNextEntry(JarEntry(name))
                jos.write(bytes)
                jos.closeEntry()
            }
        }
    }

    private fun createAppConfig(
        pluginsDirName: String = "plugins",
        installedFileName: String = "installed_plugins.json"
    ): SystemConfig {
        val config = mockk<SystemConfig>(relaxed = true)
        every { config.PLUGINS_DIR_NAME } returns pluginsDirName
        every { config.INSTALLED_PLUGINS_FILE_NAME } returns installedFileName
        return config
    }

    private fun assertOwnerOnlyPermissions(file: File) {
        val aclView = Files.getFileAttributeView(file.toPath(), AclFileAttributeView::class.java)
        if (aclView != null) {
            assertEquals(1, aclView.acl.size, "Expected exactly 1 owner-only ACL entry on ${file.name}")
            assertEquals(aclView.owner, aclView.acl.first().principal())
        }
        val posixView = Files.getFileAttributeView(file.toPath(), PosixFileAttributeView::class.java)
        if (posixView != null) {
            val perms = posixView.readAttributes().permissions()
            assertFalse(perms.contains(PosixFilePermission.GROUP_READ), "Group read must be revoked on ${file.name}")
            assertFalse(perms.contains(PosixFilePermission.GROUP_WRITE), "Group write must be revoked on ${file.name}")
            assertFalse(perms.contains(PosixFilePermission.OTHERS_READ), "Others read must be revoked on ${file.name}")
            assertFalse(perms.contains(PosixFilePermission.OTHERS_WRITE), "Others write must be revoked on ${file.name}")
        }
    }

    // --- P0-3: HostFileSystem cast denial & ChildFirstClassLoader host isolation ---

    @Test
    fun `P0-3 context hostFileSystem cannot be cast to DynamicHostFileSystem or reflectively invoked for grantAccess`() =
        runTest {
            val allowedDir = File(tempDir, "allowed").apply { mkdirs() }
            val outsideDir = File(tempDir, "outside").apply { mkdirs() }
            val allowedFile = File(allowedDir, "ok.txt").apply { writeText("hello") }
            val outsideFile = File(outsideDir, "secret.txt").apply { writeText("nope") }
            val installDir = File(tempDir, "plugin_hostfs").apply { mkdirs() }

            val persistence = FakeSettingsPersistence(settingsDir = tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, createAppConfig())
            val jobManager = JobManager(backgroundScope, settingsRepo)
            val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, RealFileSystem())
            val pkg = "org.wip.w2b2.hostfs"
            registry.addOrUpdatePlugin(InstalledPlugin(pkg, "HostFs Test", "1.0.0", installDir.absolutePath))

            val ctx = lifecycleManager.createPluginContext(
                pkg = pkg,
                allowedPaths = listOf(allowedDir.canonicalPath),
                isDestructiveAllowed = false
            )

            assertFalse(
                ctx.hostFileSystem is DynamicHostFileSystem,
                "Plugin-facing hostFileSystem must NOT implement DynamicHostFileSystem"
            )
            assertFalse(
                ctx.hostFileSystem is TrackingHostFileSystem,
                "Plugin-facing hostFileSystem must NOT be TrackingHostFileSystem directly"
            )
            assertFalse(
                ctx.hostFileSystem is HostFileSystemImpl,
                "Plugin-facing hostFileSystem must NOT be HostFileSystemImpl directly"
            )
            val grantMethod = ctx.hostFileSystem.javaClass.methods.find { it.name == "grantAccess" }
            assertNull(grantMethod, "Plugin-facing hostFileSystem must expose no public grantAccess method")

            val declaredGrantMethod = ctx.hostFileSystem.javaClass.declaredMethods.find { it.name == "grantAccess" }
            assertNull(declaredGrantMethod, "RestrictedHostFileSystem must not even declare grantAccess")

            // Allowed path still reads and tracks usage
            assertEquals("hello", ctx.hostFileSystem.readTextFile(allowedFile.canonicalPath))
            assertTrue((ctx as DefaultPluginContext).tracker.bytesRead >= 5L)

            // Outside path remains denied
            assertFailsWith<SecurityException> {
                ctx.hostFileSystem.readTextFile(outsideFile.canonicalPath)
            }
        }

    @Test
    fun `P0-3 ChildFirstClassLoader blocks host internals and allows JDK plus plugin-api ABI`() {
        val jarFile = File(tempDir, "isolation-plugin.jar")
        buildPluginJar(
            jarFile = jarFile,
            providerClass = W2B2RelocatableModuleProvider::class.java,
            extraClasses = listOf(W2B2RelocatablePluginEntry::class.java, W2B2TestStubProcessor::class.java)
        )

        ChildFirstClassLoader(arrayOf(jarFile.toURI().toURL()), this::class.java.classLoader).use { loader ->
            val blockedClasses = listOf(
                "org.wip.plugintoolkit.core.utils.SecureStorage",
                "org.wip.plugintoolkit.core.utils.AppLockManager",
                "org.wip.plugintoolkit.features.settings.logic.SettingsRepository",
                "org.wip.plugintoolkit.features.plugin.logic.PluginManager",
                "org.wip.plugintoolkit.features.job.logic.JobManager",
                "org.wip.plugintoolkit.features.plugin.logic.DynamicHostFileSystem",
                "org.wip.plugintoolkit.features.plugin.logic.TrackingHostFileSystem",
                "org.wip.plugintoolkit.features.plugin.logic.HostFileSystemImpl",
                "org.koin.core.context.GlobalContext",
                "com.sun.jna.Native"
            )
            for (className in blockedClasses) {
                assertFailsWith<ClassNotFoundException>("Expected ClassNotFoundException for $className") {
                    loader.loadClass(className)
                }
            }

            // Allowed JDK, plugin-api, Kotlin/coroutines/serialization/Koin DSL, and plugin-bundled classes
            val allowedClasses = listOf(
                "java.lang.String",
                "javax.crypto.Cipher",
                "org.wip.plugintoolkit.api.PluginEntry",
                "org.wip.plugintoolkit.api.PluginContext",
                "kotlin.Unit",
                "kotlinx.coroutines.CoroutineScope",
                "kotlinx.serialization.json.JsonElement",
                "org.koin.core.module.Module",
                W2B2RelocatablePluginEntry::class.java.name
            )
            for (className in allowedClasses) {
                assertNotNull(loader.loadClass(className), "Expected $className to be resolvable")
            }
        }
    }

    // --- P0-8: PluginLoader error-path close, shutdown() isolation, deadlock fix & explicit installPath ---

    @Test
    fun `P0-8 PluginLoader closes classloader on load failures so JAR can be deleted immediately`() {
        val noSpiJar = File(tempDir, "no-spi.jar")
        buildPluginJar(noSpiJar, providerClass = null)
        assertTrue(PluginLoader.loadPlugin(noSpiJar.absolutePath).isFailure)
        assertTrue(noSpiJar.delete(), "JAR lock must be released after missing-SPI load failure")

        val failingModuleJar = File(tempDir, "failing-module.jar")
        buildPluginJar(failingModuleJar, providerClass = W2B2FailingModuleProvider::class.java)
        assertTrue(PluginLoader.loadPlugin(failingModuleJar.absolutePath).isFailure)
        assertTrue(failingModuleJar.delete(), "JAR lock must be released after getKoinModule failure")
    }

    @Test
    fun `P0-8 PluginLoader unloadPlugin still closes Koin and classloader when shutdown throws`() {
        val jarFile = File(tempDir, "throwing-shutdown.jar")
        buildPluginJar(
            jarFile = jarFile,
            providerClass = W2B2ThrowingShutdownModuleProvider::class.java,
            extraClasses = listOf(W2B2ThrowingShutdownPluginEntry::class.java, W2B2TestStubProcessor::class.java)
        )

        val loadRes = PluginLoader.loadPlugin(jarFile.absolutePath)
        assertTrue(loadRes.isSuccess)
        assertNotNull(PluginLoader.getPluginById("org.wip.w2b2.throwingshutdown"))

        // Must not propagate shutdown() exception and must still close classloader so JAR deletes on Windows
        PluginLoader.unloadPlugin(jarFile.absolutePath)
        assertNull(PluginLoader.getPluginById("org.wip.w2b2.throwingshutdown"))
        assertTrue(jarFile.delete(), "JAR must be deletable even when entry.shutdown() throws")
    }

    @Test
    fun `P0-8 PluginLoader relocates same pluginId concurrently without AB-BA deadlock and preserves installPath`() =
        runBlocking {
            val jarA = File(tempDir, "staged_a/verified.jar")
            val jarB = File(tempDir, "staged_b/verified.jar")
            val realInstallDir = File(tempDir, "real_install/org.wip.w2b2.relocatable").apply { mkdirs() }
            buildPluginJar(
                jarFile = jarA,
                providerClass = W2B2RelocatableModuleProvider::class.java,
                extraClasses = listOf(W2B2RelocatablePluginEntry::class.java, W2B2TestStubProcessor::class.java)
            )
            buildPluginJar(
                jarFile = jarB,
                providerClass = W2B2RelocatableModuleProvider::class.java,
                extraClasses = listOf(W2B2RelocatablePluginEntry::class.java, W2B2TestStubProcessor::class.java)
            )

            withTimeout(15_000L) {
                val tasks = (1..8).map { i ->
                    async(Dispatchers.IO) {
                        val targetJar = if (i % 2 == 0) jarA else jarB
                        val res = PluginLoader.loadPlugin(
                            jarPath = targetJar.absolutePath,
                            forceReload = true,
                            installPath = realInstallDir.absolutePath
                        )
                        assertTrue(res.isSuccess, "Concurrent relocated load failed: ${res.exceptionOrNull()}")
                    }
                }
                tasks.awaitAll()
            }

            assertEquals(
                realInstallDir.absolutePath,
                PluginLoader.getPluginInstallPath("org.wip.w2b2.relocatable"),
                "getPluginInstallPath must return the explicit install directory, not the staged JAR parent"
            )
            val explicitOverrideDir = File(tempDir, "explicit_override_dir").apply { mkdirs() }
            assertEquals(
                explicitOverrideDir.absolutePath,
                PluginLoader.getPluginInstallPath("org.wip.w2b2.relocatable", explicitOverrideDir.absolutePath),
                "getPluginInstallPath must honor an explicit install directory when supplied"
            )
            assertEquals(
                realInstallDir.absolutePath,
                PluginLoader.getPluginInstallPath("org.wip.w2b2.relocatable", "   "),
                "Blank explicit install directory must fall back to stored plugin install directory"
            )

            // Cache-hit loadPlugin(forceReload = false) with updated installPath must update stored install dir
            val activeJar = requireNotNull(PluginLoader.getPluginJarPath("org.wip.w2b2.relocatable"))
            val updatedInstallDir = File(tempDir, "updated_install_dir").apply { mkdirs() }
            val cachedRes = PluginLoader.loadPlugin(
                jarPath = activeJar,
                forceReload = false,
                installPath = updatedInstallDir.absolutePath
            )
            assertTrue(cachedRes.isSuccess)
            assertEquals(
                updatedInstallDir.absolutePath,
                PluginLoader.getPluginInstallPath("org.wip.w2b2.relocatable"),
                "Cache-hit loadPlugin must persist newly supplied explicit installPath"
            )

            PluginLoader.unloadPluginById("org.wip.w2b2.relocatable")
            assertNull(PluginLoader.getPluginById("org.wip.w2b2.relocatable"))

            // Direct plugin registration must trim/ignore blank installPath and clear stale path on re-registration
            val directEntry = W2B2RelocatablePluginEntry()
            PluginLoader.registerPlugin(directEntry, "  ${realInstallDir.absolutePath}  ")
            assertEquals(
                realInstallDir.absolutePath,
                PluginLoader.getPluginInstallPath("org.wip.w2b2.relocatable")
            )
            PluginLoader.registerPlugin(directEntry, "   ")
            assertNull(
                PluginLoader.getPluginInstallPath("org.wip.w2b2.relocatable"),
                "Blank installPath on registerPlugin must clear stale direct install path"
            )
            assertEquals(
                explicitOverrideDir.absolutePath,
                PluginLoader.getPluginInstallPath("org.wip.w2b2.relocatable", explicitOverrideDir.absolutePath)
            )
            PluginLoader.unloadAll()
        }

    // --- P0-9: Owner-only permissions on secrets.json and settings.json ---

    @Test
    fun `P0-9 secrets_json and plugin settings_json are written with owner-only permissions`() = runTest {
        val pluginDir = File(tempDir, "perm_plugin").apply { mkdirs() }
        val fs = RealFileSystem()
        val secretStorage = DefaultPluginSecretStorage(pluginDir.absolutePath, fs)
        secretStorage.putSecret("oauth_token", "super-secret-oauth-value")

        val secretsFile = File(pluginDir, "secrets.json")
        assertTrue(secretsFile.exists())
        assertTrue(secretsFile.readText().contains("aes-gcm:"))
        assertFalse(secretsFile.readText().contains("super-secret-oauth-value"))
        assertOwnerOnlyPermissions(secretsFile)

        val persistence = FakeSettingsPersistence(settingsDir = tempDir.absolutePath)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, createAppConfig())
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, fs)
        registry.addOrUpdatePlugin(InstalledPlugin("org.wip.perm", "Perm", "1.0.0", pluginDir.absolutePath))

        lifecycleManager.savePluginSettings(
            "org.wip.perm",
            PluginSettingsStore(settings = mapOf("mode" to JsonPrimitive("strict")))
        )
        val settingsFile = File(pluginDir, "settings.json")
        assertTrue(settingsFile.exists())
        assertOwnerOnlyPermissions(settingsFile)
    }

    // --- P0-12: DefaultPluginFileSystem canonical/symlink & cache-only isolation ---

    @Test
    fun `P0-12 DefaultPluginFileSystem blocks traversal and symlink escapes and isolates createCacheOnly`() = runTest {
        val pluginDir = File(tempDir, "pfs_plugin").apply { mkdirs() }
        val outsideDir = File(tempDir, "pfs_outside").apply { mkdirs() }
        val outsideFile = File(outsideDir, "secret.txt").apply { writeText("outside-secret") }

        val resourceJar = File(tempDir, "resources.jar")
        buildPluginJar(
            jarFile = resourceJar,
            providerClass = null,
            resources = mapOf("data/hello.txt" to "from-jar".toByteArray(Charsets.UTF_8))
        )

        val filesFs = DefaultPluginFileSystem(pluginDir.absolutePath, resourceJar.absolutePath)
        val cacheFs = DefaultPluginFileSystem.createCacheOnly(pluginDir.absolutePath, resourceJar.absolutePath)

        // Write a file into files/ and verify cacheFs cannot see or affect it
        assertTrue(filesFs.writeTextFile(RelativePath.from("in_files.txt").getOrThrow(), "files-data").isSuccess)
        assertTrue(cacheFs.listFiles(RelativePath.ROOT).isEmpty(), "cacheFs.listFiles must not list files/")

        val extracted = cacheFs.extractResource("data/hello.txt", RelativePath.from("cached.txt").getOrThrow())
        assertTrue(extracted.isSuccess, "cacheFs.extractResource must succeed into cache/: ${extracted.exceptionOrNull()}")
        assertTrue(File(pluginDir, "cache/cached.txt").exists())
        assertFalse(File(pluginDir, "files/cached.txt").exists(), "cacheFs.extractResource must NOT write into files/")

        // Stream, copy, and move strictly inside cache/
        assertTrue(
            cacheFs.writeStream(
                RelativePath.from("stream.bin").getOrThrow(),
                flowOf(byteArrayOf(1, 2), byteArrayOf(3, 4))
            ).isSuccess
        )
        assertContentEquals(
            byteArrayOf(1, 2, 3, 4),
            cacheFs.readStream(RelativePath.from("stream.bin").getOrThrow()).toList().flatMap { it.toList() }.toByteArray()
        )
        assertTrue(
            cacheFs.copyFile(
                RelativePath.from("stream.bin").getOrThrow(),
                RelativePath.from("stream_copy.bin").getOrThrow()
            ).isSuccess
        )
        assertTrue(
            cacheFs.moveFile(
                RelativePath.from("stream_copy.bin").getOrThrow(),
                RelativePath.from("stream_moved.bin").getOrThrow()
            ).isSuccess
        )
        assertTrue(File(pluginDir, "cache/stream_moved.bin").exists())
        assertFalse(File(pluginDir, "files/stream_moved.bin").exists())
        assertEquals(listOf("cached.txt", "stream.bin", "stream_moved.bin").sorted(), cacheFs.listFiles(RelativePath.ROOT).sorted())

        // Erased RelativePath traversal escape attempt (bypassing RelativePath.from via reflection)
        val rawCtor = RelativePath::class.java.declaredConstructors.first {
            it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
        }
        rawCtor.isAccessible = true
        val traversalPath = rawCtor.newInstance("../pfs_outside/secret.txt") as RelativePath
        assertFailsWith<SecurityException> {
            filesFs.readTextFile(traversalPath)
        }
        assertFailsWith<SecurityException> {
            cacheFs.readTextFile(traversalPath)
        }

        // Real symlink escape check when OS permits symlink creation
        val symlinkInFiles = File(pluginDir, "files/escape_link").toPath()
        val symlinkCreated = try {
            Files.createSymbolicLink(symlinkInFiles, outsideFile.toPath())
            true
        } catch (_: Throwable) {
            false
        }
        if (symlinkCreated) {
            assertFailsWith<SecurityException> {
                filesFs.readTextFile(RelativePath.from("escape_link").getOrThrow())
            }
        }
        val symlinkInCache = File(pluginDir, "cache/escape_link").toPath()
        val cacheSymlinkCreated = try {
            Files.createSymbolicLink(symlinkInCache, outsideFile.toPath())
            true
        } catch (_: Throwable) {
            false
        }
        if (cacheSymlinkCreated) {
            assertFailsWith<SecurityException> {
                cacheFs.readTextFile(RelativePath.from("escape_link").getOrThrow())
            }
        }
    }

    // --- P0-24: Managed folder prefix collision ---

    @Test
    fun `P0-24 managed folder matching respects path segment boundaries`() = runTest {
        val defaultFolder = File(tempDir, "default_plugins").apply { mkdirs() }
        val targetFolder = File(tempDir, "plugins").apply { mkdirs() }
        val siblingFolder = File(tempDir, "plugins_custom").apply { mkdirs() }

        val persistence = FakeSettingsPersistence(
            settings = AppSettings(
                extensions = ExtensionSettings(
                    pluginFolders = listOf(targetFolder.absolutePath, siblingFolder.absolutePath)
                )
            ),
            settingsDir = tempDir.absolutePath
        )
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val config = createAppConfig(pluginsDirName = "default_plugins")
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, config)
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, RealFileSystem())
        val folderManager = PluginFolderManager(registry, lifecycleManager, settingsRepo)

        val targetPlugin = InstalledPlugin("org.wip.target", "Target", "1.0.0", "${targetFolder.absolutePath}/org.wip.target")
        val siblingPlugin = InstalledPlugin("org.wip.sibling", "Sibling", "1.0.0", "${siblingFolder.absolutePath}/org.wip.sibling")
        registry.addOrUpdatePlugin(targetPlugin)
        registry.addOrUpdatePlugin(siblingPlugin)

        // Verify PluginRegistry persisted plugins strictly into their matching managed folders
        val targetJson = File(targetFolder, "installed_plugins.json").readText()
        val siblingJson = File(siblingFolder, "installed_plugins.json").readText()
        assertTrue(targetJson.contains("org.wip.target"))
        assertFalse(targetJson.contains("org.wip.sibling"), "Sibling folder plugin must NOT be written into /plugins/installed_plugins.json")
        assertTrue(siblingJson.contains("org.wip.sibling"))

        // Remove /plugins and ensure /plugins_custom plugin remains registered
        val removeResult = folderManager.removeManagedFolder(targetFolder.absolutePath)
        assertTrue(removeResult.isSuccess, "removeManagedFolder should succeed: ${removeResult.exceptionOrNull()}")
        assertNull(registry.getPlugin("org.wip.target"))
        assertNotNull(registry.getPlugin("org.wip.sibling"), "Sibling plugin in /plugins_custom must NOT be removed")
        assertTrue(
            settingsRepo.settings.value.extensions.pluginFolders.any {
                PluginPathValidation.normalizeManagedFolderPath(it)
                    .equals(PluginPathValidation.normalizeManagedFolderPath(siblingFolder.absolutePath), ignoreCase = FileUtils.isWindows)
            }
        )
        assertTrue(defaultFolder.exists())
    }

    // --- P1-14: PluginLifecycleCoordinator actor concurrency, cancellation, error propagation & job IDs ---

    @Test
    fun `P1-14 coordinator serializes actors propagates exceptions cancels cleanly and generates unique job IDs`() =
        runTest {
            val registry = mockk<PluginRegistry>(relaxed = true)
            val jobManager = mockk<JobManager>(relaxed = true)
            val lifecycleManager = mockk<PluginLifecycleManager>(relaxed = true)
            val pkg = "org.wip.coord"
            val plugin = InstalledPlugin(pkg, "Coord", "1.0.0", "/tmp/coord", isEnabled = true, isValidated = true)
            every { registry.getPlugin(pkg) } returns plugin
            every { lifecycleManager.loadedPlugins } returns MutableStateFlow(setOf(pkg))

            // 1. Concurrent serialization check
            val activeCount = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            coEvery { lifecycleManager.unloadPlugin(pkg) } coAnswers {
                val now = activeCount.incrementAndGet()
                maxConcurrent.accumulateAndGet(now, ::maxOf)
                delay(15L)
                activeCount.decrementAndGet()
            }

            val coordinator = PluginLifecycleCoordinator(registry, jobManager, lifecycleManager, backgroundScope)
            (1..6).map { async { coordinator.unloadPlugin(pkg) } }.awaitAll()
            assertEquals(1, maxConcurrent.get(), "Per-plugin actor must serialize operations strictly")

            // 2. Unit-returning action failure propagates exception instead of returning Unit
            coEvery { lifecycleManager.unloadPlugin(pkg) } throws IllegalStateException("unload exploded")
            val failure = assertFailsWith<IllegalStateException> {
                coordinator.unloadPlugin(pkg)
            }
            assertEquals("unload exploded", failure.message)

            // 3. Unique monotonically-suffixed job IDs on rapid runAction calls
            val capturedJobIds = CopyOnWriteArrayList<String>()
            coEvery { lifecycleManager.loadPlugin(pkg) } returns Result.success(Unit)
            every { jobManager.enqueueJob(any<BackgroundJob>()) } answers {
                capturedJobIds.add(firstArg<BackgroundJob>().id)
            }
            val action = PluginAction(name = "Run", description = "Run action", functionName = "doWork")
            repeat(5) { coordinator.runAction(pkg, action) }
            assertEquals(5, capturedJobIds.size)
            assertEquals(5, capturedJobIds.toSet().size, "Rapid runAction job IDs must all be unique: $capturedJobIds")

            // 4. CancellationException is not swallowed and closeActor/shutdown cancel pending work cleanly
            val started = CompletableDeferred<Unit>()
            coEvery { lifecycleManager.unloadPlugin(pkg) } coAnswers {
                started.complete(Unit)
                delay(60_000L)
            }
            val pendingUnload = async { coordinator.unloadPlugin(pkg) }
            started.await()
            coordinator.closeActor(pkg)
            assertFailsWith<CancellationException> {
                pendingUnload.await()
            }

            coordinator.shutdown()
            assertFailsWith<CancellationException> {
                coordinator.unloadPlugin(pkg)
            }
        }

    // --- P1-17: Thread-safe signals, context settings, serialized settings RMW & error propagation ---

    @Test
    fun `P1-17 signal manager and context settings are thread-safe and settings RMW preserves concurrent writes`() =
        runBlocking {
            // 1. DefaultPluginSignalManager concurrent register + send
            val signalManager = DefaultPluginSignalManager()
            val totalHits = AtomicInteger(0)
            val cancelHits = AtomicInteger(0)
            val signalJobs = (1..20).map { i ->
                launch(Dispatchers.IO) {
                    if (i % 2 == 0) {
                        signalManager.onSignal { signal ->
                            totalHits.incrementAndGet()
                            if (signal == PluginSignal.CANCEL) {
                                cancelHits.incrementAndGet()
                            }
                        }
                    } else {
                        signalManager.sendSignal(PluginSignal.PAUSE)
                    }
                }
            }
            signalJobs.forEach { it.join() }
            signalManager.sendSignal(PluginSignal.CANCEL)
            assertEquals(10, cancelHits.get(), "All 10 registered handlers must receive CANCEL exactly once")
            assertTrue(totalHits.get() >= 10, "Total signal deliveries must be at least 10")

            // 2. Concurrent RMW across updatePluginSettingsPatch + CapabilityExecutionService preserves all keys
            val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val pluginDir = File(tempDir, "rmw_plugin").apply { mkdirs() }
            val persistence = FakeSettingsPersistence(settingsDir = tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, bgScope)
            val registry = PluginRegistry(settingsRepo, bgScope, loomDispatcher, createAppConfig())
            val jobManager = JobManager(bgScope, settingsRepo)
            val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, RealFileSystem())
            val coordinator = PluginLifecycleCoordinator(registry, jobManager, lifecycleManager, bgScope)
            try {
                val pluginManager = PluginManager(
                    registry = registry,
                    lifecycleManager = lifecycleManager,
                    coordinator = coordinator,
                    scope = bgScope
                )
                val capabilityService = CapabilityExecutionService(pluginManager, jobManager)
                val pkg = "org.wip.rmw"
                registry.addOrUpdatePlugin(InstalledPlugin(pkg, "RMW", "1.0.0", pluginDir.absolutePath))

                val ctx = lifecycleManager.createPluginContext(pkg)
                val writers = (1..15).map { idx ->
                    async(Dispatchers.IO) {
                        lifecycleManager.updatePluginSettingsPatch(pkg, mapOf("k_$idx" to JsonPrimitive("v_$idx")))
                    }
                } + (1..10).map { idx ->
                    async(Dispatchers.IO) {
                        capabilityService.saveGlobalDefaults(pkg, mapOf("g_$idx" to JsonPrimitive(idx)))
                    }
                } + (1..10).map { idx ->
                    async(Dispatchers.IO) {
                        ctx.updateSetting("c_$idx", JsonPrimitive("cv_$idx"))
                        @Suppress("UNUSED_VARIABLE")
                        val snapshot = ctx.settings
                    }
                }
                writers.awaitAll()

                val persisted = lifecycleManager.loadPluginSettings(pkg)
                for (idx in 1..15) {
                    assertEquals(JsonPrimitive("v_$idx"), persisted.settings["k_$idx"], "Lost update on k_$idx")
                }
                for (idx in 1..10) {
                    assertEquals(JsonPrimitive(idx), persisted.globalParams["g_$idx"], "Lost global default g_$idx")
                    assertEquals(JsonPrimitive("cv_$idx"), persisted.settings["c_$idx"], "Lost context setting c_$idx")
                }
            } finally {
                coordinator.shutdown()
                bgScope.cancel()
            }
        }

    @Test
    fun `P1-17 savePluginSettings propagates write errors and does not update cache on failure`() = runTest {
        val failingFs = object : FileSystem {
            override fun exists(path: String): Boolean = false
            override fun mkdirs(path: String): Boolean = true
            override fun copyFile(source: String, destination: String) {}
            override fun deleteDirectory(path: String): Boolean = true
            override fun readFileFromZip(zipPath: String, fileName: String): String? = null
            override fun listFiles(path: String): List<String> = emptyList()
            override fun saveFile(path: String, content: ByteArray) = throw IllegalStateException("disk full")
            override fun readFile(path: String): String? = null
            override fun writeFile(path: String, content: String) = throw IllegalStateException("disk full")
        }

        val persistence = FakeSettingsPersistence(settingsDir = tempDir.absolutePath)
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val registry = PluginRegistry(settingsRepo, backgroundScope, loomDispatcher, createAppConfig())
        val jobManager = JobManager(backgroundScope, settingsRepo)
        val lifecycleManager = PluginLifecycleManager(registry, jobManager, settingsRepo, failingFs)
        val pkg = "org.wip.failwrite"
        registry.addOrUpdatePlugin(InstalledPlugin(pkg, "FailWrite", "1.0.0", "/virtual/failwrite"))

        assertFailsWith<IllegalStateException> {
            lifecycleManager.savePluginSettings(
                pkg,
                PluginSettingsStore(settings = mapOf("k" to JsonPrimitive("should-not-cache")))
            )
        }
        assertNull(
            lifecycleManager.pluginSettingsState.value[pkg],
            "Cache must not be updated when persisting settings.json fails"
        )
    }

    // --- P1-23: PluginManager *Await variants ---

    @Test
    fun `P1-23 PluginManager reloadPluginAwait reloadAllAwait and rescanManagedFoldersAwait await completion`() =
        runTest {
            val registry = mockk<PluginRegistry>(relaxed = true)
            val lifecycleManager = mockk<PluginLifecycleManager>(relaxed = true)
            val coordinator = mockk<PluginLifecycleCoordinator>(relaxed = true)
            val scanner = mockk<PluginScanner>(relaxed = true)

            val p1 = InstalledPlugin("org.wip.a", "A", "1.0.0", "/tmp/a", isEnabled = true, isValidated = true)
            val p2 = InstalledPlugin("org.wip.b", "B", "1.0.0", "/tmp/b", isEnabled = true, isValidated = true)
            val pluginsFlow = MutableStateFlow(listOf(p1, p2))
            every { registry.installedPlugins } returns pluginsFlow
            every { lifecycleManager.loadedPlugins } returns MutableStateFlow(emptySet())

            val reloaded = CopyOnWriteArrayList<String>()
            val loaded = CopyOnWriteArrayList<String>()
            var scanned = false

            coEvery { coordinator.reloadPlugin(any()) } coAnswers {
                delay(20L)
                reloaded.add(firstArg())
            }
            coEvery { scanner.rescanManagedFolders() } coAnswers {
                delay(20L)
                scanned = true
            }
            coEvery { coordinator.loadPlugin(any()) } coAnswers {
                delay(20L)
                loaded.add(firstArg())
                Result.success(Unit)
            }

            val pluginManager = PluginManager(
                registry = registry,
                lifecycleManager = lifecycleManager,
                scanner = scanner,
                coordinator = coordinator,
                scope = backgroundScope
            )

            pluginManager.reloadPluginAwait("org.wip.a")
            assertEquals(listOf("org.wip.a"), reloaded.toList())

            reloaded.clear()
            pluginManager.reloadAllAwait()
            assertEquals(setOf("org.wip.a", "org.wip.b"), reloaded.toSet())

            pluginManager.rescanManagedFoldersAwait()
            assertTrue(scanned, "rescanManagedFoldersAwait must wait for scanner.rescanManagedFolders()")
            assertEquals(setOf("org.wip.a", "org.wip.b"), loaded.toSet(), "rescanManagedFoldersAwait must wait for eligible plugin loads")
        }
}
