package org.wip.plugintoolkit

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.wip.plugintoolkit.control.rpc.AdminRpcAuthorizer
import org.wip.plugintoolkit.control.rpc.AdminRpcRequestContext
import org.wip.plugintoolkit.control.rpc.LocalJsonRpcServer
import org.wip.plugintoolkit.core.logging.FileLogWriter
import org.wip.plugintoolkit.core.notification.JvmNotificationService
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.core.utils.CrashDetector
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.core.utils.LockResult
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.awt.GraphicsEnvironment
import java.awt.KeyboardFocusManager
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import javax.swing.WindowConstants
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal const val FLAG_ALLOW_ADMIN_RPC = "--allow-admin-rpc"
internal const val PROP_ALLOW_ADMIN_RPC = "plugintoolkit.ipc.allowAdminRpc"
internal const val UNCAUGHT_LOG_FLUSH_TIMEOUT_MS = 1_500L

private const val ADMIN_RPC_PARAM_MAX_LEN = 120
private const val ADMIN_RPC_PARAM_MAX_ENTRIES = 6
private const val SETTINGS_FLUSH_TIMEOUT_MS = 3_000L
private const val JOBS_STOP_TIMEOUT_MS = 5_000L
private const val JOBS_FLUSH_TIMEOUT_MS = 3_000L
private const val TIMING_HISTORY_FLUSH_TIMEOUT_MS = 3_000L
private const val NOTIFICATIONS_FLUSH_TIMEOUT_MS = 2_000L
private const val LOGS_CLOSE_TIMEOUT_MS = 1_500L
private const val LOGS_FLUSH_TIMEOUT_MS = 2_000L
private const val TOTAL_SHUTDOWN_TIMEOUT_MS = 10_000L

/**
 * Uncaught thread/EDT exception handler that logs fatal errors via Kermit, performs a bounded
 * fsync flush of the active [FileLogWriter], and chains to any previously installed handler.
 */
internal class DesktopUncaughtExceptionHandler(
    private val fileLogWriterProvider: () -> FileLogWriter?,
    internal val previousHandler: Thread.UncaughtExceptionHandler?,
    private val flushTimeoutMs: Long = UNCAUGHT_LOG_FLUSH_TIMEOUT_MS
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
                Logger.e(throwable) { "Fatal uncaught exception on thread '${thread.name}'" }
            }
            runCatching {
                fileLogWriterProvider()?.flushBlocking(timeoutMs = flushTimeoutMs, syncToDisk = true)
            }
        } finally {
            handling.set(false)
        }
        previousHandler?.uncaughtException(thread, throwable)
    }
}

/**
 * Installs [DesktopUncaughtExceptionHandler] as the JVM default uncaught exception handler,
 * unwrapping any existing wrapper instance so repeated installations never double-chain.
 */
internal fun installDesktopUncaughtExceptionHandler(
    fileLogWriterProvider: () -> FileLogWriter?,
    flushTimeoutMs: Long = UNCAUGHT_LOG_FLUSH_TIMEOUT_MS
): DesktopUncaughtExceptionHandler {
    val current = Thread.getDefaultUncaughtExceptionHandler()
    val previous = if (current is DesktopUncaughtExceptionHandler) current.previousHandler else current
    val handler = DesktopUncaughtExceptionHandler(
        fileLogWriterProvider = fileLogWriterProvider,
        previousHandler = previous,
        flushTimeoutMs = flushTimeoutMs
    )
    Thread.setDefaultUncaughtExceptionHandler(handler)
    return handler
}

/**
 * Isolated holder for the Desktop host [KoinApplication], keeping host singletons out of Koin's
 * static `GlobalContext` so in-process plugins cannot look up host services globally (`SEC-03`).
 */
internal class DesktopKoinHolder(
    val koinApplication: KoinApplication
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    val koin: Koin
        get() = koinApplication.koin

    val isClosed: Boolean
        get() = closed.get()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            koinApplication.close()
        }
    }
}

/**
 * Resolves whether administrative JSON-RPC mutations were explicitly opted in at launch via
 * [FLAG_ALLOW_ADMIN_RPC] or JVM system property [PROP_ALLOW_ADMIN_RPC].
 */
internal fun resolveAllowAdminRpcOptIn(
    args: Array<String>,
    systemPropertyProvider: (String) -> String? = System::getProperty
): Boolean {
    if (args.contains(FLAG_ALLOW_ADMIN_RPC)) return true
    return systemPropertyProvider(PROP_ALLOW_ADMIN_RPC)?.trim()?.equals("true", ignoreCase = true) == true
}

