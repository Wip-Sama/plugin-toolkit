package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.settings.model.ExtensionSettings
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path as NioPath
import java.nio.file.attribute.BasicFileAttributes

const val FLOW_WORKSPACE_SUBDIR: String = "flow_workspace"

/**
 * Shared canonical path resolution, workspace confinement, and [SystemPathSecurity] enforcement
 * for flow file system nodes and job/flow output file parameters.
 */
internal object FlowFilePathSecurity {
    private val WINDOWS_DRIVE_RELATIVE_REGEX = Regex("^[a-zA-Z]:(?![\\\\/]).*")

    fun resolveWorkspaceDir(appDataDir: String, explicitWorkspaceDir: String? = null): String {
        val explicit = explicitWorkspaceDir?.trim()
        return if (!explicit.isNullOrEmpty()) {
            explicit
        } else {
            Path(appDataDir, FLOW_WORKSPACE_SUBDIR).toString()
        }
    }

    fun isAbsoluteOrRooted(rawPath: String): Boolean {
        if (rawPath.contains('\u0000')) {
            throw SecurityException("Path contains null byte")
        }
        if (WINDOWS_DRIVE_RELATIVE_REGEX.matches(rawPath)) {
            throw SecurityException("Drive-relative path '$rawPath' is forbidden")
        }
        return Path(rawPath).isAbsolute ||
            File(rawPath).isAbsolute ||
            rawPath.startsWith("/") ||
            rawPath.startsWith("\\")
    }

    /**
     * Validates that [name] is a plain single file or folder name without path separators (`/` or `\`),
     * `..` traversal, `.`, null bytes, or Windows drive/ADS colons.
     */
    fun validateSingleSegmentName(name: String, label: String): String {
        if (name.isBlank()) {
            throw IllegalArgumentException("$label cannot be blank")
        }
        if (name.contains('\u0000') ||
            name.contains('/') ||
            name.contains('\\') ||
            name == "." ||
            name == ".." ||
            name.contains("..") ||
            (FileUtils.isWindows && name.contains(':'))
        ) {
            Logger.w { "FlowFilePathSecurity: Rejected unsafe $label '$name'" }
            throw SecurityException("Invalid $label '$name': path separators and '..' traversal are forbidden")
        }
        return name
    }

    /**
     * Resolves [rawPath] (confining relative paths strictly inside [workspaceDir]), canonicalizes it,
     * and gates it through [SystemPathSecurity.isPathAllowed].
     */
    fun resolveAndValidatePath(
        rawPath: String,
        appDataDir: String,
        workspaceDir: String,
        extensionSettings: ExtensionSettings?,
        jobSandboxDir: String? = null,
        operation: String
    ): Path {
        if (rawPath.isBlank()) {
            throw IllegalArgumentException("Path is required for $operation")
        }
        if (rawPath.contains('\u0000')) {
            throw SecurityException("Path contains null byte during $operation")
        }
        if (WINDOWS_DRIVE_RELATIVE_REGEX.matches(rawPath)) {
            throw SecurityException("Drive-relative path '$rawPath' is forbidden during $operation")
        }

        val workspaceCanonical = try {
            SystemPathSecurity.resolveRealCanonicalPath(workspaceDir)
        } catch (e: IOException) {
            throw SecurityException("Invalid flow workspace directory '$workspaceDir': ${e.message}", e)
        }

        val isAbsolute = isAbsoluteOrRooted(rawPath)
        val candidateFile = if (isAbsolute) File(rawPath) else File(workspaceDir, rawPath)
        val canonicalPath = try {
            SystemPathSecurity.resolveRealCanonicalPath(candidateFile.path)
        } catch (e: IOException) {
            throw SecurityException("Failed to resolve canonical path for '$rawPath' during $operation: ${e.message}", e)
        }

        if (!isAbsolute && !SystemPathSecurity.isPathWithinDirectory(canonicalPath, workspaceCanonical)) {
            Logger.w {
                "FlowFilePathSecurity: Blocked relative path escape '$rawPath' -> '$canonicalPath' " +
                    "(workspace: '$workspaceCanonical') during $operation"
            }
            throw SecurityException("Relative path '$rawPath' escapes flow workspace directory during $operation")
        }

        assertPathAllowed(
            rawPath = rawPath,
            canonicalPath = canonicalPath,
            appDataDir = appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = extensionSettings,
            jobSandboxDir = jobSandboxDir,
            operation = operation
        )

        return Path(canonicalPath)
    }

