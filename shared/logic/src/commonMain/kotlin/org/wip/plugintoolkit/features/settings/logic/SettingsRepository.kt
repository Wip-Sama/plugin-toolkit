package org.wip.plugintoolkit.features.settings.logic

import co.touchlab.kermit.Logger
import kotlinx.atomicfu.atomic
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.updateAndGet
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

    private val stateLock = Any()
    private val loadState = atomic<LoadState>(LoadState.Loading())
    private val saveMutex = Mutex()
    private val dirtyVersion = atomic(0L)
    private val persistedVersion = atomic(0L)

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val saveChannel = Channel<Long>(Channel.CONFLATED)

    init {
        scope.launch {
            try {
                val loaded = persistence.load()
                synchronized(stateLock) {
                    val state = loadState.value
                    var applied = loaded
                    var hadPending = false
                    if (state is LoadState.Loading) {
                        for (fn in state.pending) {
                            try {
                                applied = fn(applied)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Logger.e(e) { "SettingsRepository: Skipping failed pending settings replay update" }
                            }
                        }
                        hadPending = state.pending.isNotEmpty()
                        loadState.value = LoadState.Ready
                    }
                    _settings.value = applied
                    if (hadPending) {
                        val version = dirtyVersion.incrementAndGet()
                        saveChannel.trySend(version)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Logger.e(t) { "SettingsRepository: Error loading settings from persistence" }
                synchronized(stateLock) {
                    loadState.value = LoadState.Ready
                }
            } finally {
                _isLoaded.value = true
            }

            saveChannel.receiveAsFlow()
                .debounce(SAVE_DEBOUNCE_MS.milliseconds)
                .collect {
                    try {
                        saveMutex.withLock {
                            val (targetVersion, snapshot) = synchronized(stateLock) {
                                dirtyVersion.value to _settings.value
                            }
                            if (targetVersion > persistedVersion.value) {
                                persistence.save(snapshot)
                                persistedVersion.value = targetVersion
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.e(e) { "SettingsRepository: Error persisting settings; auto-save remains active" }
                    }
                }
        }
    }

    /**
     * Updates settings atomically and schedules a debounced save to disk.
     */
    fun updateSettings(update: (AppSettings) -> AppSettings) {
        synchronized(stateLock) {
            // Apply before queuing into Loading.pending so a throwing update lambda cannot poison replay.
            _settings.updateAndGet(update)
            val state = loadState.value
            if (state is LoadState.Loading) {
                loadState.value = LoadState.Loading(state.pending.adding(update))
            }
            val version = dirtyVersion.incrementAndGet()
            saveChannel.trySend(version)
        }
    }

    /**
     * Waits for initial settings load and immediately persists any pending debounced changes.
     * Useful for short-lived CLI processes that must guarantee writes reach disk before exit.
     */
    suspend fun flush() {
        isLoaded.first { it }
        saveMutex.withLock {
            val (targetVersion, snapshot) = synchronized(stateLock) {
                dirtyVersion.value to _settings.value
            }
            if (persistedVersion.value < targetVersion) {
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

    companion object {
        private const val SAVE_DEBOUNCE_MS: Long = 500L
    }
}
