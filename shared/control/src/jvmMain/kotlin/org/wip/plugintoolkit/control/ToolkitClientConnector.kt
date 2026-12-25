package org.wip.plugintoolkit.control

import co.touchlab.kermit.Logger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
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
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.io.File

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

    @Volatile
    private var closed = false

    suspend fun closeAsync() {
        if (closed) return
        closed = true
        cleanup()
    }

    override fun close() {
        if (closed) return
        kotlinx.coroutines.runBlocking { closeAsync() }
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
 * `.lock` as [LockOwnerType.CLI], boots a scoped headless Koin runtime, and exposes a
 * short-lived [LocalJsonRpcServer] for the lifetime of the session so concurrent CLI
 * commands or a newly opened Desktop App can inspect status cleanly.
 */
object ToolkitClientConnector {

    private const val RETRY_DELAY_MS = 250L
    private const val SETTINGS_LOAD_TIMEOUT_MS = 5000L

    suspend fun connect(options: ConnectionOptions): ConnectedToolkitSession {
        val appDataDir = File(options.systemConfig.getAppDataDir())
        return when (options.mode) {
            ConnectionMode.ATTACH_ONLY -> connectAttachedOnly(appDataDir, options)
            ConnectionMode.STANDALONE -> startStandalone(appDataDir, options)
            ConnectionMode.AUTO -> connectAuto(appDataDir, options)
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

    private suspend fun connectAuto(appDataDir: File, options: ConnectionOptions): ConnectedToolkitSession {
        val deadlineMs = System.currentTimeMillis() + options.lockWaitSeconds.coerceAtLeast(0) * 1000L

        while (true) {
            when (val lockResult = AppLockManager.acquireLock(
                lockDir = appDataDir,
                lockFileName = options.systemConfig.LOCK_FILE_NAME,
                ownerType = LockOwnerType.CLI
            )) {
                is LockResult.Acquired -> {
                    return startStandaloneWithHeldLock(options, releaseLockOnClose = true)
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

    private suspend fun startStandalone(appDataDir: File, options: ConnectionOptions): ConnectedToolkitSession {
        val lockResult = if (options.forceLock) {
            AppLockManager.forceClearAndAcquire(appDataDir, options.systemConfig.LOCK_FILE_NAME, LockOwnerType.CLI)
        } else {
            AppLockManager.acquireLock(appDataDir, options.systemConfig.LOCK_FILE_NAME, LockOwnerType.CLI)
        }

        return when (lockResult) {
            is LockResult.Acquired -> startStandaloneWithHeldLock(options, releaseLockOnClose = true)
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
        releaseLockOnClose: Boolean
    ): ConnectedToolkitSession {
        var startedKoinLocally = false
        if (GlobalContext.getOrNull() != null) {
            stopKoin()
        }

        val koinApp = try {
            startKoin {
                modules(
                    coroutineModule,
                    module {
                        single<SystemConfig> { options.systemConfig }
                        single<SettingsPersistence> { JvmSettingsPersistence(isTransient = options.safeMode) }
                        single<NotificationService> { HeadlessNotificationService(options.notificationSink) }
                    },
                    logicModule
                )
            }.also { startedKoinLocally = true }
        } catch (t: Throwable) {
            if (releaseLockOnClose) AppLockManager.releaseLock()
            throw ToolkitException(ToolkitErrorCode.INTERNAL_ERROR, "Failed to initialize Koin: ${t.message}", cause = t)
        }

        val koin = koinApp.koin
        val settingsRepository = koin.get<SettingsRepository>()
        val pluginRegistry = koin.get<PluginRegistry>()
        val pluginManager = koin.get<PluginManager>()
        val jobManager = koin.get<JobManager>()

        withTimeoutOrNull(SETTINGS_LOAD_TIMEOUT_MS) {
            settingsRepository.isLoaded.first { it }
        }

        when (options.initProfile) {
            StandaloneInitProfile.MINIMAL -> Unit
            StandaloneInitProfile.PLUGINS_METADATA -> {
                pluginRegistry.initialize()
            }
            StandaloneInitProfile.FULL_RUNTIME -> {
                pluginRegistry.initialize()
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
            jobManager = jobManager,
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
            pidProvider = { AppLockManager.getCurrentLockPid() }
        )

        val rpcServer = LocalJsonRpcServer(inProcess, ownerType = LockOwnerType.CLI.name)
        AppLockManager.setJsonRpcHandler(rpcServer)

        return ConnectedToolkitSession(
            client = inProcess,
            isAttached = false,
            hostPid = AppLockManager.getCurrentLockPid(),
            hostOwnerType = LockOwnerType.CLI,
            cleanup = {
                runCatching { settingsRepository.flush() }
                AppLockManager.setJsonRpcHandler(null)
                runCatching { rpcServer.shutdown() }
                runCatching { jobManager.stopAll() }
                if (releaseLockOnClose) {
                    AppLockManager.releaseLock()
                }
                if (startedKoinLocally) {
                    runCatching { stopKoin() }
                }
            }
        )
    }
}
