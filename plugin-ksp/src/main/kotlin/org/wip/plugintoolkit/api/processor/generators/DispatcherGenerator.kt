package org.wip.plugintoolkit.api.processor.generators

import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.LambdaTypeName
import com.squareup.kotlinpoet.ParameterSpec
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.asClassName
import com.squareup.kotlinpoet.ksp.toTypeName
import org.wip.plugintoolkit.api.processor.GeneratorUtils
import org.wip.plugintoolkit.api.processor.GeneratorUtils.hasQualifiedName
import org.wip.plugintoolkit.api.processor.ProcessorConstants
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CAPABILITY_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_BOOLEAN
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_DATA_PROCESSOR
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_EXECUTION_RESULT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_ILLEGAL_ARGUMENT_EXCEPTION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_JSON
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_JSON_ELEMENT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_JSON_NULL
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_MAP
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_ACTION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_CONTEXT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_REQUEST
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_RESPONSE
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_RESULT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.INTERACTIVE_TOOL_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.MN_BUILD_JSON_OBJECT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.MN_DECODE_FROM_JSON_ELEMENT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.MN_ENCODE_FROM_JSON_ELEMENT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.MN_JSON_PUT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PARAMETER_GROUP_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_LOCKS_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.RESUME_STATE_ANNOTATION