/**
 * Desktop [AdminRpcAuthorizer] gating high-risk IPC administrative operations (`plugin.installLocal`,
 * `settings.set`, `settings.fileAccessSet`, `plugin.settingsGet(revealSecrets=true)`).
 *
 * - When [explicitOptIn] is `true`, permits the request and records an audit log entry.
 * - Otherwise, prompts the user interactively via a serialized Swing confirmation dialog defaulting
 *   to "Deny", and fails closed (`false`) in headless environments or on any prompt failure.
 */
internal class DesktopAdminRpcAuthorizer(
    private val explicitOptIn: Boolean = false,
    private val isHeadlessProvider: () -> Boolean = GraphicsEnvironment::isHeadless,
    private val onBeforePrompt: () -> Unit = {},
    private val promptUser: suspend (AdminRpcRequestContext, String) -> Boolean = ::showSwingAdminPrompt
) : AdminRpcAuthorizer {

    private val promptMutex = Mutex()

    override suspend fun authorize(context: AdminRpcRequestContext): Boolean {
        if (explicitOptIn) {
            Logger.w {
                "AdminRpcAuthorizer: Explicitly opted-in admin RPC '${context.method}' " +
                    "permitted for client '${context.clientName}' (v${context.clientVersion})"
            }
            return true
        }

        if (isHeadlessProvider()) {
            Logger.w {
                "AdminRpcAuthorizer: Denied admin RPC '${context.method}' from '${context.clientName}' " +
                    "because no interactive GUI is available (headless mode)"
            }
            return false
        }

        return promptMutex.withLock {
            val summary = formatAdminRpcSummary(context)
            val allowed = try {
                onBeforePrompt()
                promptUser(context, summary)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Logger.e(t) {
                    "AdminRpcAuthorizer: Confirmation prompt failed for '${context.method}'; failing closed"
                }
                false
            }
            if (allowed) {
                Logger.i {
                    "AdminRpcAuthorizer: User approved admin RPC '${context.method}' " +
                        "from client '${context.clientName}'"
                }
            } else {
                Logger.w {
                    "AdminRpcAuthorizer: User denied admin RPC '${context.method}' " +
                        "from client '${context.clientName}'"
                }
            }
            allowed
        }
    }

    companion object {
        private val SENSITIVE_PARAM_TOKENS = setOf(
            "token",
            "secret",
            "password",
            "passwd",
            "apikey",
            "api_key",
            "privatekey",
            "private_key",
            "secretkey",
            "secret_key",
            "accesskey",
            "access_key",
            "credential"
        )

        private fun isSensitiveParam(key: String, value: JsonElement): Boolean {
            // Never redact boolean intent flags such as `revealSecrets = true` — the user must see
            // that the client is asking to reveal secrets.
            if (value is JsonPrimitive && value.booleanOrNull != null) return false
            val lowerKey = key.lowercase()
            return SENSITIVE_PARAM_TOKENS.any { lowerKey.contains(it) }
        }

        internal fun formatAdminRpcSummary(context: AdminRpcRequestContext): String {
            val paramsText = summarizeParams(context.params)
            return buildString {
                append("A local IPC client is requesting a privileged administrative action:\n\n")
                append("Client: ").append(context.clientName)
                if (context.clientVersion.isNotBlank()) {
                    append(" (v").append(context.clientVersion).append(")")
                }
                append("\nOperation: ").append(context.method)
                if (paramsText.isNotEmpty()) {
                    append("\nParameters:\n").append(paramsText)
                }
                append("\n\nDo you want to allow this operation?")
            }
        }

        private fun summarizeParams(params: JsonObject): String {
            if (params.isEmpty()) return ""
            val entries = params.entries.take(ADMIN_RPC_PARAM_MAX_ENTRIES).map { (key, value) ->
                val renderedValue = if (isSensitiveParam(key, value)) {
                    "<redacted>"
                } else {
                    val raw = value.toString()
                    if (raw.length > ADMIN_RPC_PARAM_MAX_LEN) {
                        raw.take(ADMIN_RPC_PARAM_MAX_LEN) + "..."
                    } else {
                        raw
                    }
                }
                "  - $key = $renderedValue"
            }
            val overflow = if (params.size > ADMIN_RPC_PARAM_MAX_ENTRIES) {
                "\n  ... (${params.size - ADMIN_RPC_PARAM_MAX_ENTRIES} more)"
            } else {
                ""
            }
            return entries.joinToString("\n") + overflow
        }

        private suspend fun showSwingAdminPrompt(
            context: AdminRpcRequestContext,
            message: String
        ): Boolean = withContext(Dispatchers.IO) {
            var approved = false
            val showDialog = Runnable {
                val allowOption = "Allow"
                val denyOption = "Deny"
                val optionPane = JOptionPane(
                    message,
                    JOptionPane.WARNING_MESSAGE,
                    JOptionPane.DEFAULT_OPTION,
                    null,
                    arrayOf(allowOption, denyOption),
                    denyOption
                )
                val parentWindow = runCatching {
                    KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
                }.getOrNull()
                val dialog = optionPane.createDialog(
                    parentWindow,
                    "Authorize IPC Admin Request (${context.method})"
                )
                try {
                    dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
                    dialog.isAlwaysOnTop = true
                    dialog.toFront()
                    dialog.isVisible = true
                    approved = (optionPane.value == allowOption)
                } finally {
                    dialog.dispose()
                }
            }
            if (SwingUtilities.isEventDispatchThread()) {
                showDialog.run()
            } else {
                SwingUtilities.invokeAndWait(showDialog)
            }
            approved
        }
    }
}

