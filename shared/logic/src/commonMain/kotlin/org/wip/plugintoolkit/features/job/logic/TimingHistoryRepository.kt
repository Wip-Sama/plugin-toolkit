package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.atomicfu.atomic
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.DefaultSystemConfig
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.features.job.model.TimingHistoryDocument
import org.wip.plugintoolkit.features.job.model.TimingSample
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.logic.writeTextAtomically
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private sealed interface TimingLoadState {
    data class Loading(
        val pending: PersistentList<(TimingHistoryDocument) -> TimingHistoryDocument> = persistentListOf()
    ) : TimingLoadState

    data object Ready : TimingLoadState
}

/**
 * Persistent repository for historical capability and flow execution timing samples.
 *
 * Persists a versioned JSON document (`schemaVersion = 1`) at `<appDataDir>/jobs/timing_history.json`
 * using atomic file replacement ([writeTextAtomically]), a [Channel.CONFLATED] debounced writer,
 * a [Mutex], and monotonic `dirtyVersion`/`persistedVersion` counters.
 *
 * Honors `jobs.enableTimeEstimation`, `jobs.maxTimeEstimationSamplesPerTarget` (`10..500`), and
 * transient/safe-mode runtimes (`settingsPersistence.isTransient == true`). Unreadable or corrupt
 * history files are quarantined to `timing_history.corrupt.<epochMs>.bak` so execution continues cleanly.
 */
