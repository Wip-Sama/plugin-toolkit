package org.wip.plugintoolkit.api.processor.generators

import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.asClassName
import com.squareup.kotlinpoet.ksp.toTypeName
import org.wip.plugintoolkit.api.processor.GeneratorUtils.hasQualifiedName
import org.wip.plugintoolkit.api.processor.ProcessorConstants
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_DATA_PROCESSOR
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_INTERACTIVE_UI_PROCESSOR
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_MANIFEST_LOADER
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_CONTEXT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_ENTRY
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_PLUGIN_MANIFEST
import org.wip.plugintoolkit.api.processor.ProcessorConstants.CN_RESULT
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_LOAD_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_SETUP_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_UPDATE_ANNOTATION
import org.wip.plugintoolkit.api.processor.ProcessorConstants.PLUGIN_VALIDATE_ANNOTATION

object EntryGenerator {
    private val INTERACTIVE_PROCESSOR_QUALIFIED_NAME = CN_INTERACTIVE_UI_PROCESSOR.canonicalName

    fun generateEntryClass(
        entryName: String,
        packageName: String,
        baseClassName: String,
        dispatcherName: String,
        classDeclaration: KSClassDeclaration
    ): TypeSpec {
        val processorClassName = ClassName(packageName, baseClassName)
        val dispatcherClassName = ClassName(packageName, dispatcherName)

        val entryType = TypeSpec.classBuilder(entryName)
            .addSuperinterface(CN_PLUGIN_ENTRY)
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
                PropertySpec.builder("dispatcher", dispatcherClassName)
                    .initializer("%T(processor)", dispatcherClassName)
                    .addModifiers(KModifier.PRIVATE)
                    .build()
            )
            .addProperty(
                PropertySpec.builder("cachedManifest", CN_PLUGIN_MANIFEST)
                    .addModifiers(KModifier.PRIVATE)
                    .delegate("lazy { %T.loadFromResources(this::class.java) }", CN_MANIFEST_LOADER)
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
                FunSpec.builder("getProcessor")
                    .addModifiers(KModifier.OVERRIDE)
                    .returns(CN_RESULT.parameterizedBy(CN_DATA_PROCESSOR))
                    .addStatement("return Result.success(dispatcher)")
                    .build()
            )
            .addFunction(
                FunSpec.builder("getManifest")
                    .addModifiers(KModifier.OVERRIDE)
                    .returns(CN_RESULT.parameterizedBy(CN_PLUGIN_MANIFEST))
                    .addStatement("return runCatching { cachedManifest }")
                    .build()
            )
            .addFunction(
                FunSpec.builder("setDebug")
                    .addModifiers(KModifier.OVERRIDE)
                    .addParameter("isDebug", Boolean::class)
                    .addStatement("this.isDebug = isDebug")
                    .addStatement("dispatcher.setDebug(isDebug)")
                    .build()
            )
            .addFunction(
                FunSpec.builder("shutdown")
                    .addModifiers(KModifier.OVERRIDE)
                    .build()
            )

        val implementsInteractive = classDeclaration.superTypes.any {
            it.resolve().declaration.qualifiedName?.asString() == INTERACTIVE_PROCESSOR_QUALIFIED_NAME
        }
        if (implementsInteractive) {
            entryType.addFunction(
                FunSpec.builder("getInteractiveProcessor")
                    .addModifiers(KModifier.OVERRIDE)
                    .returns(CN_RESULT.parameterizedBy(CN_INTERACTIVE_UI_PROCESSOR).copy(nullable = true))
                    .addStatement("return Result.success(processor)")
                    .build()
            )
        }

        val allFunctions = classDeclaration.getAllFunctions().toList()
        val loadFunction = allFunctions.find { func ->
            func.annotations.any { ann -> ann.hasQualifiedName(PLUGIN_LOAD_ANNOTATION) }
        }
        val setupFunction = allFunctions.find { func ->
            func.annotations.any { ann -> ann.hasQualifiedName(PLUGIN_SETUP_ANNOTATION) }
        }
        val validateFunction = allFunctions.find { func ->
            func.annotations.any { ann -> ann.hasQualifiedName(PLUGIN_VALIDATE_ANNOTATION) }
        }
        val updateFunction = allFunctions.find { func ->
            func.annotations.any { ann -> ann.hasQualifiedName(PLUGIN_UPDATE_ANNOTATION) }
        }

        entryType.addFunction(buildLifecycleFunction("performLoad", loadFunction))
        entryType.addFunction(buildLifecycleFunction("performSetup", setupFunction))
        entryType.addFunction(buildLifecycleFunction("validate", validateFunction))
        entryType.addFunction(buildLifecycleFunction("performUpdate", updateFunction))

        return entryType.build()
    }

    private fun buildLifecycleFunction(
        methodName: String,
        targetFunction: KSFunctionDeclaration?
    ): FunSpec {
        val builder = FunSpec.builder(methodName)
            .addModifiers(KModifier.OVERRIDE, KModifier.SUSPEND)
            .addParameter("context", CN_PLUGIN_CONTEXT)
            .returns(CN_RESULT.parameterizedBy(Unit::class.asClassName()))

        if (targetFunction != null) {
            val callArgs = targetFunction.parameters.joinToString(", ") { param ->
                val paramType = param.type.resolve().toTypeName()
                ProcessorConstants.resolveInfrastructureContextAccess(paramType)
                    ?: (param.name?.asString() ?: "")
            }
            builder.addStatement("return processor.${targetFunction.simpleName.asString()}($callArgs)")
        } else {
            builder.addStatement("return Result.success(Unit)")
        }
        return builder.build()
    }
}
