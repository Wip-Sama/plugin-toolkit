package org.wip.plugintoolkit.control.local

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.control.protocol.ControlJson
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path as NioPath
import java.nio.file.attribute.BasicFileAttributes

private const val TAIL_CHUNK_SIZE_BYTES = 8_192
private const val BYTE_CR = 0x0D
private const val BYTE_LF = 0x0A
private const val UTF8_CONTINUATION_MASK = 0xC0
private const val UTF8_CONTINUATION_PREFIX = 0x80

internal actual suspend fun readLastLinesBounded(
    filePath: String,
    maxLines: Int,
    maxBytes: Long
): List<String> = withContext(Dispatchers.IO) {
    val targetLines = maxLines.coerceAtLeast(1)
    val byteBudget = maxBytes.coerceAtLeast(1L)

    RandomAccessFile(File(filePath), "r").use { raf ->
        val fileLength = raf.length()
        if (fileLength == 0L) return@withContext emptyList()

        val chunks = ArrayDeque<ByteArray>()
        var pos = fileLength
        var totalBytesRead = 0L
        var nonEmptyLineCount = 0
        var currentLineHasContent = false
        var stoppedOnLineLimit = false

        while (pos > 0L && totalBytesRead < byteBudget) {
            val remainingBudget = byteBudget - totalBytesRead
            val toRead = minOf(TAIL_CHUNK_SIZE_BYTES.toLong(), pos, remainingBudget).toInt()
            pos -= toRead
            raf.seek(pos)

            val buffer = ByteArray(toRead)
            raf.readFully(buffer)
            totalBytesRead += toRead

            var sliceStart = 0
            for (i in toRead - 1 downTo 0) {
                val b = buffer[i].toInt() and 0xFF
                if (b == BYTE_LF || b == BYTE_CR) {
                    if (currentLineHasContent) {
                        nonEmptyLineCount++
                        currentLineHasContent = false
                        if (nonEmptyLineCount >= targetLines) {
                            sliceStart = i + 1
                            stoppedOnLineLimit = true
                            break
                        }
                    }
                } else {
                    currentLineHasContent = true
                }
            }

            if (stoppedOnLineLimit) {
                if (sliceStart < toRead) {
                    chunks.addFirst(buffer.copyOfRange(sliceStart, toRead))
                }
                break
            } else {
                chunks.addFirst(buffer)
            }
        }

        if (chunks.isEmpty()) return@withContext emptyList()

        val combinedSize = chunks.sumOf { it.size }
        val raw = ByteArray(combinedSize)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(raw, destinationOffset = offset)
            offset += chunk.size
        }

        val hitByteCapMidFile = !stoppedOnLineLimit && pos > 0L
        if (hitByteCapMidFile) {
            raf.seek(pos - 1L)
            val prevByte = raf.read()
            var start = 0
            while (start < raw.size && (raw[start].toInt() and UTF8_CONTINUATION_MASK) == UTF8_CONTINUATION_PREFIX) {
                start++
            }
            val decoded = String(raw, start, raw.size - start, Charsets.UTF_8)
                .lines()
                .filter { it.isNotEmpty() }
            val trimmed = if (prevByte != BYTE_LF && prevByte != BYTE_CR && decoded.size > 1) {
                decoded.drop(1)
            } else {
                decoded
            }
            return@withContext trimmed.takeLast(targetLines)
        }

        String(raw, Charsets.UTF_8)
            .lines()
            .filter { it.isNotEmpty() }
            .takeLast(targetLines)
    }
}

internal actual fun countOrphanSandboxesInRoot(root: String, activeJobIds: Set<String>): Int {
    val jobsDirNio = File(root, ScratchDiskManager.JOBS_SUBDIR).toPath()
    if (!Files.exists(jobsDirNio, LinkOption.NOFOLLOW_LINKS)) return 0
    if (isSymlinkOrJunction(jobsDirNio)) return 0
    if (!Files.isDirectory(jobsDirNio, LinkOption.NOFOLLOW_LINKS)) return 0

    var count = 0
    try {
        Files.newDirectoryStream(jobsDirNio).use { stream ->
            for (entryNio in stream) {
                if (isSymlinkOrJunction(entryNio)) continue
                if (!Files.isDirectory(entryNio, LinkOption.NOFOLLOW_LINKS)) continue

                val jobId = entryNio.fileName.toString()
                if (!ScratchDiskManager.SAFE_SEGMENT_REGEX.matches(jobId) ||
                    jobId == "." ||
                    jobId == ".." ||
                    jobId.contains("..")
                ) {
                    continue
                }
                if (jobId in activeJobIds) continue

                val sandboxNio = entryNio.resolve(ScratchDiskManager.SANDBOX_SUBDIR)
                if (Files.exists(sandboxNio, LinkOption.NOFOLLOW_LINKS)) {
                    count++
                }
            }
        }
    } catch (e: Exception) {
        Logger.w(e) { "countOrphanSandboxesInRoot: Failed scanning '$jobsDirNio'" }
    }
    return count
}

internal actual fun readManifestPluginIdFromJar(filePath: String): String? {
    return try {
        val fs = RealFileSystem()
        if (!fs.exists(filePath)) return null
        val content = fs.readFileFromZip(filePath, "manifest.json")
            ?: fs.readFileFromZip(filePath, "META-INF/manifest.json")
            ?: return null
        ControlJson.decodeFromString<PluginManifest>(content).plugin.id
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Logger.w { "readManifestPluginIdFromJar: Failed to parse manifest from '$filePath': ${e.message}" }
        null
    }
}

private fun isSymlinkOrJunction(nioPath: NioPath): Boolean {
    if (!Files.exists(nioPath, LinkOption.NOFOLLOW_LINKS)) return false
    val attrs = Files.readAttributes(nioPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (Files.isSymbolicLink(nioPath) || attrs.isSymbolicLink) return true
    return FileUtils.isWindows && attrs.isOther
}
