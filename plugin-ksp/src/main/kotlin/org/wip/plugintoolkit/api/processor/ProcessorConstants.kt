package org.wip.plugintoolkit.api.processor

import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.MemberName
import com.squareup.kotlinpoet.TypeName
import com.squareup.kotlinpoet.asClassName
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.ExecutionFileSystem
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.HostFileSystem
import org.wip.plugintoolkit.api.ManifestLoader
import org.wip.plugintoolkit.api.PluginAction
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginFileSystem
import org.wip.plugintoolkit.api.PluginLogger
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginModuleProvider
import org.wip.plugintoolkit.api.PluginNetworkClient
import org.wip.plugintoolkit.api.PluginRequest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PluginSecretStorage
import org.wip.plugintoolkit.api.PluginSignalManager
import org.wip.plugintoolkit.api.PluginStorage
import org.wip.plugintoolkit.api.ProgressReporter
import org.wip.plugintoolkit.api.sdui.InteractiveUiProcessor

object ProcessorConstants {
    const val API_PACKAGE = "org.wip.plugintoolkit.api"
    const val ANNOTATION_PACKAGE = "$API_PACKAGE.annotations"
    const val MANIFEST_VERSION = "1.0"

    // KSP Processor Options
    const val OPTION_CHANGELOG_PATH = "plugintoolkit.changelogPath"
    const val OPTION_CHANGELOG_PATH_LEGACY = "changelogPath"
    const val OPTION_MIGRATIONS_PATH = "plugintoolkit.migrationsPath"
    const val OPTION_MIGRATIONS_PATH_LEGACY = "migrationsPath"

    // Generated Resource Names
    const val RESOURCE_CHANGELOG_NAME = "resources/changelog"
    const val RESOURCE_MIGRATIONS_NAME = "META-INF/migrations"
    const val RESOURCE_MANIFEST_NAME = "META-INF/manifest"
    const val JSON_EXTENSION = "json"

    // Annotations
    const val PLUGIN_INFO_ANNOTATION = "$ANNOTATION_PACKAGE.PluginInfo"
    const val CAPABILITY_ANNOTATION = "$ANNOTATION_PACKAGE.Capability"
    const val INTERACTIVE_TOOL_ANNOTATION = "$ANNOTATION_PACKAGE.InteractiveTool"
    const val CAPABILITY_PARAM_ANNOTATION = "$ANNOTATION_PACKAGE.CapabilityParam"
    const val CAPABILITY_INPUT_ANNOTATION = "$ANNOTATION_PACKAGE.CapabilityInput"
    const val CAPABILITY_OUTPUT_ANNOTATION = "$ANNOTATION_PACKAGE.CapabilityOutput"
    const val CAPABILITY_RESULT_ANNOTATION = "$ANNOTATION_PACKAGE.CapabilityResult"
    const val PLUGIN_SETTING_ANNOTATION = "$ANNOTATION_PACKAGE.PluginSetting"
    const val PLUGIN_ACTION_ANNOTATION = "$ANNOTATION_PACKAGE.PluginAction"
    const val RESUME_STATE_ANNOTATION = "$ANNOTATION_PACKAGE.ResumeState"
    const val REQUIRES_SETTING_ANNOTATION = "$ANNOTATION_PACKAGE.RequiresSetting"
    const val REQUIRES_LOCK_ANNOTATION = "$ANNOTATION_PACKAGE.RequiresLock"
    const val PLUGIN_SETUP_ANNOTATION = "$ANNOTATION_PACKAGE.PluginSetup"
    const val PLUGIN_VALIDATE_ANNOTATION = "$ANNOTATION_PACKAGE.PluginValidate"
    const val PLUGIN_LOCKS_ANNOTATION = "$ANNOTATION_PACKAGE.PluginLocks"
    const val PLUGIN_LOAD_ANNOTATION = "$ANNOTATION_PACKAGE.PluginLoad"
    const val PLUGIN_UPDATE_ANNOTATION = "$ANNOTATION_PACKAGE.PluginUpdate"
    const val COMPLEX_OBJECT_ANNOTATION = "$ANNOTATION_PACKAGE.ComplexObject"
    const val DEPENDS_ON_ANNOTATION = "$ANNOTATION_PACKAGE.DependsOn"
    const val DEPENDS_ON_ANY_ANNOTATION = "$ANNOTATION_PACKAGE.DependsOnAny"
    const val DEPENDS_ON_ALL_ANNOTATION = "$ANNOTATION_PACKAGE.DependsOnAll"
    const val PARAMETER_GROUP_ANNOTATION = "$ANNOTATION_PACKAGE.ParameterGroup"

