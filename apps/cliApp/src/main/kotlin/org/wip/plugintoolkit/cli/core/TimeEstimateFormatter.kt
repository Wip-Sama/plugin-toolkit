package org.wip.plugintoolkit.cli.core

import org.wip.plugintoolkit.control.model.JobSummaryDto
import org.wip.plugintoolkit.control.model.TimeEstimateDto
import org.wip.plugintoolkit.core.utils.FormatUtils
import org.wip.plugintoolkit.features.job.model.EstimateConfidence

/**
 * Shared ASCII-safe formatting utilities for pre-run statistical time estimates and live job ETAs.
 *
 * All outputs avoid non-ASCII characters (such as em-dash or plus-minus symbols) so output renders
 * reliably across Windows legacy codepages and automated log consumers.
 */
object TimeEstimateFormatter {
    private const val NONE_LABEL = "none"
    private const val UNAVAILABLE_LABEL = "unavailable"
    private const val UNKNOWN_HISTORY_LABEL = "none (insufficient history)"
    private const val DASH_PLACEHOLDER = "-"

    private const val EM_DASH = "\u2014"
    private const val EN_DASH = "\u2013"
    private const val PLUS_MINUS = "\u00B1"
    private const val APPROX = "\u2248"
    private const val ELLIPSIS = "\u2026"
    private const val ASCII_MAX_CODE = 127

    /**
     * Converts [text] into strictly 7-bit ASCII text, mapping common typographic symbols to
     * readable ASCII equivalents.
     */
    fun toAsciiSafe(text: String): String {
        val mapped = text
            .replace(EM_DASH, "-")
            .replace(EN_DASH, "-")
            .replace(PLUS_MINUS, "+/-")
            .replace(APPROX, "~")
            .replace(ELLIPSIS, "...")
        val sb = StringBuilder(mapped.length)
        for (ch in mapped) {
            sb.append(if (ch.code <= ASCII_MAX_CODE) ch else '?')
        }
        return sb.toString()
    }

    /**
     * Formats an optional duration range as ASCII-safe text (for example `1.0s - 3.5s`).
     */
    fun formatRange(expectedMs: Long?, lowerBoundMs: Long?, upperBoundMs: Long?): String {
        if (expectedMs == null || lowerBoundMs == null || upperBoundMs == null) {
            return DASH_PLACEHOLDER
        }
        val low = FormatUtils.formatDuration(lowerBoundMs)
        val high = FormatUtils.formatDuration(upperBoundMs)
        return if (low == high) low else "$low - $high"
    }

    /**
     * Formats a [TimeEstimateDto] as a concise single-line ASCII-safe summary for `info` commands.
     */
    fun formatEstimateSummary(estimate: TimeEstimateDto?): String {
        if (estimate == null) return UNAVAILABLE_LABEL
        val expectedMs = estimate.expectedMs
        if (expectedMs == null || estimate.confidence == EstimateConfidence.NONE) {
            val firstWarning = estimate.warnings.firstOrNull()?.takeIf { it.isNotBlank() }
            return if (firstWarning != null) {
                toAsciiSafe("none ($firstWarning)")
            } else {
                UNKNOWN_HISTORY_LABEL
            }
        }
        val expected = FormatUtils.formatDuration(expectedMs)
        val range = formatRange(expectedMs, estimate.lowerBoundMs, estimate.upperBoundMs)
        val rangePart = if (range != DASH_PLACEHOLDER && range != expected) "$range, " else ""
        return toAsciiSafe("~$expected (${rangePart}${estimate.confidence.name}, ${estimate.source.name}, n=${estimate.sampleCount})")
    }

    /**
     * Formats input sizing metadata from a [TimeEstimateDto] in ASCII-safe form.
     */
    fun formatInputSize(estimate: TimeEstimateDto): String {
        val parts = mutableListOf<String>()
        estimate.inputBytesTotal?.let { parts.add(FormatUtils.formatFileSize(it)) }
        estimate.inputItemCount?.let { count ->
            val noun = if (count == 1) "item" else "items"
            parts.add("$count $noun")
        }
        if (estimate.inputSizeTruncated) {
            parts.add("truncated")
        }
        return if (parts.isEmpty()) DASH_PLACEHOLDER else toAsciiSafe(parts.joinToString(", "))
    }

    /**
     * Formats a compact ASCII-safe live ETA string, or `null` when no confident ETA is available.
     */
    fun formatEtaCompact(
        remainingMs: Long?,
        totalMs: Long?,
        confidence: EstimateConfidence?
    ): String? {
        if (remainingMs == null || confidence == EstimateConfidence.NONE) {
            return null
        }
        val rem = FormatUtils.formatDuration(remainingMs)
        val totalPart = totalMs?.let { " / ~${FormatUtils.formatDuration(it)}" } ?: ""
        val confPart = confidence?.let { ", ${it.name}" } ?: ""
        return toAsciiSafe("~$rem$totalPart$confPart")
    }

    /**
     * Formats a [JobSummaryDto]'s ETA for table and status views, returning `"-"` when unavailable.
     */
    fun formatJobSummaryEta(job: JobSummaryDto): String =
        formatEtaCompact(
            remainingMs = job.estimatedRemainingMs,
            totalMs = job.estimatedTotalMs,
            confidence = job.estimateConfidence
        ) ?: DASH_PLACEHOLDER

    /**
     * Formats an optional expected duration in milliseconds for single-field display.
     */
    fun formatExpectedDuration(expectedMs: Long?, confidence: EstimateConfidence): String {
        if (expectedMs == null || confidence == EstimateConfidence.NONE) {
            return NONE_LABEL
        }
        return "~${FormatUtils.formatDuration(expectedMs)}"
    }

    /**
     * Builds aligned ASCII-safe key-value entries describing a [TimeEstimateDto] for CLI `estimate` commands.
     */
    fun buildEstimateEntries(estimate: TimeEstimateDto): List<Pair<String, String>> = buildList {
        add("Expected" to formatExpectedDuration(estimate.expectedMs, estimate.confidence))
        add("Range" to formatRange(estimate.expectedMs, estimate.lowerBoundMs, estimate.upperBoundMs))
        add("Confidence" to estimate.confidence.name)
        add("Source" to estimate.source.name)
        add("Samples" to estimate.sampleCount.toString())
        add("Input Size" to formatInputSize(estimate))
        if (estimate.warnings.isNotEmpty()) {
            add("Warnings" to toAsciiSafe(estimate.warnings.joinToString("; ")))
        }
    }
}
