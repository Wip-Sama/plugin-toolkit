package org.wip.plugintoolkit.api.processor

import com.google.devtools.ksp.symbol.Modifier
import com.squareup.kotlinpoet.FileSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import org.koin.dsl.koinApplication
import org.wip.plugintoolkit.api.ApiConfig
import org.wip.plugintoolkit.api.OS
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginModuleProvider
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_LOGGER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_NETWORK_CLIENT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_LOCKS_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_SETTING_ANNOTATION
import org.wip.plugintoolkit.api.processor.generators.DispatcherGenerator
import org.wip.plugintoolkit.api.processor.generators.ModuleGenerator
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class KspCodegenCompilationTest {

    private data class CompilationResult(
        val exitCode: ExitCode,
        val outputDir: File,
        val messages: List<String>
    )

    private fun compileKotlinSources(
        tempDir: File,
        sources: Map<String, String>,
        resources: Map<String, String> = emptyMap(),
        warningsAsErrors: Boolean = true
    ): CompilationResult {
        val srcDir = File(tempDir, "src").apply { mkdirs() }
        val outDir = File(tempDir, "classes").apply { mkdirs() }

        sources.forEach { (relPath, content) ->
            val file = File(srcDir, relPath)
            file.parentFile.mkdirs()
            file.writeText(content, Charsets.UTF_8)
        }
        resources.forEach { (relPath, content) ->
            val file = File(outDir, relPath)
            file.parentFile.mkdirs()
            file.writeText(content, Charsets.UTF_8)
        }

        val messages = mutableListOf<String>()
        val collector = object : MessageCollector {
            private var hasErrors = false
            override fun clear() = messages.clear()
            override fun hasErrors(): Boolean = hasErrors
            override fun report(
                severity: CompilerMessageSeverity,
                message: String,
                location: CompilerMessageSourceLocation?
            ) {
                if (severity.isError) hasErrors = true
                if (severity.isError || severity.isWarning) {
                    val loc = location?.let { "${it.path}:${it.line}:${it.column} " }.orEmpty()
                    messages.add("${severity.presentableName}: $loc$message")
                }
            }
        }

        val classpath = System.getProperty("java.class.path")
        val args = mutableListOf(
            "-d", outDir.absolutePath,
            "-classpath", classpath,
            "-jvm-target", "21",
            "-no-stdlib",
            "-no-reflect"
        )
        if (warningsAsErrors) {
            args.add("-Werror")
        }
        sources.keys.forEach { relPath ->
            args.add(File(srcDir, relPath).absolutePath)
        }

        val compiler = K2JVMCompiler()
        val compilerArgs = K2JVMCompilerArguments()
        compiler.parseArguments(args.toTypedArray(), compilerArgs)
        val exitCode = compiler.exec(collector, Services.EMPTY, compilerArgs)
        return CompilationResult(exitCode, outDir, messages)
    }

    @Test
    fun compiledModuleGeneratorHandlesNegativeShortByteCollectionsNonSerializableEnumAndRuntimeDecoding() {
        val tempDir = Files.createTempDirectory("ksp-compile-module-test").toFile()
        try {
            val logger = KspTestFakes.RecordingLogger()
            val modeEnumDecl = KspTestFakes.ksEnum("org.example.compiled", "RunMode", listOf("FAST", "BALANCED", "ACCURATE"))
            val modeEnumType = KspTestFakes.ksType(modeEnumDecl)
            val longType = KspTestFakes.ksType("kotlin.Long")
            val shortType = KspTestFakes.ksType("kotlin.Short")
            val byteType = KspTestFakes.ksType("kotlin.Byte")
            val floatType = KspTestFakes.ksType("kotlin.Float")
            val charType = KspTestFakes.ksType("kotlin.Char")
            val nullableString = KspTestFakes.ksType("kotlin.String", isNullable = true)
            val enumCollectionType = KspTestFakes.ksType("kotlin.collections.Collection", arguments = listOf(modeEnumType))
            val stringIterableType = KspTestFakes.ksType("kotlin.collections.Iterable", arguments = listOf(KspTestFakes.ksType("kotlin.String")))
            val mutableStringCollectionType = KspTestFakes.ksType("kotlin.collections.MutableCollection", arguments = listOf(KspTestFakes.ksType("kotlin.String")))
            val mutableEnumSetType = KspTestFakes.ksType("kotlin.collections.MutableSet", arguments = listOf(modeEnumType))
            val mapType = KspTestFakes.ksType(
                "kotlin.collections.Map",
                arguments = listOf(KspTestFakes.ksType("kotlin.String"), KspTestFakes.ksType("kotlin.Int"))
            )

            val propSpecs = listOf(
                Triple("timeoutMs", longType, mapOf("description" to "timeout", "defaultValue" to "45000", "required" to false)),
                Triple("negShort", shortType, mapOf("description" to "neg short", "defaultValue" to "-5", "required" to false)),
                Triple("negByte", byteType, mapOf("description" to "neg byte", "defaultValue" to "-128", "required" to false)),
                Triple("ratio", floatType, mapOf("description" to "ratio", "defaultValue" to "-0.75", "required" to false)),
                Triple("delim", charType, mapOf("description" to "delim", "defaultValue" to "'|'", "required" to false)),
                Triple("optionalNote", nullableString, mapOf("description" to "note", "defaultValue" to "", "required" to false)),
                Triple("mode", modeEnumType, mapOf("description" to "mode", "defaultValue" to "ACCURATE", "required" to false)),
                Triple("modes", enumCollectionType, mapOf("description" to "modes", "defaultValue" to "[\"FAST\", \"BALANCED\"]", "required" to false)),
                Triple("tags", stringIterableType, mapOf("description" to "tags", "defaultValue" to "[\"alpha\", \"beta\"]", "required" to false)),
                Triple("mutableTags", mutableStringCollectionType, mapOf("description" to "mtags", "defaultValue" to "[\"x\"]", "required" to false)),
                Triple("mutableModes", mutableEnumSetType, mapOf("description" to "mmodes", "defaultValue" to "[\"ACCURATE\"]", "required" to false)),
                Triple("weights", mapType, mapOf("description" to "weights", "defaultValue" to "{\"a\": 1, \"b\": 2}", "required" to false))
            )

            val props = propSpecs.map { (name, type, args) ->
                KspTestFakes.ksProperty(
                    name = name,
                    type = type,
                    annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_SETTING_ANNOTATION, args))
                )
            }
            val ctorParams = propSpecs.map { (name, type, _) ->
                KspTestFakes.ksValueParameter(name = name, type = type, hasDefault = false, isVal = true)
            }

            val settingsClass = KspTestFakes.ksClass(
                packageName = "org.example.compiled",
                simpleName = "CompiledSettings",
                primaryConstructor = KspTestFakes.ksFunction("<init>", parameters = ctorParams),
                properties = props
            )
            val pluginClass = KspTestFakes.ksClass(
                packageName = "org.example.compiled",
                simpleName = "CompiledPlugin",
                primaryConstructor = KspTestFakes.ksFunction(
                    "<init>",
                    parameters = listOf(KspTestFakes.ksValueParameter("settings", KspTestFakes.ksType(settingsClass)))
                )
            )

            val generatedFile = KotlinGenerator.generate(
                packageName = "org.example.compiled",
                baseClassName = "CompiledPlugin",
                functions = emptyList(),
                settingsClasses = listOf(settingsClass),
                actions = emptyList(),
                classDeclaration = pluginClass,
                logger = logger
            ).toString()

            assertEquals(emptyList(), logger.errors, "Unexpected KSP errors: ${logger.errors}")

            val userSource = """
                package org.example.compiled

                enum class RunMode { FAST, BALANCED, ACCURATE }

                data class CompiledSettings(
                    val timeoutMs: Long,
                    val negShort: Short,
                    val negByte: Byte,
                    val ratio: Float,
                    val delim: Char,
                    val optionalNote: String?,
                    val mode: RunMode,
                    val modes: Collection<RunMode>,
                    val tags: Iterable<String>,
                    val mutableTags: MutableCollection<String>,
                    val mutableModes: MutableSet<RunMode>,
                    val weights: Map<String, Int>
                )

                class CompiledPlugin(val settings: CompiledSettings)
            """.trimIndent()

            val manifestJson = ManifestJsonGenerator.generate(
                resolver = KspTestFakes.resolver(),
                logger = logger,
                classDeclaration = pluginClass,
                id = "org.example.compiled",
                name = "Compiled Plugin",
                version = "1.0.0",
                description = "Compiled test plugin",
                minMemoryMb = 128,
                minExecutionTimeMs = 10,
                supportedOs = listOf(OS.WINDOWS),
                functions = emptyList(),
                settingsProperties = props,
                actions = emptyList(),
                changelogObj = null,
                hasMigrations = false
            )

            val compilation = compileKotlinSources(
                tempDir = tempDir,
                sources = mapOf(
                    "org/example/compiled/CompiledPlugin.kt" to userSource,
                    "org/example/compiled/CompiledPluginGenerated.kt" to generatedFile
                ),
                resources = mapOf("META-INF/manifest.json" to manifestJson),
                warningsAsErrors = true
            )

            assertEquals(
                ExitCode.OK,
                compilation.exitCode,
                "Generated Kotlin failed to compile with -Werror!\nMessages:\n${compilation.messages.joinToString("\n")}\n\nGenerated:\n$generatedFile"
            )

            URLClassLoader(arrayOf(compilation.outputDir.toURI().toURL()), this::class.java.classLoader).use { cl ->
                val providerClass = cl.loadClass("org.example.compiled.CompiledPluginModuleProvider")
                val provider = providerClass.getDeclaredConstructor().newInstance() as PluginModuleProvider

                // 1. Test empty settings map -> all defaults must apply cleanly
                val defaultKoin = koinApplication { modules(provider.getKoinModule(emptyMap())) }
                val defaultPlugin = defaultKoin.koin.get<Any>(cl.loadClass("org.example.compiled.CompiledPlugin").kotlin)
                val defaultSettings = defaultPlugin::class.java.getMethod("getSettings").invoke(defaultPlugin)
                assertEquals(45000L, defaultSettings::class.java.getMethod("getTimeoutMs").invoke(defaultSettings))
                assertEquals((-5).toShort(), defaultSettings::class.java.getMethod("getNegShort").invoke(defaultSettings))
                assertEquals((-128).toByte(), defaultSettings::class.java.getMethod("getNegByte").invoke(defaultSettings))
                assertEquals(-0.75f, defaultSettings::class.java.getMethod("getRatio").invoke(defaultSettings))
                assertEquals('|', defaultSettings::class.java.getMethod("getDelim").invoke(defaultSettings))
                assertEquals(null, defaultSettings::class.java.getMethod("getOptionalNote").invoke(defaultSettings))
                assertEquals("ACCURATE", defaultSettings::class.java.getMethod("getMode").invoke(defaultSettings).toString())
                assertEquals(listOf("FAST", "BALANCED"), (defaultSettings::class.java.getMethod("getModes").invoke(defaultSettings) as Collection<*>).map { it.toString() })
                assertEquals(listOf("alpha", "beta"), (defaultSettings::class.java.getMethod("getTags").invoke(defaultSettings) as Iterable<*>).toList())
                assertEquals(listOf("x"), (defaultSettings::class.java.getMethod("getMutableTags").invoke(defaultSettings) as Collection<*>).toList())
                assertEquals(setOf("ACCURATE"), (defaultSettings::class.java.getMethod("getMutableModes").invoke(defaultSettings) as Set<*>).map { it.toString() }.toSet())
                assertEquals(mapOf("a" to 1, "b" to 2), defaultSettings::class.java.getMethod("getWeights").invoke(defaultSettings))

                // Verify Entry.getManifest() loads & caches literal targetAppVersion
                val entry = defaultKoin.koin.get<PluginEntry>()
                val m1 = entry.getManifest().getOrThrow()
                val m2 = entry.getManifest().getOrThrow()
                assertSame(m1, m2, "Entry.getManifest() must cache loaded PluginManifest")
                assertEquals(ApiConfig.VERSION, m1.requirements.targetAppVersion)
                defaultKoin.close()

                // 2. Test populated settings map -> runtime decoding of every collection/enum/primitive type must work!
                val populatedSettings = mapOf(
                    "timeoutMs" to JsonPrimitive(99999L),
                    "negShort" to JsonPrimitive(-32768),
                    "negByte" to JsonPrimitive(-42),
                    "ratio" to JsonPrimitive(1.25f),
                    "delim" to JsonPrimitive(";"),
                    "optionalNote" to JsonPrimitive("hello"),
                    "mode" to JsonPrimitive("BALANCED"),
                    "modes" to JsonArray(listOf(JsonPrimitive("ACCURATE"))),
                    "tags" to JsonArray(listOf(JsonPrimitive("t1"), JsonPrimitive("t2"))),
                    "mutableTags" to JsonArray(listOf(JsonPrimitive("m1"))),
                    "mutableModes" to JsonArray(listOf(JsonPrimitive("FAST"), JsonPrimitive("BALANCED"))),
                    "weights" to JsonObject(mapOf("z" to JsonPrimitive(42)))
                )
                val populatedKoin = koinApplication { modules(provider.getKoinModule(populatedSettings)) }
                val popPlugin = populatedKoin.koin.get<Any>(cl.loadClass("org.example.compiled.CompiledPlugin").kotlin)
                val popSettings = popPlugin::class.java.getMethod("getSettings").invoke(popPlugin)
                assertEquals(99999L, popSettings::class.java.getMethod("getTimeoutMs").invoke(popSettings))
                assertEquals(Short.MIN_VALUE, popSettings::class.java.getMethod("getNegShort").invoke(popSettings))
                assertEquals((-42).toByte(), popSettings::class.java.getMethod("getNegByte").invoke(popSettings))
                assertEquals(';', popSettings::class.java.getMethod("getDelim").invoke(popSettings))
                assertEquals("hello", popSettings::class.java.getMethod("getOptionalNote").invoke(popSettings))
                assertEquals("BALANCED", popSettings::class.java.getMethod("getMode").invoke(popSettings).toString())
                assertEquals(listOf("ACCURATE"), (popSettings::class.java.getMethod("getModes").invoke(popSettings) as Collection<*>).map { it.toString() })
                assertEquals(listOf("t1", "t2"), (popSettings::class.java.getMethod("getTags").invoke(popSettings) as Iterable<*>).toList())
                @Suppress("UNCHECKED_CAST")
                val popMutableTags = popSettings::class.java.getMethod("getMutableTags").invoke(popSettings) as MutableCollection<String>
                assertEquals(listOf("m1"), popMutableTags.toList())
                popMutableTags.add("m2")
                assertEquals(listOf("m1", "m2"), popMutableTags.toList())
                assertEquals(setOf("FAST", "BALANCED"), (popSettings::class.java.getMethod("getMutableModes").invoke(popSettings) as Set<*>).map { it.toString() }.toSet())
                assertEquals(mapOf("z" to 42), popSettings::class.java.getMethod("getWeights").invoke(popSettings))
                populatedKoin.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun compiledModuleGeneratorPreservesBodyVarInitializersAndHandlesProtectedCtorDefaults() {
        val tempDir = Files.createTempDirectory("ksp-compile-body-test").toFile()
        try {
            val logger = KspTestFakes.RecordingLogger()
            val intType = KspTestFakes.ksType("kotlin.Int")
            val longType = KspTestFakes.ksType("kotlin.Long")

            val protectedProp = KspTestFakes.ksProperty(
                name = "protectedTimeout",
                type = longType,
                modifiers = setOf(Modifier.PROTECTED),
                annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_SETTING_ANNOTATION, mapOf("description" to "p", "defaultValue" to "", "required" to true)))
            )
            val bodyVarProp = KspTestFakes.ksProperty(
                name = "maxRetries",
                type = intType,
                isMutable = true,
                annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_SETTING_ANNOTATION, mapOf("description" to "r", "defaultValue" to "", "required" to true)))
            )
            val privateBodyVar = KspTestFakes.ksProperty(
                name = "internalFlag",
                type = intType,
                isMutable = true,
                modifiers = setOf(Modifier.PRIVATE),
                annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_SETTING_ANNOTATION, mapOf("description" to "f", "defaultValue" to "", "required" to true)))
            )

            val settingsClass = KspTestFakes.ksClass(
                packageName = "org.example.body",
                simpleName = "BodySettings",
                primaryConstructor = KspTestFakes.ksFunction(
                    "<init>",
                    parameters = listOf(KspTestFakes.ksValueParameter("protectedTimeout", longType, hasDefault = true, isVal = true))
                ),
                properties = listOf(protectedProp, bodyVarProp, privateBodyVar)
            )
            val pluginClass = KspTestFakes.ksClass(
                packageName = "org.example.body",
                simpleName = "BodyPlugin",
                primaryConstructor = KspTestFakes.ksFunction(
                    "<init>",
                    parameters = listOf(KspTestFakes.ksValueParameter("settings", KspTestFakes.ksType(settingsClass)))
                )
            )

            val generatedFile = KotlinGenerator.generate(
                packageName = "org.example.body",
                baseClassName = "BodyPlugin",
                functions = emptyList(),
                settingsClasses = listOf(settingsClass),
                actions = emptyList(),
                classDeclaration = pluginClass,
                logger = logger
            ).toString()

            val userSource = """
                package org.example.body

                open class BodySettings(
                    protected val protectedTimeout: Long = 5000L
                ) {
                    var maxRetries: Int = 5
                    private var internalFlag: Int = 7
                }

                class BodyPlugin(val settings: BodySettings)
            """.trimIndent()

            val compilation = compileKotlinSources(
                tempDir = tempDir,
                sources = mapOf(
                    "org/example/body/BodyPlugin.kt" to userSource,
                    "org/example/body/BodyPluginGenerated.kt" to generatedFile
                ),
                warningsAsErrors = true
            )

            assertEquals(
                ExitCode.OK,
                compilation.exitCode,
                "Generated Kotlin failed to compile!\nMessages:\n${compilation.messages.joinToString("\n")}\n\nGenerated:\n$generatedFile"
            )

            URLClassLoader(arrayOf(compilation.outputDir.toURI().toURL()), this::class.java.classLoader).use { cl ->
                val provider = cl.loadClass("org.example.body.BodyPluginModuleProvider")
                    .getDeclaredConstructor().newInstance() as PluginModuleProvider

                val koinEmpty = koinApplication { modules(provider.getKoinModule(emptyMap())) }
                val pluginEmpty = koinEmpty.koin.get<Any>(cl.loadClass("org.example.body.BodyPlugin").kotlin)
                val settingsEmpty = pluginEmpty::class.java.getMethod("getSettings").invoke(pluginEmpty)
                assertEquals(
                    5,
                    settingsEmpty::class.java.getMethod("getMaxRetries").invoke(settingsEmpty),
                    "Body var property must preserve its Kotlin initializer when absent from settings"
                )
                koinEmpty.close()

                val koinPop = koinApplication { modules(provider.getKoinModule(mapOf("maxRetries" to JsonPrimitive(12)))) }
                val pluginPop = koinPop.koin.get<Any>(cl.loadClass("org.example.body.BodyPlugin").kotlin)
                val settingsPop = pluginPop::class.java.getMethod("getSettings").invoke(pluginPop)
                assertEquals(12, settingsPop::class.java.getMethod("getMaxRetries").invoke(settingsPop))
                koinPop.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun compiledDispatcherSupportsInfrastructureServicesInPluginLocks() {
        val tempDir = Files.createTempDirectory("ksp-compile-locks-test").toFile()
        try {
            val locksFn = KspTestFakes.ksFunction(
                name = "checkLocks",
                parameters = listOf(
                    KspTestFakes.ksValueParameter("logger", KspTestFakes.ksType(CN_PLUGIN_LOGGER.canonicalName)),
                    KspTestFakes.ksValueParameter("networkClient", KspTestFakes.ksType(CN_PLUGIN_NETWORK_CLIENT.canonicalName))
                ),
                returnType = KspTestFakes.ksType(
                    "kotlin.collections.Map",
                    arguments = listOf(KspTestFakes.ksType("kotlin.String"), KspTestFakes.ksType("kotlin.Boolean"))
                ),
                annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_LOCKS_ANNOTATION))
            )
            val pluginClass = KspTestFakes.ksClass(
                packageName = "org.example.locks",
                simpleName = "LocksPlugin",
                functions = listOf(locksFn)
            )

            val dispatcherType = DispatcherGenerator.generateDispatcherClass(
                dispatcherName = "LocksPluginDispatcher",
                packageName = "org.example.locks",
                baseClassName = "LocksPlugin",
                functions = emptyList(),
                actions = emptyList(),
                classDeclaration = pluginClass
            )
            val generated = FileSpec.builder("org.example.locks", "LocksPluginGenerated")
                .addType(dispatcherType)
                .build()
                .toString()

            val userSource = """
                package org.example.locks

                import org.wip.plugintoolkit.api.PluginLogger
                import org.wip.plugintoolkit.api.PluginNetworkClient

                class LocksPlugin {
                    fun checkLocks(logger: PluginLogger, networkClient: PluginNetworkClient): Map<String, Boolean> {
                        return mapOf("ready" to true)
                    }
                }
            """.trimIndent()

            val compilation = compileKotlinSources(
                tempDir = tempDir,
                sources = mapOf(
                    "org/example/locks/LocksPlugin.kt" to userSource,
                    "org/example/locks/LocksPluginGenerated.kt" to generated
                ),
                warningsAsErrors = true
            )

            assertEquals(
                ExitCode.OK,
                compilation.exitCode,
                "Dispatcher with infrastructure-injected @PluginLocks failed to compile!\nMessages:\n${compilation.messages.joinToString("\n")}\n\nGenerated:\n$generated"
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun reportsCompileTimeErrorsForMalformedJsonCollectionAndMapDefaults() {
        val logger = KspTestFakes.RecordingLogger()
        val stringListType = KspTestFakes.ksType("kotlin.collections.List", arguments = listOf(KspTestFakes.ksType("kotlin.String")))
        val mapType = KspTestFakes.ksType(
            "kotlin.collections.Map",
            arguments = listOf(KspTestFakes.ksType("kotlin.String"), KspTestFakes.ksType("kotlin.Int"))
        )
        val jsonObjType = KspTestFakes.ksType("kotlinx.serialization.json.JsonObject")

        val props = listOf(
            KspTestFakes.ksProperty(
                "badList",
                stringListType,
                annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_SETTING_ANNOTATION, mapOf("description" to "l", "defaultValue" to "[unclosed", "required" to false)))
            ),
            KspTestFakes.ksProperty(
                "wrongKindMap",
                mapType,
                annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_SETTING_ANNOTATION, mapOf("description" to "m", "defaultValue" to "[1, 2]", "required" to false)))
            ),
            KspTestFakes.ksProperty(
                "badJsonObj",
                jsonObjType,
                annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_SETTING_ANNOTATION, mapOf("description" to "o", "defaultValue" to "not-json", "required" to false)))
            )
        )
        val settingsCls = KspTestFakes.ksClass(
            packageName = "org.example.badjson",
            simpleName = "BadJsonSettings",
            primaryConstructor = KspTestFakes.ksFunction(
                "<init>",
                parameters = props.map { KspTestFakes.ksValueParameter(it.simpleName.asString(), it.type.resolve(), isVal = true) }
            ),
            properties = props
        )

        val rendered = FileSpec.builder("org.example.badjson", "BadJsonGenerated")
            .addType(
                ModuleGenerator.generateModuleProvider(
                    providerName = "BadJsonModuleProvider",
                    packageName = "org.example.badjson",
                    baseClassName = "BadJsonPlugin",
                    entryName = "BadJsonEntry",
                    settingsClasses = listOf(settingsCls),
                    logger = logger
                )
            )
            .build()
            .toString()

        assertTrue(logger.errors.any { it.contains("badList") }, "Expected KSP error for malformed list JSON, got: ${logger.errors}")
        assertTrue(logger.errors.any { it.contains("wrongKindMap") }, "Expected KSP error for non-object map JSON, got: ${logger.errors}")
        assertTrue(logger.errors.any { it.contains("badJsonObj") }, "Expected KSP error for malformed JsonObject JSON, got: ${logger.errors}")
        assertFalse(rendered.contains("[unclosed"), "Must not emit unvalidated broken JSON literal:\n$rendered")
        assertTrue(rendered.contains("emptyList()"))
        assertTrue(rendered.contains("emptyMap()"))
        assertTrue(rendered.contains("JsonObject(emptyMap())"))
    }
}
