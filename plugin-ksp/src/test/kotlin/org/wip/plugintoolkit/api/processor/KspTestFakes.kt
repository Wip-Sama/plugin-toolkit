package org.wip.plugintoolkit.api.processor

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSName
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeArgument
import com.google.devtools.ksp.symbol.KSTypeReference
import com.google.devtools.ksp.symbol.KSValueArgument
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Nullability
import com.google.devtools.ksp.symbol.Origin
import com.google.devtools.ksp.symbol.Variance
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.lang.reflect.Proxy

internal object KspTestFakes {

    class RecordingLogger : KSPLogger {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val infos = mutableListOf<String>()

        override fun error(message: String, symbol: KSNode?) {
            errors.add(message)
        }

        override fun warn(message: String, symbol: KSNode?) {
            warnings.add(message)
        }

        override fun info(message: String, symbol: KSNode?) {
            infos.add(message)
        }

        override fun logging(message: String, symbol: KSNode?) {
            infos.add(message)
        }

        override fun exception(e: Throwable) {
            errors.add(e.message ?: e::class.simpleName.orEmpty())
        }
    }

    data class GeneratedArtifact(
        val dependencies: Dependencies,
        val packageName: String,
        val fileName: String,
        val extensionName: String,
        private val stream: ByteArrayOutputStream
    ) {
        val content: String get() = stream.toString(Charsets.UTF_8)
        val pathKey: String
            get() {
                val pkgPrefix = if (packageName.isBlank()) "" else "${packageName.replace('.', '/')}/"
                val extSuffix = if (extensionName.isBlank()) "" else ".$extensionName"
                return "$pkgPrefix$fileName$extSuffix"
            }
    }

    class RecordingCodeGenerator : CodeGenerator {
        val artifacts = mutableListOf<GeneratedArtifact>()

        override val generatedFile: Collection<File> = emptyList()

        override fun createNewFile(
            dependencies: Dependencies,
            packageName: String,
            fileName: String,
            extensionName: String
        ): OutputStream {
            val baos = ByteArrayOutputStream()
            artifacts.add(GeneratedArtifact(dependencies, packageName, fileName, extensionName, baos))
            return baos
        }

        override fun createNewFileByPath(
            dependencies: Dependencies,
            path: String,
            extensionName: String
        ): OutputStream {
            val baos = ByteArrayOutputStream()
            artifacts.add(GeneratedArtifact(dependencies, "", path, extensionName, baos))
            return baos
        }

        override fun associate(
            sources: List<KSFile>,
            packageName: String,
            fileName: String,
            extensionName: String
        ) = Unit

        override fun associateByPath(
            sources: List<KSFile>,
            path: String,
            extensionName: String
        ) = Unit

        override fun associateWithClasses(
            classes: List<KSClassDeclaration>,
            packageName: String,
            fileName: String,
            extensionName: String
        ) = Unit

        fun findByPath(path: String): GeneratedArtifact? = artifacts.find { it.pathKey == path }
    }

    fun ksName(value: String): KSName {
        val qualifier = if (value.contains('.')) value.substringBeforeLast('.') else ""
        val short = if (value.contains('.')) value.substringAfterLast('.') else value
        return proxyOf(KSName::class.java, mapOf(
            "asString" to value,
            "getQualifier" to qualifier,
            "getShortName" to short,
            "toString" to value
        ))
    }

    fun ksFile(filePath: String, fileName: String = File(filePath).name, packageName: String = "org.example"): KSFile {
        return proxyOf(KSFile::class.java, mapOf(
            "getFilePath" to filePath,
            "getFileName" to fileName,
            "getPackageName" to ksName(packageName),
            "getOrigin" to Origin.KOTLIN,
            "getParent" to null,
            "toString" to "KSFile($filePath)"
        ))
    }

    fun ksValueArgument(name: String, value: Any?): KSValueArgument {
        return proxyOf(KSValueArgument::class.java, mapOf(
            "getName" to ksName(name),
            "getValue" to value,
            "isSpread" to false,
            "getAnnotations" to emptySequence<KSAnnotation>(),
            "getOrigin" to Origin.KOTLIN
        ))
    }

    fun ksAnnotation(qualifiedName: String, args: Map<String, Any?> = emptyMap()): KSAnnotation {
        val pkg = qualifiedName.substringBeforeLast('.', "")
        val simple = qualifiedName.substringAfterLast('.')
        val decl = ksClass(packageName = pkg, simpleName = simple, classKind = ClassKind.ANNOTATION_CLASS)
        val typeRef = ksTypeRef(ksType(decl))
        val valueArgs = args.map { (k, v) -> ksValueArgument(k, v) }
        return proxyOf(KSAnnotation::class.java, mapOf(
            "getAnnotationType" to typeRef,
            "getArguments" to valueArgs,
            "getDefaultArguments" to emptyList<KSValueArgument>(),
            "getShortName" to ksName(simple),
            "getOrigin" to Origin.KOTLIN
        ))
    }

