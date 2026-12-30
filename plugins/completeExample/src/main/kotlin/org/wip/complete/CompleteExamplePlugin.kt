package org.wip.complete

import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.flow.Flow
import org.wip.plugintoolkit.api.ErrorDetail
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.HttpMethod
import org.wip.plugintoolkit.api.HttpRequest
import org.wip.plugintoolkit.api.MultipartPart
import org.wip.plugintoolkit.api.OS
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginFileSystem
import org.wip.plugintoolkit.api.PluginLogger
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PluginSignal
import org.wip.plugintoolkit.api.ProgressReporter
import org.wip.plugintoolkit.api.ProgressData
import org.wip.plugintoolkit.api.PluginNetworkClient
import org.wip.plugintoolkit.api.RelativePath
import org.wip.plugintoolkit.api.watchProcess
import org.wip.plugintoolkit.api.ConditionOperator
import org.wip.plugintoolkit.api.sdui.BoardLayer
import org.wip.plugintoolkit.api.sdui.InteractiveUiProcessor
import org.wip.plugintoolkit.api.sdui.UiEvent
import org.wip.plugintoolkit.api.sdui.UiNodeTree
import org.wip.plugintoolkit.api.sdui.UiSessionContext
import org.wip.plugintoolkit.api.annotations.Capability
import org.wip.plugintoolkit.api.annotations.CapabilityContext
import org.wip.plugintoolkit.api.annotations.CapabilityInput
import org.wip.plugintoolkit.api.annotations.CapabilityOutput
import org.wip.plugintoolkit.api.annotations.CapabilityParam
import org.wip.plugintoolkit.api.annotations.CapabilityResult
import org.wip.plugintoolkit.api.annotations.InteractiveTool
import org.wip.plugintoolkit.api.annotations.DependsOn
import org.wip.plugintoolkit.api.annotations.DependsOnAll
import org.wip.plugintoolkit.api.annotations.DependsOnAny
import org.wip.plugintoolkit.api.annotations.ParameterGroup
import org.wip.plugintoolkit.api.annotations.PluginAction
import org.wip.plugintoolkit.api.annotations.PluginInfo
import org.wip.plugintoolkit.api.annotations.PluginLoad
import org.wip.plugintoolkit.api.annotations.PluginSetting
import org.wip.plugintoolkit.api.annotations.PluginSetup
import org.wip.plugintoolkit.api.annotations.PluginUpdate
import org.wip.plugintoolkit.api.annotations.PluginValidate
import org.wip.plugintoolkit.api.annotations.PluginLocks
import kotlinx.serialization.json.booleanOrNull
import org.wip.plugintoolkit.api.annotations.RequiresLock
import org.wip.plugintoolkit.api.annotations.RequiresSetting
import org.wip.plugintoolkit.api.annotations.ResumeState
import org.wip.plugintoolkit.api.annotations.ComplexObject as ComplexObjectAnnotation
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

enum class AIModelArchitecture {
    FAST_INFERENCE,
    HIGH_PRECISION,
    CUSTOM_CHECKPOINT
}

data class CompleteExampleSettings(
    @PluginSetting(
        description = "Public configuration value example",
        defaultValue = "default_api_key"
    ) val apiKey: String? = "default_api_key",

    @PluginSetting(
        description = "Secret token for secure operations",
        required = true,
        secret = true
    ) val secretToken: String? = "secret-12345",

    @PluginSetting(
        description = "Required user identifier",
        required = true
    ) val userId: String? = "user_demo",

    @PluginSetting(
        description = "Supported AI model architectures (multi-selection)",
        defaultValue = "[\"FAST_INFERENCE\", \"HIGH_PRECISION\"]"
    ) val enabledArchitectures: Set<AIModelArchitecture>? = setOf(AIModelArchitecture.FAST_INFERENCE)
)

@Serializable
data class ExampleProgressState(
    val currentStep: Int,
    val totalSteps: Int,
    val accumulatedValue: String
)

enum class RestrictedFeatureEnum {
    STANDARD,
    
    @RequiresLock(["feature_unlocked"])
    EXPERIMENTAL
}

@ComplexObjectAnnotation(
    id = "org.wip.complete.UserDataPacket",
    description = "A complex data packet containing user statistics and tags.",
    version = 1
)
@Serializable
data class UserDataPacket(
    val packetId: String,
    val score: Double,
    val tags: List<String>
)

@ComplexObjectAnnotation(
    id = "org.wip.complete.ColorPaletteResult",
    description = "Color palette processing result.",
    version = 1
)
@Serializable
data class ColorPaletteResult(
    @CapabilityResult(name = "primaryColor", description = "Primary RGB color", semanticTypes = ["color/rgb"]) val primaryColor: String,
    @CapabilityResult(name = "accentColor", description = "Accent RGB color", semanticTypes = ["color/rgb"]) val accentColor: String,
    @CapabilityResult(name = "packet", description = "Processed packet metadata") val packet: UserDataPacket
)

@Serializable
data class CustomDataResult(
    @CapabilityResult(name = "status", description = "Operation status code") val status: Int,
    @CapabilityResult(name = "message", description = "Summary text message") val message: String
)

