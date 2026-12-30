package org.wip.plugintoolkit.core.utils

import kotlin.math.roundToLong

/**
 * Utility functions for formatting values, durations, and data sizes.
 */
object FormatUtils {
    private const val MS_PER_SECOND: Long = 1_000L
    private const val MS_PER_MINUTE: Long = 60_000L
    private const val MS_PER_HOUR: Long = 3_600_000L
    private const val SECONDS_PER_MINUTE: Long = 60L
    private const val MINUTES_PER_HOUR: Long = 60L
    private const val TENTHS_PER_SECOND: Double = 10.0
    private const val TENTHS_PER_MINUTE: Long = 600L

    /**
     * Formats a duration in milliseconds as an ASCII-safe compact human-readable string
     * supporting sub-second (`450ms`), seconds (`2.5s`), minutes (`1m 15s`), and hours (`2h 5m`).
     * Negative values are clamped to `0ms`.
     *
     * Shared across CLI, GUI, and execution reports.
     *
     * @param ms Duration in milliseconds.
     * @return ASCII-safe formatted duration string.
     */
    fun formatDuration(ms: Long): String {
        val safeMs = ms.coerceAtLeast(0L)
        if (safeMs < MS_PER_SECOND) {
            return "${safeMs}ms"
        }
        if (safeMs < MS_PER_MINUTE) {
            val roundedTenths = ((safeMs / MS_PER_SECOND.toDouble()) * TENTHS_PER_SECOND).roundToLong()
            if (roundedTenths >= TENTHS_PER_MINUTE) {
                return "1m 0s"
            }
            val seconds = roundedTenths / TENTHS_PER_SECOND
            return "${seconds}s"
        }
        if (safeMs < MS_PER_HOUR) {
            val totalSeconds = safeMs / MS_PER_SECOND
            val minutes = totalSeconds / SECONDS_PER_MINUTE
            val seconds = totalSeconds % SECONDS_PER_MINUTE
            return "${minutes}m ${seconds}s"
        }
        val totalMinutes = safeMs / MS_PER_MINUTE
        val hours = totalMinutes / MINUTES_PER_HOUR
        val minutes = totalMinutes % MINUTES_PER_HOUR
        return "${hours}h ${minutes}m"
    }

    /**
     * Formats a byte count into a human-readable string representation (e.g., "14.2 MB", "512.0 KB").
     *
     * @param bytes The number of bytes to format.
     * @return A formatted string with appropriate units.
     */
    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var size = bytes.toDouble()
        var unitIndex = 0
        while (size >= 1024.0 && unitIndex < units.size - 1) {
            size /= 1024.0
            unitIndex++
        }
        val rounded = (size * 10.0).roundToLong() / 10.0
        return "$rounded ${units[unitIndex]}"
    }

    /**
     * Formats a network throughput rate (bytes per second) into a human-readable string (e.g., "1.5 MB/s").
     *
     * @param bytesPerSec The throughput rate in bytes per second.
     * @return Formatted throughput string.
     */
    fun formatThroughput(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 B/s"
        return "${formatFileSize(bytesPerSec)}/s"
    }

    /**
     * Formats a numeric progress value cleanly without trailing zeros when integer (e.g., "12.3", "5").
     */
    fun formatProgressValue(value: Double): String {
        return if (value % 1.0 == 0.0) {
            value.toLong().toString()
        } else {
            val rounded = (value * 10.0).roundToLong() / 10.0
            rounded.toString()
        }
    }
}
