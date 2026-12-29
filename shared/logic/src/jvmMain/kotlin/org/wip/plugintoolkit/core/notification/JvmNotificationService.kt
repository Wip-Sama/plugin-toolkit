package org.wip.plugintoolkit.core.notification

import co.touchlab.kermit.Logger
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.model.LocalizedString
import org.wip.plugintoolkit.features.settings.model.AppSettings
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

class JvmNotificationService private constructor(
    private val scope: CoroutineScope,
    private val historyFilePath: String,
    private val ioDispatcher: CoroutineDispatcher,
    private val settingsProvider: () -> AppSettings
) : NotificationService {

    constructor(
        scope: CoroutineScope,
        appConfig: SystemConfig,
        settingsProvider: () -> AppSettings
    ) : this(
        scope = scope,
        historyFilePath = "${appConfig.getAppDataDir()}/notification_history.json",
        ioDispatcher = Dispatchers.IO,
        settingsProvider = settingsProvider
    )

    private val _events = MutableSharedFlow<NotificationEvent>(extraBufferCapacity = EVENT_BUFFER_CAPACITY)
    override val events: SharedFlow<NotificationEvent> = _events.asSharedFlow()

    private val _history = MutableStateFlow<List<NotificationRecord>>(emptyList())
    override val history: StateFlow<List<NotificationRecord>> = _history.asStateFlow()

    private val _isHistoryLoaded = MutableStateFlow(false)
    internal val isHistoryLoaded: StateFlow<Boolean> = _isHistoryLoaded.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val historyFile = Path(historyFilePath)
    private val stateLock = Any()
    private val ioMutex = Mutex()
    private val saveChannel = Channel<Unit>(Channel.CONFLATED)
    private val saveVersion = atomic(0L)
    private val persistedVersion = atomic(0L)
    private var clearedBeforeLoad = false
    private val removedBeforeLoadIds = mutableSetOf<String>()

    init {
        scope.launch {
            loadHistoryAsync()
            // Start serialized persistence consumer ONLY after initial load/merge completes so
            // early notifications can never overwrite existing disk history before it is read.
            launch {
                for (ignored in saveChannel) {
                    persistLatestHistory()
                }
            }
            while (isActive) {
                delay(CLEANUP_INTERVAL_MS)
                cleanupOldNotifications()
            }
        }
    }

    override fun notify(title: String, message: String, type: NotificationType) {
        val settings = settingsProvider()

        val record = NotificationRecord(
            id = UUID.randomUUID().toString(),
            timestamp = Instant.now().toEpochMilli(),
            title = title,
            message = message,
            type = type
        )

        // Always record to history
        addHistoryItem(record)

        // Only emit event if system notifications are enabled for this type
        if (settings.notifications.enableSystemNotifications) {
            val shouldShow = when (type) {
                NotificationType.Info -> settings.notifications.showInfo
                NotificationType.Warning -> settings.notifications.showWarning
                NotificationType.Error -> settings.notifications.showError
            }
            if (shouldShow) {
                _events.tryEmit(NotificationEvent.System(record))
            }
        }
    }

    override fun toast(message: String, isNotification: Boolean) {
        val settings = settingsProvider()

        // Only skip if it's a notification-toast AND toasts are disabled
        if (isNotification && !settings.notifications.enableToasts) return

        // Wrap raw String into a LocalizedString.Raw so consumers can resolve it as needed
        _events.tryEmit(NotificationEvent.Toast(LocalizedString.Raw(message), isNotification))
    }

    override fun toast(message: LocalizedString, isNotification: Boolean) {
        val settings = settingsProvider()

        if (isNotification && !settings.notifications.enableToasts) return

        _events.tryEmit(NotificationEvent.Toast(message, isNotification))
    }

    override fun clearHistory() {
        synchronized(stateLock) {
            if (!_isHistoryLoaded.value) {
                clearedBeforeLoad = true
                removedBeforeLoadIds.clear()
            }
            _history.update { emptyList() }
            scheduleSaveHistoryLocked()
        }
    }

    override fun removeHistoryItem(id: String) {
        synchronized(stateLock) {
            if (!_isHistoryLoaded.value) {
                removedBeforeLoadIds.add(id)
            }
            _history.update { current -> current.filterNot { it.id == id } }
            scheduleSaveHistoryLocked()
        }
    }

    private fun addHistoryItem(record: NotificationRecord) {
        synchronized(stateLock) {
            _history.update { current -> (listOf(record) + current).take(MAX_HISTORY_ITEMS) }
            scheduleSaveHistoryLocked()
        }
    }

    private suspend fun loadHistoryAsync() {
        try {
            val loadedRecords = ioMutex.withLock {
                withContext(ioDispatcher) {
                    if (!SystemFileSystem.exists(historyFile)) {
                        return@withContext null
                    }
                    val content = SystemFileSystem.source(historyFile).buffered().use { it.readString() }
                    if (content.isBlank()) null else json.decodeFromString<List<NotificationRecord>>(content)
                }
            }

            synchronized(stateLock) {
                if (loadedRecords != null && !clearedBeforeLoad) {
                    val removedSnapshot = removedBeforeLoadIds.toSet()
                    var shouldSaveAfterMerge = false
                    _history.update { current ->
                        val currentIds = current.asSequence().map { it.id }.toHashSet()
                        val mergedDisk = loadedRecords.filter { it.id !in currentIds && it.id !in removedSnapshot }
                        if (current.isNotEmpty() || removedSnapshot.isNotEmpty()) {
                            shouldSaveAfterMerge = true
                        }
                        (current + mergedDisk).take(MAX_HISTORY_ITEMS)
                    }
                    if (shouldSaveAfterMerge) {
                        scheduleSaveHistoryLocked()
                    }
                }
                removedBeforeLoadIds.clear()
                _isHistoryLoaded.value = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "JvmNotificationService: Error loading notification history" }
            synchronized(stateLock) {
                removedBeforeLoadIds.clear()
                _isHistoryLoaded.value = true
            }
        }

        cleanupOldNotifications()
    }

    private fun scheduleSaveHistoryLocked() {
        saveVersion.incrementAndGet()
        saveChannel.trySend(Unit)
    }

    internal suspend fun flushHistory() {
        isHistoryLoaded.first { it }
        persistLatestHistory()
    }

    private suspend fun persistLatestHistory() {
        try {
            ioMutex.withLock {
                val (targetVersion, snapshot) = synchronized(stateLock) {
                    saveVersion.value to _history.value
                }
                if (targetVersion <= persistedVersion.value) return@withLock
                val encoded = json.encodeToString(snapshot)
                withContext(ioDispatcher) {
                    writeAtomically(encoded)
                }
                persistedVersion.value = targetVersion
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "JvmNotificationService: Error saving notification history" }
        }
    }

    private fun writeAtomically(encodedJson: String) {
        val targetFile = File(historyFilePath).absoluteFile
        targetFile.parentFile?.mkdirs()
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        try {
            tempFile.writeText(encodedJson, StandardCharsets.UTF_8)
            try {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    private fun cleanupOldNotifications() {
        val retentionDays = settingsProvider().notifications.history.retentionDays
        val cutoff = Instant.now().minus(retentionDays.toLong(), ChronoUnit.DAYS).toEpochMilli()

        synchronized(stateLock) {
            var changed = false
            _history.update { current ->
                val filtered = current.filter { it.timestamp >= cutoff }
                changed = filtered.size != current.size
                filtered
            }
            if (changed) {
                scheduleSaveHistoryLocked()
            }
        }
    }

    companion object {
        private const val EVENT_BUFFER_CAPACITY: Int = 64
        private const val MAX_HISTORY_ITEMS: Int = 1_000
        private const val CLEANUP_INTERVAL_MS: Long = 1_000L * 60L * 60L

        internal fun createForTest(
            scope: CoroutineScope,
            historyFilePath: String,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            settingsProvider: () -> AppSettings
        ): JvmNotificationService = JvmNotificationService(
            scope = scope,
            historyFilePath = historyFilePath,
            ioDispatcher = ioDispatcher,
            settingsProvider = settingsProvider
        )
    }
}