@Serializable
data class PostProcessingOptions(
    @CapabilityParam(description = "Apply color grading filter", defaultValue = "false")
    val applyFilter: Boolean = false,

    @CapabilityParam(description = "Filter intensity level", defaultValue = "0.8", isAdvanced = true)
    @DependsOn(param = "applyFilter", value = "true")
    val filterIntensity: Double = 0.8
)

@Serializable
data class ModelInferenceOptions(
    @CapabilityParam(description = "Temperature for sampling", defaultValue = "0.7")
    val temperature: Double = 0.7,

    @CapabilityParam(description = "Maximum output tokens", defaultValue = "1024", isAdvanced = true)
    val maxTokens: Int = 1024,

    @ParameterGroup(prefix = "post_")
    val postProcessing: PostProcessingOptions = PostProcessingOptions()
)

enum class FeatureMode {
    @RequiresSetting(["apiKey"])
    ONLINE,

    @RequiresSetting(["secretToken"])
    SECURE,

    @RequiresLock(["feature_unlocked"])
    EXPERIMENTAL,
    LOCAL
}

@PluginInfo(
    id = "org.wip.complete",
    name = "Complete Example Plugin",
    version = "2.2.0",
    description = "Complete showcase of plugin API features including settings, validation, signals, storage, file system, lifecycle hooks, flow contexts, and server-driven interactive SDUI.",
    supportedOs = [OS.WINDOWS, OS.LINUX, OS.MACOS]
)
class CompleteExamplePlugin(val settings: CompleteExampleSettings) : InteractiveUiProcessor {

    @PluginLoad
    fun onLoad(logger: PluginLogger): Result<Unit> {
        logger.info("Executing PluginLoad lifecycle hook for CompleteExamplePlugin...")
        return Result.success(Unit)
    }

    @PluginSetup
    fun onSetup(logger: PluginLogger, fileSystem: PluginFileSystem): Result<Unit> {
        logger.info("Executing PluginSetup lifecycle hook for CompleteExamplePlugin...")
        return Result.success(Unit)
    }

    @PluginValidate
    fun validate(logger: PluginLogger, pluginContext: PluginContext): Result<Unit> {
        logger.info("Executing PluginValidate lifecycle hook for CompleteExamplePlugin settings...")
        if (settings.secretToken.isNullOrBlank()) {
            return Result.failure(IllegalArgumentException("secretToken must not be blank"))
        }
        return Result.success(Unit)
    }

    @PluginUpdate
    fun onUpdate(logger: PluginLogger, context: PluginContext): Result<Unit> {
        logger.info("Executing PluginUpdate lifecycle hook for CompleteExamplePlugin...")
        return Result.success(Unit)
    }

    @PluginAction(
        name = "Reset Plugin State",
        description = "Clears cached plugin data and resets counters.",
        showToast = true,
        toastMessage = "CompleteExample: State reset complete!"
    )
    suspend fun resetState(logger: PluginLogger) {
        logger.info("Resetting complete example plugin state...")
        delay(100)
        logger.info("State reset complete.")
    }

    @PluginAction(name = "Execute Health Diagnostic", description = "Runs diagnostic tasks reporting rich progress and secondary progress.")
    suspend fun runDiagnostic(logger: PluginLogger, progress: ProgressReporter) {
        logger.info("Starting complete example health diagnostic...")
        progress.report(ProgressData.percentage(0.2f, "Checking system health - 120 items/s"))
        progress.reportSecondary(ProgressData.indeterminate("Validating secondary subsystems"))
        delay(50)
        progress.report(ProgressData.ratio(12.3, 14.5, "MB", "Verifying cache integrity"))
        progress.reportSecondary(ProgressData.percentage(1.0f, "Subsystems OK"))
        delay(50)
        progress.clearSecondary()
        progress.report(1.0f, "Diagnostic completed successfully")
        logger.info("Health diagnostic complete.")
    }

    @Capability(
        name = "capabilityWithNetworkAndProgress",
        description = "Showcase of network client usage, throughput tracking, primary/secondary progress reporting, and retry backoff."
    )
    suspend fun capabilityWithNetworkAndProgress(
        @CapabilityParam(description = "Total data to process in MB", defaultValue = "10.0") dataMb: Double,
        context: PluginContext,
        networkClient: PluginNetworkClient
    ): ExecutionResult {
        context.logger.info("Starting capabilityWithNetworkAndProgress for $dataMb MB...")
        context.progress.report(ProgressData.ratio(0.0, dataMb, "MB", "Starting data transfer"))

        // Simulate network throughput and secondary progress for rate limit / backoff
        context.progress.reportSecondary(ProgressData.percentage(0.5f, "Simulating rate limit backoff: 500ms remaining"))
        delay(50)
        context.progress.clearSecondary()

        val bytesToRecord = (dataMb * 1024 * 1024).toLong()
        context.recordNetworkUsage(bytesRead = bytesToRecord, bytesWritten = 1024L, throughputBytesPerSec = 5_000_000L)
        context.progress.report(ProgressData.ratio(dataMb, dataMb, "MB", "Transfer complete"))
        return ExecutionResult.Success(PluginResponse(result = JsonPrimitive("Processed $dataMb MB successfully")))
    }

