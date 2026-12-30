package org.wip.plugintoolkit.api.processor

import com.google.devtools.ksp.symbol.Modifier
import org.wip.plugintoolkit.api.ApiConfig
import org.wip.plugintoolkit.api.ManifestLoader
import org.wip.plugintoolkit.api.PluginModuleProvider
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CAPABILITY_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_NETWORK_CLIENT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.OPTION_CHANGELOG_PATH
import org.wip.plugintoolkit.api.processor.ProcessorConstants.OPTION_MIGRATIONS_PATH
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PARAMETER_GROUP_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_INFO_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_SETTING_ANNOTATION
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ManifestProcessorIncrementalTest {

    @Test
    fun aggregatesOriginatingFilesAndReadsExplicitChangelogAndMigrationsOptions() {
        val tempDir = Files.createTempDirectory("manifest-processor-test").toFile()
        try {
            val changelogFile = tempDir.resolve("custom-changelog.md").apply {
                writeText(
                    """
                    Version: 2.1.0
                    Date: 26-12-2026
                    Fixed:
                      - Incremental KSP caching inputs
                    """.trimIndent(),
                    Charsets.UTF_8
                )
            }
            val migrationsFile = tempDir.resolve("custom-migrations.json").apply {
                writeText("""{"migrations":[]}""", Charsets.UTF_8)
            }

            val pluginFile = KspTestFakes.ksFile("/project/src/main/kotlin/org/example/IncPlugin.kt")
            val settingsFile = KspTestFakes.ksFile("/project/src/main/kotlin/org/example/IncSettings.kt")
            val enumFile = KspTestFakes.ksFile("/project/src/main/kotlin/org/example/IncMode.kt")
            val groupFile = KspTestFakes.ksFile("/project/src/main/kotlin/org/example/IncGroup.kt")

            val modeEnum = KspTestFakes.ksEnum(
                packageName = "org.example",
                simpleName = "IncMode",
                entries = listOf("ALPHA", "BETA"),
                containingFile = enumFile
            )
            val modeType = KspTestFakes.ksType(modeEnum)

            val groupProp = KspTestFakes.ksProperty(
                name = "label",
                type = KspTestFakes.ksType("kotlin.String"),
                containingFile = groupFile
            )
            val groupClass = KspTestFakes.ksClass(
                packageName = "org.example",
                simpleName = "IncGroup",
                annotations = listOf(
                    KspTestFakes.ksAnnotation("kotlinx.serialization.Serializable"),
                    KspTestFakes.ksAnnotation(PARAMETER_GROUP_ANNOTATION, mapOf("prefix" to "grp_"))
                ),
                modifiers = setOf(Modifier.DATA),
                primaryConstructor = KspTestFakes.ksFunction(
                    "<init>",
                    parameters = listOf(KspTestFakes.ksValueParameter("label", KspTestFakes.ksType("kotlin.String")))
                ),
                properties = listOf(groupProp),
                containingFile = groupFile
            )

            val settingProp = KspTestFakes.ksProperty(
                name = "timeoutMs",
                type = KspTestFakes.ksType("kotlin.Long"),
                annotations = listOf(
                    KspTestFakes.ksAnnotation(
                        PLUGIN_SETTING_ANNOTATION,
                        mapOf("description" to "Timeout", "defaultValue" to "15000", "required" to false)
                    )
                ),
                containingFile = settingsFile
            )
            val settingsClass = KspTestFakes.ksClass(
                packageName = "org.example",
                simpleName = "IncSettings",
                primaryConstructor = KspTestFakes.ksFunction(
                    "<init>",
                    parameters = listOf(KspTestFakes.ksValueParameter("timeoutMs", KspTestFakes.ksType("kotlin.Long")))
                ),
                properties = listOf(settingProp),
                containingFile = settingsFile
            )

            val capFunc = KspTestFakes.ksFunction(
                name = "runTask",
                parameters = listOf(
                    KspTestFakes.ksValueParameter("mode", modeType),
                    KspTestFakes.ksValueParameter("group", KspTestFakes.ksType(groupClass)),
                    KspTestFakes.ksValueParameter("networkClient", KspTestFakes.ksType(CN_PLUGIN_NETWORK_CLIENT.canonicalName))
                ),
                returnType = KspTestFakes.ksType("kotlin.String"),
                annotations = listOf(
                    KspTestFakes.ksAnnotation(
                        CAPABILITY_ANNOTATION,
                        mapOf("name" to "runTask", "description" to "Runs task")
                    )
                ),
                containingFile = pluginFile
            )

            val pluginClass = KspTestFakes.ksClass(
                packageName = "org.example",
                simpleName = "IncPlugin",
                annotations = listOf(
                    KspTestFakes.ksAnnotation(
                        PLUGIN_INFO_ANNOTATION,
                        mapOf(
                            "id" to "org.example.inc",
                            "name" to "Incremental Plugin",
                            "version" to "2.1.0",
                            "description" to "Tests KSP aggregating dependencies",
                            "minMemoryMb" to 128,
                            "minExecutionTimeMs" to 10,
                            "supportedOs" to listOf("WINDOWS")
                        )
                    )
                ),
                primaryConstructor = KspTestFakes.ksFunction(
                    "<init>",
                    parameters = listOf(KspTestFakes.ksValueParameter("settings", KspTestFakes.ksType(settingsClass)))
                ),
                functions = listOf(capFunc),
                containingFile = pluginFile
            )

            val resolver = KspTestFakes.resolver(
                mapOf(
                    PLUGIN_INFO_ANNOTATION to listOf(pluginClass),
                    PLUGIN_SETTING_ANNOTATION to settingsClass.getAllProperties().toList(),
                    PARAMETER_GROUP_ANNOTATION to listOf(groupClass)
                )
            )
            val codeGen = KspTestFakes.RecordingCodeGenerator()
            val logger = KspTestFakes.RecordingLogger()

            val processor = ManifestProcessor(
                codeGenerator = codeGen,
                logger = logger,
                options = mapOf(
                    OPTION_CHANGELOG_PATH to changelogFile.absolutePath,
                    OPTION_MIGRATIONS_PATH to migrationsFile.absolutePath
                )
            )

            processor.process(resolver)

            assertEquals(emptyList(), logger.errors, "Unexpected KSP errors: ${logger.errors}")

            val manifestArtifact = codeGen.findByPath("META-INF/manifest.json")
            assertNotNull(manifestArtifact, "Expected META-INF/manifest.json to be generated")
            assertTrue(manifestArtifact.dependencies.aggregating, "Expected aggregating=true Dependencies")
            val trackedFiles = manifestArtifact.dependencies.originatingFiles.toSet()
            assertTrue(pluginFile in trackedFiles, "Plugin KSFile must be in Dependencies")
            assertTrue(settingsFile in trackedFiles, "Settings KSFile must be in Dependencies")
            assertTrue(enumFile in trackedFiles, "Enum KSFile must be in Dependencies")
            assertTrue(groupFile in trackedFiles, "ParameterGroup KSFile must be in Dependencies")

            val parsedManifest = ManifestLoader.loadFromString(manifestArtifact.content)
            assertEquals(ApiConfig.VERSION, parsedManifest.requirements.targetAppVersion)
            assertEquals(true, parsedManifest.hasMigrations)
            assertEquals("2.1.0", parsedManifest.changelog?.releases?.firstOrNull()?.version)
            val params = parsedManifest.capabilities.single().parameters.orEmpty()
            assertEquals(setOf("mode", "grp_label"), params.keys)
            assertFalse(params.containsKey("networkClient"))

            val changelogArtifact = codeGen.findByPath("resources/changelog.md")
            assertNotNull(changelogArtifact, "Expected resources/changelog.md from explicit KSP arg")
            assertTrue(changelogArtifact.content.contains("Incremental KSP caching inputs"))

            val migrationsArtifact = codeGen.findByPath("META-INF/migrations.json")
            assertNotNull(migrationsArtifact, "Expected META-INF/migrations.json from explicit KSP arg")
            assertEquals("""{"migrations":[]}""", migrationsArtifact.content)

            val spiArtifact = codeGen.findByPath("META-INF/services/${PluginModuleProvider::class.qualifiedName}")
            assertNotNull(spiArtifact)
            assertEquals("org.example.IncPluginModuleProvider", spiArtifact.content)

            val generatedKt = codeGen.findByPath("org/example/IncPluginGenerated.kt")
            assertNotNull(generatedKt, "Expected IncPluginGenerated.kt")
            assertTrue(generatedKt.content.contains("ManifestLoader.loadFromResources(this::class.java)"))
            assertFalse(generatedKt.content.contains("ApiConfig.VERSION"))
            assertFalse(generatedKt.content.contains("?: null"))
            assertTrue(
                generatedKt.content.contains("timeoutMs = settings[\"timeoutMs\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<Long>(it) } ?: 15_000L") ||
                    generatedKt.content.contains("timeoutMs = settings[\"timeoutMs\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<Long>(it) } ?: 15000L"),
                "Expected Long default value in generated Kotlin:\n${generatedKt.content}"
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun warnsGracefullyWhenConfiguredChangelogOrMigrationsPathDoesNotExist() {
        val pluginFile = KspTestFakes.ksFile("/project/src/main/kotlin/org/example/MissingOptPlugin.kt")
        val pluginClass = KspTestFakes.ksClass(
            packageName = "org.example",
            simpleName = "MissingOptPlugin",
            annotations = listOf(
                KspTestFakes.ksAnnotation(
                    PLUGIN_INFO_ANNOTATION,
                    mapOf(
                        "id" to "org.example.missing",
                        "name" to "Missing Opt",
                        "version" to "1.0.0",
                        "description" to "Missing optional files test",
                        "minMemoryMb" to 64,
                        "minExecutionTimeMs" to 5,
                        "supportedOs" to listOf("LINUX")
                    )
                )
            ),
            containingFile = pluginFile
        )

        val resolver = KspTestFakes.resolver(mapOf(PLUGIN_INFO_ANNOTATION to listOf(pluginClass)))
        val codeGen = KspTestFakes.RecordingCodeGenerator()
        val logger = KspTestFakes.RecordingLogger()

        val processor = ManifestProcessor(
            codeGenerator = codeGen,
            logger = logger,
            options = mapOf(
                OPTION_CHANGELOG_PATH to "/nonexistent/path/changelog.md",
                OPTION_MIGRATIONS_PATH to "/nonexistent/path/migrations.json"
            )
        )

        processor.process(resolver)

        assertEquals(emptyList(), logger.errors)
        assertTrue(logger.warnings.any { it.contains("Configured KSP changelog file was not found") })
        assertTrue(logger.warnings.any { it.contains("Configured KSP migrations file was not found") })
        val manifest = ManifestLoader.loadFromString(codeGen.findByPath("META-INF/manifest.json")!!.content)
        assertEquals(false, manifest.hasMigrations)
        assertEquals(null, manifest.changelog)
    }
}
