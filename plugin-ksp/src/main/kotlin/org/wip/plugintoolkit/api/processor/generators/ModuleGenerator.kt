package org.wip.plugintoolkit.api.processor.generators

import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.TypeName
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.asClassName
import com.squareup.kotlinpoet.ksp.toClassName
import com.squareup.kotlinpoet.ksp.toTypeName
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.processor.GeneratorUtils
import org.wip.plugintoolkit.api.processor.GeneratorUtils.hasQualifiedName
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_ILLEGAL_ARGUMENT_EXCEPTION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_JSON
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_JSON_ELEMENT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_JSON_NULL
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_JSON_OBJECT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_JSON_PRIMITIVE
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_KOIN_MODULE
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_MAP
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_ENTRY
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_MODULE_PROVIDER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.MN_DECODE_FROM_JSON_ELEMENT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.MN_KOIN_MODULE
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_SETTING_ANNOTATION

object ModuleGenerator {
    private val CN_JSON_ARRAY = ClassName("kotlinx.serialization.json", "JsonArray")

    private data class ResolvedConstructorArg(
        val paramName: String,
        val localVarName: String,
        val hasCtorDefault: Boolean,
        val usesDefaultInstance: Boolean,
        val omitWhenConstructing: Boolean,
        val expression: CodeBlock?
    )

    fun generateModuleProvider(
        providerName: String,
        packageName: String,
        baseClassName: String,
        entryName: String,
        settingsClasses: List<KSClassDeclaration>,
        classDeclaration: KSClassDeclaration? = null,
        logger: KSPLogger? = null
    ): TypeSpec {
        val settingsMapType = CN_MAP.parameterizedBy(String::class.asClassName(), CN_JSON_ELEMENT)

        val getModuleFunc = FunSpec.builder("getKoinModule")
            .addModifiers(KModifier.OVERRIDE)
            .addParameter("settings", settingsMapType)
            .returns(CN_KOIN_MODULE)
            .addCode("return %M {\n", MN_KOIN_MODULE)

        settingsClasses.forEach { cls ->
            appendSettingsSingleDefinition(getModuleFunc, cls, logger)
        }

        val pluginClassName = ClassName(packageName, baseClassName)
        val pluginCtorBlock = buildPluginInstantiationCodeBlock(pluginClassName, settingsClasses, classDeclaration)
        getModuleFunc.addCode("  single { %L }\n", pluginCtorBlock)
        getModuleFunc.addStatement("  single<%T> { %T(get()) }", CN_PLUGIN_ENTRY, ClassName(packageName, entryName))

        getModuleFunc.addCode("}\n")

        return TypeSpec.classBuilder(providerName)
            .addSuperinterface(CN_PLUGIN_MODULE_PROVIDER)
            .addFunction(getModuleFunc.build())
            .build()
    }