    /**
     * Joins a validated single segment [childName] under [parentDir], verifying canonical containment
     * within [parentDir] and gating through [SystemPathSecurity.isPathAllowed].
     */
    fun resolveAndValidateChildPath(
        parentDir: Path,
        childName: String,
        label: String,
        appDataDir: String,
        workspaceDir: String,
        extensionSettings: ExtensionSettings?,
        jobSandboxDir: String? = null,
        operation: String
    ): Path {
        validateSingleSegmentName(childName, label)
        val parentCanonical = try {
            SystemPathSecurity.resolveRealCanonicalPath(parentDir.toString())
        } catch (e: IOException) {
            throw SecurityException("Failed to canonicalize parent directory '$parentDir' during $operation", e)
        }
        val childFile = File(parentCanonical, childName)
        val childCanonical = try {
            SystemPathSecurity.resolveRealCanonicalPath(childFile.path)
        } catch (e: IOException) {
            throw SecurityException("Failed to canonicalize child path '$childName' during $operation", e)
        }

        if (!SystemPathSecurity.isPathWithinDirectory(childCanonical, parentCanonical) ||
            childCanonical.equals(parentCanonical, ignoreCase = FileUtils.isWindows)
        ) {
            Logger.w {
                "FlowFilePathSecurity: Blocked child path escape '$childName' -> '$childCanonical' " +
                    "(parent: '$parentCanonical') during $operation"
            }
            throw SecurityException("Child path '$childName' escapes destination directory during $operation")
        }

        assertPathAllowed(
            rawPath = childFile.path,
            canonicalPath = childCanonical,
            appDataDir = appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = extensionSettings,
            jobSandboxDir = jobSandboxDir,
            operation = operation
        )

        return Path(childCanonical)
    }

