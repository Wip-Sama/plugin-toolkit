package org.wip.plugintoolkit

import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import co.touchlab.kermit.Logger
import co.touchlab.kermit.platformLogWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonElement
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.KoinIsolatedContext
import org.koin.core.Koin
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.wip.plugintoolkit.control.GuiBridge
import org.wip.plugintoolkit.control.local.InProcessToolkitClient
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.rpc.LocalJsonRpcServer
import org.wip.plugintoolkit.control.rpc.RemoteJsonRpcToolkitClient
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.SystemConfigDetector
import org.wip.plugintoolkit.core.coroutineModule
import org.wip.plugintoolkit.core.guiModule
import org.wip.plugintoolkit.core.logging.FileLogWriter
import org.wip.plugintoolkit.core.logging.syncLoggerSeverity
import org.wip.plugintoolkit.core.logging.toSeverity
import org.wip.plugintoolkit.core.logicModule
import org.wip.plugintoolkit.core.notification.JvmNotificationService
import org.wip.plugintoolkit.core.notification.NotificationEvent
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.notification.NotificationType
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.update.UpdateService
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.core.utils.CrashDetector
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.core.utils.LockResult
import org.wip.plugintoolkit.core.utils.PlatformLocalization
import org.wip.plugintoolkit.core.utils.PlatformPathUtils
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.navigation.GuiNavigationBus
import org.wip.plugintoolkit.features.navigation.model.Screen
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.sdui.PluginUiSessionManager
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.AppTheme
import org.wip.plugintoolkit.features.settings.model.WindowStartMode
import org.wip.plugintoolkit.features.settings.viewmodel.SettingsViewModel
import org.wip.plugintoolkit.ui.splash.SplashWindow
import org.wip.plugintoolkit.ui.splash.showSplashWindow
import org.wip.plugintoolkit.ui.titlebar.LocalWindowController
import org.wip.plugintoolkit.ui.titlebar.LocalWindowScope
import org.wip.plugintoolkit.ui.titlebar.NativeDrag
import org.wip.plugintoolkit.ui.titlebar.WindowController
import org.wip.plugintoolkit.ui.titlebar.WindowFrameUtils
import org.wip.plugintoolkit.ui.titlebar.WindowResizeOverlay
import org.wip.plugintoolkit.ui.tray.ToolkitTray
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.app_logo
import plugintoolkit.composeapp.generated.resources.app_name
import plugintoolkit.composeapp.generated.resources.tray_exit
import plugintoolkit.composeapp.generated.resources.tray_open
import java.awt.Dimension
import java.awt.SystemTray
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.io.File
import javax.swing.JOptionPane
import javax.swing.JOptionPane.showMessageDialog
import kotlin.system.exitProcess

private const val WINDOW_MIN_WIDTH = 680
private const val WINDOW_MIN_HEIGHT = 480
private const val PLUGIN_LOAD_TIMEOUT_MS = 30_000L
private const val SETTINGS_LOAD_TIMEOUT_MS = 5_000L
private const val SPLASH_DISMISS_DELAY_MS = 200L

/**
 * Checks for active (non-installation) running jobs and, if any are found, shows a native
 * confirmation dialog asking the user whether to really close the application.
 * Returns `true` if the close should proceed (no active jobs, or user confirmed), `false` otherwise.
 */
private fun confirmCloseWithActiveJobs(jobManager: JobManager?): Boolean {
    if (jobManager == null) return true
    val activeJobs = jobManager.jobs.value.filter {
        it.status == JobStatus.Running && it.type != JobType.PluginInstallation
    }
    if (activeJobs.isEmpty()) return true

    val options = arrayOf("Close Anyway", "Keep Running")
    val choice = JOptionPane.showOptionDialog(
        null,
        "There are ${activeJobs.size} active job(s) still running.\n" +
            "Closing now will interrupt all running jobs. Are you sure you want to exit?",
        "Active Jobs Running",
        JOptionPane.DEFAULT_OPTION,
        JOptionPane.WARNING_MESSAGE,
        null,
        options,
        options[1]
    )
    return choice == 0
}

fun detectSystemConfig(args: Array<String> = emptyArray()): SystemConfig =
    SystemConfigDetector.detect(args = args)

/**
 * Builds an isolated [DesktopKoinHolder] for the Desktop application without touching Koin's
 * global static context (`GlobalContext.getOrNull()` remains `null`).
 */
