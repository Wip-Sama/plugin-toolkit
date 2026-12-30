package org.wip.plugintoolkit.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.JobStreamRenderer
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.TimeEstimateFormatter
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.core.utils.FormatUtils
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import java.io.File
import kotlin.math.roundToInt

class JobCommand : NoOpCliktCommand(name = "job") {
    override fun help(context: Context): String = "Monitor, control, inspect logs/metrics, and clean background jobs."

    init {
        subcommands(
            JobListCommand(),
            JobStatusCommand(),
            JobWatchCommand(),
            JobLogsCommand(),
            JobMetricsCommand(),
            JobResultCommand(),
            JobReportCommand(),
            JobCancelCommand(),
            JobPauseCommand(),
            JobResumeCommand(),
            JobRestartCommand(),
            JobReorderCommand(),
            JobClearCommand(),
            JobClearEstimatesCommand(),
            JobHistoryCommand(),
            JobCleanSandboxesCommand()
        )
    }
}

private val ALLOWED_JOB_STATUS_FILTERS = setOf("all", "active", "running", "queued", "paused", "ended") +
    JobStatus.entries.map { it.name.lowercase() }

private val ALLOWED_JOB_TYPE_FILTERS = setOf("all", "install") +
    JobType.entries.map { it.name.lowercase() }

private val ALLOWED_LOG_LEVELS = setOf("DEBUG", "INFO", "WARN", "ERROR")

private class JobListCommand : ToolkitSubcommand("list", "List active and ended background jobs.") {
    private val status by option("--status", help = "active, running, queued, paused, ended, or all")
    private val type by option("--type", help = "capability, flow, setup, install, update")

    override fun run() {
        val normalizedStatus = status?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedStatus != null && normalizedStatus.lowercase() !in ALLOWED_JOB_STATUS_FILTERS) {
            cliCtx.renderer.emitError(
                "Invalid --status '$normalizedStatus'. Allowed: all, active, running, queued, paused, ended (${JobStatus.entries.joinToString(", ") { it.name }}).",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        val normalizedType = type?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedType != null && normalizedType.lowercase() !in ALLOWED_JOB_TYPE_FILTERS) {
            cliCtx.renderer.emitError(
                "Invalid --type '$normalizedType'. Allowed: all, install (${JobType.entries.joinToString(", ") { it.name }}).",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val jobs = session.client.listJobs(normalizedStatus, normalizedType)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(jobs)
                OutputMode.QUIET -> jobs.forEach { cliCtx.renderer.emitRaw(it.id) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("ID", "Type", "Status", "Progress", "ETA", "Name"),
                    rows = jobs.map {
                        listOf(
                            it.id,
                            it.type.name,
                            it.status.name,
                            "${(it.progress * 100f).roundToInt()}%",
                            TimeEstimateFormatter.formatJobSummaryEta(it),
                            it.name
                        )
                    },
                    emptyMessage = "No jobs found.",
                    asciiOnly = true
                )
            }
        }
    }
}

private class JobStatusCommand : ToolkitSubcommand("status", "Show detailed status of a job.") {
    private val id by argument(name = "id", help = "Job ID")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val job = session.client.getJob(id)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(job)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(job.summary.status.name)
                OutputMode.HUMAN -> cliCtx.renderer.emitKeyValues(
                    title = "Job: ${job.summary.id}",
                    entries = listOf(
                        "Name" to job.summary.name,
                        "Type" to job.summary.type.name,
                        "Status" to job.summary.status.name,
                        "Progress" to "${(job.summary.progress * 100f).roundToInt()}%",
                        "ETA" to TimeEstimateFormatter.formatJobSummaryEta(job.summary),
                        "Est. Total" to (
                            job.summary.estimatedTotalMs
                                ?.takeIf { job.summary.estimateConfidence != EstimateConfidence.NONE }
                                ?.let { "~${FormatUtils.formatDuration(it)}" }
                                ?: "-"
                            ),
                        "Est. Confidence" to (job.summary.estimateConfidence?.name ?: "-"),
                        "Plugin" to job.summary.pluginId,
                        "Target" to job.summary.capabilityName,
                        "Enqueued" to job.summary.enqueuedAt,
                        "Started" to (job.summary.startedAt ?: "-"),
                        "Completed" to (job.summary.completedAt ?: "-"),
                        "Resume State" to job.summary.hasResumeState.toString(),
                        "Error" to TimeEstimateFormatter.toAsciiSafe(job.summary.errorMessage ?: "-")
                    )
                )
            }
        }
    }
}

