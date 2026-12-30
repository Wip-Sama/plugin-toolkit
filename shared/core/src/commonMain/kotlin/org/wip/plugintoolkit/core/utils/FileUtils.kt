package org.wip.plugintoolkit.core.utils

const val DEFAULT_MAX_UNZIP_BYTES: Long = 100L * 1024L * 1024L
const val DEFAULT_MAX_IN_MEMORY_UNZIP_BYTES: Long = 50L * 1024L * 1024L
const val DEFAULT_MAX_ZIP_ENTRIES: Int = 10_000

expect object FileUtils {
    val isWindows: Boolean
    val isLinux: Boolean
    val isMac: Boolean

    fun copyFile(source: String, destination: String)
    fun copyDirectory(source: String, destination: String): Boolean
    fun downloadFile(url: String, destination: String): Result<Unit>
    fun unzip(
        source: String,
        destination: String,
        maxDecompressedSize: Long = DEFAULT_MAX_UNZIP_BYTES,
        maxEntries: Int = DEFAULT_MAX_ZIP_ENTRIES
    ): Result<Unit>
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
    fun readBytes(path: String): ByteArray?
    fun zipEntries(entries: Map<String, ByteArray>): ByteArray
    fun unzipEntries(
        zipBytes: ByteArray,
        maxDecompressedSize: Long = DEFAULT_MAX_IN_MEMORY_UNZIP_BYTES,
        maxEntries: Int = DEFAULT_MAX_ZIP_ENTRIES
    ): Map<String, String>
    fun unzipBytesEntries(
        zipBytes: ByteArray,
        maxDecompressedSize: Long = DEFAULT_MAX_IN_MEMORY_UNZIP_BYTES,
        maxEntries: Int = DEFAULT_MAX_ZIP_ENTRIES
    ): Map<String, ByteArray>
    fun calculateFileChecksum(path: String): String?
}

