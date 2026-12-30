package org.wip.plugintoolkit.control

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.serialization.json.Json
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.wip.plugintoolkit.AppConfig
import org.wip.plugintoolkit.control.local.InProcessToolkitClient
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.control.rpc.LocalJsonRpcServer
import org.wip.plugintoolkit.control.rpc.RemoteJsonRpcToolkitClient
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.coroutineModule
import org.wip.plugintoolkit.core.logicModule
import org.wip.plugintoolkit.core.model.LocalizedString
import org.wip.plugintoolkit.core.notification.NotificationEvent
import org.wip.plugintoolkit.core.notification.NotificationRecord
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.notification.NotificationType
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.core.utils.LockResult
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.logic.writeTextAtomically
import org.wip.plugintoolkit.features.settings.model.AppSettings
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How a headless client (CLI / future MCP / TUI) connects to PluginToolkit.
 */
enum class ConnectionMode {
    /** Attach via IPC when an instance holds `.lock`, otherwise acquire `.lock` and run standalone. */
    AUTO,

    /** Strictly attach to an already-running instance over IPC; fail if none is reachable. */
    ATTACH_ONLY,

    /** Strictly run in-process standalone (fails if `.lock` is held unless `forceLock` or lock disabled). */
    STANDALONE
}

/**
 * Controls how eagerly standalone sessions initialize plugins and repositories.
 */
enum class StandaloneInitProfile {
    /** Only settings & system config; skips plugin registry and plugin loading. */
    MINIMAL,

    /** Initializes plugin registry & flows metadata without eagerly loading every plugin JAR classloader. */
    PLUGINS_METADATA,

    /** Initializes registry and loads enabled validated plugins into memory. */
    FULL_RUNTIME
}

/**
 * Options passed to [ToolkitClientConnector.connect].
 */
data class ConnectionOptions(
    val systemConfig: SystemConfig,
    val mode: ConnectionMode = ConnectionMode.AUTO,
    val initProfile: StandaloneInitProfile = StandaloneInitProfile.PLUGINS_METADATA,
    val safeMode: Boolean = false,
    val forceLock: Boolean = false,
    val lockWaitSeconds: Int = 3,
    val clientName: String = "ptk-cli",
    val clientVersion: String = AppConfig.VERSION,
    val targetPluginIds: Set<String> = emptySet(),
    val notificationSink: ((String) -> Unit)? = null
)

/**
 * Active handle returned by [ToolkitClientConnector.connect].
 * Always call [closeAsync] (or [close]) when finished so locks, sockets, and Koin state release cleanly.
 */
class ConnectedToolkitSession(
    val client: ToolkitClient,
    val isAttached: Boolean,
    val hostPid: Long?,
    val hostOwnerType: LockOwnerType,
    private val cleanup: suspend () -> Unit
) : AutoCloseable {

    private val closed = AtomicBoolean(false)

    /**
     * Atomically and idempotently executes session teardown inside [NonCancellable] so locks,
     * settings flushes, RPC listeners, and isolated DI containers always close even if the caller
     * coroutine was cancelled.
     */
    suspend fun closeAsync() {
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            cleanup()
        }
    }

    override fun close() {
        if (closed.get()) return
        runBlocking { closeAsync() }
    }
}

/**
 * Isolated per-session [KoinApplication] holder that keeps standalone host singletons completely
 * out of Koin's static `GlobalContext`.
 */
private class IsolatedKoinHolder(
    private val koinApplication: KoinApplication
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    val koin: Koin
        get() = koinApplication.koin

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            koinApplication.close()
        }
    }
}

/**
 * Headless [SettingsPersistence] wired directly to [SystemConfig] without touching Koin `GlobalContext`
 * or desktop AWT APIs.
 */
