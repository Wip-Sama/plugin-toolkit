package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.core.DefaultSystemConfig
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.flows.logic.PathPatternResolver
import org.wip.plugintoolkit.features.flows.logic.SystemNodesRegistry
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path as NioPath
import kotlin.random.Random

object FlowTypeInferenceCache {
    private val mutex = Mutex()
    private val cache = mutableMapOf<Int, Map<Pair<Long, String>, DataType>>()

    suspend fun getOrCreate(
        flow: Flow,
        compute: suspend () -> Map<Pair<Long, String>, DataType>
    ): Map<Pair<Long, String>, DataType> {
        val key = flow.hashCode()
        mutex.withLock {
            val cached = cache[key]
            if (cached != null) return cached
            val computed = compute()
            cache[key] = computed
            return computed
        }
    }
}

fun toJsonElement(value: Any?): JsonElement {
    return when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to toJsonElement(it.value) })
        is Iterable<*> -> JsonArray(value.map { toJsonElement(it) })
        is Array<*> -> JsonArray(value.map { toJsonElement(it) })
        else -> JsonPrimitive(value.toString())
    }
}

fun fromJsonElement(je: JsonElement): Any? {
    return when (je) {
        is JsonNull -> null
        is JsonPrimitive -> {
            if (je.isString) {
                je.content
            } else {
                je.booleanOrNull ?: je.intOrNull ?: je.longOrNull ?: je.doubleOrNull ?: je.content
            }
        }

        is JsonArray -> {
            je.map { fromJsonElement(it) }
        }

        is JsonObject -> {
            je.entries.associate { it.key to fromJsonElement(it.value) }
        }
    }
}

fun runRuntimeTypeInference(flow: Flow): Map<Pair<Long, String>, DataType> {
    val inferred = mutableMapOf<Pair<Long, String>, DataType>()
    flow.nodes.forEach { node ->
        node.inputs.forEach { port -> inferred[Pair(node.id, port.id)] = port.dataType }
        node.outputs.forEach { port -> inferred[Pair(node.id, port.id)] = port.dataType }
    }
    var changed = true
    var iteration = 0
    while (changed && iteration < 10) {
        changed = false
        iteration++
        flow.connections.forEach { conn ->
            val srcKey = Pair(conn.sourceNodeId, conn.sourcePortId)
            val tgtKey = Pair(conn.targetNodeId, conn.targetPortId)
            val srcType = inferred[srcKey]
            val tgtType = inferred[tgtKey]
            if (srcType != null && tgtType != null) {
                if (srcType is DataType.Primitive && srcType.primitiveType == PrimitiveType.ANY &&
                    !(tgtType is DataType.Primitive && tgtType.primitiveType == PrimitiveType.ANY)
                ) {
                    inferred[srcKey] = tgtType
                    changed = true
                }
                if (tgtType is DataType.Primitive && tgtType.primitiveType == PrimitiveType.ANY &&
                    !(srcType is DataType.Primitive && srcType.primitiveType == PrimitiveType.ANY)
                ) {
                    inferred[tgtKey] = srcType
                    changed = true
                }
            }
        }
        flow.nodes.forEach { node ->
            if (node is org.wip.plugintoolkit.features.flows.model.Node.SystemNode) {
                if (SystemNodesRegistry.propagateTypes(node, inferred)) {
                    changed = true
                }
            }
        }
    }
    return inferred
}

