package org.wip.plugintoolkit.core.utils

import androidx.compose.ui.graphics.Color

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect object PlatformUtils {
    val isWindows: Boolean
    val isLinux: Boolean
    val isMac: Boolean
    suspend fun getSystemAccentColor(): Color?
    suspend fun pickFolder(): String?
    suspend fun pickFolder(title: String): String?
    suspend fun pickFile(): String?
    fun copyFile(source: String, destination: String)
    fun copyDirectory(source: String, destination: String): Boolean
    fun downloadFile(url: String, destination: String): Result<Unit>
    fun unzip(source: String, destination: String, maxDecompressedSize: Long = 100 * 1024 * 1024): Result<Unit>
    fun getUnzippedSize(zipPath: String): Long
    fun deleteDirectory(path: String): Boolean
    fun exists(path: String): Boolean
    fun mkdirs(path: String): Boolean
    fun listDirectories(path: String): List<String>
    fun listFiles(path: String): List<String>
    fun readFile(path: String): String?
    fun writeFile(path: String, content: String)
    fun readFileFromZip(zipPath: String, fileName: String): String?
    fun readBytesFromZip(zipPath: String, fileName: String): ByteArray?
    suspend fun installUpdate(path: String)
    suspend fun saveFile(baseName: String, extension: String, bytes: ByteArray): String?
    suspend fun pickFile(title: String, allowedExtensions: List<String>): String?
    suspend fun pickFiles(title: String, allowedExtensions: List<String> = emptyList()): List<String>
    fun readBytes(path: String): ByteArray?
    fun writeBytes(path: String, bytes: ByteArray)
    fun zipEntries(entries: Map<String, String>): ByteArray
    fun unzipEntries(bytes: ByteArray): Map<String, String>
    fun clipEntryOf(text: String): androidx.compose.ui.platform.ClipEntry
    suspend fun readClipboardText(clipboard: androidx.compose.ui.platform.Clipboard): String?
    fun calculateFileChecksum(path: String, algorithm: String = "SHA-256"): String?
    fun openFolder(path: String)
    fun horizontalResizePointerIcon(): androidx.compose.ui.input.pointer.PointerIcon
    fun verticalResizePointerIcon(): androidx.compose.ui.input.pointer.PointerIcon
    fun diagonalResizePointerIcon(): androidx.compose.ui.input.pointer.PointerIcon
    fun sampleScreenColorAtCursor(): Color?
}
