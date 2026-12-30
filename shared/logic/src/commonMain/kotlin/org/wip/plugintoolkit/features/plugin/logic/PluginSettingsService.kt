package org.wip.plugintoolkit.features.plugin.logic

import co.touchlab.kermit.Logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.plugin.utils.SettingsUtils

/**
 * Describes a single plugin setting entry with optional secret masking.
 */
@Serializable
data class PluginSettingEntry(
    val key: String,
    val description: String,
    val type: DataType,
    val value: JsonElement?,
    val defaultValue: JsonElement?,
    val required: Boolean,
    val secret: Boolean,
    val isMasked: Boolean,
    val requiredByCapabilities: List<String> = emptyList()
)

/**
 * Complete snapshot of a plugin's settings, lock states, and backing store (with secrets masked by default).
 */
@Serializable
data class PluginSettingsSnapshot(
    val pkg: String,
    val entries: List<PluginSettingEntry>,
    val locks: Map<String, Boolean>,
    val store: PluginSettingsStore
)

/**
 * Headless service managing plugin settings reading (with secret masking), validation,
 * default merging, lock refreshing, and setup resumption.
 *
 * Shared by GUI (`PluginSettingsViewModel`), CLI, and future TUI/MCP frontends.
 */
class PluginSettingsService(
    private val pluginManager: PluginManager
) {
    companion object {
        const val SECRET_MASK_VALUE: String = "********"
    }

    /**
     * Builds a [PluginSettingsSnapshot] for [pkg].
     * When [revealSecrets] is `false`, any non-blank secret setting value is replaced with [SECRET_MASK_VALUE].
     */
    fun getSettingsSnapshot(pkg: String, revealSecrets: Boolean = false): PluginSettingsSnapshot {
        val manifest = pluginManager.getManifest(pkg)
        val rawStore = pluginManager.loadPluginSettings(pkg)
        val locks = pluginManager.pluginLocksState.value[pkg] ?: emptyMap()
        val manifestSettings = manifest?.settings ?: emptyMap()
        val secretKeys = manifestSettings.filterValues { it.secret }.keys

        val entries = manifestSettings.map { (key, meta) ->
            val rawValue = rawStore.settings[key]
            val hasValue = rawValue != null && rawValue !is JsonNull &&
                (rawValue !is JsonPrimitive || rawValue.content.isNotEmpty())
            val shouldMask = meta.secret && !revealSecrets && hasValue
            val displayedValue = if (shouldMask) JsonPrimitive(SECRET_MASK_VALUE) else rawValue

            PluginSettingEntry(
                key = key,
                description = meta.description,
                type = meta.type,
                value = displayedValue,
                defaultValue = meta.defaultValue,
                required = meta.required,
                secret = meta.secret,
                isMasked = shouldMask,
                requiredByCapabilities = meta.requiredByCapabilities
            )
        }

        val maskedStoreSettings = if (revealSecrets) {
            rawStore.settings
        } else {
            rawStore.settings.mapValues { (key, value) ->
                val hasValue = value !is JsonNull && (value !is JsonPrimitive || value.content.isNotEmpty())
                if (key in secretKeys && hasValue) JsonPrimitive(SECRET_MASK_VALUE) else value
            }
        }

        return PluginSettingsSnapshot(
            pkg = pkg,
            entries = entries,
            locks = locks,
            store = rawStore.copy(settings = maskedStoreSettings)
        )
    }

    /**
     * Merges missing manifest defaults into [store], saves via [pluginManager], and optionally resumes setup.
     */
    suspend fun saveMergedSettings(
        pkg: String,
        store: PluginSettingsStore,
        resumeSetup: Boolean = true
    ): PluginSettingsStore {
        val manifest = pluginManager.getManifest(pkg)
        val mergedSettings = store.settings.toMutableMap()
        manifest?.settings?.forEach { (key, meta) ->
            if (!mergedSettings.containsKey(key)) {
                val effective = SettingsUtils.resolveEffectiveJson(null, meta.defaultValue, meta.type)
                if (effective != null) {
                    mergedSettings[key] = effective
                }
            }
        }
        val toSave = store.copy(settings = mergedSettings)
        pluginManager.savePluginSettings(pkg, toSave)
        if (resumeSetup) {
            pluginManager.checkAndResumeSetup(pkg)
        }
        Logger.i { "PluginSettingsService: Saved merged settings for '$pkg' (resumeSetup=$resumeSetup)" }
        return toSave
    }

    /**
     * Validates, coerces, and persists a single setting value for [pkg], refreshing locks and
     * optionally resuming plugin setup.
     */
    suspend fun setSetting(
        pkg: String,
        key: String,
        rawValue: String,
        resumeSetup: Boolean = true
    ): Result<Unit> {
        val manifest = pluginManager.getManifest(pkg)
        val meta = manifest?.settings?.get(key)
        val jsonValue: JsonElement = if (meta != null) {
            val validationError = SettingsUtils.validateParameter(
                value = rawValue,
                isRequired = meta.required,
                type = meta.type,
                constraints = meta.constraints,
                defaultValue = meta.defaultValue
            )
            if (validationError != null) {
                return Result.failure(IllegalArgumentException("Invalid value for setting '$key': $validationError"))
            }
            SettingsUtils.stringToJson(rawValue, meta.type)
        } else {
            JsonPrimitive(rawValue)
        }

        pluginManager.updatePluginSettings(pkg, mapOf(key to jsonValue))
        pluginManager.refreshLocks(pkg)
        if (resumeSetup) {
            pluginManager.checkAndResumeSetup(pkg)
        }
        Logger.i { "PluginSettingsService: Updated setting '$key' for plugin '$pkg' (secret=${meta?.secret == true})" }
        return Result.success(Unit)
    }

    /**
     * Clears a single setting value for [pkg] and refreshes plugin locks.
     */
    suspend fun clearSetting(pkg: String, key: String): Result<Unit> {
        pluginManager.clearPluginSetting(pkg, key)
        pluginManager.refreshLocks(pkg)
        Logger.i { "PluginSettingsService: Cleared setting '$key' for plugin '$pkg'" }
        return Result.success(Unit)
    }
}