fun convertValue(value: Any?, targetType: DataType): Any? {
    if (value == null) return null
    if (targetType !is DataType.Primitive) return value

    val targetPrimitive = targetType.primitiveType
    return when (targetPrimitive) {
        PrimitiveType.STRING -> value.toString()
        PrimitiveType.UNKNOWN -> value.toString()
        PrimitiveType.INT -> {
            if (value is Number) value.toInt()
            else {
                val str = value.toString().trim()
                str.toIntOrNull() ?: throw Exception("Failed to convert '$value' to Int")
            }
        }

        PrimitiveType.DOUBLE -> {
            if (value is Number) value.toDouble()
            else {
                val str = value.toString().trim()
                str.toDoubleOrNull() ?: throw Exception("Failed to convert '$value' to Double")
            }
        }

        PrimitiveType.BOOLEAN -> {
            value as? Boolean
                ?: if (value is Number) {
                    value.toInt() != 0
                } else {
                    val str = value.toString().trim().lowercase()
                    if (str == "true" || str == "1") true
                    else if (str == "false" || str == "0") false
                    else {
                        val intVal = str.toIntOrNull()
                        if (intVal != null) {
                            intVal != 0
                        } else {
                            val doubleVal = str.toDoubleOrNull()
                            if (doubleVal != null) {
                                doubleVal.toInt() != 0
                            } else {
                                throw Exception("Failed to convert '$value' to Boolean")
                            }
                        }
                    }
                }
        }

        PrimitiveType.LONG -> {
            if (value is Number) value.toLong()
            else {
                val str = value.toString().trim()
                str.toLongOrNull() ?: throw Exception("Failed to convert '$value' to Long")
            }
        }

        PrimitiveType.FLOAT -> {
            if (value is Number) value.toFloat()
            else {
                val str = value.toString().trim()
                str.toFloatOrNull() ?: throw Exception("Failed to convert '$value' to Float")
            }
        }

        PrimitiveType.SHORT -> {
            if (value is Number) value.toShort()
            else {
                val str = value.toString().trim()
                str.toShortOrNull() ?: throw Exception("Failed to convert '$value' to Short")
            }
        }

        PrimitiveType.BYTE -> {
            if (value is Number) value.toByte()
            else {
                val str = value.toString().trim()
                str.toByteOrNull() ?: throw Exception("Failed to convert '$value' to Byte")
            }
        }

        PrimitiveType.ANY -> value
        PrimitiveType.UNIT -> Unit
    }
}

fun validateCapabilityParameters(
    manifest: PluginManifest,
    capabilityName: String,
    parameters: Map<String, JsonElement>,
    settings: Map<String, JsonElement> = emptyMap(),
    locks: Map<String, Boolean> = emptyMap()
) {
    val capability = manifest.capabilities.find { it.name == capabilityName } ?: return
    val paramMetadataMap = capability.parameters ?: return

    for ((paramName, metadata) in paramMetadataMap) {
        if (!org.wip.plugintoolkit.api.ParameterConditionEvaluator.isSatisfied(metadata.condition, parameters, settings, locks)) {
            continue
        }

        val valueElement = parameters[paramName]

        // Check if required
        if (metadata.required) {
            if (valueElement == null || valueElement is JsonNull) {
                throw IllegalArgumentException("Parameter '$paramName' is required but was not provided.")
            }
            val metaType = metadata.type
            if (metaType is DataType.Primitive && metaType.primitiveType == PrimitiveType.STRING) {
                if (valueElement is JsonPrimitive && valueElement.content.isBlank()) {
                    throw IllegalArgumentException("Parameter '$paramName' is required but was empty.")
                }
            }
        }

        if (valueElement == null || valueElement is JsonNull) {
            continue
        }

        val constraints = metadata.constraints ?: continue
        val regex = constraints.regex
        val minLength = constraints.minLength
        val maxLength = constraints.maxLength
        val minValue = constraints.minValue
        val maxValue = constraints.maxValue

        // Extract values to validate
        val valuesToValidate = getLeafPrimitives(valueElement, metadata.type)

        for (valStr in valuesToValidate) {
            if (minLength != null && valStr.length < minLength) {
                throw IllegalArgumentException("Parameter '$paramName' value '$valStr' violates minLength constraint of $minLength.")
            }
            if (maxLength != null && valStr.length > maxLength) {
                throw IllegalArgumentException("Parameter '$paramName' value '$valStr' violates maxLength constraint of $maxLength.")
            }
            if (!regex.isNullOrEmpty()) {
                try {
                    val pattern = Regex(regex)
                    if (!pattern.matches(valStr)) {
                        throw IllegalArgumentException("Parameter '$paramName' value '$valStr' does not match the required format: $regex")
                    }
                } catch (e: Exception) {
                    throw IllegalArgumentException("Parameter '$paramName' has an invalid regex constraint pattern: $regex")
                }
            }

            // If numeric, validate min/max values
            val doubleVal = valStr.toDoubleOrNull()
            if (doubleVal != null) {
                if (minValue != null && doubleVal < minValue) {
                    throw IllegalArgumentException("Parameter '$paramName' value $doubleVal violates minValue constraint of $minValue.")
                }
                if (maxValue != null && doubleVal > maxValue) {
                    throw IllegalArgumentException("Parameter '$paramName' value $doubleVal violates maxValue constraint of $maxValue.")
                }
            } else if (minValue != null || maxValue != null) {
                val isNumericType = when (val t = metadata.type) {
                    is DataType.Primitive -> t.primitiveType == PrimitiveType.INT || t.primitiveType == PrimitiveType.DOUBLE
                    is DataType.Array -> {
                        val itemType = t.items
                        itemType is DataType.Primitive && (itemType.primitiveType == PrimitiveType.INT || itemType.primitiveType == PrimitiveType.DOUBLE)
                    }

                    else -> false
                }
                if (isNumericType && valStr.isNotEmpty()) {
                    throw IllegalArgumentException("Parameter '$paramName' value '$valStr' is not a valid number.")
                }
            }
        }

        val minChoices = constraints.minChoices
        val maxChoices = constraints.maxChoices
        if (minChoices != null || maxChoices != null) {
            val choiceCount = when (valueElement) {
                is JsonArray -> valueElement.size
                is JsonPrimitive -> {
                    val metaType = metadata.type
                    if (metaType is DataType.Array) {
                        org.wip.plugintoolkit.features.plugin.utils.SettingsUtils.splitArrayValue(valueElement.content, metaType).size
                    } else if (valueElement.content.isBlank()) 0 else 1
                }
                else -> 0
            }
            if (minChoices != null && choiceCount < minChoices) {
                throw IllegalArgumentException("Parameter '$paramName' requires at least $minChoices choices, but $choiceCount were selected.")
            }
            if (maxChoices != null && choiceCount > maxChoices) {
                throw IllegalArgumentException("Parameter '$paramName' allows at most $maxChoices choices, but $choiceCount were selected.")
            }
        }
    }
}

