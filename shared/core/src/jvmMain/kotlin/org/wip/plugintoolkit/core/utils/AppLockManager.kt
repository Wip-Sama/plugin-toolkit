package org.wip.plugintoolkit.core.utils

import co.touchlab.kermit.Logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.AppConfig
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.channels.SeekableByteChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.security.MessageDigest
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Type of process currently holding the single-instance lock.
 */
@Serializable
enum class LockOwnerType {
    DESKTOP,
    CLI,
    DAEMON
}

/**
 * Structured v2 lock metadata written to the unlocked sibling `.lock.info` file
 * so secondary launches (Desktop, CLI, future MCP/TUI) can inspect the owner and
 * connect over loopback IPC without colliding with OS mandatory file locks.
 */
@Serializable
data class LockInfo(
    val protocolVersion: Int = AppLockManager.PROTOCOL_VERSION_V2,
    val pid: Long,
    val startedAt: Long,
    val ownerType: LockOwnerType = LockOwnerType.DESKTOP,
    val appVersion: String = AppConfig.VERSION,
    val ipcHost: String = AppLockManager.LOOPBACK_HOST,
    val ipcPort: Int? = null,
    val ipcToken: String? = null,
    val capabilities: List<String> = emptyList()
)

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
        val ipcToken: String? = null,
        val ownerType: LockOwnerType = LockOwnerType.DESKTOP,
        val protocolVersion: Int = 1,
        val appVersion: String? = null,
        val capabilities: List<String> = emptyList()
    ) : LockResult

    /** An error occurred while evaluating the lock. */
    data class Error(val message: String, val throwable: Throwable? = null) : LockResult
}

/**
 * Manages the single-instance application lock via an OS-level file lock on `.lock`
 * and an authenticated loopback-only IPC socket supporting both legacy `ACTIVATE`
 * signals and multiplexed JSON-RPC 2.0 control-plane connections.
 */
object AppLockManager {
    const val PROTOCOL_VERSION_V2: Int = 2
    const val LOOPBACK_HOST: String = "127.0.0.1"
    val DEFAULT_CAPABILITIES: List<String> = listOf("activate", "jsonrpc-v2", "streaming")

    private const val IPC_COMMAND_ACTIVATE = "ACTIVATE"
    private const val IPC_RESPONSE_OK = "OK"
    private const val IPC_CONNECT_TIMEOUT_MS = 1000
    private const val IPC_READ_TIMEOUT_MS = 1000
    private const val IPC_MAX_FIRST_LINE_CHARS = 65_536
    private const val IPC_SERVER_BACKLOG = 16
    private const val IPC_MAX_CONCURRENT_CLIENTS = 16
    private const val IPC_WORKER_KEEP_ALIVE_SECONDS = 60L
    private const val IPC_SHUTDOWN_TIMEOUT_MS = 1000L
    private const val IPC_WORKER_THREAD_PREFIX = "AppLockManager-IPC-Worker-"
    private const val MAX_STALE_LOCK_RECLAIM_ATTEMPTS = 3
    private const val STALE_LOCK_RETRY_DELAY_MS = 25L
    private const val LOCK_INFO_SUFFIX = ".info"
    private const val WINDOWS_ACL_ATTRIBUTE_NAME = "acl:acl"

