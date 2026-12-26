package org.wip.plugintoolkit.api.processor

import com.squareup.kotlinpoet.FileSpec
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_EXECUTION_FILESYSTEM
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_HOST_FILESYSTEM
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_INTERACTIVE_UI_PROCESSOR
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_CONTEXT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_FILESYSTEM
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_LOGGER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_NETWORK_CLIENT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_SECRET_STORAGE
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_SIGNAL_MANAGER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_STORAGE
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PROGRESS_REPORTER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_LOAD_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_SETUP_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_UPDATE_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_VALIDATE_ANNOTATION
import org.wip.plugintoolkit.api.processor.generators.EntryGenerator
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EntryGeneratorTest {

    @Test
    fun getManifestLoadsAndCachesFromResourcesWithoutKotlinManifestGenerator() {
        val pluginClass = KspTestFakes.ksClass(
            packageName = "org.example.plugin",
            simpleName = "SamplePlugin"
        )

        val entryType = EntryGenerator.generateEntryClass(
            entryName = "SamplePluginPluginEntry",
            packageName = "org.example.plugin",
            baseClassName = "SamplePlugin",
            dispatcherName = "SamplePluginDispatcher",
            classDeclaration = pluginClass
        )

        val rendered = FileSpec.builder("org.example.plugin", "SamplePluginGenerated")
            .addType(entryType)
            .build()
            .toString()

        val normalized = rendered.replace(Regex("\\s+"), " ")
        assertTrue(
            normalized.contains("private val cachedManifest: PluginManifest by lazy { ManifestLoader.loadFromResources(this::class.java) }"),
            "Expected cachedManifest lazy resource loader in generated Entry class:\n$rendered"
        )
        assertTrue(
            normalized.contains("override fun getManifest(): Result<PluginManifest> = runCatching { cachedManifest }"),
            "Expected getManifest() to return runCatching { cachedManifest }:\n$rendered"
        )
        assertFalse(
            rendered.contains("ApiConfig.VERSION"),
            "Generated Entry must not evaluate ApiConfig.VERSION at runtime:\n$rendered"
        )
        assertFalse(
            rendered.contains("SamplePluginManifest.manifest"),
            "Generated Entry must load META-INF/manifest.json directly via ManifestLoader:\n$rendered"
        )
        assertFalse(
            rendered.contains("getInteractiveProcessor"),
            "Non-interactive plugin must not override getInteractiveProcessor():\n$rendered"
        )
    }

    @Test
    fun interactivePluginOverridesGetInteractiveProcessorAndWiresAllLifecycleInfrastructureServices() {
        val loadFn = KspTestFakes.ksFunction(
            name = "onLoad",
            parameters = listOf(
                KspTestFakes.ksValueParameter("ctx", KspTestFakes.ksType(CN_PLUGIN_CONTEXT.canonicalName)),
                KspTestFakes.ksValueParameter("net", KspTestFakes.ksType(CN_PLUGIN_NETWORK_CLIENT.canonicalName)),
                KspTestFakes.ksValueParameter("secrets", KspTestFakes.ksType(CN_PLUGIN_SECRET_STORAGE.canonicalName)),
                KspTestFakes.ksValueParameter("storage", KspTestFakes.ksType(CN_PLUGIN_STORAGE.canonicalName))
            ),
            annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_LOAD_ANNOTATION))
        )
        val setupFn = KspTestFakes.ksFunction(
            name = "onSetup",
            parameters = listOf(
                KspTestFakes.ksValueParameter("logger", KspTestFakes.ksType(CN_PLUGIN_LOGGER.canonicalName)),
                KspTestFakes.ksValueParameter("progress", KspTestFakes.ksType(CN_PROGRESS_REPORTER.canonicalName)),
                KspTestFakes.ksValueParameter("fs", KspTestFakes.ksType(CN_PLUGIN_FILESYSTEM.canonicalName))
            ),
            annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_SETUP_ANNOTATION))
        )
        val validateFn = KspTestFakes.ksFunction(
            name = "onValidate",
            parameters = listOf(
                KspTestFakes.ksValueParameter("execFs", KspTestFakes.ksType(CN_EXECUTION_FILESYSTEM.canonicalName)),
                KspTestFakes.ksValueParameter("hostFs", KspTestFakes.ksType(CN_HOST_FILESYSTEM.canonicalName))
            ),
            annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_VALIDATE_ANNOTATION))
        )
        val updateFn = KspTestFakes.ksFunction(
            name = "onUpdate",
            parameters = listOf(
                KspTestFakes.ksValueParameter("signals", KspTestFakes.ksType(CN_PLUGIN_SIGNAL_MANAGER.canonicalName))
            ),
            annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_UPDATE_ANNOTATION))
        )

        val pluginClass = KspTestFakes.ksClass(
            packageName = "org.example.interactive",
            simpleName = "StudioPlugin",
            superTypes = listOf(KspTestFakes.ksType(CN_INTERACTIVE_UI_PROCESSOR.canonicalName)),
            functions = listOf(loadFn, setupFn, validateFn, updateFn)
        )

        val entryType = EntryGenerator.generateEntryClass(
            entryName = "StudioPluginPluginEntry",
            packageName = "org.example.interactive",
            baseClassName = "StudioPlugin",
            dispatcherName = "StudioPluginDispatcher",
            classDeclaration = pluginClass
        )

        val rendered = FileSpec.builder("org.example.interactive", "StudioPluginGenerated")
            .addType(entryType)
            .build()
            .toString()

        val normalized = rendered.replace(Regex("\\s+"), " ")
        assertTrue(
            normalized.contains("override fun getInteractiveProcessor(): Result<InteractiveUiProcessor>? = Result.success(processor)"),
            "Expected getInteractiveProcessor() override:\n$rendered"
        )
        assertTrue(
            normalized.contains("processor.onLoad(context, context.networkClient, context.secrets, context.storage)"),
            "Expected onLoad infrastructure wiring:\n$rendered"
        )
        assertTrue(
            normalized.contains("processor.onSetup(context.logger, context.progress, context.fileSystem)"),
            "Expected onSetup infrastructure wiring:\n$rendered"
        )
        assertTrue(
            normalized.contains("processor.onValidate(context.executionFileSystem, context.hostFileSystem)"),
            "Expected onValidate infrastructure wiring:\n$rendered"
        )
        assertTrue(
            normalized.contains("processor.onUpdate(context.signals)"),
            "Expected onUpdate infrastructure wiring:\n$rendered"
        )
    }
}