    fun isSymlinkOrJunction(nioPath: NioPath): Boolean {
        if (!Files.exists(nioPath, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        val attrs = Files.readAttributes(nioPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (Files.isSymbolicLink(nioPath) || attrs.isSymbolicLink) {
            return true
        }
        return FileUtils.isWindows && attrs.isOther
    }

    /**
     * Validates [outputFilePath] via canonical resolution, flow workspace confinement,
     * and [SystemPathSecurity.isPathAllowed], then writes [content] to the resolved file.
     *
     * Throws [SecurityException] if access is denied or [IllegalArgumentException] if the target
     * is a directory.
     */
    fun writeValidatedOutputFile(
        outputFilePath: String,
        content: String,
        appDataDir: String,
        extensionSettings: ExtensionSettings?,
        jobSandboxDir: String? = null,
        operation: String
    ): Path {
        val workspaceDir = resolveWorkspaceDir(appDataDir)
        val validatedPath = resolveAndValidatePath(
            rawPath = outputFilePath,
            appDataDir = appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = extensionSettings,
            jobSandboxDir = jobSandboxDir,
            operation = operation
        )
        val metadata = SystemFileSystem.metadataOrNull(validatedPath)
        if (metadata?.isDirectory == true) {
            throw IllegalArgumentException("Output path is a directory, cannot write file: $validatedPath")
        }
        val parent = validatedPath.parent
        if (parent != null && !SystemFileSystem.exists(parent)) {
            SystemFileSystem.createDirectories(parent)
        }
        SystemFileSystem.sink(validatedPath).buffered().use { sink ->
            sink.writeString(content)
        }
        return validatedPath
    }

    private fun assertPathAllowed(
        rawPath: String,
        canonicalPath: String,
        appDataDir: String,
        workspaceDir: String,
        extensionSettings: ExtensionSettings?,
        jobSandboxDir: String?,
        operation: String
    ) {
        val mode = extensionSettings?.fileAccessMode ?: FileAccessMode.Blacklist
        val customBlacklist = extensionSettings?.blacklistedDirectories ?: emptyList()
        val customWhitelist = extensionSettings?.allowedDirectories ?: emptyList()
        val allowedSubpaths = buildList {
            add(workspaceDir)
            if (!jobSandboxDir.isNullOrBlank()) add(jobSandboxDir)
        }
        val allowed = SystemPathSecurity.isPathAllowed(
            pathStr = canonicalPath,
            mode = mode,
            customBlacklist = customBlacklist,
            customWhitelist = customWhitelist,
            sandboxPath = jobSandboxDir,
            appDataDir = appDataDir,
            allowedSubpaths = allowedSubpaths
        )
        if (!allowed) {
            Logger.w {
                "FlowFilePathSecurity: Denied access to '$rawPath' (canonical: '$canonicalPath') during $operation"
            }
            throw SecurityException("Access denied to path '$rawPath' during $operation")
        }
    }
}

private fun parseDestructiveFlag(value: Any?): Boolean = when (value) {
    is Boolean -> value
    is String -> value.toBoolean()
    is Number -> value.toInt() != 0
    else -> false
}

private fun extractInputString(value: Any?): String = when (value) {
    is JsonPrimitive -> if (value.isString) value.content else value.toString()
    is JsonElement -> value.toString()
    else -> value?.toString() ?: ""
}

/**
 * Executor for the "save" system node.
 * Writes data to a file. Relative paths are confined strictly inside the flow workspace directory,
 * and all source/destination paths are gated through [SystemPathSecurity].
 */
class SaveNodeExecutor : NodeExecutor {
    override suspend fun execute(context: NodeExecutionContext) {
        val data = context.getInputValue("data", "")
        val filePath = extractInputString(context.getInputValue("file_path", "output.txt"))
        val isDestructive = parseDestructiveFlag(context.getInputValue("is_destructive", false))
        val workspaceDir = FlowFilePathSecurity.resolveWorkspaceDir(context.appDataDir, context.flowWorkspaceDir)

        val fullPath = FlowFilePathSecurity.resolveAndValidatePath(
            rawPath = filePath,
            appDataDir = context.appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = context.extensionSettings,
            jobSandboxDir = context.jobSandboxDir,
            operation = "save destination"
        )

        val dataString = extractInputString(data)

        val possibleSourceFile = if (
            dataString.isNotBlank() &&
            !dataString.contains('\u0000') &&
            !dataString.contains('\n') &&
            !dataString.contains('\r')
        ) {
            try {
                if (FlowFilePathSecurity.isAbsoluteOrRooted(dataString)) {
                    val candidate = File(dataString)
                    if (candidate.exists() && !candidate.isDirectory) candidate else null
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }

        if (possibleSourceFile != null) {
            val validatedSourcePath = FlowFilePathSecurity.resolveAndValidatePath(
                rawPath = dataString,
                appDataDir = context.appDataDir,
                workspaceDir = workspaceDir,
                extensionSettings = context.extensionSettings,
                jobSandboxDir = context.jobSandboxDir,
                operation = "save source copy"
            )
            val metadata = SystemFileSystem.metadataOrNull(fullPath)
            if (metadata?.isDirectory == true) {
                throw Exception("Cannot save to a directory: $fullPath")
            }
            val isSameFile = validatedSourcePath.toString().equals(
                fullPath.toString(),
                ignoreCase = FileUtils.isWindows
            )
            if (isSameFile) {
                context.addLog("Source and destination refer to the same file ($fullPath); skipping copy/delete")
            } else {
                val parent = fullPath.parent
                if (parent != null && !SystemFileSystem.exists(parent)) {
                    SystemFileSystem.createDirectories(parent)
                }
                val sourceBytes = SystemFileSystem.source(validatedSourcePath).buffered().use { it.readByteArray() }
                SystemFileSystem.sink(fullPath).buffered().use { it.write(sourceBytes) }
                context.addLog("Copied file from $validatedSourcePath to $fullPath")

                if (isDestructive) {
                    try {
                        val rawSourceNio = possibleSourceFile.toPath()
                        if (FlowFilePathSecurity.isSymlinkOrJunction(rawSourceNio)) {
                            Files.deleteIfExists(rawSourceNio)
                        } else {
                            SystemFileSystem.delete(validatedSourcePath)
                        }
                        context.addLog("Deleted source file $validatedSourcePath (is_destructive=true)")
                    } catch (e: Exception) {
                        context.addLog("Warning: failed to delete source file $validatedSourcePath: ${e.message}", "WARN")
                    }
                }
            }
        } else {
            val metadata = SystemFileSystem.metadataOrNull(fullPath)
            if (metadata?.isDirectory == true) {
                throw Exception("Cannot save to a directory: $fullPath")
            }
            val parent = fullPath.parent
            if (parent != null && !SystemFileSystem.exists(parent)) {
                SystemFileSystem.createDirectories(parent)
            }
            SystemFileSystem.sink(fullPath).buffered().use { it.writeString(dataString) }
            context.addLog("Saved data to file: $filePath")
        }

        context.setOutputValue("success", true)
        context.setOutputValue("saved_path", fullPath.toString())
    }
}

/**
 * Executor for the "save_file" system node.
 * Copies or moves a file from a validated source path to a validated destination folder.
 */
class SaveFileNodeExecutor : NodeExecutor {
    override suspend fun execute(context: NodeExecutionContext) {
        val sourcePathStr = extractInputString(context.getInputValue("data", ""))
        val destinationFolderStr = extractInputString(context.getInputValue("destination_folder", ""))
        val providedFileName = extractInputString(context.getInputValue("file_name", ""))
        val isDestructive = parseDestructiveFlag(context.getInputValue("is_destructive", false))

        if (sourcePathStr.isBlank()) {
            throw Exception("Source data (file path) is empty.")
        }
        if (destinationFolderStr.isBlank()) {
            throw Exception("Destination folder path is empty.")
        }

        val workspaceDir = FlowFilePathSecurity.resolveWorkspaceDir(context.appDataDir, context.flowWorkspaceDir)

        val sourcePath = FlowFilePathSecurity.resolveAndValidatePath(
            rawPath = sourcePathStr,
            appDataDir = context.appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = context.extensionSettings,
            jobSandboxDir = context.jobSandboxDir,
            operation = "save_file source"
        )
        if (!SystemFileSystem.exists(sourcePath)) {
            throw Exception("Source file does not exist: $sourcePath")
        }
        if (SystemFileSystem.metadataOrNull(sourcePath)?.isDirectory == true) {
            throw Exception("Source path is a directory, not a file: $sourcePath")
        }

        val fullDestFolderPath = FlowFilePathSecurity.resolveAndValidatePath(
            rawPath = destinationFolderStr,
            appDataDir = context.appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = context.extensionSettings,
            jobSandboxDir = context.jobSandboxDir,
            operation = "save_file destination folder"
        )

        if (!SystemFileSystem.exists(fullDestFolderPath)) {
            SystemFileSystem.createDirectories(fullDestFolderPath)
        } else if (SystemFileSystem.metadataOrNull(fullDestFolderPath)?.isDirectory != true) {
            throw Exception("Destination path exists but is not a directory: $fullDestFolderPath")
        }

        val finalFileName = providedFileName.ifBlank { sourcePath.name }
        val fullDestFilePath = FlowFilePathSecurity.resolveAndValidateChildPath(
            parentDir = fullDestFolderPath,
            childName = finalFileName,
            label = "file_name",
            appDataDir = context.appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = context.extensionSettings,
            jobSandboxDir = context.jobSandboxDir,
            operation = "save_file destination"
        )

        if (SystemFileSystem.metadataOrNull(fullDestFilePath)?.isDirectory == true) {
            throw Exception("Destination file path is a directory: $fullDestFilePath")
        }

        val isSameFile = sourcePath.toString().equals(
            fullDestFilePath.toString(),
            ignoreCase = FileUtils.isWindows
        )
        if (isSameFile) {
            context.addLog("Source and destination refer to the same file ($fullDestFilePath); skipping copy/delete")
        } else {
            val sourceBytes = SystemFileSystem.source(sourcePath).buffered().use { it.readByteArray() }
            SystemFileSystem.sink(fullDestFilePath).buffered().use { it.write(sourceBytes) }
            context.addLog("Copied file from $sourcePath to $fullDestFilePath")

            if (isDestructive) {
                try {
                    val rawSourceFile = if (FlowFilePathSecurity.isAbsoluteOrRooted(sourcePathStr)) {
                        File(sourcePathStr)
                    } else {
                        File(workspaceDir, sourcePathStr)
                    }
                    val rawSourceNio = rawSourceFile.toPath()
                    if (FlowFilePathSecurity.isSymlinkOrJunction(rawSourceNio)) {
                        Files.deleteIfExists(rawSourceNio)
                    } else {
                        SystemFileSystem.delete(sourcePath)
                    }
                    context.addLog("Deleted source file $sourcePath (is_destructive=true)")
                } catch (e: Exception) {
                    context.addLog("Warning: failed to delete source file $sourcePath: ${e.message}", "WARN")
                }
            }
        }

        context.setOutputValue("success", true)
        context.setOutputValue("saved_path", fullDestFilePath.toString())
    }
}

private fun copyRecursivelyNoFollow(source: Path, dest: Path, destRootCanonical: String) {
    val sourceNio = File(source.toString()).toPath()
    if (!Files.exists(sourceNio, LinkOption.NOFOLLOW_LINKS)) return

    if (FlowFilePathSecurity.isSymlinkOrJunction(sourceNio)) {
        throw SecurityException("Refusing to traverse symbolic link or junction during folder copy: $source")
    }

    val destFile = File(dest.toString())
    val destNio = destFile.toPath()
    if (FlowFilePathSecurity.isSymlinkOrJunction(destNio)) {
        throw SecurityException("Refusing to write through destination symbolic link or junction: $dest")
    }
    val destCanonical = try {
        SystemPathSecurity.resolveRealCanonicalPath(destFile.path)
    } catch (e: IOException) {
        throw SecurityException("Failed to canonicalize destination path '$dest' during folder copy: ${e.message}", e)
    }
    if (!SystemPathSecurity.isPathWithinDirectory(destCanonical, destRootCanonical)) {
        throw SecurityException("Destination entry '$destCanonical' escapes folder copy target '$destRootCanonical'")
    }

    val attrs = Files.readAttributes(sourceNio, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (attrs.isDirectory) {
        if (!Files.exists(destNio, LinkOption.NOFOLLOW_LINKS)) {
            SystemFileSystem.createDirectories(dest)
        } else if (!Files.isDirectory(destNio, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Destination entry exists and is not a directory: $dest")
        }
        Files.newDirectoryStream(sourceNio).use { stream ->
            for (childNio in stream) {
                val childName = childNio.fileName.toString()
                FlowFilePathSecurity.validateSingleSegmentName(childName, "entry_name")
                copyRecursivelyNoFollow(Path(childNio.toString()), Path(dest, childName), destRootCanonical)
            }
        }
    } else {
        val sourceBytes = SystemFileSystem.source(source).buffered().use { it.readByteArray() }
        SystemFileSystem.sink(dest).buffered().use { it.write(sourceBytes) }
    }
}

/**
 * Executor for the "save_folder" system node.
 * Copies or moves a folder from a validated source path to a validated destination folder,
 * refusing to follow symlinks or directory junctions during copy and destructive deletion.
 */
class SaveFolderNodeExecutor : NodeExecutor {
    override suspend fun execute(context: NodeExecutionContext) {
        val sourcePathStr = extractInputString(context.getInputValue("data", ""))
        val destinationFolderStr = extractInputString(context.getInputValue("destination_folder", ""))
        val providedFolderName = extractInputString(context.getInputValue("folder_name", ""))
        val isDestructive = parseDestructiveFlag(context.getInputValue("is_destructive", false))

        if (sourcePathStr.isBlank()) {
            throw Exception("Source data (folder path) is empty.")
        }
        if (destinationFolderStr.isBlank()) {
            throw Exception("Destination folder path is empty.")
        }

        val workspaceDir = FlowFilePathSecurity.resolveWorkspaceDir(context.appDataDir, context.flowWorkspaceDir)

        val sourcePath = FlowFilePathSecurity.resolveAndValidatePath(
            rawPath = sourcePathStr,
            appDataDir = context.appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = context.extensionSettings,
            jobSandboxDir = context.jobSandboxDir,
            operation = "save_folder source"
        )
        if (!SystemFileSystem.exists(sourcePath)) {
            throw Exception("Source folder does not exist: $sourcePath")
        }
        if (SystemFileSystem.metadataOrNull(sourcePath)?.isDirectory != true) {
            throw Exception("Source path is a file, not a directory: $sourcePath")
        }

        val fullDestFolderPath = FlowFilePathSecurity.resolveAndValidatePath(
            rawPath = destinationFolderStr,
            appDataDir = context.appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = context.extensionSettings,
            jobSandboxDir = context.jobSandboxDir,
            operation = "save_folder destination folder"
        )

        if (!SystemFileSystem.exists(fullDestFolderPath)) {
            SystemFileSystem.createDirectories(fullDestFolderPath)
        } else if (SystemFileSystem.metadataOrNull(fullDestFolderPath)?.isDirectory != true) {
            throw Exception("Destination path exists but is not a directory: $fullDestFolderPath")
        }

        val finalFolderName = providedFolderName.ifBlank { sourcePath.name }
        val fullDestFolderPathFinal = FlowFilePathSecurity.resolveAndValidateChildPath(
            parentDir = fullDestFolderPath,
            childName = finalFolderName,
            label = "folder_name",
            appDataDir = context.appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = context.extensionSettings,
            jobSandboxDir = context.jobSandboxDir,
            operation = "save_folder destination"
        )

        if (SystemPathSecurity.isPathWithinDirectory(fullDestFolderPathFinal.toString(), sourcePath.toString())) {
            throw IllegalArgumentException(
                "Destination folder '$fullDestFolderPathFinal' cannot be inside source folder '$sourcePath'"
            )
        }

        val rawSourceFile = if (FlowFilePathSecurity.isAbsoluteOrRooted(sourcePathStr)) {
            File(sourcePathStr)
        } else {
            File(workspaceDir, sourcePathStr)
        }
        val rawSourceNio = rawSourceFile.toPath()
        if (FlowFilePathSecurity.isSymlinkOrJunction(rawSourceNio)) {
            throw SecurityException("Refusing to traverse symbolic link or junction source folder: $sourcePathStr")
        }

        copyRecursivelyNoFollow(sourcePath, fullDestFolderPathFinal, fullDestFolderPathFinal.toString())
        context.addLog("Copied folder from $sourcePath to $fullDestFolderPathFinal")

        if (isDestructive) {
            try {
                deleteRecursively(sourcePath)
                context.addLog("Deleted source folder $sourcePath (is_destructive=true)")
            } catch (e: Exception) {
                context.addLog("Warning: failed to delete source folder $sourcePath: ${e.message}", "WARN")
            }
        }

        context.setOutputValue("success", true)
        context.setOutputValue("saved_path", fullDestFolderPathFinal.toString())
    }
}

/**
 * Executor for the "load" system node.
 * Reads data from a file. Relative paths are confined strictly inside the flow workspace directory,
 * and all paths are gated through canonical resolution and [SystemPathSecurity].
 */
class LoadNodeExecutor(
    private val semanticRegistry: SemanticRegistry
) : NodeExecutor {
    override suspend fun execute(context: NodeExecutionContext) {
        val filePath = extractInputString(context.getInputValue("file_path", ""))
        if (filePath.isBlank()) {
            throw Exception("File path is required")
        }

        val workspaceDir = FlowFilePathSecurity.resolveWorkspaceDir(context.appDataDir, context.flowWorkspaceDir)
        val fullPath = FlowFilePathSecurity.resolveAndValidatePath(
            rawPath = filePath,
            appDataDir = context.appDataDir,
            workspaceDir = workspaceDir,
            extensionSettings = context.extensionSettings,
            jobSandboxDir = context.jobSandboxDir,
            operation = "load"
        )

        val inPort = context.node.inputs.find { it.id == "file_path" }
        val customExtensions = inPort?.constraints?.extensions ?: emptyList()
        val dataPort = context.node.outputs.find { it.id == "data" }
        val semanticTypes = dataPort?.semanticTypes ?: emptyList()
        val semanticExtensions = if (semanticTypes.isNotEmpty()) {
            semanticRegistry.getAllowedExtensions(semanticTypes)
        } else emptyList()

        val rawExtensions = customExtensions.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val negated = rawExtensions.filter { it.startsWith("!") }.map { it.removePrefix("!").removePrefix(".") }
        val positive = rawExtensions.filter { !it.startsWith("!") }.map { it.removePrefix(".") }
        val effectiveAllowed = (if (positive.isNotEmpty()) positive else semanticExtensions).filter { it !in negated }.distinct()

        val filename = fullPath.name
        val ext = if (filename.contains('.')) filename.substringAfterLast('.').lowercase() else ""

        if (ext.isNotEmpty() && ext in negated) {
            throw Exception("File '$filePath' has rejected extension '$ext'")
        }
        if (effectiveAllowed.isNotEmpty()) {
            if (ext.isEmpty() || ext !in effectiveAllowed) {
                throw Exception("File '$filePath' has unsupported extension '$ext'. Allowed: ${effectiveAllowed.joinToString(", ")}")
            }
        }

        val fileContent = if (SystemFileSystem.exists(fullPath)) {
            val metadata = SystemFileSystem.metadataOrNull(fullPath)
            if (metadata?.isDirectory == true) {
                throw Exception("Cannot load a directory: $fullPath")
            }
            SystemFileSystem.source(fullPath).buffered().use { it.readString() }
        } else {
            context.addLog("Warning: file to load not found at $fullPath, returning empty: $filePath", "WARN")
            ""
        }

        context.setOutputValue("data", fileContent)
        context.addLog("Loaded content from file: $filePath (Size: ${fileContent.length} chars)")
    }
}

/**
 * Executor for the "create_folder" system node.
 * Creates a folder at a validated path, confining relative paths to the flow workspace
 * and rejecting path separators / `..` traversal in `folder_name`.
 */
class CreateFolderNodeExecutor : NodeExecutor {
    override suspend fun execute(context: NodeExecutionContext) {
        try {
            val basePath = extractInputString(context.getInputValue("path", ""))
            val folderName = extractInputString(context.getInputValue("folder_name", ""))
            val workspaceDir = FlowFilePathSecurity.resolveWorkspaceDir(context.appDataDir, context.flowWorkspaceDir)

            val fullBasePath = if (basePath.isBlank()) {
                FlowFilePathSecurity.resolveAndValidatePath(
                    rawPath = workspaceDir,
                    appDataDir = context.appDataDir,
                    workspaceDir = workspaceDir,
                    extensionSettings = context.extensionSettings,
                    jobSandboxDir = context.jobSandboxDir,
                    operation = "create_folder base"
                )
            } else {
                FlowFilePathSecurity.resolveAndValidatePath(
                    rawPath = basePath,
                    appDataDir = context.appDataDir,
                    workspaceDir = workspaceDir,
                    extensionSettings = context.extensionSettings,
                    jobSandboxDir = context.jobSandboxDir,
                    operation = "create_folder base"
                )
            }

            val newFolderPath = if (folderName.isNotEmpty()) {
                FlowFilePathSecurity.resolveAndValidateChildPath(
                    parentDir = fullBasePath,
                    childName = folderName,
                    label = "folder_name",
                    appDataDir = context.appDataDir,
                    workspaceDir = workspaceDir,
                    extensionSettings = context.extensionSettings,
                    jobSandboxDir = context.jobSandboxDir,
                    operation = "create_folder"
                )
            } else {
                fullBasePath
            }

            if (!SystemFileSystem.exists(newFolderPath)) {
                SystemFileSystem.createDirectories(newFolderPath)
                context.addLog("Created folder: $newFolderPath")
            } else {
                context.addLog("Folder already exists: $newFolderPath")
            }

            context.setOutputValue("created_path", newFolderPath.toString())
            context.setOutputValue("success", true)
        } catch (e: SecurityException) {
            context.addLog("Access denied while creating folder: ${e.message}", "ERROR")
            context.setOutputValue("created_path", null)
            context.setOutputValue("success", false)
            throw e
        } catch (e: Exception) {
            context.addLog("Failed to create folder: ${e.message}", "ERROR")
            context.setOutputValue("created_path", null)
            context.setOutputValue("success", false)
        }
    }
}