    private fun appendSettingsSingleDefinition(
        funcBuilder: FunSpec.Builder,
        cls: KSClassDeclaration,
        logger: KSPLogger?
    ) {
        val clsName = cls.toClassName()
        val allPropsByName = cls.getAllProperties().associateBy { it.simpleName.asString() }
        val settingPropsByName = allPropsByName.filterValues { prop ->
            prop.annotations.any { ann -> ann.hasQualifiedName(PLUGIN_SETTING_ANNOTATION) }
        }
        val ctorParams = cls.primaryConstructor?.parameters.orEmpty()

        funcBuilder.addCode("  single {\n")

        if (ctorParams.isNotEmpty()) {
            val resolvedArgs = ctorParams.mapIndexed { index, ctorParam ->
                val paramName = ctorParam.name?.asString() ?: "arg$index"
                val localVarName = "arg_$index"
                val prop = settingPropsByName[paramName]

                if (prop != null) {
                    resolveSettingPropertyExpression(
                        paramName = paramName,
                        localVarName = localVarName,
                        hasCtorDefault = ctorParam.hasDefault,
                        prop = prop,
                        logger = logger
                    )
                } else if (ctorParam.hasDefault) {
                    ResolvedConstructorArg(
                        paramName = paramName,
                        localVarName = localVarName,
                        hasCtorDefault = true,
                        usesDefaultInstance = false,
                        omitWhenConstructing = true,
                        expression = null
                    )
                } else {
                    val paramKsType = ctorParam.type.resolve()
                    val paramTypeName = paramKsType.toTypeName()
                    val fallbackExpr = if (paramTypeName.isNullable) {
                        CodeBlock.of("null")
                    } else {
                        buildFallbackDefaultCodeBlock(
                            ksType = paramKsType,
                            nonNullType = paramTypeName.copy(nullable = false),
                            propName = paramName
                        )
                    }
                    ResolvedConstructorArg(
                        paramName = paramName,
                        localVarName = localVarName,
                        hasCtorDefault = false,
                        usesDefaultInstance = false,
                        omitWhenConstructing = false,
                        expression = fallbackExpr
                    )
                }
            }

            val needsDefaultInstance = resolvedArgs.any { it.usesDefaultInstance }
            if (needsDefaultInstance) {
                val nonDefaultedArgs = resolvedArgs.filter { !it.hasCtorDefault && !it.omitWhenConstructing }
                nonDefaultedArgs.forEach { arg ->
                    funcBuilder.addCode("    val %L = %L\n", arg.localVarName, arg.expression)
                }

                funcBuilder.addCode("    val defaultInstance by lazy {\n")
                if (nonDefaultedArgs.isEmpty()) {
                    funcBuilder.addCode("      %T()\n", clsName)
                } else {
                    funcBuilder.addCode("      %T(\n", clsName)
                    nonDefaultedArgs.forEachIndexed { idx, arg ->
                        funcBuilder.addCode("        %L = %L", arg.paramName, arg.localVarName)
                        if (idx < nonDefaultedArgs.size - 1) funcBuilder.addCode(",")
                        funcBuilder.addCode("\n")
                    }
                    funcBuilder.addCode("      )\n")
                }
                funcBuilder.addCode("    }\n")

                val emittedArgs = resolvedArgs.filter { !it.omitWhenConstructing }
                funcBuilder.addCode("    %T(\n", clsName)
                emittedArgs.forEachIndexed { idx, arg ->
                    val valueBlock = if (!arg.hasCtorDefault) {
                        CodeBlock.of("%L", arg.localVarName)
                    } else {
                        arg.expression
                    }
                    funcBuilder.addCode("      %L = %L", arg.paramName, valueBlock)
                    if (idx < emittedArgs.size - 1) funcBuilder.addCode(",")
                    funcBuilder.addCode("\n")
                }
                funcBuilder.addCode("    )")
            } else {
                val emittedArgs = resolvedArgs.filter { !it.omitWhenConstructing }
                if (emittedArgs.isEmpty()) {
                    funcBuilder.addCode("    %T()", clsName)
                } else {
                    funcBuilder.addCode("    %T(\n", clsName)
                    emittedArgs.forEachIndexed { idx, arg ->
                        funcBuilder.addCode("      %L = %L", arg.paramName, arg.expression)
                        if (idx < emittedArgs.size - 1) funcBuilder.addCode(",")
                        funcBuilder.addCode("\n")
                    }
                    funcBuilder.addCode("    )")
                }
            }

            val extraMutableProps = settingPropsByName
                .filterKeys { propName -> ctorParams.none { it.name?.asString() == propName } }
                .values
                .filter { isSetterExternallyAccessible(it) }
            appendMutableBodyPropertyAssignments(funcBuilder, extraMutableProps, logger)
            funcBuilder.addCode("\n")
        } else {
            funcBuilder.addCode("    %T()", clsName)
            val mutableProps = settingPropsByName.values.filter { isSetterExternallyAccessible(it) }
            appendMutableBodyPropertyAssignments(funcBuilder, mutableProps, logger)
            funcBuilder.addCode("\n")
        }

        funcBuilder.addCode("  }\n")
    }

