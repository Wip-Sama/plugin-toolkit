package org.wip.plugintoolkit.standalone

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.platformLogWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.painterResource
import org.koin.compose.KoinIsolatedContext
import org.koin.core.KoinApplication
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.wip.plugintoolkit.AppConfig
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginModuleProvider
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.StandaloneSystemConfig
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.SystemConfigDetector
import org.wip.plugintoolkit.core.coroutineModule
import org.wip.plugintoolkit.core.createStandaloneLogicModule
import org.wip.plugintoolkit.core.standaloneGuiModule
import org.wip.plugintoolkit.core.theme.AppTheme
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformLocalization
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.ui.SinglePluginRunnerView
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppLanguage
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.app_logo
import java.awt.Dimension
import java.util.ServiceLoader
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JOptionPane
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.system.exitProcess

private const val WINDOW_MIN_WIDTH = 750
private const val WINDOW_MIN_HEIGHT = 500
private const val SETTINGS_FLUSH_TIMEOUT_MS = 3_000L
private const val JOBS_STOP_TIMEOUT_MS = 5_000L
private const val JOBS_FLUSH_TIMEOUT_MS = 3_000L
private const val TIMING_HISTORY_FLUSH_TIMEOUT_MS = 3_000L
private const val TOTAL_SHUTDOWN_TIMEOUT_MS = 10_000L

/**
 * Uncaught exception handler for the standalone runner that logs fatal exceptions via Kermit
 * and chains to any previously installed handler.
 */
internal class StandaloneUncaughtExceptionHandler(
    internal val previousHandler: Thread.UncaughtExceptionHandler?
) : Thread.UncaughtExceptionHandler {
    private val handling = ThreadLocal.withInitial { false }

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        if (handling.get()) {
            previousHandler?.uncaughtException(thread, throwable)
            return
        }
        handling.set(true)
        try {
            runCatching {
                Logger.e(throwable) { "Standalone Runner: Fatal uncaught exception on thread '${thread.name}'" }
            }
        } finally {
            handling.set(false)
        }
        previousHandler?.uncaughtException(thread, throwable)
    }
}

/**
 * Installs [StandaloneUncaughtExceptionHandler] as the JVM default uncaught exception handler,
 * unwrapping any prior instance so repeated installations never double-chain.
 */
internal fun installStandaloneUncaughtExceptionHandler(): StandaloneUncaughtExceptionHandler {
    val current = Thread.getDefaultUncaughtExceptionHandler()
    val previous = if (current is StandaloneUncaughtExceptionHandler) current.previousHandler else current
    val handler = StandaloneUncaughtExceptionHandler(previousHandler = previous)
    Thread.setDefaultUncaughtExceptionHandler(handler)
    return handler
}

/**
 * Resolves the [SystemConfig] for standalone plugin execution by delegating to
 * [SystemConfigDetector.detect] so CWD `.portable` markers are never trusted without
 * explicit opt-in (`--portable`, `--portable-dir`, or corresponding JVM properties)
 * while markers adjacent to the executable or codeSource directory remain supported (`P0-11`).
 */
fun detectStandaloneSystemConfig(
    pluginId: String,
    args: Array<String> = emptyArray(),
    explicitPortable: Boolean = false,
    explicitPortableDir: String? = null
): SystemConfig {
    val detected = SystemConfigDetector.detect(
        args = args,
        explicitPortable = explicitPortable,
        explicitPortableDir = explicitPortableDir
    )
    return toStandaloneSystemConfig(pluginId, detected)
}

internal fun toStandaloneSystemConfig(pluginId: String, detected: SystemConfig): SystemConfig =
    if (detected is PortableSystemConfig) {
        Logger.i { "Standalone Runner: Portable mode enabled at ${detected.baseDir}" }
        StandaloneSystemConfig(pluginId = pluginId, baseDir = detected.baseDir)
    } else {
        StandaloneSystemConfig(pluginId = pluginId)
    }

/**
 * Builds an isolated [KoinApplication] wired with [coroutineModule], [createStandaloneLogicModule],
 * and [standaloneGuiModule] so standalone execution never pollutes Koin's static `GlobalContext` (`P2-13`).
 */
internal fun createStandaloneKoinApplication(
    detectedConfig: SystemConfig,
    pluginEntry: PluginEntry
): KoinApplication = koinApplication {
    modules(
        coroutineModule,
        createStandaloneLogicModule(),
        standaloneGuiModule,
        module {
            single<SystemConfig> { detectedConfig }
            single<PluginEntry> { pluginEntry }
        }
    )
}

/**
 * Coordinates idempotent, bounded, [NonCancellable] graceful shutdown for the standalone runner
 * so debounced settings flush to disk, active jobs stop cleanly, plugins unload, coroutine scopes
 * cancel, and the isolated Koin container closes (`P1-25`).
 */
