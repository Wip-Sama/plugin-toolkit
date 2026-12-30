package org.wip.plugintoolkit.api.processor

import org.wip.plugintoolkit.api.ApiConfig
import org.wip.plugintoolkit.api.Changelog
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ManifestLoader
import org.wip.plugintoolkit.api.OS
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Release
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CAPABILITY_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CAPABILITY_PARAM_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_EXECUTION_FILESYSTEM
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_HOST_FILESYSTEM
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_CONTEXT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_FILESYSTEM
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_LOGGER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_NETWORK_CLIENT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_SECRET_STORAGE
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_SIGNAL_MANAGER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_STORAGE
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PROGRESS_REPORTER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_ACTION_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_SETTING_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_SETUP_ANNOTATION
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ManifestJsonGeneratorTest {

    @Test
    fun embedsCompileTimeLiteralTargetAppVersionAndFiltersAllInfrastructureTypes() {
        val logger = KspTestFakes.RecordingLogger()

        val networkCap = KspTestFakes.ksFunction(
            name = "fetchRemote",
            parameters = listOf(
                KspTestFakes.ksValueParameter(
                    name = "url",
                    type = KspTestFakes.ksType("kotlin.String"),
                    annotations = listOf(
                        KspTestFakes.ksAnnotation(
                            CAPABILITY_PARAM_ANNOTATION,
                            mapOf("description" to "Target URL", "required" to true)
                        )
                    )
                ),
                KspTestFakes.ksValueParameter(
                    name = "timeoutMs",
                    type = KspTestFakes.ksType("kotlin.Long"),
                    annotations = listOf(
                        KspTestFakes.ksAnnotation(
                            CAPABILITY_PARAM_ANNOTATION,
                            mapOf("description" to "Timeout in ms", "defaultValue" to "5000")
                        )
                    )
                ),
                // Every injected infrastructure type must be filtered out from user parameters
                KspTestFakes.ksValueParameter("context", KspTestFakes.ksType(CN_PLUGIN_CONTEXT.canonicalName)),
                KspTestFakes.ksValueParameter("logger", KspTestFakes.ksType(CN_PLUGIN_LOGGER.canonicalName)),
                KspTestFakes.ksValueParameter("progress", KspTestFakes.ksType(CN_PROGRESS_REPORTER.canonicalName)),
                KspTestFakes.ksValueParameter("fileSystem", KspTestFakes.ksType(CN_PLUGIN_FILESYSTEM.canonicalName)),
                KspTestFakes.ksValueParameter("execFs", KspTestFakes.ksType(CN_EXECUTION_FILESYSTEM.canonicalName)),
                KspTestFakes.ksValueParameter("hostFs", KspTestFakes.ksType(CN_HOST_FILESYSTEM.canonicalName)),
                KspTestFakes.ksValueParameter("networkClient", KspTestFakes.ksType(CN_PLUGIN_NETWORK_CLIENT.canonicalName)),
                KspTestFakes.ksValueParameter("storage", KspTestFakes.ksType(CN_PLUGIN_STORAGE.canonicalName)),
                KspTestFakes.ksValueParameter("secrets", KspTestFakes.ksType(CN_PLUGIN_SECRET_STORAGE.canonicalName)),
                KspTestFakes.ksValueParameter("signals", KspTestFakes.ksType(CN_PLUGIN_SIGNAL_MANAGER.canonicalName))
            ),
            returnType = KspTestFakes.ksType("kotlin.Float"),
            annotations = listOf(
                KspTestFakes.ksAnnotation(
                    CAPABILITY_ANNOTATION,
                    mapOf(
                        "name" to "fetchRemote",
                        "description" to "Fetches remote data",
                        "requiresSettings" to listOf("apiEndpoint")
                    )
                )
            )
        )

        val actionFn = KspTestFakes.ksFunction(
            name = "pingEndpoint",
            parameters = listOf(
                KspTestFakes.ksValueParameter("networkClient", KspTestFakes.ksType(CN_PLUGIN_NETWORK_CLIENT.canonicalName)),
                KspTestFakes.ksValueParameter("secrets", KspTestFakes.ksType(CN_PLUGIN_SECRET_STORAGE.canonicalName)),
                KspTestFakes.ksValueParameter(
                    name = "dryRun",
                    type = KspTestFakes.ksType("kotlin.Boolean"),
                    hasDefault = true,
                    annotations = listOf(
                        KspTestFakes.ksAnnotation(CAPABILITY_PARAM_ANNOTATION, mapOf("description" to "Dry run toggle"))
                    )
                )
            ),
            annotations = listOf(
                KspTestFakes.ksAnnotation(
                    PLUGIN_ACTION_ANNOTATION,
                    mapOf(
                        "name" to "Ping Endpoint",
                        "description" to "Checks remote connectivity",
                        "showToast" to true,
                        "toastMessage" to "Ping succeeded"
                    )
                )
            )
        )

        val setupFn = KspTestFakes.ksFunction(
            name = "setup",
            annotations = listOf(KspTestFakes.ksAnnotation(PLUGIN_SETUP_ANNOTATION))
        )

        val endpointSetting = KspTestFakes.ksProperty(
            name = "apiEndpoint",
            type = KspTestFakes.ksType("kotlin.String"),
            annotations = listOf(
                KspTestFakes.ksAnnotation(
                    PLUGIN_SETTING_ANNOTATION,
                    mapOf(
                        "description" to "Remote API endpoint",
                        "defaultValue" to "https://api.example.com",
                        "required" to false,
                        "minLength" to 8
                    )
                )
            )
        )

        val pluginClass = KspTestFakes.ksClass(
            packageName = "org.example.net",
            simpleName = "NetPlugin",
            functions = listOf(networkCap, actionFn, setupFn)
        )

        val jsonText = ManifestJsonGenerator.generate(
            resolver = KspTestFakes.resolver(),
            logger = logger,
            classDeclaration = pluginClass,
            id = "org.example.net",
            name = "Net Plugin",
            version = "1.2.3",
            description = "Tests manifest JSON generation",
            minMemoryMb = 256,
            minExecutionTimeMs = 50,
            supportedOs = listOf(OS.WINDOWS, OS.LINUX),
            functions = listOf(networkCap),
            settingsProperties = listOf(endpointSetting),
            actions = listOf(actionFn),
            changelogObj = Changelog(listOf(Release(version = "1.2.3", date = "2026-12-26", categories = mapOf("Fixed" to listOf("Filtered injected infrastructure parameters"))))),
            hasMigrations = true
        )

        assertEquals(emptyList(), logger.errors, "Expected zero KSP errors when non-nullable setting has defaultValue")
        assertTrue(
            jsonText.contains("\"targetAppVersion\": \"${ApiConfig.VERSION}\""),
            "Manifest JSON must contain literal compile-time targetAppVersion:\n$jsonText"
        )
        assertFalse(
            jsonText.contains("networkClient"),
            "Manifest JSON must not leak networkClient as a user parameter:\n$jsonText"
        )
        assertFalse(
            jsonText.contains("PluginNetworkClient"),
            "Manifest JSON must not contain PluginNetworkClient type:\n$jsonText"
        )

        val parsed = ManifestLoader.loadFromString(jsonText)
        assertEquals(ApiConfig.VERSION, parsed.requirements.targetAppVersion)
        assertEquals(true, parsed.hasSetupHandler)
        assertEquals(false, parsed.hasUpdateHandler)
        assertEquals(true, parsed.hasMigrations)
        assertEquals(1, parsed.changelog?.releases?.size)

        val cap = parsed.capabilities.single()
        assertEquals(setOf("url", "timeoutMs"), cap.parameters?.keys)
        assertEquals(DataType.Primitive(PrimitiveType.LONG), cap.parameters?.get("timeoutMs")?.type)
        assertEquals(DataType.Primitive(PrimitiveType.FLOAT), cap.returnType)

        val act = parsed.actions.single()
        assertEquals(setOf("dryRun"), act.parameters?.keys)
        assertEquals(true, act.showToast)
        assertEquals("Ping succeeded", act.toastMessage)

        val settingMeta = parsed.settings?.get("apiEndpoint")
        assertNotNull(settingMeta)
        assertEquals(listOf("fetchRemote"), settingMeta.requiredByCapabilities)
        assertEquals(8, settingMeta.constraints?.minLength)
    }

    @Test
    fun reportsErrorForOptionalNonNullableSettingWithoutDefaultValue() {
        val logger = KspTestFakes.RecordingLogger()
        val badSetting = KspTestFakes.ksProperty(
            name = "missingDefault",
            type = KspTestFakes.ksType("kotlin.Long", isNullable = false),
            annotations = listOf(
                KspTestFakes.ksAnnotation(
                    PLUGIN_SETTING_ANNOTATION,
                    mapOf("description" to "Missing default", "defaultValue" to "", "required" to false)
                )
            )
        )
        val pluginClass = KspTestFakes.ksClass("org.example.bad", "BadSettingsPlugin")

        ManifestJsonGenerator.generate(
            resolver = KspTestFakes.resolver(),
            logger = logger,
            classDeclaration = pluginClass,
            id = "org.example.bad",
            name = "Bad",
            version = "1.0.0",
            description = "Bad settings test",
            minMemoryMb = 128,
            minExecutionTimeMs = 10,
            supportedOs = listOf(OS.WINDOWS),
            functions = emptyList(),
            settingsProperties = listOf(badSetting),
            actions = emptyList(),
            changelogObj = null,
            hasMigrations = false
        )

        assertTrue(
            logger.errors.any { it.contains("Optional setting to non nullable field: 'missingDefault'") },
            "Expected KSP error for optional non-nullable setting without defaultValue, got: ${logger.errors}"
        )
    }
}