internal fun createDesktopKoinHolder(
    detectedConfig: SystemConfig,
    isSafeMode: Boolean,
    viewModelProvider: () -> SettingsViewModel? = { null }
): DesktopKoinHolder {
    val isolatedApp = koinApplication {
        modules(
            coroutineModule,
            module {
                single<SystemConfig> { detectedConfig }
                single<SettingsPersistence> { JvmSettingsPersistence(get(), isTransient = isSafeMode) }
                single<NotificationService> {
                    val repository = get<SettingsRepository>()
                    JvmNotificationService(get(named("LoomScope")), get()) {
                        viewModelProvider()?.settings?.value ?: repository.settings.value
                    }
                }
            },
            logicModule,
            guiModule
        )
    }
    return DesktopKoinHolder(isolatedApp)
}

/**
 * Constructs the Desktop-wired [InProcessToolkitClient] backed by the isolated Desktop [Koin]
 * container for local JSON-RPC IPC (`LocalJsonRpcServer`).
 */
internal fun createDesktopInProcessToolkitClient(
    koin: Koin,
    guiBridge: GuiBridge = DesktopGuiBridge(
        navigationBus = koin.get(),
        uiSessionManager = koin.getOrNull()
    ),
    ownerTypeProvider: () -> String = { LockOwnerType.DESKTOP.name },
    pidProvider: () -> Long? = { AppLockManager.getCurrentLockPid() }
): InProcessToolkitClient = InProcessToolkitClient(
    systemConfig = koin.get(),
    settingsRepository = koin.get(),
    pluginManager = koin.get(),
    pluginRegistry = koin.get(),
    jobManager = koin.get(),
    flowRepository = koin.get(),
    repoManager = koin.get(),
    sandboxCleanupManager = koin.get(),
    scratchDiskManager = koin.get(),
    capabilityExecutionService = koin.get(),
    flowExecutionService = koin.get(),
    flowTransferService = koin.get(),
    pluginSettingsService = koin.get(),
    repoInstallService = koin.get(),
    updateOrchestrator = koin.get(),
    guiBridge = guiBridge,
    ownerTypeProvider = ownerTypeProvider,
    pidProvider = pidProvider,
    pluginInstaller = koin.getOrNull(),
    pluginLifecycleCoordinator = koin.getOrNull(),
    timeEstimationService = koin.getOrNull(),
    timingHistoryRepository = koin.getOrNull()
)

internal data class DesktopStartupResult(
    val koinHolder: DesktopKoinHolder,
    val viewModel: SettingsViewModel,
    val startMode: WindowStartMode,
    val inProcessClient: InProcessToolkitClient,
    val controlPlaneManager: DesktopControlPlaneManager,
    val shutdownCoordinator: DesktopShutdownCoordinator
)

@Volatile
private var desktopActivateCallback: (() -> Unit)? = null

@Volatile
private var activeFileLogWriter: FileLogWriter? = null

private fun GuiNavigationTarget.toScreen(): Screen = when (this) {
    is GuiNavigationTarget.Main -> Screen.Main
    is GuiNavigationTarget.FlowManager -> Screen.FlowManager
    is GuiNavigationTarget.FlowRunner -> Screen.FlowRunner(flowName)
    is GuiNavigationTarget.FlowEditor -> Screen.FlowEditor(flowName)
    is GuiNavigationTarget.Settings -> Screen.Settings
    is GuiNavigationTarget.JobDashboard -> Screen.JobDashboard
    is GuiNavigationTarget.Plugins -> Screen.Plugins
    is GuiNavigationTarget.Plugin -> Screen.Plugin(id, scrollToSetting)
    is GuiNavigationTarget.PluginManager -> Screen.PluginManager(pluginId, scrollToSetting)
    is GuiNavigationTarget.PluginRepo -> Screen.PluginRepo
    is GuiNavigationTarget.InteractiveTools -> Screen.InteractiveTools(pluginId, capabilityName)
}

private class DesktopGuiBridge(
    private val navigationBus: GuiNavigationBus,
    private val uiSessionManager: PluginUiSessionManager?
) : GuiBridge {
    override val isGuiAvailable: Boolean = true

    override suspend fun focusWindow(): Boolean {
        val cb = desktopActivateCallback
        return if (cb != null) {
            cb()
            true
        } else {
            false
        }
    }

    override suspend fun navigate(target: GuiNavigationTarget): Boolean {
        desktopActivateCallback?.invoke()
        return navigationBus.navigateTo(target.toScreen())
    }

    override suspend fun launchInteractiveTool(
        pluginId: String,
        capabilityName: String?,
        initialParameters: Map<String, JsonElement>
    ): Boolean {
        desktopActivateCallback?.invoke()
        if (capabilityName != null && initialParameters.isNotEmpty() && uiSessionManager != null) {
            uiSessionManager.requestNavigation(pluginId, capabilityName, initialParameters)
        }
        return navigationBus.navigateTo(Screen.InteractiveTools(pluginId, capabilityName))
    }
}