internal class StandaloneShutdownCoordinator(
    private val flushSettings: suspend () -> Unit,
    private val stopJobs: suspend () -> Unit,
    private val flushJobs: suspend () -> Unit = {},
    private val flushTimingHistory: suspend () -> Unit = {},
    private val shutdownPlugins: () -> Unit,
    private val unloadAllPlugins: () -> Unit,
    private val cancelScopes: () -> Unit,
    private val closeKoin: () -> Unit,
    private val settingsFlushTimeoutMs: Long = SETTINGS_FLUSH_TIMEOUT_MS,
    private val jobsStopTimeoutMs: Long = JOBS_STOP_TIMEOUT_MS,
    private val jobsFlushTimeoutMs: Long = JOBS_FLUSH_TIMEOUT_MS,
    private val timingHistoryFlushTimeoutMs: Long = TIMING_HISTORY_FLUSH_TIMEOUT_MS,
    private val totalTimeoutMs: Long = TOTAL_SHUTDOWN_TIMEOUT_MS
) {
    private class ShutdownInProgressElement(
        val coordinator: StandaloneShutdownCoordinator
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ShutdownInProgressElement>
    }

    private val executed = AtomicBoolean(false)
    private val completion = CompletableDeferred<Unit>()
    private val blockingReentrancy = ThreadLocal.withInitial { false }

    val isShutdownExecuted: Boolean
        get() = executed.get()

    val isShutdownCompleted: Boolean
        get() = completion.isCompleted

    /**
     * Executes graceful shutdown once inside [NonCancellable] with bounded per-step and total budgets.
     * Concurrent callers await the in-flight shutdown up to [totalTimeoutMs].
     */
    suspend fun shutdownAsync() {
        if (currentCoroutineContext()[ShutdownInProgressElement]?.coordinator === this) {
            return
        }
        if (!executed.compareAndSet(false, true)) {
            if (!completion.isCompleted) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(totalTimeoutMs) {
                        completion.await()
                    }
                }
            }
            return
        }

        withContext(NonCancellable + ShutdownInProgressElement(this)) {
            try {
                Logger.i { "Standalone Runner: Starting graceful shutdown" }
                val completedWithinBudget = withTimeoutOrNull(totalTimeoutMs) {
                    val flushed = withTimeoutOrNull(settingsFlushTimeoutMs) {
                        runStep("flushSettings") { flushSettings() }
                        true
                    }
                    if (flushed == null) {
                        Logger.w { "Standalone Runner: Timed out flushing settings after ${settingsFlushTimeoutMs}ms" }
                    }

                    val jobsStopped = withTimeoutOrNull(jobsStopTimeoutMs) {
                        runStep("stopJobs") { stopJobs() }
                        true
                    }
                    if (jobsStopped == null) {
                        Logger.w { "Standalone Runner: Timed out stopping jobs after ${jobsStopTimeoutMs}ms" }
                    }

                    val jobsFlushed = withTimeoutOrNull(jobsFlushTimeoutMs) {
                        runStep("flushJobs") { flushJobs() }
                        true
                    }
                    if (jobsFlushed == null) {
                        Logger.w { "Standalone Runner: Timed out flushing jobs after ${jobsFlushTimeoutMs}ms" }
                    }

                    val timingHistoryFlushed = withTimeoutOrNull(timingHistoryFlushTimeoutMs) {
                        runStep("flushTimingHistory") { flushTimingHistory() }
                        true
                    }
                    if (timingHistoryFlushed == null) {
                        Logger.w {
                            "Standalone Runner: Timed out flushing timing history after ${timingHistoryFlushTimeoutMs}ms"
                        }
                    }

                    runStep("shutdownPlugins") { shutdownPlugins() }
                    runStep("unloadAllPlugins") { unloadAllPlugins() }
                    true
                }

                if (completedWithinBudget == null) {
                    Logger.w {
                        "Standalone Runner: Total graceful shutdown budget (${totalTimeoutMs}ms) exceeded; finalizing teardown"
                    }
                }

                runStep("cancelScopes") { cancelScopes() }
                runStep("closeKoin") { closeKoin() }
                Logger.i { "Standalone Runner: Graceful shutdown complete" }
            } finally {
                completion.complete(Unit)
            }
        }
    }

    /**
     * Blocking convenience wrapper for the JVM shutdown hook and post-application `finally` teardown.
     */
    fun shutdownBlocking() {
        if (completion.isCompleted || blockingReentrancy.get()) return
        blockingReentrancy.set(true)
        try {
            runBlocking {
                shutdownAsync()
            }
        } finally {
            blockingReentrancy.set(false)
        }
    }

    private inline fun runStep(name: String, block: () -> Unit) {
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.e(t) { "Standalone Runner: Error during shutdown step '$name'" }
        }
    }

    companion object {
        fun forStandaloneRuntime(
            koinApp: KoinApplication,
            settingsRepository: SettingsRepository,
            jobManager: JobManager,
            pluginManager: PluginManager,
            appScope: CoroutineScope,
            loomScope: CoroutineScope,
            timingHistoryRepository: TimingHistoryRepository? = koinApp.koin.getOrNull()
        ): StandaloneShutdownCoordinator = StandaloneShutdownCoordinator(
            flushSettings = { settingsRepository.flush() },
            stopJobs = { jobManager.stopAll() },
            flushJobs = { jobManager.flushJobs() },
            flushTimingHistory = { timingHistoryRepository?.flush() },
            shutdownPlugins = { pluginManager.shutdown() },
            unloadAllPlugins = { PluginLoader.unloadAll() },
            cancelScopes = {
                runCatching { appScope.cancel() }
                runCatching { loomScope.cancel() }
            },
            closeKoin = { koinApp.close() }
        )
    }
}