@OptIn(FlowPreview::class)
class TimingHistoryRepository(
    private val settingsRepository: SettingsRepository,
    private val settingsPersistence: SettingsPersistence = settingsRepository.persistence,
    private val systemConfig: SystemConfig = DefaultSystemConfig(),
    scope: CoroutineScope,
    private val saveDebounceMs: Long = DEFAULT_SAVE_DEBOUNCE_MS,
    private val clockEpochMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val onPersist: (suspend (TimingHistoryDocument) -> Unit)? = null
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val stateLock = Any()
    private val loadState = atomic<TimingLoadState>(TimingLoadState.Loading())
    private val initialLoadCompleted = CompletableDeferred<Boolean>()
    private val saveMutex = Mutex()
    private val dirtyVersion = atomic(0L)
    private val persistedVersion = atomic(0L)
    private val saveChannel = Channel<Long>(Channel.CONFLATED)

    private val _history = MutableStateFlow(TimingHistoryDocument())
    val history: StateFlow<TimingHistoryDocument> = _history.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    init {
        val lifecycleJob = scope.launch {
            var loadedCleanly = false
            try {
                // Ensure settings have finished loading before applying retention cap on disk load.
                if (!settingsRepository.isLoaded.value) {
                    settingsRepository.isLoaded.first { it }
                }
                val loaded = loadFromDisk()
                synchronized(stateLock) {
                    val state = loadState.value
                    var applied = loaded
                    var hadPending = false
                    if (state is TimingLoadState.Loading) {
                        for (mutation in state.pending) {
                            try {
                                applied = mutation(applied)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Logger.e(t) { "TimingHistoryRepository: Skipping failed pending replay mutation" }
                            }
                        }
                        hadPending = state.pending.isNotEmpty()
                        loadState.value = TimingLoadState.Ready
                    }
                    _history.value = applied
                    if (hadPending && applied != loaded) {
                        val version = dirtyVersion.incrementAndGet()
                        saveChannel.trySend(version)
                    }
                }
                loadedCleanly = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Logger.e(t) { "TimingHistoryRepository: Unexpected error during initial load" }
                synchronized(stateLock) {
                    val state = loadState.value
                    val hadPending = state is TimingLoadState.Loading && state.pending.isNotEmpty()
                    loadState.value = TimingLoadState.Ready
                    if (hadPending) {
                        val version = dirtyVersion.incrementAndGet()
                        saveChannel.trySend(version)
                    }
                }
                loadedCleanly = true
            } finally {
                _isLoaded.value = true
                initialLoadCompleted.complete(loadedCleanly)
            }

            if (saveDebounceMs > 0L) {
                saveChannel.receiveAsFlow()
                    .debounce(saveDebounceMs.milliseconds)
                    .collect {
                        persistIfDirty()
                    }
            } else {
                for (ignored in saveChannel) {
                    persistIfDirty()
                }
            }
        }
        lifecycleJob.invokeOnCompletion {
            if (!initialLoadCompleted.isCompleted) {
                initialLoadCompleted.complete(false)
            }
        }
    }

    /**
     * Suspends until the initial disk load (or transient initialization) has settled.
     */
    suspend fun awaitLoaded() {
        initialLoadCompleted.await()
    }

    /**
     * Returns recorded timing samples for a capability identified by [pluginId] and [capabilityName].
     */
    fun getCapabilitySamples(pluginId: String, capabilityName: String): List<TimingSample> =
        _history.value.capabilities[capabilityKey(pluginId, capabilityName)].orEmpty()

    /**
     * Returns recorded timing samples for a flow identified by [flowName].
     */
    fun getFlowSamples(flowName: String): List<TimingSample> =
        _history.value.flows[flowName].orEmpty()

    /**
     * Records a verified successful capability timing sample.
     * No-op when `jobs.enableTimeEstimation` is disabled.
     */
    fun recordCapabilitySample(
        pluginId: String,
        capabilityName: String,
        sample: TimingSample
    ) {
        val jobSettings = settingsRepository.settings.value.jobs
        if (!jobSettings.enableTimeEstimation) return
        if (pluginId.isBlank() || capabilityName.isBlank()) return

        val key = capabilityKey(pluginId, capabilityName)
        val sanitized = sanitizeSample(sample)
        val maxSamples = jobSettings.effectiveMaxTimeEstimationSamplesPerTarget()

        applyMutation { current ->
            val existing = current.capabilities[key].orEmpty()
            val updatedList = (existing + sanitized).takeLast(maxSamples)
            current.copy(capabilities = current.capabilities + (key to updatedList))
        }
    }

    /**
     * Records a verified successful flow timing sample.
     * No-op when `jobs.enableTimeEstimation` is disabled.
     */
    fun recordFlowSample(
        flowName: String,
        sample: TimingSample
    ) {
        val jobSettings = settingsRepository.settings.value.jobs
        if (!jobSettings.enableTimeEstimation) return
        if (flowName.isBlank()) return

        val sanitized = sanitizeSample(sample)
        val maxSamples = jobSettings.effectiveMaxTimeEstimationSamplesPerTarget()

        applyMutation { current ->
            val existing = current.flows[flowName].orEmpty()
            val updatedList = (existing + sanitized).takeLast(maxSamples)
            current.copy(flows = current.flows + (flowName to updatedList))
        }
    }

    /**
     * Immediately persists any pending debounced timing history updates to disk.
     * Intended for graceful shutdown hooks and short-lived headless CLI sessions.
     */
    suspend fun flush() {
        val loaded = initialLoadCompleted.await()
        if (!loaded && dirtyVersion.value <= persistedVersion.value) {
            return
        }
        persistIfDirty()
    }

    /**
     * Clears all recorded capability and flow timing samples and immediately persists the clean document.
     */
    suspend fun clearAll() {
        initialLoadCompleted.await()
        synchronized(stateLock) {
            val emptyDoc = TimingHistoryDocument()
            val state = loadState.value
            if (state is TimingLoadState.Loading) {
                loadState.value = TimingLoadState.Ready
            }
            _history.value = emptyDoc
            val version = dirtyVersion.incrementAndGet()
            saveChannel.trySend(version)
        }
        persistIfDirty()
        Logger.i { "TimingHistoryRepository: Cleared all timing history samples" }
    }

    private fun applyMutation(mutation: (TimingHistoryDocument) -> TimingHistoryDocument) {
        synchronized(stateLock) {
            val current = _history.value
            val next = mutation(current)
            val state = loadState.value
            if (state is TimingLoadState.Loading) {
                _history.value = next
                loadState.value = TimingLoadState.Loading(state.pending.adding(mutation))
                return
            }
            if (next == current) {
                return
            }
            _history.value = next
            val version = dirtyVersion.incrementAndGet()
            saveChannel.trySend(version)
        }
    }

    private suspend fun persistIfDirty() {
        if (settingsPersistence.isTransient) {
            synchronized(stateLock) {
                persistedVersion.value = dirtyVersion.value
            }
            return
        }
        try {
            saveMutex.withLock {
                while (true) {
                    val (targetVersion, snapshot) = synchronized(stateLock) {
                        dirtyVersion.value to _history.value
                    }
                    if (targetVersion <= persistedVersion.value) {
                        break
                    }
                    val customPersist = onPersist
                    if (customPersist != null) {
                        customPersist(snapshot)
                    } else {
                        withContext(Dispatchers.IO) {
                            val file = resolveHistoryFile()
                            val content = json.encodeToString(TimingHistoryDocument.serializer(), snapshot)
                            writeTextAtomically(file, content)
                        }
                    }
                    persistedVersion.value = targetVersion
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Logger.e(e) { "TimingHistoryRepository: Error persisting timing history; debounced auto-save remains active" }
        }
    }

    private suspend fun loadFromDisk(): TimingHistoryDocument = withContext(Dispatchers.IO) {
        if (settingsPersistence.isTransient) {
            Logger.i { "TimingHistoryRepository: Transient mode active, skipping disk read" }
            return@withContext TimingHistoryDocument()
        }

        val file = resolveHistoryFile()
        if (!file.exists()) {
            return@withContext TimingHistoryDocument()
        }

        return@withContext try {
            val content = Files.readString(file.toPath(), StandardCharsets.UTF_8)
            if (content.isBlank()) {
                TimingHistoryDocument()
            } else {
                val decoded = json.decodeFromString(TimingHistoryDocument.serializer(), content)
                if (decoded.schemaVersion < 1 || decoded.schemaVersion > TimingHistoryDocument.CURRENT_SCHEMA_VERSION) {
                    throw IllegalArgumentException(
                        "Unsupported timing history schemaVersion=${decoded.schemaVersion}"
                    )
                }
                val cap = settingsRepository.settings.value.jobs.effectiveMaxTimeEstimationSamplesPerTarget()
                decoded.copy(
                    schemaVersion = TimingHistoryDocument.CURRENT_SCHEMA_VERSION,
                    capabilities = decoded.capabilities.mapValues { (_, list) ->
                        list.map(::sanitizeSample).takeLast(cap)
                    },
                    flows = decoded.flows.mapValues { (_, list) ->
                        list.map(::sanitizeSample).takeLast(cap)
                    }
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            quarantineCorruptFile(file, t)
            TimingHistoryDocument()
        }
    }

    private fun quarantineCorruptFile(corruptFile: File, cause: Throwable) {
        val epochMs = clockEpochMs()
        val parent = corruptFile.parentFile
        val baseName = systemConfig.TIMING_HISTORY_FILE_NAME.removeSuffix(".json")
        val backupFile = File(parent, "$baseName.corrupt.$epochMs.bak")
        try {
            if (corruptFile.exists()) {
                try {
                    Files.move(
                        corruptFile.toPath(),
                        backupFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (_: Exception) {
                    Files.copy(
                        corruptFile.toPath(),
                        backupFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    Files.deleteIfExists(corruptFile.toPath())
                }
            }
            Logger.w(cause) {
                "TimingHistoryRepository: Quarantined corrupt timing history file to '${backupFile.name}' and started clean"
            }
        } catch (moveErr: Exception) {
            Logger.e(moveErr) {
                "TimingHistoryRepository: Failed to quarantine corrupt timing history file '${corruptFile.path}'"
            }
        }
    }

    private fun resolveHistoryFile(): File =
        File(settingsPersistence.getJobsDir(), systemConfig.TIMING_HISTORY_FILE_NAME)

    private fun sanitizeSample(sample: TimingSample): TimingSample =
        sample.copy(
            durationMs = sample.durationMs.coerceAtLeast(0L),
            inputBytesTotal = sample.inputBytesTotal?.coerceAtLeast(0L),
            inputItemCount = sample.inputItemCount?.coerceAtLeast(0),
            nodeDurationsMs = sample.nodeDurationsMs.mapValues { (_, ms) -> ms.coerceAtLeast(0L) }
        )

    companion object {
        const val DEFAULT_SAVE_DEBOUNCE_MS: Long = 400L

        /**
         * Canonical composite map key for capability timing samples.
         */
        fun capabilityKey(pluginId: String, capabilityName: String): String =
            "$pluginId:$capabilityName"
    }
}