@OptIn(ExperimentalFoundationApi::class)
fun main(args: Array<String>) {
    installDesktopUncaughtExceptionHandler(fileLogWriterProvider = { activeFileLogWriter })
    ComposeFoundationFlags.isNewContextMenuEnabled = true
    val splashWindow = try {
        showSplashWindow()
    } catch (e: Throwable) {
        e.printStackTrace()
        null
    }
    try {
        Logger.i { "Startup: Starting application with arguments: ${args.toList()}" }
        // Run startup on an IO thread while the AWT EDT freely animates the splash screen
        val startupResult = runBlocking(Dispatchers.IO) {
            performStartup(
                args = args,
                updateStatus = { text -> splashWindow?.updateText(text) },
                onBeforeExit = { splashWindow?.dispose() }
            )
        }
        val shutdownHook = Thread(
            { startupResult.shutdownCoordinator.shutdownBlocking() },
            "PluginToolkit-ShutdownHook"
        )
        runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }
        Logger.i { "Startup: performStartup finished successfully, handing over to runMain" }
        try {
            runMain(args, splashWindow, startupResult)
        } finally {
            startupResult.shutdownCoordinator.shutdownBlocking()
            activeFileLogWriter = null
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        }
        exitProcess(0)
    } catch (e: Throwable) {
        e.printStackTrace()
        splashWindow?.dispose()
        showMessageDialog(
            null,
            "Error during startup:\n${e.message}\n\nCheck logs for details.",
            "Startup Error",
            JOptionPane.ERROR_MESSAGE
        )
        exitProcess(1)
    }
}