private fun getLeafPrimitives(element: JsonElement, type: DataType): List<String> {
    return when (type) {
        is DataType.Array -> {
            when (element) {
                is JsonArray -> {
                    element.flatMap { getLeafPrimitives(it, type.items) }
                }

                is JsonPrimitive -> {
                    val parts =
                        org.wip.plugintoolkit.features.plugin.utils.SettingsUtils.splitArrayValue(element.content, type)
                    parts.flatMap {
                        getLeafPrimitives(JsonPrimitive(it), type.items)
                    }
                }

                else -> emptyList()
            }
        }

        else -> {
            if (element is JsonPrimitive) listOf(element.content) else emptyList()
        }
    }
}

object SystemPathSecurity {
    private val SENSITIVE_USER_RELATIVE_DIRS = listOf(
        ".ssh",
        ".aws",
        ".gnupg",
        ".kube"
    )
    private const val WINDOWS_STARTUP_RELATIVE_PATH =
        "Microsoft\\Windows\\Start Menu\\Programs\\Startup"
    private const val MAC_LAUNCH_AGENTS_RELATIVE_PATH = "Library/LaunchAgents"
    private const val MAC_KEYCHAINS_RELATIVE_PATH = "Library/Keychains"

    val BUILTIN_BLACKLIST: List<String> = listOf(
        "C:\\Windows",
        "C:\\Program Files",
        "C:\\Program Files (x86)",
        "C:\\ProgramData",
        "/System",
        "/Library",
        "/private/etc",
        "/private/var",
        "/system",
        "/etc",
        "/usr",
        "/bin",
        "/sbin",
        "/root",
        "/boot",
        "/dev",
        "/proc",
        "/sys",
        "/var"
    )

