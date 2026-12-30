package org.wip.plugintoolkit.control.local

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.JsonElement
import org.wip.plugintoolkit.AppConfig
import org.wip.plugintoolkit.control.GuiBridge
import org.wip.plugintoolkit.control.model.CacheStatusDto
import org.wip.plugintoolkit.control.model.DoctorCheckDto
import org.wip.plugintoolkit.control.model.DoctorReportDto
import org.wip.plugintoolkit.control.model.FileAccessConfigDto
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.model.InteractiveToolDto
import org.wip.plugintoolkit.control.model.JarVerifyResultDto
import org.wip.plugintoolkit.control.model.KeyPairDto
import org.wip.plugintoolkit.control.model.LogFileEntryDto
import org.wip.plugintoolkit.control.model.LogTailDto
import org.wip.plugintoolkit.control.model.ScratchDiskStatusDto
import org.wip.plugintoolkit.control.model.StartupConfigDto
import org.wip.plugintoolkit.control.model.SystemPathsDto
import org.wip.plugintoolkit.control.model.SystemStatusDto
import org.wip.plugintoolkit.control.model.UpdateCheckDto
import org.wip.plugintoolkit.control.model.UpdateInstallDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.update.AppUpdateOrchestrator
import org.wip.plugintoolkit.core.update.UpdateDownloadOutcome
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.MemoryUtils
import org.wip.plugintoolkit.core.utils.StartupManager
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginSecurity
import org.wip.plugintoolkit.features.plugin.utils.KeyGenerator
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.settings.logic.SettingDescriptor
import org.wip.plugintoolkit.features.settings.logic.SettingsPathAccessor
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.CacheManagementMode
import org.wip.plugintoolkit.features.settings.model.ScratchDiskConfig

/**
 * Internal controller handler owning system status, diagnostics, bounded log tailing, cache,
 * updates, GUI bridge forwarding, settings/config, and dev utilities.
 */