    private fun appendMutableBodyPropertyAssignments(
        funcBuilder: FunSpec.Builder,
        mutableProps: List<KSPropertyDeclaration>,
        logger: KSPLogger?
    ) {
        if (mutableProps.isEmpty()) return
        funcBuilder.addCode(".apply {\n")
        mutableProps.forEach { prop ->
            val propName = prop.simpleName.asString()
            val ksType = prop.type.resolve()
            val typeName = ksType.toTypeName()
            val nonNullType = typeName.copy(nullable = false)
            val ann = prop.annotations.first { it.hasQualifiedName(PLUGIN_SETTING_ANNOTATION) }
            val rawDefaultVal = (ann.arguments.find { it.name?.asString() == "defaultValue" }?.value as? String).orEmpty()
            val isExplicitJsonNullForNullable = typeName.isNullable && rawDefaultVal.trim() == "null"

            if (rawDefaultVal.isNotEmpty() && !isExplicitJsonNullForNullable) {
                val decodePrefix = buildDecodePrefix(propName, ksType, nonNullType)
                val defaultCode = buildAnnotationDefaultCodeBlock(rawDefaultVal, ksType, nonNullType, prop, logger)
                funcBuilder.addCode("      this.%L = %L ?: %L\n", propName, decodePrefix, defaultCode)
            } else {
                // Preserve the property's Kotlin initializer when the setting key is absent.
                val decodeExpr = buildDecodeElementExpression(ksType, nonNullType)
                funcBuilder.addCode(
                    "      settings[%S]?.takeIf { it !is %T }?.let { this.%L = %L }\n",
                    propName,
                    CN_JSON_NULL,
                    propName,
                    decodeExpr
                )
            }
        }
        funcBuilder.addCode("    }")
    }

    private fun resolveSettingPropertyExpression(
        paramName: String,
        localVarName: String,
        hasCtorDefault: Boolean,
        prop: KSPropertyDeclaration,
        logger: KSPLogger?
    ): ResolvedConstructorArg {
        val ksType = prop.type.resolve()
        val typeName = ksType.toTypeName()
        val nonNullType = typeName.copy(nullable = false)
        val ann = prop.annotations.first { it.hasQualifiedName(PLUGIN_SETTING_ANNOTATION) }
        val rawDefaultVal = (ann.arguments.find { it.name?.asString() == "defaultValue" }?.value as? String).orEmpty()

        val decodePrefix = buildDecodePrefix(paramName, ksType, nonNullType)

        val isExplicitJsonNullForNullable = typeName.isNullable && rawDefaultVal.trim() == "null"
        if (rawDefaultVal.isNotEmpty() && !isExplicitJsonNullForNullable) {
            val defaultCode = buildAnnotationDefaultCodeBlock(rawDefaultVal, ksType, nonNullType, prop, logger)
            return ResolvedConstructorArg(
                paramName = paramName,
                localVarName = localVarName,
                hasCtorDefault = hasCtorDefault,
                usesDefaultInstance = false,
                omitWhenConstructing = false,
                expression = CodeBlock.of("%L ?: %L", decodePrefix, defaultCode)
            )
        }

        if (typeName.isNullable) {
            // Omit redundant `?: null` on nullable properties to avoid Kotlin compiler warnings.
            return ResolvedConstructorArg(
                paramName = paramName,
                localVarName = localVarName,
                hasCtorDefault = hasCtorDefault,
                usesDefaultInstance = false,
                omitWhenConstructing = false,
                expression = decodePrefix
            )
        }

        if (hasCtorDefault && isExternallyAccessible(prop)) {
            return ResolvedConstructorArg(
                paramName = paramName,
                localVarName = localVarName,
                hasCtorDefault = true,
                usesDefaultInstance = true,
                omitWhenConstructing = false,
                expression = CodeBlock.of("%L ?: defaultInstance.%L", decodePrefix, paramName)
            )
        }

        val fallbackCode = buildFallbackDefaultCodeBlock(ksType, nonNullType, paramName)
        return ResolvedConstructorArg(
            paramName = paramName,
            localVarName = localVarName,
            hasCtorDefault = false,
            usesDefaultInstance = false,
            omitWhenConstructing = false,
            expression = CodeBlock.of("%L ?: %L", decodePrefix, fallbackCode)
        )
    }

    private fun buildDecodePrefix(paramName: String, ksType: KSType, nonNullType: TypeName): CodeBlock {
        return CodeBlock.of(
            "settings[%S]?.takeIf { it !is %T }?.let { %L }",
            paramName,
            CN_JSON_NULL,
            buildDecodeElementExpression(ksType, nonNullType)
        )
    }

    private fun buildDecodeElementExpression(ksType: KSType, nonNullType: TypeName): CodeBlock {
        val decodeType = GeneratorUtils.resolveSerializableTypeName(ksType, nonNullType)
        return CodeBlock.of("%T.%M<%T>(it)", CN_JSON, MN_DECODE_FROM_JSON_ELEMENT, decodeType)
    }

    private fun isExternallyAccessible(prop: KSPropertyDeclaration): Boolean {
        return Modifier.PRIVATE !in prop.modifiers && Modifier.PROTECTED !in prop.modifiers
    }