private class JobWatchCommand : ToolkitSubcommand("watch", "Stream live progress and logs for an existing job (Ctrl+C detaches).") {
    private val id by argument(name = "id", help = "Job ID")
    private val noLogs by option("--no-logs", help = "Hide log lines during watch").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val exitCode = JobStreamRenderer.watchAndRender(
                ctx = cliCtx,
                client = session.client,
                jobId = id,
                showLogs = !noLogs,
                cancelOnInterrupt = true,
                detachOnInterrupt = true
            )
            if (exitCode != CliExitCodes.SUCCESS) throw ProgramResult(exitCode)
        }
    }
}

private class JobLogsCommand : ToolkitSubcommand("logs", "Show or follow console logs for a job.") {
    private val id by argument(name = "id", help = "Job ID")
    private val follow by option("--follow", "-f", help = "Stream new log lines until job completes").flag()
    private val tail by option("--tail", "-n", help = "Show only the last N lines").int()
    private val level by option("--level", help = "Filter by log level (INFO, WARN, ERROR, DEBUG)")

    override fun run() {
        if (tail != null && tail!! <= 0) {
            cliCtx.renderer.emitError("Option --tail must be a positive integer.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        val normalizedLevel = level?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedLevel != null && normalizedLevel.uppercase() !in ALLOWED_LOG_LEVELS) {
            cliCtx.renderer.emitError(
                "Invalid --level '$normalizedLevel'. Allowed: INFO, WARN, ERROR, DEBUG.",
                ToolkitErrorCode.INVALID_PARAMS
            )
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            if (follow) {
                val exitCode = JobStreamRenderer.watchAndRender(
                    ctx = cliCtx,
                    client = session.client,
                    jobId = id,
                    showLogs = true,
                    cancelOnInterrupt = true,
                    detachOnInterrupt = true
                )
                if (exitCode != CliExitCodes.SUCCESS) throw ProgramResult(exitCode)
            } else {
                val logs = session.client.getJobLogs(id, tail, normalizedLevel)
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(logs)
                    OutputMode.QUIET, OutputMode.HUMAN -> logs.lines.forEach { cliCtx.renderer.emitRaw(it) }
                }
            }
        }
    }
}

private class JobMetricsCommand : ToolkitSubcommand("metrics", "Display execution and resource usage metrics for a job.") {
    private val id by argument(name = "id", help = "Job ID")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val metricsDto = session.client.getJobMetrics(id)
            val m = metricsDto.metrics
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(metricsDto)
                OutputMode.QUIET -> cliCtx.renderer.emitRaw(m?.totalDurationMs?.toString() ?: "0")
                OutputMode.HUMAN -> {
                    if (m == null) {
                        cliCtx.renderer.emitInfo("No metrics recorded for job '$id'.")
                    } else {
                        cliCtx.renderer.emitKeyValues(
                            title = "Metrics: $id",
                            entries = listOf(
                                "Duration" to "${m.totalDurationMs} ms",
                                "Peak Memory" to (m.memoryUsageBytes?.let { cliCtx.renderer.formatBytes(it) } ?: "—"),
                                "Total Memory" to (m.totalMemoryUsageBytes?.let { cliCtx.renderer.formatBytes(it) } ?: "—"),
                                "Peak VRAM" to (m.peakProcessVramBytes?.let { cliCtx.renderer.formatBytes(it) } ?: "—"),
                                "Avg / Peak CPU" to "${m.avgProcessCpuPercent ?: "—"}% / ${m.peakProcessCpuPercent ?: "—"}%",
                                "Timeline Samples" to m.resourceTimeline.size.toString()
                            )
                        )
                    }
                }
            }
        }
    }
}

