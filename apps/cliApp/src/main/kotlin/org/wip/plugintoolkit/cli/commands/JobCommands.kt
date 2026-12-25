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
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.JobStreamRenderer
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.ToolkitSubcommand
import org.wip.plugintoolkit.control.StandaloneInitProfile
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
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
            JobHistoryCommand(),
            JobCleanSandboxesCommand()
        )
    }
}

private class JobListCommand : ToolkitSubcommand("list", "List active and ended background jobs.") {
    private val status by option("--status", help = "active, running, queued, paused, ended, or all")
    private val type by option("--type", help = "capability, flow, setup, install, update")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            val jobs = session.client.listJobs(status, type)
            when (cliCtx.config.outputMode) {
                OutputMode.JSON, OutputMode.NDJSON -> cliCtx.renderer.emitJson(jobs)
                OutputMode.QUIET -> jobs.forEach { cliCtx.renderer.emitRaw(it.id) }
                OutputMode.HUMAN -> cliCtx.renderer.emitTable(
                    headers = listOf("ID", "Type", "Status", "Progress", "Name"),
                    rows = jobs.map {
                        listOf(it.id, it.type.name, it.status.name, "${(it.progress * 100f).roundToInt()}%", it.name)
                    },
                    emptyMessage = "No jobs found."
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
                        "Plugin" to job.summary.pluginId,
                        "Target" to job.summary.capabilityName,
                        "Enqueued" to job.summary.enqueuedAt,
                        "Started" to (job.summary.startedAt ?: "—"),
                        "Completed" to (job.summary.completedAt ?: "—"),
                        "Resume State" to job.summary.hasResumeState.toString(),
                        "Error" to (job.summary.errorMessage ?: "—")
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
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            if (follow) {
                JobStreamRenderer.watchAndRender(
                    ctx = cliCtx,
                    client = session.client,
                    jobId = id,
                    showLogs = true,
                    cancelOnInterrupt = true,
                    detachOnInterrupt = true
                )
            } else {
                val logs = session.client.getJobLogs(id, tail, level)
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
                cliCtx.renderer.emitInfo("Saved job result to '${file.path}'.")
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
                cliCtx.renderer.emitInfo("Exported report to '${file.path}'.")
            } else {
                if (cliCtx.config.outputMode == OutputMode.JSON) cliCtx.renderer.emitJson(mapOf("jobId" to id, "report" to report))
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
            cliCtx.renderer.emitInfo("Cancellation requested for job '$id' (force=$force).")
        }
    }
}

private class JobPauseCommand : ToolkitSubcommand("pause", "Pause a queued or running job.") {
    private val id by argument(name = "id", help = "Job ID")

    override fun run() {
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.pauseJob(id)
            cliCtx.renderer.emitInfo("Pause requested for job '$id'.")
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
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            session.client.reorderJob(id, to)
            cliCtx.renderer.emitInfo("Moved job '$id' to index $to.")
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
        cliCtx.withClient(initProfile = StandaloneInitProfile.PLUGINS_METADATA) { session ->
            if (all) {
                session.client.clearAllEndedJobs()
                cliCtx.renderer.emitInfo("Cleared all ended jobs.")
            } else {
                session.client.clearEndedJob(id!!)
                cliCtx.renderer.emitInfo("Cleared ended job '$id'.")
            }
        }
    }
}

private class JobHistoryCommand : ToolkitSubcommand("history", "Show job lifecycle event history.") {
    private val limit by option("--limit", "-n", help = "Max entries to show").int()

    override fun run() {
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
            if (cliCtx.config.outputMode == OutputMode.JSON) cliCtx.renderer.emitJson(mapOf("removedSandboxes" to removed))
            else cliCtx.renderer.emitInfo("Cleaned $removed orphan sandbox directory(ies).")
        }
    }
}