    @Capability(
        name = "capabilityWithPauseResume",
        description = "Showcase of a long-running, pausable capability with state persistence and cancellation checks.",
        supportsPause = true,
        maxConcurrentExecutions = 2
    )
    suspend fun capabilityWithPauseResume(
        @CapabilityParam(description = "Number of iteration steps", defaultValue = "5") totalSteps: Int,
        @CapabilityParam(description = "Delay per step in milliseconds", defaultValue = "200") stepDelayMs: Long,
        @ResumeState resumeState: JsonElement?,
        context: PluginContext
    ): ExecutionResult {
        val state = resumeState?.let {
            try {
                Json.decodeFromJsonElement(ExampleProgressState.serializer(), it)
            } catch (e: Exception) {
                null
            }
        }

        var currentStep = state?.currentStep ?: 0
        var accumulatedValue = state?.accumulatedValue ?: ""
        var isPaused = false

        context.onSignal { signal ->
            if (signal == PluginSignal.PAUSE) {
                isPaused = true
            }
        }

        while (currentStep < totalSteps) {
            if (isPaused) {
                context.logger.info("Capability paused at step $currentStep")
                val pausedState = ExampleProgressState(currentStep, totalSteps, accumulatedValue)
                return ExecutionResult.Paused(Json.encodeToJsonElement(ExampleProgressState.serializer(), pausedState))
            }
            accumulatedValue += " step_$currentStep"
            currentStep++
            context.progress.report(currentStep.toFloat() / totalSteps)
            delay(stepDelayMs)
        }

        return ExecutionResult.Success(PluginResponse(result = Json.encodeToJsonElement(accumulatedValue.trim())))
    }

    @Capability(
        name = "capabilityWithFileAccess",
        description = "Showcase of sandboxed host file system access reading from input and writing to output paths."
    )
    suspend fun capabilityWithFileAccess(
        @CapabilityInput(description = "Source text file path", semanticTypes = ["file/text"]) inputPath: String,
        @CapabilityOutput(
            description = "Destination report file path",
            autogeneratedPattern = "{inputPath}/../../output_report.txt",
            isDestructive = true,
            semanticTypes = ["file/text"]
        ) outputPath: String,
        context: PluginContext
    ): CustomDataResult {
        val content = if (context.hostFileSystem.exists(inputPath)) {
            context.hostFileSystem.readTextFile(inputPath) ?: "No content"
        } else {
            "No content"
        }
        val writeResult = context.hostFileSystem.writeTextFile(
            outputPath,
            "Processed Content:\n" + content.uppercase()
        )
        if (writeResult.isFailure) {
            val reason = writeResult.exceptionOrNull()?.message ?: "unknown error"
            return CustomDataResult(500, "Failed to process $inputPath -> $outputPath: $reason")
        }
        return CustomDataResult(200, "Successfully processed $inputPath -> $outputPath")
    }

    @Capability(
        name = "capabilityWithFileDefaults",
        description = "Showcase of handling file inputs and outputs with default values and autogenerated patterns."
    )
    fun capabilityWithFileDefaults(
        @CapabilityInput(
            description = "Input configuration file path",
            defaultValue = "config/default_input.txt",
            semanticTypes = ["file/text"]
        ) inputPath: String? = "config/default_input.txt",
        @CapabilityOutput(
            description = "Output log file path",
            autogeneratedPattern = "{inputPath}/../../output_default.txt",
            defaultValue = "output/default_output.txt",
            isDestructive = false,
            semanticTypes = ["file/text"]
        ) outputPath: String? = "output/default_output.txt"
    ): String {
        val effectiveInput = inputPath ?: "config/default_input.txt"
        val effectiveOutput = outputPath ?: "output/default_output.txt"
        return "Processed file defaults: input='$effectiveInput', output='$effectiveOutput'"
    }

    @Capability(
        name = "capabilityWithDataStorage",
        description = "Showcase of key-value persistence using PluginStorage."
    )
    suspend fun capabilityWithDataStorage(
        @CapabilityParam(description = "Storage key name") key: String,
        @CapabilityParam(description = "Value to store") value: String,
        context: PluginContext
    ): String {
        context.storage.put(key, JsonPrimitive(value))
        val retrieved = context.storage.get(key)?.jsonPrimitive?.content ?: "null"
        return "Stored and retrieved key '$key': $retrieved"
    }

    @Capability(
        name = "capabilityWithFlowContext",
        description = "Showcase of capability context scoped exclusively for visual flows.",
        context = CapabilityContext.FLOW_ONLY,
        requiresSettings = ["userId"]
    )
    fun capabilityWithFlowContext(
        @CapabilityParam(description = "Execution mode selection") mode: FeatureMode,
        @CapabilityParam(description = "Allowed model architectures (multi-select collection)") architectures: Collection<AIModelArchitecture> = listOf(AIModelArchitecture.FAST_INFERENCE),
        @CapabilityParam(description = "Configuration data map") config: Map<String, String> = emptyMap()
    ): String {
        return "Flow execution mode: ${mode.name}, architectures: ${architectures.joinToString { it.name }}, userId: ${settings.userId}, config entries: ${config.size}"
    }

