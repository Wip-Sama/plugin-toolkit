package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.io.files.Path
import org.wip.plugintoolkit.core.DefaultSystemConfig
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.ScratchDiskConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Manages allocation, prioritization, and cleanup of scratch disk storage locations.
 *
 * When multiple scratch disks are configured, they are prioritized based on their priority rank.
 * If configured scratch disks are inaccessible or full, operations gracefully fall back to the
 * default AppData scratch location.
 */
class ScratchDiskManager(
    private val settingsRepository: SettingsRepository? = null,
    private val settingsPersistence: SettingsPersistence? = null,
    private val customScratchDisksProvider: (() -> List<ScratchDiskConfig>)? = null,
    private val customFallbackDirProvider: (() -> String)? = null,
    private val appConfig: SystemConfig? = null
) {

    companion object {
        const val MIN_FREE_SPACE_BYTES: Long = 10L * 1024L * 1024L // 10 MB minimum space
        const val JOBS_SUBDIR: String = "jobs"
        const val SANDBOX_SUBDIR: String = "sandbox"
        val SAFE_SEGMENT_REGEX: Regex = Regex("^[a-zA-Z0-9._-]+$")

        /**
         * Validates that a `jobId` or `nodeSubpath` strictly matches [SAFE_SEGMENT_REGEX]
         * and does not contain `.` or `..` traversal components.
         */
        internal fun validateSegment(value: String, label: String): String {
            if (!SAFE_SEGMENT_REGEX.matches(value) || value == "." || value == ".." || value.contains("..")) {
                Logger.w { "ScratchDiskManager: Rejected invalid $label '$value'" }
                throw IllegalArgumentException(
                    "Invalid $label '$value': must match ${SAFE_SEGMENT_REGEX.pattern} and not contain '..'"
                )
            }
            return value
        }

        /**
         * Asserts that `$root/jobs/$validJobId/sandbox` (and optional [nodeSubpath]) resolves
         * canonically inside `$root/jobs` and does not traverse symbolic links or junctions.
         */
        internal fun assertContainedInJobsDir(
            root: String,
            validJobId: String,
            nodeSubpath: String? = null
        ) {
            val jobsRootFile = File(root, JOBS_SUBDIR)
            val jobsRootNio = jobsRootFile.toPath()
            if (FlowFilePathSecurity.isSymlinkOrJunction(jobsRootNio)) {
                throw SecurityException("Jobs root directory '$jobsRootFile' cannot be a symlink or junction")
            }
            val jobsRootCanonical = SystemPathSecurity.resolveRealCanonicalPath(jobsRootFile.path)

            val jobDirFile = File(jobsRootFile, validJobId)
            if (FlowFilePathSecurity.isSymlinkOrJunction(jobDirFile.toPath())) {
                throw SecurityException("Job directory '$jobDirFile' cannot be a symlink or junction")
            }
            val jobDirCanonical = SystemPathSecurity.resolveRealCanonicalPath(jobDirFile.path)
            if (!SystemPathSecurity.isPathWithinDirectory(jobDirCanonical, jobsRootCanonical) ||
                jobDirCanonical.equals(jobsRootCanonical, ignoreCase = FileUtils.isWindows)
            ) {
                throw SecurityException("Job directory '$jobDirCanonical' escapes jobs root '$jobsRootCanonical'")
            }

            val sandboxFile = File(jobDirFile, SANDBOX_SUBDIR)
            if (FlowFilePathSecurity.isSymlinkOrJunction(sandboxFile.toPath())) {
                throw SecurityException("Job sandbox directory '$sandboxFile' cannot be a symlink or junction")
            }
            val sandboxCanonical = SystemPathSecurity.resolveRealCanonicalPath(sandboxFile.path)
            if (!SystemPathSecurity.isPathWithinDirectory(sandboxCanonical, jobsRootCanonical) ||
                sandboxCanonical.equals(jobsRootCanonical, ignoreCase = FileUtils.isWindows)
            ) {
                throw SecurityException("Job sandbox '$sandboxCanonical' escapes jobs root '$jobsRootCanonical'")
            }

            if (nodeSubpath != null) {
                val nodeFile = File(sandboxFile, nodeSubpath)
                if (FlowFilePathSecurity.isSymlinkOrJunction(nodeFile.toPath())) {
                    throw SecurityException("Node sandbox directory '$nodeFile' cannot be a symlink or junction")
                }
                val nodeCanonical = SystemPathSecurity.resolveRealCanonicalPath(nodeFile.path)
                if (!SystemPathSecurity.isPathWithinDirectory(nodeCanonical, sandboxCanonical) ||
                    nodeCanonical.equals(sandboxCanonical, ignoreCase = FileUtils.isWindows) ||
                    !SystemPathSecurity.isPathWithinDirectory(nodeCanonical, jobsRootCanonical)
                ) {
                    throw SecurityException("Node sandbox '$nodeCanonical' escapes job sandbox '$sandboxCanonical'")
                }
            }
        }

        /**
         * Canonical single-pass orphan `sandbox/` cleanup for a single scratch [root].
         * Deletes only `$root/jobs/<jobId>/sandbox` for inactive jobs, preserves non-sandbox job
         * metadata, validates job directory names, enforces canonical containment in `$root/jobs`,
         * and never follows symlinks or Windows directory junctions.
         */
        fun cleanOrphanSandboxesInRoot(
            root: String,
            activeJobIds: Set<String>,
            onDeletionFailed: ((String, Exception) -> Unit)? = null
        ) {
            val jobsDirFile = File(root, JOBS_SUBDIR)
            val jobsDirNio = jobsDirFile.toPath()
            if (!Files.exists(jobsDirNio, LinkOption.NOFOLLOW_LINKS)) return
            if (FlowFilePathSecurity.isSymlinkOrJunction(jobsDirNio)) {
                Logger.w { "ScratchDiskManager: Skipping symlink/junction jobs directory '$jobsDirFile'" }
                return
            }
            if (!Files.isDirectory(jobsDirNio, LinkOption.NOFOLLOW_LINKS)) return

            try {
                val jobsRootCanonical = SystemPathSecurity.resolveRealCanonicalPath(jobsDirFile.path)
                Files.newDirectoryStream(jobsDirNio).use { stream ->
                    for (entryNio in stream) {
                        if (FlowFilePathSecurity.isSymlinkOrJunction(entryNio)) {
                            Logger.w { "ScratchDiskManager: Skipping symlink/junction job entry '$entryNio' during orphan cleanup" }
                            continue
                        }
                        if (!Files.isDirectory(entryNio, LinkOption.NOFOLLOW_LINKS)) continue

                        val jobId = entryNio.fileName.toString()
                        if (!SAFE_SEGMENT_REGEX.matches(jobId) || jobId == "." || jobId == ".." || jobId.contains("..")) {
                            Logger.w { "ScratchDiskManager: Skipping job directory with unsafe name '$jobId'" }
                            continue
                        }
                        if (activeJobIds.contains(jobId)) continue

                        val sandboxNio = entryNio.resolve(SANDBOX_SUBDIR)
                        if (!Files.exists(sandboxNio, LinkOption.NOFOLLOW_LINKS)) continue

                        try {
                            if (FlowFilePathSecurity.isSymlinkOrJunction(sandboxNio)) {
                                // Unlink symlink/junction directly without touching external target
                                Files.deleteIfExists(sandboxNio)
                                Logger.i { "ScratchDiskManager: Unlinked symlink/junction orphan sandbox '$sandboxNio'" }
                            } else {
                                val sandboxCanonical = SystemPathSecurity.resolveRealCanonicalPath(sandboxNio.toString())
                                if (!SystemPathSecurity.isPathWithinDirectory(sandboxCanonical, jobsRootCanonical) ||
                                    sandboxCanonical.equals(jobsRootCanonical, ignoreCase = FileUtils.isWindows)
                                ) {
                                    Logger.w {
                                        "ScratchDiskManager: Refusing to delete sandbox '$sandboxCanonical' outside jobs root '$jobsRootCanonical'"
                                    }
                                    continue
                                }
                                deleteRecursively(Path(sandboxNio.toString()))
                                Logger.i { "ScratchDiskManager: Cleaned orphan sandbox '$sandboxNio'" }
                            }
                        } catch (e: Exception) {
                            Logger.w(e) { "ScratchDiskManager: Failed to delete orphan sandbox '$sandboxNio'" }
                            onDeletionFailed?.invoke(sandboxNio.toString(), e)
                        }
                    }
                }
            } catch (e: Exception) {
                Logger.e(e) { "ScratchDiskManager: Error scanning scratch root '$root' for orphans" }
            }
        }
    }

    /**
     * Retrieves the currently configured scratch disks from settings or custom provider.
     */
    fun getConfiguredScratchDisks(): List<ScratchDiskConfig> {
        return customScratchDisksProvider?.invoke()
            ?: settingsRepository?.settings?.value?.general?.scratchDisks
            ?: emptyList()
    }

    /**
     * Returns the default fallback scratch directory in AppData.
     */
    fun getDefaultScratchDir(): String {
        return customFallbackDirProvider?.invoke()
            ?: settingsPersistence?.getSettingsDir()
            ?: settingsRepository?.persistence?.getSettingsDir()
            ?: appConfig?.getAppDataDir()
            ?: DefaultSystemConfig().getAppDataDir()
    }

    /**
     * Resolves the highest priority available scratch root directory.
     * Evaluates configured disks in priority order (ascending: 1 is highest priority).
     * Falls back to AppData if no configured disks are usable.
     */
    fun resolveScratchRoot(): String {
        val configured = getConfiguredScratchDisks()
            .filter { it.enabled && it.path.isNotBlank() }
            .sortedWith(compareBy<ScratchDiskConfig> { it.priority }.thenBy { it.path })

        for (disk in configured) {
            val normalizedPath = disk.path.trim().replace('\\', '/')
            if (isDiskUsable(normalizedPath)) {
                Logger.d { "ScratchDiskManager: Selected scratch disk '$normalizedPath' with priority ${disk.priority}" }
                return normalizedPath
            } else {
                Logger.w { "ScratchDiskManager: Scratch disk '$normalizedPath' (priority ${disk.priority}) is not accessible or writable. Trying next disk." }
            }
        }

        val fallback = getDefaultScratchDir().replace('\\', '/')
        Logger.d { "ScratchDiskManager: Using default AppData scratch directory '$fallback'" }
        return fallback
    }

    /**
     * Determines whether a directory path exists or can be created, is writable, and has sufficient free space.
     */
    fun isDiskUsable(path: String): Boolean {
        return try {
            val file = File(path)
            if (!file.exists()) {
                val created = file.mkdirs()
                if (!created && !file.exists()) return false
            }
            if (!file.isDirectory || !file.canWrite()) return false

            val usable = file.usableSpace
            if (usable in 1 until MIN_FREE_SPACE_BYTES) {
                Logger.w { "ScratchDiskManager: Path '$path' has low free space ($usable bytes)" }
                return false
            }
            true
        } catch (e: Exception) {
            Logger.w(e) { "ScratchDiskManager: Failed to check path '$path'" }
            false
        }
    }

    private fun resolveRootForJob(validJobId: String, preferredRoot: String?): String {
        if (!preferredRoot.isNullOrBlank()) {
            return preferredRoot.trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }
        }

        // Check if sandbox already exists on any candidate root (e.g. paused job) without following links
        val candidateRoots = getAllCandidateRoots()
        for (root in candidateRoots) {
            val normalizedRoot = root.trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }
            val candidateNio = File(File(File(normalizedRoot, JOBS_SUBDIR), validJobId), SANDBOX_SUBDIR).toPath()
            if (Files.exists(candidateNio, LinkOption.NOFOLLOW_LINKS)) {
                return normalizedRoot
            }
        }

        return resolveScratchRoot().trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }
    }

    /**
     * Returns the sandbox directory for a given job after validating [jobId] and asserting
     * canonical containment inside `$root/jobs`.
     * If [preferredRoot] is provided, uses that scratch root.
     * Otherwise, checks whether an existing sandbox directory exists across candidate roots.
     * If none exists, allocates one on the highest-priority usable scratch root.
     */
    fun getJobSandboxDir(jobId: String, preferredRoot: String? = null): String {
        val validJobId = validateSegment(jobId, "jobId")
        val root = resolveRootForJob(validJobId, preferredRoot)
        assertContainedInJobsDir(root, validJobId)
        val prefix = if (root == "/") "" else root
        return "$prefix/$JOBS_SUBDIR/$validJobId/$SANDBOX_SUBDIR"
    }

    /**
     * Returns a node-specific sandbox directory inside a job's sandbox after validating
     * both [jobId] and [nodeSubpath] and asserting canonical containment.
     */
    fun getJobNodeSandboxDir(jobId: String, nodeSubpath: String, preferredRoot: String? = null): String {
        val validJobId = validateSegment(jobId, "jobId")
        val validNodeSubpath = validateSegment(nodeSubpath, "nodeSubpath")
        val root = resolveRootForJob(validJobId, preferredRoot)
        assertContainedInJobsDir(root, validJobId, validNodeSubpath)
        val prefix = if (root == "/") "" else root
        return "$prefix/$JOBS_SUBDIR/$validJobId/$SANDBOX_SUBDIR/$validNodeSubpath"
    }

    /**
     * Deletes the `sandbox/` directory for the specified job across all scratch locations
     * after validating [jobId], asserting canonical containment in `$root/jobs`, and refusing
     * to traverse symbolic links or Windows directory junctions.
     */
    fun deleteJobSandbox(jobId: String, preferredRoot: String? = null) {
        val validJobId = validateSegment(jobId, "jobId")
        val rootsToCheck = linkedSetOf<String>()
        if (!preferredRoot.isNullOrBlank()) {
            rootsToCheck.add(preferredRoot.trim().replace('\\', '/'))
        }
        rootsToCheck.addAll(getAllCandidateRoots())

        for (root in rootsToCheck) {
            deleteJobSandboxInRoot(root, validJobId)
        }
    }

    private fun deleteJobSandboxInRoot(root: String, validJobId: String) {
        val jobsDirFile = File(root, JOBS_SUBDIR)
        val jobsDirNio = jobsDirFile.toPath()
        if (!Files.exists(jobsDirNio, LinkOption.NOFOLLOW_LINKS)) return
        if (FlowFilePathSecurity.isSymlinkOrJunction(jobsDirNio)) {
            throw SecurityException("Refusing to traverse symlink/junction jobs directory '$jobsDirFile'")
        }

        val jobDirFile = File(jobsDirFile, validJobId)
        val jobDirNio = jobDirFile.toPath()
        if (!Files.exists(jobDirNio, LinkOption.NOFOLLOW_LINKS)) return
        if (FlowFilePathSecurity.isSymlinkOrJunction(jobDirNio)) {
            throw SecurityException("Refusing to traverse symlink/junction job directory '$jobDirFile'")
        }

        val sandboxNio = jobDirNio.resolve(SANDBOX_SUBDIR)
        if (!Files.exists(sandboxNio, LinkOption.NOFOLLOW_LINKS)) return

        if (FlowFilePathSecurity.isSymlinkOrJunction(sandboxNio)) {
            Files.deleteIfExists(sandboxNio)
            Logger.d { "ScratchDiskManager: Unlinked symlink/junction job sandbox at $sandboxNio" }
            return
        }

        val jobsRootCanonical = SystemPathSecurity.resolveRealCanonicalPath(jobsDirFile.path)
        val sandboxCanonical = SystemPathSecurity.resolveRealCanonicalPath(sandboxNio.toString())
        if (!SystemPathSecurity.isPathWithinDirectory(sandboxCanonical, jobsRootCanonical) ||
            sandboxCanonical.equals(jobsRootCanonical, ignoreCase = FileUtils.isWindows)
        ) {
            throw SecurityException("Job sandbox '$sandboxCanonical' escapes jobs root '$jobsRootCanonical'")
        }

        deleteRecursively(Path(sandboxNio.toString()))
        Logger.d { "ScratchDiskManager: Deleted job sandbox at $sandboxNio" }
    }

    /**
     * Returns all candidate scratch roots: all configured scratch disks plus the fallback AppData directory.
     */
    fun getAllCandidateRoots(): List<String> {
        val roots = mutableListOf<String>()
        for (disk in getConfiguredScratchDisks()) {
            val trimmed = disk.path.trim().replace('\\', '/')
            if (trimmed.isNotBlank() && !roots.contains(trimmed)) {
                roots.add(trimmed)
            }
        }
        val defaultRoot = getDefaultScratchDir().replace('\\', '/')
        if (!roots.contains(defaultRoot)) {
            roots.add(defaultRoot)
        }
        return roots
    }

    /**
     * Cleans orphaned job `sandbox/` directories across all scratch roots that are not active in [activeJobIds].
     */
    fun cleanOrphanSandboxes(activeJobIds: Set<String>) {
        cleanOrphanSandboxes(activeJobIds, onDeletionFailed = null)
    }

    /**
     * Cleans orphaned job `sandbox/` directories across all scratch roots that are not active in
     * [activeJobIds], optionally reporting deletion failures via [onDeletionFailed].
     */
    fun cleanOrphanSandboxes(
        activeJobIds: Set<String>,
        onDeletionFailed: ((String, Exception) -> Unit)?
    ) {
        for (root in getAllCandidateRoots()) {
            cleanOrphanSandboxesInRoot(root, activeJobIds, onDeletionFailed)
        }
    }
}