private class JobResultCommand : ToolkitSubcommand("result", "Print or save the output result of a job.") {
    private val id by argument(name = "id", help = "Job ID")
    private val out by option("--out", "-o", help = "Save result to file")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val job = session.client.getJob(id)
            val resultText = job.result ?: ""
            if (out != null) {
                val file = File(out!!)
                file.parentFile?.mkdirs()
                file.writeText(resultText, Charsets.UTF_8)
                if (cliCtx.renderer.isMachineOutput) {
                    cliCtx.renderer.emitJson(
                        buildJsonObject {
                            put("jobId", id)
                            put("out", file.path)
                        }
                    )
                } else {
                    cliCtx.renderer.emitInfo("Saved job result to '${file.path}'.")
                }
            } else {
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(mapOf("jobId" to id, "result" to job.result))
                    OutputMode.QUIET, OutputMode.HUMAN -> cliCtx.renderer.emitRaw(resultText)
                }
            }
        }
    }
}

private class JobReportCommand : ToolkitSubcommand("report", "Export a full formatted execution report for a job.") {
    private val id by argument(name = "id", help = "Job ID")
    private val out by option("--out", "-o", help = "Write report to file")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val report = session.client.getJobReport(id)
            if (out != null) {
                val file = File(out!!)
                file.parentFile?.mkdirs()
                file.writeText(report, Charsets.UTF_8)
                if (cliCtx.renderer.isMachineOutput) {
                    cliCtx.renderer.emitJson(
                        buildJsonObject {
                            put("jobId", id)
                            put("out", file.path)
                        }
                    )
                } else {
                    cliCtx.renderer.emitInfo("Exported report to '${file.path}'.")
                }
            } else {
                if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(mapOf("jobId" to id, "report" to report))
                else cliCtx.renderer.emitRaw(report)
            }
        }
    }
}

private class JobCancelCommand : ToolkitSubcommand("cancel", "Cancel a queued, running, or paused job.") {
    private val id by argument(name = "id", help = "Job ID")
    private val force by option("--force", help = "Force cancellation immediately").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.cancelJob(id, force = force)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("jobId", id)
                        put("cancelled", true)
                        put("force", force)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Cancellation requested for job '$id' (force=$force).")
            }
        }
    }
}

private class JobPauseCommand : ToolkitSubcommand("pause", "Pause a queued or running job.") {
    private val id by argument(name = "id", help = "Job ID")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.pauseJob(id)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("jobId", id)
                        put("paused", true)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Pause requested for job '$id'.")
            }
        }
    }
}

private class JobResumeCommand : ToolkitSubcommand("resume", "Resume a paused or crashed job with resume state.") {
    private val id by argument(name = "id", help = "Job ID")
    private val watch by option("--watch", "-w", help = "Follow progress until completion").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.resumeJob(id)
            if (watch) {
                val code = JobStreamRenderer.watchAndRender(cliCtx, session.client, id, detachOnInterrupt = true)
                if (code != CliExitCodes.SUCCESS) throw ProgramResult(code)
            } else if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("jobId", id)
                        put("resumed", true)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Resumed job '$id'.")
            }
        }
    }
}

private class JobRestartCommand : ToolkitSubcommand("restart", "Restart a job as a new execution.") {
    private val id by argument(name = "id", help = "Job ID")
    private val watch by option("--watch", "-w", help = "Follow progress until completion").flag()

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val restarted = session.client.restartJob(id)
            if (watch) {
                val code = JobStreamRenderer.watchAndRender(cliCtx, session.client, restarted.summary.id, detachOnInterrupt = true)
                if (code != CliExitCodes.SUCCESS) throw ProgramResult(code)
            } else {
                when (cliCtx.config.outputMode) {
                    OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(restarted)
                    OutputMode.QUIET -> cliCtx.renderer.emitRaw(restarted.summary.id)
                    OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Restarted '$id' as '${restarted.summary.id}'.")
                }
            }
        }
    }
}