    /**
     * Returns sensitive user-profile directories (e.g., `~/.ssh`, `~/.aws`, `~/.gnupg`, `~/.kube`,
     * and OS startup/keychain directories) that are automatically protected in blacklist mode.
     */
    fun getSensitiveUserBlacklist(
        userHome: String? = System.getProperty("user.home"),
        isWindows: Boolean = FileUtils.isWindows,
        isMac: Boolean = FileUtils.isMac
    ): List<String> {
        val home = userHome?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return buildList {
            for (rel in SENSITIVE_USER_RELATIVE_DIRS) {
                add(File(home, rel).path)
            }
            if (isWindows) {
                val appDataEnv = System.getenv("APPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                val roamingBase = appDataEnv ?: File(home, "AppData${File.separator}Roaming").path
                add(File(roamingBase, WINDOWS_STARTUP_RELATIVE_PATH).path)
            }
            if (isMac) {
                add(File(home, MAC_LAUNCH_AGENTS_RELATIVE_PATH).path)
                add(File(home, MAC_KEYCHAINS_RELATIVE_PATH).path)
            }
        }
    }

    private val WINDOWS_ADMIN_SHARE_REGEX = Regex("^[a-z]\\$$")
    private val WINDOWS_DYNAMIC_ENV_VARS = listOf(
        "SystemRoot",
        "ProgramFiles",
        "ProgramFiles(x86)",
        "ProgramData"
    )

    private fun getDynamicSystemBlacklist(isWindows: Boolean = FileUtils.isWindows): List<String> {
        if (!isWindows) return emptyList()
        return WINDOWS_DYNAMIC_ENV_VARS.mapNotNull { envName ->
            System.getenv(envName)?.trim()?.takeIf { it.isNotEmpty() }
        }.distinct()
    }

    /**
     * Detects Windows UNC administrative shares (e.g. `\\host\c$`, `\\host\ADMIN$`, `\\host\IPC$`),
     * loopback/local-machine UNC paths (e.g. `\\localhost\...`, `\\127.0.0.1\...`, `\\?\UNC\localhost\...`),
     * and Win32 device namespace paths (`\\.\...`) that would otherwise bypass drive-letter blacklists.
     */
    internal fun isBlockedWindowsUncPath(
        pathStr: String,
        localComputerName: String? = System.getenv("COMPUTERNAME")
    ): Boolean {
        val trimmed = pathStr.trim()
        if (trimmed.length < 3) return false
        val normalized = trimmed.replace('/', '\\')
        if (normalized.startsWith("\\\\.\\")) {
            return true
        }
        val uncRemainder = when {
            normalized.startsWith("\\\\?\\UNC\\", ignoreCase = true) -> normalized.substring(8)
            normalized.startsWith("\\\\?\\") -> return false
            normalized.startsWith("\\\\") -> normalized.substring(2)
            else -> return false
        }
        val segments = uncRemainder.split('\\').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return true
        val host = segments[0].lowercase()
        val share = segments.getOrNull(1)?.lowercase()
        if (share != null && (WINDOWS_ADMIN_SHARE_REGEX.matches(share) || share == "admin$" || share == "ipc$")) {
            return true
        }
        val localName = localComputerName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        return host == "localhost" ||
            host == "127.0.0.1" ||
            host.startsWith("127.") ||
            host == "::1" ||
            host == "[::1]" ||
            host == "0.0.0.0" ||
            (localName != null && host == localName)
    }

    /**
     * Checks whether [targetCanonical] is equal to or strictly inside [dirCanonical].
     * Uses case-insensitive matching on Windows (or when [ignoreCase] is true).
     */
    internal fun isPathWithinDirectory(
        targetCanonical: String,
        dirCanonical: String,
        ignoreCase: Boolean = FileUtils.isWindows
    ): Boolean {
        val normalizedDir = dirCanonical.trimEnd('/', '\\').ifEmpty { dirCanonical }
        val normalizedTarget = targetCanonical.trimEnd('/', '\\').ifEmpty { targetCanonical }
        if (normalizedTarget.equals(normalizedDir, ignoreCase = ignoreCase)) {
            return true
        }
        val prefix = if (normalizedDir.endsWith(File.separator)) {
            normalizedDir
        } else {
            normalizedDir + File.separator
        }
        return normalizedTarget.startsWith(prefix, ignoreCase = ignoreCase)
    }

    /**
     * Resolves [pathStr] to its real canonical path, following POSIX symlinks and Windows NTFS
     * directory junctions even on JDK builds where [File.canonicalPath] does not resolve Windows
     * reparse points. For paths whose leaf components do not yet exist, resolves the deepest
     * existing ancestor via [NioPath.toRealPath] and appends the remaining segments.
     */
    internal fun resolveRealCanonicalPath(pathStr: String): String {
        val canonicalFile = File(pathStr).canonicalFile
        val nioPath = try {
            canonicalFile.toPath().toAbsolutePath().normalize()
        } catch (_: Exception) {
            return canonicalFile.path
        }

        if (Files.exists(nioPath)) {
            return try {
                nioPath.toRealPath().toString()
            } catch (_: Exception) {
                canonicalFile.path
            }
        }

        val tailSegments = ArrayDeque<String>()
        var current: NioPath? = nioPath
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            val fileName = current.fileName
            if (fileName != null) {
                tailSegments.addFirst(fileName.toString())
            }
            current = current.parent
        }

        if (current == null) {
            return canonicalFile.path
        }

        val resolvedAncestor: NioPath = try {
            current.toRealPath()
        } catch (_: Exception) {
            try {
                if (Files.isSymbolicLink(current)) {
                    val linkTarget = Files.readSymbolicLink(current)
                    val parentReal = current.parent?.let { p ->
                        runCatching { p.toRealPath() }.getOrElse { p }
                    }
                    val combined = if (linkTarget.isAbsolute) {
                        linkTarget
                    } else {
                        parentReal?.resolve(linkTarget) ?: linkTarget
                    }
                    combined.normalize()
                } else {
                    current
                }
            } catch (_: Exception) {
                current
            }
        }

        var result = resolvedAncestor
        for (segment in tailSegments) {
            result = result.resolve(segment)
        }
        return result.normalize().toString()
    }

