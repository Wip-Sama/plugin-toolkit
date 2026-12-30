package org.wip.plugintoolkit.features.job.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimeEstimateModelTest {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @Test
    fun testNoneFactoryHasNoEstimate() {
        val none = TimeEstimate.none(warnings = listOf("No history yet"))
        assertNull(none.expectedMs)
        assertNull(none.lowerBoundMs)
        assertNull(none.upperBoundMs)
        assertEquals(EstimateConfidence.NONE, none.confidence)
        assertEquals(EstimateSource.NONE, none.source)
        assertEquals(0, none.sampleCount)
        assertFalse(none.hasEstimate)
        assertEquals(listOf("No history yet"), none.warnings)
    }

    @Test
    fun testTimeEstimateSerializationRoundTrip() {
        val original = TimeEstimate(
            expectedMs = 4500L,
            lowerBoundMs = 3800L,
            upperBoundMs = 5200L,
            confidence = EstimateConfidence.HIGH,
            source = EstimateSource.FLOW_COMPOSITE,
            sampleCount = 12,
            inputBytesTotal = 1024L * 1024L,
            inputItemCount = 3,
            inputSizeTruncated = false,
            nodeEstimates = listOf(
                NodeTimeEstimate(
                    nodeId = 1L,
                    nodeTitle = "Resize",
                    nodeKind = "capability",
                    expectedMs = 3500L,
                    lowerBoundMs = 2800L,
                    upperBoundMs = 4200L,
                    confidence = EstimateConfidence.HIGH,
                    source = EstimateSource.EXACT_REGRESSION,
                    sampleCount = 12
                ),
                NodeTimeEstimate(
                    nodeId = 2L,
                    nodeTitle = "Wait",
                    nodeKind = "system:delay",
                    expectedMs = 1000L,
                    lowerBoundMs = 1000L,
                    upperBoundMs = 1000L,
                    confidence = EstimateConfidence.HIGH,
                    source = EstimateSource.DETERMINISTIC
                )
            ),
            warnings = listOf("Sample warning")
        )

        assertTrue(original.hasEstimate)
        assertTrue(original.nodeEstimates[0].hasEstimate)

        val encoded = json.encodeToString(TimeEstimate.serializer(), original)
        val decoded = json.decodeFromString(TimeEstimate.serializer(), encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun testNodeTimeEstimateHasEstimateRequiresExpectedAndNonNoneConfidence() {
        val missing = NodeTimeEstimate(nodeId = 1L, expectedMs = null, confidence = EstimateConfidence.LOW)
        val noneConf = NodeTimeEstimate(nodeId = 2L, expectedMs = 500L, confidence = EstimateConfidence.NONE)
        val valid = NodeTimeEstimate(nodeId = 3L, expectedMs = 500L, confidence = EstimateConfidence.MEDIUM)

        assertFalse(missing.hasEstimate)
        assertFalse(noneConf.hasEstimate)
        assertTrue(valid.hasEstimate)
    }
}
