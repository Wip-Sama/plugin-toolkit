package org.wip.plugintoolkit.control.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.PluginAction
import org.wip.plugintoolkit.api.PluginManifest

@Serializable
data class PluginSummaryDto(
    val pkg: String,
    val name: String,
    val version: String,
    val isEnabled: Boolean,
    val isLoaded: Boolean,
    val isLoading: Boolean,
    val isValidated: Boolean,
    val isLockedInUse: Boolean,
    val isCompatible: Boolean,
    val status: String,
    val requiredAction: String? = null,
    val loadError: String? = null,
    val availableUpdateVersion: String? = null,
    val installPath: String,
    val repoUrl: String? = null,
    val description: String? = null
)

@Serializable
data class PluginDetailDto(
    val summary: PluginSummaryDto,
    val compatibilityError: String? = null,
    val capabilitiesCount: Int,
    val actionsCount: Int,
    val settingsCount: Int,
    val hasSetupHandler: Boolean,
    val hasUpdateHandler: Boolean,
    val hasMigrations: Boolean,
    val locks: Map<String, Boolean> = emptyMap(),
    val manifest: PluginManifest? = null
)

@Serializable
data class PluginActionDto(
    val name: String,
    val functionName: String,
    val description: String? = null,
    val action: PluginAction
)

@Serializable
data class PluginLocksDto(
    val pkg: String,
    val locks: Map<String, Boolean>
)

@Serializable
data class PluginSettingsMutationResultDto(
    val pkg: String,
    val key: String,
    val success: Boolean,
    val message: String
)

@Serializable
data class CapabilitySummaryDto(
    val pluginId: String,
    val pluginName: String,
    val name: String,
    val description: String? = null,
    val context: CapabilityContext,
    val isInteractive: Boolean,
    val isPausable: Boolean,
    val isCancellable: Boolean,
    val requiredLocks: List<String> = emptyList(),
    val requiresSettings: List<String> = emptyList(),
    val parameterCount: Int = 0
)

@Serializable
data class CapabilityDetailDto(
    val summary: CapabilitySummaryDto,
    val capability: Capability,
    val resolvedDefaults: Map<String, String> = emptyMap(),
    val effectiveMaxConcurrent: Int? = null,
    val schema: JsonObject,
    val baselineEstimate: TimeEstimateDto? = null
)

@Serializable
data class CapabilityRunRequest(
    val pkg: String,
    val capabilityName: String,
    val parameters: Map<String, String> = emptyMap(),
    val saveResults: Boolean = true,
    val validate: Boolean = true
)

@Serializable
data class CapabilityDefaultsDto(
    val pkg: String,
    val capabilityName: String? = null,
    val globalDefaults: Map<String, JsonElement> = emptyMap(),
    val capabilityDefaults: Map<String, Map<String, JsonElement>> = emptyMap(),
    val maxConcurrency: Int? = null
)