fun discoverPluginEntry(args: Array<String>): PluginEntry {
    // 1. Check CLI flag, system property, or direct .jar path argument for dynamic JAR loading
    val jarArgIndex = args.indexOf("--plugin-jar")
    val jarPath = if (jarArgIndex != -1 && jarArgIndex + 1 < args.size) {
        args[jarArgIndex + 1]
    } else {
        System.getProperty("plugin.jar") ?: args.firstOrNull { it.endsWith(".jar") && !it.startsWith("-") }
    }

    if (!jarPath.isNullOrBlank()) {
        Logger.i { "Standalone Runner: Loading plugin from JAR at $jarPath" }
        val loaded = PluginLoader.loadPlugin(jarPath)
        if (loaded.isSuccess) {
            val entry = loaded.getOrThrow()
            PluginLoader.registerPlugin(entry)
            return entry
        } else {
            Logger.e { "Standalone Runner: Failed to load plugin from $jarPath: ${loaded.exceptionOrNull()?.message}" }
        }
    }

    // 2. Discover via PluginModuleProvider (generated by KSP in META-INF/services)
    val moduleLoader = ServiceLoader.load(PluginModuleProvider::class.java)
    val moduleProvider = moduleLoader.firstOrNull()
    if (moduleProvider != null) {
        Logger.i { "Standalone Runner: Discovered PluginModuleProvider via ServiceLoader: ${moduleProvider::class.qualifiedName}" }
        var providerKoinApp: KoinApplication? = null
        try {
            val pluginModule = moduleProvider.getKoinModule(emptyMap())
            val koinApp = koinApplication {
                modules(pluginModule)
            }
            providerKoinApp = koinApp
            val entry = koinApp.koin.getOrNull<PluginEntry>()
            if (entry != null) {
                PluginLoader.registerPlugin(entry)
                return entry
            }
            koinApp.close()
            providerKoinApp = null
        } catch (t: Throwable) {
            runCatching { providerKoinApp?.close() }
            Logger.w(t) { "Failed to resolve PluginEntry from PluginModuleProvider" }
        }
    }

    // 3. Discover via PluginEntry directly (if registered via ServiceLoader)
    val serviceLoader = ServiceLoader.load(PluginEntry::class.java)
    val entry = serviceLoader.firstOrNull()
    if (entry != null) {
        Logger.i { "Standalone Runner: Discovered PluginEntry via ServiceLoader: ${entry::class.qualifiedName}" }
        PluginLoader.registerPlugin(entry)
        return entry
    }

    // 4. Fallback: check already registered plugins in PluginLoader
    val registered = PluginLoader.getPlugins().firstOrNull()
    if (registered != null) {
        return registered
    }

    throw IllegalStateException(
        "No PluginEntry found. Please ensure a plugin is on the classpath or specify --plugin-jar <path>."
    )
}