private class IsolatedSettingsPersistence(
    private val systemConfig: SystemConfig,
    override val isTransient: Boolean
) : SettingsPersistence {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val settingsDirPath: String by lazy { systemConfig.getAppDataDir() }
    private val settingsFile: Path by lazy { Path("$settingsDirPath/${systemConfig.SETTINGS_FILE_NAME}") }

    override fun getSettingsDir(): String = settingsDirPath

    override fun getJobsDir(): String {
        val jobsDirPath = "$settingsDirPath/${systemConfig.JOBS_DIR_NAME}"
        val jobsDir = Path(jobsDirPath)
        if (!SystemFileSystem.exists(jobsDir)) {
            SystemFileSystem.createDirectories(jobsDir)
        }
        return jobsDirPath
    }

    override suspend fun load(): AppSettings = withContext(Dispatchers.IO) {
        if (isTransient) {
            Logger.i { "IsolatedSettingsPersistence: Transient mode active, returning default AppSettings" }
            return@withContext AppSettings()
        }
        try {
            if (SystemFileSystem.exists(settingsFile)) {
                val content = SystemFileSystem.source(settingsFile).buffered().use { it.readString() }
                if (content.isBlank()) AppSettings() else json.decodeFromString<AppSettings>(content)
            } else {
                AppSettings()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.e(t) { "IsolatedSettingsPersistence: Error loading settings" }
            AppSettings()
        }
    }

    override suspend fun save(settings: AppSettings) = withContext(Dispatchers.IO) {
        if (isTransient) {
            Logger.d { "IsolatedSettingsPersistence: Transient mode active, disk save suppressed" }
            return@withContext
        }
        try {
            val content = json.encodeToString(AppSettings.serializer(), settings)
            writeTextAtomically(File(settingsFile.toString()), content)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.e(t) { "IsolatedSettingsPersistence: Error saving settings" }
        }
    }

    override fun openLogFolder() {
        Logger.d { "IsolatedSettingsPersistence: openLogFolder is unavailable in headless mode" }
    }

    override fun openLatestLog() {
        Logger.d { "IsolatedSettingsPersistence: openLatestLog is unavailable in headless mode" }
    }
}

private class HeadlessNotificationService(
    private val sink: ((String) -> Unit)? = null
) : NotificationService {
    override val history: StateFlow<List<NotificationRecord>> = MutableStateFlow(emptyList())
    override val events: SharedFlow<NotificationEvent> = MutableSharedFlow()

    override fun notify(title: String, message: String, type: NotificationType) {
        Logger.i { "[$type] $title: $message" }
        sink?.invoke("[$type] $title: $message")
    }

    override fun toast(message: String, isNotification: Boolean) {
        Logger.i { "[Toast] $message" }
        sink?.invoke("[Toast] $message")
    }

    override fun toast(message: LocalizedString, isNotification: Boolean) {
        Logger.i { "[Toast] $message" }
        sink?.invoke("[Toast] $message")
    }

    override fun clearHistory() {}
    override fun removeHistoryItem(id: String) {}
}

/**
 * Implements the Hybrid Auto-Attach state machine for PluginToolkit clients.
 *
 * When another instance (Desktop App, Daemon, or another CLI invocation) already holds
 * `.lock`, connects to its authenticated loopback JSON-RPC 2.0 server. Otherwise acquires
 * `.lock` as [LockOwnerType.CLI], boots an isolated headless `koinApplication` runtime
 * (never registering host singletons in Koin `GlobalContext`), and exposes a short-lived
 * [LocalJsonRpcServer] for the lifetime of the session so concurrent CLI commands or a newly
 * opened Desktop App can inspect status cleanly.
 */
object ToolkitClientConnector {

    private const val RETRY_DELAY_MS = 250L
    private const val SETTINGS_LOAD_TIMEOUT_MS = 5000L
    private const val MILLIS_PER_SECOND = 1000L

    suspend fun connect(options: ConnectionOptions): ConnectedToolkitSession {
        return connectWithHooks(options)
    }

    internal suspend fun connectWithHooks(
        options: ConnectionOptions,
        afterKoinCreated: suspend (Koin) -> Unit = {}
    ): ConnectedToolkitSession {
        val appDataDir = File(options.systemConfig.getAppDataDir())
        return when (options.mode) {
            ConnectionMode.ATTACH_ONLY -> connectAttachedOnly(appDataDir, options)
            ConnectionMode.STANDALONE -> startStandalone(appDataDir, options, afterKoinCreated)
            ConnectionMode.AUTO -> connectAuto(appDataDir, options, afterKoinCreated)
        }
    }

    private fun connectAttachedOnly(appDataDir: File, options: ConnectionOptions): ConnectedToolkitSession {
        val running = AppLockManager.probeRunningInstance(appDataDir, options.systemConfig.LOCK_FILE_NAME)
            ?: throw ToolkitException(
                ToolkitErrorCode.IPC_ERROR,
                "No running PluginToolkit instance found to attach to in '${appDataDir.absolutePath}'."
            )
        val port = running.ipcPort
            ?: throw ToolkitException(ToolkitErrorCode.IPC_ERROR, "Running instance (PID=${running.pid}) does not expose an IPC port.")
        val token = running.ipcToken
            ?: throw ToolkitException(ToolkitErrorCode.IPC_ERROR, "Running instance (PID=${running.pid}) is missing an IPC token.")

        val remote = RemoteJsonRpcToolkitClient.connect(
            port = port,
            token = token,
            clientName = options.clientName,
            clientVersion = options.clientVersion
        )
        Logger.i { "ToolkitClientConnector: Attached to ${running.ownerType} instance (PID=${running.pid}, port=$port)" }
        return ConnectedToolkitSession(
            client = remote,
            isAttached = true,
            hostPid = running.pid,
            hostOwnerType = running.ownerType,
            cleanup = { remote.close() }
        )
    }

    private suspend fun connectAuto(
        appDataDir: File,
        options: ConnectionOptions,
        afterKoinCreated: suspend (Koin) -> Unit
    ): ConnectedToolkitSession {
        val deadlineMs = System.currentTimeMillis() + options.lockWaitSeconds.coerceAtLeast(0) * MILLIS_PER_SECOND

        while (true) {
            when (val lockResult = AppLockManager.acquireLock(
                lockDir = appDataDir,
                lockFileName = options.systemConfig.LOCK_FILE_NAME,
                ownerType = LockOwnerType.CLI
            )) {
                is LockResult.Acquired -> {
                    return startStandaloneWithHeldLock(
                        options = options,
                        releaseLockOnClose = true,
                        afterKoinCreated = afterKoinCreated
                    )
                }

                is LockResult.AlreadyRunning -> {
                    val port = lockResult.ipcPort
                    val token = lockResult.ipcToken
                    if (port != null && port > 0 && !token.isNullOrBlank()) {
                        val attached = runCatching {
                            RemoteJsonRpcToolkitClient.connect(
                                port = port,
                                token = token,
                                clientName = options.clientName,
                                clientVersion = options.clientVersion
                            )
                        }.getOrNull()

                        if (attached != null) {
                            Logger.i {
                                "ToolkitClientConnector: Auto-attached to ${lockResult.ownerType} " +
                                    "(PID=${lockResult.pid}, port=$port)"
                            }
                            return ConnectedToolkitSession(
                                client = attached,
                                isAttached = true,
                                hostPid = lockResult.pid,
                                hostOwnerType = lockResult.ownerType,
                                cleanup = { attached.close() }
                            )
                        }
                    }

                    if (System.currentTimeMillis() < deadlineMs) {
                        delay(RETRY_DELAY_MS)
                        continue
                    }

                    throw ToolkitException(
                        ToolkitErrorCode.IPC_ERROR,
                        "Another PluginToolkit instance (${lockResult.ownerType}, PID=${lockResult.pid}) " +
                            "holds the lock but is not reachable over IPC. Use --force-lock to override."
                    )
                }

                is LockResult.Error -> {
                    throw ToolkitException(
                        ToolkitErrorCode.IPC_ERROR,
                        "Failed to acquire single-instance lock: ${lockResult.message}",
                        cause = lockResult.throwable
                    )
                }
            }
        }
    }

    private suspend fun startStandalone(
        appDataDir: File,
        options: ConnectionOptions,
        afterKoinCreated: suspend (Koin) -> Unit
    ): ConnectedToolkitSession {
        val lockResult = if (options.forceLock) {
            AppLockManager.forceClearAndAcquire(appDataDir, options.systemConfig.LOCK_FILE_NAME, LockOwnerType.CLI)
        } else {
            AppLockManager.acquireLock(appDataDir, options.systemConfig.LOCK_FILE_NAME, LockOwnerType.CLI)
        }

        return when (lockResult) {
            is LockResult.Acquired -> startStandaloneWithHeldLock(
                options = options,
                releaseLockOnClose = true,
                afterKoinCreated = afterKoinCreated
            )
            is LockResult.AlreadyRunning -> throw ToolkitException(
                ToolkitErrorCode.CONFLICT,
                "Another PluginToolkit instance (${lockResult.ownerType}, PID=${lockResult.pid}) is already running. " +
                    "Omit --standalone to attach via IPC, or pass --force-lock to override."
            )
            is LockResult.Error -> throw ToolkitException(
                ToolkitErrorCode.IPC_ERROR,
                "Failed to acquire single-instance lock: ${lockResult.message}",
                cause = lockResult.throwable
            )
        }
    }

    private suspend fun startStandaloneWithHeldLock(
        options: ConnectionOptions,
        releaseLockOnClose: Boolean,
        afterKoinCreated: suspend (Koin) -> Unit
    ): ConnectedToolkitSession {
        val koinHolder = try {
            val isolatedApp = koinApplication {
                modules(
                    coroutineModule,
                    logicModule,
                    module {
                        single<SystemConfig> { options.systemConfig }
                        single<SettingsPersistence> {
                            IsolatedSettingsPersistence(
                                systemConfig = options.systemConfig,
                                isTransient = options.safeMode
                            )
                        }
                        single<NotificationService> { HeadlessNotificationService(options.notificationSink) }
                    }
                )
            }
            IsolatedKoinHolder(isolatedApp)
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                if (releaseLockOnClose) {
                    runCatching { AppLockManager.releaseLock() }
                }
            }
            if (t is CancellationException) throw t
            throw ToolkitException(ToolkitErrorCode.INTERNAL_ERROR, "Failed to initialize Koin: ${t.message}", cause = t)
        }

        var jobManager: JobManager? = null
        var timingHistoryRepository: TimingHistoryRepository? = null
        var rpcServer: LocalJsonRpcServer? = null

        return try {
            val koin = koinHolder.koin
            afterKoinCreated(koin)

            val settingsRepository = koin.get<SettingsRepository>()
            val pluginRegistry = koin.get<PluginRegistry>()
            val pluginManager = koin.get<PluginManager>()
            val resolvedJobManager = koin.get<JobManager>().also { jobManager = it }
            val resolvedTimingHistoryRepository = koin.getOrNull<TimingHistoryRepository>()
                .also { timingHistoryRepository = it }

            withTimeoutOrNull(SETTINGS_LOAD_TIMEOUT_MS) {
                settingsRepository.isLoaded.first { it }
            }

            when (options.initProfile) {
                StandaloneInitProfile.MINIMAL -> Unit
                StandaloneInitProfile.PLUGINS_METADATA -> {
                    pluginRegistry.initialize()
                    withTimeoutOrNull(SETTINGS_LOAD_TIMEOUT_MS) {
                        resolvedTimingHistoryRepository?.awaitLoaded()
                    }
                }
                StandaloneInitProfile.FULL_RUNTIME -> {
                    pluginRegistry.initialize()
                    withTimeoutOrNull(SETTINGS_LOAD_TIMEOUT_MS) {
                        resolvedTimingHistoryRepository?.awaitLoaded()
                    }
                    val candidates = pluginManager.installedPlugins.value.filter { plugin ->
                        plugin.isEnabled &&
                            plugin.isValidated &&
                            (options.targetPluginIds.isEmpty() || plugin.pkg in options.targetPluginIds)
                    }
                    candidates.forEach { plugin ->
                        runCatching { pluginManager.loadPlugin(plugin.pkg) }
                            .onFailure { Logger.w(it) { "Standalone init: failed to load plugin '${plugin.pkg}'" } }
                    }
                }
            }

            val inProcess = InProcessToolkitClient(
                systemConfig = options.systemConfig,
                settingsRepository = settingsRepository,
                pluginManager = pluginManager,
                pluginRegistry = pluginRegistry,
                jobManager = resolvedJobManager,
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
                ownerTypeProvider = { LockOwnerType.CLI.name },
                pidProvider = { AppLockManager.getCurrentLockPid() },
                pluginInstaller = koin.getOrNull(),
                pluginLifecycleCoordinator = koin.getOrNull(),
                timeEstimationService = koin.getOrNull(),
                timingHistoryRepository = resolvedTimingHistoryRepository
            )

            val resolvedRpcServer = LocalJsonRpcServer(inProcess, ownerType = LockOwnerType.CLI.name)
                .also { rpcServer = it }
            AppLockManager.setJsonRpcHandler(resolvedRpcServer)

            ConnectedToolkitSession(
                client = inProcess,
                isAttached = false,
                hostPid = AppLockManager.getCurrentLockPid(),
                hostOwnerType = LockOwnerType.CLI,
                cleanup = {
                    withContext(NonCancellable) {
                        runCatching { settingsRepository.flush() }
                        AppLockManager.setJsonRpcHandler(null)
                        runCatching { resolvedRpcServer.shutdown() }
                        runCatching { resolvedJobManager.stopAll() }
                        runCatching { resolvedJobManager.flushJobs() }
                        runCatching { resolvedTimingHistoryRepository?.flush() }
                        if (releaseLockOnClose) {
                            runCatching { AppLockManager.releaseLock() }
                        }
                        runCatching { koinHolder.close() }
                    }
                }
            )
        } catch (t: Throwable) {
            Logger.w(t) { "ToolkitClientConnector: Standalone initialization failed; rolling back lock and Koin runtime" }
            withContext(NonCancellable) {
                AppLockManager.setJsonRpcHandler(null)
                runCatching { rpcServer?.shutdown() }
                runCatching { jobManager?.stopAll() }
                runCatching { jobManager?.flushJobs() }
                runCatching { timingHistoryRepository?.flush() }
                if (releaseLockOnClose) {
                    runCatching { AppLockManager.releaseLock() }
                }
                runCatching { koinHolder.close() }
            }
            if (t is CancellationException) throw t
            if (t is ToolkitException) throw t
            throw ToolkitException(
                ToolkitErrorCode.INTERNAL_ERROR,
                "Failed to initialize standalone PluginToolkit session: ${t.message}",
                cause = t
            )
        }
    }
}
