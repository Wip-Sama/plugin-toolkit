package org.wip.plugintoolkit.standalone

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.platformLogWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import org.koin.core.context.GlobalContext
import org.koin.core.parameter.parametersOf
import org.koin.core.qualifier.named
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginRequest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.StandaloneSystemConfig
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.SystemConfigDetector
import org.wip.plugintoolkit.core.ui.DialogService
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.job.viewmodel.JobViewModel
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.sdui.PluginUiHostBridge
import org.wip.plugintoolkit.features.plugin.viewmodel.PluginSettingsViewModel
import org.wip.plugintoolkit.features.plugin.viewmodel.SinglePluginHostViewModel
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StandaloneMainTest {
    private lateinit var tempRoot: File
    private lateinit var savedProperties: Map<String, String?>

    private val managedProps = listOf(
        "user.dir",
        SystemConfigDetector.PROP_PORTABLE,
        SystemConfigDetector.PROP_PORTABLE_DIR,
        "jpackage.app-path"
    )

    @BeforeTest
    fun setUp() {
        tempRoot = Files.createTempDirectory("standalone_runner_test").toFile()
        savedProperties = managedProps.associateWith { System.getProperty(it) }
    }

    @AfterTest
    fun tearDown() {
        savedProperties.forEach { (key, value) ->
            if (value != null) {
                System.setProperty(key, value)
            } else {
                System.clearProperty(key)
            }
        }
        tempRoot.deleteRecursively()
    }

    private fun clearPortableProps(userDir: File) {
        System.setProperty("user.dir", userDir.absolutePath)
        System.clearProperty(SystemConfigDetector.PROP_PORTABLE)
        System.clearProperty(SystemConfigDetector.PROP_PORTABLE_DIR)
        System.clearProperty("jpackage.app-path")
    }

    private fun fakePluginEntry(id: String = "org.test.smoke"): PluginEntry {
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(
                id = id,
                name = "Smoke Test Plugin",
                version = "1.0.0",
                description = "Minimal test plugin for standalone runner verification"
            ),
            requirements = Requirements(
                minMemoryMb = 64,
                minExecutionTimeMs = 100
            )
        )
        val processor = object : DataProcessor {
            override suspend fun process(request: PluginRequest, context: PluginContext): ExecutionResult =
                ExecutionResult.Success(PluginResponse(JsonNull))
        }
        return object : PluginEntry {
            override fun getManifest(): Result<PluginManifest> = Result.success(manifest)
            override fun getProcessor(): Result<DataProcessor> = Result.success(processor)
            override fun setDebug(isDebug: Boolean) {}
        }
    }

    @Test
    fun testDetectStandaloneSystemConfigRejectsUntrustedCwdPortableMarker() {
        val untrustedCwd = File(tempRoot, "untrusted_cwd").apply { mkdirs() }
        File(untrustedCwd, ".portable").writeText("portable=true\n")
        clearPortableProps(untrustedCwd)

        val config = detectStandaloneSystemConfig(pluginId = "org.test.plugin", args = emptyArray())
        val standalone = assertIs<StandaloneSystemConfig>(config)
        assertFalse(standalone.isPortable, "CWD .portable must NOT silently enable standalone portable mode")
        assertNull(standalone.baseDir)
    }

    @Test
    fun testDetectStandaloneSystemConfigHonorsExplicitOptIns() {
        val cwd = File(tempRoot, "cwd").apply { mkdirs() }
        val customDir = File(tempRoot, "custom_portable").apply { mkdirs() }
        clearPortableProps(cwd)

        // 1. CLI --portable
        val viaCliFlag = detectStandaloneSystemConfig(
            pluginId = "org.test.plugin",
            args = arrayOf("--portable")
        )
        assertIs<StandaloneSystemConfig>(viaCliFlag)
        assertTrue(viaCliFlag.isPortable)
        assertEquals(cwd.absolutePath, viaCliFlag.baseDir)

        // 2. CLI --portable-dir
        val viaCliDir = detectStandaloneSystemConfig(
            pluginId = "org.test.plugin",
            args = arrayOf("--portable-dir", customDir.absolutePath)
        )
        assertIs<StandaloneSystemConfig>(viaCliDir)
        assertTrue(viaCliDir.isPortable)
        assertEquals(customDir.absolutePath, viaCliDir.baseDir)

        // 3. Explicit parameter opt-in
        val viaExplicitParam = detectStandaloneSystemConfig(
            pluginId = "org.test.plugin",
            explicitPortableDir = customDir.absolutePath
        )
        assertIs<StandaloneSystemConfig>(viaExplicitParam)
        assertTrue(viaExplicitParam.isPortable)
        assertEquals(customDir.absolutePath, viaExplicitParam.baseDir)

        // 4. JVM property opt-in
        System.setProperty(SystemConfigDetector.PROP_PORTABLE, "true")
        val viaJvmFlag = detectStandaloneSystemConfig(pluginId = "org.test.plugin")
        assertIs<StandaloneSystemConfig>(viaJvmFlag)
        assertTrue(viaJvmFlag.isPortable)
        assertEquals(cwd.absolutePath, viaJvmFlag.baseDir)

        System.clearProperty(SystemConfigDetector.PROP_PORTABLE)
        System.setProperty(SystemConfigDetector.PROP_PORTABLE_DIR, customDir.absolutePath)
        val viaJvmDir = detectStandaloneSystemConfig(pluginId = "org.test.plugin")
        assertIs<StandaloneSystemConfig>(viaJvmDir)
        assertTrue(viaJvmDir.isPortable)
        assertEquals(customDir.absolutePath, viaJvmDir.baseDir)
    }

    @Test
    fun testDetectStandaloneSystemConfigHonorsExecutableAndCodeSourcePortableMarkers() {
        val unrelatedCwd = File(tempRoot, "unrelated_cwd").apply { mkdirs() }
        clearPortableProps(unrelatedCwd)

        // 1. Executable-adjacent .portable (jpackage.app-path)
        val exeRoot = File(tempRoot, "portable_exe_root").apply { mkdirs() }
        val exeFile = File(exeRoot, "bin/CompleteExample.exe").apply {
            parentFile.mkdirs()
            writeText("exe")
        }
        File(exeRoot, ".portable").writeText("portable=true\n")
        System.setProperty("jpackage.app-path", exeFile.absolutePath)

        val viaExe = detectStandaloneSystemConfig(pluginId = "org.test.plugin")
        assertIs<StandaloneSystemConfig>(viaExe)
        assertTrue(viaExe.isPortable)
        assertEquals(exeRoot.absolutePath, viaExe.baseDir)

        // 2. codeSource-adjacent .portable verified via isolated child-first URLClassLoader
        System.clearProperty("jpackage.app-path")
        val codeSourceLocation = SystemConfig::class.java.protectionDomain.codeSource?.location
        if (codeSourceLocation != null) {
            val originalCoreFile = File(codeSourceLocation.toURI())
            if (originalCoreFile.isFile && originalCoreFile.extension.equals("jar", ignoreCase = true)) {
                val bundleRoot = File(tempRoot, "portable_codesource_root").apply { mkdirs() }
                val copiedCoreJar = File(bundleRoot, "app/shared-core.jar").apply {
                    parentFile.mkdirs()
                    originalCoreFile.copyTo(this, overwrite = true)
                }
                File(bundleRoot, ".portable").writeText("portable=true\n")

                val parentLoader = StandaloneMainTest::class.java.classLoader
                val childFirstLoader = object : URLClassLoader(arrayOf(copiedCoreJar.toURI().toURL()), parentLoader) {
                    override fun loadClass(name: String, resolve: Boolean): Class<*> {
                        synchronized(getClassLoadingLock(name)) {
                            if (name.startsWith("org.wip.plugintoolkit.core.")) {
                                val loaded = findLoadedClass(name) ?: findClass(name)
                                if (resolve) resolveClass(loaded)
                                return loaded
                            }
                            return super.loadClass(name, resolve)
                        }
                    }
                }
                childFirstLoader.use { loader ->
                    val detectorClass = loader.loadClass("org.wip.plugintoolkit.core.SystemConfigDetector")
                    val instance = detectorClass.getField("INSTANCE").get(null)
                    val detectMethod = detectorClass.getMethod(
                        "detect",
                        Array<String>::class.java,
                        Boolean::class.javaPrimitiveType,
                        String::class.java
                    )
                    val detected = detectMethod.invoke(instance, emptyArray<String>(), false, null)
                    val isPortable = detected.javaClass.getMethod("isPortable").invoke(detected) as Boolean
                    val baseDir = detected.javaClass.getMethod("getBaseDir").invoke(detected) as String
                    assertTrue(isPortable, "codeSource-adjacent .portable must enable portable mode")
                    assertEquals(bundleRoot.absolutePath, baseDir)
                }
            }
        }
    }

    @Test
    fun testIsolatedKoinStartupResolvesStandaloneModulesWithoutGlobalContextLeakage() {
        assertNull(GlobalContext.getOrNull(), "GlobalContext must be absent before standalone startup")

        val dataRoot = File(tempRoot, "koin_data").apply { mkdirs() }
        val pluginEntry = fakePluginEntry("org.test.koin")
        val config = StandaloneSystemConfig(pluginId = "org.test.koin", baseDir = dataRoot.absolutePath)
        val koinApp = createStandaloneKoinApplication(detectedConfig = config, pluginEntry = pluginEntry)

        try {
            assertNull(
                GlobalContext.getOrNull(),
                "Standalone runner must use isolated koinApplication without touching Koin GlobalContext"
            )

            val koin = koinApp.koin
            assertNotNull(koin.get<SystemConfig>())
            assertNotNull(koin.get<PluginEntry>())
            assertNotNull(koin.get<SettingsRepository>())
            assertNotNull(koin.get<JobManager>())
            assertNotNull(koin.get<TimingHistoryRepository>())
            assertNotNull(koin.get<PluginRegistry>())
            assertNotNull(koin.get<PluginManager>())
            assertNotNull(koin.get<CoroutineScope>(named("AppScope")))
            assertNotNull(koin.get<CoroutineScope>(named("LoomScope")))
            assertNotNull(koin.get<DialogService>())
            assertNotNull(koin.get<PluginUiHostBridge>())
            assertNotNull(koin.get<JobViewModel>())
            assertNotNull(koin.get<PluginSettingsViewModel>(parameters = { parametersOf("org.test.koin") }))
            assertNotNull(koin.get<SinglePluginHostViewModel>(parameters = { parametersOf(pluginEntry) }))
        } finally {
            koinApp.close()
        }

        assertNull(GlobalContext.getOrNull(), "GlobalContext must remain absent after standalone shutdown")
    }

    @Test
    fun testBoundedGracefulShutdownOrderIdempotencyAndNonCancellableExecution() = runTest {
        val events = mutableListOf<String>()
        val flushStarted = CompletableDeferred<Unit>()
        val allowFlushToFinish = CompletableDeferred<Unit>()

        val coordinator = StandaloneShutdownCoordinator(
            flushSettings = {
                events += "flushSettingsStart"
                flushStarted.complete(Unit)
                allowFlushToFinish.await()
                events += "flushSettingsDone"
            },
            stopJobs = { events += "stopJobs" },
            flushJobs = { events += "flushJobs" },
            flushTimingHistory = { events += "flushTimingHistory" },
            shutdownPlugins = { events += "shutdownPlugins" },
            unloadAllPlugins = { events += "unloadAllPlugins" },
            cancelScopes = { events += "cancelScopes" },
            closeKoin = { events += "closeKoin" }
        )

        val callerJob = launch {
            coordinator.shutdownAsync()
        }
        flushStarted.await()
        // Cancel the caller coroutine mid-flush and verify NonCancellable finishes all steps.
        callerJob.cancel(CancellationException("simulated caller cancellation"))
        allowFlushToFinish.complete(Unit)
        callerJob.cancelAndJoin()

        // Calling shutdown a second time must be a no-op.
        coordinator.shutdownAsync()

        assertTrue(coordinator.isShutdownExecuted)
        assertTrue(coordinator.isShutdownCompleted)
        assertEquals(
            listOf(
                "flushSettingsStart",
                "flushSettingsDone",
                "stopJobs",
                "flushJobs",
                "flushTimingHistory",
                "shutdownPlugins",
                "unloadAllPlugins",
                "cancelScopes",
                "closeKoin"
            ),
            events
        )
    }

    @Test
    fun testBoundedGracefulShutdownFinalizesScopesAndKoinWhenStopJobsTimesOut() = runTest {
        val events = mutableListOf<String>()

        val coordinator = StandaloneShutdownCoordinator(
            flushSettings = { events += "flushSettings" },
            stopJobs = {
                events += "stopJobsStart"
                awaitCancellation()
            },
            flushJobs = { events += "flushJobs" },
            shutdownPlugins = { events += "shutdownPlugins" },
            unloadAllPlugins = { events += "unloadAllPlugins" },
            cancelScopes = { events += "cancelScopes" },
            closeKoin = { events += "closeKoin" },
            settingsFlushTimeoutMs = 200L,
            jobsStopTimeoutMs = 50L,
            jobsFlushTimeoutMs = 200L,
            totalTimeoutMs = 500L
        )

        coordinator.shutdownAsync()

        assertTrue(coordinator.isShutdownCompleted)
        assertEquals(
            listOf(
                "flushSettings",
                "stopJobsStart",
                "flushJobs",
                "shutdownPlugins",
                "unloadAllPlugins",
                "cancelScopes",
                "closeKoin"
            ),
            events
        )
    }

    @Test
    fun testStandaloneUncaughtExceptionHandlerLogsAndChainsWithoutDoubleWrapping() {
        val capturedMessages = mutableListOf<String>()
        val previousDefault = Thread.getDefaultUncaughtExceptionHandler()
        try {
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                        capturedMessages += "$severity/$tag: $message"
                    }
                }
            )
            var chainedThread: Thread? = null
            var chainedThrowable: Throwable? = null
            val sentinelPrevious = Thread.UncaughtExceptionHandler { t, e ->
                chainedThread = t
                chainedThrowable = e
            }
            Thread.setDefaultUncaughtExceptionHandler(sentinelPrevious)

            val first = installStandaloneUncaughtExceptionHandler()
            val second = installStandaloneUncaughtExceptionHandler()
            assertTrue(first.previousHandler === sentinelPrevious)
            assertTrue(second.previousHandler === sentinelPrevious)

            val thread = Thread("Standalone-Worker")
            val failure = RuntimeException("Simulated standalone boom")
            second.uncaughtException(thread, failure)

            assertTrue(chainedThread === thread)
            assertTrue(chainedThrowable === failure)
            assertTrue(
                capturedMessages.any { it.contains("Standalone-Worker") && it.contains("Fatal uncaught exception") },
                "Expected fatal uncaught exception log, got: $capturedMessages"
            )
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousDefault)
            Logger.setLogWriters(platformLogWriter())
        }
    }
}