/**
 * Synchronizes the Desktop single-instance lock with the embedded [LocalJsonRpcServer] so
 * dynamically toggling `singleInstanceLock` in settings never leaves a dangling RPC server
 * registered or silently ignores [LockResult.AlreadyRunning] (`REL-26`).
 */
internal class DesktopControlPlaneManager(
    private val serverFactory: () -> LocalJsonRpcServer,
    private val isLockAcquired: () -> Boolean = AppLockManager::isLockAcquired,
    private val acquireLock: (File) -> LockResult = { dir ->
        AppLockManager.acquireLock(dir, ownerType = LockOwnerType.DESKTOP)
    },
    private val releaseLock: () -> Unit = AppLockManager::releaseLock,
    private val setJsonRpcHandler: (AppLockManager.JsonRpcConnectionHandler?) -> Unit = AppLockManager::setJsonRpcHandler,
    private val currentIpcPort: () -> Int? = AppLockManager::getCurrentIpcPort,
    private val onAlreadyRunning: (LockResult.AlreadyRunning) -> Unit = {}
) {
    private val lock = Any()

    @Volatile
    private var activeServer: LocalJsonRpcServer? = null

    val isServerActive: Boolean
        get() = activeServer != null

    /**
     * Synchronizes lock ownership and JSON-RPC server registration with [singleInstanceEnabled].
     */
    fun syncSingleInstanceState(singleInstanceEnabled: Boolean, appDataDir: File) {
        synchronized(lock) {
            if (singleInstanceEnabled) {
                val hasLock = if (isLockAcquired()) {
                    true
                } else {
                    when (val result = acquireLock(appDataDir)) {
                        is LockResult.Acquired -> {
                            Logger.i { "ControlPlane: Single-instance lock acquired dynamically" }
                            true
                        }
                        is LockResult.AlreadyRunning -> {
                            Logger.w {
                                "ControlPlane: Cannot enable single-instance lock dynamically; another " +
                                    "${result.ownerType} instance (PID=${result.pid}) already holds the lock"
                            }
                            onAlreadyRunning(result)
                            false
                        }
                        is LockResult.Error -> {
                            Logger.e(result.throwable) {
                                "ControlPlane: Failed to acquire single-instance lock dynamically: ${result.message}"
                            }
                            false
                        }
                    }
                }

                if (hasLock) {
                    if (activeServer == null) {
                        val server = serverFactory()
                        activeServer = server
                        setJsonRpcHandler(server)
                        Logger.i {
                            "ControlPlane: Local JSON-RPC 2.0 server registered on IPC port ${currentIpcPort()}"
                        }
                    }
                } else {
                    shutdownServerLocked()
                }
            } else {
                shutdownServerLocked()
                if (isLockAcquired()) {
                    releaseLock()
                    Logger.i { "ControlPlane: Released single-instance lock and stopped JSON-RPC server" }
                }
            }
        }
    }

    /**
     * Registers the JSON-RPC server if the single-instance lock is already held at startup.
     */
    fun attachIfLockAcquired() {
        synchronized(lock) {
            if (isLockAcquired() && activeServer == null) {
                val server = serverFactory()
                activeServer = server
                setJsonRpcHandler(server)
                Logger.i {
                    "ControlPlane: Local JSON-RPC 2.0 server registered on IPC port ${currentIpcPort()}"
                }
            }
        }
    }

    /**
     * Unregisters and shuts down the active JSON-RPC server without altering lock state.
     */
    fun shutdownServer() {
        synchronized(lock) {
            shutdownServerLocked()
        }
    }

    private fun shutdownServerLocked() {
        setJsonRpcHandler(null)
        val server = activeServer
        activeServer = null
        if (server != null) {
            runCatching { server.shutdown() }
                .onFailure { Logger.w(it) { "ControlPlane: Error shutting down LocalJsonRpcServer" } }
        }
    }
}

