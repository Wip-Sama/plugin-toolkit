package org.wip.plugintoolkit.core.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FormatUtilsTest {

    @Test
    fun testFormatDurationAllRangesAndBoundaries() {
        assertEquals("0ms", FormatUtils.formatDuration(-500L))
        assertEquals("0ms", FormatUtils.formatDuration(0L))
        assertEquals("1ms", FormatUtils.formatDuration(1L))
        assertEquals("450ms", FormatUtils.formatDuration(450L))
        assertEquals("999ms", FormatUtils.formatDuration(999L))

        assertEquals("1.0s", FormatUtils.formatDuration(1_000L))
        assertEquals("2.5s", FormatUtils.formatDuration(2_500L))
        assertEquals("59.9s", FormatUtils.formatDuration(59_949L))
        assertEquals("1m 0s", FormatUtils.formatDuration(59_950L))

        assertEquals("1m 0s", FormatUtils.formatDuration(60_000L))
        assertEquals("1m 15s", FormatUtils.formatDuration(75_000L))
        assertEquals("59m 59s", FormatUtils.formatDuration(3_599_999L))

        assertEquals("1h 0m", FormatUtils.formatDuration(3_600_000L))
        assertEquals("1h 30m", FormatUtils.formatDuration(5_400_000L))
        assertEquals("10h 5m", FormatUtils.formatDuration(36_300_000L))

        val samples = listOf(-1L, 0L, 450L, 2_500L, 75_000L, 5_400_000L)
        samples.forEach { ms ->
            val formatted = FormatUtils.formatDuration(ms)
            assertTrue(
                formatted.all { it.code in 0x20..0x7E },
                "Formatted duration '$formatted' for ${ms}ms must be strictly ASCII-safe"
            )
        }
    }

    @Test
    fun testFormatFileSizeThroughputAndProgressValue() {
        assertEquals("0 B", FormatUtils.formatFileSize(0L))
        assertEquals("512 B", FormatUtils.formatFileSize(512L))
        assertEquals("1.5 KB", FormatUtils.formatFileSize(1_536L))
        assertEquals("0 B/s", FormatUtils.formatThroughput(-10L))
        assertEquals("1.0 KB/s", FormatUtils.formatThroughput(1_024L))
        assertEquals("5", FormatUtils.formatProgressValue(5.0))
        assertEquals("12.3", FormatUtils.formatProgressValue(12.34))
    }
}
