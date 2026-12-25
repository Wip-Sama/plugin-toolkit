package org.wip.plugintoolkit.control.model

import kotlinx.serialization.Serializable
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import org.wip.plugintoolkit.features.settings.model.ScratchDiskConfig

@Serializable
data class RepoSummaryDto(
    val name: String,
    val url: String,
    val isLocal: Boolean,
    val schemaVersion: Int = 1,
    val pluginCount: Int = 0,
    val flowCount: Int = 0,
    val signed: Boolean = false
)

@Serializable
data class RepoValidationDto(
    val valid: Boolean,
    val name: String? = null,
    val pluginCount: Int = 0,
    val flowCount: Int = 0,
    val isLocal: Boolean = false,
    val error: String? = null
)

@Serializable
data class RemotePluginDto(
    val pkg: String,
    val name: String,
    val version: String,
    val description: String? = null,
    val repoUrl: String? = null,
    val isInstalled: Boolean,
    val installedVersion: String? = null,
    val hasUpdate: Boolean,
    val isCompatible: Boolean,
    val compatibilityError: String? = null,
    val isSignatureValid: Boolean? = null
)

@Serializable
data class RemoteFlowDto(
    val name: String,
    val fileName: String,
    val version: String,
    val description: String? = null,
    val repoUrl: String? = null,
    val isInstalled: Boolean,
    val installedVersion: String? = null,
    val hasUpdate: Boolean,
    val isCompatible: Boolean,
    val compatibilityError: String? = null
)

@Serializable
data class PackageConflictDto(
    val pkg: String,
    val selectedRepoUrl: String? = null,
    val repositories: List<RepoSummaryDto>
)

@Serializable
data class InteractiveToolDto(
    val pluginId: String,
    val pluginName: String,
    val capabilityName: String,
    val description: String? = null
)

@Serializable
data class FileAccessConfigDto(
    val mode: FileAccessMode,
    val blacklistedDirectories: List<String>,
    val allowedDirectories: List<String>
)

@Serializable
data class ScratchDiskStatusDto(
    val id: String,
    val path: String,
    val priority: Int,
    val enabled: Boolean,
    val usable: Boolean,
    val freeSpaceBytes: Long? = null
)

@Serializable
data class StartupConfigDto(
    val enabled: Boolean,
    val minimized: Boolean,
    val supported: Boolean
)

@Serializable
data class KeyPairDto(
    val privateKeyBase64: String,
    val publicKeyBase64: String
)

@Serializable
data class JarVerifyResultDto(
    val jarPath: String,
    val valid: Boolean
)

@Serializable
data class ScratchDiskMutationRequest(
    val disks: List<ScratchDiskConfig>
)
