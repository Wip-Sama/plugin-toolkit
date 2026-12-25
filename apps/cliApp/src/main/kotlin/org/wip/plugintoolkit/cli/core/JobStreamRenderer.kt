package org.wip.plugintoolkit.cli.core

import kotlinx.coroutines.runBlocking
import org.wip.plugintoolkit.control.ToolkitClient
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.features.job.model.JobStatus
import java.io.File
import kotlin.math.roundToInt

/**
 * Streams live job progress, status changes, and console logs from a [ToolkitClient],
 * keeping `stdout` strictly pure for `--json`/`--ndjson` and results while rendering
 * human progress/logs to `stderr`.
 */
object JobStreamRenderer {

    /**
     * Watches [jobId] until completion and returns the appropriate POSIX exit code.
     */
    suspend fun watchAndRender(
        ctx: CliRuntimeContext,
        client: ToolkitClient,
        jobId: String,
        includeExistingLogs: Boolean = true,
        showLogs: Boolean = true,
        cancelOnInterrupt: Boolean = true,
        detachOnInterrupt: Boolean = false,
        outFile: String? = null
    ): Int {
        var finished = false
        val shutdownHook = if (cancelOnInterrupt) {
            Thread({
                if (!finished) {
                    if (detachOnInterrupt) {
                        ctx.renderer.emitInfo("Detached from job $jobId. Resume watching with: ptk job watch $jobId")
                    } else {
                        ctx.renderer.emitInfo("Interrupt received; cancelling job $jobId...")
                        runBlocking { runCatching { client.cancelJob(jobId, force = false) } }
                    }
                }
            }, "ptk-job-interrupt-$jobId").also { hook ->
                runCatching { Runtime.getRuntime().addShutdownHook(hook) }
            }
        } else {
            null
        }

        var lastPercent = -1
        var exitCode = CliExitCodes.SUCCESS
        try {
            client.watchJob(jobId, includeExistingLogs = includeExistingLogs).collect { event ->
                when (event) {
                    is JobStreamEvent.StatusChanged -> {
                        if (ctx.config.outputMode == OutputMode.NDJSON) {
                            ctx.renderer.emitJson(event)
                        } else if (ctx.config.outputMode == OutputMode.HUMAN) {
                            val detail = event.message?.takeIf { it.isNotBlank() }?.let { " — $it" } ?: ""
                            ctx.renderer.emitInfo("[$jobId] Status: ${event.status}$detail")
                        }
                    }

                    is JobStreamEvent.ProgressUpdated -> {
                        if (ctx.config.outputMode == OutputMode.NDJSON) {
                            ctx.renderer.emitJson(event)
                        } else if (ctx.config.outputMode == OutputMode.HUMAN) {
                            val pct = (event.progress.mainProgress * 100f).roundToInt().coerceIn(0, 100)
                            if (pct != lastPercent || !event.progress.mainMessage.isNullOrBlank()) {
                                lastPercent = pct
                                val msg = event.progress.mainMessage?.takeIf { it.isNotBlank() }?.let { " $it" } ?: ""
                                ctx.renderer.emitInfo("[$jobId] Progress: $pct%$msg")
                            }
                        }
                    }

                    is JobStreamEvent.LogAppended -> {
                        if (ctx.config.outputMode == OutputMode.NDJSON) {
                            ctx.renderer.emitJson(event)
                        } else if (ctx.config.outputMode == OutputMode.HUMAN && showLogs) {
                            ctx.renderer.emitInfo(event.line)
                        }
                    }

                    is JobStreamEvent.Finished -> {
                        finished = true
                        val job = event.job
                        if (outFile != null && job.result != null) {
                            val file = File(outFile)
                            file.parentFile?.mkdirs()
                            file.writeText(job.result!!, Charsets.UTF_8)
                            ctx.renderer.emitInfo("Result written to ${file.path}")
                        }

                        when (ctx.config.outputMode) {
                            OutputMode.NDJSON -> ctx.renderer.emitJson(event)
                            OutputMode.JSON -> ctx.renderer.emitJson(job)
                            OutputMode.QUIET -> ctx.renderer.emitRaw(job.result ?: job.summary.id)
                            OutputMode.HUMAN -> {
                                when (job.summary.status) {
                                    JobStatus.Completed -> {
                                        ctx.renderer.emitInfo("Job ${job.summary.id} completed.")
                                        job.result?.let { ctx.renderer.emitRaw(it) }
                                    }
                                    JobStatus.Failed -> {
                                        ctx.renderer.emitError(
                                            job.summary.errorMessage ?: "Job ${job.summary.id} failed.",
                                            ToolkitErrorCode.JOB_FAILED
                                        )
                                    }
                                    JobStatus.Cancelled -> {
                                        ctx.renderer.emitError(
                                            "Job ${job.summary.id} was cancelled.",
                                            ToolkitErrorCode.JOB_CANCELLED
                                        )
                                    }
                                    else -> Unit
                                }
                            }
                        }

                        exitCode = when (job.summary.status) {
                            JobStatus.Completed -> CliExitCodes.SUCCESS
                            JobStatus.Cancelled -> CliExitCodes.JOB_CANCELLED
                            JobStatus.Failed -> CliExitCodes.JOB_FAILED
                            else -> CliExitCodes.GENERAL_ERROR
                        }
                    }
                }
            }
        } finally {
            shutdownHook?.let { hook ->
                runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
            }
        }
        return exitCode
    }
}
