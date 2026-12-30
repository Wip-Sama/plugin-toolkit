package org.wip.plugintoolkit.features.job.model

import kotlinx.serialization.Serializable

/**
 * Single historical execution timing observation recorded strictly after a verified successful run.
 */
@Serializable
data class TimingSample(
    val timestampEpochMs: Long,
    val durationMs: Long,
    val inputBytesTotal: Long? = null,
    val inputItemCount: Int? = null,
    val inputSizeTruncated: Boolean = false,
    val optionFingerprint: String? = null,
    val pluginVersion: String? = null,
    val nodeDurationsMs: Map<String, Long> = emptyMap()
)

/**
 * Versioned on-disk document persisted at `<appDataDir>/jobs/timing_history.json`.
 */
@Serializable
data class TimingHistoryDocument(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val capabilities: Map<String, List<TimingSample>> = emptyMap(),
    val flows: Map<String, List<TimingSample>> = emptyMap()
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}
