package org.wip.plugintoolkit.api.processor

import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.TypeSpec
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_MANIFEST_LOADER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_MANIFEST
import org.wip.plugintoolkit.api.processor.generators.ActionRegistryGenerator
import org.wip.plugintoolkit.api.processor.generators.DispatcherGenerator
import org.wip.plugintoolkit.api.processor.generators.EntryGenerator
import org.wip.plugintoolkit.api.processor.generators.ModuleGenerator

object KotlinGenerator {
    fun generate(
        packageName: String,
        baseClassName: String,
        functions: List<KSFunctionDeclaration>,
        settingsClasses: List<KSClassDeclaration>,
        actions: List<KSFunctionDeclaration>,
        classDeclaration: KSClassDeclaration,
        logger: KSPLogger? = null
    ): FileSpec {
        val generatedFileName = "${baseClassName}Generated"
        val manifestName = "${baseClassName}Manifest"
        val dispatcherName = "${baseClassName}Dispatcher"
        val entryName = "${baseClassName}PluginEntry"
        val moduleProviderName = "${baseClassName}ModuleProvider"
        val registryName = "${baseClassName}Actions"

        val fileSpec = FileSpec.builder(packageName, generatedFileName)

        // 1. Lightweight resource-backed Manifest holder (single source of truth: META-INF/manifest.json)
        val manifestType = TypeSpec.objectBuilder(manifestName)
            .addProperty(
                PropertySpec.builder("manifest", CN_PLUGIN_MANIFEST)
                    .delegate(
                        "lazy { %T.loadFromResources(%L::class.java) }",
                        CN_MANIFEST_LOADER,
                        manifestName
                    )
                    .build()
            )
            .build()
        fileSpec.addType(manifestType)

        // 2. Dispatcher Class
        val dispatcherType = DispatcherGenerator.generateDispatcherClass(
            dispatcherName = dispatcherName,
            packageName = packageName,
            baseClassName = baseClassName,
            functions = functions,
            actions = actions,
            classDeclaration = classDeclaration
        )
        fileSpec.addType(dispatcherType)

        // 3. Entry Class (loads and caches META-INF/manifest.json directly via ManifestLoader)
        val entryType = EntryGenerator.generateEntryClass(
            entryName = entryName,
            packageName = packageName,
            baseClassName = baseClassName,
            dispatcherName = dispatcherName,
            classDeclaration = classDeclaration
        )
        fileSpec.addType(entryType)

        // 4. Module Provider
        val moduleProviderType = ModuleGenerator.generateModuleProvider(
            providerName = moduleProviderName,
            packageName = packageName,
            baseClassName = baseClassName,
            entryName = entryName,
            settingsClasses = settingsClasses,
            classDeclaration = classDeclaration,
            logger = logger
        )
        fileSpec.addType(moduleProviderType)

        // 5. Action Registry
        val registryType = ActionRegistryGenerator.generateActionRegistry(registryName, actions)
        fileSpec.addType(registryType)

        return fileSpec.build()
    }
}