    fun ksTypeRef(resolved: KSType): KSTypeReference {
        return proxyOf(KSTypeReference::class.java, mapOf(
            "resolve" to resolved,
            "getAnnotations" to emptySequence<KSAnnotation>(),
            "getModifiers" to emptySet<Modifier>(),
            "getOrigin" to Origin.KOTLIN
        ))
    }

    fun ksTypeArgument(type: KSType, variance: Variance = Variance.INVARIANT): KSTypeArgument {
        return proxyOf(KSTypeArgument::class.java, mapOf(
            "getType" to ksTypeRef(type),
            "getVariance" to variance,
            "getAnnotations" to emptySequence<KSAnnotation>(),
            "getOrigin" to Origin.KOTLIN
        ))
    }

    fun ksType(
        declaration: KSDeclaration,
        isNullable: Boolean = false,
        arguments: List<KSTypeArgument> = emptyList()
    ): KSType {
        val nullability = if (isNullable) Nullability.NULLABLE else Nullability.NOT_NULL
        return proxyOf(KSType::class.java, mapOf(
            "getDeclaration" to declaration,
            "getArguments" to arguments,
            "getNullability" to nullability,
            "isMarkedNullable" to isNullable,
            "isError" to false,
            "isFunctionType" to false,
            "isSuspendFunctionType" to false,
            "getAnnotations" to emptySequence<KSAnnotation>(),
            "makeNullable" to { ksType(declaration, isNullable = true, arguments = arguments) },
            "makeNotNullable" to { ksType(declaration, isNullable = false, arguments = arguments) },
            "toString" to "${declaration.qualifiedName?.asString()}${if (isNullable) "?" else ""}"
        ))
    }

    fun ksType(
        qualifiedName: String,
        isNullable: Boolean = false,
        arguments: List<KSType> = emptyList()
    ): KSType {
        val pkg = qualifiedName.substringBeforeLast('.', "")
        val simple = qualifiedName.substringAfterLast('.')
        val decl = ksClass(packageName = pkg, simpleName = simple)
        return ksType(
            declaration = decl,
            isNullable = isNullable,
            arguments = arguments.map { ksTypeArgument(it) }
        )
    }

    fun ksValueParameter(
        name: String,
        type: KSType,
        hasDefault: Boolean = false,
        annotations: List<KSAnnotation> = emptyList(),
        isVal: Boolean = false,
        isVar: Boolean = false
    ): KSValueParameter {
        return proxyOf(KSValueParameter::class.java, mapOf(
            "getName" to ksName(name),
            "getType" to ksTypeRef(type),
            "getHasDefault" to hasDefault,
            "getAnnotations" to annotations.asSequence(),
            "isVal" to isVal,
            "isVar" to isVar,
            "isVararg" to false,
            "isNoInline" to false,
            "isCrossInline" to false,
            "getOrigin" to Origin.KOTLIN
        ))
    }

    fun ksProperty(
        name: String,
        type: KSType,
        annotations: List<KSAnnotation> = emptyList(),
        isMutable: Boolean = false,
        modifiers: Set<Modifier> = emptySet(),
        containingFile: KSFile? = null,
        parent: KSNode? = null
    ): KSPropertyDeclaration {
        val propRef = arrayOfNulls<KSNode>(1)
        val prop = proxyOf(KSPropertyDeclaration::class.java, mapOf(
            "getSimpleName" to ksName(name),
            "getType" to ksTypeRef(type),
            "getAnnotations" to annotations.asSequence(),
            "isMutable" to isMutable,
            "getModifiers" to modifiers,
            "getContainingFile" to containingFile,
            "getParent" to { propRef[0] ?: parent },
            "getOrigin" to Origin.KOTLIN
        ))
        propRef[0] = parent
        return prop
    }

    fun ksFunction(
        name: String,
        parameters: List<KSValueParameter> = emptyList(),
        returnType: KSType = ksType("kotlin.Unit"),
        annotations: List<KSAnnotation> = emptyList(),
        modifiers: Set<Modifier> = emptySet(),
        containingFile: KSFile? = null
    ): KSFunctionDeclaration {
        return proxyOf(KSFunctionDeclaration::class.java, mapOf(
            "getSimpleName" to ksName(name),
            "getParameters" to parameters,
            "getReturnType" to ksTypeRef(returnType),
            "getAnnotations" to annotations.asSequence(),
            "getModifiers" to modifiers,
            "getContainingFile" to containingFile,
            "getTypeParameters" to emptyList<Any>(),
            "getOrigin" to Origin.KOTLIN
        ))
    }

