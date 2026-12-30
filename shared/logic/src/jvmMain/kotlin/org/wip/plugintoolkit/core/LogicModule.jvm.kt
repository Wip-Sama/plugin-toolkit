package org.wip.plugintoolkit.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.wip.plugintoolkit.core.update.AppUpdateOrchestrator
import org.wip.plugintoolkit.core.update.UpdateService
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionGuard
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionService
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.logic.ReactiveCapabilityLockTracker
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.plugin.logic.PluginFolderManager
import org.wip.plugintoolkit.features.plugin.logic.PluginInstaller
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginScanner
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager

actual val logicModule: Module = module {
    includes(baseLogicModule)
    single {
        RepoManager(
            settingsRepository = get(),
            client = get(),
            jsonConfig = get(),
            scope = get(named("LoomScope")),
            fileSystem = get(),
            notificationService = getOrNull()
        )
    }
    single { PluginFolderManager(get(), get(), get()) }
    single { PluginInstaller(get(), get(), get(), get(), get(), get(), get()) }
    single { PluginScanner(get(), get()) }
    single { PluginManager(get(), get(), get(), get(), get(), get(), get(), get(named("LoomScope"))) }
    single {
        val koinScope = this
        FlowExecutionGuard(
            jobManagerProvider = { koinScope.safeGetOrNull<JobManager>() },
            flowProvider = { koinScope.safeGetOrNull<FlowRepository>()?.flows?.value ?: emptyList() }
        )
    }
    single { FlowRepository(get(), get(), get(named("LoomScope")), get(), get()) }
    single { ReactiveCapabilityLockTracker(get()) }
    single { UpdateService(get(), get()) }
    single { AppUpdateOrchestrator(get(), get(), get()) }
    single { FlowExecutionService(get(), get(), get()) }
    single { FlowTransferService(get(), get()) }
    single { RepoInstallService(get(), get(), get(), get(), get(), get()) }
}

internal fun createPluginToolkitHttpClient(jsonSerializer: Json): HttpClient = HttpClient(CIO) {
    install(ContentNegotiation) {
        json(jsonSerializer)
    }
    install(HttpTimeout) {
        requestTimeoutMillis = 60000
        connectTimeoutMillis = 15000
        socketTimeoutMillis = 30000
    }
}