    private fun isSetterExternallyAccessible(prop: KSPropertyDeclaration): Boolean {
        if (!prop.isMutable || !isExternallyAccessible(prop)) return false
        val setterModifiers = prop.setter?.modifiers ?: return true
        return Modifier.PRIVATE !in setterModifiers && Modifier.PROTECTED !in setterModifiers
    }

    private fun buildAnnotationDefaultCodeBlock(
        rawDefaultVal: String,
        ksType: KSType,
        nonNullType: TypeName,
        prop: KSPropertyDeclaration,
        logger: KSPLogger?
    ): CodeBlock {
        val decl = ksType.declaration
        val qName = decl.qualifiedName?.asString().orEmpty()
        val trimmed = rawDefaultVal.trim()
        val unquoted = trimmed.removeSurrounding("\"")
        val propName = prop.simpleName.asString()

        return when (qName) {
            "kotlin.String" -> {
                val strVal = try {
                    val parsed = Json.parseToJsonElement(rawDefaultVal)
                    if (parsed is JsonPrimitive && parsed.isString) parsed.content else rawDefaultVal
                } catch (_: Exception) {
                    rawDefaultVal
                }
                CodeBlock.of("%S", strVal)
            }

            "kotlin.Char" -> {
                val strVal = try {
                    val parsed = Json.parseToJsonElement(rawDefaultVal)
                    if (parsed is JsonPrimitive && parsed.isString) parsed.content else rawDefaultVal
                } catch (_: Exception) {
                    rawDefaultVal
                }
                val normalizedCharStr = if (strVal.length == 3 && strVal.startsWith('\'') && strVal.endsWith('\'')) {
                    strVal.substring(1, 2)
                } else {
                    strVal
                }
                if (normalizedCharStr.length == 1) {
                    CodeBlock.of("%S[0]", normalizedCharStr)
                } else {
                    logger?.error("Invalid Char defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                    CodeBlock.of("'\\u0000'")
                }
            }

            "kotlin.Boolean" -> {
                val parsed = unquoted.toBooleanStrictOrNull()
                if (parsed != null) {
                    CodeBlock.of("%L", parsed)
                } else {
                    logger?.error("Invalid Boolean defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                    CodeBlock.of("false")
                }
            }

            "kotlin.Int" -> {
                val parsed = unquoted.toIntOrNull()
                when {
                    parsed == Int.MIN_VALUE -> CodeBlock.of("Int.MIN_VALUE")
                    parsed != null -> CodeBlock.of("%L", parsed)
                    else -> {
                        logger?.error("Invalid Int defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                        CodeBlock.of("0")
                    }
                }
            }

            "kotlin.Long" -> {
                val parsed = unquoted.removeSuffix("L").removeSuffix("l").toLongOrNull()
                when {
                    parsed == Long.MIN_VALUE -> CodeBlock.of("Long.MIN_VALUE")
                    parsed != null -> CodeBlock.of("%LL", parsed)
                    else -> {
                        logger?.error("Invalid Long defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                        CodeBlock.of("0L")
                    }
                }
            }

            "kotlin.Short" -> {
                val parsed = unquoted.toShortOrNull()
                when {
                    parsed != null && parsed < 0 -> CodeBlock.of("(%L).toShort()", parsed.toInt())
                    parsed != null -> CodeBlock.of("%L.toShort()", parsed.toInt())
                    else -> {
                        logger?.error("Invalid Short defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                        CodeBlock.of("0.toShort()")
                    }
                }
            }

            "kotlin.Byte" -> {
                val parsed = unquoted.toByteOrNull()
                when {
                    parsed != null && parsed < 0 -> CodeBlock.of("(%L).toByte()", parsed.toInt())
                    parsed != null -> CodeBlock.of("%L.toByte()", parsed.toInt())
                    else -> {
                        logger?.error("Invalid Byte defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                        CodeBlock.of("0.toByte()")
                    }
                }
            }

            "kotlin.Double" -> {
                val parsed = unquoted.toDoubleOrNull()
                if (parsed != null && parsed.isFinite()) {
                    CodeBlock.of("%L", parsed)
                } else {
                    logger?.error("Invalid Double defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                    CodeBlock.of("0.0")
                }
            }

            "kotlin.Float" -> {
                val parsed = unquoted.removeSuffix("f").removeSuffix("F").toFloatOrNull()
                if (parsed != null && parsed.isFinite()) {
                    CodeBlock.of("%Lf", parsed)
                } else {
                    logger?.error("Invalid Float defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                    CodeBlock.of("0f")
                }
            }

            "kotlinx.serialization.json.JsonElement" -> {
                try {
                    Json.parseToJsonElement(rawDefaultVal)
                    CodeBlock.of("%T.parseToJsonElement(%S)", CN_JSON, rawDefaultVal)
                } catch (_: Exception) {
                    CodeBlock.of("%T(%S)", CN_JSON_PRIMITIVE, rawDefaultVal)
                }
            }

            "kotlinx.serialization.json.JsonObject" -> {
                val parsed = runCatching { Json.parseToJsonElement(rawDefaultVal) }.getOrNull()
                if (parsed is JsonObject) {
                    CodeBlock.of("%T.parseToJsonElement(%S) as %T", CN_JSON, rawDefaultVal, CN_JSON_OBJECT)
                } else {
                    logger?.error("Invalid JsonObject defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                    CodeBlock.of("%T(emptyMap())", CN_JSON_OBJECT)
                }
            }

            "kotlinx.serialization.json.JsonArray" -> {
                val parsed = runCatching { Json.parseToJsonElement(rawDefaultVal) }.getOrNull()
                if (parsed is JsonArray) {
                    CodeBlock.of("%T.parseToJsonElement(%S) as %T", CN_JSON, rawDefaultVal, CN_JSON_ARRAY)
                } else {
                    logger?.error("Invalid JsonArray defaultValue '$rawDefaultVal' on @PluginSetting '$propName'", prop)
                    CodeBlock.of("%T(emptyList())", CN_JSON_ARRAY)
                }
            }

            "kotlinx.serialization.json.JsonPrimitive" -> {
                val parsed = runCatching { Json.parseToJsonElement(rawDefaultVal) }.getOrNull()
                if (parsed is JsonPrimitive) {
                    CodeBlock.of("%T.parseToJsonElement(%S) as %T", CN_JSON, rawDefaultVal, CN_JSON_PRIMITIVE)
                } else {
                    CodeBlock.of("%T(%S)", CN_JSON_PRIMITIVE, rawDefaultVal)
                }
            }

            else -> {
                if (decl is KSClassDeclaration && decl.classKind == ClassKind.ENUM_CLASS) {
                    buildEnumDefaultCodeBlock(decl, unquoted, prop, logger)
                } else if (GeneratorUtils.isCollectionOfEnum(ksType)) {
                    buildEnumCollectionDefaultCodeBlock(qName, ksType, rawDefaultVal, prop, logger)
                } else {
                    val parsed = try {
                        Json.parseToJsonElement(rawDefaultVal)
                    } catch (e: Exception) {
                        logger?.error(
                            "Invalid JSON defaultValue '$rawDefaultVal' on @PluginSetting '$propName': ${e.message}",
                            prop
                        )
                        return buildFallbackDefaultCodeBlock(ksType, nonNullType, propName)
                    }

                    val expectsArray = GeneratorUtils.isCollectionOrIterable(ksType)
                    val expectsObject = qName == "kotlin.collections.Map" || qName == "kotlin.collections.MutableMap"
                    if (expectsArray && parsed !is JsonArray) {
                        logger?.error(
                            "Expected JSON array defaultValue for collection @PluginSetting '$propName', got '$rawDefaultVal'",
                            prop
                        )
                        return buildFallbackDefaultCodeBlock(ksType, nonNullType, propName)
                    }
                    if (expectsObject && parsed !is JsonObject) {
                        logger?.error(
                            "Expected JSON object defaultValue for map @PluginSetting '$propName', got '$rawDefaultVal'",
                            prop
                        )
                        return buildFallbackDefaultCodeBlock(ksType, nonNullType, propName)
                    }

                    val decodeType = GeneratorUtils.resolveSerializableTypeName(ksType, nonNullType)
                    CodeBlock.of(
                        "%T.%M<%T>(%T.parseToJsonElement(%S))",
                        CN_JSON,
                        MN_DECODE_FROM_JSON_ELEMENT,
                        decodeType,
                        CN_JSON,
                        rawDefaultVal
                    )
                }
            }
        }
    }

    private fun buildEnumDefaultCodeBlock(
        enumDecl: KSClassDeclaration,
        targetEntryName: String,
        prop: KSPropertyDeclaration,
        logger: KSPLogger?
    ): CodeBlock {
        val enumClassName = enumDecl.toClassName()
        val entries = getEnumEntryNames(enumDecl)
        val exactMatch = entries.firstOrNull { it == targetEntryName }
            ?: entries.firstOrNull { it.equals(targetEntryName, ignoreCase = true) }

        return when {
            exactMatch != null -> CodeBlock.of("%T.%L", enumClassName, exactMatch)
            entries.isNotEmpty() -> {
                logger?.error(
                    "Unknown enum entry '$targetEntryName' for '${enumDecl.simpleName.asString()}' on @PluginSetting '${prop.simpleName.asString()}'",
                    prop
                )
                CodeBlock.of("%T.%L", enumClassName, entries.first())
            }
            else -> CodeBlock.of("enumValues<%T>().first()", enumClassName)
        }
    }

    private fun buildEnumCollectionDefaultCodeBlock(
        collectionQualifiedName: String,
        ksType: KSType,
        rawDefaultVal: String,
        prop: KSPropertyDeclaration,
        logger: KSPLogger?
    ): CodeBlock {
        val elemDecl = ksType.arguments.firstOrNull()?.type?.resolve()?.declaration as? KSClassDeclaration
            ?: return buildEmptyCollectionCodeBlock(collectionQualifiedName)
        val elemClassName = elemDecl.toClassName()
        val validEntries = getEnumEntryNames(elemDecl)

        val rawTokens = try {
            when (val parsed = Json.parseToJsonElement(rawDefaultVal)) {
                is JsonArray -> parsed.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
                is JsonPrimitive -> parsed.content.split(',').map { it.trim().removeSurrounding("\"") }
                else -> emptyList()
            }
        } catch (_: Exception) {
            rawDefaultVal.trim()
                .removeSurrounding("[", "]")
                .split(',')
                .map { it.trim().removeSurrounding("\"") }
        }.filter { it.isNotEmpty() }

        val matchedEntries = rawTokens.mapNotNull { token ->
            val match = validEntries.firstOrNull { it == token }
                ?: validEntries.firstOrNull { it.equals(token, ignoreCase = true) }
            if (match == null) {
                logger?.error(
                    "Unknown enum entry '$token' for '${elemDecl.simpleName.asString()}' on @PluginSetting '${prop.simpleName.asString()}'",
                    prop
                )
            }
            match
        }

        if (matchedEntries.isEmpty()) {
            return buildEmptyCollectionCodeBlock(collectionQualifiedName)
        }

        val factoryName = when (collectionQualifiedName) {
            "kotlin.collections.Set" -> "setOf"
            "kotlin.collections.MutableSet" -> "mutableSetOf"
            "kotlin.collections.MutableList",
            "kotlin.collections.MutableCollection" -> "mutableListOf"
            else -> "listOf"
        }

        val builder = CodeBlock.builder()
        builder.add("%L(", factoryName)
        matchedEntries.forEachIndexed { idx, entryName ->
            builder.add("%T.%L", elemClassName, entryName)
            if (idx < matchedEntries.size - 1) builder.add(", ")
        }
        builder.add(")")
        return builder.build()
    }

    private fun buildFallbackDefaultCodeBlock(
        ksType: KSType,
        nonNullType: TypeName,
        propName: String
    ): CodeBlock {
        val decl = ksType.declaration
        val qName = decl.qualifiedName?.asString().orEmpty()

        return when (qName) {
            "kotlin.String" -> CodeBlock.of("%S", "")
            "kotlin.Char" -> CodeBlock.of("'\\u0000'")
            "kotlin.Boolean" -> CodeBlock.of("false")
            "kotlin.Int" -> CodeBlock.of("0")
            "kotlin.Long" -> CodeBlock.of("0L")
            "kotlin.Short" -> CodeBlock.of("0.toShort()")
            "kotlin.Byte" -> CodeBlock.of("0.toByte()")
            "kotlin.Double" -> CodeBlock.of("0.0")
            "kotlin.Float" -> CodeBlock.of("0f")
            "kotlin.collections.List",
            "kotlin.collections.Collection",
            "kotlin.collections.Iterable",
            "kotlin.collections.MutableList",
            "kotlin.collections.MutableCollection",
            "kotlin.collections.Set",
            "kotlin.collections.MutableSet" -> buildEmptyCollectionCodeBlock(qName)
            "kotlin.collections.Map" -> CodeBlock.of("emptyMap()")
            "kotlin.collections.MutableMap" -> CodeBlock.of("mutableMapOf()")
            "kotlinx.serialization.json.JsonElement",
            "kotlinx.serialization.json.JsonNull" -> CodeBlock.of("%T", CN_JSON_NULL)
            "kotlinx.serialization.json.JsonObject" -> CodeBlock.of("%T(emptyMap())", CN_JSON_OBJECT)
            "kotlinx.serialization.json.JsonArray" -> CodeBlock.of("%T(emptyList())", CN_JSON_ARRAY)
            else -> {
                if (decl is KSClassDeclaration) {
                    when {
                        decl.classKind == ClassKind.ENUM_CLASS -> {
                            val enumClassName = decl.toClassName()
                            val firstEntry = getEnumEntryNames(decl).firstOrNull()
                            if (firstEntry != null) {
                                CodeBlock.of("%T.%L", enumClassName, firstEntry)
                            } else {
                                CodeBlock.of("enumValues<%T>().first()", enumClassName)
                            }
                        }

                        decl.classKind == ClassKind.OBJECT -> CodeBlock.of("%T", decl.toClassName())

                        canInvokeZeroArgConstructor(decl) -> CodeBlock.of("%T()", nonNullType)

                        else -> CodeBlock.of(
                            "throw %T(%S)",
                            CN_ILLEGAL_ARGUMENT_EXCEPTION,
                            "Missing required plugin setting: $propName"
                        )
                    }
                } else {
                    CodeBlock.of(
                        "throw %T(%S)",
                        CN_ILLEGAL_ARGUMENT_EXCEPTION,
                        "Missing required plugin setting: $propName"
                    )
                }
            }
        }
    }

    private fun buildEmptyCollectionCodeBlock(collectionQualifiedName: String): CodeBlock {
        return when (collectionQualifiedName) {
            "kotlin.collections.Set" -> CodeBlock.of("emptySet()")
            "kotlin.collections.MutableSet" -> CodeBlock.of("mutableSetOf()")
            "kotlin.collections.MutableList",
            "kotlin.collections.MutableCollection" -> CodeBlock.of("mutableListOf()")
            else -> CodeBlock.of("emptyList()")
        }
    }

    private fun getEnumEntryNames(enumDecl: KSClassDeclaration): List<String> {
        return enumDecl.declarations
            .filterIsInstance<KSClassDeclaration>()
            .filter { it.classKind == ClassKind.ENUM_ENTRY }
            .map { it.simpleName.asString() }
            .toList()
    }

    private fun canInvokeZeroArgConstructor(decl: KSClassDeclaration): Boolean {
        if (decl.classKind != ClassKind.CLASS) return false
        if (decl.modifiers.contains(Modifier.ABSTRACT) || decl.modifiers.contains(Modifier.SEALED)) return false

        val primaryCtor = decl.primaryConstructor
        if (primaryCtor != null && primaryCtor.parameters.all { it.hasDefault }) {
            return true
        }
        return decl.declarations
            .filterIsInstance<KSFunctionDeclaration>()
            .any { it.simpleName.asString() == "<init>" && it.parameters.all { param -> param.hasDefault } }
    }

    private fun buildPluginInstantiationCodeBlock(
        pluginClassName: ClassName,
        settingsClasses: List<KSClassDeclaration>,
        classDeclaration: KSClassDeclaration?
    ): CodeBlock {
        val pluginCtor = classDeclaration?.primaryConstructor
        if (pluginCtor == null) {
            val positionalArgs = settingsClasses.joinToString(", ") { "get()" }
            return CodeBlock.of("%T($positionalArgs)", pluginClassName)
        }

        val registeredSettingsNames = settingsClasses.mapNotNull { it.qualifiedName?.asString() }.toSet()
        val namedBindings = mutableListOf<String>()
        pluginCtor.parameters.forEach { param ->
            val paramName = param.name?.asString()
            val paramQualifiedType = param.type.resolve().declaration.qualifiedName?.asString()
            val isRegisteredSetting = paramQualifiedType != null && paramQualifiedType in registeredSettingsNames

            if (isRegisteredSetting || !param.hasDefault) {
                if (paramName != null) {
                    namedBindings.add("$paramName = get()")
                } else {
                    namedBindings.add("get()")
                }
            }
        }
        return CodeBlock.of("%T(${namedBindings.joinToString(", ")})", pluginClassName)
    }
}