/**
 * Coordinates idempotent, bounded, [NonCancellable] graceful shutdown for the Desktop application
 * so debounced settings reach disk, running jobs stop cleanly, plugins unload and close JAR
 * classloaders, coroutine scopes cancel, locks release, and the isolated Koin container closes (`REL-26`).
 */
internal class DesktopShutdownCoordinator(
    private val flushSettings: suspend () -> Unit,
    private val stopJobs: suspend () -> Unit,
    private val flushJobs: suspend () -> Unit = {},
    private val flushTimingHistory: suspend () -> Unit = {},
    private val flushNotifications: suspend () -> Unit = {},
    private val shutdownPlugins: () -> Unit,
    private val unloadAllPlugins: () -> Unit,
    private val shutdownControlPlane: () -> Unit,
    private val clearActivationHandlers: () -> Unit,
    private val flushLogs: suspend () -> Unit = {},
    private val cancelScopes: () -> Unit,
    private val releaseLock: () -> Unit,
    private val closeKoin: () -> Unit,
    private val recordCleanShutdown: () -> Unit,
    private val settingsFlushTimeoutMs: Long = SETTINGS_FLUSH_TIMEOUT_MS,
    private val jobsStopTimeoutMs: Long = JOBS_STOP_TIMEOUT_MS,
    private val jobsFlushTimeoutMs: Long = JOBS_FLUSH_TIMEOUT_MS,
    private val timingHistoryFlushTimeoutMs: Long = TIMING_HISTORY_FLUSH_TIMEOUT_MS,
    private val notificationsFlushTimeoutMs: Long = NOTIFICATIONS_FLUSH_TIMEOUT_MS,
    private val logsFlushTimeoutMs: Long = LOGS_FLUSH_TIMEOUT_MS,
    private val totalTimeoutMs: Long = TOTAL_SHUTDOWN_TIMEOUT_MS
) {
    private class ShutdownInProgressElement(
        val coordinator: DesktopShutdownCoordinator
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
     * Executes graceful shutdown exactly once inside [NonCancellable] with bounded timeouts.
     * Concurrent callers (e.g., a JVM shutdown hook racing with UI disposal) await completion of
     * the in-flight shutdown up to [totalTimeoutMs] rather than returning prematurely while
     * settings or jobs are still being finalized.
     */
    suspend fun shutdownAsync(onBeforeScopeCancel: () -> Unit = {}) {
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
                Logger.i { "Shutdown: Starting graceful desktop application shutdown" }
                val completedWithinBudget = withTimeoutOrNull(totalTimeoutMs) {
                    runStep("clearActivationHandlers") { clearActivationHandlers() }
                    runStep("shutdownControlPlane") { shutdownControlPlane() }

                    val flushed = withTimeoutOrNull(settingsFlushTimeoutMs) {
                        runStep("flushSettings") { flushSettings() }
                        true
                    }
                    if (flushed == null) {
                        Logger.w { "Shutdown: Timed out flushing settings after ${settingsFlushTimeoutMs}ms" }
                    }

                    val jobsStopped = withTimeoutOrNull(jobsStopTimeoutMs) {
                        runStep("stopJobs") { stopJobs() }
                        true
                    }
                    if (jobsStopped == null) {
                        Logger.w { "Shutdown: Timed out stopping jobs after ${jobsStopTimeoutMs}ms" }
                    }

                    val jobsFlushed = withTimeoutOrNull(jobsFlushTimeoutMs) {
                        runStep("flushJobs") { flushJobs() }
                        true
                    }
                    if (jobsFlushed == null) {
                        Logger.w { "Shutdown: Timed out flushing jobs after ${jobsFlushTimeoutMs}ms" }
                    }

                    val timingHistoryFlushed = withTimeoutOrNull(timingHistoryFlushTimeoutMs) {
                        runStep("flushTimingHistory") { flushTimingHistory() }
                        true
                    }
                    if (timingHistoryFlushed == null) {
                        Logger.w {
                            "Shutdown: Timed out flushing timing history after ${timingHistoryFlushTimeoutMs}ms"
                        }
                    }

                    val notificationsFlushed = withTimeoutOrNull(notificationsFlushTimeoutMs) {
                        runStep("flushNotifications") { flushNotifications() }
                        true
                    }
                    if (notificationsFlushed == null) {
                        Logger.w { "Shutdown: Timed out flushing notification history after ${notificationsFlushTimeoutMs}ms" }
                    }

                    runStep("shutdownPlugins") { shutdownPlugins() }
                    runStep("unloadAllPlugins") { unloadAllPlugins() }
                    runStep("onBeforeScopeCancel") { onBeforeScopeCancel() }
                    true
                }

                if (completedWithinBudget == null) {
                    Logger.w { "Shutdown: Total graceful shutdown budget (${totalTimeoutMs}ms) exceeded; finalizing teardown" }
                }

                // Release lock, record clean shutdown, and emit the final teardown log BEFORE
                // closing FileLogWriter and cancelling loomScope/Koin so final lines reach disk.
                runStep("releaseLock") { releaseLock() }
                runStep("recordCleanShutdown") { recordCleanShutdown() }
                Logger.i { "Shutdown: Desktop application teardown complete" }
                val logsFlushed = withTimeoutOrNull(logsFlushTimeoutMs) {
                    runStep("flushLogs") { flushLogs() }
                    true
                }
                if (logsFlushed == null) {
                    Logger.w { "Shutdown: Timed out flushing file logs after ${logsFlushTimeoutMs}ms" }
                }
                runStep("cancelScopes") { cancelScopes() }
                runStep("closeKoin") { closeKoin() }
            } finally {
                completion.complete(Unit)
            }
        }
    }

    /**
     * Blocking convenience wrapper for AWT/Compose disposal callbacks and JVM shutdown hooks.
     */
    fun shutdownBlocking(onBeforeScopeCancel: () -> Unit = {}) {
        if (completion.isCompleted || blockingReentrancy.get()) return
        blockingReentrancy.set(true)
        try {
            runBlocking {
                shutdownAsync(onBeforeScopeCancel = onBeforeScopeCancel)
            }
        } finally {
            blockingReentrancy.set(false)
        }
    }

    private inline fun runStep(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Logger.e(t) { "Shutdown: Error during step '$name'" }
        }
    }

    companion object {
        fun forDesktopRuntime(
            koinHolder: DesktopKoinHolder,
            settingsRepository: SettingsRepository,
            jobManager: JobManager,
            pluginManager: PluginManager,
            appScope: CoroutineScope,
            loomScope: CoroutineScope,
            controlPlaneManager: DesktopControlPlaneManager,
            clearActivationHandlers: () -> Unit,
            notificationService: NotificationService? = null,
            fileLogWriter: FileLogWriter? = null,
            timingHistoryRepository: TimingHistoryRepository? = koinHolder.koin.getOrNull()
        ): DesktopShutdownCoordinator = DesktopShutdownCoordinator(
            flushSettings = { settingsRepository.flush() },
            stopJobs = { jobManager.stopAll() },
            flushJobs = { jobManager.flushJobs() },
            flushTimingHistory = { timingHistoryRepository?.flush() },
            flushNotifications = { (notificationService as? JvmNotificationService)?.flushHistory() },
            shutdownPlugins = { pluginManager.shutdown() },
            unloadAllPlugins = { PluginLoader.unloadAll() },
            shutdownControlPlane = { controlPlaneManager.shutdownServer() },
            clearActivationHandlers = clearActivationHandlers,
            flushLogs = {
                fileLogWriter?.closeBlocking(timeoutMs = LOGS_CLOSE_TIMEOUT_MS, syncToDisk = true)
            },
            cancelScopes = {
                runCatching { appScope.cancel() }
                runCatching { loomScope.cancel() }
            },
            releaseLock = { AppLockManager.releaseLock() },
            closeKoin = { koinHolder.close() },
            recordCleanShutdown = { CrashDetector.recordCleanShutdown() }
        )
    }
}
