package org.wip.plugintoolkit.core

import kotlinx.serialization.json.Json
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.module
import org.wip.plugintoolkit.core.notification.JvmNotificationService
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.job.logic.DefaultSystemNodeExecutorRegistry
import org.wip.plugintoolkit.features.job.logic.FlowInvalidationEngine
import org.wip.plugintoolkit.features.job.logic.FlowRunRepository
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.JobWorkerDependencies
import org.wip.plugintoolkit.features.job.logic.SandboxCleanupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.logic.SystemNodeExecutorRegistry
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.plugin.logic.CapabilityExecutionService
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleManager
import org.wip.plugintoolkit.features.plugin.logic.PluginLockProvider
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsService
import org.wip.plugintoolkit.features.plugin.sdui.PluginUiSessionManager
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository

/**
 * Resolves a cyclic or optional singleton from a captured Koin [Scope] without throwing
 * `ClosedScopeException` if an isolated `koinApplication` closes concurrently during teardown.
 */
internal inline fun <reified T : Any> Scope.safeGetOrNull(): T? =
    if (closed) null else runCatching { getOrNull<T>() }.getOrNull()

/**
 * Shared base Koin module registering core logic singletons common to both the full
 * host application (`logicModule`) and standalone single-plugin execution.
 */
val baseLogicModule: Module = module {
    single<SemanticRegistry> { DefaultSemanticRegistry() }
    single<SettingsPersistence> { JvmSettingsPersistence(get()) }
    single { SettingsRepository(get(), get(named("LoomScope"))) }
    single<NotificationService> {
        val repository = get<SettingsRepository>()
        JvmNotificationService(get(named("LoomScope")), get()) {
            repository.settings.value
        }
    }
    single<FileSystem> { RealFileSystem() }
    single {
        Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }
    }
    single { createPluginToolkitHttpClient(get<Json>()) }
    single { PluginLockProvider() }
    single { PluginRegistry(get(), get(named("AppScope")), get(named("LoomDispatcher")), get()) }
    single {
        val koinScope = this
        PluginLifecycleManager(
            registry = get(),
            jobManager = get(),
            settingsRepository = get(),
            fileSystem = get(),
            notificationService = get(),
            httpClient = getOrNull(),
            flowsProvider = { koinScope.safeGetOrNull<FlowRepository>()?.flows?.value ?: emptyList() }
        )
    }
    single { PluginLifecycleCoordinator(get(), get(), get(), get(named("AppScope"))) }
    single { SandboxCleanupManager() }
    single { ScratchDiskManager(get(), get(), appConfig = get()) }
    single {
        FlowRunRepository(
            settingsRepository = get(),
            scratchDiskManager = get(),
            sandboxCleanupManager = get(),
            systemConfig = get(),
            settingsPersistence = get(),
            scope = get(named("LoomScope"))
        )
    }
    single {
        val systemConfig: SystemConfig = get()
        FlowInvalidationEngine(flowRunsDirName = systemConfig.FLOW_RUNS_DIR_NAME)
    }
    single {
        TimingHistoryRepository(
            settingsRepository = get(),
            settingsPersistence = get(),
            systemConfig = get(),
            scope = get(named("LoomScope"))
        )
    }
    single {
        val koinScope = this
        TimeEstimationService(
            timingHistoryRepository = get(),
            settingsRepository = get(),
            semanticRegistry = get(),
            flowResolver = { flowName ->
                koinScope.safeGetOrNull<FlowRepository>()?.flows?.value?.find { it.name == flowName }
            },
            pluginManagerProvider = { koinScope.safeGetOrNull<PluginManager>() }
        )
    }
    single {
        val settingsRepository: SettingsRepository = get()
        val settingsPersistence: SettingsPersistence = get()
        val scratchDiskManager: ScratchDiskManager = get()
        val sandboxCleanupManager: SandboxCleanupManager = get()
        val notificationService: NotificationService = get()
        val timingHistoryRepository: TimingHistoryRepository = get()
        val timeEstimationService: TimeEstimationService = get()
        val semanticRegistry: SemanticRegistry = get()
        val executorRegistry: SystemNodeExecutorRegistry = get()
        val koinScope = this
        JobManager(
            scope = get(named("LoomScope")),
            settingsRepository = settingsRepository,
            scratchDiskManager = scratchDiskManager,
            workerDependencies = JobWorkerDependencies(
                settingsRepository = settingsRepository,
                settingsPersistence = settingsPersistence,
                scratchDiskManager = scratchDiskManager,
                sandboxCleanupManager = sandboxCleanupManager,
                notificationService = notificationService,
                timingHistoryRepository = timingHistoryRepository,
                timeEstimationService = timeEstimationService,
                semanticRegistry = semanticRegistry,
                pluginManagerProvider = { koinScope.safeGetOrNull<PluginManager>() },
                lifecycleCoordinatorProvider = { koinScope.safeGetOrNull<PluginLifecycleCoordinator>() },
                executorRegistryProvider = { executorRegistry }
            )
        )
    }
    single { CapabilityExecutionService(get(), get()) }
    single { PluginSettingsService(get()) }
    single<SystemNodeExecutorRegistry> { DefaultSystemNodeExecutorRegistry(get()) }
    single { PluginUiSessionManager(get(named("AppScope")), getOrNull(), getOrNull()) }
}

/**
 * Creates a minimal Koin module for standalone plugin execution.
 * Reuses [baseLogicModule] and omits multi-plugin marketplace, repository synchronization,
 * flow editor, and installer services while providing all core services needed to run,
 * configure, and manage background execution of a single plugin.
 */
fun createStandaloneLogicModule(): Module = module {
    includes(baseLogicModule)
    single {
        PluginManager(
            repoManager = null,
            registry = get(),
            installer = null,
            lifecycleManager = get(),
            scanner = null,
            coordinator = get(),
            folderManager = null,
            scope = get(named("LoomScope"))
        )
    }
}
