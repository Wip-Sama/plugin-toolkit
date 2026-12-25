package org.wip.plugintoolkit.features.repository.logic

import co.touchlab.kermit.Logger
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.VersionUtils
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.logic.getAllReferencedPluginIds
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.utils.PluginCompatibilityUtils
import org.wip.plugintoolkit.features.repository.model.ExtensionFlow
import org.wip.plugintoolkit.features.repository.model.ExtensionPlugin
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository

/**
 * Describes a newer compatible version of an installed plugin offered by a non-selected repository.
 */
data class AlternateRepoUpdateInfo(
    val pkg: String,
    val installedVersion: String,
    val newerVersion: String,
    val repo: ExtensionRepo,
    val plugin: ExtensionPlugin
)

/**
 * Lightweight descriptor of an interactive SDUI tool exposed by a loaded plugin.
 */
@Serializable
data class InteractiveToolDescriptor(
    val pluginId: String,
    val pluginName: String,
    val capability: Capability
)

/**
 * Headless service aggregating repository conflict detection, alternate-repo update discovery,
 * plugin active-lock calculation, changelog retrieval, recursive remote flow installation,
 * and interactive tool discovery.
 */
class RepoInstallService(
    private val repoManager: RepoManager,
    private val pluginManager: PluginManager,
    private val flowRepository: FlowRepository,
    private val flowTransferService: FlowTransferService,
    private val settingsRepository: SettingsRepository,
    private val json: Json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
) {
    /**
     * Identifies plugin package IDs offered by more than one configured repository.
     */
    fun detectPackageConflicts(
        pluginsMap: Map<String, List<ExtensionPlugin>>,
        repos: List<ExtensionRepo>
    ): Map<String, List<ExtensionRepo>> = Companion.detectPackageConflicts(pluginsMap, repos)

    /**
     * Finds compatible newer versions of installed plugins available in alternate repositories.
     */
    fun detectAlternateRepoUpdates(
        installed: List<InstalledPlugin>,
        pluginsMap: Map<String, List<ExtensionPlugin>>,
        repos: List<ExtensionRepo>,
        overrides: Map<String, String> = settingsRepository.settings.value.extensions.packageSourceOverrides
    ): Map<String, AlternateRepoUpdateInfo> = Companion.detectAlternateRepoUpdates(installed, pluginsMap, repos, overrides)

    /**
     * Computes the set of plugin IDs currently locked by running or queued capability/flow jobs.
     */
    fun computeLockedPlugins(jobs: List<BackgroundJob>, flows: List<Flow>): Set<String> =
        Companion.computeLockedPlugins(jobs, flows)

    /**
     * Reads a plugin's changelog from its installed JAR (`resources/changelog.md` or `changelog.md`),
     * falling back to the remote repository if absent or not installed.
     */
    suspend fun readPluginChangelog(pkg: String): String? {
        val installed = pluginManager.installedPlugins.value.find { it.pkg == pkg }
        var content: String? = null
        if (installed != null) {
            val jarFileName = installed.jarFileName ?: "${installed.pkg.substringAfterLast(".")}.jar"
            val jarPath = "${installed.installPath}/$jarFileName"
            content = FileUtils.readFileFromZip(jarPath, "resources/changelog.md")
                ?: FileUtils.readFileFromZip(jarPath, "changelog.md")
        }
        if (content == null) {
            content = pluginManager.fetchRemoteChangelog(pkg)
        }
        return content
    }

    /**
     * Downloads a remote [flow] along with any missing transitive subflows found in configured repositories.
     * Uses [visited] to guard against cyclic subflow references.
     */
    suspend fun downloadRemoteFlowWithDependencies(
        flow: ExtensionFlow,
        visited: MutableSet<String> = mutableSetOf()
    ): Result<List<Pair<String, ByteArray>>> {
        if (!visited.add(flow.name)) {
            return Result.success(emptyList())
        }
        val repoUrl = flow.repoUrl
            ?: return Result.failure(IllegalArgumentException("Flow '${flow.name}' has no repository URL."))
        val repo = repoManager.repositories.value.find { it.url == repoUrl }
        val flowsFolder = repoUrl.replace('\\', '/').substringBeforeLast("/") + "/" + (repo?.flowsFolder ?: "flows")
        val flowFileUrl = "$flowsFolder/${flow.fileName.encodeURLPathPart()}"

        val bytes = repoManager.fetchBytes(flowFileUrl)
            ?: return Result.failure(IllegalStateException("Failed to download flow file from '$flowFileUrl'."))

        val collected = mutableListOf<Pair<String, ByteArray>>()
        if (flow.fileName.endsWith(".json", ignoreCase = true)) {
            try {
                val parsedFlow = json.decodeFromString<Flow>(bytes.decodeToString())
                val subflows = parsedFlow.nodes.filterIsInstance<Node.SubFlowNode>()
                for (subflow in subflows) {
                    val subName = subflow.flowName
                    val alreadyInstalled = flowRepository.flows.value.any { it.name == subName }
                    if (!alreadyInstalled && subName !in visited) {
                        val matchingRemote = repoManager.flows.value.values.flatten().find { it.name == subName }
                        if (matchingRemote != null) {
                            Logger.i { "RepoInstallService: Resolving transitive subflow '$subName'" }
                            downloadRemoteFlowWithDependencies(matchingRemote, visited).onSuccess { deps ->
                                collected.addAll(deps)
                            }
                        } else {
                            Logger.w { "RepoInstallService: Dependency subflow '$subName' not found in repositories" }
                        }
                    }
                }
            } catch (e: Exception) {
                Logger.e(e) { "RepoInstallService: Failed to parse downloaded flow '${flow.name}' for transitive dependencies" }
            }
        }
        collected.add(flow.fileName to bytes)
        return Result.success(collected)
    }

    /**
     * Downloads and imports a remote [flow] (plus any missing transitive subflows) using [conflictPolicy].
     */
    suspend fun installRemoteFlow(
        flow: ExtensionFlow,
        conflictPolicy: FlowConflictPolicy = FlowConflictPolicy.KEEP_IMPORTED,
        visited: MutableSet<String> = mutableSetOf()
    ): Result<List<Flow>> {
        val payloads = downloadRemoteFlowWithDependencies(flow, visited).getOrElse {
            return Result.failure(it)
        }
        val parsedFlows = payloads.flatMap { (fileName, bytes) ->
            flowTransferService.parseFlowsFromBytes(bytes, fileName)
        }
        if (parsedFlows.isEmpty()) {
            return Result.failure(IllegalArgumentException("No valid flows found in downloaded payload for '${flow.name}'."))
        }
        return flowTransferService.importFlows(parsedFlows, conflictPolicy).map { parsedFlows }
    }

    /**
     * Discovers all interactive SDUI capabilities exposed by currently loaded plugins.
     */
    fun discoverInteractiveTools(): List<InteractiveToolDescriptor> = Companion.discoverInteractiveTools()

    companion object {
        /**
         * Pure helper computing package conflicts across [pluginsMap] and [repos].
         */
        fun detectPackageConflicts(
            pluginsMap: Map<String, List<ExtensionPlugin>>,
            repos: List<ExtensionRepo>
        ): Map<String, List<ExtensionRepo>> {
            val pkgToRepos = mutableMapOf<String, MutableList<String>>()
            pluginsMap.forEach { (url, plugins) ->
                plugins.forEach { plugin ->
                    pkgToRepos.getOrPut(plugin.pkg) { mutableListOf() }.add(url)
                }
            }

            val reposByUrl = repos.associateBy { it.url }
            return pkgToRepos
                .filter { it.value.size > 1 }
                .mapValues { (_, urls) -> urls.mapNotNull { reposByUrl[it] } }
        }

        /**
         * Pure helper computing compatible newer versions in alternate repositories.
         */
        fun detectAlternateRepoUpdates(
            installed: List<InstalledPlugin>,
            pluginsMap: Map<String, List<ExtensionPlugin>>,
            repos: List<ExtensionRepo>,
            overrides: Map<String, String>
        ): Map<String, AlternateRepoUpdateInfo> {
            val result = mutableMapOf<String, AlternateRepoUpdateInfo>()
            val reposByUrl = repos.associateBy { it.url }

            for (installedPlugin in installed) {
                val overrideUrl = overrides[installedPlugin.pkg]
                val currentRepoUrl = overrideUrl ?: installedPlugin.repoUrl
                val currentRepoPlugin = if (currentRepoUrl != null) {
                    pluginsMap[currentRepoUrl]?.find { it.pkg == installedPlugin.pkg }
                } else {
                    null
                }

                val baselineVersion = if (currentRepoPlugin != null &&
                    VersionUtils.compare(currentRepoPlugin.version, installedPlugin.version) > 0
                ) {
                    currentRepoPlugin.version
                } else {
                    installedPlugin.version
                }

                var bestAlternate: AlternateRepoUpdateInfo? = null
                for ((repoUrl, pluginList) in pluginsMap) {
                    if (repoUrl == currentRepoUrl) continue
                    val repo = reposByUrl[repoUrl] ?: continue
                    val remotePlugin = pluginList.find { it.pkg == installedPlugin.pkg } ?: continue
                    val (isCompatible, _) = PluginCompatibilityUtils.checkCompatibility(remotePlugin)
                    if (!isCompatible) continue

                    val targetVersion = bestAlternate?.newerVersion ?: baselineVersion
                    if (VersionUtils.compare(remotePlugin.version, targetVersion) > 0) {
                        bestAlternate = AlternateRepoUpdateInfo(
                            pkg = installedPlugin.pkg,
                            installedVersion = installedPlugin.version,
                            newerVersion = remotePlugin.version,
                            repo = repo,
                            plugin = remotePlugin
                        )
                    }
                }

                if (bestAlternate != null) {
                    result[installedPlugin.pkg] = bestAlternate
                }
            }
            return result
        }

        /**
         * Pure helper computing plugin package IDs referenced by running or queued capability/flow jobs.
         */
        fun computeLockedPlugins(jobs: List<BackgroundJob>, flows: List<Flow>): Set<String> {
            val activeJobs = jobs.filter { job ->
                (job.type == JobType.Capability || job.type == JobType.Flow) &&
                    (job.status == JobStatus.Running || job.status == JobStatus.Queued)
            }
            val locked = mutableSetOf<String>()
            activeJobs.forEach { job ->
                if (job.pluginId.isNotBlank() && job.pluginId != "system") {
                    locked.add(job.pluginId)
                }
                if (job.type == JobType.Flow) {
                    flows.find { it.name == job.capabilityName }?.let { rootFlow ->
                        locked.addAll(rootFlow.getAllReferencedPluginIds(flows))
                    }
                }
            }
            return locked
        }

        /**
         * Pure discovery helper scanning loaded plugins for interactive SDUI capabilities.
         */
        fun discoverInteractiveTools(): List<InteractiveToolDescriptor> {
            val plugins = PluginLoader.getPlugins()
            val tools = mutableListOf<InteractiveToolDescriptor>()
            for (plugin in plugins) {
                val manifest = plugin.getManifest().getOrNull() ?: continue
                val interactiveCaps = manifest.capabilities.filter {
                    it.isInteractive || it.context == CapabilityContext.INTERACTIVE_ONLY
                }
                if (interactiveCaps.isNotEmpty()) {
                    interactiveCaps.forEach { cap ->
                        tools.add(
                            InteractiveToolDescriptor(
                                pluginId = manifest.plugin.id,
                                pluginName = manifest.plugin.name,
                                capability = cap
                            )
                        )
                    }
                } else if (plugin.getInteractiveProcessor() != null) {
                    val fallbackCap = Capability(
                        name = manifest.plugin.id,
                        description = manifest.plugin.description,
                        returnType = DataType.Primitive(PrimitiveType.STRING),
                        isInteractive = true,
                        context = CapabilityContext.INTERACTIVE_ONLY
                    )
                    tools.add(
                        InteractiveToolDescriptor(
                            pluginId = manifest.plugin.id,
                            pluginName = manifest.plugin.name,
                            capability = fallbackCap
                        )
                    )
                }
            }
            return tools
        }
    }
}