    /**
     * Evaluates whether [pathStr] is allowed under [mode].
     *
     * In [FileAccessMode.Blacklist] mode, [customBlacklist] is always unioned with [BUILTIN_BLACKLIST],
     * sensitive user directories, and PluginToolkit's own [appDataDir] (never replacing built-in
     * protections). Paths strictly inside [sandboxPath] or [allowedSubpaths] remain permitted
     * beneath [appDataDir] unless blocked by OS, sensitive-user, or custom blacklist entries.
     */
    fun isPathAllowed(
        pathStr: String,
        mode: FileAccessMode = FileAccessMode.Blacklist,
        customBlacklist: List<String> = emptyList(),
        customWhitelist: List<String> = emptyList(),
        sandboxPath: String? = null,
        appDataDir: String? = null,
        allowedSubpaths: List<String> = emptyList(),
        ignoreCase: Boolean = FileUtils.isWindows
    ): Boolean {
        if (pathStr.isBlank() || pathStr.contains('\u0000')) {
            return false
        }
        if (mode == FileAccessMode.Blacklist &&
            (FileUtils.isWindows || ignoreCase) &&
            isBlockedWindowsUncPath(pathStr)
        ) {
            return false
        }
        val canonical = try {
            resolveRealCanonicalPath(pathStr)
        } catch (_: Exception) {
            return false
        }

        when (mode) {
            FileAccessMode.Unrestricted -> return true
            FileAccessMode.Whitelist -> {
                val effectiveWhitelist = buildList {
                    addAll(customWhitelist)
                    if (!sandboxPath.isNullOrBlank()) add(sandboxPath)
                    addAll(allowedSubpaths)
                }
                if (effectiveWhitelist.isEmpty()) return false
                return effectiveWhitelist.any { allowed ->
                    val trimmed = allowed.trim()
                    if (trimmed.isEmpty()) return@any false
                    val allowedCanonical = try {
                        resolveRealCanonicalPath(trimmed)
                    } catch (_: Exception) {
                        return@any false
                    }
                    isPathWithinDirectory(canonical, allowedCanonical, ignoreCase)
                }
            }

            FileAccessMode.Blacklist -> {
                if ((FileUtils.isWindows || ignoreCase) && isBlockedWindowsUncPath(canonical)) {
                    return false
                }
                val effectiveBlacklist = buildList {
                    addAll(BUILTIN_BLACKLIST)
                    addAll(getDynamicSystemBlacklist())
                    addAll(getSensitiveUserBlacklist())
                    addAll(customBlacklist)
                }
                val isDeniedByBlacklist = effectiveBlacklist.any { blocked ->
                    val trimmed = blocked.trim()
                    if (trimmed.isEmpty()) return@any false
                    val blockedCanonical = try {
                        resolveRealCanonicalPath(trimmed)
                    } catch (_: Exception) {
                        return@any false
                    }
                    isPathWithinDirectory(canonical, blockedCanonical, ignoreCase)
                }
                if (isDeniedByBlacklist) {
                    return false
                }

                val effectiveAppDataDir = appDataDir?.trim()?.takeIf { it.isNotEmpty() }
                    ?: runCatching { DefaultSystemConfig().getAppDataDir() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

                if (effectiveAppDataDir != null) {
                    val appDataCanonical = try {
                        resolveRealCanonicalPath(effectiveAppDataDir)
                    } catch (_: Exception) {
                        null
                    }
                    if (appDataCanonical != null && isPathWithinDirectory(canonical, appDataCanonical, ignoreCase)) {
                        val exemptSubpaths = buildList {
                            if (!sandboxPath.isNullOrBlank()) add(sandboxPath)
                            addAll(allowedSubpaths)
                        }
                        val inAuthorizedSubpath = exemptSubpaths.any { sub ->
                            val trimmed = sub.trim()
                            if (trimmed.isEmpty()) return@any false
                            val subCanonical = try {
                                resolveRealCanonicalPath(trimmed)
                            } catch (_: Exception) {
                                return@any false
                            }
                            isPathWithinDirectory(canonical, subCanonical, ignoreCase)
                        }
                        if (!inAuthorizedSubpath) {
                            return false
                        }
                    }
                }
                return true
            }
        }
    }
}

private const val SANDBOX_TMP_RANDOM_BOUND = 10000

fun resolveFileAccess(
    manifest: PluginManifest,
    capabilityName: String,
    parameters: MutableMap<String, JsonElement>,
    sandboxPath: String? = null,
    extensionSettings: ExtensionSettings? = null,
    appDataDir: String? = null
): Pair<List<String>, Boolean> {
    val capability = manifest.capabilities.find { it.name == capabilityName } ?: return Pair(emptyList(), false)
    val paramMetadataMap = capability.parameters ?: return Pair(emptyList(), false)

    val mode = extensionSettings?.fileAccessMode ?: FileAccessMode.Blacklist
    val customBlacklist = extensionSettings?.blacklistedDirectories ?: emptyList()
    val customWhitelist = extensionSettings?.allowedDirectories ?: emptyList()

    // Snapshot explicitly user-provided, security-allowed input directories BEFORE autogenerated
    // pattern evaluation so manifest patterns cannot self-escalate or target blacklisted/arbitrary
    // host directories.
    val userProvidedInputDirs = mutableListOf<String>()
    for ((paramName, metadata) in paramMetadataMap) {
        if (metadata.role != ParameterRole.INPUT_LOCATION) continue
        val valueElement = parameters[paramName]
        if (valueElement == null || valueElement is JsonNull) continue
        val isFolderParam = metadata.semanticTypes.any {
            it.namespace == "folder" ||
                it.namespace == "directory" ||
                it.name == "folder" ||
                it.name == "directory"
        }
        for (valStr in getLeafPrimitives(valueElement, metadata.type)) {
            val trimmed = valStr.trim()
            if (trimmed.isEmpty()) continue
            val isInputAllowed = SystemPathSecurity.isPathAllowed(
                pathStr = trimmed,
                mode = mode,
                customBlacklist = customBlacklist,
                customWhitelist = customWhitelist,
                sandboxPath = sandboxPath,
                appDataDir = appDataDir
            )
            if (!isInputAllowed) continue
            val file = File(trimmed)
            val baseDir = when {
                file.exists() && file.isDirectory -> file.path
                isFolderParam -> file.path
                else -> file.parentFile?.path
            }
            if (!baseDir.isNullOrBlank()) {
                userProvidedInputDirs.add(baseDir)
            }
        }
    }

    val allowedPaths = mutableListOf<String>()

    // First pass: Resolve autogeneratedPattern (strictly confined) or auto-route to sandbox
    for ((paramName, metadata) in paramMetadataMap) {
        val isFileOutput = metadata.role == ParameterRole.OUTPUT_LOCATION
        val currentValue = parameters[paramName]?.let { if (it is JsonPrimitive) it.content else null }
        val template = metadata.autogeneratedPattern

        if (currentValue.isNullOrBlank()) {
            if (!template.isNullOrEmpty()) {
                val strParams =
                    parameters.mapValues { (_, el) -> if (el is JsonPrimitive) el.content else "" }.toMutableMap()
                if (sandboxPath != null) {
                    strParams["output_folder"] = sandboxPath
                }

                try {
                    val resolvedPath = PathPatternResolver.resolveConfined(
                        pattern = template,
                        values = strParams,
                        allowedBaseDirs = userProvidedInputDirs,
                        sandboxPath = sandboxPath
                    )
                    if (!SystemPathSecurity.isPathAllowed(
                            pathStr = resolvedPath,
                            mode = mode,
                            customBlacklist = customBlacklist,
                            customWhitelist = customWhitelist,
                            sandboxPath = sandboxPath,
                            appDataDir = appDataDir
                        )
                    ) {
                        throw SecurityException(
                            "Autogenerated path '$resolvedPath' is denied by SystemPathSecurity"
                        )
                    }
                    parameters[paramName] = JsonPrimitive(resolvedPath)
                } catch (e: SecurityException) {
                    Logger.w {
                        "SystemPathSecurity: Blocked unsafe autogeneratedPattern '$template' for " +
                            "'$capabilityName.$paramName': ${e.message}"
                    }
                    throw e
                } catch (e: IllegalArgumentException) {
                    if (e.message?.startsWith("Missing required parameter") != true) {
                        throw e
                    }
                }
            } else if (sandboxPath != null && isFileOutput) {
                // Auto route unmapped outputs to sandbox
                val generatedPath = Path(
                    sandboxPath,
                    "${capabilityName}_${paramName}_${Random.nextInt(SANDBOX_TMP_RANDOM_BOUND)}.tmp"
                ).toString()
                parameters[paramName] = JsonPrimitive(generatedPath)
            }
        }
    }

    // Second pass: Collect allowed paths
    for ((paramName, metadata) in paramMetadataMap) {
        val isFileOrFolder =
            metadata.role == ParameterRole.INPUT_LOCATION || metadata.role == ParameterRole.OUTPUT_LOCATION
        if (isFileOrFolder) {
            val valueElement = parameters[paramName]
            if (valueElement != null && valueElement !is JsonNull) {
                val valuesToValidate = getLeafPrimitives(valueElement, metadata.type)
                for (valStr in valuesToValidate) {
                    if (valStr.isNotBlank()) {
                        allowedPaths.add(valStr)
                    }
                }
            }
        }
    }

    val filteredPaths = allowedPaths.filter { pathStr ->
        SystemPathSecurity.isPathAllowed(
            pathStr = pathStr,
            mode = mode,
            customBlacklist = customBlacklist,
            customWhitelist = customWhitelist,
            sandboxPath = sandboxPath,
            appDataDir = appDataDir
        )
    }

    val isDestructive = capability.fileAccess?.isDestructive == true

    return Pair(filteredPaths, isDestructive)
}

/**
 * Recursively deletes [path] without traversing symbolic links or Windows directory junctions.
 * Symlinks and junctions are unlinked directly so external targets are never modified.
 */
fun deleteRecursively(path: Path) {
    val pathStr = path.toString()
    val deleted = FileUtils.deleteDirectory(pathStr)
    if (!deleted && Files.exists(File(pathStr).toPath(), LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Failed to delete path without traversing symlinks: $pathStr")
    }
}

