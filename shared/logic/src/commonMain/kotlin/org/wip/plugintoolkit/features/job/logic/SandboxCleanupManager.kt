package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Service responsible for deferred sandbox deletions (e.g. after transient Windows file locks)
 * and orchestrating the canonical orphan `sandbox/` cleanup pass via [ScratchDiskManager].
 */
class SandboxCleanupManager {
    private val pendingDeletions = mutableSetOf<String>()
    private val mutex = Mutex()

    /**
     * Registers a directory path for deferred deletion if immediate deletion failed.
     */
    suspend fun registerFailedDeletion(dirPath: String) {
        mutex.withLock {
            pendingDeletions.add(dirPath)
        }
        Logger.w { "SandboxCleanupManager: Registered path for deferred deletion: $dirPath" }
    }

    /**
     * Retries pending failed sandbox deletions and runs the canonical orphan `sandbox/` cleanup
     * pass under `$appDataDir/jobs/<jobId>/sandbox`, preserving non-sandbox job metadata.
     */
    suspend fun cleanOrphanSandboxes(appDataDir: String, activeJobIds: Set<String>) {
        cleanPendingDeletions()
        val failedPaths = mutableListOf<String>()
        ScratchDiskManager.cleanOrphanSandboxesInRoot(appDataDir, activeJobIds) { failedPath, _ ->
            failedPaths.add(failedPath)
        }
        for (failedPath in failedPaths) {
            registerFailedDeletion(failedPath)
        }
    }

    /**
     * Retries pending failed sandbox deletions and runs the canonical orphan `sandbox/` cleanup
     * pass across all candidate roots managed by [scratchDiskManager].
     */
    suspend fun cleanOrphanSandboxes(scratchDiskManager: ScratchDiskManager, activeJobIds: Set<String>) {
        cleanPendingDeletions()
        val failedPaths = mutableListOf<String>()
        scratchDiskManager.cleanOrphanSandboxes(activeJobIds) { failedPath, _ ->
            failedPaths.add(failedPath)
        }
        for (failedPath in failedPaths) {
            registerFailedDeletion(failedPath)
        }
    }

    private suspend fun cleanPendingDeletions() {
        val currentPending = mutex.withLock { pendingDeletions.toList() }
        for (pathStr in currentPending) {
            val nioPath = File(pathStr).toPath()
            if (Files.exists(nioPath, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    deleteRecursively(Path(pathStr))
                    mutex.withLock { pendingDeletions.remove(pathStr) }
                    Logger.i { "SandboxCleanupManager: Successfully cleaned deferred path: $pathStr" }
                } catch (e: Exception) {
                    Logger.w { "SandboxCleanupManager: Deferred cleanup still failing for $pathStr: ${e.message}" }
                }
            } else {
                mutex.withLock { pendingDeletions.remove(pathStr) }
            }
        }
    }
}
