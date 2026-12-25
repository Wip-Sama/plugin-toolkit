package org.wip.plugintoolkit.features.settings.logic

import co.touchlab.kermit.Logger
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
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
import org.wip.plugintoolkit.features.settings.model.AppSettings
import kotlin.time.Duration.Companion.milliseconds

private sealed interface LoadState {
    data class Loading(val pending: PersistentList<(AppSettings) -> AppSettings> = persistentListOf()) : LoadState
    data object Ready : LoadState
}

@OptIn(FlowPreview::class)
class SettingsRepository(
    val persistence: SettingsPersistence,
    scope: CoroutineScope
) {

    private val loadState = atomic<LoadState>(LoadState.Loading())
    private val saveMutex = Mutex()
    private val dirtyVersion = atomic(0L)
    private val persistedVersion = atomic(0L)

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val saveChannel = Channel<Pair<Long, AppSettings>>(Channel.CONFLATED)

    init {
        scope.launch {
            try {
                val loaded = persistence.load()
                var applied = loaded
                var hadPending = false
                loadState.update { state ->
                    when (state) {
                        is LoadState.Loading -> {
                            for (fn in state.pending) {
                                applied = fn(applied)
                            }
                            hadPending = state.pending.isNotEmpty()
                            LoadState.Ready
                        }
                        is LoadState.Ready -> state
                    }
                }
                _settings.value = applied
                if (hadPending) {
                    val version = dirtyVersion.incrementAndGet()
                    saveChannel.trySend(version to applied)
                }
            } catch (t: Throwable) {
                Logger.e(t) { "SettingsRepository: Error loading settings from persistence" }
                loadState.value = LoadState.Ready
            } finally {
                _isLoaded.value = true
            }

            try {
                saveChannel.receiveAsFlow()
                    .debounce(500.milliseconds)
                    .collect { (version, snapshot) ->
                        saveMutex.withLock {
                            if (version > persistedVersion.value) {
                                persistence.save(snapshot)
                                persistedVersion.value = version
                            }
                        }
                    }
            } catch (t: Throwable) {
                Logger.e(t) { "SettingsRepository: Error in saveChannel flow collector" }
            }
        }
    }

    /**
     * Updates settings atomically and schedules a debounced save to disk.
     */
    fun updateSettings(update: (AppSettings) -> AppSettings) {
        var updatedSnapshot: AppSettings? = null
        loadState.update { state ->
            when (state) {
                is LoadState.Loading -> LoadState.Loading(state.pending.add(update))
                is LoadState.Ready -> state
            }
        }
        val next = update(_settings.value)
        _settings.value = next
        updatedSnapshot = next
        val version = dirtyVersion.incrementAndGet()
        saveChannel.trySend(version to updatedSnapshot)
    }

    /**
     * Waits for initial settings load and immediately persists any pending debounced changes.
     * Useful for short-lived CLI processes that must guarantee writes reach disk before exit.
     */
    suspend fun flush() {
        isLoaded.first { it }
        saveMutex.withLock {
            val targetVersion = dirtyVersion.value
            if (persistedVersion.value < targetVersion) {
                val snapshot = _settings.value
                Logger.d { "SettingsRepository: Flushing pending settings (version=$targetVersion)" }
                persistence.save(snapshot)
                persistedVersion.value = targetVersion
            }
        }
    }

    fun getSettingsDir(): String = persistence.getSettingsDir()

    fun getJobsDir(): String = persistence.getJobsDir()

    fun openLogFolder() = persistence.openLogFolder()

    fun openLatestLog() = persistence.openLatestLog()

    /**
     * Legacy method for immediate access. Use [settings] Flow for reactive updates.
     * TODO: Remove / Deprecate this
     */
    @Deprecated("Use [settings] Flow for reactive updates")
    fun loadSettings(): AppSettings = _settings.value

    /**
     * Legacy method. Prefer [updateSettings] for atomic updates.
     * TODO: Remove / Deprecate this
     */
    @Deprecated("Use [updateSettings] for atomic updates")
    fun saveSettings(settings: AppSettings) {
        updateSettings { settings }
    }
}