    private val OWNER_ONLY_POSIX_PERMS: Set<PosixFilePermission> = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE
    )

    private val OWNER_ONLY_ACL_PERMS: Set<AclEntryPermission> = EnumSet.of(
        AclEntryPermission.READ_DATA,
        AclEntryPermission.WRITE_DATA,
        AclEntryPermission.APPEND_DATA,
        AclEntryPermission.READ_NAMED_ATTRS,
        AclEntryPermission.WRITE_NAMED_ATTRS,
        AclEntryPermission.READ_ATTRIBUTES,
        AclEntryPermission.WRITE_ATTRIBUTES,
        AclEntryPermission.DELETE,
        AclEntryPermission.READ_ACL,
        AclEntryPermission.WRITE_ACL,
        AclEntryPermission.SYNCHRONIZE
    )

    private val lockJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /**
     * Handler invoked when an incoming IPC socket begins with a JSON-RPC frame (`{`).
     */
    fun interface JsonRpcConnectionHandler {
        fun handle(firstLine: String, reader: BufferedReader, writer: BufferedWriter, expectedToken: String)

        /**
         * Socket-aware overload invoked by [AppLockManager] so handlers such as
         * `LocalJsonRpcServer` can configure native `socket.soTimeout` directly.
         */
        fun handle(
            firstLine: String,
            reader: BufferedReader,
            writer: BufferedWriter,
            expectedToken: String,
            socket: Socket?
        ) {
            handle(firstLine, reader, writer, expectedToken)
        }
    }

    private var randomAccessFile: RandomAccessFile? = null
    private var fileChannel: FileChannel? = null
    private var fileLock: FileLock? = null
    private var activeLockFile: File? = null
    private var activeInfoFile: File? = null
    private var shutdownHookThread: Thread? = null
    private var currentPid: Long? = null
    private var currentTimestamp: Long? = null
    private var currentOwnerType: LockOwnerType? = null
    private var ipcServerSocket: ServerSocket? = null
    private var ipcListenerThread: Thread? = null
    private var ipcClientExecutor: ThreadPoolExecutor? = null
    private val activeClientSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val isIpcWorkerThread: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    private var currentIpcPort: Int? = null
    private var currentIpcToken: String? = null

    @Volatile
    private var activationHandler: (() -> Unit)? = null

    @Volatile
    private var jsonRpcHandler: JsonRpcConnectionHandler? = null

    @Volatile
    private var pendingActivation: Boolean = false

    fun getCurrentLockPid(): Long? = currentPid
    fun getCurrentLockTimestamp(): Long? = currentTimestamp
    fun getCurrentOwnerType(): LockOwnerType? = currentOwnerType
    fun getCurrentIpcPort(): Int? = currentIpcPort
    fun getCurrentIpcToken(): String? = currentIpcToken

    internal fun getActiveIpcClientCount(): Int = activeClientSockets.size
    internal fun getMaxConcurrentIpcClients(): Int = IPC_MAX_CONCURRENT_CLIENTS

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
     * Registers the handler that serves NDJSON JSON-RPC 2.0 connections on the shared loopback socket.
     */
    fun setJsonRpcHandler(handler: JsonRpcConnectionHandler?) {
        jsonRpcHandler = handler
    }

    /**
     * Probes `.lock.info` (without attempting to acquire `.lock`) to determine whether a live
     * process with an advertised IPC port is currently running.
     */
    fun probeRunningInstance(lockDir: File, lockFileName: String = ".lock"): LockResult.AlreadyRunning? {
        val targetFile = File(lockDir, lockFileName)
        val infoFile = File(lockDir, "$lockFileName$LOCK_INFO_SUFFIX")
        val metadata = readLockMetadata(infoFile, targetFile)
        val pid = metadata.pid
        val port = metadata.ipcPort
        if (port == null || port <= 0) return null

        if (pid != null && pid > 0 && !isProcessAlive(pid)) {
            return null
        }

        return LockResult.AlreadyRunning(
            pid = pid,
            timestamp = metadata.timestamp,
            lockFile = targetFile,
            ipcPort = port,
            ipcToken = metadata.ipcToken,
            ownerType = metadata.ownerType,
            protocolVersion = metadata.protocolVersion,
            appVersion = metadata.appVersion,
            capabilities = metadata.capabilities
        )
    }

    /**
     * Attempts to acquire an exclusive lock on the application lock file.
     * Reclaims stale locks (owned by dead PIDs) using a bounded retry loop to prevent
     * unbounded recursion when a lock cannot be cleared.
     */
    @Synchronized
    fun acquireLock(
        lockDir: File,
        lockFileName: String = ".lock",
        ownerType: LockOwnerType = LockOwnerType.DESKTOP,
        capabilities: List<String> = DEFAULT_CAPABILITIES
    ): LockResult {
        try {
            if (!lockDir.exists()) {
                lockDir.mkdirs()
            }
            val targetFile = File(lockDir, lockFileName)
            val infoFile = File(lockDir, "$lockFileName$LOCK_INFO_SUFFIX")

            // If this JVM already holds the lock on the exact same lock file, return AlreadyRunning
            // without opening and closing a second FileDescriptor (on POSIX, closing any FD for an
            // inode releases all fcntl locks held by the process on that inode).
            if (isLockAcquired() && isSameFilePath(activeLockFile, targetFile)) {
                val existingInfo = readLockMetadata(infoFile, targetFile)
                Logger.w {
                    "AppLockManager: Lock held by running instance " +
                        "(PID=${existingInfo.pid ?: currentPid}, ownerType=${existingInfo.ownerType}, " +
                        "ipcPort=${existingInfo.ipcPort ?: currentIpcPort})"
                }
                return LockResult.AlreadyRunning(
                    pid = existingInfo.pid ?: currentPid,
                    timestamp = existingInfo.timestamp ?: currentTimestamp,
                    lockFile = targetFile,
                    ipcPort = existingInfo.ipcPort ?: currentIpcPort,
                    ipcToken = existingInfo.ipcToken ?: currentIpcToken,
                    ownerType = existingInfo.ownerType,
                    protocolVersion = existingInfo.protocolVersion,
                    appVersion = existingInfo.appVersion,
                    capabilities = existingInfo.capabilities
                )
            }

            var lastKnownInfo = LockMetadata()
            for (attempt in 0..MAX_STALE_LOCK_RECLAIM_ATTEMPTS) {
                val preReadInfo = readLockMetadata(infoFile, targetFile)
                if (preReadInfo.pid != null || preReadInfo.ipcPort != null) {
                    lastKnownInfo = preReadInfo
                }

                val raf = RandomAccessFile(targetFile, "rw")
                val channel = raf.channel

                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                } catch (_: Exception) {
                    null
                }

                if (lock != null && lock.isValid) {
                    try {
                        val pid = try {
                            ProcessHandle.current().pid()
                        } catch (_: Throwable) {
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

                        writeLockMetadata(
                            infoFile = infoFile,
                            lockInfo = LockInfo(
                                protocolVersion = PROTOCOL_VERSION_V2,
                                pid = pid,
                                startedAt = timestamp,
                                ownerType = ownerType,
                                appVersion = AppConfig.VERSION,
                                ipcHost = LOOPBACK_HOST,
                                ipcPort = port,
                                ipcToken = token,
                                capabilities = capabilities
                            )
                        )

                        activeLockFile = targetFile
                        activeInfoFile = infoFile
                        randomAccessFile = raf
                        fileChannel = channel
                        fileLock = lock
                        this.currentPid = pid
                        this.currentTimestamp = timestamp
                        this.currentOwnerType = ownerType
                        this.currentIpcPort = port
                        this.currentIpcToken = token

                        registerShutdownHook()
                        Logger.i {
                            "AppLockManager: Acquired lock on ${targetFile.absolutePath} " +
                                "(PID=$pid, ownerType=$ownerType, ipcPort=$port)"
                        }
                        return LockResult.Acquired
                    } catch (t: Throwable) {
                        stopIpcServer()
                        try {
                            if (lock.isValid) lock.release()
                        } catch (_: Throwable) {
                        }
                        try {
                            channel.close()
                        } catch (_: Throwable) {
                        }
                        try {
                            raf.close()
                        } catch (_: Throwable) {
                        }
                        throw t
                    }
                }

                try {
                    channel.close()
                } catch (_: Throwable) {
                }
                try {
                    raf.close()
                } catch (_: Throwable) {
                }

                // Re-read unlocked .lock.info AFTER tryLock() fails so we observe any freshly-written
                // live PID/port rather than acting on a stale pre-tryLock snapshot.
                val postReadInfo = readLockMetadata(infoFile, targetFile)
                val existingInfo = if (postReadInfo.pid != null || postReadInfo.ipcPort != null) {
                    lastKnownInfo = postReadInfo
                    postReadInfo
                } else {
                    lastKnownInfo
                }

                val existingPid = existingInfo.pid
                val isStalePid = existingPid != null && existingPid > 0 && !isProcessAlive(existingPid)
                if (isStalePid && attempt < MAX_STALE_LOCK_RECLAIM_ATTEMPTS) {
                    Logger.w {
                        "AppLockManager: Stale lock detected (PID $existingPid is not alive). " +
                            "Attempting reclamation (${attempt + 1}/$MAX_STALE_LOCK_RECLAIM_ATTEMPTS)."
                    }
                    val clearedLockFile = clearLockFileOnly(targetFile)
                    if (clearedLockFile) {
                        clearLockFileOnly(infoFile)
                    } else {
                        Logger.w {
                            "AppLockManager: Could not delete locked file ${targetFile.absolutePath}; " +
                                "preserving ${infoFile.name} and retrying briefly."
                        }
                        try {
                            Thread.sleep(STALE_LOCK_RETRY_DELAY_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                    continue
                }

                if (isStalePid) {
                    Logger.w {
                        "AppLockManager: Exhausted $MAX_STALE_LOCK_RECLAIM_ATTEMPTS stale-lock reclamation " +
                            "attempts for PID $existingPid on ${targetFile.absolutePath}"
                    }
                } else {
                    Logger.w {
                        "AppLockManager: Lock held by running instance " +
                            "(PID=$existingPid, ownerType=${existingInfo.ownerType}, ipcPort=${existingInfo.ipcPort})"
                    }
                }

                return LockResult.AlreadyRunning(
                    pid = existingPid,
                    timestamp = existingInfo.timestamp,
                    lockFile = targetFile,
                    ipcPort = existingInfo.ipcPort,
                    ipcToken = existingInfo.ipcToken,
                    ownerType = existingInfo.ownerType,
                    protocolVersion = existingInfo.protocolVersion,
                    appVersion = existingInfo.appVersion,
                    capabilities = existingInfo.capabilities
                )
            }

            return LockResult.Error("Exceeded maximum lock acquisition attempts")
        } catch (t: Throwable) {
            Logger.e(t) { "AppLockManager: Unexpected error while acquiring lock: ${t.message}" }
            return LockResult.Error(t.message ?: "Failed to acquire lock", t)
        }
    }

    /**
     * Signals an already-running instance over its local loopback IPC socket to restore
     * and focus its main window.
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
     */
    @Synchronized
    fun forceClearAndAcquire(
        lockDir: File,
        lockFileName: String = ".lock",
        ownerType: LockOwnerType = LockOwnerType.DESKTOP,
        capabilities: List<String> = DEFAULT_CAPABILITIES
    ): LockResult {
        val targetFile = File(lockDir, lockFileName)
        val infoFile = File(lockDir, "$lockFileName$LOCK_INFO_SUFFIX")
        releaseLock()
        clearLockFileOnly(targetFile)
        clearLockFileOnly(infoFile)
        return acquireLock(lockDir, lockFileName, ownerType, capabilities)
    }

    /**
     * Checks if this instance currently holds a valid lock.
     */
    fun isLockAcquired(): Boolean = fileLock?.isValid == true

    /**
     * Releases the active lock, stops the IPC listener, and removes the lock files.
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
        currentOwnerType = null
        currentIpcPort = null
        currentIpcToken = null
        pendingActivation = false
        deregisterShutdownHook()
    }

    private data class LockMetadata(
        val pid: Long? = null,
        val timestamp: Long? = null,
        val ipcPort: Int? = null,
        val ipcToken: String? = null,
        val ownerType: LockOwnerType = LockOwnerType.DESKTOP,
        val protocolVersion: Int = 1,
        val appVersion: String? = null,
        val capabilities: List<String> = emptyList()
    )

    private fun isProcessAlive(pid: Long): Boolean {
        return try {
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        } catch (_: Throwable) {
            true
        }
    }

    private fun readLockMetadata(infoFile: File, fallbackLockFile: File): LockMetadata {
        val sourceFile = when {
            infoFile.exists() && infoFile.length() > 0 -> infoFile
            fallbackLockFile.exists() && fallbackLockFile.length() > 0 -> fallbackLockFile
            else -> return LockMetadata()
        }
        return try {
            val raw = sourceFile.readText(Charsets.UTF_8).trim()
            if (raw.startsWith("{")) {
                val info = lockJson.decodeFromString<LockInfo>(raw)
                LockMetadata(
                    pid = info.pid,
                    timestamp = info.startedAt,
                    ipcPort = info.ipcPort,
                    ipcToken = info.ipcToken?.takeIf { it.isNotEmpty() },
                    ownerType = info.ownerType,
                    protocolVersion = info.protocolVersion,
                    appVersion = info.appVersion,
                    capabilities = info.capabilities
                )
            } else {
                val lines = raw.lines()
                LockMetadata(
                    pid = lines.getOrNull(0)?.trim()?.toLongOrNull(),
                    timestamp = lines.getOrNull(1)?.trim()?.toLongOrNull(),
                    ipcPort = lines.getOrNull(2)?.trim()?.toIntOrNull(),
                    ipcToken = lines.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }
                )
            }
        } catch (e: Exception) {
            Logger.w { "AppLockManager: Could not parse lock metadata from ${sourceFile.name}: ${e.message}" }
            LockMetadata()
        }
    }

    /**
     * Atomically creates `.lock.info` with owner-only permissions before writing any token bytes:
     * - POSIX filesystems: `0600` (`rw-------`) supplied at file creation time.
     * - Windows NTFS/ACL filesystems: current-user-only `AclFileAttributeView` DACL applied before
     *   any token bytes are written, then atomically moved into place.
     */
    private fun writeLockMetadata(infoFile: File, lockInfo: LockInfo) {
        val contentBytes = lockJson.encodeToString(LockInfo.serializer(), lockInfo).toByteArray(Charsets.UTF_8)
        val targetPath = infoFile.toPath()
        val parentPath = targetPath.parent ?: File(".").toPath()
        val tempPath = parentPath.resolve("${infoFile.name}.${UUID.randomUUID()}.tmp")

        try {
            Files.createDirectories(parentPath)
            val fileStore = Files.getFileStore(parentPath)
            when {
                fileStore.supportsFileAttributeView(PosixFileAttributeView::class.java) -> {
                    val posixAttr = PosixFilePermissions.asFileAttribute(OWNER_ONLY_POSIX_PERMS)
                    Files.newByteChannel(
                        tempPath,
                        EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                        posixAttr
                    ).use { channel ->
                        writeAllBytes(channel, contentBytes)
                    }
                }
                fileStore.supportsFileAttributeView(AclFileAttributeView::class.java) -> {
                    val channel = openRestrictedAclTempChannel(tempPath, parentPath)
                    channel.use { openChannel ->
                        // Strip any NTFS-inherited ACEs (e.g. BUILTIN\Users) while the file is still
                        // 0 bytes, before writing the IPC bearer token.
                        val aclView = Files.getFileAttributeView(tempPath, AclFileAttributeView::class.java)
                        if (aclView != null) {
                            val ownerPrincipal = aclView.owner
                            aclView.acl = listOf(buildOwnerOnlyAclEntry(ownerPrincipal))
                        }
                        writeAllBytes(openChannel, contentBytes)
                    }
                }
                else -> {
                    Files.newByteChannel(
                        tempPath,
                        EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                    ).use { channel ->
                        writeAllBytes(channel, contentBytes)
                    }
                }
            }

            moveAtomicallyOrReplace(tempPath, targetPath)
        } catch (t: Throwable) {
            try {
                Files.deleteIfExists(tempPath)
            } catch (_: Throwable) {
            }
            Logger.w(t) { "AppLockManager: Failed to write lock metadata file ${infoFile.absolutePath}" }
        }
    }

    private fun openRestrictedAclTempChannel(tempPath: Path, parentPath: Path): SeekableByteChannel {
        val createOptions = EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val preResolvedOwner = resolveCurrentUserPrincipal(parentPath)
        if (preResolvedOwner != null) {
            try {
                val aclAttr = aclFileAttribute(listOf(buildOwnerOnlyAclEntry(preResolvedOwner)))
                return Files.newByteChannel(tempPath, createOptions, aclAttr)
            } catch (t: Throwable) {
                Logger.v { "AppLockManager: Could not supply initial ACL attribute on create; enforcing via AclFileAttributeView: ${t.message}" }
            }
        }
        return Files.newByteChannel(tempPath, createOptions)
    }

    private fun resolveCurrentUserPrincipal(referencePath: Path): UserPrincipal? {
        val lookupService = referencePath.fileSystem.userPrincipalLookupService
        val userName = System.getProperty("user.name")?.trim().orEmpty()
        val userDomain = System.getenv("USERDOMAIN")?.trim().orEmpty()
        val candidates = buildList {
            if (userDomain.isNotEmpty() && userName.isNotEmpty()) {
                add("$userDomain\\$userName")
            }
            if (userName.isNotEmpty()) {
                add(userName)
            }
        }
        for (candidate in candidates) {
            try {
                return lookupService.lookupPrincipalByName(candidate)
            } catch (_: Throwable) {
                // Try next candidate
            }
        }
        return null
    }

    private fun buildOwnerOnlyAclEntry(owner: UserPrincipal): AclEntry {
        return AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(OWNER_ONLY_ACL_PERMS)
            .build()
    }

    private fun aclFileAttribute(entries: List<AclEntry>): FileAttribute<List<AclEntry>> {
        return object : FileAttribute<List<AclEntry>> {
            override fun name(): String = WINDOWS_ACL_ATTRIBUTE_NAME
            override fun value(): List<AclEntry> = entries
        }
    }

    private fun writeAllBytes(channel: SeekableByteChannel, bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) {
            channel.write(buffer)
        }
    }

    private fun moveAtomicallyOrReplace(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun startIpcServer(expectedToken: String): Int? {
        stopIpcServer()
        return try {
            val server = ServerSocket(0, IPC_SERVER_BACKLOG, InetAddress.getLoopbackAddress())
            val workerCounter = AtomicInteger(0)
            val executor = ThreadPoolExecutor(
                IPC_MAX_CONCURRENT_CLIENTS,
                IPC_MAX_CONCURRENT_CLIENTS,
                IPC_WORKER_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                ThreadFactory { runnable ->
                    Thread({
                        isIpcWorkerThread.set(true)
                        try {
                            runnable.run()
                        } finally {
                            isIpcWorkerThread.remove()
                        }
                    }, "$IPC_WORKER_THREAD_PREFIX${workerCounter.incrementAndGet()}").apply {
                        isDaemon = true
                    }
                }
            ).apply {
                allowCoreThreadTimeOut(true)
            }

            ipcServerSocket = server
            ipcClientExecutor = executor
            val port = server.localPort
            ipcListenerThread = Thread({
                Logger.d { "AppLockManager: IPC listener started on $LOOPBACK_HOST:$port" }
                while (!server.isClosed) {
                    try {
                        val client = server.accept()
                        activeClientSockets.add(client)
                        if (server.isClosed || executor.isShutdown) {
                            activeClientSockets.remove(client)
                            closeQuietly(client)
                            break
                        }
                        try {
                            executor.execute {
                                try {
                                    handleIpcClient(client, expectedToken)
                                } finally {
                                    activeClientSockets.remove(client)
                                    closeQuietly(client)
                                }
                            }
                        } catch (_: RejectedExecutionException) {
                            activeClientSockets.remove(client)
                            closeQuietly(client)
                            Logger.w {
                                "AppLockManager: Rejected IPC connection on port $port; " +
                                    "maximum concurrent client limit ($IPC_MAX_CONCURRENT_CLIENTS) reached"
                            }
                        }
                    } catch (_: SocketException) {
                        break
                    } catch (t: Throwable) {
                        if (!server.isClosed) {
                            Logger.w(t) { "AppLockManager: Error accepting IPC connection" }
                        }
                    }
                }
                Logger.d { "AppLockManager: IPC listener stopped on $LOOPBACK_HOST:$port" }
            }, "AppLockManager-IPC").apply {
                isDaemon = true
                start()
            }
            port
        } catch (t: Throwable) {
            stopIpcServer()
            Logger.w(t) { "AppLockManager: Failed to start local IPC server" }
            null
        }
    }

    private fun handleIpcClient(client: Socket, expectedToken: String) {
        client.use { socket ->
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val firstLine = try {
                readBoundedFirstLine(socket, reader, IPC_MAX_FIRST_LINE_CHARS, IPC_READ_TIMEOUT_MS)?.trim()
            } catch (_: SocketTimeoutException) {
                Logger.d { "AppLockManager: Timed out waiting for IPC handshake line" }
                null
            } ?: return

            if (firstLine.startsWith("{")) {
                val rpc = jsonRpcHandler
                if (rpc != null) {
                    socket.soTimeout = 0
                    rpc.handle(firstLine, reader, writer, expectedToken, socket)
                } else {
                    Logger.w { "AppLockManager: Received JSON-RPC frame but no handler is registered" }
                    writer.write(
                        "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32601,\"message\":\"JSON-RPC control plane unavailable\"}}\n"
                    )
                    writer.flush()
                }
                return
            }

            val expectedLine = "$expectedToken $IPC_COMMAND_ACTIVATE"
            if (constantTimeEquals(firstLine, expectedLine)) {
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

    private fun readBoundedFirstLine(
        socket: Socket,
        reader: BufferedReader,
        maxChars: Int,
        totalTimeoutMs: Int
    ): String? {
        val sb = StringBuilder()
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs.toLong())
        while (true) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                throw SocketTimeoutException("Exceeded IPC first-line read deadline (${totalTimeoutMs}ms)")
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
            socket.soTimeout = remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

            val ch = reader.read()
            if (ch == -1) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (ch == '\n'.code) {
                return sb.toString()
            }
            if (ch == '\r'.code) {
                if (reader.ready()) {
                    reader.mark(1)
                    val next = reader.read()
                    if (next != '\n'.code && next != -1) {
                        reader.reset()
                    }
                }
                return sb.toString()
            }
            if (sb.length >= maxChars) {
                Logger.w { "AppLockManager: Rejected oversized IPC handshake line exceeding $maxChars characters" }
                return null
            }
            sb.append(ch.toChar())
        }
    }

    private fun isSameFilePath(first: File?, second: File): Boolean {
        if (first == null) return false
        return try {
            first.canonicalFile == second.canonicalFile
        } catch (_: Throwable) {
            first.absoluteFile == second.absoluteFile
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    private fun stopIpcServer() {
        val server = ipcServerSocket
        ipcServerSocket = null
        if (server != null) {
            try {
                server.close()
            } catch (t: Throwable) {
                Logger.w { "AppLockManager: Error closing IPC server socket: ${t.message}" }
            }
        }

        val executor = ipcClientExecutor
        ipcClientExecutor = null
        val onWorkerThread = isIpcWorkerThread.get()
        if (executor != null) {
            if (onWorkerThread) {
                executor.shutdown()
            } else {
                executor.shutdownNow()
            }
        }

        val listener = ipcListenerThread
        ipcListenerThread = null
        if (listener != null && listener !== Thread.currentThread()) {
            try {
                listener.join(IPC_SHUTDOWN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        val socketsSnapshot = activeClientSockets.toList()
        activeClientSockets.clear()
        for (socket in socketsSnapshot) {
            closeQuietly(socket)
        }

        if (executor != null && !onWorkerThread) {
            try {
                executor.awaitTermination(IPC_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun closeQuietly(socket: Socket) {
        try {
            if (!socket.isClosed) {
                socket.close()
            }
        } catch (t: Throwable) {
            Logger.v { "AppLockManager: Error closing IPC client socket: ${t.message}" }
        }
    }

    private fun clearLockFileOnly(file: File): Boolean {
        return try {
            if (file.exists()) {
                file.delete()
            } else {
                true
            }
        } catch (t: Throwable) {
            Logger.w { "AppLockManager: Error deleting lock file ${file.absolutePath}: ${t.message}" }
            false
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
