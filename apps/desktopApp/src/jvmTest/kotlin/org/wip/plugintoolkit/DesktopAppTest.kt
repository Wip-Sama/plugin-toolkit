package org.wip.plugintoolkit

import co.touchlab.kermit.Logger
import co.touchlab.kermit.platformLogWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.koin.core.context.GlobalContext
import org.koin.core.context.stopKoin
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.control.rpc.AdminRpcRequestContext
import org.wip.plugintoolkit.control.rpc.LocalJsonRpcServer
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.logging.FileLogWriter
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.core.utils.CrashDetector
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.core.utils.LockResult
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.job.model.TimingSample
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.model.LoggingSettings
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopAppTest {

    @AfterTest
    fun clearPortableProperties() {
        System.clearProperty(DevBootstrap.PROP_PORTABLE)
        System.clearProperty(DevBootstrap.PROP_PORTABLE_DIR)
        System.clearProperty(DevBootstrap.PROP_DEV_PLUGINS)
        System.clearProperty(DevBootstrap.PROP_DEV_REPO)
        System.clearProperty(PROP_ALLOW_ADMIN_RPC)
        stopKoin()
    }

    @Test
    fun testVersionMatchesConfig() {
        assertTrue(AppConfig.VERSION.isNotEmpty())
    }

    @Test
    fun testDetectSystemConfig() {
        val config = detectSystemConfig()
        assertTrue(config.STARTUP_APP_NAME.isNotEmpty())
        assertEquals("--safe-mode", config.STARTUP_FLAG_SAFE_MODE)
        assertEquals("--no-settings", config.STARTUP_FLAG_NO_SETTINGS)
        assertEquals("--no-plugins", config.STARTUP_FLAG_NO_PLUGINS)
        assertEquals("--portable", config.STARTUP_FLAG_PORTABLE)
        assertEquals("--portable-dir", config.STARTUP_FLAG_PORTABLE_DIR)
    }

    @Test
    fun testDetectSystemConfigPortableCliAndProperties() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "pt_portable_cli_${System.currentTimeMillis()}")
        val expectedDataDir = "${tempDir.absolutePath.replace('\\', '/').removeSuffix("/")}/data"

        val equalsConfig = detectSystemConfig(arrayOf("--portable-dir=${tempDir.absolutePath}"))
        assertTrue(equalsConfig is PortableSystemConfig)
        assertTrue(equalsConfig.isPortable)
        assertEquals(expectedDataDir, equalsConfig.getAppDataDir())

        val spacedConfig = detectSystemConfig(arrayOf("--portable-dir", tempDir.absolutePath))
        assertTrue(spacedConfig is PortableSystemConfig)
        assertEquals(expectedDataDir, spacedConfig.getAppDataDir())

        System.setProperty(DevBootstrap.PROP_PORTABLE_DIR, tempDir.absolutePath)
        val propConfig = detectSystemConfig()
        assertTrue(propConfig is PortableSystemConfig)
        assertEquals(expectedDataDir, propConfig.getAppDataDir())

        System.clearProperty(DevBootstrap.PROP_PORTABLE_DIR)
        System.setProperty(DevBootstrap.PROP_PORTABLE, "true")
        val flagPropConfig = detectSystemConfig()
        assertTrue(flagPropConfig.isPortable)

        System.clearProperty(DevBootstrap.PROP_PORTABLE)
        val cliFlagConfig = detectSystemConfig(arrayOf("--portable"))
        assertTrue(cliFlagConfig.isPortable)

        val defaultConfig = detectSystemConfig(emptyArray())
        assertFalse(defaultConfig.isPortable)
    }

    @Test
    fun testSafeModeFlagsDetection() {
        val config = detectSystemConfig()
        val safeArgs = arrayOf("--safe-mode", "--debug")
        val isSafeMode = safeArgs.contains(config.STARTUP_FLAG_SAFE_MODE) ||
            safeArgs.contains(config.STARTUP_FLAG_NO_SETTINGS) ||
            safeArgs.contains("--provisional")
        val isNoPlugins = isSafeMode || safeArgs.contains(config.STARTUP_FLAG_NO_PLUGINS)

        assertTrue(isSafeMode, "Safe mode flag should be detected")
        assertTrue(isNoPlugins, "Safe mode should also imply no-plugins auto-load")
    }

    @Test
    fun testTransientSettingsPersistence() = runTest {
        val transientPersistence = JvmSettingsPersistence(detectSystemConfig(), isTransient = true)
        val loaded = transientPersistence.load()
        assertNotNull(loaded)
        // Verify saving does not throw in transient mode
        transientPersistence.save(loaded)
    }

    @Test
    fun testIsolatedDesktopKoinNeverPopulatesGlobalContext() = runBlocking {
        assertNull(GlobalContext.getOrNull(), "GlobalContext must be empty before desktop startup")
        val sandbox = Files.createTempDirectory("desktop_isolated_koin").toFile()
        try {
            val startup = performStartup(
                args = arrayOf("--safe-mode", "--portable-dir=${sandbox.absolutePath}")
            )
            try {
                assertNull(
                    GlobalContext.getOrNull(),
                    "Desktop startup must use an isolated koinApplication and keep GlobalContext null"
                )
                val koin = startup.koinHolder.koin
                assertNotNull(koin.get<SettingsViewModel>())
                assertNotNull(koin.get<NotificationService>())
                assertNotNull(koin.get<PluginManager>())
                assertNotNull(koin.get<JobManager>())
                assertFalse(startup.koinHolder.isClosed)
            } finally {
                startup.shutdownCoordinator.shutdownAsync()
            }

            assertTrue(startup.koinHolder.isClosed, "Graceful shutdown must close isolated KoinApplication")
            assertNull(
                GlobalContext.getOrNull(),
                "GlobalContext must remain null after desktop shutdown"
            )
        } finally {
            sandbox.deleteRecursively()
        }
    }

    @Test
    fun testAdminRpcAuthorizerOptInHeadlessInteractiveAndRedaction() = runTest {
        assertFalse(resolveAllowAdminRpcOptIn(emptyArray()) { null })
        assertTrue(resolveAllowAdminRpcOptIn(arrayOf(FLAG_ALLOW_ADMIN_RPC)) { null })
        assertTrue(resolveAllowAdminRpcOptIn(emptyArray()) { "true" })
        assertFalse(resolveAllowAdminRpcOptIn(emptyArray()) { "false" })

        val request = AdminRpcRequestContext(
            method = "plugin.settingsGet",
            clientName = "ptk-cli",
            clientVersion = "5.0.0",
            params = buildJsonObject {
                put("pkg", JsonPrimitive("org.wip.complete"))
                put("revealSecrets", JsonPrimitive(true))
                put("secretToken", JsonPrimitive("super-secret-value"))
            }
        )

        val summary = DesktopAdminRpcAuthorizer.formatAdminRpcSummary(request)
        assertTrue(summary.contains("ptk-cli"))
        assertTrue(summary.contains("plugin.settingsGet"))
        assertTrue(
            summary.contains("revealSecrets = true"),
            "Boolean intent flag revealSecrets must remain visible in confirmation prompt:\n$summary"
        )
        assertTrue(summary.contains("secretToken = <redacted>"), "Actual secret value must be redacted:\n$summary")
        assertFalse(summary.contains("super-secret-value"))

        val settingSetRequest = AdminRpcRequestContext(
            method = "settings.set",
            clientName = "ptk-cli",
            clientVersion = "5.0.0",
            params = buildJsonObject {
                put("path", JsonPrimitive("extensions.strictSignatureChecking"))
                put("rawValue", JsonPrimitive("false"))
                put("key", JsonPrimitive("strictSignatureChecking"))
                put("apiKey", JsonPrimitive("sk-live-secret-999"))
            }
        )
        val settingSummary = DesktopAdminRpcAuthorizer.formatAdminRpcSummary(settingSetRequest)
        assertTrue(settingSummary.contains("extensions.strictSignatureChecking"))
        assertTrue(settingSummary.contains("key = \"strictSignatureChecking\""), "Plain setting key name must remain visible:\n$settingSummary")
        assertTrue(settingSummary.contains("apiKey = <redacted>"), "API key value must be redacted:\n$settingSummary")
        assertFalse(settingSummary.contains("sk-live-secret-999"))

        // Explicit opt-in permits without invoking interactive prompt
        var promptCount = 0
        val optInAuthorizer = DesktopAdminRpcAuthorizer(
            explicitOptIn = true,
            isHeadlessProvider = { true },
            promptUser = { _, _ ->
                promptCount++
                false
            }
        )
        assertTrue(optInAuthorizer.authorize(request))
        assertEquals(0, promptCount)

        // Headless without opt-in fails closed
        val headlessAuthorizer = DesktopAdminRpcAuthorizer(
            explicitOptIn = false,
            isHeadlessProvider = { true },
            promptUser = { _, _ ->
                promptCount++
                true
            }
        )
        assertFalse(headlessAuthorizer.authorize(request))
        assertEquals(0, promptCount)

        // Interactive approval / denial
        val approveAuthorizer = DesktopAdminRpcAuthorizer(
            explicitOptIn = false,
            isHeadlessProvider = { false },
            promptUser = { _, _ ->
                promptCount++
                true
            }
        )
        assertTrue(approveAuthorizer.authorize(request))
        assertEquals(1, promptCount)

        val denyAuthorizer = DesktopAdminRpcAuthorizer(
            explicitOptIn = false,
            isHeadlessProvider = { false },
            promptUser = { _, _ -> false }
        )
        assertFalse(denyAuthorizer.authorize(request))

        // Prompt failure must fail closed
        val throwingAuthorizer = DesktopAdminRpcAuthorizer(
            explicitOptIn = false,
            isHeadlessProvider = { false },
            promptUser = { _, _ -> error("AWT failure") }
        )
        assertFalse(throwingAuthorizer.authorize(request))
    }

    @Test
    fun testGracefulShutdownOrderIdempotencyNonCancellableAndBoundedTimeout() = runBlocking {
        val steps = mutableListOf<String>()
        val coordinator = DesktopShutdownCoordinator(
            flushSettings = { steps.add("flushSettings") },
            stopJobs = { steps.add("stopJobs") },
            flushJobs = { steps.add("flushJobs") },
            flushTimingHistory = { steps.add("flushTimingHistory") },
            flushNotifications = { steps.add("flushNotifications") },
            shutdownPlugins = { steps.add("shutdownPlugins") },
            unloadAllPlugins = { steps.add("unloadAllPlugins") },
            shutdownControlPlane = { steps.add("shutdownControlPlane") },
            clearActivationHandlers = { steps.add("clearActivationHandlers") },
            flushLogs = { steps.add("flushLogs") },
            cancelScopes = { steps.add("cancelScopes") },
            releaseLock = { steps.add("releaseLock") },
            closeKoin = { steps.add("closeKoin") },
            recordCleanShutdown = { steps.add("recordCleanShutdown") }
        )

        // Run inside a cancelled coroutine to prove NonCancellable execution completes every step
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val job = cancelledScope.launch {
            cancel(CancellationException("Simulated exit cancellation"))
            coordinator.shutdownAsync(onBeforeScopeCancel = { steps.add("clearViewModels") })
        }
        job.join()

        assertEquals(
            listOf(
                "clearActivationHandlers",
                "shutdownControlPlane",
                "flushSettings",
                "stopJobs",
                "flushJobs",
                "flushTimingHistory",
                "flushNotifications",
                "shutdownPlugins",
                "unloadAllPlugins",
                "clearViewModels",
                "releaseLock",
                "recordCleanShutdown",
                "flushLogs",
                "cancelScopes",
                "closeKoin"
            ),
            steps
        )
        assertTrue(coordinator.isShutdownExecuted)

        // Second call must be a no-op
        coordinator.shutdownAsync(onBeforeScopeCancel = { steps.add("duplicate") })
        assertEquals(15, steps.size)

        // Verify bounded timeouts still execute finalizers when async steps hang
        val timedOutSteps = mutableListOf<String>()
        val boundedCoordinator = DesktopShutdownCoordinator(
            flushSettings = {
                timedOutSteps.add("flushStart")
                delay(5_000)
            },
            stopJobs = {
                timedOutSteps.add("stopJobsStart")
                delay(5_000)
            },
            flushJobs = {
                timedOutSteps.add("flushJobsStart")
                delay(5_000)
            },
            flushNotifications = {
                timedOutSteps.add("flushNotificationsStart")
                delay(5_000)
            },
            shutdownPlugins = { timedOutSteps.add("shutdownPlugins") },
            unloadAllPlugins = { timedOutSteps.add("unloadAllPlugins") },
            shutdownControlPlane = { timedOutSteps.add("shutdownControlPlane") },
            clearActivationHandlers = { timedOutSteps.add("clearActivationHandlers") },
            flushLogs = {
                timedOutSteps.add("flushLogsStart")
                delay(5_000)
            },
            cancelScopes = { timedOutSteps.add("cancelScopes") },
            releaseLock = { timedOutSteps.add("releaseLock") },
            closeKoin = { timedOutSteps.add("closeKoin") },
            recordCleanShutdown = { timedOutSteps.add("recordCleanShutdown") },
            settingsFlushTimeoutMs = 50L,
            jobsStopTimeoutMs = 50L,
            jobsFlushTimeoutMs = 50L,
            notificationsFlushTimeoutMs = 50L,
            logsFlushTimeoutMs = 50L,
            totalTimeoutMs = 500L
        )
        boundedCoordinator.shutdownAsync()
        assertTrue("flushJobsStart" in timedOutSteps)
        assertTrue("flushNotificationsStart" in timedOutSteps)
        assertTrue("flushLogsStart" in timedOutSteps)
        assertTrue("cancelScopes" in timedOutSteps)
        assertTrue("releaseLock" in timedOutSteps)
        assertTrue("closeKoin" in timedOutSteps)
        assertTrue("recordCleanShutdown" in timedOutSteps)

        // Concurrent caller (e.g., JVM shutdown hook racing with UI disposal) must wait for
        // in-flight shutdown to finish instead of returning early while flush is still running.
        val flushEntered = CompletableDeferred<Unit>()
        val allowFlushToFinish = CompletableDeferred<Unit>()
        var flushFinished = false
        val concurrentCoordinator = DesktopShutdownCoordinator(
            flushSettings = {
                flushEntered.complete(Unit)
                allowFlushToFinish.await()
                flushFinished = true
            },
            stopJobs = {},
            shutdownPlugins = {},
            unloadAllPlugins = {},
            shutdownControlPlane = {},
            clearActivationHandlers = {},
            cancelScopes = {},
            releaseLock = {},
            closeKoin = {},
            recordCleanShutdown = {},
            settingsFlushTimeoutMs = 2_000L,
            jobsStopTimeoutMs = 2_000L,
            totalTimeoutMs = 3_000L
        )
        val firstCaller = async(Dispatchers.Default) { concurrentCoordinator.shutdownAsync() }
        flushEntered.await()
        val secondCaller = async(Dispatchers.Default) { concurrentCoordinator.shutdownAsync() }
        delay(50)
        assertFalse(secondCaller.isCompleted, "Concurrent shutdown caller must wait until in-flight teardown completes")
        allowFlushToFinish.complete(Unit)
        firstCaller.await()
        secondCaller.await()
        assertTrue(flushFinished, "Second caller must only return after flush completed")
        assertTrue(concurrentCoordinator.isShutdownCompleted)
    }

    @Test
    fun testForceAndNoPluginsStartupDoesNotAcquireSingleInstanceLockViaDynamicCollector() = runBlocking {
        val sandbox = Files.createTempDirectory("desktop_force_lock_skip").toFile()
        try {
            assertFalse(AppLockManager.isLockAcquired())
            val startup = performStartup(
                args = arrayOf("--force", "--no-plugins", "--portable-dir=${sandbox.absolutePath}")
            )
            try {
                // Allow initial StateFlow collection on appScope to settle
                delay(150)
                assertFalse(
                    AppLockManager.isLockAcquired(),
                    "Dynamic singleInstanceLock collector must not acquire lock on startup when --force/--no-plugins was passed"
                )
                assertFalse(
                    startup.controlPlaneManager.isServerActive,
                    "Control plane server must not start when lock was skipped via --force/--no-plugins"
                )
            } finally {
                startup.shutdownCoordinator.shutdownAsync()
            }
        } finally {
            AppLockManager.releaseLock()
            sandbox.deleteRecursively()
        }
    }

    @Test
    fun testControlPlaneManagerSyncsDynamicSingleInstanceToggles() {
        val sandbox = Files.createTempDirectory("control_plane_sync").toFile()
        val config = PortableSystemConfig(sandbox.absolutePath)
        val holder = createDesktopKoinHolder(config, isSafeMode = true)
        try {
            val koin = holder.koin
            val client = createDesktopInProcessToolkitClient(koin)

            var lockHeld = true
            var registeredHandler: Any? = null
            var nextAcquireResult: LockResult = LockResult.Acquired
            var alreadyRunningNotifications = 0
            var releaseCalls = 0

            val manager = DesktopControlPlaneManager(
                serverFactory = { LocalJsonRpcServer(client, ownerType = LockOwnerType.DESKTOP.name) },
                isLockAcquired = { lockHeld },
                acquireLock = {
                    if (nextAcquireResult is LockResult.Acquired) lockHeld = true
                    nextAcquireResult
                },
                releaseLock = {
                    lockHeld = false
                    releaseCalls++
                },
                setJsonRpcHandler = { registeredHandler = it },
                currentIpcPort = { 41234 },
                onAlreadyRunning = { alreadyRunningNotifications++ }
            )

            // Startup attach when lock is held
            manager.attachIfLockAcquired()
            assertTrue(manager.isServerActive)
            assertNotNull(registeredHandler)

            // Dynamic toggle OFF: server shuts down, handler cleared, lock released
            manager.syncSingleInstanceState(singleInstanceEnabled = false, appDataDir = sandbox)
            assertFalse(manager.isServerActive)
            assertNull(registeredHandler)
            assertFalse(lockHeld)
            assertEquals(1, releaseCalls)

            // Dynamic toggle ON when another instance holds the lock: server stays off, callback notified
            nextAcquireResult = LockResult.AlreadyRunning(
                pid = 9999L,
                timestamp = 1L,
                lockFile = File(sandbox, ".lock"),
                ownerType = LockOwnerType.CLI
            )
            manager.syncSingleInstanceState(singleInstanceEnabled = true, appDataDir = sandbox)
            assertFalse(manager.isServerActive)
            assertNull(registeredHandler)
            assertEquals(1, alreadyRunningNotifications)

            // Dynamic toggle ON when lock becomes available: server starts and registers again
            nextAcquireResult = LockResult.Acquired
            manager.syncSingleInstanceState(singleInstanceEnabled = true, appDataDir = sandbox)
            assertTrue(manager.isServerActive)
            assertNotNull(registeredHandler)
            assertTrue(lockHeld)

            manager.shutdownServer()
            assertFalse(manager.isServerActive)
            assertNull(registeredHandler)
        } finally {
            holder.close()
            sandbox.deleteRecursively()
        }
    }

    @Test
    fun testDesktopWiredInProcessClientSupportsTimeEstimationAndClearHistory() = runBlocking {
        val sandbox = Files.createTempDirectory("desktop_ipc_time_estimation").toFile()
        try {
            val startup = performStartup(
                args = arrayOf("--safe-mode", "--portable-dir=${sandbox.absolutePath}")
            )
            try {
                val koin = startup.koinHolder.koin
                assertNotNull(
                    koin.getOrNull<TimeEstimationService>(),
                    "Desktop Koin container must bind TimeEstimationService"
                )
                val timingHistoryRepository = assertNotNull(
                    koin.getOrNull<TimingHistoryRepository>(),
                    "Desktop Koin container must bind TimingHistoryRepository"
                )
                timingHistoryRepository.awaitLoaded()

                val client = startup.inProcessClient
                val flowName = "desktop_ipc_estimate_flow"
                client.createFlow(
                    name = flowName,
                    version = "1.0.0",
                    description = "Desktop IPC estimation test"
                )
                withTimeout(5_000L) {
                    koin.get<FlowRepository>().flows.first { flows -> flows.any { it.name == flowName } }
                }

                // flow.estimate must resolve TimeEstimationService instead of throwing UNSUPPORTED
                val flowEstimate = client.estimateFlow(flowName)
                assertNotNull(flowEstimate)

                // capability.estimate checks timeEstimationService before manifest lookup, so
                // NOT_FOUND proves TimeEstimationService is wired non-null
                val capabilityError = assertFailsWith<ToolkitException> {
                    client.estimateCapability("org.wip.nonexistent", "missingCap")
                }
                assertEquals(
                    ToolkitErrorCode.NOT_FOUND,
                    capabilityError.code,
                    "Expected NOT_FOUND rather than UNSUPPORTED when TimeEstimationService is wired"
                )

                // job.clearTimeEstimates must resolve TimingHistoryRepository and clear samples
                timingHistoryRepository.recordFlowSample(
                    flowName,
                    TimingSample(timestampEpochMs = 1_000L, durationMs = 2_500L)
                )
                assertEquals(1, timingHistoryRepository.getFlowSamples(flowName).size)
                client.clearTimeEstimates()
                assertTrue(timingHistoryRepository.getFlowSamples(flowName).isEmpty())
            } finally {
                startup.shutdownCoordinator.shutdownAsync()
            }
        } finally {
            sandbox.deleteRecursively()
        }
    }

    @Test
    fun testStagedBundledCliLauncherQuotingAndDeduplication() {
        val stagedDirPath = System.getProperty("plugintoolkit.test.stagedCliDir")
        assertNotNull(stagedDirPath, "Expected plugintoolkit.test.stagedCliDir system property from Gradle test task")
        val stagedDir = File(stagedDirPath)
        assertTrue(stagedDir.isDirectory, "Staged CLI directory must exist: ${stagedDir.absolutePath}")

        val libDir = File(stagedDir, "lib")
        val stagedJarNames = libDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
            ?.map { it.name }
            .orEmpty()
        assertTrue(stagedJarNames.any { it.startsWith("cliApp") }, "CLI jar must be staged in cli/lib: $stagedJarNames")
        assertFalse(
            stagedJarNames.any {
                it.startsWith("core-jvm") ||
                    it.startsWith("logic-jvm") ||
                    it.startsWith("control-jvm") ||
                    it.startsWith("kotlin-stdlib") ||
                    it.startsWith("okio-jvm") ||
                    it.startsWith("colormath-jvm")
            },
            "Shared desktop jars (including kotlin-stdlib, okio, colormath) must be deduplicated from cli/lib: $stagedJarNames"
        )

        val winBat = File(stagedDir, "bin/ptk.bat")
        val unixSh = File(stagedDir, "bin/ptk")
        assertTrue(winBat.isFile, "Windows launcher ptk.bat must exist")
        assertTrue(unixSh.isFile, "Unix launcher ptk must exist")

        val batContent = winBat.readText(Charsets.UTF_8)
        assertFalse(batContent.contains("PORTABLE_ARGS"), "Windows launcher must not use nested-quote PORTABLE_ARGS")
        assertFalse(
            batContent.contains("--enable-native-access=ALL-UNNAMED"),
            "Windows launcher must not pass blanket --enable-native-access=ALL-UNNAMED"
        )
        assertTrue(batContent.contains("PORTABLE_DIR"), "Windows launcher must use separate PORTABLE_DIR variable")
        assertTrue(
            batContent.contains("if defined APP_ROOT if exist \"%APP_ROOT%\\.portable\" set \"PORTABLE_DIR=%APP_ROOT%\""),
            "Windows launcher must resolve PORTABLE_DIR from APP_ROOT when .portable exists"
        )
        assertTrue(
            batContent.contains("\"-Dplugintoolkit.portable.dir=%PORTABLE_DIR%\""),
            "Windows launcher must safely quote -Dplugintoolkit.portable.dir=%PORTABLE_DIR%"
        )
        assertTrue(batContent.contains("DESKTOP_APP_DIR"), "Windows launcher must discover desktop app/* classpath")

        val shContent = unixSh.readText(Charsets.UTF_8)
        assertFalse(
            shContent.contains("--enable-native-access=ALL-UNNAMED"),
            "Unix launcher must not pass blanket --enable-native-access=ALL-UNNAMED"
        )
        assertTrue(shContent.contains("PORTABLE_DIR"), "Unix launcher must resolve PORTABLE_DIR")
        assertTrue(shContent.contains("DESKTOP_APP_DIR"), "Unix launcher must reuse desktop app/* classpath")
        assertTrue(
            shContent.contains("\"\$CLI_HOME/../../../..\""),
            "Unix launcher must traverse 4 levels up for Linux lib/app/resources/cli/bin/ptk layout"
        )

        // Execute the actual Windows .bat script inside a path containing '&', '^', '!', spaces,
        // and parentheses to prove cmd.exe cannot break out of quoting and execute shell commands (SEC-14 / P0-16).
        if (PlatformUtils.isWindows) {
            val baseTemp = Files.createTempDirectory("ptk_bat_quote_test").toFile()
            try {
                val hostileRoot = File(baseTemp, "dir_a & echo INJECTED_BATCH_CMD ^! (1)").apply { mkdirs() }
                // Portable branch: .portable present under hostileRoot -> exercises :run_portable
                val portableMarker = File(hostileRoot, ".portable")
                portableMarker.writeText("portable=true\n", Charsets.UTF_8)
                File(hostileRoot, "app").mkdirs()
                val binDir = File(hostileRoot, "cli/bin").apply { mkdirs() }
                File(hostileRoot, "cli/lib").mkdirs()
                val testBat = File(binDir, "ptk.bat")
                winBat.copyTo(testBat, overwrite = true)

                fun runLauncherAndAssertSafe(branchName: String) {
                    val pb = ProcessBuilder(testBat.absolutePath, "--version")
                        .directory(hostileRoot)
                        .redirectErrorStream(true)
                    pb.environment()["JAVA_HOME"] = System.getProperty("java.home")
                    val proc = pb.start()
                    val output = proc.inputStream.bufferedReader().use { it.readText() }
                    assertTrue(proc.waitFor(15, TimeUnit.SECONDS), "Launcher test ($branchName) timed out")
                    assertFalse(
                        output.contains("INJECTED_BATCH_CMD"),
                        "Windows launcher ($branchName) executed unquoted shell metacharacters in path! Output:\n$output"
                    )
                    assertTrue(
                        output.contains("org.wip.plugintoolkit.cli.MainKt"),
                        "Expected java invocation ($branchName) to reach MainKt class lookup cleanly; output was:\n$output"
                    )
                }

                runLauncherAndAssertSafe("portable")

                // Non-portable branch: remove .portable and verify normal invocation is also safely quoted
                assertTrue(portableMarker.delete(), "Failed to remove .portable marker for non-portable branch check")
                runLauncherAndAssertSafe("non-portable")
            } finally {
                baseTemp.deleteRecursively()
            }
        }
    }

    @Test
    fun testShutdownFlushesRecordCleanShutdownAndFinalLogsBeforeClosingFileLogWriter() = runBlocking {
        val tempRoot = Files.createTempDirectory("desktop_shutdown_logs_test").toFile()
        val logsDir = File(tempRoot, "logs")
        val loomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val fileLogWriter = FileLogWriter(Path(logsDir.absolutePath), loomScope) { LoggingSettings() }
        try {
            Logger.setLogWriters(fileLogWriter)
            CrashDetector.checkAndRecordSessionStart(tempRoot)

            val coordinator = DesktopShutdownCoordinator(
                flushSettings = {},
                stopJobs = {},
                flushJobs = {},
                flushNotifications = {},
                shutdownPlugins = {},
                unloadAllPlugins = {},
                shutdownControlPlane = {},
                clearActivationHandlers = {},
                flushLogs = {
                    fileLogWriter.closeBlocking(timeoutMs = UNCAUGHT_LOG_FLUSH_TIMEOUT_MS, syncToDisk = true)
                },
                cancelScopes = { loomScope.cancel() },
                releaseLock = {},
                closeKoin = {},
                recordCleanShutdown = { CrashDetector.recordCleanShutdown() }
            )

            coordinator.shutdownAsync()

            val logFiles = logsDir.listFiles()?.filter { it.isFile && it.extension == "log" }.orEmpty()
            assertEquals(1, logFiles.size, "Expected exactly one active log file in $logsDir")
            val content = logFiles.single().readText(Charsets.UTF_8)
            assertTrue(
                content.contains("CrashDetector: Clean shutdown recorded"),
                "Final CrashDetector log must reach disk before FileLogWriter closes:\n$content"
            )
            assertTrue(
                content.contains("Shutdown: Desktop application teardown complete"),
                "Final teardown log must reach disk before FileLogWriter closes:\n$content"
            )
        } finally {
            Logger.setLogWriters(platformLogWriter())
            fileLogWriter.closeBlocking(timeoutMs = 1_000L, syncToDisk = false)
            loomScope.cancel()
            CrashDetector.recordCleanShutdown()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testDesktopUncaughtExceptionHandlerLogsFlushesAndChainsWithoutDoubleWrapping() {
        val tempRoot = Files.createTempDirectory("desktop_uncaught_handler_test").toFile()
        val logsDir = File(tempRoot, "logs")
        val loomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val fileLogWriter = FileLogWriter(Path(logsDir.absolutePath), loomScope) { LoggingSettings() }
        val previousDefault = Thread.getDefaultUncaughtExceptionHandler()
        try {
            Logger.setLogWriters(fileLogWriter)
            var chainedThread: Thread? = null
            var chainedThrowable: Throwable? = null
            val sentinelPrevious = Thread.UncaughtExceptionHandler { t, e ->
                chainedThread = t
                chainedThrowable = e
            }
            Thread.setDefaultUncaughtExceptionHandler(sentinelPrevious)

            val firstInstalled = installDesktopUncaughtExceptionHandler(
                fileLogWriterProvider = { fileLogWriter },
                flushTimeoutMs = UNCAUGHT_LOG_FLUSH_TIMEOUT_MS
            )
            val secondInstalled = installDesktopUncaughtExceptionHandler(
                fileLogWriterProvider = { fileLogWriter },
                flushTimeoutMs = UNCAUGHT_LOG_FLUSH_TIMEOUT_MS
            )
            assertTrue(
                secondInstalled.previousHandler === sentinelPrevious,
                "Repeated installs must unwrap prior DesktopUncaughtExceptionHandler instead of double-chaining"
            )
            assertTrue(firstInstalled.previousHandler === sentinelPrevious)

            val fatal = IllegalStateException("Simulated fatal EDT crash")
            val crashingThread = Thread("Test-EDT-Crash")
            secondInstalled.uncaughtException(crashingThread, fatal)

            assertTrue(chainedThread === crashingThread)
            assertTrue(chainedThrowable === fatal)

            val logFiles = logsDir.listFiles()?.filter { it.isFile && it.extension == "log" }.orEmpty()
            assertEquals(1, logFiles.size, "Expected crash log file in $logsDir")
            val content = logFiles.single().readText(Charsets.UTF_8)
            assertTrue(
                content.contains("Fatal uncaught exception on thread 'Test-EDT-Crash'"),
                "Expected uncaught exception log entry on disk:\n$content"
            )
            assertTrue(
                content.contains("Simulated fatal EDT crash"),
                "Expected exception stacktrace message on disk:\n$content"
            )
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousDefault)
            Logger.setLogWriters(platformLogWriter())
            fileLogWriter.closeBlocking(timeoutMs = 1_000L, syncToDisk = false)
            loomScope.cancel()
            tempRoot.deleteRecursively()
        }
    }
}