object DispatcherGenerator {
    fun generateDispatcherClass(
        dispatcherName: String,
        packageName: String,
        baseClassName: String,
        functions: List<KSFunctionDeclaration>,
        actions: List<KSFunctionDeclaration>,
        classDeclaration: KSClassDeclaration
    ): TypeSpec {
        val processorClassName = ClassName(packageName, baseClassName)
        val dispatcherType = TypeSpec.classBuilder(dispatcherName)
            .addSuperinterface(CN_DATA_PROCESSOR)
            .primaryConstructor(
                FunSpec.constructorBuilder()
                    .addParameter("processor", processorClassName)
                    .build()
            )
            .addProperty(
                PropertySpec.builder("processor", processorClassName)
                    .initializer("processor")
                    .addModifiers(KModifier.PRIVATE)
                    .build()
            )
            .addProperty(
                PropertySpec.builder("isDebug", Boolean::class)
                    .mutable(true)
                    .initializer("false")
                    .addModifiers(KModifier.PRIVATE)
                    .build()
            )
            .addFunction(
                FunSpec.builder("setDebug")
                    .addModifiers(KModifier.OVERRIDE)
                    .addParameter("isDebug", Boolean::class)
                    .addStatement("this.isDebug = isDebug")
                    .build()
            )

        val mapType = CN_MAP.parameterizedBy(
            String::class.asClassName(),
            LambdaTypeName.get(
                parameters = listOf(ParameterSpec.unnamed(CN_PLUGIN_REQUEST), ParameterSpec.unnamed(CN_PLUGIN_CONTEXT)),
                returnType = CN_EXECUTION_RESULT
            ).copy(suspending = true)
        )

        val mapCode = CodeBlock.builder()
        mapCode.add("mapOf(\n")
        mapCode.indent()

        functions.forEachIndexed { index, func ->
            val capAnn = func.annotations.first {
                it.hasQualifiedName(CAPABILITY_ANNOTATION) || it.hasQualifiedName(INTERACTIVE_TOOL_ANNOTATION)
            }
            val capName = capAnn.arguments.find { it.name?.asString() == "name" }?.value as String
            val methodName = func.simpleName.asString()

            mapCode.add("%S to { request, context ->\n", capName.lowercase())
            mapCode.indent()
            mapCode.add("val result = processor.%L(\n", methodName)
            mapCode.indent()

            val paramsList = func.parameters
            paramsList.forEachIndexed { pIndex, param ->
                val paramName = param.name?.asString() ?: ""
                val resolvedParamType = param.type.resolve()
                val paramType = resolvedParamType.toTypeName()
                val decodeType = GeneratorUtils.resolveSerializableTypeName(resolvedParamType, paramType)
                val isNullable = resolvedParamType.isMarkedNullable
                val infraAccess = ProcessorConstants.resolveInfrastructureContextAccess(paramType)

                when {
                    infraAccess != null -> {
                        mapCode.add("%L", infraAccess)
                    }

                    param.annotations.any { it.hasQualifiedName(RESUME_STATE_ANNOTATION) } -> {
                        val pName = param.name?.asString() ?: "resumeState"
                        mapCode.add(
                            "(request.resumeState ?: request.parameters[%S])?.let { %T.%M<%T>(it) }",
                            pName,
                            CN_JSON,
                            MN_DECODE_FROM_JSON_ELEMENT,
                            decodeType
                        )
                    }

                    param.annotations.any { it.hasQualifiedName(PARAMETER_GROUP_ANNOTATION) } ||
                            (resolvedParamType.declaration.annotations.any { it.hasQualifiedName(PARAMETER_GROUP_ANNOTATION) }) -> {
                        val groupAnn = param.annotations.find { it.hasQualifiedName(PARAMETER_GROUP_ANNOTATION) }
                            ?: resolvedParamType.declaration.annotations.find { it.hasQualifiedName(PARAMETER_GROUP_ANNOTATION) }
                        val prefix = groupAnn?.arguments?.find { it.name?.asString() == "prefix" }?.value as? String ?: ""
                        val groupBlock = GeneratorUtils.generateDispatcherGroupJson(resolvedParamType, prefix)
                        if (isNullable) {
                            mapCode.add(
                                "%L.let { obj -> if (obj.isEmpty()) null else %T.%M<%T>(obj) }",
                                groupBlock,
                                CN_JSON,
                                MN_DECODE_FROM_JSON_ELEMENT,
                                decodeType
                            )
                        } else {
                            mapCode.add(
                                "%L.let { %T.%M<%T>(it) }",
                                groupBlock,
                                CN_JSON,
                                MN_DECODE_FROM_JSON_ELEMENT,
                                decodeType
                            )
                        }
                    }

                    isNullable -> {
                        mapCode.add(
                            "request.parameters[%S]?.takeIf { it !is %T }?.let { %T.%M<%T>(it) }",
                            paramName,
                            CN_JSON_NULL,
                            CN_JSON,
                            MN_DECODE_FROM_JSON_ELEMENT,
                            decodeType
                        )
                    }

                    paramType == CN_BOOLEAN -> {
                        mapCode.add(
                            "request.parameters[%S]?.takeIf { it !is %T }?.let { %T.%M<%T>(it) } ?: false",
                            paramName,
                            CN_JSON_NULL,
                            CN_JSON,
                            MN_DECODE_FROM_JSON_ELEMENT,
                            decodeType
                        )
                    }

                    else -> {
                        mapCode.add(
                            "request.parameters[%S]?.takeIf { it !is %T }?.let { %T.%M<%T>(it) } ?: throw %T(%S)",
                            paramName,
                            CN_JSON_NULL,
                            CN_JSON,
                            MN_DECODE_FROM_JSON_ELEMENT,
                            decodeType,
                            CN_ILLEGAL_ARGUMENT_EXCEPTION,
                            "Missing mandatory parameter: $paramName"
                        )
                    }
                }
                if (pIndex < paramsList.size - 1) mapCode.add(",\n") else mapCode.add("\n")
            }
            mapCode.unindent()
            mapCode.add(")\n")

            val returnType = func.returnType?.resolve()?.toTypeName()
            if (returnType == CN_EXECUTION_RESULT) {
                mapCode.add("result\n")
            } else {
                val outputs = GeneratorUtils.getCapabilityOutputs(func)
                if (outputs.size > 1) {
                    mapCode.add("val jsonResult = %M {\n", MN_BUILD_JSON_OBJECT)
                    mapCode.indent()
                    outputs.forEach { out ->
                        mapCode.add(
                            "%M(%S, %T.%M(result.%L))\n",
                            MN_JSON_PUT,
                            out.name,
                            CN_JSON,
                            MN_ENCODE_FROM_JSON_ELEMENT,
                            out.originalName
                        )
                    }
                    mapCode.unindent()
                    mapCode.add("}\n")
                    mapCode.add(
                        "%T.Success(%T(result = jsonResult, metadata = mapOf(\"status\" to \"success\")))\n",
                        CN_EXECUTION_RESULT,
                        CN_PLUGIN_RESPONSE
                    )
                } else if (outputs.size == 1 && outputs.first().name != "result") {
                    mapCode.add("val jsonResult = %M {\n", MN_BUILD_JSON_OBJECT)
                    mapCode.indent()
                    mapCode.add(
                        "%M(%S, %T.%M(result))\n",
                        MN_JSON_PUT,
                        outputs.first().name,
                        CN_JSON,
                        MN_ENCODE_FROM_JSON_ELEMENT
                    )
                    mapCode.unindent()
                    mapCode.add("}\n")
                    mapCode.add(
                        "%T.Success(%T(result = jsonResult, metadata = mapOf(\"status\" to \"success\")))\n",
                        CN_EXECUTION_RESULT,
                        CN_PLUGIN_RESPONSE
                    )
                } else {
                    mapCode.add(
                        "%T.Success(%T(result = %T.%M(result), metadata = mapOf(\"status\" to \"success\")))\n",
                        CN_EXECUTION_RESULT,
                        CN_PLUGIN_RESPONSE,
                        CN_JSON,
                        MN_ENCODE_FROM_JSON_ELEMENT
                    )
                }
            }
            mapCode.unindent()
            mapCode.add("}")
            if (index < functions.size - 1) mapCode.add(",\n") else mapCode.add("\n")
        }

        mapCode.unindent()
        mapCode.add(")\n")

        dispatcherType.addProperty(
            PropertySpec.builder("handlers", mapType)
                .initializer(mapCode.build())
                .addModifiers(KModifier.PRIVATE)
                .build()
        )

        val processFunc = FunSpec.builder("process")
            .addModifiers(KModifier.OVERRIDE, KModifier.SUSPEND)
            .addParameter("request", CN_PLUGIN_REQUEST)
            .addParameter("context", CN_PLUGIN_CONTEXT)
            .returns(CN_EXECUTION_RESULT)
            .beginControlFlow("return try")
            .addStatement(
                "val handler = handlers[request.method.lowercase()] ?: throw %T(%S)",
                CN_ILLEGAL_ARGUMENT_EXCEPTION,
                "Unknown method: \${request.method}"
            )
            .addStatement("handler(request, context)")
            .nextControlFlow("catch (e: Exception)")
            .addStatement("%T.Error(e.message ?: \"Unknown error\", e)", CN_EXECUTION_RESULT)
            .endControlFlow()

        dispatcherType.addFunction(processFunc.build())

        // RunAction
        val paramsMapType = CN_MAP.parameterizedBy(String::class.asClassName(), CN_JSON_ELEMENT)
        val actionMapType = CN_MAP.parameterizedBy(
            String::class.asClassName(),
            LambdaTypeName.get(
                parameters = listOf(ParameterSpec.unnamed(paramsMapType), ParameterSpec.unnamed(CN_PLUGIN_CONTEXT)),
                returnType = CN_RESULT.parameterizedBy(Unit::class.asClassName())
            ).copy(suspending = true)
        )

        val actionMapCode = CodeBlock.builder()
        actionMapCode.add("mapOf(\n")
        actionMapCode.indent()
        actions.forEachIndexed { index, func ->
            val methodName = func.simpleName.asString()
            actionMapCode.add("%S to { actionParams, context ->\n", methodName.lowercase())
            actionMapCode.indent()
            actionMapCode.add("runCatching {\n")
            actionMapCode.indent()

            val argExprs = mutableListOf<CodeBlock>()
            func.parameters.forEach { param ->
                val paramName = param.name?.asString() ?: ""
                val resolvedParamType = param.type.resolve()
                val paramType = resolvedParamType.toTypeName()
                val decodeType = GeneratorUtils.resolveSerializableTypeName(resolvedParamType, paramType)
                val isNullable = resolvedParamType.isMarkedNullable
                val hasDefault = param.hasDefault
                val infraAccess = ProcessorConstants.resolveInfrastructureContextAccess(paramType)

                if (infraAccess != null) {
                    argExprs.add(CodeBlock.of("%L", infraAccess))
                } else if (isNullable) {
                    argExprs.add(
                        CodeBlock.of(
                            "actionParams[%S]?.takeIf { it !is %T }?.let { %T.%M<%T>(it) }",
                            paramName,
                            CN_JSON_NULL,
                            CN_JSON,
                            MN_DECODE_FROM_JSON_ELEMENT,
                            decodeType
                        )
                    )
                } else if (hasDefault) {
                    argExprs.add(
                        CodeBlock.of(
                            "actionParams[%S]?.takeIf { it !is %T }?.let { %T.%M<%T>(it) }",
                            paramName,
                            CN_JSON_NULL,
                            CN_JSON,
                            MN_DECODE_FROM_JSON_ELEMENT,
                            decodeType.copy(nullable = false)
                        )
                    )
                } else if (paramType == CN_BOOLEAN) {
                    argExprs.add(
                        CodeBlock.of(
                            "actionParams[%S]?.takeIf { it !is %T }?.let { %T.%M<%T>(it) } ?: false",
                            paramName,
                            CN_JSON_NULL,
                            CN_JSON,
                            MN_DECODE_FROM_JSON_ELEMENT,
                            decodeType
                        )
                    )
                } else {
                    argExprs.add(
                        CodeBlock.of(
                            "actionParams[%S]?.takeIf { it !is %T }?.let { %T.%M<%T>(it) } ?: throw %T(%S)",
                            paramName,
                            CN_JSON_NULL,
                            CN_JSON,
                            MN_DECODE_FROM_JSON_ELEMENT,
                            decodeType,
                            CN_ILLEGAL_ARGUMENT_EXCEPTION,
                            "Missing required action parameter: $paramName"
                        )
                    )
                }
            }

            val argsBlock = CodeBlock.builder()
            argExprs.forEachIndexed { aIdx, expr ->
                argsBlock.add(expr)
                if (aIdx < argExprs.size - 1) argsBlock.add(", ")
            }

            actionMapCode.add("processor.%L(%L)\n", methodName, argsBlock.build())
            actionMapCode.unindent()
            actionMapCode.add("}\n")
            actionMapCode.unindent()
            actionMapCode.add("}")
            if (index < actions.size - 1) actionMapCode.add(",\n") else actionMapCode.add("\n")
        }
        actionMapCode.unindent()
        actionMapCode.add(")\n")

        dispatcherType.addProperty(
            PropertySpec.builder("actionHandlers", actionMapType)
                .initializer(actionMapCode.build())
                .addModifiers(KModifier.PRIVATE)
                .build()
        )

        val runActionFunc = FunSpec.builder("runAction")
            .addModifiers(KModifier.OVERRIDE, KModifier.SUSPEND)
            .addParameter("action", CN_PLUGIN_ACTION)
            .addParameter("parameters", paramsMapType)
            .addParameter("context", CN_PLUGIN_CONTEXT)
            .returns(CN_RESULT.parameterizedBy(Unit::class.asClassName()))
            .addStatement(
                "val handler = actionHandlers[action.functionName.lowercase()] ?: return %T.failure(%T(%S))",
                CN_RESULT,
                CN_ILLEGAL_ARGUMENT_EXCEPTION,
                "Unknown action: \${action.functionName}"
            )
            .addStatement("return handler(parameters, context)")

        dispatcherType.addFunction(runActionFunc.build())

        val checkLocksFunction = classDeclaration.getAllFunctions()
            .find { func -> func.annotations.any { it.hasQualifiedName(PLUGIN_LOCKS_ANNOTATION) } }

        val checkLocksFunc = FunSpec.builder("refreshLocks")
            .addModifiers(KModifier.OVERRIDE, KModifier.SUSPEND)
            .addParameter("context", CN_PLUGIN_CONTEXT)
            .returns(CN_MAP.parameterizedBy(String::class.asClassName(), Boolean::class.asClassName()))

        if (checkLocksFunction != null) {
            val callArgs = checkLocksFunction.parameters.joinToString(", ") { param ->
                val paramType = param.type.resolve().toTypeName()
                ProcessorConstants.resolveInfrastructureContextAccess(paramType)
                    ?: (param.name?.asString() ?: "context")
            }
            checkLocksFunc.addStatement("return processor.%L(%L)", checkLocksFunction.simpleName.asString(), callArgs)
        } else {
            checkLocksFunc.addStatement("return emptyMap()")
        }

        dispatcherType.addFunction(checkLocksFunc.build())

        return dispatcherType.build()
    }
}
