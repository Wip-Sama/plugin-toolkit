package org.wip.plugintoolkit.api.processor

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSClassifierReference
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import org.wip.plugintoolkit.api.Changelog
import org.wip.plugintoolkit.api.OS
import org.wip.plugintoolkit.api.PluginModuleProvider
import org.wip.plugintoolkit.api.processor.GeneratorUtils.hasQualifiedName
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CAPABILITY_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CAPABILITY_PARAM_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.INTERACTIVE_TOOL_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.JSON_EXTENSION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.OPTION_CHANGELOG_PATH
import org.wip.plugintoolkit.api.processor.ProcessorConstants.OPTION_CHANGELOG_PATH_LEGACY
import org.wip.plugintoolkit.api.processor.ProcessorConstants.OPTION_MIGRATIONS_PATH
import org.wip.plugintoolkit.api.processor.ProcessorConstants.OPTION_MIGRATIONS_PATH_LEGACY
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PARAMETER_GROUP_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_ACTION_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_INFO_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_SETTING_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.REQUIRES_LOCK_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.REQUIRES_SETTING_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.RESOURCE_CHANGELOG_NAME
import org.wip.plugintoolkit.api.processor.ProcessorConstants.RESOURCE_MANIFEST_NAME
import org.wip.plugintoolkit.api.processor.ProcessorConstants.RESOURCE_MIGRATIONS_NAME
import org.wip.plugintoolkit.api.utils.ChangelogParser
import java.io.File
import org.wip.plugintoolkit.api.annotations.PluginInfo as PluginInfoAnnotation

class ManifestProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        return ManifestProcessor(
            codeGenerator = environment.codeGenerator,
            logger = environment.logger,
            options = environment.options
        )
    }
}

class ManifestProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
    private val options: Map<String, String> = emptyMap()
) : SymbolProcessor {

    private val grammarRegex = Regex("^(?:([a-zA-Z0-9_-]+)/)?([a-zA-Z0-9_-]+)(?::([a-zA-Z0-9_*-]+))?$")

    private fun validateSemanticTypes(semanticTypes: List<String>?, symbol: KSNode) {
        if (semanticTypes.isNullOrEmpty()) return
        for (rawType in semanticTypes) {
            val tokens = rawType.split(Regex("[\\s,]+")).filter { it.isNotBlank() }
            for (token in tokens) {
                if (!grammarRegex.matches(token)) {
                    logger.warn(
                        "Semantic type '$token' does not follow the standard [namespace/][name][:variant] grammar",
                        symbol
                    )
                }
            }
        }
    }

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val symbols = resolver.getSymbolsWithAnnotation(PluginInfoAnnotation::class.qualifiedName!!)

        symbols.filterIsInstance<KSClassDeclaration>().forEach { classDeclaration ->
            generatePluginMetadata(classDeclaration, resolver)
        }

        return emptyList()
    }

    private fun generatePluginMetadata(classDeclaration: KSClassDeclaration, resolver: Resolver) {
        val pluginInfoAnnotation = classDeclaration.annotations.find {
            it.hasQualifiedName(PLUGIN_INFO_ANNOTATION)
        } ?: return

        val id = pluginInfoAnnotation.arguments.find { it.name?.asString() == "id" }?.value as String
        val name = pluginInfoAnnotation.arguments.find { it.name?.asString() == "name" }?.value as String
        val version = pluginInfoAnnotation.arguments.find { it.name?.asString() == "version" }?.value as String
        val description = pluginInfoAnnotation.arguments.find { it.name?.asString() == "description" }?.value as String
        val minMemoryMb = pluginInfoAnnotation.arguments.find { it.name?.asString() == "minMemoryMb" }?.value as Int
        val minExecutionTimeMs =
            pluginInfoAnnotation.arguments.find { it.name?.asString() == "minExecutionTimeMs" }?.value as Int
        val supportedOs =
            (pluginInfoAnnotation.arguments.find { it.name?.asString() == "supportedOs" }?.value as? List<*>)
                ?.mapNotNull { item ->
                    val valStr = when (item) {
                        is KSType -> item.declaration.simpleName.asString()
                        is KSClassifierReference -> item.referencedName()
                        is KSDeclaration -> item.simpleName.asString()
                        else -> item?.toString() ?: ""
                    }
                    try {
                        OS.valueOf(valStr.uppercase())
                    } catch (_: Exception) {
                        null
                    }
                } ?: emptyList()

        if (supportedOs.isEmpty()) {
            logger.warn(
                "No compatible OS specified for plugin '$id'. It is recommended to specify at least one supported OS in @PluginInfo.supportedOs",
                classDeclaration
            )
        }

        val packageName = classDeclaration.packageName.asString()
        val baseClassName = classDeclaration.simpleName.asString()

        // Find all classes in this module that have @PluginSetting annotations
        val settingsClasses = resolver.getSymbolsWithAnnotation(PLUGIN_SETTING_ANNOTATION)
            .mapNotNull {
                var current = it.parent
                while (current != null && current !is KSClassDeclaration) {
                    current = current.parent
                }
                current
            }
            .distinct()
            .toList()

        val allClassFunctions = classDeclaration.getAllFunctions().toList()
        val functions = allClassFunctions.filter {
            it.annotations.any { ann ->
                ann.hasQualifiedName(CAPABILITY_ANNOTATION) || ann.hasQualifiedName(INTERACTIVE_TOOL_ANNOTATION)
            }
        }

        val settingsProperties = settingsClasses.flatMap { clazz ->
            clazz.getAllProperties().filter { prop ->
                prop.annotations.any { it.hasQualifiedName(PLUGIN_SETTING_ANNOTATION) }
            }
        }

        val settingsUnlockedByDefault = settingsProperties.associate { prop ->
            val ann = prop.annotations.first { it.hasQualifiedName(PLUGIN_SETTING_ANNOTATION) }
            val defaultVal = ann.arguments.find { it.name?.asString() == "defaultValue" }?.value as? String ?: ""
            val explicitRequired = ann.arguments.find { it.name?.asString() == "required" }?.value as? Boolean ?: false
            val propName = prop.simpleName.asString()
            propName to (explicitRequired || defaultVal.isNotBlank())
        }

        // Validate Enum default options are unlocked by default
        functions.forEach { func ->
            func.parameters.forEach { param ->
                val ksType = param.type.resolve()
                val declaration = ksType.declaration
                if (declaration is KSClassDeclaration && declaration.classKind == ClassKind.ENUM_CLASS) {
                    val enumEntries = declaration.declarations
                        .filterIsInstance<KSClassDeclaration>()
                        .filter { it.classKind == ClassKind.ENUM_ENTRY }
                        .toList()

                    if (enumEntries.isNotEmpty()) {
                        val paramAnn = param.annotations.find {
                            it.hasQualifiedName(CAPABILITY_PARAM_ANNOTATION)
                        }
                        val paramDefaultValue =
                            paramAnn?.arguments?.find { it.name?.asString() == "defaultValue" }?.value as? String ?: ""

                        val defaultEntry = if (paramDefaultValue.isNotBlank()) {
                            enumEntries.find { it.simpleName.asString() == paramDefaultValue } ?: enumEntries.first()
                        } else {
                            enumEntries.first()
                        }

                        val reqAnn = defaultEntry.annotations.find {
                            it.hasQualifiedName(REQUIRES_SETTING_ANNOTATION)
                        }
                        val reqSettings =
                            (reqAnn?.arguments?.find { it.name?.asString() == "settings" }?.value as? List<*>)
                                ?.filterIsInstance<String>() ?: emptyList()

                        reqSettings.forEach { reqSetting ->
                            if (settingsUnlockedByDefault[reqSetting] != true) {
                                logger.error(
                                    "Default option '${defaultEntry.simpleName.asString()}' of enum '${declaration.simpleName.asString()}' " +
                                        "(parameter '${param.name?.asString()}') requires setting '$reqSetting' which is optional (required = false) and has no defaultValue. " +
                                        "Default enum options must be unlocked by default or required by plugin settings.",
                                    param
                                )
                            }
                        }
                    }
                }
            }
        }

        // Validate parameter conditions for unknown targets and circular dependencies
        val availableSettingNames = settingsProperties.map { it.simpleName.asString() }.toSet()
        functions.forEach { func ->
            val capAnn = func.annotations.first {
                it.hasQualifiedName(CAPABILITY_ANNOTATION) || it.hasQualifiedName(INTERACTIVE_TOOL_ANNOTATION)
            }
            val capName = capAnn.arguments.find { it.name?.asString() == "name" }?.value as? String
                ?: func.simpleName.asString()
            val unpackedParams = GeneratorUtils.getCapabilityParameters(func, logger)
            unpackedParams.forEach { unpacked ->
                validateSemanticTypes(
                    unpacked.semanticTypes.map { it.toString() },
                    unpacked.originNode
                )
            }
            val paramConditions = unpackedParams.associate { it.name to it.condition }
            GeneratorUtils.validateCapabilityConditions(
                capabilityName = capName,
                parameters = paramConditions,
                availableSettings = availableSettingNames,
                logger = logger,
                originNode = func
            )
        }

        val actions = allClassFunctions.filter {
            it.annotations.any { ann -> ann.hasQualifiedName(PLUGIN_ACTION_ANNOTATION) }
        }

        // Collect all originating KSFiles across plugin, settings, enums, parameter groups, and return types
        val dependencies = buildAggregatingDependencies(
            classDeclaration = classDeclaration,
            settingsClasses = settingsClasses,
            functions = functions,
            actions = actions,
            resolver = resolver
        )

        val sourceFile = classDeclaration.containingFile

        // 1. Parse Changelog (prefer explicit KSP arg input, fall back to directory scan)
        var changelogObj: Changelog? = null
        val changelogFile = resolveChangelogFile(sourceFile)
        if (changelogFile != null) {
            val content = changelogFile.readText(Charsets.UTF_8)
            changelogObj = ChangelogParser.parse(content)
            writeFile(dependencies, "", RESOURCE_CHANGELOG_NAME, changelogFile.extension, content)
        }

        // 2. Generate Kotlin Classes
        val fileSpec = KotlinGenerator.generate(
            packageName = packageName,
            baseClassName = baseClassName,
            functions = functions,
            settingsClasses = settingsClasses,
            actions = actions,
            classDeclaration = classDeclaration,
            logger = logger
        )

        val generatedFileName = "${baseClassName}Generated"
        codeGenerator.createNewFile(
            dependencies,
            packageName,
            generatedFileName
        ).writer().use { writer ->
            fileSpec.writeTo(writer)
        }

        // 3. Generate SPI Service File
        val providerName = "${baseClassName}ModuleProvider"
        writeFile(
            dependencies = dependencies,
            packageName = "",
            fileName = "META-INF/services/${PluginModuleProvider::class.qualifiedName}",
            extension = "",
            content = "$packageName.$providerName"
        )

        // 4. Check for migrations.json (prefer explicit KSP arg input, fall back to directory scan)
        val migrationsFile = resolveMigrationsFile(sourceFile)
        var hasMigrations = false
        if (migrationsFile != null && migrationsFile.isFile) {
            hasMigrations = true
            writeFile(
                dependencies = dependencies,
                packageName = "",
                fileName = RESOURCE_MIGRATIONS_NAME,
                extension = JSON_EXTENSION,
                content = migrationsFile.readText(Charsets.UTF_8)
            )
        }

        // 5. Generate META-INF/manifest.json
        val manifestJson = ManifestJsonGenerator.generate(
            resolver = resolver,
            logger = logger,
            classDeclaration = classDeclaration,
            id = id,
            name = name,
            version = version,
            description = description,
            minMemoryMb = minMemoryMb,
            minExecutionTimeMs = minExecutionTimeMs,
            supportedOs = supportedOs,
            functions = functions,
            settingsProperties = settingsProperties,
            actions = actions,
            changelogObj = changelogObj,
            hasMigrations = hasMigrations
        )
        writeFile(
            dependencies = dependencies,
            packageName = "",
            fileName = RESOURCE_MANIFEST_NAME,
            extension = JSON_EXTENSION,
            content = manifestJson
        )
    }

    private fun buildAggregatingDependencies(
        classDeclaration: KSClassDeclaration,
        settingsClasses: List<KSClassDeclaration>,
        functions: List<KSFunctionDeclaration>,
        actions: List<KSFunctionDeclaration>,
        resolver: Resolver
    ): Dependencies {
        val originatingFiles = linkedSetOf<KSFile>()
        val visitedTypes = mutableSetOf<String>()

        fun addNodeFile(node: KSNode?) {
            var current = node
            while (current != null) {
                if (current is KSFile) {
                    originatingFiles.add(current)
                    return
                }
                if (current is KSDeclaration && current.containingFile != null) {
                    originatingFiles.add(current.containingFile!!)
                    return
                }
                current = current.parent
            }
        }

        fun collectFromType(ksType: KSType?) {
            if (ksType == null) return
            val decl = ksType.declaration
            addNodeFile(decl)

            ksType.arguments.forEach { arg ->
                arg.type?.resolve()?.let { collectFromType(it) }
            }

            if (decl is KSTypeAlias) {
                val aliasKey = decl.qualifiedName?.asString() ?: "${decl.containingFile?.filePath}:${decl.simpleName.asString()}"
                if (visitedTypes.add(aliasKey)) {
                    collectFromType(decl.type.resolve())
                }
            }

            if (decl is KSClassDeclaration && decl.containingFile != null) {
                val typeKey = decl.qualifiedName?.asString() ?: "${decl.containingFile?.filePath}:${decl.simpleName.asString()}"
                if (visitedTypes.add(typeKey)) {
                    decl.getAllProperties().forEach { prop ->
                        addNodeFile(prop)
                        collectFromType(prop.type.resolve())
                    }
                    decl.declarations.filterIsInstance<KSClassDeclaration>().forEach { nested ->
                        addNodeFile(nested)
                    }
                }
            }
        }

        fun collectFromClassHierarchy(cls: KSClassDeclaration, visitedHierarchy: MutableSet<String>) {
            addNodeFile(cls)
            val key = cls.qualifiedName?.asString() ?: cls.simpleName.asString()
            if (!visitedHierarchy.add(key)) return
            cls.superTypes.forEach { superRef ->
                val superDecl = superRef.resolve().declaration
                addNodeFile(superDecl)
                if (superDecl is KSClassDeclaration && superDecl.containingFile != null) {
                    collectFromClassHierarchy(superDecl, visitedHierarchy)
                }
            }
        }

        collectFromClassHierarchy(classDeclaration, mutableSetOf())

        settingsClasses.forEach { settingsClass ->
            addNodeFile(settingsClass)
            settingsClass.getAllProperties().forEach { prop ->
                addNodeFile(prop)
                collectFromType(prop.type.resolve())
            }
        }

        (functions + actions).forEach { func ->
            addNodeFile(func)
            func.parameters.forEach { param ->
                collectFromType(param.type.resolve())
            }
            collectFromType(func.returnType?.resolve())
        }

        resolver.getSymbolsWithAnnotation(PARAMETER_GROUP_ANNOTATION).forEach { symbol ->
            addNodeFile(symbol)
            if (symbol is KSClassDeclaration) {
                symbol.getAllProperties().forEach { prop ->
                    collectFromType(prop.type.resolve())
                }
            }
        }
        resolver.getSymbolsWithAnnotation(REQUIRES_SETTING_ANNOTATION).forEach { addNodeFile(it) }
        resolver.getSymbolsWithAnnotation(REQUIRES_LOCK_ANNOTATION).forEach { addNodeFile(it) }

        return if (originatingFiles.isEmpty()) {
            Dependencies(aggregating = true)
        } else {
            Dependencies(aggregating = true, *originatingFiles.toTypedArray())
        }
    }

    private fun writeFile(
        dependencies: Dependencies,
        packageName: String,
        fileName: String,
        extension: String,
        content: String
    ) {
        val file = codeGenerator.createNewFile(
            dependencies,
            packageName,
            fileName,
            extension
        )
        file.writer().use { it.write(content) }
    }

    private fun resolveChangelogFile(sourceFile: KSFile?): File? {
        val configuredPath = options[OPTION_CHANGELOG_PATH] ?: options[OPTION_CHANGELOG_PATH_LEGACY]
        if (configuredPath != null) {
            if (configuredPath.isBlank()) return null
            val candidate = File(configuredPath)
            return if (candidate.isFile) {
                candidate
            } else {
                logger.warn("Configured KSP changelog file was not found: $configuredPath")
                null
            }
        }
        return sourceFile?.let { findChangelogFile(it) }
    }

    private fun resolveMigrationsFile(sourceFile: KSFile?): File? {
        val configuredPath = options[OPTION_MIGRATIONS_PATH] ?: options[OPTION_MIGRATIONS_PATH_LEGACY]
        if (configuredPath != null) {
            if (configuredPath.isBlank()) return null
            val candidate = File(configuredPath)
            return if (candidate.isFile) {
                candidate
            } else {
                logger.warn("Configured KSP migrations file was not found: $configuredPath")
                null
            }
        }
        return sourceFile?.let { findMigrationsFile(it) }
    }

    private fun findChangelogFile(sourceFile: KSFile): File? {
        var currentDir = File(sourceFile.filePath).parentFile
        while (currentDir != null) {
            val changelogMd = File(currentDir, "changelog.md")
            if (changelogMd.exists()) return changelogMd

            val resourcesChangelogMd = File(currentDir, "src/main/resources/changelog.md")
            if (resourcesChangelogMd.exists()) return resourcesChangelogMd

            if (File(currentDir, "build.gradle.kts").exists() || File(currentDir, "build.gradle").exists()) {
                val modResourcesMd = File(currentDir, "src/main/resources/changelog.md")
                if (modResourcesMd.exists()) return modResourcesMd
                return if (changelogMd.exists()) changelogMd else null
            }
            currentDir = currentDir.parentFile
        }
        return null
    }

    private fun findMigrationsFile(sourceFile: KSFile): File? {
        var currentDir = File(sourceFile.filePath).parentFile
        while (currentDir != null) {
            val migrationsJson = File(currentDir, "migrations.json")
            if (migrationsJson.exists()) return migrationsJson

            val resourcesMigrationsJson = File(currentDir, "src/main/resources/migrations.json")
            if (resourcesMigrationsJson.exists()) return resourcesMigrationsJson

            if (File(currentDir, "build.gradle.kts").exists() || File(currentDir, "build.gradle").exists()) {
                val modResourcesJson = File(currentDir, "src/main/resources/migrations.json")
                if (modResourcesJson.exists()) return modResourcesJson
                return if (migrationsJson.exists()) migrationsJson else null
            }
            currentDir = currentDir.parentFile
        }
        return null
    }
}
