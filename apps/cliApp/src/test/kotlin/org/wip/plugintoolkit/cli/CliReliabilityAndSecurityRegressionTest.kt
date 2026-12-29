package org.wip.plugintoolkit.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.CliGlobalConfig
import org.wip.plugintoolkit.cli.core.CliPathInstaller
import org.wip.plugintoolkit.cli.core.CliRuntimeContext
import org.wip.plugintoolkit.cli.core.JobStreamRenderer
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.control.ConnectedToolkitSession
import org.wip.plugintoolkit.control.ToolkitClient
import org.wip.plugintoolkit.control.model.CapabilityDefaultsDto
import org.wip.plugintoolkit.control.model.FlowExportDto
import org.wip.plugintoolkit.control.model.FlowSummaryDto
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.model.JobSummaryDto
import org.wip.plugintoolkit.control.model.KeyPairDto
import org.wip.plugintoolkit.control.model.PluginSettingsMutationResultDto
import org.wip.plugintoolkit.control.model.PluginSummaryDto
import org.wip.plugintoolkit.control.model.RepoSummaryDto
import org.wip.plugintoolkit.control.model.SystemStatusDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsSnapshot
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CliReliabilityAndSecurityRegressionTest {

    private data class CliResult(
        val exitCode: Int,
        val stdout: List<String>,
        val stderr: List<String>,
        val sessionInvocations: Int
    )

    private fun runCli(
        client: ToolkitClient,
        vararg args: String,
        cleanup: suspend () -> Unit = {}
    ): CliResult {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val invocations = AtomicInteger(0)
        val cli = PluginToolkitCli(
            sessionFactory = {
                invocations.incrementAndGet()
                ConnectedToolkitSession(
                    client = client,
                    isAttached = true,
                    hostPid = 4321L,
                    hostOwnerType = LockOwnerType.DESKTOP,
                    cleanup = cleanup
                )
            },
            stdoutWriter = { out.add(it) },
            stderrWriter = { err.add(it) },
            stdinInteractiveProvider = { false }
        )
        val exitCode = try {
            cli.parse(args.toList())
            0
        } catch (pr: ProgramResult) {
            pr.statusCode
        }
        return CliResult(exitCode, out, err, invocations.get())
    }

    private fun sampleJob(id: String, status: JobStatus, result: String? = null, error: String? = null): JobDetailDto =
        JobDetailDto(
            summary = JobSummaryDto(
                id = id,
                name = "Test Job",
                type = JobType.Capability,
                status = status,
                pluginId = "org.wip.demo",
                capabilityName = "echo",
                enqueuedAt = "2026-12-25T00:00:00Z",
                progress = if (status == JobStatus.Completed) 1f else 0.5f,
                errorMessage = error
            ),
            result = result
        )

    private fun samplePlugin(pkg: String = "org.wip.demo"): PluginSummaryDto = PluginSummaryDto(
        pkg = pkg,
        name = "Demo",
        version = "1.0.0",
        isEnabled = true,
        isLoaded = true,
        isLoading = false,
        isValidated = true,
        isLockedInUse = false,
        isCompatible = true,
        status = "VALIDATED",
        installPath = "/plugins/demo"
    )

    // ── P0-16: CliPathInstaller env-var, escaping, absolute path & timeout ──

    @Test
    fun testPathInstallerUsesEnvVarAndAbsolutePowerShellWithoutInterpolation() {
        val maliciousDir = "C:\\Users\\O'Brien\\bin\u2019; Start-Process calc #"
        val pb = CliPathInstaller.buildPowerShellProcessBuilder(
            binDir = maliciousDir,
            systemRoot = "C:\\Windows"
        )

        val cmd = pb.command()
        assertEquals(
            File("C:\\Windows", "System32\\WindowsPowerShell\\v1.0\\powershell.exe").path,
            cmd[0],
            "Must invoke absolute SystemRoot PowerShell path"
        )
        assertTrue(cmd.contains("-NoProfile"))
        assertTrue(cmd.contains("-NonInteractive"))
        val scriptArg = cmd.last()
        assertTrue(scriptArg.contains("\$env:${CliPathInstaller.PTK_BIN_DIR_ENV}"))
        assertFalse(scriptArg.contains("O'Brien"), "binDir must never be interpolated into PowerShell -Command")
        assertFalse(scriptArg.contains("\u2019"), "Unicode curly quotes must never appear in PowerShell -Command")
        assertEquals(maliciousDir, pb.environment()[CliPathInstaller.PTK_BIN_DIR_ENV])
        assertTrue(pb.redirectErrorStream())
    }

    @Test
    fun testPathInstallerPrintEscapingHandlesQuotesUnicodeAndShellMetachars() {
        val curlyWinPath = "C:\\Users\\O'Brien\u2018\u2019\u201A\u201B\\bin; calc"
        val escapedPs = CliPathInstaller.escapePowerShellSingleQuoted(curlyWinPath)
        assertFalse(escapedPs.contains('\u2018'))
        assertFalse(escapedPs.contains('\u2019'))
        assertFalse(escapedPs.contains('\u201A'))
        assertFalse(escapedPs.contains('\u201B'))
        assertTrue(escapedPs.contains("O''Brien"))
        assertTrue(escapedPs.contains("[char]0x2019"))

        val posixCmd = CliPathInstaller.buildPosixShellInstruction(
            binDir = "/tmp/o'brien\"$(id)`whoami`\\bin",
            profilePath = "~/.bashrc"
        )
        assertTrue(posixCmd.startsWith("printf '%s\\n' '"))
        assertTrue(posixCmd.endsWith("' >> ~/.bashrc"))
        assertTrue(posixCmd.contains("export PATH="))
        assertTrue(posixCmd.contains("'\\''"), "Single quote must be safely escaped for outer POSIX single-quoting")
        assertTrue(posixCmd.contains("\\\$(id)"), "Command substitution must be escaped for double-quoted export")
        assertTrue(posixCmd.contains("\\`whoami\\`"), "Backticks must be escaped for double-quoted export")
        assertTrue(posixCmd.contains("\\\""), "Double quotes must be escaped for double-quoted export")

        assertFailsWith<IllegalArgumentException> {
            CliPathInstaller.buildInstallPlan("/tmp/bad\nrm -rf /", CliPathInstaller.OsFamily.LINUX)
        }
        assertFailsWith<IllegalArgumentException> {
            CliPathInstaller.buildInstallPlan("/tmp/bad\u0000path", CliPathInstaller.OsFamily.LINUX)
        }
    }

    @Test
    fun testPathInstallerEnforcesTimeoutAndRejectsMissingWindowsDirectory() {
        val tempDir = Files.createTempDirectory("ptk_path_test_").toFile()
        try {
            val missingPlan = CliPathInstaller.InstallPlan(
                binDir = File(tempDir, "does-not-exist").absolutePath,
                osFamily = CliPathInstaller.OsFamily.WINDOWS,
                alreadyOnPath = false,
                shellInstruction = ""
            )
            val missingResult = CliPathInstaller.applyUserPath(missingPlan)
            assertTrue(missingResult.isFailure, "Non-existent directory must fail before invoking PowerShell")

            var capturedEnvDir: String? = null
            val okPlan = CliPathInstaller.InstallPlan(
                binDir = tempDir.absolutePath,
                osFamily = CliPathInstaller.OsFamily.WINDOWS,
                alreadyOnPath = false,
                shellInstruction = ""
            )
            val okResult = CliPathInstaller.applyUserPath(
                plan = okPlan,
                timeoutSeconds = 5L,
                validateDirExists = true,
                processRunner = { pb, _ ->
                    capturedEnvDir = pb.environment()[CliPathInstaller.PTK_BIN_DIR_ENV]
                    0 to ""
                }
            )
            assertTrue(okResult.isSuccess)
            assertEquals(tempDir.absolutePath, capturedEnvDir)

            // Verify quoted Windows PATH entry detection
            val quotedPlan = CliPathInstaller.buildInstallPlan(
                binDir = tempDir.absolutePath,
                osFamily = CliPathInstaller.OsFamily.WINDOWS,
                pathEnv = "C:\\Windows\\System32;\"${tempDir.absolutePath}\\\""
            )
            assertTrue(quotedPlan.alreadyOnPath, "Quoted PATH entry should be recognized as already on PATH")

            // Verify non-positive timeout is rejected
            assertFailsWith<IllegalArgumentException> {
                CliPathInstaller.runProcessWithTimeout(ProcessBuilder("echo"), timeoutSeconds = 0L)
            }

            // Verify real process timeout & destroyForcibly using a fast-failing 1s timeout
            val sleeper = if (CliPathInstaller.detectOsFamily() == CliPathInstaller.OsFamily.WINDOWS) {
                ProcessBuilder(
                    CliPathInstaller.resolveWindowsPowerShellExecutable(),
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    "Start-Sleep -Seconds 30"
                ).redirectErrorStream(true)
            } else {
                ProcessBuilder("sleep", "30").redirectErrorStream(true)
            }
            val startMs = System.currentTimeMillis()
            val ex = assertFailsWith<IllegalStateException> {
                CliPathInstaller.runProcessWithTimeout(sleeper, timeoutSeconds = 1L)
            }
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue(ex.message?.contains("timed out") == true)
            assertTrue(elapsedMs < 10_000L, "Process must be forcibly terminated promptly after 1s timeout, took ${elapsedMs}ms")

            // On Windows, verify escaped PowerShell literal evaluates identically in real powershell.exe without breakout
            if (CliPathInstaller.detectOsFamily() == CliPathInstaller.OsFamily.WINDOWS) {
                val tricky = "C:\\Users\\O'Brien\u2018\u2019\u201A\u201B\\bin; Write-Output PWNED #"
                val literal = CliPathInstaller.escapePowerShellSingleQuoted(tricky)
                val psCheck = ProcessBuilder(
                    CliPathInstaller.resolveWindowsPowerShellExecutable(),
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    "\$v = $literal; if (\$v.Length -eq ${tricky.length}) { Write-Output 'SAFE_OK' } else { exit 9 }"
                ).redirectErrorStream(true)
                val (psExit, psOut) = CliPathInstaller.runProcessWithTimeout(psCheck, timeoutSeconds = 10L)
                assertEquals(0, psExit, "Escaped literal failed PowerShell evaluation: $psOut")
                assertEquals("SAFE_OK", psOut)
                assertFalse(psOut.contains("PWNED"))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ── P0-24: DevCommands private.key owner-only permissions ──

    @Test
    fun testDevKeygenCreatesOwnerOnlyPrivateKeyAndSupportsNdjson() {
        val client = mockk<ToolkitClient>(relaxed = true)
        coEvery { client.generateKeyPair() } returns KeyPairDto("SECRET_PRIV_KEY", "PUBLIC_KEY_DATA")

        val outDir = Files.createTempDirectory("ptk_keygen_test_")
        try {
            val res = runCli(client, "--ndjson", "dev", "keygen", "--out-dir", outDir.toAbsolutePath().toString())
            assertEquals(0, res.exitCode)
            assertEquals(1, res.stdout.size, "NDJSON mode must emit single-line JSON output on stdout")
            val json = Json.parseToJsonElement(res.stdout.single()).jsonObject
            assertNotNull(json["privateKeyPath"])
            assertNotNull(json["publicKeyPath"])

            val privateKeyPath = outDir.resolve("private.key")
            val publicKeyPath = outDir.resolve("public.key")
            assertEquals("SECRET_PRIV_KEY", Files.readString(privateKeyPath, Charsets.UTF_8))
            assertEquals("PUBLIC_KEY_DATA", Files.readString(publicKeyPath, Charsets.UTF_8))

            val supportedViews = privateKeyPath.fileSystem.supportedFileAttributeViews()
            if ("posix" in supportedViews) {
                val perms = Files.getPosixFilePermissions(privateKeyPath)
                assertEquals(PosixFilePermissions.fromString("rw-------"), perms)
            } else if ("acl" in supportedViews) {
                val aclView = Files.getFileAttributeView(privateKeyPath, AclFileAttributeView::class.java)
                val owner = Files.getOwner(privateKeyPath)
                assertNotNull(aclView)
                assertEquals(1, aclView.acl.size, "Windows private.key ACL must contain only the current owner ACE")
                assertEquals(owner, aclView.acl.single().principal())
            }

            // Re-running keygen over an existing private.key must preserve owner-only permissions
            coEvery { client.generateKeyPair() } returns KeyPairDto("SECRET_PRIV_KEY_2", "PUBLIC_KEY_DATA_2")
            val overwriteRes = runCli(client, "--json", "dev", "keygen", "--out-dir", outDir.toAbsolutePath().toString())
            assertEquals(0, overwriteRes.exitCode)
            assertEquals("SECRET_PRIV_KEY_2", Files.readString(privateKeyPath, Charsets.UTF_8))
            if ("posix" in supportedViews) {
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(privateKeyPath))
            } else if ("acl" in supportedViews) {
                val aclView = Files.getFileAttributeView(privateKeyPath, AclFileAttributeView::class.java)
                assertNotNull(aclView)
                assertEquals(1, aclView.acl.size)
            }

            // Blank --out-dir must fail with USAGE_OR_VALIDATION and never leak private key to stdout
            val blankOutDirRes = runCli(client, "--json", "dev", "keygen", "--out-dir", "   ")
            assertEquals(CliExitCodes.USAGE_OR_VALIDATION, blankOutDirRes.exitCode)
            assertEquals(0, blankOutDirRes.sessionInvocations)
            assertFalse(blankOutDirRes.stdout.joinToString("\n").contains("SECRET_PRIV_KEY"))

            // --out-dir pointing to an existing regular file must fail with USAGE_OR_VALIDATION
            val fileOutDirRes = runCli(client, "--json", "dev", "keygen", "--out-dir", publicKeyPath.toAbsolutePath().toString())
            assertEquals(CliExitCodes.USAGE_OR_VALIDATION, fileOutDirRes.exitCode)
            assertEquals(0, fileOutDirRes.sessionInvocations)
        } finally {
            outDir.toFile().deleteRecursively()
        }
    }

    // ── P1-13 & P1-26: NonCancellable cleanup + distinct Timeout vs Interrupt exit codes ──

    @Test
    fun testWithClientRunsNonCancellableCleanupAndDistinguishesTimeoutFromInterrupt() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val timeoutCleanupCompleted = AtomicBoolean(false)
        val timeoutCtx = CliRuntimeContext(
            CliGlobalConfig(
                outputMode = OutputMode.JSON,
                timeoutSeconds = 1,
                sessionFactory = {
                    ConnectedToolkitSession(
                        client = client,
                        isAttached = false,
                        hostPid = 1L,
                        hostOwnerType = LockOwnerType.CLI,
                        cleanup = {
                            delay(50)
                            timeoutCleanupCompleted.set(true)
                        }
                    )
                },
                stdoutWriter = {},
                stderrWriter = {}
            )
        )
        val timeoutResult = assertFailsWith<ProgramResult> {
            timeoutCtx.withClient {
                delay(10_000)
            }
        }
        assertEquals(CliExitCodes.JOB_CANCELLED, timeoutResult.statusCode)
        assertTrue(timeoutCleanupCompleted.get(), "Timeout teardown must complete inside NonCancellable")

        val interruptCleanupCompleted = AtomicBoolean(false)
        val interruptOut = mutableListOf<String>()
        val interruptCtx = CliRuntimeContext(
            CliGlobalConfig(
                outputMode = OutputMode.JSON,
                sessionFactory = {
                    ConnectedToolkitSession(
                        client = client,
                        isAttached = false,
                        hostPid = 1L,
                        hostOwnerType = LockOwnerType.CLI,
                        cleanup = {
                            delay(50)
                            interruptCleanupCompleted.set(true)
                        }
                    )
                },
                stdoutWriter = { interruptOut.add(it) },
                stderrWriter = {}
            )
        )
        val interruptResult = assertFailsWith<ProgramResult> {
            interruptCtx.withClient {
                throw CancellationException("simulated Ctrl-C")
            }
        }
        assertEquals(CliExitCodes.INTERRUPTED, interruptResult.statusCode)
        assertTrue(interruptCleanupCompleted.get(), "Cancellation teardown must complete inside NonCancellable")
        assertTrue(interruptOut.joinToString("\n").contains("interrupted"))

        // Real JVM thread interruption inside runBlocking must also flush NonCancellable cleanup and exit 130
        val threadInterruptCleanup = AtomicBoolean(false)
        val started = AtomicBoolean(false)
        val observedExitCode = AtomicInteger(-1)
        val threadCtx = CliRuntimeContext(
            CliGlobalConfig(
                outputMode = OutputMode.JSON,
                sessionFactory = {
                    ConnectedToolkitSession(
                        client = client,
                        isAttached = false,
                        hostPid = 1L,
                        hostOwnerType = LockOwnerType.CLI,
                        cleanup = {
                            delay(50)
                            threadInterruptCleanup.set(true)
                        }
                    )
                },
                stdoutWriter = {},
                stderrWriter = {}
            )
        )
        val worker = Thread {
            try {
                threadCtx.withClient {
                    started.set(true)
                    delay(10_000)
                }
            } catch (pr: ProgramResult) {
                observedExitCode.set(pr.statusCode)
            }
        }
        worker.start()
        val deadline = System.currentTimeMillis() + 5_000L
        while (!started.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(started.get(), "Worker thread did not enter withClient")
        worker.interrupt()
        worker.join(5_000L)
        assertFalse(worker.isAlive, "Interrupted worker thread must terminate promptly")
        assertEquals(CliExitCodes.INTERRUPTED, observedExitCode.get())
        assertTrue(threadInterruptCleanup.get(), "Thread-interrupted teardown must complete inside NonCancellable")
    }

    // ── P1-19: ParameterInputParser structured error exit codes (no stack traces) ──

    @Test
    fun testParameterInputParserErrorsReturnStructuredJsonAndExitCodesWithoutConnecting() {
        val client = mockk<ToolkitClient>(relaxed = true)

        val cases = listOf(
            arrayOf("--json", "cap", "run", "org.wip.demo", "echo", "-p", "malformedParam") to CliExitCodes.USAGE_OR_VALIDATION,
            arrayOf("--json", "cap", "run", "org.wip.demo", "echo", "-p", "   =blankKey") to CliExitCodes.USAGE_OR_VALIDATION,
            arrayOf("--ndjson", "cap", "run", "org.wip.demo", "echo", "--params-file", "/does/not/exist/params.json") to CliExitCodes.NOT_FOUND,
            arrayOf("--json", "cap", "defaults", "set", "org.wip.demo", "echo", "-p", "bad") to CliExitCodes.USAGE_OR_VALIDATION,
            arrayOf("--json", "cap", "defaults", "set-global", "org.wip.demo", "-p", "bad") to CliExitCodes.USAGE_OR_VALIDATION,
            arrayOf("--ndjson", "flow", "run", "MyFlow", "--params-json", "{invalid-json") to CliExitCodes.USAGE_OR_VALIDATION,
            arrayOf("--json", "flow", "restart", "MyFlow", "-p", "bad") to CliExitCodes.USAGE_OR_VALIDATION,
            arrayOf("--json", "flow", "defaults", "set", "MyFlow", "-p", "bad") to CliExitCodes.USAGE_OR_VALIDATION,
            arrayOf("--json", "plugin", "run-action", "org.wip.demo", "act", "--params-file", "/missing/file.json") to CliExitCodes.NOT_FOUND,
            arrayOf("--ndjson", "interactive", "launch", "org.wip.demo", "-p", "bad") to CliExitCodes.USAGE_OR_VALIDATION
        )

        for ((args, expectedCode) in cases) {
            val res = runCli(client, *args)
            assertEquals(expectedCode, res.exitCode, "Unexpected exit code for args=${args.joinToString(" ")}")
            assertEquals(0, res.sessionInvocations, "Parser errors must fail fast before opening a toolkit session")
            assertTrue(res.stdout.isNotEmpty(), "Machine output error envelope must be emitted on stdout")
            val payload = Json.parseToJsonElement(res.stdout.joinToString("\n")).jsonObject
            assertNotNull(payload["error"]?.jsonPrimitive?.content)
            val expectedErrorCode = if (expectedCode == CliExitCodes.NOT_FOUND) ToolkitErrorCode.NOT_FOUND.name else ToolkitErrorCode.INVALID_PARAMS.name
            assertEquals(expectedErrorCode, payload["code"]?.jsonPrimitive?.content)
        }
    }

    // ── P1-19: JobStreamRenderer premature EOF & bounded shutdown hook ──

    @Test
    fun testJobStreamRendererReturnsIpcErrorOnPrematureEof() = runBlocking {
        val client = mockk<ToolkitClient>(relaxed = true)
        every { client.watchJob("j-eof", true) } returns flowOf(
            JobStreamEvent.StatusChanged("j-eof", JobStatus.Running),
            JobStreamEvent.LogAppended("j-eof", "working...")
        )

        val out = mutableListOf<String>()
        val ctx = CliRuntimeContext(
            CliGlobalConfig(
                outputMode = OutputMode.JSON,
                stdoutWriter = { out.add(it) },
                stderrWriter = {}
            )
        )

        val exitCode = JobStreamRenderer.watchAndRender(
            ctx = ctx,
            client = client,
            jobId = "j-eof",
            cancelOnInterrupt = false
        )
        assertEquals(CliExitCodes.IPC_ERROR, exitCode)
        val errJson = Json.parseToJsonElement(out.joinToString("\n")).jsonObject
        assertEquals(ToolkitErrorCode.IPC_ERROR.name, errJson["code"]?.jsonPrimitive?.content)
    }

    @Test
    fun testJobStreamRendererReturnsIpcErrorOnEmptyStream() = runBlocking {
        val client = mockk<ToolkitClient>(relaxed = true)
        every { client.watchJob("j-empty", true) } returns emptyFlow()

        val ctx = CliRuntimeContext(CliGlobalConfig(stdoutWriter = {}, stderrWriter = {}))
        val exitCode = JobStreamRenderer.watchAndRender(ctx, client, "j-empty", cancelOnInterrupt = false)
        assertEquals(CliExitCodes.IPC_ERROR, exitCode)
    }

    @Test
    fun testJobStreamRendererShutdownHookBoundsCancelTimeoutAndRespectsFinishedFlag() {
        val client = mockk<ToolkitClient>(relaxed = true)
        coEvery { client.cancelJob("j-hang", false) } coAnswers {
            delay(30_000L)
        }

        val err = mutableListOf<String>()
        val ctx = CliRuntimeContext(CliGlobalConfig(stdoutWriter = {}, stderrWriter = { err.add(it) }))

        // When already finished, interrupt handler must not call cancelJob
        val alreadyFinished = AtomicBoolean(true)
        JobStreamRenderer.createInterruptHandler(
            ctx = ctx,
            client = client,
            jobId = "j-hang",
            finished = alreadyFinished,
            detachOnInterrupt = false,
            cancelTimeoutMs = 150L
        ).run()
        coVerify(exactly = 0) { client.cancelJob(any(), any()) }

        // When not finished and cancelJob hangs, handler must return promptly after timeout and only execute once
        val notFinished = AtomicBoolean(false)
        val handler = JobStreamRenderer.createInterruptHandler(
            ctx = ctx,
            client = client,
            jobId = "j-hang",
            finished = notFinished,
            detachOnInterrupt = false,
            cancelTimeoutMs = 150L
        )
        val startMs = System.currentTimeMillis()
        handler.run()
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue(elapsedMs < 3_000L, "Shutdown hook cancel must be bounded by timeout, took ${elapsedMs}ms")
        assertTrue(err.any { it.contains("Timed out") })

        // Re-invoking the same handler must be a no-op once finished flag transitions to true
        handler.run()
        coVerify(exactly = 1) { client.cancelJob("j-hang", false) }

        // Non-cancellation error during cancelJob must be reported without hanging or claiming timeout
        val failingClient = mockk<ToolkitClient>(relaxed = true)
        coEvery { failingClient.cancelJob("j-err", false) } throws IllegalStateException("socket closed")
        val err2 = mutableListOf<String>()
        val ctx2 = CliRuntimeContext(CliGlobalConfig(stdoutWriter = {}, stderrWriter = { err2.add(it) }))
        JobStreamRenderer.createInterruptHandler(
            ctx = ctx2,
            client = failingClient,
            jobId = "j-err",
            finished = AtomicBoolean(false),
            detachOnInterrupt = false,
            cancelTimeoutMs = 500L
        ).run()
        assertTrue(err2.any { it.contains("Failed to cancel") && it.contains("socket closed") })
        assertFalse(err2.any { it.contains("Timed out") })
    }

    // ── P1-19: JobLogsCommand --follow exit code propagation ──

    @Test
    fun testJobLogsFollowPropagatesFailureCancelledAndPrematureEofExitCodes() {
        val client = mockk<ToolkitClient>(relaxed = true)
        every { client.watchJob("j-fail", true) } returns flowOf(
            JobStreamEvent.Finished("j-fail", sampleJob("j-fail", JobStatus.Failed, error = "boom"))
        )
        every { client.watchJob("j-cancel", true) } returns flowOf(
            JobStreamEvent.Finished("j-cancel", sampleJob("j-cancel", JobStatus.Cancelled))
        )
        every { client.watchJob("j-eof", true) } returns flowOf(
            JobStreamEvent.LogAppended("j-eof", "partial log")
        )

        assertEquals(CliExitCodes.JOB_FAILED, runCli(client, "job", "logs", "j-fail", "--follow").exitCode)
        assertEquals(CliExitCodes.JOB_CANCELLED, runCli(client, "job", "logs", "j-cancel", "--follow").exitCode)
        assertEquals(CliExitCodes.IPC_ERROR, runCli(client, "job", "logs", "j-eof", "--follow").exitCode)
    }

    // ── P1-26: Conflicting flags, invalid enum/numeric values & completions error code ──

    @Test
    fun testConflictingFlagsAndInvalidValuesFailWithUsageOrValidation() {
        val client = mockk<ToolkitClient>(relaxed = true)

        val jsonAndNdjson = runCli(client, "--json", "--ndjson", "system", "status")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, jsonAndNdjson.exitCode)
        assertEquals(0, jsonAndNdjson.sessionInvocations)
        assertEquals(
            ToolkitErrorCode.INVALID_PARAMS.name,
            Json.parseToJsonElement(jsonAndNdjson.stdout.joinToString("\n")).jsonObject["code"]?.jsonPrimitive?.content
        )

        val attachAndStandalone = runCli(client, "--json", "--attach", "--standalone", "system", "status")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, attachAndStandalone.exitCode)
        assertEquals(0, attachAndStandalone.sessionInvocations)

        val zeroTimeout = runCli(client, "--json", "--timeout", "0", "system", "status")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, zeroTimeout.exitCode)
        assertEquals(0, zeroTimeout.sessionInvocations)

        val negativeTimeout = runCli(client, "--json", "--timeout", "-5", "system", "status")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, negativeTimeout.exitCode)
        assertEquals(0, negativeTimeout.sessionInvocations)

        val badContext = runCli(client, "--json", "cap", "list", "--context", "foo")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, badContext.exitCode)
        assertEquals(0, badContext.sessionInvocations)

        val badListAdd = runCli(client, "--json", "config", "file-access", "add", "/dir", "--list", "white-list")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, badListAdd.exitCode)
        assertEquals(0, badListAdd.sessionInvocations)

        val badListRemove = runCli(client, "--json", "config", "file-access", "remove", "/dir", "--list", "black-list")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, badListRemove.exitCode)
        assertEquals(0, badListRemove.sessionInvocations)

        val enabledAndDisabled = runCli(client, "--json", "plugin", "list", "--enabled", "--disabled")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, enabledAndDisabled.exitCode)
        assertEquals(0, enabledAndDisabled.sessionInvocations)

        val badCompletions = runCli(client, "--json", "system", "completions", "tcsh")
        assertEquals(CliExitCodes.USAGE_OR_VALIDATION, badCompletions.exitCode)
        val compErr = Json.parseToJsonElement(badCompletions.stdout.joinToString("\n")).jsonObject
        assertEquals(ToolkitErrorCode.INVALID_PARAMS.name, compErr["code"]?.jsonPrimitive?.content)

        // Additional strict conflicting flags and enum/numeric validations
        val extraInvalidCommands = listOf(
            arrayOf("--json", "--quiet", "system", "status"),
            arrayOf("--ndjson", "--quiet", "system", "status"),
            arrayOf("--json", "config", "reset", "jobs.maxConcurrentJobs", "--all"),
            arrayOf("--json", "config", "scratch-disks", "add", "/tmp/scratch", "--priority", "0"),
            arrayOf("--json", "dev", "verify", "/tmp/a.jar", "--public-key", "   "),
            arrayOf("--json", "flow", "concurrency", "MyFlow"),
            arrayOf("--json", "job", "list", "--status", "runnng"),
            arrayOf("--json", "job", "list", "--type", "capabilty"),
            arrayOf("--json", "job", "logs", "j-1", "--level", "WARNNG"),
            arrayOf("--json", "job", "reorder", "j-1", "--to", "-1"),
            arrayOf("--json", "job", "clear", "j-1", "--all"),
            arrayOf("--json", "plugin", "reload", "org.wip.demo", "--all"),
            arrayOf("--json", "plugin", "settings", "set", "org.wip.demo", "k", "v", "--stdin"),
            arrayOf("--json", "repo", "list", "--type", "remot"),
            arrayOf("--json", "repo", "plugins", "--filter", "not_installed"),
            arrayOf("--json", "repo", "flows", "--filter", "invalid"),
            arrayOf("--json", "repo", "refresh", "https://example.test", "--all"),
            arrayOf("--json", "system", "logs", "--list", "--tail", "0")
        )
        for (args in extraInvalidCommands) {
            val res = runCli(client, *args)
            val label = args.joinToString(" ")
            assertEquals(CliExitCodes.USAGE_OR_VALIDATION, res.exitCode, "Expected USAGE_OR_VALIDATION for: $label")
            assertEquals(0, res.sessionInvocations, "Must reject before opening session for: $label")
            val errObj = Json.parseToJsonElement(res.stdout.joinToString("\n")).jsonObject
            assertEquals(ToolkitErrorCode.INVALID_PARAMS.name, errObj["code"]?.jsonPrimitive?.content, "Expected INVALID_PARAMS for: $label")
        }

        // On Windows, system install-cli with missing --bin-dir must return USAGE_OR_VALIDATION (INVALID_PARAMS)
        if (CliPathInstaller.detectOsFamily() == CliPathInstaller.OsFamily.WINDOWS) {
            val missingDirRes = runCli(client, "--json", "system", "install-cli", "--bin-dir", "Z:\\definitely_does_not_exist_ptk_dir")
            assertEquals(CliExitCodes.USAGE_OR_VALIDATION, missingDirRes.exitCode)
            val errObj = Json.parseToJsonElement(missingDirRes.stdout.joinToString("\n")).jsonObject
            assertEquals(ToolkitErrorCode.INVALID_PARAMS.name, errObj["code"]?.jsonPrimitive?.content)
        }
    }

    // ── P1-26: FlowExportCommand null/blank contentBase64 never writes 0-byte .zip ──

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun testFlowExportFailsCleanlyOnNullContentBase64AndWritesValidZipWhenPresent() {
        val client = mockk<ToolkitClient>(relaxed = true)
        coEvery { client.exportFlow("BrokenFlow", true, true) } returns FlowExportDto(
            flowName = "BrokenFlow",
            format = "zip",
            contentBase64 = null
        )
        coEvery { client.exportFlow("EmptyBase64Flow", true, true) } returns FlowExportDto(
            flowName = "EmptyBase64Flow",
            format = "zip",
            contentBase64 = Base64.encode(ByteArray(0))
        )
        coEvery { client.exportFlow("BlankJsonFlow", false, true) } returns FlowExportDto(
            flowName = "BlankJsonFlow",
            format = "json",
            jsonContent = "   "
        )
        coEvery { client.exportFlow("OkFlow", true, true) } returns FlowExportDto(
            flowName = "OkFlow",
            format = "zip",
            contentBase64 = Base64.encode(byteArrayOf(0x50, 0x4B, 0x05, 0x06))
        )

        val tempDir = Files.createTempDirectory("ptk_export_test_").toFile()
        try {
            val badOut = File(tempDir, "broken.zip")
            val badRes = runCli(client, "--json", "flow", "export", "BrokenFlow", "--out", badOut.absolutePath)
            assertEquals(CliExitCodes.GENERAL_ERROR, badRes.exitCode)
            assertFalse(badOut.exists(), "Failed ZIP export must never create a 0-byte .zip file")
            val errObj = Json.parseToJsonElement(badRes.stdout.joinToString("\n")).jsonObject
            assertEquals(ToolkitErrorCode.INTERNAL_ERROR.name, errObj["code"]?.jsonPrimitive?.content)

            val emptyZipOut = File(tempDir, "empty.zip")
            val emptyZipRes = runCli(client, "--json", "flow", "export", "EmptyBase64Flow", "--out", emptyZipOut.absolutePath)
            assertEquals(CliExitCodes.GENERAL_ERROR, emptyZipRes.exitCode)
            assertFalse(emptyZipOut.exists(), "Empty decoded ZIP payload must never write a 0-byte .zip file")

            val blankJsonOut = File(tempDir, "blank.json")
            val blankJsonRes = runCli(client, "--json", "flow", "export", "BlankJsonFlow", "--out", blankJsonOut.absolutePath)
            assertEquals(CliExitCodes.GENERAL_ERROR, blankJsonRes.exitCode)
            assertFalse(blankJsonOut.exists(), "Blank JSON payload must never create an empty .json file")

            val okOut = File(tempDir, "ok.zip")
            val okRes = runCli(client, "--ndjson", "flow", "export", "OkFlow", "--out", okOut.absolutePath)
            assertEquals(CliExitCodes.SUCCESS, okRes.exitCode)
            assertTrue(okOut.exists() && okOut.length() == 4L)
            assertEquals(1, okRes.stdout.size)
            assertEquals("OkFlow", Json.parseToJsonElement(okRes.stdout.single()).jsonObject["flow"]?.jsonPrimitive?.content)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ── P1-26: --ndjson output parity across all previously JSON-only subcommands ──

    @Test
    fun testNdjsonOutputParityAcrossMutatingAndUtilitySubcommands() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val defaults = CapabilityDefaultsDto(pkg = "org.wip.demo", maxConcurrency = 2)
        val flowSummary = FlowSummaryDto("MyFlow", "1.0.0", "desc", 2, 1, false, false, false, false)
        val jobDetail = sampleJob("j-nd", JobStatus.Queued)
        val pluginSummary = samplePlugin()
        val repoSummary = RepoSummaryDto("Official", "https://example.test/index.json", false)
        val settingResult = PluginSettingsMutationResultDto("org.wip.demo", "k", true, "Cleared")

        coEvery { client.getCapabilityDefaults("org.wip.demo", "echo") } returns defaults
        coEvery { client.setCapabilityDefaults("org.wip.demo", "echo", any()) } returns defaults
        coEvery { client.setGlobalCapabilityDefaults("org.wip.demo", any()) } returns defaults
        coEvery { client.clearCapabilityDefaults("org.wip.demo", "echo", null) } returns defaults
        coEvery { client.setCapabilityMaxConcurrency("org.wip.demo", "echo", 2) } returns defaults
        coEvery { client.restartFlow(any()) } returns jobDetail
        coEvery { client.createFlow("MyFlow", "1.0.0", null) } returns flowSummary
        coEvery { client.renameFlow("MyFlow", "MyFlow2") } returns flowSummary.copy(name = "MyFlow2")
        coEvery { client.updateFlowMetadata("MyFlow", "2.0.0", null) } returns flowSummary.copy(version = "2.0.0")
        coEvery { client.setFlowMaxConcurrency("MyFlow", 3) } returns flowSummary
        coEvery { client.healBrokenNodes("MyFlow") } returns 1
        coEvery { client.setFlowDefaults("MyFlow", any()) } returns emptyMap()
        coEvery { client.getJob("j-nd") } returns jobDetail.copy(result = "JOB_RES")
        coEvery { client.getJobReport("j-nd") } returns "REPORT_BODY"
        coEvery { client.cleanOrphanSandboxes() } returns 3
        coEvery { client.setPluginEnabled("org.wip.demo", true) } returns pluginSummary
        coEvery { client.setPluginEnabled("org.wip.demo", false) } returns pluginSummary.copy(isEnabled = false)
        coEvery { client.loadPlugin("org.wip.demo") } returns pluginSummary
        coEvery { client.unloadPlugin("org.wip.demo") } returns pluginSummary.copy(isLoaded = false)
        coEvery { client.reloadPlugin("org.wip.demo") } returns pluginSummary
        coEvery { client.reloadAllPlugins() } returns listOf(pluginSummary)
        coEvery { client.validatePlugin("org.wip.demo") } returns pluginSummary
        coEvery { client.setupPlugin("org.wip.demo", false) } returns jobDetail
        coEvery { client.setupPlugin("org.wip.noop", false) } returns null
        coEvery { client.rescanPlugins() } returns listOf(pluginSummary)
        coEvery { client.getPluginChangelog("org.wip.demo") } returns "# v1.0.0"
        coEvery { client.getPluginChangelog("org.wip.nochangelog") } returns null
        coEvery { client.addPluginFolder("/plugins") } returns listOf("/plugins")
        coEvery { client.removePluginFolder("/plugins") } returns emptyList()
        coEvery { client.clearPluginSetting("org.wip.demo", "k") } returns settingResult
        coEvery { client.addRepo("https://example.test/index.json") } returns repoSummary
        coEvery { client.installRemotePlugin("org.wip.demo", null, null) } returns jobDetail
        coEvery { client.getSystemStatus() } returns SystemStatusDto(
            appVersion = "5.0.0",
            ownerType = "DESKTOP",
            isPortable = false,
            guiAvailable = true,
            pid = 4321L,
            installedPluginsCount = 1,
            loadedPluginsCount = 1,
            flowsCount = 1,
            activeJobsCount = 0,
            queuedJobsCount = 0,
            pausedJobsCount = 0,
            reposCount = 1,
            usedMemoryBytes = 100L,
            maxMemoryBytes = 200L
        )
        coEvery { client.getPluginSettings("org.wip.demo", false) } returns PluginSettingsSnapshot(
            pkg = "org.wip.demo",
            entries = emptyList(),
            locks = emptyMap(),
            store = PluginSettingsStore(
                settings = mapOf(
                    "token" to JsonPrimitive("masked"),
                    "retries" to JsonPrimitive(3)
                )
            )
        )

        val tempOutDir = Files.createTempDirectory("ptk_ndjson_out_").toFile()
        try {
            val resultOutFile = File(tempOutDir, "res.txt").absolutePath
            val reportOutFile = File(tempOutDir, "rep.txt").absolutePath

            val commands = listOf(
                arrayOf("--ndjson", "cap", "defaults", "set", "org.wip.demo", "echo", "-p", "a=1"),
                arrayOf("--ndjson", "cap", "defaults", "set-global", "org.wip.demo", "-p", "a=1"),
                arrayOf("--ndjson", "cap", "defaults", "clear", "org.wip.demo", "echo"),
                arrayOf("--ndjson", "cap", "concurrency", "org.wip.demo", "echo"),
                arrayOf("--ndjson", "cap", "concurrency", "org.wip.demo", "echo", "2"),
                arrayOf("--ndjson", "flow", "restart", "MyFlow", "--async"),
                arrayOf("--ndjson", "flow", "create", "MyFlow"),
                arrayOf("--ndjson", "flow", "rename", "MyFlow", "MyFlow2"),
                arrayOf("--ndjson", "--yes", "flow", "delete", "MyFlow"),
                arrayOf("--ndjson", "flow", "meta", "MyFlow", "--version", "2.0.0"),
                arrayOf("--ndjson", "flow", "concurrency", "MyFlow", "3"),
                arrayOf("--ndjson", "flow", "heal", "MyFlow"),
                arrayOf("--ndjson", "flow", "migrate", "--plugin", "org.wip.demo"),
                arrayOf("--ndjson", "flow", "defaults", "set", "MyFlow", "-p", "x=1"),
                arrayOf("--ndjson", "flow", "defaults", "clear", "MyFlow"),
                arrayOf("--ndjson", "flow", "edit", "MyFlow"),
                arrayOf("--ndjson", "job", "result", "j-nd", "--out", resultOutFile),
                arrayOf("--ndjson", "job", "report", "j-nd"),
                arrayOf("--ndjson", "job", "report", "j-nd", "--out", reportOutFile),
                arrayOf("--ndjson", "job", "cancel", "j-nd"),
                arrayOf("--ndjson", "job", "pause", "j-nd"),
                arrayOf("--ndjson", "job", "resume", "j-nd"),
                arrayOf("--ndjson", "job", "reorder", "j-nd", "--to", "0"),
                arrayOf("--ndjson", "job", "clear", "--all"),
                arrayOf("--ndjson", "job", "clean-sandboxes"),
                arrayOf("--ndjson", "--yes", "plugin", "uninstall", "org.wip.demo"),
                arrayOf("--ndjson", "plugin", "enable", "org.wip.demo"),
                arrayOf("--ndjson", "plugin", "disable", "org.wip.demo"),
                arrayOf("--ndjson", "plugin", "load", "org.wip.demo"),
                arrayOf("--ndjson", "plugin", "unload", "org.wip.demo"),
                arrayOf("--ndjson", "plugin", "reload", "org.wip.demo"),
                arrayOf("--ndjson", "plugin", "reload", "--all"),
                arrayOf("--ndjson", "plugin", "validate", "org.wip.demo"),
                arrayOf("--ndjson", "plugin", "setup", "org.wip.demo", "--async"),
                arrayOf("--ndjson", "plugin", "setup", "org.wip.noop", "--async"),
                arrayOf("--ndjson", "plugin", "rescan"),
                arrayOf("--ndjson", "plugin", "changelog", "org.wip.demo"),
                arrayOf("--ndjson", "plugin", "changelog", "org.wip.nochangelog"),
                arrayOf("--ndjson", "plugin", "run-action", "org.wip.demo", "act"),
                arrayOf("--ndjson", "plugin", "folders", "add", "/plugins"),
                arrayOf("--ndjson", "plugin", "folders", "remove", "/plugins"),
                arrayOf("--ndjson", "plugin", "settings", "clear", "org.wip.demo", "k"),
                arrayOf("--ndjson", "plugin", "settings", "open-gui", "org.wip.demo"),
                arrayOf("--ndjson", "repo", "add", "https://example.test/index.json"),
                arrayOf("--ndjson", "repo", "remove", "https://example.test/index.json"),
                arrayOf("--ndjson", "repo", "refresh", "--all"),
                arrayOf("--ndjson", "repo", "override", "org.wip.demo", "https://example.test/index.json"),
                arrayOf("--ndjson", "repo", "install-plugin", "org.wip.demo", "--async"),
                arrayOf("--ndjson", "interactive", "launch", "org.wip.demo", "editor"),
                arrayOf("--ndjson", "gui", "status"),
                arrayOf("--ndjson", "gui", "focus"),
                arrayOf("--ndjson", "gui", "open", "jobs"),
                arrayOf("--ndjson", "plugin", "settings", "get", "org.wip.demo", "token")
            )

            for (args in commands) {
                val res = runCli(client, *args)
                val label = args.joinToString(" ")
                assertEquals(0, res.exitCode, "Command failed: $label")
                assertEquals(1, res.stdout.size, "Expected single NDJSON line on stdout for: $label")
                assertFalse(res.stdout.single().contains('\n'), "NDJSON output must be single-line for: $label")
                // Must parse as valid JSON
                Json.parseToJsonElement(res.stdout.single())
            }

            // Verify PluginSettingsGetCommand does NOT double-quote string values and preserves JSON types
            val strSettingRes = runCli(client, "--ndjson", "plugin", "settings", "get", "org.wip.demo", "token")
            val strSettingObj = Json.parseToJsonElement(strSettingRes.stdout.single()).jsonObject
            assertEquals("masked", strSettingObj["value"]?.jsonPrimitive?.content)

            val intSettingRes = runCli(client, "--ndjson", "plugin", "settings", "get", "org.wip.demo", "retries")
            val intSettingObj = Json.parseToJsonElement(intSettingRes.stdout.single()).jsonObject
            assertEquals(3, intSettingObj["value"]?.jsonPrimitive?.int)

            // Verify CapConcurrencyCommand read path emits structured JSON with maxConcurrency
            val capConcRes = runCli(client, "--json", "cap", "concurrency", "org.wip.demo", "echo")
            val capConcObj = Json.parseToJsonElement(capConcRes.stdout.joinToString("\n")).jsonObject
            assertEquals(2, capConcObj["maxConcurrency"]?.jsonPrimitive?.int)

            // Verify null changelog emits explicit JSON null
            val nullClRes = runCli(client, "--ndjson", "plugin", "changelog", "org.wip.nochangelog")
            val nullClObj = Json.parseToJsonElement(nullClRes.stdout.single()).jsonObject
            assertEquals(JsonNull, nullClObj["changelog"])
        } finally {
            tempOutDir.deleteRecursively()
        }
    }
}