internal suspend fun performStartup(
    args: Array<String>,
    updateStatus: (String) -> Unit = {},
    onBeforeExit: () -> Unit = {}
): DesktopStartupResult {
    val detectedConfig = detectSystemConfig(args)
    val isSafeMode = args.contains(detectedConfig.STARTUP_FLAG_SAFE_MODE) ||
        args.contains(detectedConfig.STARTUP_FLAG_NO_SETTINGS) ||
        args.contains("--provisional")
    val isNoPlugins = isSafeMode || args.contains(detectedConfig.STARTUP_FLAG_NO_PLUGINS)
    val isForce = args.contains("--force") || args.contains("-f")

    if (isSafeMode) {
        Logger.w { "Startup: >>> PROVISIONAL / SAFE MODE ENABLED <<<" }
        Logger.w { "Startup: Running with clean default settings. Settings disk reads/writes are disabled." }
    }
    if (isNoPlugins) {
        Logger.w { "Startup: Plugin auto-loading on startup is disabled." }
    }

    updateStatus("Loading configuration...")

    var viewModelProvider: () -> SettingsViewModel? = { null }

    updateStatus("Initializing Dependency Injection...")
    val koinHolder = createDesktopKoinHolder(
        detectedConfig = detectedConfig,
        isSafeMode = isSafeMode,
        viewModelProvider = { viewModelProvider() }
    )
    var controlPlaneManager: DesktopControlPlaneManager? = null
    var fileLogWriter: FileLogWriter? = null

    try {
        val koin = koinHolder.koin
        val persistence = koin.get<SettingsPersistence>()
        val initialSettings = if (isSafeMode) AppSettings() else persistence.load()
        val appDataDir = File(detectedConfig.getAppDataDir())

        // ── Single Instance System Lock Check ────────────────────────
        if (initialSettings.general.singleInstanceLock && !isSafeMode && !isNoPlugins && !isForce) {
            when (val lockResult = AppLockManager.acquireLock(appDataDir, ownerType = LockOwnerType.DESKTOP)) {
                is LockResult.Acquired -> {
                    Logger.i { "Single instance lock acquired successfully" }
                }
                is LockResult.AlreadyRunning -> {
                    if (lockResult.ownerType == LockOwnerType.CLI) {
                        val cliStatusSummary = runCatching {
                            val port = lockResult.ipcPort
                            val token = lockResult.ipcToken
                            if (port != null && token != null) {
                                RemoteJsonRpcToolkitClient.connect(port, token, clientName = "desktop-startup").use { rpc ->
                                    val status = rpc.getSystemStatus()
                                    "Active jobs: ${status.activeJobsCount}, queued: ${status.queuedJobsCount}"
                                }
                            } else {
                                null
                            }
                        }.getOrNull()
                        Logger.w { "A PluginToolkit CLI instance is currently holding the lock (PID: ${lockResult.pid})" }
                        val detailLine = cliStatusSummary?.let { "\n$it" } ?: ""
                        val options = arrayOf("Exit", "Force Start Desktop")
                        val choice = JOptionPane.showOptionDialog(
                            null,
                            "A PluginToolkit CLI task is currently running${lockResult.pid?.let { " (PID: $it)" } ?: ""}.$detailLine\n\n" +
                                "Wait for it to finish and exit, or force start the Desktop App?",
                            "PluginToolkit CLI Running",
                            JOptionPane.DEFAULT_OPTION,
                            JOptionPane.WARNING_MESSAGE,
                            null,
                            options,
                            options[0]
                        )
                        if (choice == 1) {
                            val forced = AppLockManager.forceClearAndAcquire(appDataDir, ownerType = LockOwnerType.DESKTOP)
                            if (forced !is LockResult.Acquired) {
                                showMessageDialog(
                                    null,
                                    "Failed to clear lock and start application.",
                                    "Lock Error",
                                    JOptionPane.ERROR_MESSAGE
                                )
                                koinHolder.close()
                                onBeforeExit()
                                exitProcess(1)
                            }
                        } else {
                            koinHolder.close()
                            onBeforeExit()
                            exitProcess(0)
                        }
                    } else {
                        Logger.i { "Another instance of PluginToolkit is already running (PID: ${lockResult.pid}); attempting to focus it" }
                        WindowFrameUtils.allowSetForegroundWindow(lockResult.pid)
                        if (AppLockManager.signalExistingInstance(lockResult)) {
                            Logger.i { "Signaled existing instance (PID: ${lockResult.pid}) to restore and focus; exiting cleanly" }
                            koinHolder.close()
                            onBeforeExit()
                            exitProcess(0)
                        }

                        Logger.w { "Existing instance (PID: ${lockResult.pid}) did not respond to focus signal; showing recovery dialog" }
                        val options = arrayOf("Exit", "Clear Lock & Force Start")
                        val choice = JOptionPane.showOptionDialog(
                            null,
                            "Another instance of PluginToolkit is currently running${lockResult.pid?.let { " (PID: $it)" } ?: ""}, but did not respond.\n" +
                                "Running multiple instances simultaneously may cause data corruption or unexpected conflicts.\n\n" +
                                "Would you like to exit or clear the lock and start anyway?",
                            "PluginToolkit Already Running",
                            JOptionPane.DEFAULT_OPTION,
                            JOptionPane.WARNING_MESSAGE,
                            null,
                            options,
                            options[0]
                        )
                        if (choice == 1) {
                            Logger.w { "User chose to clear lock and force start" }
                            val forced = AppLockManager.forceClearAndAcquire(appDataDir, ownerType = LockOwnerType.DESKTOP)
                            if (forced !is LockResult.Acquired) {
                                showMessageDialog(
                                    null,
                                    "Failed to clear lock and start application.",
                                    "Lock Error",
                                    JOptionPane.ERROR_MESSAGE
                                )
                                koinHolder.close()
                                onBeforeExit()
                                exitProcess(1)
                            }
                        } else {
                            koinHolder.close()
                            onBeforeExit()
                            exitProcess(0)
                        }
                    }
                }
                is LockResult.Error -> {
                    Logger.e { "Error checking single instance lock: ${lockResult.message}" }
                }
            }
        }

        val viewModel = koin.get<SettingsViewModel>()
        val registry = koin.get<PluginRegistry>()
        val pluginManager = koin.get<PluginManager>()
        val jobManager = koin.get<JobManager>()
        val notificationService = koin.get<NotificationService>()
        val appScope = koin.get<CoroutineScope>(named("AppScope"))
        val loomScope = koin.get<CoroutineScope>(named("LoomScope"))
        val settingsRepository = koin.get<SettingsRepository>()
        val updateService = koin.get<UpdateService>()
        val appConfig = koin.get<SystemConfig>()

        viewModelProvider = { viewModel }

        // Initialize Logging with Kermit immediately so startup & plugin initialization logs are captured
        val logDirPath = "${PlatformPathUtils.getAppDataDir(appConfig)}/${appConfig.LOGS_DIR_NAME}"
        val logDir = Path(logDirPath)
        val resolvedFileLogWriter = FileLogWriter(logDir, loomScope) {
            viewModelProvider()?.settings?.value?.logging ?: initialSettings.logging
        }.also { fileLogWriter = it }

        Logger.setLogWriters(
            platformLogWriter(),
            resolvedFileLogWriter
        )
        activeFileLogWriter = resolvedFileLogWriter

        val initialSeverity = initialSettings.logging.level.toSeverity()
        Logger.setMinSeverity(initialSeverity)

        // Sync logger severity with settings changes dynamically
        syncLoggerSeverity(
            settings = viewModel.settings,
            scope = appScope
        )

        Logger.i { "Application starting. Logging initialized at: $logDir with minSeverity=$initialSeverity" }

        // ── Crash / Unclean Shutdown Detection ───────────────────────
        val crashInfo = CrashDetector.checkAndRecordSessionStart(appDataDir)
        if (crashInfo != null) {
            Logger.w {
                "Startup: Detected that the application crashed or closed unexpectedly in its previous session " +
                    "(PID: ${crashInfo.pid}, Started: ${crashInfo.timestamp})"
            }
        }

        updateStatus("Cleaning up updates...")
        updateService.cleanupOldUpdates(settingsRepository.getSettingsDir())

        val devBootstrapEnabled = DevBootstrap.isEnabled()
        val devPluginJars = if (isNoPlugins || !devBootstrapEnabled) {
            emptyList()
        } else {
            DevBootstrap.resolveDevPluginJars(args, enabled = true)
        }
        val devRepoPath = if (isSafeMode || !devBootstrapEnabled) {
            null
        } else {
            DevBootstrap.resolveDevRepoPath(args, enabled = true)
        }

        if (isNoPlugins) {
            Logger.i { "Startup: Skipping plugin auto-load (--safe-mode or --no-plugins specified)" }
        } else {
            updateStatus("Initializing plugins...")
            appScope.launch {
                try {
                    registry.initialize()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    Logger.e(e) { "Startup: Failed to initialize PluginRegistry" }
                }

                val devHandledPkgs = if (devBootstrapEnabled && devPluginJars.isNotEmpty()) {
                    try {
                        DevBootstrap.syncDevPlugins(devPluginJars, registry, pluginManager, enabled = true)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Throwable) {
                        Logger.e(e) { "Startup: Failed to synchronize dev plugins" }
                        emptySet()
                    }
                } else {
                    emptySet()
                }

                val pluginsToLoad = pluginManager.installedPlugins.value.filter { it.isEnabled && it.pkg !in devHandledPkgs }
                Logger.i { "Startup: Found ${pluginsToLoad.size} enabled plugins to load/setup" }

                pluginsToLoad.forEachIndexed { index, plugin ->
                    if (plugin.isValidated) {
                        Logger.i { "Startup: [${index + 1}/${pluginsToLoad.size}] Launching load for validated plugin ${plugin.pkg}" }
                        launch {
                            try {
                                withTimeout(PLUGIN_LOAD_TIMEOUT_MS) {
                                    val result = pluginManager.loadPlugin(plugin.pkg)
                                    if (result.isFailure) {
                                        Logger.e { "Startup: Failed to load plugin ${plugin.pkg}: ${result.exceptionOrNull()?.message}" }
                                    } else {
                                        Logger.i { "Startup: Successfully loaded plugin ${plugin.pkg}" }
                                    }
                                }
                            } catch (_: TimeoutCancellationException) {
                                Logger.e { "Startup: Timed out (30s) while loading plugin ${plugin.pkg}" }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Throwable) {
                                Logger.e(e) { "Startup: Unexpected error while loading plugin ${plugin.pkg}" }
                            }
                        }
                    } else {
                        Logger.i {
                            "Startup: [${index + 1}/${pluginsToLoad.size}] Plugin ${plugin.pkg} is enabled but not validated, triggering background setup"
                        }
                        launch {
                            try {
                                pluginManager.enqueueSetupJob(plugin.pkg)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Throwable) {
                                Logger.e(e) { "Startup: Unexpected error while enqueuing setup for plugin ${plugin.pkg}" }
                            }
                        }
                    }
                }
            }
        }

        updateStatus("Refreshing repositories...")
        val repoManager = koin.get<RepoManager>() // Trigger initialization and background refresh
        if (devBootstrapEnabled && devRepoPath != null) {
            appScope.launch {
                try {
                    DevBootstrap.registerDevRepo(devRepoPath, settingsRepository, repoManager, enabled = true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    Logger.e(e) { "Startup: Failed to register dev repository $devRepoPath" }
                }
            }
        }

        // Check for updates on startup if enabled
        val settings = viewModel.settings.value
        if (settings.autoUpdate.enabled && settings.autoUpdate.checkOnStartup && !isSafeMode) {
            viewModel.checkForUpdates()
        }

        updateStatus("Finalizing startup...")
        Logger.i { "Startup: Awaiting settings repository load (timeout 5s)..." }
        withTimeoutOrNull(SETTINGS_LOAD_TIMEOUT_MS) {
            viewModel.isLoaded.first { it }
        } ?: Logger.w { "Startup: Timed out waiting for settings to load; proceeding anyway" }

        // Local JSON-RPC 2.0 control-plane server synchronized with single-instance lock ownership
        val guiBridge = DesktopGuiBridge(
            navigationBus = koin.get(),
            uiSessionManager = koin.getOrNull()
        )
        val inProcessClient = createDesktopInProcessToolkitClient(
            koin = koin,
            guiBridge = guiBridge
        )
        val adminAuthorizer = DesktopAdminRpcAuthorizer(
            explicitOptIn = resolveAllowAdminRpcOptIn(args),
            onBeforePrompt = { desktopActivateCallback?.invoke() }
        )
        val resolvedControlPlane = DesktopControlPlaneManager(
            serverFactory = {
                LocalJsonRpcServer(
                    client = inProcessClient,
                    ownerType = LockOwnerType.DESKTOP.name,
                    adminAuthorizer = adminAuthorizer
                )
            },
            onAlreadyRunning = { running ->
                val pidPart = running.pid?.let { " (PID $it)" } ?: ""
                notificationService.toast(
                    "Another ${running.ownerType.name.lowercase()} instance$pidPart already holds the single-instance lock."
                )
            }
        ).also { controlPlaneManager = it }

        resolvedControlPlane.attachIfLockAcquired()

        // Dynamically sync single-instance lock AND JSON-RPC server with settings changes.
        // Drop the initial settled emission because startup (and --force / --no-plugins overrides)
        // already determined initial lock ownership above.
        if (!isSafeMode) {
            viewModel.settings
                .map { it.general.singleInstanceLock }
                .distinctUntilChanged()
                .drop(1)
                .onEach { isEnabled ->
                    withContext(Dispatchers.IO) {
                        resolvedControlPlane.syncSingleInstanceState(isEnabled, appDataDir)
                    }
                }
                .launchIn(appScope)
        }

        val shutdownCoordinator = DesktopShutdownCoordinator.forDesktopRuntime(
            koinHolder = koinHolder,
            settingsRepository = settingsRepository,
            jobManager = jobManager,
            pluginManager = pluginManager,
            appScope = appScope,
            loomScope = loomScope,
            controlPlaneManager = resolvedControlPlane,
            clearActivationHandlers = {
                desktopActivateCallback = null
                AppLockManager.setActivationHandler(null)
            },
            notificationService = notificationService,
            fileLogWriter = fileLogWriter
        )

        val startMinimizedOverride = args.contains(appConfig.STARTUP_FLAG_BACKGROUND)
        val startMode = if (isSafeMode) {
            WindowStartMode.Normal
        } else if (startMinimizedOverride) {
            WindowStartMode.Minimized
        } else {
            initialSettings.general.windowStartMode
        }
        Logger.i { "Startup: Configuration finalized. Start mode: $startMode" }

        return DesktopStartupResult(
            koinHolder = koinHolder,
            viewModel = viewModel,
            startMode = startMode,
            inProcessClient = inProcessClient,
            controlPlaneManager = resolvedControlPlane,
            shutdownCoordinator = shutdownCoordinator
        )
    } catch (t: Throwable) {
        runCatching { Logger.e(t) { "Startup: Fatal error during desktop startup" } }
        runCatching { controlPlaneManager?.shutdownServer() }
        runCatching { AppLockManager.setActivationHandler(null) }
        runCatching { AppLockManager.releaseLock() }
        runCatching {
            fileLogWriter?.closeBlocking(timeoutMs = UNCAUGHT_LOG_FLUSH_TIMEOUT_MS, syncToDisk = true)
        }
        activeFileLogWriter = null
        runCatching { koinHolder.close() }
        throw t
    }
}

internal fun runMain(
    args: Array<String>,
    splashWindow: SplashWindow?,
    startup: DesktopStartupResult
) {
    Logger.i { "Startup: runMain entered with mode=${startup.startMode} (args=${args.size})" }
    // exitProcessOnExit = false lets exitApplication() return to main()'s finally block on the
    // main thread so bounded graceful shutdown never blocks the Swing EDT with runBlocking.
    application(exitProcessOnExit = false) {
        Logger.v { "Startup: Compose application loop started" }
        val koin = startup.koinHolder.koin
        val viewModel = startup.viewModel
        val startMode = startup.startMode
        val jobManager = remember(koin) { koin.getOrNull<JobManager>() }
        val notificationService = remember(koin) { koin.get<NotificationService>() }
        val languageCode by viewModel.currentLanguageCode.collectAsState()

        PlatformLocalization.setApplicationLanguage(languageCode)

        val viewModelStoreOwner = remember {
            object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                viewModelStoreOwner.viewModelStore.clear()
            }
        }

        val isTraySupported = remember {
            try {
                SystemTray.isSupported()
            } catch (_: Throwable) {
                false
            }
        }
        val shouldStartVisible = startMode != WindowStartMode.Minimized || !isTraySupported
        var isVisible by remember { mutableStateOf(shouldStartVisible) }
        var focusRequestTick by remember { mutableIntStateOf(0) }
        val activateRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }

        if (startMode == WindowStartMode.Minimized && !isTraySupported) {
            Logger.w { "Startup: Window start mode is Minimized, but SystemTray is not supported. Forcing window visible." }
        }

        val trayState = rememberTrayState()

        val windowState = rememberWindowState(
            placement = when (startMode) {
                WindowStartMode.Maximized -> WindowPlacement.Maximized
                WindowStartMode.Fullscreen -> WindowPlacement.Fullscreen
                else -> WindowPlacement.Floating
            },
            position = WindowPosition(Alignment.Center),
            size = DpSize(ToolkitTheme.dimensions.dialogMaxWidthLarge, ToolkitTheme.dimensions.dialogMaxHeight)
        )

        val restoreAndFocusWindow: () -> Unit = {
            Logger.i { "Window: Restoring and focusing main window (wasVisible=$isVisible, isMinimized=${windowState.isMinimized})" }
            isVisible = true
            windowState.isMinimized = false
            focusRequestTick++
        }

        DisposableEffect(Unit) {
            desktopActivateCallback = {
                activateRequests.tryEmit(Unit)
            }
            AppLockManager.setActivationHandler {
                activateRequests.tryEmit(Unit)
            }
            onDispose {
                desktopActivateCallback = null
                AppLockManager.setActivationHandler(null)
            }
        }

        LaunchedEffect(activateRequests) {
            activateRequests.collect {
                restoreAndFocusWindow()
            }
        }

        KoinIsolatedContext(context = startup.koinHolder.koinApplication) {
            if (isTraySupported) {
                key(languageCode) {
                    ToolkitTray(
                        state = trayState,
                        icon = painterResource(Res.drawable.app_logo),
                        tooltip = stringResource(Res.string.app_name),
                        openLabel = stringResource(Res.string.tray_open),
                        exitLabel = stringResource(Res.string.tray_exit),
                        onOpen = restoreAndFocusWindow,
                        onExit = { if (confirmCloseWithActiveJobs(jobManager)) exitApplication() }
                    )
                }
            }

            val appSettings by viewModel.settings.collectAsState()
            val useCustomTitleBar = appSettings.appearance.useCustomTitleBar

            key(useCustomTitleBar) {
                val isMaximized = windowState.placement == WindowPlacement.Maximized
                val windowController = remember(windowState, isMaximized) {
                    WindowController(
                        isMaximized = isMaximized,
                        onMinimize = { windowState.isMinimized = true },
                        onMaximizeToggle = {
                            windowState.placement = if (isMaximized) WindowPlacement.Floating else WindowPlacement.Maximized
                        },
                        onClose = {
                            Logger.i { "Window: Controller onClose triggered (closeToTray=${viewModel.settings.value.general.closeToTray})" }
                            if (viewModel.settings.value.general.closeToTray) {
                                isVisible = false
                            } else if (confirmCloseWithActiveJobs(jobManager)) {
                                exitApplication()
                            }
                        }
                    )
                }

                Window(
                    onCloseRequest = {
                        Logger.i { "Window: onCloseRequest triggered (closeToTray=${viewModel.settings.value.general.closeToTray})" }
                        if (viewModel.settings.value.general.closeToTray) {
                            isVisible = false
                        } else if (confirmCloseWithActiveJobs(jobManager)) {
                            exitApplication()
                        }
                    },
                    visible = isVisible,
                    title = stringResource(Res.string.app_name),
                    icon = painterResource(Res.drawable.app_logo),
                    state = windowState,
                    // On Windows, keep a genuine overlapped frame (no WS_POPUP) so Windows 11 Snap
                    // Layouts and Aero animations work; NativeDrag.initWindowFor removes the native
                    // caption via WM_NCCALCSIZE.
                    undecorated = useCustomTitleBar && !PlatformUtils.isWindows
                ) {
                    LaunchedEffect(window) {
                        window.minimumSize = Dimension(WINDOW_MIN_WIDTH, WINDOW_MIN_HEIGHT)
                    }

                    // Release NativeDrag window tracking whenever this AWT Window is disposed
                    // (e.g., on titlebar mode toggle or application exit) to prevent leaks (UI-07 / P1-6).
                    DisposableEffect(window) {
                        onDispose {
                            NativeDrag.clearWindow(window)
                        }
                    }

                    val isSystemDark = isSystemInDarkTheme()
                    LaunchedEffect(useCustomTitleBar, appSettings.appearance.theme, isSystemDark, isVisible) {
                        if (!isVisible) return@LaunchedEffect
                        if (useCustomTitleBar) {
                            // Initialize window for custom chrome: enables Win32 styles for Aero Snap,
                            // subclasses WndProc for WM_NCCALCSIZE (removes native title bar), and
                            // activates DWM drop shadow + rounded corners via native JNI DLL.
                            NativeDrag.initWindowFor(window)
                            WindowFrameUtils.updateCustomChromeBorderFocus(window, isFocused = window.isFocused)
                        } else {
                            val isDark = when (appSettings.appearance.theme) {
                                AppTheme.Dark, AppTheme.Amoled -> true
                                AppTheme.Light -> false
                                AppTheme.System -> isSystemDark
                            }
                            WindowFrameUtils.setNativeTitleBarTheme(
                                window = window,
                                isDark = isDark
                            )
                        }
                    }

                    DisposableEffect(window, useCustomTitleBar) {
                        if (!useCustomTitleBar || !PlatformUtils.isWindows) {
                            onDispose {}
                        } else {
                            val focusListener = object : WindowFocusListener {
                                override fun windowGainedFocus(e: WindowEvent?) {
                                    WindowFrameUtils.updateCustomChromeBorderFocus(window, isFocused = true)
                                }

                                override fun windowLostFocus(e: WindowEvent?) {
                                    WindowFrameUtils.updateCustomChromeBorderFocus(window, isFocused = false)
                                }
                            }
                            window.addWindowFocusListener(focusListener)
                            onDispose {
                                window.removeWindowFocusListener(focusListener)
                                WindowFrameUtils.updateCustomChromeBorderFocus(window, isFocused = false)
                            }
                        }
                    }

                    LaunchedEffect(Unit) {
                        if (isVisible) {
                            Logger.i { "Startup: Main window launched (bounds=${window.bounds}, isVisible=${window.isVisible}), dismissing splash screen" }
                            delay(SPLASH_DISMISS_DELAY_MS)
                            splashWindow?.dispose()
                            WindowFrameUtils.bringToFront(window)
                            Logger.i { "Startup: Window visibility confirmed (isVisible=${window.isVisible}, bounds=${window.bounds})" }
                        } else {
                            Logger.i { "Startup: Application started in tray (minimized), dismissing splash screen" }
                            splashWindow?.dispose()
                        }
                    }

                    LaunchedEffect(focusRequestTick, isVisible) {
                        if (isVisible && focusRequestTick > 0) {
                            WindowFrameUtils.bringToFront(window)
                        }
                    }

                    LaunchedEffect(notificationService) {
                        val currentTrayState = trayState
                        notificationService.events.collect { event ->
                            if (event is NotificationEvent.System) {
                                currentTrayState.sendNotification(
                                    Notification(
                                        title = event.record.title,
                                        message = event.record.message,
                                        type = when (event.record.type) {
                                            NotificationType.Info -> Notification.Type.Info
                                            NotificationType.Warning -> Notification.Type.Warning
                                            NotificationType.Error -> Notification.Type.Error
                                        }
                                    )
                                )
                            }
                        }
                    }

                    Box(modifier = Modifier.fillMaxSize()) {
                        CompositionLocalProvider(
                            LocalViewModelStoreOwner provides viewModelStoreOwner,
                            LocalWindowScope provides this@Window,
                            LocalWindowController provides windowController
                        ) {
                            App(viewModel = viewModel)
                        }

                        if (useCustomTitleBar && !PlatformUtils.isWindows) {
                            WindowResizeOverlay()
                        }
                    }
                }
            }
        }
    }
}
