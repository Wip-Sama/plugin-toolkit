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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.wip.plugintoolkit.features.settings.model.AppSettings
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

/**
 * Writes [content] as UTF-8 to a unique sibling temporary file in [targetFile]'s directory and
 * atomically moves it into place, falling back to a non-atomic `REPLACE_EXISTING` move when the
 * underlying filesystem does not support atomic moves.
 */
fun writeTextAtomically(targetFile: File, content: String) {
    val absoluteTarget = targetFile.absoluteFile
    if (absoluteTarget.isDirectory) {
        throw IOException("Cannot write file atomically to directory: ${absoluteTarget.path}")
    }
    val parentPath = absoluteTarget.parentFile?.toPath() ?: File(".").absoluteFile.toPath()
    Files.createDirectories(parentPath)
    val tempPath = parentPath.resolve("${absoluteTarget.name}.${UUID.randomUUID()}.tmp")
    try {
        Files.writeString(tempPath, content, StandardCharsets.UTF_8)
        try {
            Files.move(
                tempPath,
                absoluteTarget.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tempPath,
                absoluteTarget.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    } catch (t: Throwable) {
        runCatching { Files.deleteIfExists(tempPath) }
        throw t
    }
}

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
                    if (hadPending && applied != loaded) {
                        val version = dirtyVersion.incrementAndGet()
                        saveChannel.trySend(version)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Logger.e(t) { "SettingsRepository: Error loading settings from persistence" }
                synchronized(stateLock) {
                    val state = loadState.value
                    val hadPending = state is LoadState.Loading && state.pending.isNotEmpty()
                    loadState.value = LoadState.Ready
                    if (hadPending) {
                        val version = dirtyVersion.incrementAndGet()
                        saveChannel.trySend(version)
                    }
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
            // Compute before mutating state or queuing into Loading.pending so a throwing lambda cannot poison replay.
            val current = _settings.value
            val next = update(current)
            val state = loadState.value
            if (state is LoadState.Loading) {
                _settings.value = next
                loadState.value = LoadState.Loading(state.pending.adding(update))
                return
            }
            if (next == current) {
                return
            }
            _settings.value = next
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
