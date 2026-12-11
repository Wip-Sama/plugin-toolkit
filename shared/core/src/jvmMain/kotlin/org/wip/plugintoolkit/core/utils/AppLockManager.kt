package org.wip.plugintoolkit.core.utils

import co.touchlab.kermit.Logger
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.UUID

/**
 * Result of attempting to acquire the single-instance application lock.
 */
sealed interface LockResult {
    /** The lock was successfully acquired. */
    data object Acquired : LockResult

    /** Another instance is actively running and holds the lock. */
    data class AlreadyRunning(
        val pid: Long?,
        val timestamp: Long?,
        val lockFile: File,
        val ipcPort: Int? = null,
        val ipcToken: String? = null
    ) : LockResult

    /** An error occurred while evaluating the lock. */
    data class Error(val message: String, val throwable: Throwable? = null) : LockResult
}

/**
 * Manages the single-instance application lock via an OS-level file lock on `.lock`
 * and a loopback-only IPC socket so secondary launches can ask the running instance
 * to restore and focus its window instead of showing an error dialog.
 *
 * Prevents multiple instances of PluginToolkit from spawning simultaneously,
 * protecting internal configs, databases, and caches from concurrency corruption.
 */
object AppLockManager {
    private const val IPC_COMMAND_ACTIVATE = "ACTIVATE"
    private const val IPC_RESPONSE_OK = "OK"
    private const val IPC_CONNECT_TIMEOUT_MS = 1000
    private const val IPC_READ_TIMEOUT_MS = 1000
    private const val IPC_SERVER_BACKLOG = 8
    private const val LOCK_INFO_SUFFIX = ".info"

    private var randomAccessFile: RandomAccessFile? = null
    private var fileChannel: FileChannel? = null
    private var fileLock: FileLock? = null
    private var activeLockFile: File? = null
    private var activeInfoFile: File? = null
    private var shutdownHookThread: Thread? = null
    private var currentPid: Long? = null
    private var currentTimestamp: Long? = null
    private var ipcServerSocket: ServerSocket? = null
    private var ipcListenerThread: Thread? = null
    private var currentIpcPort: Int? = null
    private var currentIpcToken: String? = null

    @Volatile
    private var activationHandler: (() -> Unit)? = null

    @Volatile
    private var pendingActivation: Boolean = false

    fun getCurrentLockPid(): Long? = currentPid
    fun getCurrentLockTimestamp(): Long? = currentTimestamp
    fun getCurrentIpcPort(): Int? = currentIpcPort

    /**
     * Registers the callback invoked when a secondary instance signals this instance to
     * restore and focus its window. If an activation signal arrived before registration,
     * the handler is invoked immediately.
     */
    fun setActivationHandler(handler: (() -> Unit)?) {
        activationHandler = handler
        if (handler != null && pendingActivation) {
            pendingActivation = false
            Logger.i { "AppLockManager: Delivering deferred activation signal to newly registered handler" }
            handler()
        }
    }

    /**
     * Attempts to acquire an exclusive lock on the application lock file.
     *
     * @param lockDir The directory where the lock file is placed (e.g., app data folder).
     * @param lockFileName The name of the lock file (default: `.lock`).
     * @return [LockResult] indicating whether the lock was acquired or held by another instance.
     */
    @Synchronized
    fun acquireLock(lockDir: File, lockFileName: String = ".lock"): LockResult {
        try {
            if (!lockDir.exists()) {
                lockDir.mkdirs()
            }
            val targetFile = File(lockDir, lockFileName)
            val infoFile = File(lockDir, "$lockFileName$LOCK_INFO_SUFFIX")

            val existingInfo = readLockMetadata(infoFile, targetFile)

            val raf = RandomAccessFile(targetFile, "rw")
            val channel = raf.channel

            val lock = try {
                channel.tryLock()
            } catch (e: OverlappingFileLockException) {
                null
            } catch (e: Exception) {
                null
            }

            if (lock != null && lock.isValid) {
                // We got the lock!
                activeLockFile = targetFile
                activeInfoFile = infoFile
                randomAccessFile = raf
                fileChannel = channel
                fileLock = lock

                val pid = try {
                    ProcessHandle.current().pid()
                } catch (t: Throwable) {
                    0L
                }
                val timestamp = System.currentTimeMillis()
                val token = UUID.randomUUID().toString()
                val port = startIpcServer(token)

                // Overwrite locked file with PID and timestamp for backwards compatibility
                channel.truncate(0)
                val lockContent = "$pid\n$timestamp\n"
                raf.write(lockContent.toByteArray(Charsets.UTF_8))
                channel.force(true)

                // Write unlocked sibling metadata file so secondary instances on Windows
                // can read PID and loopback IPC details without hitting mandatory lock errors
                writeLockMetadata(infoFile, pid, timestamp, port, token)

                this.currentPid = pid
                this.currentTimestamp = timestamp
                this.currentIpcPort = port
                this.currentIpcToken = token

                registerShutdownHook()
                Logger.i { "AppLockManager: Successfully acquired lock on ${targetFile.absolutePath} (PID=$pid, ipcPort=$port)" }
                return LockResult.Acquired
            } else {
                // Lock held by another process
                raf.close()

                // If existing PID is known, verify if process is still alive
                val existingPid = existingInfo.pid
                if (existingPid != null && existingPid > 0) {
                    val isAlive = try {
                        ProcessHandle.of(existingPid).map { it.isAlive }.orElse(false)
                    } catch (t: Throwable) {
                        true // Assume alive if inspection fails
                    }

                    if (!isAlive) {
                        Logger.w { "AppLockManager: Stale lock detected (PID $existingPid is not alive). Reclaiming lock." }
                        clearLockFileOnly(targetFile)
                        clearLockFileOnly(infoFile)
                        return acquireLock(lockDir, lockFileName)
                    }
                }

                Logger.w { "AppLockManager: Lock is held by running instance (PID=$existingPid, ipcPort=${existingInfo.ipcPort})" }
                return LockResult.AlreadyRunning(
                    pid = existingPid,
                    timestamp = existingInfo.timestamp,
                    lockFile = targetFile,
                    ipcPort = existingInfo.ipcPort,
                    ipcToken = existingInfo.ipcToken
                )
            }
        } catch (t: Throwable) {
            Logger.e(t) { "AppLockManager: Unexpected error while acquiring lock: ${t.message}" }
            return LockResult.Error(t.message ?: "Failed to acquire lock", t)
        }
    }

