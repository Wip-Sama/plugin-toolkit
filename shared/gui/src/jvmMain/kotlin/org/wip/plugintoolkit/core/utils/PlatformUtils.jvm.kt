package org.wip.plugintoolkit.core.utils

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.Clipboard
import co.touchlab.kermit.Logger
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Advapi32Util.registryGetIntValue
import com.sun.jna.platform.win32.Advapi32Util.registryValueExists
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.WinUser
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.openDirectoryPicker
import io.github.vinceglb.filekit.dialogs.openFilePicker
import io.github.vinceglb.filekit.dialogs.openFileSaver
import io.github.vinceglb.filekit.toKotlinxIoPath
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder.forSessionBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.Variant
import org.wip.plugintoolkit.core.SystemConfigDetector
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.dialog_select_folder
import plugintoolkit.composeapp.generated.resources.dialog_select_plugin
import java.awt.Desktop
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual object PlatformUtils {
    actual val isWindows: Boolean = FileUtils.isWindows
    actual val isLinux: Boolean = FileUtils.isLinux
    actual val isMac: Boolean = FileUtils.isMac

    actual suspend fun getSystemAccentColor(): Color? = withContext(Dispatchers.IO) {
        when {
            isWindows -> getWindowsAccentColor()
            isLinux -> getLinuxAccentColor()
            else -> null
        }
    }

    private val cachedRobot: java.awt.Robot? by lazy {
        runCatching { java.awt.Robot() }
            .onFailure { Logger.w(it) { "Failed to initialize cached AWT Robot" } }
            .getOrNull()
    }

    private fun getWindowsAccentColor(): Color? {
        return try {
            val hKey = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
            val path = "Software\\Microsoft\\Windows\\DWM"
            val key = "AccentColor"

            if (registryValueExists(hKey, path, key)) {
                val accent: Int = registryGetIntValue(hKey, path, key)

                val r = (accent and 0xFF).toFloat() / 255f
                val g = ((accent shr 8) and 0xFF).toFloat() / 255f
                val b = ((accent shr 16) and 0xFF).toFloat() / 255f

                Color(red = r, green = g, blue = b, alpha = 1f)
            } else null
        } catch (e: Exception) {
            Logger.e(e) { "Error getting Windows accent color" }
            null
        }
    }

    private fun getLinuxAccentColor(): Color? {
        return try {
            forSessionBus().build().use { conn ->
                val settings =
                    conn.getRemoteObject(
                        "org.freedesktop.portal.Desktop",
                        "/org/freedesktop/portal/desktop",
                        PortalSettings::class.java
                    )

                val result = settings.Read("org.freedesktop.appearance", "accent-color")
                val value = result.value

                if (value is Array<*> && value.size >= 3) {
                    var r = (value[0] as Number).toDouble()
                    var g = (value[1] as Number).toDouble()
                    var b = (value[2] as Number).toDouble()
                    if (r > 1.0 || g > 1.0 || b > 1.0) {
                        r /= 255.0
                        g /= 255.0
                        b /= 255.0
                    }
                    Color(red = r.toFloat(), green = g.toFloat(), blue = b.toFloat(), alpha = 1f)
                } else null
            }
        } catch (e: Exception) {
            Logger.e(e) { "Error getting Linux accent color" }
            null
        }
    }

    actual suspend fun pickFolder(): String? {
        return pickFolder(org.jetbrains.compose.resources.getString(Res.string.dialog_select_folder))
    }

    actual suspend fun pickFolder(title: String): String? {
        return FileKit.openDirectoryPicker(
            dialogSettings = FileKitDialogSettings(title = title)
        )?.toKotlinxIoPath()?.toString()
    }

    actual suspend fun pickFile(): String? {
        return FileKit.openFilePicker(
            dialogSettings = FileKitDialogSettings(title = org.jetbrains.compose.resources.getString(Res.string.dialog_select_plugin))
        )?.toKotlinxIoPath()?.toString()
    }

    actual fun copyFile(source: String, destination: String) = FileUtils.copyFile(source, destination)
    actual fun copyDirectory(source: String, destination: String): Boolean = FileUtils.copyDirectory(source, destination)
    actual fun downloadFile(url: String, destination: String): Result<Unit> = FileUtils.downloadFile(url, destination)
    actual fun unzip(source: String, destination: String, maxDecompressedSize: Long): Result<Unit> =
        FileUtils.unzip(source, destination, maxDecompressedSize)
    actual fun getUnzippedSize(zipPath: String): Long = FileUtils.getUnzippedSize(zipPath)
    actual fun deleteDirectory(path: String): Boolean = FileUtils.deleteDirectory(path)
    actual fun exists(path: String): Boolean = FileUtils.exists(path)
    actual fun mkdirs(path: String): Boolean = FileUtils.mkdirs(path)
    actual fun listDirectories(path: String): List<String> = FileUtils.listDirectories(path)
    actual fun listFiles(path: String): List<String> = FileUtils.listFiles(path)
    actual fun readFile(path: String): String? = FileUtils.readFile(path)
    actual fun writeFile(path: String, content: String) = FileUtils.writeFile(path, content)
    actual fun readFileFromZip(zipPath: String, fileName: String): String? = FileUtils.readFileFromZip(zipPath, fileName)
    actual fun readBytesFromZip(zipPath: String, fileName: String): ByteArray? = FileUtils.readBytesFromZip(zipPath, fileName)

    private val WINDOWS_INSTALLER_EXTENSIONS = setOf(".msi", ".exe")
    private val LINUX_INSTALLER_EXTENSIONS = setOf(".deb", ".appimage")
    private val MAC_INSTALLER_EXTENSIONS = setOf(".dmg")
    private val DEB_AR_MAGIC = "!<arch>\n".encodeToByteArray()
    private val LINUX_PKEXEC_CANDIDATES = listOf("/usr/bin/pkexec", "/bin/pkexec")
    private val LINUX_DPKG_CANDIDATES = listOf("/usr/bin/dpkg", "/bin/dpkg")
    private const val MSIEXEC_RELATIVE_PATH = "System32\\msiexec.exe"
    private const val INSTALL_EXIT_DELAY_MS = 1500L
    private const val SHELL_EXECUTE_SUCCESS_THRESHOLD = 32L

    internal data class WindowsInstallerCommand(
        val executable: String,
        val parameters: String
    )

    private fun hasUnsafeControlChars(value: String): Boolean {
        return value.any { ch -> ch == '\u0000' || ch == '\r' || ch == '\n' || ch.isISOControl() }
    }

    /**
     * Quotes a single argument following Windows `CommandLineToArgvW` escaping rules
     * so spaces, quotes, and trailing backslashes cannot break argument boundaries.
     */
    internal fun quoteWindowsArgument(arg: String): String {
        require(!hasUnsafeControlChars(arg)) { "Windows command argument contains unsafe control characters" }
        val sb = StringBuilder(arg.length + 2)
        sb.append('"')
        var pendingBackslashes = 0
        for (ch in arg) {
            when (ch) {
                '\\' -> pendingBackslashes++
                '"' -> {
                    repeat(pendingBackslashes * 2 + 1) { sb.append('\\') }
                    sb.append('"')
                    pendingBackslashes = 0
                }
                else -> {
                    if (pendingBackslashes > 0) {
                        repeat(pendingBackslashes) { sb.append('\\') }
                        pendingBackslashes = 0
                    }
                    sb.append(ch)
                }
            }
        }
        if (pendingBackslashes > 0) {
            repeat(pendingBackslashes * 2) { sb.append('\\') }
        }
        sb.append('"')
        return sb.toString()
    }

    /**
     * Formats an `msiexec.exe` property assignment (`NAME="value"`) after rejecting
     * quotes and control characters that could inject additional installer arguments.
     */
    internal fun formatWindowsMsiProperty(propertyName: String, rawValue: String): String? {
        if (propertyName.isEmpty() || !propertyName.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }) {
            return null
        }
        if (rawValue.isBlank() || hasUnsafeControlChars(rawValue) || '"' in rawValue) {
            return null
        }
        val normalized = rawValue.replace('/', '\\')
        var trimmedTrailing = normalized
        while (trimmedTrailing.length > 3 && trimmedTrailing.endsWith('\\')) {
            trimmedTrailing = trimmedTrailing.dropLast(1)
        }
        return "$propertyName=${quoteWindowsArgument(trimmedTrailing)}"
    }

    internal fun hasValidDebArchiveHeader(file: File): Boolean {
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(DEB_AR_MAGIC.size)
                var offset = 0
                while (offset < header.size) {
                    val read = input.read(header, offset, header.size - offset)
                    if (read < 0) return false
                    offset += read
                }
                header.contentEquals(DEB_AR_MAGIC)
            }
        } catch (e: Exception) {
            Logger.w(e) { "Failed to inspect .deb archive header for ${file.path}" }
            false
        }
    }

    /**
     * Validates that [path] points to a canonical, non-symlink, non-empty regular installer file
     * strictly contained within [verifiedUpdateDir] with a platform-allowed installer extension.
     */
    internal fun validateInstallerPath(
        path: String,
        verifiedUpdateDir: File,
        isWindowsPlatform: Boolean = isWindows,
        isLinuxPlatform: Boolean = isLinux,
        isMacPlatform: Boolean = isMac
    ): File? {
        val trimmedPath = path.trim()
        if (trimmedPath.isEmpty() || hasUnsafeControlChars(trimmedPath)) {
            Logger.e { "Refusing to launch installer: path is blank or contains control characters" }
            return null
        }

        val canonicalUpdateDir = try {
            val updateDirPath = verifiedUpdateDir.toPath()
            if (!Files.isDirectory(updateDirPath)) {
                Logger.e { "Refusing to launch installer: verified update directory does not exist ($verifiedUpdateDir)" }
                return null
            }
            updateDirPath.toRealPath()
        } catch (e: Exception) {
            Logger.e(e) { "Refusing to launch installer: failed to resolve verified update directory ($verifiedUpdateDir)" }
            return null
        }

        val candidatePath = try {
            File(trimmedPath).toPath()
        } catch (e: Exception) {
            Logger.e(e) { "Refusing to launch installer: malformed path '$trimmedPath'" }
            return null
        }

        if (Files.isSymbolicLink(candidatePath)) {
            Logger.e { "Refusing to launch installer: symbolic links are not permitted ($trimmedPath)" }
            return null
        }
        if (!Files.isRegularFile(candidatePath, LinkOption.NOFOLLOW_LINKS)) {
            Logger.e { "Refusing to launch installer: file not found or not a regular file ($trimmedPath)" }
            return null
        }

        val canonicalFile = try {
            candidatePath.toRealPath()
        } catch (e: Exception) {
            Logger.e(e) { "Refusing to launch installer: failed to canonicalize '$trimmedPath'" }
            return null
        }

        if (canonicalFile.parent != canonicalUpdateDir) {
            Logger.e {
                "Refusing to launch installer not directly inside verified update directory: " +
                    "file='$canonicalFile', updateDir='$canonicalUpdateDir'"
            }
            return null
        }

        val fileName = canonicalFile.fileName?.toString()
        if (fileName.isNullOrBlank() ||
            fileName.startsWith("-") ||
            fileName.contains("..") ||
            hasUnsafeControlChars(fileName) ||
            '"' in fileName ||
            '\'' in fileName ||
            ':' in fileName ||
            '/' in fileName ||
            '\\' in fileName
        ) {
            Logger.e { "Refusing to launch installer with unsafe filename '$fileName'" }
            return null
        }

        val lowerName = fileName.lowercase()
        val allowedExtensions = when {
            isWindowsPlatform -> WINDOWS_INSTALLER_EXTENSIONS
            isLinuxPlatform -> LINUX_INSTALLER_EXTENSIONS
            isMacPlatform -> MAC_INSTALLER_EXTENSIONS
            else -> emptySet()
        }
        if (allowedExtensions.none { lowerName.endsWith(it) }) {
            Logger.e { "Refusing to launch installer with disallowed extension: '$fileName'" }
            return null
        }

        val fileSize = try {
            Files.size(canonicalFile)
        } catch (e: Exception) {
            Logger.e(e) { "Refusing to launch installer: failed to read file size for '$canonicalFile'" }
            return null
        }
        if (fileSize <= 0L) {
            Logger.e { "Refusing to launch installer: installer file is empty ($canonicalFile)" }
            return null
        }

        val resolvedFile = canonicalFile.toFile()
        if (isLinuxPlatform && lowerName.endsWith(".deb") && !hasValidDebArchiveHeader(resolvedFile)) {
            Logger.e { "Refusing to launch malformed .deb package (invalid ar archive header): $resolvedFile" }
            return null
        }

        return resolvedFile
    }

    /**
     * Builds the Windows ShellExecute executable and properly quoted argument string
     * for a validated canonical `.msi` or `.exe` installer.
     */
    internal fun buildWindowsInstallerCommand(
        canonicalInstaller: File,
        currentInstallDir: String?,
        systemRoot: String? = System.getenv("SystemRoot")
    ): WindowsInstallerCommand? {
        val rawInstallerPath = canonicalInstaller.path
        if (hasUnsafeControlChars(rawInstallerPath) || '"' in rawInstallerPath) {
            Logger.e { "Refusing Windows installer launch: canonical path contains unsafe characters" }
            return null
        }

        val normalizedPath = rawInstallerPath.replace('/', '\\')
        val validatedInstallDir = currentInstallDir?.trim()?.takeIf { it.isNotEmpty() }?.let { dir ->
            runCatching {
                val dirFile = File(dir).canonicalFile
                if (dirFile.isDirectory) dirFile.path else null
            }.getOrNull()
        }
        val installDirProperty = validatedInstallDir?.let { dir ->
            formatWindowsMsiProperty("INSTALLDIR", dir).also { formatted ->
                if (formatted == null) {
                    Logger.w { "Ignoring unsafe current install directory for installer arguments" }
                }
            }
        }

        return when {
            normalizedPath.endsWith(".msi", ignoreCase = true) -> {
                val msiexecCandidate = systemRoot?.trim()?.takeIf { it.isNotEmpty() }?.let { root ->
                    File(root, MSIEXEC_RELATIVE_PATH)
                }
                if (msiexecCandidate == null || !msiexecCandidate.isFile) {
                    Logger.e {
                        "Refusing Windows .msi launch: System32\\msiexec.exe could not be resolved from SystemRoot"
                    }
                    return null
                }
                val executable = msiexecCandidate.canonicalPath
                val baseParams = "/i ${quoteWindowsArgument(normalizedPath)}"
                val params = if (installDirProperty != null) "$baseParams $installDirProperty" else baseParams
                WindowsInstallerCommand(executable = executable, parameters = params)
            }

            normalizedPath.endsWith(".exe", ignoreCase = true) -> {
                WindowsInstallerCommand(
                    executable = normalizedPath,
                    parameters = installDirProperty ?: ""
                )
            }

            else -> {
                Logger.e { "Unsupported Windows installer extension for '$normalizedPath'" }
                null
            }
        }
    }

    private fun resolveFirstExecutable(candidates: List<String>): File? {
        return candidates.asSequence()
            .map { File(it) }
            .firstOrNull { it.isFile && it.canExecute() }
    }

    /**
     * Builds a hardened argv list for installing a validated canonical `.deb` package
     * via absolute-path `pkexec` + `dpkg -i -- <canonicalPath>`. Fails closed if binaries
     * are missing or the `.deb` file is malformed.
     */
    internal fun buildLinuxDebInstallCommand(
        canonicalInstaller: File,
        pkexecBinary: File? = resolveFirstExecutable(LINUX_PKEXEC_CANDIDATES),
        dpkgBinary: File? = resolveFirstExecutable(LINUX_DPKG_CANDIDATES)
    ): List<String>? {
        val candidatePath = canonicalInstaller.toPath()
        if (Files.isSymbolicLink(candidatePath) ||
            !Files.isRegularFile(candidatePath, LinkOption.NOFOLLOW_LINKS)
        ) {
            Logger.e { "Refusing Linux .deb install: installer must be a non-symlink regular file" }
            return null
        }

        val resolvedPath = try {
            candidatePath.toRealPath()
        } catch (e: Exception) {
            Logger.e(e) { "Refusing Linux .deb install: failed to canonicalize path" }
            return null
        }
        val canonicalPath = resolvedPath.toString()
        val name = resolvedPath.fileName?.toString().orEmpty()
        if (!name.endsWith(".deb", ignoreCase = true) ||
            name.startsWith("-") ||
            hasUnsafeControlChars(canonicalPath) ||
            !hasValidDebArchiveHeader(resolvedPath.toFile())
        ) {
            Logger.e { "Refusing Linux .deb install: invalid or malformed .deb package '$canonicalPath'" }
            return null
        }

        if (pkexecBinary == null || !pkexecBinary.isFile || !pkexecBinary.canExecute()) {
            Logger.e { "Refusing Linux .deb install: pkexec binary not found or not executable" }
            return null
        }
        if (dpkgBinary == null || !dpkgBinary.isFile || !dpkgBinary.canExecute()) {
            Logger.e { "Refusing Linux .deb install: dpkg binary not found or not executable" }
            return null
        }

        return listOf(
            pkexecBinary.absolutePath,
            dpkgBinary.absolutePath,
            "-i",
            "--",
            canonicalPath
        )
    }

    private fun resolveVerifiedUpdateDir(): File? {
        val dirPath = runCatching { PlatformPathUtils.getAppDataDir() }.getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: runCatching { SystemConfigDetector.detect().getAppDataDir() }.getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: return null
        return File(dirPath)
    }

    private fun getCurrentInstallDir(): String? {
        return try {
            val exePath = ProcessHandle.current().info().command().orElse(null) ?: return null
            val file = File(exePath)
            val name = file.name.lowercase()
            if (name.contains("java") || name.contains("idea") || name.contains("kotlinc")) {
                return null
            }
            file.parentFile?.canonicalPath
        } catch (e: Exception) {
            null
        }
    }

    actual suspend fun installUpdate(path: String) {
        val launched = withContext(Dispatchers.IO) {
            val verifiedUpdateDir = resolveVerifiedUpdateDir()
            if (verifiedUpdateDir == null) {
                Logger.e { "Refusing to launch installer: verified update directory could not be resolved" }
                return@withContext false
            }

            val canonicalInstaller = validateInstallerPath(
                path = path,
                verifiedUpdateDir = verifiedUpdateDir
            ) ?: return@withContext false

            val currentInstallDir = getCurrentInstallDir()
            Logger.i {
                "Launching verified installer: ${canonicalInstaller.absolutePath} " +
                    "(Target Dir: ${currentInstallDir ?: "Default"})"
            }

            try {
                when {
                    isWindows -> {
                        val command = buildWindowsInstallerCommand(canonicalInstaller, currentInstallDir) ?: return@withContext false
                        Logger.i { "Executing ShellExecute: ${command.executable} ${command.parameters}" }

                        val result = Shell32.INSTANCE.ShellExecute(
                            null,
                            "open",
                            command.executable,
                            command.parameters.ifEmpty { null },
                            null,
                            WinUser.SW_SHOWNORMAL
                        )

                        val resultCode = Pointer.nativeValue(result.toPointer())
                        if (resultCode <= SHELL_EXECUTE_SUCCESS_THRESHOLD) {
                            throw Exception("ShellExecute failed with code $resultCode")
                        }
                    }

                    isLinux -> {
                        val lowerName = canonicalInstaller.name.lowercase()
                        when {
                            lowerName.endsWith(".deb") -> {
                                val command = buildLinuxDebInstallCommand(canonicalInstaller) ?: return@withContext false
                                Logger.i { "Executing Linux .deb installer: ${command.joinToString(" ")}" }
                                ProcessBuilder(command).start()
                            }

                            lowerName.endsWith(".appimage") -> {
                                Desktop.getDesktop().open(canonicalInstaller)
                            }

                            else -> {
                                Logger.e { "Refusing unsupported Linux installer file: ${canonicalInstaller.name}" }
                                return@withContext false
                            }
                        }
                    }

                    isMac -> {
                        if (canonicalInstaller.name.endsWith(".dmg", ignoreCase = true)) {
                            Desktop.getDesktop().open(canonicalInstaller)
                        } else {
                            Logger.e { "Refusing unsupported macOS installer file: ${canonicalInstaller.name}" }
                            return@withContext false
                        }
                    }

                    else -> {
                        Logger.e { "Refusing installer launch on unsupported operating system" }
                        return@withContext false
                    }
                }
                true
            } catch (e: Exception) {
                Logger.e(e) { "Failed to launch installer at ${canonicalInstaller.absolutePath}" }
                false
            }
        }

        if (launched) {
            delay(INSTALL_EXIT_DELAY_MS)
            Logger.i { "Application exiting for update installation" }
            System.exit(0)
        }
    }

    actual suspend fun saveFile(baseName: String, extension: String, bytes: ByteArray): String? {
        return try {
            val file = FileKit.openFileSaver(
                suggestedName = baseName,
                defaultExtension = extension
            )
            if (file != null) {
                val pathStr = file.toKotlinxIoPath().toString()
                withContext(Dispatchers.IO) {
                    java.io.File(pathStr).writeBytes(bytes)
                }
                pathStr
            } else {
                null
            }
        } catch (e: Exception) {
            Logger.e(e) { "Failed to save file using FileKit" }
            null
        }
    }

    private fun buildFileKitType(allowedExtensions: List<String>): FileKitType {
        return if (allowedExtensions.isEmpty()) {
            FileKitType.File()
        } else {
            FileKitType.File(extensions = allowedExtensions)
        }
    }

    actual suspend fun pickFile(title: String, allowedExtensions: List<String>): String? {
        return FileKit.openFilePicker(
            type = buildFileKitType(allowedExtensions),
            dialogSettings = FileKitDialogSettings(title = title)
        )?.toKotlinxIoPath()?.toString()
    }

    actual suspend fun pickFiles(title: String, allowedExtensions: List<String>): List<String> {
        return FileKit.openFilePicker(
            type = buildFileKitType(allowedExtensions),
            mode = FileKitMode.Multiple(),
            dialogSettings = FileKitDialogSettings(title = title)
        )?.map { it.toKotlinxIoPath().toString() } ?: emptyList()
    }

    actual fun readBytes(path: String): ByteArray? = FileUtils.readBytes(path)
    actual fun writeBytes(path: String, bytes: ByteArray) {
        val file = java.io.File(path)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
    }

    actual fun zipEntries(entries: Map<String, String>): ByteArray =
        FileUtils.zipEntries(entries.mapValues { it.value.encodeToByteArray() })

    actual fun unzipEntries(bytes: ByteArray): Map<String, String> =
        FileUtils.unzipEntries(bytes)

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    actual fun clipEntryOf(text: String): androidx.compose.ui.platform.ClipEntry {
        return androidx.compose.ui.platform.ClipEntry(java.awt.datatransfer.StringSelection(text))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    actual suspend fun readClipboardText(clipboard: Clipboard): String? {
        val transferable = clipboard.getClipEntry()?.nativeClipEntry as? Transferable ?: return null
        if (!transferable.isDataFlavorSupported(DataFlavor.stringFlavor)) return null
        return runCatching {
            transferable.getTransferData(DataFlavor.stringFlavor) as? String
        }.getOrNull()
    }

    actual fun calculateFileChecksum(path: String, algorithm: String): String? =
        FileUtils.calculateFileChecksum(path)

    actual fun openFolder(path: String) {
        try {
            val cleanPath = path.trim('"', '\'')
            val file = File(cleanPath)
            if (file.exists()) {
                val isWindows = System.getProperty("os.name").lowercase().contains("win")
                if (file.isDirectory) {
                    try {
                        Desktop.getDesktop().open(file)
                    } catch (e: Exception) {
                        if (isWindows) {
                            ProcessBuilder("explorer.exe", file.absolutePath).start()
                        } else {
                            throw e
                        }
                    }
                } else {
                    if (isWindows) {
                        try {
                            ProcessBuilder("explorer.exe", "/select,", file.absolutePath).start()
                        } catch (_: Exception) {
                            Desktop.getDesktop().open(file)
                        }
                    } else {
                        try {
                            Desktop.getDesktop().open(file)
                        } catch (_: Exception) {
                            file.parentFile?.let { Desktop.getDesktop().open(it) }
                        }
                    }
                }
            } else {
                Logger.w { "Folder or file does not exist: $path" }
            }
        } catch (e: Exception) {
            Logger.e(e) { "Failed to open folder $path" }
        }
    }

    actual fun horizontalResizePointerIcon(): androidx.compose.ui.input.pointer.PointerIcon =
        androidx.compose.ui.input.pointer.PointerIcon(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.E_RESIZE_CURSOR))

    actual fun verticalResizePointerIcon(): androidx.compose.ui.input.pointer.PointerIcon =
        androidx.compose.ui.input.pointer.PointerIcon(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.S_RESIZE_CURSOR))

    actual fun diagonalResizePointerIcon(): androidx.compose.ui.input.pointer.PointerIcon =
        androidx.compose.ui.input.pointer.PointerIcon(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.SE_RESIZE_CURSOR))

    actual fun sampleScreenColorAtCursor(): Color? {
        return try {
            val mousePoint = java.awt.MouseInfo.getPointerInfo()?.location ?: return null
            val robot = cachedRobot ?: return null
            val awtColor = robot.getPixelColor(mousePoint.x, mousePoint.y)
            Color(awtColor.red, awtColor.green, awtColor.blue, awtColor.alpha)
        } catch (e: Throwable) {
            Logger.w(e) { "Failed to sample color at cursor" }
            null
        }
    }
}

interface PortalSettings : DBusInterface {
    fun Read(suite: String, key: String): Variant<*>
}