fun main(args: Array<String>) {
    Logger.setLogWriters(platformLogWriter())
    Logger.setMinSeverity(Severity.Debug)
    installStandaloneUncaughtExceptionHandler()
    Logger.i { "Starting Standalone Plugin Runner" }

    val pluginEntry = try {
        discoverPluginEntry(args)
    } catch (e: Throwable) {
        Logger.e(e) { "Standalone Runner: Failed to locate plugin entry point" }
        JOptionPane.showMessageDialog(
            null,
            "Failed to locate plugin entry point:\n${e.message}\n\nMake sure the plugin dependency is bundled or provided via --plugin-jar.",
            "Plugin Runner Error",
            JOptionPane.ERROR_MESSAGE
        )
        exitProcess(1)
    }

    val manifest = pluginEntry.getManifest().getOrThrow()
    val pluginId = manifest.plugin.id
    val detectedConfig = detectStandaloneSystemConfig(pluginId = pluginId, args = args)

    val koinApp = createStandaloneKoinApplication(
        detectedConfig = detectedConfig,
        pluginEntry = pluginEntry
    )
    var shutdownCoordinator: StandaloneShutdownCoordinator? = null
    var shutdownHook: Thread? = null

    try {
        val koin = koinApp.koin
        val settingsRepository = koin.get<SettingsRepository>()
        val jobManager = koin.get<JobManager>()
        val pluginRegistry = koin.get<PluginRegistry>()
        val pluginManager = koin.get<PluginManager>()
        val appScope = koin.get<CoroutineScope>(named("AppScope"))
        val loomScope = koin.get<CoroutineScope>(named("LoomScope"))

        val coordinator = StandaloneShutdownCoordinator.forStandaloneRuntime(
            koinApp = koinApp,
            settingsRepository = settingsRepository,
            jobManager = jobManager,
            pluginManager = pluginManager,
            appScope = appScope,
            loomScope = loomScope
        )
        shutdownCoordinator = coordinator
        val hook = Thread({ coordinator.shutdownBlocking() }, "StandaloneRunner-ShutdownHook")
        shutdownHook = hook
        runCatching { Runtime.getRuntime().addShutdownHook(hook) }

        // Ensure plugin is registered directly in PluginLoader with current working directory
        PluginLoader.registerPlugin(pluginEntry, System.getProperty("user.dir"))

        // Register InstalledPlugin record so pluginManager.installedPlugins observes it
        val installed = InstalledPlugin(
            pkg = pluginId,
            name = manifest.plugin.name,
            version = manifest.plugin.version,
            installPath = System.getProperty("user.dir"),
            isEnabled = true,
            isValidated = true,
            isSetupCompleted = !manifest.hasSetupHandler,
            description = manifest.plugin.description,
            targetAppVersion = manifest.requirements.targetAppVersion ?: AppConfig.VERSION,
            supportedOs = manifest.plugin.supportedOs
        )

        appScope.launch {
            pluginRegistry.updatePlugins { listOf(installed) }
            try {
                val loadResult = pluginManager.loadPlugin(pluginId)
                if (loadResult.isFailure) {
                    Logger.w {
                        "Standalone loadPlugin reported failure: ${loadResult.exceptionOrNull()?.message}, " +
                            "falling back to direct context initialization"
                    }
                    pluginEntry.initialize(pluginManager.createPluginContext(pluginId, manifest = manifest))
                    pluginEntry.performLoad(pluginManager.createPluginContext(pluginId, manifest = manifest))
                } else {
                    Logger.i { "Plugin $pluginId initialized and loaded successfully in standalone host." }
                }
            } catch (t: Throwable) {
                Logger.e(t) { "Error during standalone initialization of plugin $pluginId" }
            }
        }

        // exitProcessOnExit = false lets exitApplication() return to main()'s finally block
        // so bounded graceful shutdown runs on the main thread rather than blocking the Swing EDT.
        application(exitProcessOnExit = false) {
            val appSettings by settingsRepository.settings.collectAsState()
            val languageCode = if (appSettings.localization.useSystemLanguage) {
                val systemLang = PlatformLocalization.getSystemLanguage()
                if (systemLang == "it") "it" else "en"
            } else {
                when (appSettings.localization.language) {
                    AppLanguage.Italian -> "it"
                    AppLanguage.English -> "en"
                }
            }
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

            val windowState = rememberWindowState(
                placement = WindowPlacement.Floating,
                position = WindowPosition(Alignment.Center),
                size = DpSize(ToolkitTheme.dimensions.dialogMaxWidth, ToolkitTheme.dimensions.dialogMaxHeight)
            )

            KoinIsolatedContext(context = koinApp) {
                Window(
                    onCloseRequest = { exitApplication() },
                    title = "${manifest.plugin.name} (v${manifest.plugin.version}) - Plugin Runner",
                    icon = painterResource(Res.drawable.app_logo),
                    state = windowState
                ) {
                    window.minimumSize = Dimension(WINDOW_MIN_WIDTH, WINDOW_MIN_HEIGHT)

                    AppTheme(appearance = appSettings.appearance) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            CompositionLocalProvider(
                                LocalViewModelStoreOwner provides viewModelStoreOwner
                            ) {
                                SinglePluginRunnerView()
                            }
                        }
                    }
                }
            }
        }
    } finally {
        val coordinator = shutdownCoordinator
        if (coordinator != null) {
            coordinator.shutdownBlocking()
        } else {
            runCatching { koinApp.close() }
        }
        shutdownHook?.let { hook ->
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
    }
    exitProcess(0)
}
