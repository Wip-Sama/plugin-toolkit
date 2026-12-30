package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.wip.plugintoolkit.core.DefaultSystemConfig
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.job.model.ComputedPortValue
import org.wip.plugintoolkit.features.job.model.ComputedValuePayload
import org.wip.plugintoolkit.features.job.model.DurableFlowRun
import org.wip.plugintoolkit.features.job.model.DurableFlowRunSummary
import org.wip.plugintoolkit.features.job.model.FlowRunCheckpoint
import org.wip.plugintoolkit.features.job.model.FlowRunGcReport
import org.wip.plugintoolkit.features.job.model.FlowRunMetadataDocument
import org.wip.plugintoolkit.features.job.model.FlowSnapshotDocument
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.logic.writeTextAtomically
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path as NioPath
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private data class PendingRunWrite(
    val seq: Long,
    val run: DurableFlowRun,
    val writeSnapshot: Boolean
)

/**
 * Durable repository for flow execution runs stored under `$scratchRoot/flow_runs/<runId>/`.
 *
 * Each run directory contains:
 * - `run.json` ([FlowRunMetadataDocument])
 * - `flow_snapshot.json` ([FlowSnapshotDocument]: root flow + transitive subflow snapshots)
 * - `checkpoint.json` ([FlowRunCheckpoint] with payloads > 64 KiB spilled to artifact files)
 * - `artifacts/node_<nodeId>_a<attempt>/` attempt-versioned artifact directories
 *
 * Uses [writeTextAtomically], a [Mutex], a [Channel.CONFLATED] debounced writer, explicit
 * [saveCheckpointNow] / [flush], symlink/junction-safe deletion with [SandboxCleanupManager]
 * fallback, corrupt JSON quarantine (`.corrupt.<epochMs>.bak`), and bounded retention GC.
 */
