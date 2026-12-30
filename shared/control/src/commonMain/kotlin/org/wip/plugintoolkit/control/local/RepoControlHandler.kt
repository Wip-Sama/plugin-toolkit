package org.wip.plugintoolkit.control.local

import org.wip.plugintoolkit.control.model.FlowImportResultDto
import org.wip.plugintoolkit.control.model.PackageConflictDto
import org.wip.plugintoolkit.control.model.RemoteFlowDto
import org.wip.plugintoolkit.control.model.RemotePluginDto
import org.wip.plugintoolkit.control.model.RepoSummaryDto
import org.wip.plugintoolkit.control.model.RepoValidationDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.utils.VersionUtils
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.utils.PluginCompatibilityUtils
import org.wip.plugintoolkit.features.repository.logic.AddRepoOutcome
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.repository.model.RepoValidationResult
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository

/**
 * Internal controller handler owning repository registration, refresh, conflict resolution,
 * and remote catalog discovery/flow installation.
 */
internal class RepoControlHandler(
    private val settingsRepository: SettingsRepository,
    private val pluginManager: PluginManager,
    private val flowRepository: FlowRepository,
    private val repoManager: RepoManager,
    private val repoInstallService: RepoInstallService
) {
    fun listRepos(typeFilter: String?): List<RepoSummaryDto> {
        val filter = typeFilter?.trim()?.lowercase()
        return repoManager.repositories.value
            .filter { repo ->
                when (filter) {
                    null, "", "all" -> true
                    "remote" -> repo.isRemote
                    "local" -> repo.isLocal
                    else -> true
                }
            }
            .map { toRepoSummary(it) }
    }

    suspend fun addRepo(urlOrPath: String): RepoSummaryDto {
        return when (val outcome = repoManager.addRepositoryWithResult(urlOrPath)) {
            is AddRepoOutcome.Success -> {
                settingsRepository.flush()
                toRepoSummary(outcome.repo)
            }
            is AddRepoOutcome.AlreadyAdded -> throw ToolkitException(
                ToolkitErrorCode.CONFLICT,
                "Repository '$urlOrPath' is already added."
            )
            is AddRepoOutcome.Error -> throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, outcome.message)
        }
    }

    suspend fun removeRepo(urlOrName: String) {
        val target = resolveRepo(urlOrName)
        repoManager.removeRepository(target.url)
        settingsRepository.flush()
    }

    suspend fun validateRepo(urlOrPath: String): RepoValidationDto {
        return when (val result = repoManager.validateRepository(urlOrPath)) {
            is RepoValidationResult.Valid -> RepoValidationDto(
                valid = true,
                name = result.name,
                pluginCount = result.pluginCount,
                flowCount = result.flowCount,
                isLocal = result.isLocal
            )
            is RepoValidationResult.Invalid -> RepoValidationDto(
                valid = false,
                error = result.reason
            )
            else -> RepoValidationDto(valid = false, error = "Validation did not complete.")
        }
    }

    suspend fun refreshRepo(urlOrName: String) {
        val target = resolveRepo(urlOrName)
        repoManager.refreshRepository(target.url)
    }

    suspend fun refreshAllRepos() {
        repoManager.refreshAll()
    }

    fun listRemotePlugins(repoUrl: String?, search: String?, filter: String?): List<RemotePluginDto> {
        val installedByPkg = pluginManager.installedPlugins.value.associateBy { it.pkg }
        val query = search?.trim()?.takeIf { it.isNotEmpty() }
        val mode = filter?.trim()?.lowercase()
        val entries = if (!repoUrl.isNullOrBlank()) {
            repoManager.plugins.value[repoUrl].orEmpty()
        } else {
            repoManager.plugins.value.values.flatten()
        }
        return entries
            .map { plugin ->
                val installed = installedByPkg[plugin.pkg]
                val hasUpdate = installed != null && VersionUtils.compare(plugin.version, installed.version) > 0
                val (compatible, compError) = PluginCompatibilityUtils.checkCompatibility(plugin)
                RemotePluginDto(
                    pkg = plugin.pkg,
                    name = plugin.name,
                    version = plugin.version,
                    description = plugin.description,
                    repoUrl = plugin.repoUrl,
                    isInstalled = installed != null,
                    installedVersion = installed?.version,
                    hasUpdate = hasUpdate,
                    isCompatible = compatible,
                    compatibilityError = compError,
                    isSignatureValid = plugin.isSignatureValid
                )
            }
            .filter { dto ->
                val matchesSearch = query == null ||
                    dto.name.contains(query, ignoreCase = true) ||
                    dto.pkg.contains(query, ignoreCase = true) ||
                    (dto.description?.contains(query, ignoreCase = true) == true)
                val matchesFilter = when (mode) {
                    null, "", "all" -> true
                    "installed" -> dto.isInstalled
                    "updates" -> dto.hasUpdate
                    "not-installed" -> !dto.isInstalled
                    "incompatible" -> !dto.isCompatible
                    else -> true
                }
                matchesSearch && matchesFilter
            }
    }

    fun listRemoteFlows(repoUrl: String?, search: String?, filter: String?): List<RemoteFlowDto> {
        val installedByName = flowRepository.flows.value.associateBy { it.name }
        val query = search?.trim()?.takeIf { it.isNotEmpty() }
        val mode = filter?.trim()?.lowercase()
        val entries = if (!repoUrl.isNullOrBlank()) {
            repoManager.flows.value[repoUrl].orEmpty()
        } else {
            repoManager.flows.value.values.flatten()
        }
        return entries
            .map { flow ->
                val installed = installedByName[flow.name]
                val hasUpdate = installed != null && VersionUtils.compare(flow.version, installed.version) > 0
                val (compatible, compError) = PluginCompatibilityUtils.checkCompatibility(flow)
                RemoteFlowDto(
                    name = flow.name,
                    fileName = flow.fileName,
                    version = flow.version,
                    description = flow.description,
                    repoUrl = flow.repoUrl,
                    isInstalled = installed != null,
                    installedVersion = installed?.version,
                    hasUpdate = hasUpdate,
                    isCompatible = compatible,
                    compatibilityError = compError
                )
            }
            .filter { dto ->
                val matchesSearch = query == null ||
                    dto.name.contains(query, ignoreCase = true) ||
                    dto.fileName.contains(query, ignoreCase = true) ||
                    (dto.description?.contains(query, ignoreCase = true) == true)
                val matchesFilter = when (mode) {
                    null, "", "all" -> true
                    "installed" -> dto.isInstalled
                    "not-installed" -> !dto.isInstalled
                    "incompatible" -> !dto.isCompatible
                    else -> true
                }
                matchesSearch && matchesFilter
            }
    }

    fun listRepoConflicts(): List<PackageConflictDto> {
        val conflicts = repoInstallService.detectPackageConflicts(repoManager.plugins.value, repoManager.repositories.value)
        val overrides = settingsRepository.settings.value.extensions.packageSourceOverrides
        return conflicts.map { (pkg, repos) ->
            PackageConflictDto(
                pkg = pkg,
                selectedRepoUrl = overrides[pkg],
                repositories = repos.map { toRepoSummary(it) }
            )
        }
    }

    suspend fun setPackageSourceOverride(pkg: String, repoUrl: String) {
        repoManager.setPackageSourceOverride(pkg, repoUrl)
        settingsRepository.flush()
    }

    suspend fun installRemoteFlow(
        flowName: String,
        repoUrl: String?,
        conflictPolicy: FlowConflictPolicy
    ): FlowImportResultDto {
        val candidates = if (!repoUrl.isNullOrBlank()) {
            repoManager.flows.value[repoUrl].orEmpty()
        } else {
            repoManager.flows.value.values.flatten()
        }
        val target = candidates.find { it.name == flowName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Remote flow '$flowName' not found in configured repositories.")
        val installed = repoInstallService.installRemoteFlow(target, conflictPolicy).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return FlowImportResultDto(
            importedNames = installed.map { it.name },
            skippedNames = emptyList(),
            renamedMap = emptyMap()
        )
    }

    private fun resolveRepo(urlOrName: String): ExtensionRepo {
        val repos = repoManager.repositories.value
        return repos.find { it.url == urlOrName || it.name.equals(urlOrName, ignoreCase = true) }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Repository '$urlOrName' not found.")
    }

    private fun toRepoSummary(repo: ExtensionRepo): RepoSummaryDto = RepoSummaryDto(
        name = repo.name,
        url = repo.url,
        isLocal = repo.isLocal,
        schemaVersion = repo.schemaVersion,
        pluginCount = repoManager.plugins.value[repo.url]?.size ?: 0,
        flowCount = repoManager.flows.value[repo.url]?.size ?: 0,
        signed = !repo.signPublicKey.isNullOrBlank()
    )
}