    @Capability(
        name = "capabilityWithComplexObjectsAndSemanticTypes",
        description = "Showcase of processing complex objects and semantic types."
    )
    @CapabilityResult(
        name = "paletteResult",
        description = "Generated color palette with updated user packet",
        semanticTypes = ["color/rgb", "application/json"]
    )
    fun capabilityWithComplexObjectsAndSemanticTypes(
        @CapabilityParam(description = "Input user data packet") packet: UserDataPacket,
        @CapabilityParam(
            description = "Base RGB color string",
            defaultValue = "rgb(120, 50, 200)",
            semanticTypes = ["color/rgb"]
        ) baseColor: String
    ): ColorPaletteResult {
        return ColorPaletteResult(
            primaryColor = baseColor,
            accentColor = "rgb(255, 255, 255)",
            packet = packet.copy(score = packet.score + 10.0)
        )
    }

    @PluginLocks
    suspend fun checkLocks(context: PluginContext): Map<String, Boolean> {
        val isUnlocked = context.storage.get("feature_unlocked")?.let {
            (it as? JsonPrimitive)?.booleanOrNull
        } ?: false
        return mapOf("feature_unlocked" to isUnlocked)
    }

    @PluginAction(
        name = "Toggle Feature Lock",
        description = "Writes a boolean flag to storage to lock or unlock restricted plugin features.",
        showToast = true
    )
    suspend fun toggleFeatureLock(
        @CapabilityParam(description = "True to unlock features, false to lock") unlocked: Boolean,
        context: PluginContext
    ) {
        context.logger.info("Setting feature lock state in storage: unlocked=$unlocked")
        context.storage.put("feature_unlocked", JsonPrimitive(unlocked))
        context.showToast("Feature lock state changed: unlocked=$unlocked")
    }

    @PluginAction(
        name = "Update Api Key Setting",
        description = "Showcase updating plugin settings dynamically via PluginContext."
    )
    suspend fun updateApiKeySetting(
        @CapabilityParam(description = "New API key value") newApiKey: String,
        context: PluginContext
    ) {
        context.logger.info("Updating apiKey setting dynamically: $newApiKey")
        context.updateSetting("apiKey", newApiKey)
    }

    @Capability(
        name = "capabilityWithLockRequirement",
        description = "Showcase of a capability restricted by a dynamic lock flag stored in plugin storage."
    )
    @RequiresLock(["feature_unlocked"])
    suspend fun capabilityWithLockRequirement(
        @CapabilityParam(description = "Select a feature to run") feature: RestrictedFeatureEnum?,
        context: PluginContext
    ): String {
        val storageValue = context.storage.get("feature_unlocked")
        val isUnlocked = (storageValue as? JsonPrimitive)?.booleanOrNull
        return "Feature is unlocked and operational! storageValue=$storageValue, isUnlocked=$isUnlocked, feature=$feature"
    }

    @Capability(
        name = "capabilityWithErrorDetail",
        description = "Showcase of structured, serializable error reporting using ErrorDetail."
    )
    fun capabilityWithErrorDetail(
        @CapabilityParam(description = "Whether to trigger an error", defaultValue = "true") triggerError: Boolean
    ): ExecutionResult {
        return if (triggerError) {
            ExecutionResult.Error(
                error = ErrorDetail(
                    message = "Simulated domain error with structured diagnostic details",
                    exceptionType = "DomainValidationException",
                    details = mapOf("errorCode" to "ERR_DEMO_001", "suggestion" to "Check configuration parameters")
                )
            )
        } else {
            ExecutionResult.Success(PluginResponse(result = JsonPrimitive("Operation completed successfully")))
        }
    }