    fun ksEnum(
        packageName: String,
        simpleName: String,
        entries: List<String>,
        entryAnnotations: Map<String, List<KSAnnotation>> = emptyMap(),
        containingFile: KSFile? = null
    ): KSClassDeclaration {
        val entryDecls = entries.map { entryName ->
            ksClass(
                packageName = packageName,
                simpleName = entryName,
                classKind = ClassKind.ENUM_ENTRY,
                annotations = entryAnnotations[entryName].orEmpty(),
                containingFile = containingFile
            )
        }
        return ksClass(
            packageName = packageName,
            simpleName = simpleName,
            classKind = ClassKind.ENUM_CLASS,
            declarations = entryDecls,
            containingFile = containingFile
        )
    }

    fun ksClass(
        packageName: String,
        simpleName: String,
        classKind: ClassKind = ClassKind.CLASS,
        annotations: List<KSAnnotation> = emptyList(),
        modifiers: Set<Modifier> = emptySet(),
        primaryConstructor: KSFunctionDeclaration? = null,
        properties: List<KSPropertyDeclaration> = emptyList(),
        functions: List<KSFunctionDeclaration> = emptyList(),
        superTypes: List<KSType> = emptyList(),
        declarations: List<KSDeclaration> = emptyList(),
        containingFile: KSFile? = null,
        parentDeclaration: KSDeclaration? = null
    ): KSClassDeclaration {
        val qualified = if (packageName.isBlank()) simpleName else "$packageName.$simpleName"
        val classHolder = arrayOfNulls<KSClassDeclaration>(1)
        val reParentedProps = properties.map { prop ->
            if (prop.parent != null) prop else reParentProperty(prop, classHolder)
        }
        val allDecls = buildList {
            addAll(declarations)
            addAll(reParentedProps)
            addAll(functions)
            if (primaryConstructor != null) add(primaryConstructor)
        }
        val cls = proxyOf(KSClassDeclaration::class.java, mapOf(
            "getPackageName" to ksName(packageName),
            "getSimpleName" to ksName(simpleName),
            "getQualifiedName" to ksName(qualified),
            "getClassKind" to classKind,
            "getAnnotations" to annotations.asSequence(),
            "getModifiers" to modifiers,
            "getPrimaryConstructor" to primaryConstructor,
            "getAllProperties" to { reParentedProps.asSequence() },
            "getAllFunctions" to { functions.asSequence() },
            "getSuperTypes" to { superTypes.map { ksTypeRef(it) }.asSequence() },
            "getDeclarations" to { allDecls.asSequence() },
            "getContainingFile" to containingFile,
            "getParentDeclaration" to parentDeclaration,
            "getParent" to containingFile,
            "getTypeParameters" to emptyList<Any>(),
            "getOrigin" to Origin.KOTLIN,
            "asStarProjectedType" to { ksType(classHolder[0]!!) },
            "toString" to qualified
        ))
        classHolder[0] = cls
        return cls
    }

    private fun reParentProperty(
        delegate: KSPropertyDeclaration,
        parentHolder: Array<KSClassDeclaration?>
    ): KSPropertyDeclaration {
        return Proxy.newProxyInstance(
            KSPropertyDeclaration::class.java.classLoader,
            arrayOf(KSPropertyDeclaration::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "getParent" -> parentHolder[0]
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                else -> method.invoke(delegate, *(args ?: emptyArray()))
            }
        } as KSPropertyDeclaration
    }

    fun resolver(symbolsByAnnotation: Map<String, List<KSAnnotated>> = emptyMap()): Resolver {
        return Proxy.newProxyInstance(
            Resolver::class.java.classLoader,
            arrayOf(Resolver::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getSymbolsWithAnnotation" -> {
                    val annName = args?.firstOrNull() as? String
                    (symbolsByAnnotation[annName].orEmpty()).asSequence()
                }
                else -> defaultValueForReturnType(method.returnType)
            }
        } as Resolver
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> proxyOf(iface: Class<T>, methods: Map<String, Any?>): T {
        return Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface)
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> (methods["toString"] as? String) ?: "${iface.simpleName}@${System.identityHashCode(proxy)}"
                else -> {
                    if (methods.containsKey(method.name)) {
                        val value = methods[method.name]
                        if (value is Function0<*>) value.invoke() else value
                    } else {
                        defaultValueForReturnType(method.returnType)
                    }
                }
            }
        } as T
    }

    private fun defaultValueForReturnType(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Double::class.javaPrimitiveType -> 0.0
        Float::class.javaPrimitiveType -> 0f
        List::class.java -> emptyList<Any>()
        Set::class.java -> emptySet<Any>()
        Map::class.java -> emptyMap<Any, Any>()
        Sequence::class.java -> emptySequence<Any>()
        else -> null
    }
}