    /**
     * Signals an already-running instance over its local loopback IPC socket to restore
     * and focus its main window.
     *
     * @return `true` if the existing instance acknowledged the activation request, `false` otherwise.
     */
    fun signalExistingInstance(
        alreadyRunning: LockResult.AlreadyRunning,
        connectTimeoutMs: Int = IPC_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = IPC_READ_TIMEOUT_MS
    ): Boolean {
        val port = alreadyRunning.ipcPort
        val token = alreadyRunning.ipcToken
        if (port == null || port <= 0 || token.isNullOrBlank()) {
            Logger.w { "AppLockManager: Cannot signal existing instance; missing IPC port/token" }
            return false
        }

        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), connectTimeoutMs)
                socket.soTimeout = readTimeoutMs
                val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                writer.write("$token $IPC_COMMAND_ACTIVATE\n")
                writer.flush()

                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val response = reader.readLine()?.trim()
                val acknowledged = response == IPC_RESPONSE_OK
                if (acknowledged) {
                    Logger.i { "AppLockManager: Existing instance (PID=${alreadyRunning.pid}) acknowledged activation on port $port" }
                } else {
                    Logger.w { "AppLockManager: Unexpected IPC response from existing instance: $response" }
                }
                acknowledged
            }
        } catch (t: Throwable) {
            Logger.w(t) { "AppLockManager: Failed to signal existing instance on port $port" }
            false
        }
    }

    /**
     * Forcibly removes/clears the lock file and acquires a fresh lock.
     *
     * @param lockDir The directory containing the lock file.
     * @param lockFileName The name of the lock file.
     */
    @Synchronized
    fun forceClearAndAcquire(lockDir: File, lockFileName: String = ".lock"): LockResult {
        val targetFile = File(lockDir, lockFileName)
        val infoFile = File(lockDir, "$lockFileName$LOCK_INFO_SUFFIX")
        releaseLock()
        clearLockFileOnly(targetFile)
        clearLockFileOnly(infoFile)
        return acquireLock(lockDir, lockFileName)
    }

    /**
     * Checks if this instance currently holds a valid lock.
     */
    fun isLockAcquired(): Boolean = fileLock?.isValid == true

    /**
     * Release the active lock, stop the IPC listener, and remove the lock files.
     */
    @Synchronized
    fun releaseLock() {
        stopIpcServer()

        try {
            fileLock?.let {
                if (it.isValid) {
                    it.release()
                }
            }
        } catch (t: Throwable) {
            Logger.w { "AppLockManager: Error releasing file lock: ${t.message}" }
        } finally {
            fileLock = null
        }

        try {
            fileChannel?.close()
        } catch (t: Throwable) {
            Logger.w { "AppLockManager: Error closing channel: ${t.message}" }
        } finally {
            fileChannel = null
        }

        try {
            randomAccessFile?.close()
        } catch (t: Throwable) {
            Logger.w { "AppLockManager: Error closing RandomAccessFile: ${t.message}" }
        } finally {
            randomAccessFile = null
        }

        activeInfoFile?.let { clearLockFileOnly(it) }
        activeInfoFile = null
        activeLockFile?.let { clearLockFileOnly(it) }
        activeLockFile = null
        currentPid = null
        currentTimestamp = null
        currentIpcPort = null
        currentIpcToken = null
        pendingActivation = false
        deregisterShutdownHook()
    }

    private data class LockMetadata(
        val pid: Long? = null,
        val timestamp: Long? = null,
        val ipcPort: Int? = null,
        val ipcToken: String? = null
    )

    private fun readLockMetadata(infoFile: File, fallbackLockFile: File): LockMetadata {
        val sourceFile = when {
            infoFile.exists() && infoFile.length() > 0 -> infoFile
            fallbackLockFile.exists() && fallbackLockFile.length() > 0 -> fallbackLockFile
            else -> return LockMetadata()
        }
        return try {
            val lines = sourceFile.readLines(Charsets.UTF_8)
            LockMetadata(
                pid = lines.getOrNull(0)?.trim()?.toLongOrNull(),
                timestamp = lines.getOrNull(1)?.trim()?.toLongOrNull(),
                ipcPort = lines.getOrNull(2)?.trim()?.toIntOrNull(),
                ipcToken = lines.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }
            )
        } catch (e: Exception) {
            Logger.w { "AppLockManager: Could not parse lock metadata from ${sourceFile.name}: ${e.message}" }
            LockMetadata()
        }
    }

    private fun writeLockMetadata(infoFile: File, pid: Long, timestamp: Long, port: Int?, token: String) {
        try {
            val content = buildString {
                appendLine(pid)
                appendLine(timestamp)
                if (port != null) {
                    appendLine(port)
                    appendLine(token)
                }
            }
            infoFile.writeText(content, Charsets.UTF_8)
        } catch (t: Throwable) {
            Logger.w(t) { "AppLockManager: Failed to write lock metadata file ${infoFile.absolutePath}" }
        }
    }

    private fun startIpcServer(expectedToken: String): Int? {
        stopIpcServer()
        return try {
            val server = ServerSocket(0, IPC_SERVER_BACKLOG, InetAddress.getLoopbackAddress())
            ipcServerSocket = server
            val port = server.localPort
            ipcListenerThread = Thread({
                Logger.d { "AppLockManager: IPC listener started on 127.0.0.1:$port" }
                while (!server.isClosed) {
                    try {
                        val client = server.accept()
                        handleIpcClient(client, expectedToken)
                    } catch (_: SocketException) {
                        // Server socket closed during releaseLock()
                        break
                    } catch (t: Throwable) {
                        if (!server.isClosed) {
                            Logger.w(t) { "AppLockManager: Error accepting IPC connection" }
                        }
                    }
                }
                Logger.d { "AppLockManager: IPC listener stopped on 127.0.0.1:$port" }
            }, "AppLockManager-IPC").apply {
                isDaemon = true
                start()
            }
            port
        } catch (t: Throwable) {
            Logger.w(t) { "AppLockManager: Failed to start local IPC server" }
            null
        }
    }

    private fun handleIpcClient(client: Socket, expectedToken: String) {
        client.use { socket ->
            socket.soTimeout = IPC_READ_TIMEOUT_MS
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val line = reader.readLine()?.trim() ?: return
            val expectedLine = "$expectedToken $IPC_COMMAND_ACTIVATE"
            if (line == expectedLine) {
                val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                writer.write("$IPC_RESPONSE_OK\n")
                writer.flush()

                val handler = activationHandler
                if (handler != null) {
                    Logger.i { "AppLockManager: Received valid activation signal from secondary instance" }
                    handler()
                } else {
                    Logger.i { "AppLockManager: Received activation signal before UI ready; deferring" }
                    pendingActivation = true
                }
            } else {
                Logger.w { "AppLockManager: Rejected unauthorized or malformed IPC command" }
            }
        }
    }

    private fun stopIpcServer() {
        try {
            ipcServerSocket?.close()
        } catch (t: Throwable) {
            Logger.w { "AppLockManager: Error closing IPC server socket: ${t.message}" }
        } finally {
            ipcServerSocket = null
        }
        ipcListenerThread = null
    }

    private fun clearLockFileOnly(file: File) {
        try {
            if (file.exists()) {
                file.delete()
            }
        } catch (t: Throwable) {
            Logger.w { "AppLockManager: Error deleting lock file ${file.absolutePath}: ${t.message}" }
        }
    }

    private fun registerShutdownHook() {
        if (shutdownHookThread == null) {
            shutdownHookThread = Thread({
                releaseLock()
            }, "AppLockManager-ShutdownHook").also {
                Runtime.getRuntime().addShutdownHook(it)
            }
        }
    }

    private fun deregisterShutdownHook() {
        shutdownHookThread?.let {
            try {
                Runtime.getRuntime().removeShutdownHook(it)
            } catch (_: IllegalStateException) {
                // VM is already shutting down
            }
        }
        shutdownHookThread = null
    }
}