private class JobReorderCommand : ToolkitSubcommand("reorder", "Move a queued job to a new queue index.") {
    private val id by argument(name = "id", help = "Job ID")
    private val to by option("--to", help = "Zero-based target index").int().required()

    override fun run() {
        if (to < 0) {
            cliCtx.renderer.emitError("Option --to must be a non-negative integer.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.reorderJob(id, to)
            if (cliCtx.renderer.isMachineOutput) {
                cliCtx.renderer.emitJson(
                    buildJsonObject {
                        put("jobId", id)
                        put("index", to)
                    }
                )
            } else {
                cliCtx.renderer.emitInfo("Moved job '$id' to index $to.")
            }
        }
    }
}

private class JobClearCommand : ToolkitSubcommand("clear", "Clear a single ended job or all ended jobs.") {
    private val id by argument(name = "id", help = "Ended job ID").optional()
    private val all by option("--all", help = "Clear all ended jobs").flag()

    override fun run() {
        if (id == null && !all) {
            cliCtx.renderer.emitError("Provide a job ID or --all.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        if (id != null && all) {
            cliCtx.renderer.emitError("Cannot specify both a job ID and --all.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            if (all) {
                session.client.clearAllEndedJobs()
                if (cliCtx.renderer.isMachineOutput) {
                    cliCtx.renderer.emitJson(buildJsonObject { put("clearedAll", true) })
                } else {
                    cliCtx.renderer.emitInfo("Cleared all ended jobs.")
                }
            } else {
                session.client.clearEndedJob(id!!)
                if (cliCtx.renderer.isMachineOutput) {
                    cliCtx.renderer.emitJson(buildJsonObject { put("clearedJobId", id!!) })
                } else {
                    cliCtx.renderer.emitInfo("Cleared ended job '$id'.")
                }
            }
        }
    }
}

private class JobClearEstimatesCommand : ToolkitSubcommand("clear-estimates", "Clear all statistical time estimation history.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.clearTimeEstimates()
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(
                    buildJsonObject { put("clearedTimeEstimates", true) }
                )
                OutputMode.QUIET -> cliCtx.renderer.emitRaw("ok")
                OutputMode.HUMAN -> cliCtx.renderer.emitInfo("Cleared all statistical time estimation history.")
            }
        }
    }
}

private class JobHistoryCommand : ToolkitSubcommand("history", "Show job lifecycle event history.") {
    private val limit by option("--limit", "-n", help = "Max entries to show").int()

    override fun run() {
        if (limit != null && limit!! <= 0) {
            cliCtx.renderer.emitError("Option --limit must be a positive integer.", ToolkitErrorCode.INVALID_PARAMS)
            throw ProgramResult(CliExitCodes.USAGE_OR_VALIDATION)
        }
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val history = session.client.getJobHistory(limit)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(history)
                OutputMode.QUIET -> history.entries.forEach { cliCtx.renderer.emitRaw("${it.jobId}:${it.event}") }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("Job ID", "Name", "Event", "Details"),
                    rows = history.entries.map { listOf(it.jobId, it.jobName, it.event, it.details ?: "—") },
                    emptyMessage = "No job history entries."
                )
            }
        }
    }
}

private class JobCleanSandboxesCommand : ToolkitSubcommand("clean-sandboxes", "Remove orphaned job sandbox directories across scratch disks.") {
    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val removed = session.client.cleanOrphanSandboxes()
            if (cliCtx.renderer.isMachineOutput) cliCtx.renderer.emitJson(mapOf("removedSandboxes" to removed))
            else cliCtx.renderer.emitInfo("Cleaned $removed orphan sandbox directory(ies).")
        }
    }
}