    @Capability(
        name = "capabilityWithProcessWatcher",
        description = "Showcase of external process monitoring using PluginContext.watchProcess with a safe non-shell helper."
    )
    fun capabilityWithProcessWatcher(
        @CapabilityParam(description = "External message argument passed directly to the helper without a shell", defaultValue = "echo-test") message: String,
        context: PluginContext
    ): String {
        val command = buildSafeSubprocessCommand(message)
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()

        val outputBuffer = StringBuilder()
        val drainThread = Thread(
            {
                runCatching {
                    process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            if (outputBuffer.isNotEmpty()) outputBuffer.append('\n')
                            outputBuffer.append(line)
                        }
                    }
                }
            },
            "complete-example-process-drain"
        ).apply {
            isDaemon = true
            start()
        }

        val watcher = context.watchProcess(process)
        try {
            val initialAlive = watcher.isAlive
            val mem = watcher.getCurrentMemoryBytes()
            val peak = watcher.getPeakMemoryBytes()
            val finished = process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                context.logger.warn("Process PID ${watcher.pid} timed out after ${PROCESS_TIMEOUT_SECONDS}s and was terminated")
            }
            drainThread.join(DRAIN_TIMEOUT_MS)
            val output = outputBuffer.toString().trim()
            return "Watched process PID ${watcher.pid}: initialAlive=$initialAlive, mem=${mem}B, peak=${peak}B, output=$output"
        } finally {
            watcher.close()
        }
    }

    private fun buildSafeSubprocessCommand(message: String): List<String> {
        val isWindows = System.getProperty("os.name", "").lowercase().contains("win")
        val javaBinaryName = if (isWindows) "java.exe" else "java"
        val javaHomeBinary = System.getProperty("java.home")
            ?.takeIf { it.isNotBlank() }
            ?.let { Paths.get(it, "bin", javaBinaryName) }
        val javaExecutable = when {
            javaHomeBinary != null && Files.isRegularFile(javaHomeBinary) -> javaHomeBinary.toString()
            else -> ProcessHandle.current().info().command().orElse(javaBinaryName)
        }
        val helperClasspath = SafeEchoHelper::class.java.protectionDomain?.codeSource?.location
            ?.let { location -> runCatching { Paths.get(location.toURI()).toString() }.getOrNull() }
        return if (!helperClasspath.isNullOrBlank()) {
            listOf(javaExecutable, "-cp", helperClasspath, SafeEchoHelper::class.java.name, message)
        } else {
            listOf(javaExecutable, "-version")
        }
    }

    @Capability(
        name = "capabilityWithCombinedConditions",
        description = "Showcase of combined conditional parameter rules using @DependsOnAny (OR) and @DependsOnAll (AND)."
    )
    fun capabilityWithCombinedConditions(
        @CapabilityParam(description = "Enable local cache lookup", defaultValue = "false")
        useLocalCache: Boolean = false,

        @CapabilityParam(description = "Enable remote mirror fallback", defaultValue = "false")
        useRemoteMirror: Boolean = false,

        @CapabilityParam(description = "Retry count when any source is active", defaultValue = "2")
        @DependsOnAny(
            conditions = [
                DependsOn(param = "useLocalCache", value = "true"),
                DependsOn(param = "useRemoteMirror", value = "true")
            ]
        )
        retryCount: Int? = 2,

        @CapabilityParam(description = "Reconciliation mode when both sources are active", defaultValue = "PREFER_LOCAL")
        @DependsOnAll(
            conditions = [
                DependsOn(param = "useLocalCache", value = "true"),
                DependsOn(param = "useRemoteMirror", value = "true")
            ]
        )
        reconciliationMode: String? = "PREFER_LOCAL"
    ): String {
        return "localCache=$useLocalCache, remoteMirror=$useRemoteMirror, retryCount=$retryCount, reconciliationMode=$reconciliationMode"
    }

    @Capability(
        name = "capabilityWithScopedFileSystems",
        description = "Showcase of bundled resource extraction, plugin cache storage, and temporary execution sandbox file systems."
    )
    suspend fun capabilityWithScopedFileSystems(
        @CapabilityParam(description = "Sample payload written into cache and execution sandboxes", defaultValue = "hello-scoped-fs")
        payload: String = "hello-scoped-fs",
        context: PluginContext
    ): CustomDataResult {
        val templateTarget = RelativePath.from(EXTRACTED_TEMPLATE_TARGET).getOrThrow()
        val extractResult = context.fileSystem.extractResource(BUNDLED_TEMPLATE_RESOURCE, templateTarget)
        if (extractResult.isFailure) {
            val reason = extractResult.exceptionOrNull()?.message ?: "extractResource failed"
            return CustomDataResult(500, "Failed to extract resource: $reason")
        }
        val extractedText = context.fileSystem.readTextFile(templateTarget).orEmpty().trim()

        val cacheTarget = RelativePath.from(CACHE_SNAPSHOT_PATH).getOrThrow()
        val cacheWrite = context.cacheFileSystem.writeTextFile(cacheTarget, "cached:$payload")
        if (cacheWrite.isFailure) {
            val reason = cacheWrite.exceptionOrNull()?.message ?: "cache write failed"
            return CustomDataResult(500, "Failed to write cache snapshot: $reason")
        }
        val cachedText = context.cacheFileSystem.readTextFile(cacheTarget).orEmpty()

        val execTarget = RelativePath.from(EXECUTION_SCRATCH_PATH).getOrThrow()
        val execWrite = context.executionFileSystem.writeTextFile(execTarget, "scratch:$payload")
        if (execWrite.isFailure) {
            val reason = execWrite.exceptionOrNull()?.message ?: "execution sandbox write failed"
            return CustomDataResult(500, "Failed to write execution scratch file: $reason")
        }
        val execText = context.executionFileSystem.readTextFile(execTarget).orEmpty()

        return CustomDataResult(
            status = 200,
            message = "extracted=${extractedText.isNotEmpty()}, cache='$cachedText', exec='$execText'"
        )
    }

    @Capability(
        name = "capabilityWithMultipartUpload",
        description = "Showcase of structured HTTP multipart/form-data upload using MultipartPart and PluginNetworkClient.request."
    )
    suspend fun capabilityWithMultipartUpload(
        @CapabilityParam(description = "Upload target endpoint URL", defaultValue = "https://example.org/upload")
        endpointUrl: String = "https://example.org/upload",
        @CapabilityParam(description = "Text payload for the uploaded attachment part", defaultValue = "multipart-demo-content")
        fileContent: String = "multipart-demo-content",
        context: PluginContext
    ): ExecutionResult {
        val parts = listOf(
            MultipartPart(
                name = "metadata",
                data = """{"source":"completeExample"}""".encodeToByteArray(),
                contentType = "application/json"
            ),
            MultipartPart(
                name = "attachment",
                data = fileContent.encodeToByteArray(),
                filename = "sample.txt",
                contentType = "text/plain"
            )
        )
        val response = context.networkClient.request(
            HttpRequest(
                url = endpointUrl,
                method = HttpMethod.POST,
                headers = mapOf("Accept" to "application/json"),
                multipartParts = parts
            )
        )
        context.recordNetworkUsage(
            bytesRead = response.body.size.toLong(),
            bytesWritten = parts.sumOf { it.data.size.toLong() }
        )
        return if (response.isSuccess) {
            ExecutionResult.Success(
                PluginResponse(
                    result = JsonPrimitive("Uploaded ${parts.size} multipart part(s) (HTTP ${response.statusCode})"),
                    metadata = mapOf(
                        "partCount" to parts.size.toString(),
                        "statusCode" to response.statusCode.toString()
                    )
                )
            )
        } else {
            ExecutionResult.Error(
                ErrorDetail(
                    message = response.errorMessage ?: "Multipart upload failed with HTTP ${response.statusCode}",
                    exceptionType = "HttpUploadException"
                )
            )
        }
    }

    @Capability(
        name = "capabilityWithDynamicAndAdvancedParams",
        description = "Showcase of dynamic parameters that depend on other parameters/settings, along with advanced parameters."
    )
    fun capabilityWithDynamicAndAdvancedParams(
        @CapabilityParam(
            description = "Selected model architecture",
            defaultValue = "FAST_INFERENCE"
        ) modelArchitecture: AIModelArchitecture = AIModelArchitecture.FAST_INFERENCE,

        @CapabilityParam(
            description = "Custom model weights checkpoint file path",
            defaultValue = "models/custom.bin"
        )
        @DependsOn(param = "modelArchitecture", value = "CUSTOM_CHECKPOINT")
        customWeightsPath: String? = null,

        @CapabilityParam(
            description = "Inference batch size",
            defaultValue = "16",
            isAdvanced = true
        )
        batchSize: Int = 16,

        @CapabilityParam(
            description = "Quantization bits for precision tuning",
            defaultValue = "8",
            isAdvanced = true
        )
        @DependsOn(param = "modelArchitecture", operator = ConditionOperator.NOT_EQUALS, value = "FAST_INFERENCE")
        quantizationBits: Int? = 8,

        @CapabilityParam(
            description = "API Endpoint override when using remote API key setting",
            isAdvanced = true
        )
        @DependsOn(setting = "apiKey", operator = ConditionOperator.IS_NOT_BLANK)
        remoteEndpoint: String? = null,

        @CapabilityOutput(
            description = "Debug telemetry logs output",
            isAdvanced = true,
            semanticTypes = ["file/text"]
        )
        debugLogPath: String? = null
    ): String {
        return "Model: $modelArchitecture, customWeights: $customWeightsPath, batchSize: $batchSize, " +
                "quantization: $quantizationBits, remoteEndpoint: $remoteEndpoint, debugLog: $debugLogPath"
    }

    @Capability(
        name = "capabilityWithParameterGroup",
        description = "Showcase of grouped and nested parameters using @ParameterGroup unpacked into the manifest."
    )
    fun capabilityWithParameterGroup(
        @CapabilityParam(
            description = "Selected inference engine",
            defaultValue = "LOCAL_LLM"
        )
        engine: String = "LOCAL_LLM",

        @ParameterGroup(prefix = "llm_")
        @DependsOn(param = "engine", value = "LOCAL_LLM")
        inferenceOptions: ModelInferenceOptions = ModelInferenceOptions()
    ): String {
        return "Engine: $engine, Temp: ${inferenceOptions.temperature}, MaxTokens: ${inferenceOptions.maxTokens}, " +
                "Filter: ${inferenceOptions.postProcessing.applyFilter}, Intensity: ${inferenceOptions.postProcessing.filterIntensity}"
    }

    @InteractiveTool(
        name = "interactiveBoardCompositor",
        description = "Interactive spatial compositor demo: renders a storyboard image layer, supports inline-editable text, callouts, stamps, vector annotations, and live export capability execution."
    )
    fun interactiveBoardCompositor(): String {
        return "Interactive Spatial Board Compositor active"
    }

    @InteractiveTool(
        name = "interactiveChapterPublisher",
        description = "Non-board complex SDUI workspace: reconciles local & remote chapters, reads live settings/locks, and runs pauseable batch push/pull capabilities."
    )
    fun interactiveChapterPublisher(): String {
        return "Interactive Chapter Publisher active"
    }

    @Capability(
        name = "renderCompositedPage",
        description = "Flattens board layers onto the storyboard page image and exports a composited PNG + metadata summary."
    )
    suspend fun renderCompositedPage(
        @CapabilityParam(description = "Title of the board", defaultValue = "Chapter 42 — Page 01")
        boardTitle: String = "Chapter 42 — Page 01",
        @CapabilityParam(description = "Serialized list of BoardLayer entries", defaultValue = "[]")
        layersJson: String = "[]",
        context: PluginContext
    ): ExecutionResult {
        context.logger.info("Rendering composited page '$boardTitle'...")
        context.progress.report(ProgressData.percentage(0.15f, "Decoding spatial layers..."))
        val layers = runCatching {
            CompleteExampleCatalogStore.json.decodeFromString<List<BoardLayer>>(layersJson)
        }.getOrDefault(emptyList())

        delay(40)
        context.progress.report(ProgressData.percentage(0.55f, "Compositing ${layers.size} layer(s) onto page artboard..."))
        context.progress.reportSecondary(ProgressData.percentage(0.5f, "Encoding PNG raster output"))

        val exportPath = CompleteExampleSampleAssets.exportCompositedPage(
            context = context,
            boardTitle = boardTitle,
            layers = layers
        )

        delay(40)
        context.progress.clearSecondary()
        context.progress.report(ProgressData.percentage(1.0f, "Exported composited page to $exportPath"))
        return ExecutionResult.Success(
            PluginResponse(
                result = JsonPrimitive("Composited ${layers.size} layers into $exportPath"),
                metadata = mapOf(
                    "outputImagePath" to exportPath,
                    "layerCount" to layers.size.toString()
                )
            )
        )
    }

    @Capability(
        name = "queryChapterCatalog",
        description = "Loads local & remote chapter catalogs from storage and reconciles sync status."
    )
    suspend fun queryChapterCatalog(
        @CapabilityParam(description = "Target publishing environment (STAGING or PRODUCTION)", defaultValue = "STAGING")
        environment: String = "STAGING",
        context: PluginContext
    ): ExecutionResult {
        context.logger.info("Querying chapter catalog for environment=$environment")
        context.progress.report(ProgressData.percentage(0.3f, "Loading local and remote chapter catalogs..."))
        val local = CompleteExampleCatalogStore.loadLocalCatalog(context.storage)
        val remote = CompleteExampleCatalogStore.loadRemoteCatalog(context.storage)
        val reconciled = CompleteExampleCatalogStore.reconcile(local, remote)
        val chaptersJson = CompleteExampleCatalogStore.json.encodeToString(reconciled)
        context.progress.report(ProgressData.percentage(1.0f, "Loaded ${reconciled.size} chapters ($environment)"))
        return ExecutionResult.Success(
            PluginResponse(
                result = JsonPrimitive("Loaded ${reconciled.size} chapters for $environment"),
                metadata = mapOf(
                    "chaptersJson" to chaptersJson,
                    "environment" to environment
                )
            )
        )
    }

    @Capability(
        name = "publishChapterBatch",
        description = "Uploads selected chapters to the remote catalog with live per-chapter progress and pause/resume support.",
        supportsPause = true,
        maxConcurrentExecutions = 2
    )
    suspend fun publishChapterBatch(
        @CapabilityParam(description = "JSON array of chapter IDs to push", defaultValue = "[]")
        chapterIdsJson: String = "[]",
        @CapabilityParam(description = "Target environment (STAGING or PRODUCTION)", defaultValue = "STAGING")
        environment: String = "STAGING",
        @CapabilityParam(description = "Simulated delay per stage in ms", defaultValue = "60")
        simulatedStepDelayMs: Long = 60L,
        @ResumeState resumeState: JsonElement?,
        context: PluginContext
    ): ExecutionResult = runChapterBatchSync(
        isPush = true,
        chapterIdsJson = chapterIdsJson,
        environment = environment,
        simulatedStepDelayMs = simulatedStepDelayMs,
        resumeState = resumeState,
        context = context
    )

    @Capability(
        name = "pullRemoteChapters",
        description = "Downloads selected remote chapters into the local workspace with live progress and pause/resume support.",
        supportsPause = true,
        maxConcurrentExecutions = 2
    )
    suspend fun pullRemoteChapters(
        @CapabilityParam(description = "JSON array of chapter IDs to pull", defaultValue = "[]")
        chapterIdsJson: String = "[]",
        @CapabilityParam(description = "Source environment (STAGING or PRODUCTION)", defaultValue = "STAGING")
        environment: String = "STAGING",
        @CapabilityParam(description = "Simulated delay per stage in ms", defaultValue = "60")
        simulatedStepDelayMs: Long = 60L,
        @ResumeState resumeState: JsonElement?,
        context: PluginContext
    ): ExecutionResult = runChapterBatchSync(
        isPush = false,
        chapterIdsJson = chapterIdsJson,
        environment = environment,
        simulatedStepDelayMs = simulatedStepDelayMs,
        resumeState = resumeState,
        context = context
    )

    private suspend fun runChapterBatchSync(
        isPush: Boolean,
        chapterIdsJson: String,
        environment: String,
        simulatedStepDelayMs: Long,
        resumeState: JsonElement?,
        context: PluginContext
    ): ExecutionResult {
        val targetIds = runCatching {
            CompleteExampleCatalogStore.json.decodeFromString<List<String>>(chapterIdsJson)
        }.getOrDefault(emptyList())
        if (targetIds.isEmpty()) {
            return ExecutionResult.Error(
                ErrorDetail(message = "No chapter IDs specified for sync.", exceptionType = "EMPTY_SELECTION")
            )
        }

        val resumed = resumeState?.let { element ->
            runCatching {
                CompleteExampleCatalogStore.json.decodeFromJsonElement(ChapterBatchResumeState.serializer(), element)
            }.getOrNull()
        }
        var currentIndex = resumed?.nextIndex ?: 0
        val processedIds = (resumed?.processedIds ?: emptyList()).toMutableList()
        var pauseRequested = false

        context.onSignal { signal ->
            if (signal == PluginSignal.PAUSE) {
                pauseRequested = true
            }
        }

        val local = CompleteExampleCatalogStore.loadLocalCatalog(context.storage).toMutableList()
        val remote = CompleteExampleCatalogStore.loadRemoteCatalog(context.storage).toMutableList()
        val featureUnlocked = context.settings["feature_unlocked"]?.jsonPrimitive?.contentOrNull == "true"

        while (currentIndex < targetIds.size) {
            if (pauseRequested) {
                val checkpoint = ChapterBatchResumeState(currentIndex, processedIds.toList())
                context.logger.info("Batch sync paused at index $currentIndex/${targetIds.size}")
                return ExecutionResult.Paused(
                    CompleteExampleCatalogStore.json.encodeToJsonElement(ChapterBatchResumeState.serializer(), checkpoint)
                )
            }

            val chId = targetIds[currentIndex]
            val localItem = local.find { it.id == chId }
            val remoteItem = remote.find { it.id == chId }
            val label = if (isPush) "Pushing $chId -> $environment" else "Pulling $chId <- $environment"

            context.progress.report(
                ProgressData.percentage(
                    currentIndex.toFloat() / targetIds.size.toFloat(),
                    "$label (${currentIndex + 1}/${targetIds.size})"
                )
            )
            context.progress.reportSecondary(ProgressData.percentage(0.25f, "Validating manifest for $chId"))
            delay(simulatedStepDelayMs.coerceAtLeast(1L))

            if (isPush && (localItem?.requiresLock == true) && !featureUnlocked) {
                context.logger.warn("Blocked push of locked chapter $chId while feature_unlocked=false")
            } else if (isPush && localItem != null) {
                val synced = localItem.copy(
                    remoteRevision = localItem.localRevision,
                    status = ChapterSyncStatus.PUBLISHED
                )
                val lIdx = local.indexOfFirst { it.id == chId }
                if (lIdx >= 0) local[lIdx] = synced
                val rIdx = remote.indexOfFirst { it.id == chId }
                if (rIdx >= 0) remote[rIdx] = synced else remote.add(synced)
                processedIds.add(chId)
            } else if (!isPush && remoteItem != null) {
                val synced = remoteItem.copy(
                    localRevision = remoteItem.remoteRevision,
                    status = ChapterSyncStatus.PUBLISHED
                )
                val rIdx = remote.indexOfFirst { it.id == chId }
                if (rIdx >= 0) remote[rIdx] = synced
                val lIdx = local.indexOfFirst { it.id == chId }
                if (lIdx >= 0) local[lIdx] = synced else local.add(synced)
                processedIds.add(chId)
            }

            context.progress.reportSecondary(ProgressData.percentage(1.0f, "Synced $chId"))
            delay(simulatedStepDelayMs.coerceAtLeast(1L))
            currentIndex++
            context.progress.report(
                ProgressData.percentage(
                    currentIndex.toFloat() / targetIds.size.toFloat(),
                    "Completed $currentIndex/${targetIds.size} chapters"
                )
            )
        }

        context.progress.clearSecondary()
        CompleteExampleCatalogStore.saveLocalCatalog(context.storage, local)
        CompleteExampleCatalogStore.saveRemoteCatalog(context.storage, remote)
        val reconciledJson = CompleteExampleCatalogStore.json.encodeToString(
            CompleteExampleCatalogStore.reconcile(local, remote)
        )

        return ExecutionResult.Success(
            PluginResponse(
                result = JsonPrimitive("${if (isPush) "Published" else "Pulled"} ${processedIds.size} chapter(s) in $environment"),
                metadata = mapOf(
                    "chaptersJson" to reconciledJson,
                    "processedCount" to processedIds.size.toString()
                )
            )
        )
    }

    override fun openUiSession(
        context: UiSessionContext,
        events: Flow<UiEvent>
    ): Flow<UiNodeTree> = when (context.capabilityName) {
        "interactiveChapterPublisher" -> runChapterPublisherSession(context, events)
        else -> runBoardCompositorSession(context, events)
    }

    companion object {
        internal const val BUNDLED_TEMPLATE_RESOURCE = "templates/sample_config.txt"
        internal const val EXTRACTED_TEMPLATE_TARGET = "templates/extracted_config.txt"
        internal const val CACHE_SNAPSHOT_PATH = "snapshots/latest.txt"
        internal const val EXECUTION_SCRATCH_PATH = "work/scratch.txt"
        private const val PROCESS_TIMEOUT_SECONDS = 15L
        private const val DRAIN_TIMEOUT_MS = 2_000L
    }
}

@Serializable
private data class ChapterBatchResumeState(
    val nextIndex: Int,
    val processedIds: List<String>
)