@OptIn(FlowPreview::class)
class FlowRunRepository(
    private val settingsRepository: SettingsRepository,
    private val scratchDiskManager: ScratchDiskManager,
    private val sandboxCleanupManager: SandboxCleanupManager,
    private val systemConfig: SystemConfig = DefaultSystemConfig(),
    private val settingsPersistence: SettingsPersistence = settingsRepository.persistence,
    scope: CoroutineScope,
    private val saveDebounceMs: Long = DEFAULT_SAVE_DEBOUNCE_MS,
    private val spillThresholdBytes: Int = SPILL_THRESHOLD_BYTES,
    private val clockEpochMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    internal val deleteRecursivelyFn: (Path) -> Unit = ::deleteRecursively
) {
    private val prettyJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val compactJson = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val writeMutex = Mutex()
    private val pendingStateLock = Any()
    private val pendingWrites = linkedMapOf<String, PendingRunWrite>()
    private val sequenceCounter = atomic(0L)
    private val dirtyVersion = atomic(0L)
    private val persistedVersion = atomic(0L)
    private val saveChannel = Channel<Long>(Channel.CONFLATED)

    init {
        scope.launch {
            if (saveDebounceMs > 0L) {
                saveChannel.receiveAsFlow()
                    .debounce(saveDebounceMs.milliseconds)
                    .collect {
                        persistPendingIfDirty()
                    }
            } else {
                for (ignored in saveChannel) {
                    persistPendingIfDirty()
                }
            }
        }
    }

    /**
     * Resolves and validates the canonical directory path for a flow run under
     * `$scratchRoot/<FLOW_RUNS_DIR_NAME>/<runId>`.
     */
    fun resolveRunDir(scratchRoot: String, runId: String): File {
        val validRunId = validateRunId(runId)
        assertContainedInFlowRunsDir(scratchRoot, validRunId)
        val flowRunsRoot = File(normalizeRoot(scratchRoot), systemConfig.FLOW_RUNS_DIR_NAME)
        return File(flowRunsRoot, validRunId)
    }

    /**
     * Resolves and validates an attempt-versioned artifact directory path:
     * `$scratchRoot/<FLOW_RUNS_DIR_NAME>/<runId>/artifacts/node_<nodeId>_a<attempt>`.
     */
    fun resolveNodeArtifactDir(
        scratchRoot: String,
        runId: String,
        nodeId: Long,
        attempt: Int
    ): File {
        require(attempt >= 0) { "Node attempt must be non-negative (was $attempt)" }
        val validRunId = validateRunId(runId)
        val nodeSegment = validateArtifactSegment("node_${nodeId}_a$attempt", "node artifact directory")
        val relativePath = "$ARTIFACTS_DIR_NAME/$nodeSegment"
        assertContainedInFlowRunsDir(scratchRoot, validRunId, relativePath)
        return File(File(resolveRunDir(scratchRoot, validRunId), ARTIFACTS_DIR_NAME), nodeSegment)
    }

    /**
     * Creates (if needed) and returns the validated attempt-versioned artifact directory for
     * node [nodeId] at [attempt].
     */
    fun createNodeArtifactDir(
        scratchRoot: String,
        runId: String,
        nodeId: Long,
        attempt: Int
    ): File {
        val dir = resolveNodeArtifactDir(scratchRoot, runId, nodeId, attempt)
        if (!settingsPersistence.isTransient) {
            Files.createDirectories(dir.toPath())
            assertContainedInFlowRunsDir(
                scratchRoot = scratchRoot,
                validRunId = validateRunId(runId),
                relativeSubpath = "$ARTIFACTS_DIR_NAME/node_${nodeId}_a$attempt"
            )
        }
        return dir
    }

    /**
     * Persists a complete [DurableFlowRun] immediately (`run.json`, `flow_snapshot.json`,
     * and `checkpoint.json` when present) using atomic writes.
     */
    suspend fun saveRun(run: DurableFlowRun) {
        if (settingsPersistence.isTransient) {
            Logger.d { "FlowRunRepository: Transient mode active, suppressing saveRun for '${run.runId}'" }
            return
        }
        val explicitSeq = sequenceCounter.incrementAndGet()
        synchronized(pendingStateLock) {
            val existing = pendingWrites[run.runId]
            if (existing != null && existing.seq < explicitSeq) {
                pendingWrites.remove(run.runId)
            }
        }
        writeMutex.withLock {
            withContext(Dispatchers.IO) {
                persistRunToDisk(run, writeSnapshotAlways = true)
            }
            synchronized(pendingStateLock) {
                val existing = pendingWrites[run.runId]
                if (existing != null && existing.seq <= explicitSeq) {
                    pendingWrites.remove(run.runId)
                }
            }
        }
    }

    /**
     * Schedules a debounced persistence of [run]'s metadata (`run.json`) and checkpoint
     * (`checkpoint.json`), coalescing rapid updates via a conflated channel.
     */
    fun scheduleCheckpointSave(run: DurableFlowRun) {
        val validRunId = validateRunId(run.runId)
        if (settingsPersistence.isTransient) return
        val seq = sequenceCounter.incrementAndGet()
        synchronized(pendingStateLock) {
            val previousWriteSnapshot = pendingWrites[validRunId]?.writeSnapshot == true
            pendingWrites[validRunId] = PendingRunWrite(
                seq = seq,
                run = run,
                writeSnapshot = previousWriteSnapshot
            )
            val version = dirtyVersion.incrementAndGet()
            saveChannel.trySend(version)
        }
    }

    /**
     * Immediately persists [run]'s metadata (`run.json`) and checkpoint (`checkpoint.json`)
     * to disk under the repository write mutex, spilling any computed value > 64 KiB.
     * Also writes `flow_snapshot.json` if it does not yet exist on disk.
     */
    suspend fun saveCheckpointNow(run: DurableFlowRun) {
        if (settingsPersistence.isTransient) {
            Logger.d { "FlowRunRepository: Transient mode active, suppressing saveCheckpointNow for '${run.runId}'" }
            return
        }
        val explicitSeq = sequenceCounter.incrementAndGet()
        synchronized(pendingStateLock) {
            val existing = pendingWrites[run.runId]
            if (existing != null && existing.seq < explicitSeq) {
                pendingWrites.remove(run.runId)
            }
        }
        writeMutex.withLock {
            withContext(Dispatchers.IO) {
                persistRunToDisk(run, writeSnapshotAlways = false)
            }
            synchronized(pendingStateLock) {
                val existing = pendingWrites[run.runId]
                if (existing != null && existing.seq <= explicitSeq) {
                    pendingWrites.remove(run.runId)
                }
            }
        }
    }

    /**
     * Flushes all queued debounced writes to disk immediately.
     * Intended for graceful shutdown hooks, pause/failure transitions, and headless CLI sessions.
     */
    suspend fun flush() {
        persistPendingIfDirty()
    }

    /**
     * Loads a [DurableFlowRun] by [runId], transparently hydrating any spilled computed values
     * back into [ComputedValuePayload.Inline].
     *
     * Corrupt `run.json` or `flow_snapshot.json` files are quarantined to `.corrupt.<epochMs>.bak`
     * and return `null`. Corrupt `checkpoint.json` files are quarantined and return the run with
     * `checkpoint = null`.
     */
    suspend fun loadRun(
        runId: String,
        preferredScratchRoot: String? = null
    ): DurableFlowRun? = withContext(Dispatchers.IO) {
        if (settingsPersistence.isTransient) return@withContext null
        val validRunId = validateRunId(runId)
        val runLocation = findRunDirectory(validRunId, preferredScratchRoot) ?: return@withContext null
        val (root, runDir) = runLocation
        loadRunFromDir(root, validRunId, runDir)
    }

    /**
     * Finds and loads the most recently updated [DurableFlowRun] associated with [jobId].
     */
    suspend fun loadRunByJobId(jobId: String): DurableFlowRun? {
        val matching = listRunSummaries()
            .filter { it.jobId == jobId }
            .maxByOrNull { it.updatedAt }
            ?: return null
        return loadRun(matching.runId, preferredScratchRoot = matching.scratchRoot)
    }

    /**
     * Lists lightweight summaries for all valid durable flow runs across candidate scratch roots,
     * sorted by [DurableFlowRunSummary.updatedAt] descending.
     *
     * Unreadable or corrupt `run.json` files are quarantined without failing startup.
     */
    suspend fun listRunSummaries(): List<DurableFlowRunSummary> = withContext(Dispatchers.IO) {
        if (settingsPersistence.isTransient) return@withContext emptyList()
        val summariesByRunId = linkedMapOf<String, DurableFlowRunSummary>()
        for (rawRoot in scratchDiskManager.getAllCandidateRoots()) {
            val root = normalizeRoot(rawRoot)
            val flowRunsDir = File(root, systemConfig.FLOW_RUNS_DIR_NAME)
            val flowRunsNio = flowRunsDir.toPath()
            if (!Files.exists(flowRunsNio, LinkOption.NOFOLLOW_LINKS)) continue
            if (FlowFilePathSecurity.isSymlinkOrJunction(flowRunsNio)) {
                Logger.w { "FlowRunRepository: Skipping symlink/junction flow_runs root '$flowRunsDir'" }
                continue
            }
            if (!Files.isDirectory(flowRunsNio, LinkOption.NOFOLLOW_LINKS)) continue

            val flowRunsCanonical = SystemPathSecurity.resolveRealCanonicalPath(flowRunsDir.path)
            try {
                Files.newDirectoryStream(flowRunsNio).use { stream ->
                    for (entryNio in stream) {
                        if (FlowFilePathSecurity.isSymlinkOrJunction(entryNio)) {
                            Logger.w { "FlowRunRepository: Skipping symlink/junction run entry '$entryNio'" }
                            continue
                        }
                        if (!Files.isDirectory(entryNio, LinkOption.NOFOLLOW_LINKS)) continue
                        val runId = entryNio.fileName.toString()
                        if (!isSafeSegment(runId)) {
                            Logger.w { "FlowRunRepository: Skipping run directory with unsafe name '$runId'" }
                            continue
                        }
                        val runCanonical = SystemPathSecurity.resolveRealCanonicalPath(entryNio.toString())
                        if (!SystemPathSecurity.isPathWithinDirectory(runCanonical, flowRunsCanonical) ||
                            runCanonical.equals(flowRunsCanonical, ignoreCase = FileUtils.isWindows)
                        ) {
                            Logger.w { "FlowRunRepository: Skipping run directory outside flow_runs root '$runCanonical'" }
                            continue
                        }

                        val runDir = entryNio.toFile()
                        val metadata = readMetadataOrQuarantine(runDir) ?: continue
                        val totalSizeBytes = computeDirectorySizeNoFollow(entryNio)
                        val summary = DurableFlowRunSummary(
                            runId = metadata.runId,
                            jobId = metadata.jobId,
                            flowName = metadata.flowName,
                            flowVersion = metadata.flowVersion,
                            scratchRoot = root,
                            runDirPath = runDir.path,
                            nodeStates = metadata.nodeStates,
                            createdAt = metadata.createdAt,
                            updatedAt = metadata.updatedAt,
                            pinned = metadata.pinned,
                            totalSizeBytes = totalSizeBytes
                        )
                        val existing = summariesByRunId[summary.runId]
                        if (existing == null || summary.updatedAt > existing.updatedAt) {
                            summariesByRunId[summary.runId] = summary
                        }
                    }
                }
            } catch (e: Exception) {
                Logger.e(e) { "FlowRunRepository: Failed scanning flow runs directory '$flowRunsDir'" }
            }
        }
        summariesByRunId.values.sortedByDescending { it.updatedAt }
    }

    /**
     * Marks a run as pinned or unpinned so retention GC respects user-retained runs.
     * Preserves [DurableFlowRun.updatedAt] so unpinning an older run does not artificially
     * promote it ahead of newer runs during LRU retention GC.
     */
    suspend fun setPinned(
        runId: String,
        pinned: Boolean,
        preferredScratchRoot: String? = null
    ): DurableFlowRun? {
        val validRunId = validateRunId(runId)
        if (settingsPersistence.isTransient) return null
        return writeMutex.withLock {
            withContext(Dispatchers.IO) {
                val runLocation = findRunDirectory(validRunId, preferredScratchRoot) ?: return@withContext null
                val (root, runDir) = runLocation
                assertContainedInFlowRunsDir(root, validRunId)

                val metadata = readMetadataOrQuarantine(runDir) ?: return@withContext null
                val updatedMetadata = metadata.copy(pinned = pinned)
                val metadataContent = prettyJson.encodeToString(
                    FlowRunMetadataDocument.serializer(),
                    updatedMetadata
                )
                writeTextAtomically(File(runDir, RUN_METADATA_FILE_NAME), metadataContent)

                // Keep any queued debounced write in sync so a subsequent flush does not revert pinned.
                synchronized(pendingStateLock) {
                    val pending = pendingWrites[validRunId]
                    if (pending != null) {
                        pendingWrites[validRunId] = pending.copy(run = pending.run.copy(pinned = pinned))
                    }
                }

                loadRunFromDir(root, validRunId, runDir)
            }
        }
    }

    /**
     * Safely deletes a flow run directory without following symlinks or Windows directory junctions.
     * Failed deletions (e.g., transient Windows file locks) are routed to [SandboxCleanupManager].
     */
    suspend fun deleteRun(
        runId: String,
        preferredScratchRoot: String? = null
    ): Boolean {
        val validRunId = validateRunId(runId)
        if (settingsPersistence.isTransient) {
            Logger.d { "FlowRunRepository: Transient mode active, suppressing deleteRun for '$validRunId'" }
            return true
        }
        val deleteSeq = sequenceCounter.incrementAndGet()
        synchronized(pendingStateLock) {
            val existing = pendingWrites[validRunId]
            if (existing != null && existing.seq < deleteSeq) {
                pendingWrites.remove(validRunId)
            }
        }

        return writeMutex.withLock {
            val rootsToCheck = linkedSetOf<String>()
            if (!preferredScratchRoot.isNullOrBlank()) {
                rootsToCheck.add(normalizeRoot(preferredScratchRoot))
            }
            scratchDiskManager.getAllCandidateRoots().forEach { rootsToCheck.add(normalizeRoot(it)) }

            var allSucceeded = true
            withContext(Dispatchers.IO) {
                for (root in rootsToCheck) {
                    val deleted = deleteRunInRoot(root, validRunId)
                    if (!deleted) {
                        allSucceeded = false
                    }
                }
            }
            synchronized(pendingStateLock) {
                val existing = pendingWrites[validRunId]
                if (existing != null && existing.seq <= deleteSeq) {
                    pendingWrites.remove(validRunId)
                }
            }
            allSucceeded
        }
    }

    /**
     * Safely deletes a single artifact file or directory under `<runDir>/<relativeArtifactPath>`
     * after validating all segments via [ScratchDiskManager.SAFE_SEGMENT_REGEX], guarding against
     * symlinks/junctions, and enforcing canonical containment inside `<runDir>/artifacts`.
     *
     * Failed deletions are registered with [SandboxCleanupManager.registerFailedDeletion].
     */
    suspend fun deleteArtifactPath(
        scratchRoot: String,
        runId: String,
        relativeArtifactPath: String
    ): Boolean {
        val validRunId = validateRunId(runId)
        val normalizedSegments = validateArtifactRelativePath(relativeArtifactPath)
        if (normalizedSegments.firstOrNull() != ARTIFACTS_DIR_NAME || normalizedSegments.size < 2) {
            throw IllegalArgumentException(
                "Artifact deletion path '$relativeArtifactPath' must target an entry strictly inside '$ARTIFACTS_DIR_NAME/'"
            )
        }
        if (settingsPersistence.isTransient) {
            Logger.d { "FlowRunRepository: Transient mode active, suppressing deleteArtifactPath for '$validRunId'" }
            return true
        }
        val normalizedRelPath = normalizedSegments.joinToString("/")

        return writeMutex.withLock {
            withContext(Dispatchers.IO) {
                val flowRunsDir = File(normalizeRoot(scratchRoot), systemConfig.FLOW_RUNS_DIR_NAME)
                val flowRunsNio = flowRunsDir.toPath()
                if (!Files.exists(flowRunsNio, LinkOption.NOFOLLOW_LINKS)) {
                    return@withContext true
                }
                if (FlowFilePathSecurity.isSymlinkOrJunction(flowRunsNio)) {
                    throw SecurityException("Refusing to traverse symlink/junction flow_runs directory '$flowRunsDir'")
                }

                val runDir = File(flowRunsDir, validRunId)
                if (!Files.exists(runDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    return@withContext true
                }
                if (FlowFilePathSecurity.isSymlinkOrJunction(runDir.toPath())) {
                    throw SecurityException("Refusing to traverse symlink/junction run directory '$runDir'")
                }

                val artifactsDir = File(runDir, ARTIFACTS_DIR_NAME)
                if (!Files.exists(artifactsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    return@withContext true
                }
                if (FlowFilePathSecurity.isSymlinkOrJunction(artifactsDir.toPath())) {
                    throw SecurityException("Refusing to traverse symlink/junction artifacts directory '$artifactsDir'")
                }

                // Walk ancestors checking for symlinks/junctions; unlink leaf symlink/junction directly without following.
                var currentFile = runDir
                for (index in normalizedSegments.indices) {
                    currentFile = File(currentFile, normalizedSegments[index])
                    val currentNio = currentFile.toPath()
                    if (!Files.exists(currentNio, LinkOption.NOFOLLOW_LINKS)) {
                        return@withContext true
                    }
                    val isLeaf = index == normalizedSegments.lastIndex
                    if (FlowFilePathSecurity.isSymlinkOrJunction(currentNio)) {
                        if (isLeaf) {
                            return@withContext try {
                                Files.deleteIfExists(currentNio)
                                Logger.i { "FlowRunRepository: Unlinked symlink/junction artifact '$currentNio'" }
                                true
                            } catch (e: Exception) {
                                Logger.w(e) { "FlowRunRepository: Failed to unlink artifact '$currentNio'" }
                                sandboxCleanupManager.registerFailedDeletion(currentFile.path)
                                false
                            }
                        } else {
                            throw SecurityException("Refusing to traverse symlink/junction ancestor '$currentFile'")
                        }
                    }
                }

                assertContainedInFlowRunsDir(scratchRoot, validRunId, normalizedRelPath)
                try {
                    deleteRecursivelyFn(Path(currentFile.path))
                    Logger.d { "FlowRunRepository: Deleted artifact path '$currentFile'" }
                    true
                } catch (e: Exception) {
                    Logger.w(e) { "FlowRunRepository: Failed to delete artifact '$currentFile'; routing to SandboxCleanupManager" }
                    sandboxCleanupManager.registerFailedDeletion(currentFile.path)
                    false
                }
            }
        }
    }

    /**
     * Enforces configured flow run retention limits (`jobs.maxRetainedFlowRuns` and
     * `jobs.maxFlowRunsTotalSizeMb`) across all candidate scratch roots.
     *
     * Runs referenced in [activeRunIds], associated with [activeJobIds], or marked `pinned = true`
     * are never pruned.
     */
    suspend fun enforceRetentionPolicy(
        activeRunIds: Set<String> = emptySet(),
        activeJobIds: Set<String> = emptySet(),
        maxRetainedRunsOverride: Int? = null,
        maxTotalBytesOverride: Long? = null
    ): FlowRunGcReport {
        if (settingsPersistence.isTransient) {
            return FlowRunGcReport()
        }

        val jobSettings = settingsRepository.settings.value.jobs
        val maxRetainedRuns = maxRetainedRunsOverride ?: jobSettings.effectiveMaxRetainedFlowRuns()
        val maxTotalBytes = maxTotalBytesOverride
            ?: (jobSettings.effectiveMaxFlowRunsTotalSizeMb().toLong() * BYTES_PER_MIB)

        val summaries = listRunSummaries()
        if (summaries.isEmpty()) {
            return FlowRunGcReport()
        }

        // Oldest first for deterministic LRU-by-updatedAt eviction.
        val remaining = summaries.sortedBy { it.updatedAt }.toMutableList()
        var currentTotalBytes = remaining.sumOf { it.totalSizeBytes }
        val deletedRunIds = mutableListOf<String>()
        val failedRunIds = mutableListOf<String>()
        val attemptedIds = mutableSetOf<String>()

        while (remaining.size > maxRetainedRuns || currentTotalBytes > maxTotalBytes) {
            val candidate = remaining.firstOrNull { summary ->
                summary.runId !in attemptedIds &&
                    !summary.pinned &&
                    summary.runId !in activeRunIds &&
                    summary.jobId !in activeJobIds
            } ?: break

            attemptedIds.add(candidate.runId)
            val deleted = deleteRun(candidate.runId, preferredScratchRoot = candidate.scratchRoot)
            if (deleted) {
                remaining.remove(candidate)
                currentTotalBytes = (currentTotalBytes - candidate.totalSizeBytes).coerceAtLeast(0L)
                deletedRunIds.add(candidate.runId)
                Logger.i {
                    "FlowRunRepository: GC pruned flow run '${candidate.runId}' " +
                        "(${candidate.totalSizeBytes} bytes)"
                }
            } else {
                failedRunIds.add(candidate.runId)
                Logger.w { "FlowRunRepository: GC failed to delete flow run '${candidate.runId}'" }
            }
        }

        return FlowRunGcReport(
            deletedRunIds = deletedRunIds,
            failedRunIds = failedRunIds,
            remainingRunCount = remaining.size,
            remainingTotalBytes = currentTotalBytes
        )
    }

    private suspend fun persistPendingIfDirty() {
        if (settingsPersistence.isTransient) {
            synchronized(pendingStateLock) {
                pendingWrites.clear()
                persistedVersion.value = dirtyVersion.value
            }
            return
        }
        try {
            writeMutex.withLock {
                while (true) {
                    val (targetVersion, batch) = synchronized(pendingStateLock) {
                        val ver = dirtyVersion.value
                        val entries = pendingWrites.values.toList()
                        ver to entries
                    }
                    if (batch.isEmpty() && targetVersion <= persistedVersion.value) {
                        break
                    }
                    withContext(Dispatchers.IO) {
                        for (entry in batch) {
                            try {
                                persistRunToDisk(entry.run, writeSnapshotAlways = entry.writeSnapshot)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                Logger.e(e) {
                                    "FlowRunRepository: Error persisting debounced state for run '${entry.run.runId}'; " +
                                        "continuing remaining queued runs"
                                }
                            }
                        }
                    }
                    synchronized(pendingStateLock) {
                        for (entry in batch) {
                            val current = pendingWrites[entry.run.runId]
                            if (current != null && current.seq <= entry.seq) {
                                pendingWrites.remove(entry.run.runId)
                            }
                        }
                    }
                    persistedVersion.value = targetVersion
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Logger.e(e) { "FlowRunRepository: Error persisting debounced flow run state; writer remains active" }
        }
    }

    private fun persistRunToDisk(run: DurableFlowRun, writeSnapshotAlways: Boolean) {
        val validRunId = validateRunId(run.runId)
        assertContainedInFlowRunsDir(run.scratchRoot, validRunId)
        val runDir = resolveRunDir(run.scratchRoot, validRunId)
        Files.createDirectories(runDir.toPath())

        val snapshotFile = File(runDir, FLOW_SNAPSHOT_FILE_NAME)
        if (writeSnapshotAlways || !snapshotFile.exists()) {
            val snapshotDoc = FlowSnapshotDocument(
                schemaVersion = run.schemaVersion,
                flowSnapshot = run.flowSnapshot,
                subflowSnapshots = run.subflowSnapshots
            )
            val snapshotContent = prettyJson.encodeToString(FlowSnapshotDocument.serializer(), snapshotDoc)
            writeTextAtomically(snapshotFile, snapshotContent)
        }

        val metadataDoc = FlowRunMetadataDocument(
            schemaVersion = run.schemaVersion,
            runId = validRunId,
            jobId = run.jobId,
            flowName = run.flowName,
            flowVersion = run.flowVersion,
            scratchRoot = normalizeRoot(run.scratchRoot),
            nodeStates = run.nodeStates,
            createdAt = run.createdAt,
            updatedAt = run.updatedAt,
            pinned = run.pinned
        )
        val metadataContent = prettyJson.encodeToString(FlowRunMetadataDocument.serializer(), metadataDoc)
        writeTextAtomically(File(runDir, RUN_METADATA_FILE_NAME), metadataContent)

        val checkpoint = run.checkpoint
        val checkpointFile = File(runDir, CHECKPOINT_FILE_NAME)
        if (checkpoint != null) {
            val persistedCheckpoint = spillLargeComputedValues(run, validRunId, runDir, checkpoint)
            val checkpointContent = prettyJson.encodeToString(FlowRunCheckpoint.serializer(), persistedCheckpoint)
            writeTextAtomically(checkpointFile, checkpointContent)
        } else {
            val checkpointNio = checkpointFile.toPath()
            if (Files.exists(checkpointNio, LinkOption.NOFOLLOW_LINKS) &&
                !FlowFilePathSecurity.isSymlinkOrJunction(checkpointNio)
            ) {
                Files.deleteIfExists(checkpointNio)
            }
        }
    }

    private fun spillLargeComputedValues(
        run: DurableFlowRun,
        validRunId: String,
        runDir: File,
        checkpoint: FlowRunCheckpoint
    ): FlowRunCheckpoint {
        if (checkpoint.computedValues.isEmpty()) return checkpoint

        // Deduplicate by (nodeId, portId) keeping the latest entry so two large values for the same
        // port cannot overwrite each other's spill file and break SHA-256 verification on reload.
        val deduplicatedByPort = linkedMapOf<Pair<Long, String>, ComputedPortValue>()
        for (entry in checkpoint.computedValues) {
            deduplicatedByPort[entry.nodeId to entry.portId] = entry
        }

        val updatedEntries = deduplicatedByPort.values.map { entry ->
            when (val payload = entry.payload) {
                is ComputedValuePayload.SpillRef -> {
                    val segments = validateArtifactRelativePath(payload.relativePath)
                    if (segments.firstOrNull() != ARTIFACTS_DIR_NAME || segments.size < 2) {
                        throw SecurityException(
                            "Spill reference '${payload.relativePath}' escapes run artifacts directory"
                        )
                    }
                    val normalizedRelPath = segments.joinToString("/")
                    assertContainedInFlowRunsDir(run.scratchRoot, validRunId, normalizedRelPath)
                    if (normalizedRelPath == payload.relativePath) {
                        entry
                    } else {
                        entry.copy(payload = payload.copy(relativePath = normalizedRelPath))
                    }
                }

                is ComputedValuePayload.Inline -> {
                    val encoded = compactJson.encodeToString(JsonElement.serializer(), payload.value)
                    val encodedBytes = encoded.toByteArray(StandardCharsets.UTF_8)
                    if (encodedBytes.size > spillThresholdBytes) {
                        val attempt = (run.nodeStates[entry.nodeId]?.attempt ?: 0).coerceAtLeast(0)
                        val nodeDirSegment = validateArtifactSegment(
                            "node_${entry.nodeId}_a$attempt",
                            "node artifact directory"
                        )
                        val safePortSegment = sanitizePortSegment(entry.portId)
                        val fileSegment = validateArtifactSegment(
                            "output_$safePortSegment.json",
                            "spill output file"
                        )
                        val relativePath = "$ARTIFACTS_DIR_NAME/$nodeDirSegment/$fileSegment"
                        assertContainedInFlowRunsDir(run.scratchRoot, validRunId, relativePath)

                        val spillFile = File(runDir, relativePath)
                        writeTextAtomically(spillFile, encoded)
                        val digest = sha256Hex(encodedBytes)
                        Logger.d {
                            "FlowRunRepository: Spilled computed value (${encodedBytes.size} bytes) for " +
                                "run '$validRunId' node ${entry.nodeId} port '${entry.portId}' to '$relativePath'"
                        }
                        entry.copy(
                            payload = ComputedValuePayload.SpillRef(
                                relativePath = relativePath,
                                byteSize = encodedBytes.size.toLong(),
                                sha256 = digest
                            )
                        )
                    } else {
                        entry
                    }
                }
            }
        }

        return checkpoint.copy(computedValues = updatedEntries)
    }

    private fun hydrateSpilledComputedValues(
        scratchRoot: String,
        validRunId: String,
        runDir: File,
        checkpoint: FlowRunCheckpoint
    ): FlowRunCheckpoint {
        if (checkpoint.computedValues.none { it.payload is ComputedValuePayload.SpillRef }) {
            return checkpoint
        }

        val hydratedEntries = checkpoint.computedValues.map { entry ->
            when (val payload = entry.payload) {
                is ComputedValuePayload.Inline -> entry
                is ComputedValuePayload.SpillRef -> {
                    val segments = validateArtifactRelativePath(payload.relativePath)
                    if (segments.firstOrNull() != ARTIFACTS_DIR_NAME || segments.size < 2) {
                        throw SecurityException(
                            "Spill reference '${payload.relativePath}' escapes run artifacts directory"
                        )
                    }
                    val normalizedRelPath = segments.joinToString("/")
                    assertContainedInFlowRunsDir(scratchRoot, validRunId, normalizedRelPath)

                    val spillFile = File(runDir, normalizedRelPath)
                    val spillNio = spillFile.toPath()
                    if (FlowFilePathSecurity.isSymlinkOrJunction(spillNio)) {
                        throw SecurityException("Spill file '$spillFile' cannot be a symlink or junction")
                    }
                    if (!Files.exists(spillNio, LinkOption.NOFOLLOW_LINKS)) {
                        throw IOException("Missing spilled computed value file '$spillFile'")
                    }
                    val rawBytes = Files.readAllBytes(spillNio)
                    val expectedSha = payload.sha256
                    if (!expectedSha.isNullOrBlank()) {
                        val actualSha = sha256Hex(rawBytes)
                        if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                            throw IOException(
                                "Checksum mismatch for spilled value '${payload.relativePath}' " +
                                    "(expected=$expectedSha, actual=$actualSha)"
                            )
                        }
                    }
                    val text = rawBytes.toString(StandardCharsets.UTF_8)
                    val decoded = compactJson.decodeFromString(JsonElement.serializer(), text)
                    entry.copy(payload = ComputedValuePayload.Inline(decoded))
                }
            }
        }

        return checkpoint.copy(computedValues = hydratedEntries)
    }

    private fun loadRunFromDir(
        scratchRoot: String,
        validRunId: String,
        runDir: File
    ): DurableFlowRun? {
        assertContainedInFlowRunsDir(scratchRoot, validRunId)

        val metadata = readMetadataOrQuarantine(runDir) ?: return null
        val snapshot = readSnapshotOrQuarantine(runDir) ?: return null
        val checkpoint = readCheckpointOrQuarantine(scratchRoot, validRunId, runDir)

        return DurableFlowRun(
            schemaVersion = metadata.schemaVersion,
            runId = metadata.runId,
            jobId = metadata.jobId,
            flowName = metadata.flowName,
            flowVersion = metadata.flowVersion,
            flowSnapshot = snapshot.flowSnapshot,
            subflowSnapshots = snapshot.subflowSnapshots,
            scratchRoot = normalizeRoot(scratchRoot),
            nodeStates = metadata.nodeStates,
            checkpoint = checkpoint,
            createdAt = metadata.createdAt,
            updatedAt = metadata.updatedAt,
            pinned = metadata.pinned
        )
    }

    private fun readMetadataOrQuarantine(runDir: File): FlowRunMetadataDocument? {
        val file = File(runDir, RUN_METADATA_FILE_NAME)
        val nio = file.toPath()
        if (!Files.exists(nio, LinkOption.NOFOLLOW_LINKS)) return null
        if (FlowFilePathSecurity.isSymlinkOrJunction(nio)) {
            Logger.w { "FlowRunRepository: Refusing symlink/junction metadata file '$file'" }
            return null
        }
        return try {
            val content = Files.readString(nio, StandardCharsets.UTF_8)
            if (content.isBlank()) {
                throw IllegalArgumentException("Empty $RUN_METADATA_FILE_NAME")
            }
            val decoded = prettyJson.decodeFromString(FlowRunMetadataDocument.serializer(), content)
            if (decoded.schemaVersion < 1 || decoded.schemaVersion > DurableFlowRun.CURRENT_SCHEMA_VERSION) {
                throw IllegalArgumentException("Unsupported run schemaVersion=${decoded.schemaVersion}")
            }
            if (!isSafeSegment(decoded.runId) || decoded.runId != runDir.name) {
                throw IllegalArgumentException(
                    "Mismatched or unsafe metadata runId='${decoded.runId}' for directory '${runDir.name}'"
                )
            }
            decoded
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            quarantineCorruptFile(file, t)
            null
        }
    }

    private fun readSnapshotOrQuarantine(runDir: File): FlowSnapshotDocument? {
        val file = File(runDir, FLOW_SNAPSHOT_FILE_NAME)
        val nio = file.toPath()
        if (!Files.exists(nio, LinkOption.NOFOLLOW_LINKS)) return null
        if (FlowFilePathSecurity.isSymlinkOrJunction(nio)) {
            Logger.w { "FlowRunRepository: Refusing symlink/junction snapshot file '$file'" }
            return null
        }
        return try {
            val content = Files.readString(nio, StandardCharsets.UTF_8)
            if (content.isBlank()) {
                throw IllegalArgumentException("Empty $FLOW_SNAPSHOT_FILE_NAME")
            }
            val decoded = prettyJson.decodeFromString(FlowSnapshotDocument.serializer(), content)
            if (decoded.schemaVersion < 1 || decoded.schemaVersion > DurableFlowRun.CURRENT_SCHEMA_VERSION) {
                throw IllegalArgumentException("Unsupported snapshot schemaVersion=${decoded.schemaVersion}")
            }
            decoded
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            quarantineCorruptFile(file, t)
            null
        }
    }

    private fun readCheckpointOrQuarantine(
        scratchRoot: String,
        validRunId: String,
        runDir: File
    ): FlowRunCheckpoint? {
        val file = File(runDir, CHECKPOINT_FILE_NAME)
        val nio = file.toPath()
        if (!Files.exists(nio, LinkOption.NOFOLLOW_LINKS)) return null
        if (FlowFilePathSecurity.isSymlinkOrJunction(nio)) {
            Logger.w { "FlowRunRepository: Refusing symlink/junction checkpoint file '$file'" }
            return null
        }
        return try {
            val content = Files.readString(nio, StandardCharsets.UTF_8)
            if (content.isBlank()) {
                throw IllegalArgumentException("Empty $CHECKPOINT_FILE_NAME")
            }
            val decoded = prettyJson.decodeFromString(FlowRunCheckpoint.serializer(), content)
            hydrateSpilledComputedValues(scratchRoot, validRunId, runDir, decoded)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            quarantineCorruptFile(file, t)
            null
        }
    }

    private fun quarantineCorruptFile(corruptFile: File, cause: Throwable) {
        val epochMs = clockEpochMs()
        val parent = corruptFile.parentFile
        val baseName = corruptFile.name.removeSuffix(".json")
        val backupFile = File(parent, "$baseName.corrupt.$epochMs.bak")
        try {
            if (Files.exists(corruptFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.move(
                        corruptFile.toPath(),
                        backupFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (_: Exception) {
                    Files.copy(
                        corruptFile.toPath(),
                        backupFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    Files.deleteIfExists(corruptFile.toPath())
                }
            }
            Logger.w(cause) {
                "FlowRunRepository: Quarantined corrupt file '${corruptFile.name}' to '${backupFile.name}'"
            }
        } catch (moveErr: Exception) {
            Logger.e(moveErr) {
                "FlowRunRepository: Failed to quarantine corrupt file '${corruptFile.path}'"
            }
        }
    }

    private suspend fun deleteRunInRoot(root: String, validRunId: String): Boolean {
        val flowRunsDir = File(root, systemConfig.FLOW_RUNS_DIR_NAME)
        val flowRunsNio = flowRunsDir.toPath()
        if (!Files.exists(flowRunsNio, LinkOption.NOFOLLOW_LINKS)) return true
        if (FlowFilePathSecurity.isSymlinkOrJunction(flowRunsNio)) {
            throw SecurityException("Refusing to traverse symlink/junction flow_runs directory '$flowRunsDir'")
        }

        val runDir = File(flowRunsDir, validRunId)
        val runNio = runDir.toPath()
        if (!Files.exists(runNio, LinkOption.NOFOLLOW_LINKS)) return true

        if (FlowFilePathSecurity.isSymlinkOrJunction(runNio)) {
            return try {
                Files.deleteIfExists(runNio)
                Logger.i { "FlowRunRepository: Unlinked symlink/junction run directory '$runNio'" }
                true
            } catch (e: Exception) {
                Logger.w(e) { "FlowRunRepository: Failed to unlink symlink/junction run '$runNio'" }
                sandboxCleanupManager.registerFailedDeletion(runDir.path)
                false
            }
        }

        val flowRunsCanonical = SystemPathSecurity.resolveRealCanonicalPath(flowRunsDir.path)
        val runCanonical = SystemPathSecurity.resolveRealCanonicalPath(runDir.path)
        if (!SystemPathSecurity.isPathWithinDirectory(runCanonical, flowRunsCanonical) ||
            runCanonical.equals(flowRunsCanonical, ignoreCase = FileUtils.isWindows)
        ) {
            throw SecurityException("Flow run directory '$runCanonical' escapes flow_runs root '$flowRunsCanonical'")
        }

        return try {
            deleteRecursivelyFn(Path(runDir.path))
            Logger.d { "FlowRunRepository: Deleted flow run directory '$runDir'" }
            true
        } catch (e: Exception) {
            Logger.w(e) { "FlowRunRepository: Failed to delete flow run '$runDir'; routing to SandboxCleanupManager" }
            sandboxCleanupManager.registerFailedDeletion(runDir.path)
            false
        }
    }

    private fun findRunDirectory(validRunId: String, preferredScratchRoot: String?): Pair<String, File>? {
        val candidateRoots = linkedSetOf<String>()
        if (!preferredScratchRoot.isNullOrBlank()) {
            candidateRoots.add(normalizeRoot(preferredScratchRoot))
        }
        scratchDiskManager.getAllCandidateRoots().forEach { candidateRoots.add(normalizeRoot(it)) }

        for (root in candidateRoots) {
            val flowRunsDir = File(root, systemConfig.FLOW_RUNS_DIR_NAME)
            val flowRunsNio = flowRunsDir.toPath()
            if (!Files.exists(flowRunsNio, LinkOption.NOFOLLOW_LINKS)) continue
            if (FlowFilePathSecurity.isSymlinkOrJunction(flowRunsNio)) continue

            val runDir = File(flowRunsDir, validRunId)
            val runNio = runDir.toPath()
            if (!Files.exists(runNio, LinkOption.NOFOLLOW_LINKS)) continue
            if (FlowFilePathSecurity.isSymlinkOrJunction(runNio)) {
                throw SecurityException("Flow run directory '$runDir' cannot be a symlink or junction")
            }
            return root to runDir
        }
        return null
    }

    private fun assertContainedInFlowRunsDir(
        scratchRoot: String,
        validRunId: String,
        relativeSubpath: String? = null
    ) {
        val flowRunsDir = File(normalizeRoot(scratchRoot), systemConfig.FLOW_RUNS_DIR_NAME)
        if (FlowFilePathSecurity.isSymlinkOrJunction(flowRunsDir.toPath())) {
            throw SecurityException("Flow runs root directory '$flowRunsDir' cannot be a symlink or junction")
        }
        val flowRunsCanonical = SystemPathSecurity.resolveRealCanonicalPath(flowRunsDir.path)

        val runDir = File(flowRunsDir, validRunId)
        if (FlowFilePathSecurity.isSymlinkOrJunction(runDir.toPath())) {
            throw SecurityException("Flow run directory '$runDir' cannot be a symlink or junction")
        }
        val runDirCanonical = SystemPathSecurity.resolveRealCanonicalPath(runDir.path)
        if (!SystemPathSecurity.isPathWithinDirectory(runDirCanonical, flowRunsCanonical) ||
            runDirCanonical.equals(flowRunsCanonical, ignoreCase = FileUtils.isWindows)
        ) {
            throw SecurityException("Flow run directory '$runDirCanonical' escapes flow_runs root '$flowRunsCanonical'")
        }

        if (relativeSubpath != null) {
            val segments = validateArtifactRelativePath(relativeSubpath)
            var current = runDir
            for (segment in segments) {
                current = File(current, segment)
                if (FlowFilePathSecurity.isSymlinkOrJunction(current.toPath())) {
                    throw SecurityException("Artifact path '$current' traverses a symlink or junction")
                }
            }
            val targetCanonical = SystemPathSecurity.resolveRealCanonicalPath(current.path)
            if (!SystemPathSecurity.isPathWithinDirectory(targetCanonical, runDirCanonical) ||
                targetCanonical.equals(runDirCanonical, ignoreCase = FileUtils.isWindows) ||
                !SystemPathSecurity.isPathWithinDirectory(targetCanonical, flowRunsCanonical)
            ) {
                throw SecurityException("Artifact path '$targetCanonical' escapes flow run directory '$runDirCanonical'")
            }
        }
    }

    private fun computeDirectorySizeNoFollow(root: NioPath): Long {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return 0L
        val attrs = try {
            Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            return 0L
        }
        if (FlowFilePathSecurity.isSymlinkOrJunction(root)) {
            return 0L
        }
        if (!attrs.isDirectory) {
            return attrs.size().coerceAtLeast(0L)
        }
        var total = 0L
        try {
            Files.newDirectoryStream(root).use { stream ->
                for (child in stream) {
                    total += computeDirectorySizeNoFollow(child)
                }
            }
        } catch (e: Exception) {
            Logger.w(e) { "FlowRunRepository: Failed measuring directory size for '$root'" }
        }
        return total
    }

    private fun normalizeRoot(root: String): String =
        root.trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }

    companion object {
        const val RUN_METADATA_FILE_NAME: String = "run.json"
        const val FLOW_SNAPSHOT_FILE_NAME: String = "flow_snapshot.json"
        const val CHECKPOINT_FILE_NAME: String = "checkpoint.json"
        const val ARTIFACTS_DIR_NAME: String = "artifacts"
        const val SPILL_THRESHOLD_BYTES: Int = 64 * 1024
        const val DEFAULT_SAVE_DEBOUNCE_MS: Long = 350L
        private const val BYTES_PER_MIB: Long = 1024L * 1024L
        private const val PORT_HASH_SUFFIX_CHARS: Int = 8
        private val UNSAFE_SEGMENT_CHAR_REGEX: Regex = Regex("[^a-zA-Z0-9._-]")

        /**
         * Returns `true` if [segment] strictly matches [ScratchDiskManager.SAFE_SEGMENT_REGEX]
         * and contains no `.` or `..` traversal sequences.
         */
        fun isSafeSegment(segment: String): Boolean =
            ScratchDiskManager.SAFE_SEGMENT_REGEX.matches(segment) &&
                segment != "." &&
                segment != ".." &&
                !segment.contains("..")

        /**
         * Validates a flow [runId] against [ScratchDiskManager.SAFE_SEGMENT_REGEX].
         */
        fun validateRunId(runId: String): String =
            ScratchDiskManager.validateSegment(runId, "runId")

        /**
         * Validates a single artifact path segment against [ScratchDiskManager.SAFE_SEGMENT_REGEX].
         */
        fun validateArtifactSegment(segment: String, label: String = "artifact segment"): String =
            ScratchDiskManager.validateSegment(segment, label)

        /**
         * Splits and validates every segment of a relative artifact path (rejecting absolute paths,
         * empty segments, `..`, and non-conforming characters).
         */
        fun validateArtifactRelativePath(relativePath: String): List<String> {
            val trimmed = relativePath.trim()
            if (trimmed.isEmpty() ||
                trimmed.startsWith("/") ||
                trimmed.startsWith("\\") ||
                trimmed.contains('\u0000')
            ) {
                throw IllegalArgumentException("Invalid relative artifact path '$relativePath'")
            }
            val segments = trimmed.replace('\\', '/').split('/')
            if (segments.isEmpty() || segments.any { it.isEmpty() }) {
                throw IllegalArgumentException("Invalid relative artifact path '$relativePath'")
            }
            return segments.map { validateArtifactSegment(it, "artifact segment") }
        }

        private const val MAX_DIRECT_PORT_SEGMENT_CHARS: Int = 80

        private fun sanitizePortSegment(portId: String): String {
            if (isSafeSegment(portId) && portId.length <= MAX_DIRECT_PORT_SEGMENT_CHARS) {
                return portId
            }
            var cleaned = portId.replace(UNSAFE_SEGMENT_CHAR_REGEX, "_")
            while (".." in cleaned) {
                cleaned = cleaned.replace("..", "_")
            }
            cleaned = cleaned.take(MAX_DIRECT_PORT_SEGMENT_CHARS).ifBlank { "port" }
            if (cleaned == "." || cleaned == "..") {
                cleaned = "port"
            }
            val hashSuffix = sha256Hex(portId.toByteArray(StandardCharsets.UTF_8)).take(PORT_HASH_SUFFIX_CHARS)
            return "${cleaned}_$hashSuffix"
        }

        private fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val unsigned = b.toInt() and 0xFF
                    append(HEX_CHARS[unsigned ushr 4])
                    append(HEX_CHARS[unsigned and 0x0F])
                }
            }
        }

        private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()
    }
}