    // API Classes
    val CN_PLUGIN_MANIFEST = PluginManifest::class.asClassName()
    val CN_PLUGIN_ACTION = PluginAction::class.asClassName()
    val CN_DATA_PROCESSOR = DataProcessor::class.asClassName()
    val CN_PLUGIN_REQUEST = PluginRequest::class.asClassName()
    val CN_PLUGIN_RESPONSE = PluginResponse::class.asClassName()
    val CN_PLUGIN_ENTRY = PluginEntry::class.asClassName()
    val CN_MANIFEST_LOADER = ManifestLoader::class.asClassName()
    val CN_PLUGIN_CONTEXT = PluginContext::class.asClassName()
    val CN_PLUGIN_MODULE_PROVIDER = PluginModuleProvider::class.asClassName()
    val CN_PLUGIN_LOGGER = PluginLogger::class.asClassName()
    val CN_PLUGIN_FILESYSTEM = PluginFileSystem::class.asClassName()
    val CN_EXECUTION_FILESYSTEM = ExecutionFileSystem::class.asClassName()
    val CN_HOST_FILESYSTEM = HostFileSystem::class.asClassName()
    val CN_PLUGIN_NETWORK_CLIENT = PluginNetworkClient::class.asClassName()
    val CN_PLUGIN_STORAGE = PluginStorage::class.asClassName()
    val CN_PLUGIN_SECRET_STORAGE = PluginSecretStorage::class.asClassName()
    val CN_PLUGIN_SIGNAL_MANAGER = PluginSignalManager::class.asClassName()
    val CN_PROGRESS_REPORTER = ProgressReporter::class.asClassName()
    val CN_EXECUTION_RESULT = ExecutionResult::class.asClassName()
    val CN_INTERACTIVE_UI_PROCESSOR = InteractiveUiProcessor::class.asClassName()

    // Common & Serialization Types
    val CN_MAP = ClassName("kotlin.collections", "Map")
    val CN_RESULT = ClassName("kotlin", "Result")
    val CN_BOOLEAN = Boolean::class.asClassName()
    val CN_ILLEGAL_ARGUMENT_EXCEPTION = ClassName("kotlin", "IllegalArgumentException")
    val CN_JSON = Json::class.asClassName()
    val CN_JSON_ELEMENT = JsonElement::class.asClassName()
    val CN_JSON_NULL = JsonNull::class.asClassName()
    val CN_JSON_OBJECT = JsonObject::class.asClassName()
    val CN_JSON_PRIMITIVE = JsonPrimitive::class.asClassName()
    val CN_KOIN_MODULE = ClassName("org.koin.core.module", "Module")

    // Functions and Members
    val MN_DECODE_FROM_JSON_ELEMENT = MemberName("kotlinx.serialization.json", "decodeFromJsonElement")
    val MN_ENCODE_FROM_JSON_ELEMENT = MemberName("kotlinx.serialization.json", "encodeToJsonElement")
    val MN_BUILD_JSON_OBJECT = MemberName("kotlinx.serialization.json", "buildJsonObject")
    val MN_JSON_PUT = MemberName("kotlinx.serialization.json", "put")
    val MN_KOIN_MODULE = MemberName("org.koin.dsl", "module")

    /**
     * Single source of truth mapping injected [PluginContext] infrastructure service types
     * to their generated `context.*` access expressions.
     */
    val INFRASTRUCTURE_CONTEXT_ACCESSORS: Map<ClassName, String> = linkedMapOf(
        CN_PLUGIN_CONTEXT to "context",
        CN_PLUGIN_LOGGER to "context.logger",
        CN_PROGRESS_REPORTER to "context.progress",
        CN_PLUGIN_FILESYSTEM to "context.fileSystem",
        CN_EXECUTION_FILESYSTEM to "context.executionFileSystem",
        CN_HOST_FILESYSTEM to "context.hostFileSystem",
        CN_PLUGIN_NETWORK_CLIENT to "context.networkClient",
        CN_PLUGIN_STORAGE to "context.storage",
        CN_PLUGIN_SECRET_STORAGE to "context.secrets",
        CN_PLUGIN_SIGNAL_MANAGER to "context.signals"
    )

    // Infrastructure Types for capability & action parameter filtering
    val INFRASTRUCTURE_TYPES: Set<ClassName> = INFRASTRUCTURE_CONTEXT_ACCESSORS.keys

    fun isInfrastructureType(typeName: TypeName): Boolean {
        val rawType = typeName.copy(nullable = false)
        return INFRASTRUCTURE_TYPES.contains(rawType)
    }

    fun resolveInfrastructureContextAccess(typeName: TypeName): String? {
        val rawType = typeName.copy(nullable = false)
        return INFRASTRUCTURE_CONTEXT_ACCESSORS[rawType]
    }
}
