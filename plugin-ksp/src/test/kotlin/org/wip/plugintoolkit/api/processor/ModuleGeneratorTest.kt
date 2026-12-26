package org.wip.plugintoolkit.api.processor

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import com.squareup.kotlinpoet.FileSpec
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_SETTING_ANNOTATION
import org.wip.plugintoolkit.api.processor.generators.ModuleGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModuleGeneratorTest {

    private fun renderModule(
        settingsClasses: List<KSClassDeclaration>,
        pluginClass: KSClassDeclaration = KspTestFakes.ksClass("org.example.mod", "TestPlugin"),
        logger: KspTestFakes.RecordingLogger = KspTestFakes.RecordingLogger()
    ): String {
        val typeSpec = ModuleGenerator.generateModuleProvider(
            providerName = "TestPluginModuleProvider",
            packageName = "org.example.mod",
            baseClassName = "TestPlugin",
            entryName = "TestPluginPluginEntry",
            settingsClasses = settingsClasses,
            classDeclaration = pluginClass,
            logger = logger
        )
        return FileSpec.builder("org.example.mod", "TestPluginGenerated")
            .addType(typeSpec)
            .build()
            .toString()
    }

    private fun buildSettingsClass(
        name: String,
        fields: List<Triple<KSPropertyDeclaration, Boolean, KSType>>
    ): KSClassDeclaration {
        val ctorParams = fields.map { (prop, hasDefault, type) ->
            KspTestFakes.ksValueParameter(
                name = prop.simpleName.asString(),
                type = type,
                hasDefault = hasDefault,
                isVal = true
            )
        }
        val ctor = KspTestFakes.ksFunction("<init>", parameters = ctorParams)
        return KspTestFakes.ksClass(
            packageName = "org.example.mod",
            simpleName = name,
            primaryConstructor = ctor,
            properties = fields.map { it.first }
        )
    }

    private fun settingProp(
        name: String,
        type: KSType,
        defaultValue: String = "",
        required: Boolean = false,
        modifiers: Set<Modifier> = emptySet()
    ): KSPropertyDeclaration {
        return KspTestFakes.ksProperty(
            name = name,
            type = type,
            modifiers = modifiers,
            annotations = listOf(
                KspTestFakes.ksAnnotation(
                    PLUGIN_SETTING_ANNOTATION,
                    mapOf("description" to name, "defaultValue" to defaultValue, "required" to required)
                )
            )
        )
    }

    @Test
    fun omitsRedundantElvisNullOnNullableSettingsAndHonorsAnnotationDefaults() {
        val logger = KspTestFakes.RecordingLogger()
        val nullableString = KspTestFakes.ksType("kotlin.String", isNullable = true)
        val nullableInt = KspTestFakes.ksType("kotlin.Int", isNullable = true)

        val settingsCls = buildSettingsClass(
            name = "NullableSettings",
            fields = listOf(
                Triple(settingProp("token", nullableString, defaultValue = "", required = true), true, nullableString),
                Triple(settingProp("explicitNull", nullableString, defaultValue = "null", required = false), false, nullableString),
                Triple(settingProp("apiKey", nullableString, defaultValue = "default_api_key", required = false), true, nullableString),
                Triple(settingProp("retryCount", nullableInt, defaultValue = "5", required = false), false, nullableInt)
            )
        )

        val rendered = renderModule(listOf(settingsCls), logger = logger)

        assertEquals(emptyList(), logger.errors)
        assertFalse(rendered.contains("?: null"), "Must never emit redundant `?: null`:\n$rendered")
        assertTrue(rendered.contains("token = settings[\"token\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<String>(it) }"))
        assertTrue(rendered.contains("explicitNull = settings[\"explicitNull\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<String>(it) }"))
        assertTrue(rendered.contains("apiKey = settings[\"apiKey\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<String>(it) } ?: \"default_api_key\""))
        assertTrue(rendered.contains("retryCount = settings[\"retryCount\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<Int>(it) } ?: 5"))
    }

    @Test
    fun generatesValidKotlinForLongEnumsAndCollectionsWithAndWithoutDefaults() {
        val logger = KspTestFakes.RecordingLogger()
        val modeEnumDecl = KspTestFakes.ksEnum(
            packageName = "org.example.mod",
            simpleName = "RunMode",
            entries = listOf("FAST", "BALANCED", "ACCURATE")
        )
        val modeEnumType = KspTestFakes.ksType(modeEnumDecl)
        val longType = KspTestFakes.ksType("kotlin.Long")
        val enumSetType = KspTestFakes.ksType("kotlin.collections.Set", arguments = listOf(modeEnumType))
        val enumListType = KspTestFakes.ksType("kotlin.collections.List", arguments = listOf(modeEnumType))
        val stringListType = KspTestFakes.ksType("kotlin.collections.List", arguments = listOf(KspTestFakes.ksType("kotlin.String")))
        val mapType = KspTestFakes.ksType(
            "kotlin.collections.Map",
            arguments = listOf(KspTestFakes.ksType("kotlin.String"), KspTestFakes.ksType("kotlin.Int"))
        )

        val settingsCls = buildSettingsClass(
            name = "TypedSettings",
            fields = listOf(
                Triple(settingProp("timeoutMs", longType, defaultValue = "30000"), false, longType),
                Triple(settingProp("fallbackLong", longType, defaultValue = "", required = true), false, longType),
                Triple(settingProp("mode", modeEnumType, defaultValue = "ACCURATE"), false, modeEnumType),
                Triple(settingProp("fallbackMode", modeEnumType, defaultValue = "", required = true), false, modeEnumType),
                Triple(settingProp("enabledModes", enumSetType, defaultValue = "[\"FAST\", \"ACCURATE\"]"), false, enumSetType),
                Triple(settingProp("fallbackEnumList", enumListType, defaultValue = "", required = true), false, enumListType),
                Triple(settingProp("tags", stringListType, defaultValue = "[\"a\", \"b\"]"), false, stringListType),
                Triple(settingProp("weights", mapType, defaultValue = "", required = true), false, mapType)
            )
        )

        val rendered = renderModule(listOf(settingsCls), logger = logger)

        assertEquals(emptyList(), logger.errors)
        assertFalse(Regex("\\bLong\\(\\)").containsMatchIn(rendered), "Must never emit invalid Long():\n$rendered")
        assertFalse(Regex("\\bRunMode\\(\\)").containsMatchIn(rendered), "Must never emit invalid RunMode():\n$rendered")
        assertFalse(Regex("\\bSet\\(\\)").containsMatchIn(rendered), "Must never emit invalid Set():\n$rendered")
        assertFalse(Regex("\\bList\\(\\)").containsMatchIn(rendered), "Must never emit invalid List():\n$rendered")
        assertFalse(Regex("\\bMap\\(\\)").containsMatchIn(rendered), "Must never emit invalid Map():\n$rendered")

        assertTrue(
            rendered.contains("timeoutMs = settings[\"timeoutMs\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<Long>(it) } ?: 30_000L") ||
                rendered.contains("timeoutMs = settings[\"timeoutMs\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<Long>(it) } ?: 30000L"),
            "Expected Long default value literal:\n$rendered"
        )
        assertTrue(rendered.contains("fallbackLong = settings[\"fallbackLong\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<Long>(it) } ?: 0L"))
        assertTrue(rendered.contains("mode = settings[\"mode\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<RunMode>(it) } ?: RunMode.ACCURATE"))
        assertTrue(rendered.contains("fallbackMode = settings[\"fallbackMode\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<RunMode>(it) } ?: RunMode.FAST"))
        assertTrue(rendered.contains("enabledModes = settings[\"enabledModes\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<Set<RunMode>>(it) } ?: setOf(RunMode.FAST, RunMode.ACCURATE)"))
        assertTrue(rendered.contains("fallbackEnumList = settings[\"fallbackEnumList\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<List<RunMode>>(it) } ?: emptyList()"))
        assertTrue(rendered.contains("tags = settings[\"tags\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<List<String>>(it) } ?: Json.decodeFromJsonElement<List<String>>(Json.parseToJsonElement(\"\"\"[\"a\", \"b\"]\"\"\"))") ||
            rendered.contains("Json.decodeFromJsonElement<List<String>>(Json.parseToJsonElement(\"[\\\"a\\\", \\\"b\\\"]\"))"))
        assertTrue(rendered.contains("weights = settings[\"weights\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<Map<String, Int>>(it) } ?: emptyMap()"))
    }

    @Test
    fun honorsConstructorDefaultsViaLazyDefaultInstanceAndRejectsInvalidZeroArgFallback() {
        val logger = KspTestFakes.RecordingLogger()
        val stringType = KspTestFakes.ksType("kotlin.String")
        val longType = KspTestFakes.ksType("kotlin.Long")

        // Custom class with required constructor param (cannot call CustomConfig())
        val requiredCtor = KspTestFakes.ksFunction(
            name = "<init>",
            parameters = listOf(KspTestFakes.ksValueParameter("host", stringType, hasDefault = false))
        )
        val nonZeroArgClass = KspTestFakes.ksClass(
            packageName = "org.example.mod",
            simpleName = "CustomConfig",
            classKind = ClassKind.CLASS,
            primaryConstructor = requiredCtor
        )
        val nonZeroArgType = KspTestFakes.ksType(nonZeroArgClass)

        val settingsCls = buildSettingsClass(
            name = "CtorDefaultSettings",
            fields = listOf(
                Triple(settingProp("name", stringType, defaultValue = "", required = true), false, stringType),
                Triple(settingProp("maxBytes", longType, defaultValue = "", required = true), true, longType),
                Triple(settingProp("custom", nonZeroArgType, defaultValue = "", required = true), false, nonZeroArgType)
            )
        )

        val rendered = renderModule(listOf(settingsCls), logger = logger)

        assertEquals(emptyList(), logger.errors)
        assertTrue(rendered.contains("val defaultInstance by lazy {"), "Expected lazy defaultInstance:\n$rendered")
        assertTrue(rendered.contains("maxBytes = settings[\"maxBytes\"]?.takeIf { it !is JsonNull }?.let { Json.decodeFromJsonElement<Long>(it) } ?: defaultInstance.maxBytes"))
        assertFalse(rendered.contains("CustomConfig()"), "Must not emit invalid CustomConfig() when no zero-arg ctor exists:\n$rendered")
        assertTrue(
            rendered.contains("throw IllegalArgumentException(\"Missing required plugin setting: custom\")"),
            "Expected IllegalArgumentException fallback for non-zero-arg custom class:\n$rendered"
        )
    }

    @Test
    fun logsErrorsForInvalidNumericOrEnumDefaultValuesWithoutEmittingUncompilableCode() {
        val logger = KspTestFakes.RecordingLogger()
        val modeEnumDecl = KspTestFakes.ksEnum("org.example.mod", "Tier", listOf("BASIC", "PRO"))
        val modeEnumType = KspTestFakes.ksType(modeEnumDecl)
        val longType = KspTestFakes.ksType("kotlin.Long")

        val settingsCls = buildSettingsClass(
            name = "InvalidDefaultSettings",
            fields = listOf(
                Triple(settingProp("badLong", longType, defaultValue = "not_a_number"), false, longType),
                Triple(settingProp("badEnum", modeEnumType, defaultValue = "ENTERPRISE"), false, modeEnumType)
            )
        )

        val rendered = renderModule(listOf(settingsCls), logger = logger)

        assertTrue(logger.errors.any { it.contains("Invalid Long defaultValue 'not_a_number'") })
        assertTrue(logger.errors.any { it.contains("Unknown enum entry 'ENTERPRISE'") })
        assertTrue(rendered.contains("?: 0L"))
        assertTrue(rendered.contains("?: Tier.BASIC"))
    }
}