internal class SystemControlHandler(
    private val systemConfig: SystemConfig,
    private val settingsRepository: SettingsRepository,
    private val pluginManager: PluginManager,
    private val jobManager: JobManager,
    private val flowRepository: FlowRepository,
    private val repoManager: RepoManager,
    private val scratchDiskManager: ScratchDiskManager,
    private val repoInstallService: RepoInstallService,
    private val updateOrchestrator: AppUpdateOrchestrator,
    private val guiBridge: GuiBridge,
    private val ownerTypeProvider: () -> String,
    private val pidProvider: () -> Long?,
    private val activeCapabilitiesProvider: () -> Set<String>
) {
    // ── System & Updates ─────────────────────────────────────────────

    fun getSystemStatus(): SystemStatusDto {
        val jobs = jobManager.jobs.value
        return SystemStatusDto(
            appVersion = AppConfig.VERSION,
            ownerType = ownerTypeProvider(),
            isPortable = systemConfig.isPortable,
            guiAvailable = guiBridge.isGuiAvailable,
            pid = pidProvider(),
            installedPluginsCount = pluginManager.installedPlugins.value.size,
            loadedPluginsCount = pluginManager.loadedPlugins.value.size,
            flowsCount = flowRepository.flows.value.size,
            activeJobsCount = jobs.count { it.status == JobStatus.Running || it.status == JobStatus.PauseRequested },
            queuedJobsCount = jobs.count { it.status == JobStatus.Queued },
            pausedJobsCount = jobs.count { it.status == JobStatus.Paused },
            reposCount = repoManager.repositories.value.size,
            usedMemoryBytes = MemoryUtils.getCurrentMemoryUsageBytes(),
            maxMemoryBytes = settingsRepository.settings.value.general.effectiveMaxMemoryMb().toLong() * BYTES_PER_MIB
        )
    }

    fun getSystemPaths(): SystemPathsDto {
        val dataDir = settingsRepository.getSettingsDir().replace('\\', '/')
        val sysManaged = settingsRepository.settings.value.general.cacheManagement == CacheManagementMode.SystemManaged
        return SystemPathsDto(
            appDataDir = dataDir,
            settingsFile = "$dataDir/${systemConfig.SETTINGS_FILE_NAME}",
            pluginsDir = "$dataDir/${systemConfig.PLUGINS_DIR_NAME}",
            flowsDir = "$dataDir/flows",
            jobsDir = settingsRepository.getJobsDir().replace('\\', '/'),
            logsDir = "$dataDir/${systemConfig.LOGS_DIR_NAME}",
            cacheDir = systemConfig.getCacheDir(systemManaged = sysManaged).replace('\\', '/'),
            scratchDisks = settingsRepository.settings.value.general.scratchDisks.map { it.path }
        )
    }

    fun listLogFiles(): List<LogFileEntryDto> {
        val logsDir = Path("${settingsRepository.getSettingsDir()}/${systemConfig.LOGS_DIR_NAME}")
        if (!SystemFileSystem.exists(logsDir)) return emptyList()
        return SystemFileSystem.list(logsDir)
            .filter { SystemFileSystem.metadataOrNull(it)?.isRegularFile == true }
            .sortedBy { parseLogSortKey(it.name) }
            .map { file ->
                LogFileEntryDto(
                    name = file.name,
                    path = file.toString().replace('\\', '/'),
                    sizeBytes = SystemFileSystem.metadataOrNull(file)?.size ?: 0L
                )
            }
    }

    suspend fun tailLogs(lines: Int, fileName: String?): LogTailDto {
        val files = listLogFiles()
        val target = if (!fileName.isNullOrBlank()) {
            files.find { it.name == fileName }
                ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Log file '$fileName' not found.")
        } else {
            files.firstOrNull { it.name.endsWith(".log", ignoreCase = true) }
                ?: files.firstOrNull()
                ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "No log files found.")
        }
        val count = lines.coerceAtLeast(1)
        val tailLines = try {
            readLastLinesBounded(target.path, count)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            throw ToolkitException(
                ToolkitErrorCode.INTERNAL_ERROR,
                "Failed to read log file '${target.name}': ${t.message}"
            )
        }
        return LogTailDto(filePath = target.path, lines = tailLines)
    }

    fun getCacheStatus(): CacheStatusDto {
        val sysManaged = settingsRepository.settings.value.general.cacheManagement == CacheManagementMode.SystemManaged
        val cacheDir = systemConfig.getCacheDir(systemManaged = sysManaged).replace('\\', '/')
        val (count, totalBytes) = measureDirectory(Path(cacheDir))
        return CacheStatusDto(cacheDir = cacheDir, fileCount = count, totalSizeBytes = totalBytes)
    }

    fun cleanCache(): CacheStatusDto {
        val status = getCacheStatus()
        val path = Path(status.cacheDir)
        if (SystemFileSystem.exists(path)) {
            FileUtils.deleteDirectory(status.cacheDir)
            FileUtils.mkdirs(status.cacheDir)
        }
        Logger.i { "SystemControlHandler: Cleaned cache directory '${status.cacheDir}' (${status.fileCount} files)" }
        return getCacheStatus()
    }

    fun runDoctor(): DoctorReportDto {
        val checks = mutableListOf<DoctorCheckDto>()
        val paths = getSystemPaths()

        val dataDirOk = scratchDiskManager.isDiskUsable(paths.appDataDir)
        checks.add(
            DoctorCheckDto(
                id = "data-dir",
                label = "Application Data Directory",
                ok = dataDirOk,
                message = if (dataDirOk) "Writable: ${paths.appDataDir}" else "Not writable or low disk space: ${paths.appDataDir}",
                severity = if (dataDirOk) "OK" else "ERROR"
            )
        )

        val scratchDisks = settingsRepository.settings.value.general.scratchDisks
        scratchDisks.forEach { disk ->
            val ok = !disk.enabled || scratchDiskManager.isDiskUsable(disk.path)
            checks.add(
                DoctorCheckDto(
                    id = "scratch-${disk.id.ifBlank { disk.path }}",
                    label = "Scratch Disk (${disk.path})",
                    ok = ok,
                    message = when {
                        !disk.enabled -> "Disabled"
                        ok -> "Usable (priority ${disk.priority})"
                        else -> "Inaccessible or insufficient free space"
                    }
                )
            )
        }

        val plugins = pluginManager.installedPlugins.value
        val brokenPlugins = plugins.filter { it.loadError != null || !it.isCompatible }
        checks.add(
            DoctorCheckDto(
                id = "plugins-health",
                label = "Installed Plugins",
                ok = brokenPlugins.isEmpty(),
                message = if (brokenPlugins.isEmpty()) {
                    "${plugins.size} installed, all compatible with no load errors"
                } else {
                    "${brokenPlugins.size} plugin(s) have errors or compatibility issues: ${brokenPlugins.joinToString { it.pkg }}"
                }
            )
        )

        val activeCaps = activeCapabilitiesProvider()
        val brokenFlows = flowRepository.flows.value.filter { it.isBroken(activeCaps) }
        checks.add(
            DoctorCheckDto(
                id = "flows-health",
                label = "Flows",
                ok = brokenFlows.isEmpty(),
                message = if (brokenFlows.isEmpty()) {
                    "${flowRepository.flows.value.size} flow(s), all ready"
                } else {
                    "${brokenFlows.size} broken flow(s): ${brokenFlows.joinToString { it.name }}"
                }
            )
        )

        val repos = repoManager.repositories.value
        checks.add(
            DoctorCheckDto(
                id = "repositories",
                label = "Repositories",
                ok = true,
                message = "${repos.size} repository(ies) configured"
            )
        )

        return DoctorReportDto(
            healthy = checks.all { it.ok },
            checks = checks
        )
    }

    suspend fun checkForUpdates(): UpdateCheckDto {
        val info = updateOrchestrator.checkForUpdates()
        return if (info == null) {
            UpdateCheckDto(updateAvailable = false, currentVersion = AppConfig.VERSION)
        } else {
            UpdateCheckDto(
                updateAvailable = true,
                currentVersion = AppConfig.VERSION,
                latestVersion = info.version,
                changelog = info.changelog,
                fileName = info.fileName,
                sizeBytes = info.size,
                downloadUrl = info.downloadUrl,
                checksum = info.checksum
            )
        }
    }

    suspend fun installUpdate(forceStopJobs: Boolean): UpdateInstallDto {
        val info = updateOrchestrator.checkForUpdates()
            ?: return UpdateInstallDto(
                status = "UP_TO_DATE",
                message = "PluginToolkit ${AppConfig.VERSION} is already up to date."
            )
        return when (val outcome = updateOrchestrator.prepareAndDownload(info, forceStopJobs = forceStopJobs)) {
            is UpdateDownloadOutcome.NeedsConfirmation -> UpdateInstallDto(
                status = "NEEDS_CONFIRMATION",
                runningJobCount = outcome.runningJobCount,
                message = "${outcome.runningJobCount} active job(s) are running. Re-run with forceStopJobs=true to stop them."
            )
            is UpdateDownloadOutcome.ReadyToInstall -> UpdateInstallDto(
                status = "READY",
                filePath = outcome.filePath,
                cached = outcome.cached,
                message = "Update ${info.version} downloaded to ${outcome.filePath}."
            )
            is UpdateDownloadOutcome.Failed -> UpdateInstallDto(
                status = "FAILED",
                message = outcome.reason
            )
        }
    }

    // ── Interactive & GUI Bridge ─────────────────────────────────────

    fun listInteractiveTools(pluginId: String?): List<InteractiveToolDto> =
        repoInstallService.discoverInteractiveTools()
            .filter { pluginId == null || it.pluginId == pluginId }
            .map {
                InteractiveToolDto(
                    pluginId = it.pluginId,
                    pluginName = it.pluginName,
                    capabilityName = it.capability.name,
                    description = it.capability.description
                )
            }

    suspend fun launchInteractiveTool(
        pluginId: String,
        capabilityName: String?,
        initialParameters: Map<String, JsonElement>
    ): Boolean {
        if (!guiBridge.isGuiAvailable) {
            throw ToolkitException(
                ToolkitErrorCode.GUI_UNAVAILABLE,
                "Desktop GUI is not running. Start PluginToolkit Desktop App to open interactive tools."
            )
        }
        return guiBridge.launchInteractiveTool(pluginId, capabilityName, initialParameters)
    }

    suspend fun focusGui(): Boolean {
        if (!guiBridge.isGuiAvailable) {
            throw ToolkitException(ToolkitErrorCode.GUI_UNAVAILABLE, "Desktop GUI is not running.")
        }
        return guiBridge.focusWindow()
    }

    suspend fun navigateGui(target: GuiNavigationTarget): Boolean {
        if (!guiBridge.isGuiAvailable) {
            throw ToolkitException(ToolkitErrorCode.GUI_UNAVAILABLE, "Desktop GUI is not running.")
        }
        return guiBridge.navigate(target)
    }

    // ── Settings / Config ────────────────────────────────────────────

    fun listSettings(section: String?): List<SettingDescriptor> =
        SettingsPathAccessor.listAll(settingsRepository.settings.value, section)

    fun getSetting(path: String): SettingDescriptor =
        SettingsPathAccessor.get(settingsRepository.settings.value, path).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }

    suspend fun setSetting(path: String, rawValue: String): SettingDescriptor {
        val next = SettingsPathAccessor.set(settingsRepository.settings.value, path, rawValue).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        settingsRepository.updateSettings { next }
        if (!systemConfig.isPortable &&
            (path.equals("general.launchAtStartup", ignoreCase = true) ||
                path.equals("general.launchMinimizedAtStartup", ignoreCase = true))
        ) {
            StartupManager.setLaunchAtStartup(
                systemConfig,
                next.general.launchAtStartup,
                next.general.launchMinimizedAtStartup
            )
        }
        settingsRepository.flush()
        return SettingsPathAccessor.get(next, path).getOrThrow()
    }

    suspend fun resetSettings(path: String?): List<SettingDescriptor> {
        val next = SettingsPathAccessor.reset(settingsRepository.settings.value, path).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        settingsRepository.updateSettings { next }
        settingsRepository.flush()
        return SettingsPathAccessor.listAll(next, section = null)
    }

    fun getFileAccessConfig(): FileAccessConfigDto {
        val ext = settingsRepository.settings.value.extensions
        return FileAccessConfigDto(
            mode = ext.fileAccessMode,
            blacklistedDirectories = ext.blacklistedDirectories,
            allowedDirectories = ext.allowedDirectories
        )
    }

    suspend fun setFileAccessConfig(config: FileAccessConfigDto): FileAccessConfigDto {
        settingsRepository.updateSettings { current ->
            current.copy(
                extensions = current.extensions.copy(
                    fileAccessMode = config.mode,
                    blacklistedDirectories = config.blacklistedDirectories.distinct(),
                    allowedDirectories = config.allowedDirectories.distinct()
                )
            )
        }
        settingsRepository.flush()
        return getFileAccessConfig()
    }

    fun listScratchDisks(): List<ScratchDiskStatusDto> =
        settingsRepository.settings.value.general.sortedScratchDisks().map { toScratchDiskStatus(it) }

    suspend fun setScratchDisks(disks: List<ScratchDiskConfig>): List<ScratchDiskStatusDto> {
        settingsRepository.updateSettings { current ->
            current.copy(general = current.general.copy(scratchDisks = disks))
        }
        settingsRepository.flush()
        return listScratchDisks()
    }

    fun testScratchDisks(): List<ScratchDiskStatusDto> = listScratchDisks()

    suspend fun getStartupConfig(): StartupConfigDto {
        val gen = settingsRepository.settings.value.general
        return StartupConfigDto(
            enabled = if (systemConfig.isPortable) false else StartupManager.isLaunchAtStartupEnabled(systemConfig),
            minimized = gen.launchMinimizedAtStartup,
            supported = !systemConfig.isPortable
        )
    }

    suspend fun setStartupConfig(enabled: Boolean, minimized: Boolean): StartupConfigDto {
        if (systemConfig.isPortable) {
            throw ToolkitException(ToolkitErrorCode.UNSUPPORTED, "Launch-at-startup is disabled in portable mode.")
        }
        StartupManager.setLaunchAtStartup(systemConfig, enabled, minimized)
        settingsRepository.updateSettings { current ->
            current.copy(general = current.general.copy(launchAtStartup = enabled, launchMinimizedAtStartup = minimized))
        }
        settingsRepository.flush()
        return getStartupConfig()
    }

    // ── Dev Utilities ────────────────────────────────────────────────

    fun generateKeyPair(): KeyPairDto {
        val (priv, pub) = KeyGenerator.generateKeyPair()
        return KeyPairDto(privateKeyBase64 = priv, publicKeyBase64 = pub)
    }

    fun verifyJar(jarPath: String, publicKeyBase64: String): JarVerifyResultDto {
        if (!FileUtils.exists(jarPath)) {
            throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "JAR file '$jarPath' not found.")
        }
        val valid = PluginSecurity.verify(jarPath, publicKeyBase64.trim())
        return JarVerifyResultDto(jarPath = jarPath, valid = valid)
    }

    private fun toScratchDiskStatus(disk: ScratchDiskConfig): ScratchDiskStatusDto {
        val usable = if (disk.enabled) scratchDiskManager.isDiskUsable(disk.path) else false
        return ScratchDiskStatusDto(
            id = disk.id,
            path = disk.path,
            priority = disk.priority,
            enabled = disk.enabled,
            usable = usable,
            freeSpaceBytes = null
        )
    }

    private fun measureDirectory(root: Path): Pair<Int, Long> {
        if (!SystemFileSystem.exists(root)) return 0 to 0L
        var count = 0
        var total = 0L
        val queue = ArrayDeque<Path>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val meta = SystemFileSystem.metadataOrNull(current) ?: continue
            if (meta.isDirectory) {
                runCatching { SystemFileSystem.list(current) }.getOrNull()?.forEach { queue.add(it) }
            } else {
                count++
                total += meta.size
            }
        }
        return count to total
    }

    private companion object {
        const val BYTES_PER_MIB = 1024L * 1024L

        private val LOG_FILE_NAME_REGEX = Regex("""^(\d{4}_\d{2}_\d{2})(?:\.(\d+))?\.log(\.gz)?$""")

        private data class LogFileSortKey(
            val isDatedLog: Boolean,
            val datePrefix: String,
            val isActiveSegment: Boolean,
            val rotationIndex: Long,
            val isCompressed: Boolean,
            val rawName: String
        ) : Comparable<LogFileSortKey> {
            override fun compareTo(other: LogFileSortKey): Int =
                LOG_SORT_KEY_COMPARATOR.compare(this, other)
        }

        private val LOG_SORT_KEY_COMPARATOR: Comparator<LogFileSortKey> =
            compareBy<LogFileSortKey> { !it.isDatedLog }
                .thenByDescending { it.datePrefix }
                .thenByDescending { it.isActiveSegment }
                .thenByDescending { it.rotationIndex }
                .thenBy { it.isCompressed }
                .thenByDescending { it.rawName }

        private fun parseLogSortKey(name: String): LogFileSortKey {
            val match = LOG_FILE_NAME_REGEX.matchEntire(name)
                ?: return LogFileSortKey(
                    isDatedLog = false,
                    datePrefix = "",
                    isActiveSegment = false,
                    rotationIndex = -1L,
                    isCompressed = false,
                    rawName = name
                )
            val datePrefix = match.groupValues[1]
            val rotationGroup = match.groupValues[2]
            val isCompressed = match.groupValues[3].isNotEmpty()
            val isActiveSegment = rotationGroup.isEmpty()
            val rotationIndex = if (isActiveSegment) Long.MAX_VALUE else (rotationGroup.toLongOrNull() ?: 0L)
            return LogFileSortKey(
                isDatedLog = true,
                datePrefix = datePrefix,
                isActiveSegment = isActiveSegment,
                rotationIndex = rotationIndex,
                isCompressed = isCompressed,
                rawName = name
            )
        }
    }
}
