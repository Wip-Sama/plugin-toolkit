package org.wip.plugintoolkit.core.utils

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FileUtilsTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setup() {
        tempDir = Files.createTempDirectory("plugintoolkit_fileutils_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        FileUtils.deleteDirectory(tempDir.absolutePath)
    }

    @Test
    fun testUnzipRejectsZipSlipTraversalVariants() {
        val maliciousNames = listOf(
            "../escaped.txt",
            "..\\escaped_backslash.txt",
            "nested/../../escaped_nested.txt",
            "../dest_sibling/escaped_sibling.txt",
            "/etc/escaped_abs.txt",
            "C:/Windows/escaped_drive.txt",
            "C:escaped_drive_relative.txt"
        )

        for ((index, badName) in maliciousNames.withIndex()) {
            val zipFile = File(tempDir, "slip_$index.zip")
            val destDir = File(tempDir, "dest_$index")
            val siblingDir = File(tempDir, "dest_sibling")
            writeRawZip(zipFile, listOf(badName to "pwned".toByteArray(Charsets.UTF_8)))

            val result = FileUtils.unzip(zipFile.absolutePath, destDir.absolutePath)
            assertTrue(result.isFailure, "Expected Zip-Slip entry '$badName' to be rejected")
            assertFalse(File(tempDir, "escaped.txt").exists(), "Escaped file must not exist for '$badName'")
            assertFalse(File(tempDir, "escaped_backslash.txt").exists(), "Backslash escaped file must not exist")
            assertFalse(File(tempDir, "escaped_nested.txt").exists(), "Nested escaped file must not exist")
            assertFalse(File(siblingDir, "escaped_sibling.txt").exists(), "Sibling prefix escape must not exist")
        }
    }

    @Test
    fun testUnzipEnforcesStreamingByteCapEvenWithSpoofedZeroHeaderSize() {
        val zipFile = File(tempDir, "spoofed_bomb.zip")
        val destDir = File(tempDir, "bomb_dest")
        val payload = ByteArray(128 * 1024) { 'A'.code.toByte() }
        writeRawZip(zipFile, listOf("bomb.txt" to payload))

        // Spoof the uncompressed size in the ZIP central directory and local header to 0
        val patchedBytes = spoofZipUncompressedSizesToZero(zipFile.readBytes())
        zipFile.writeBytes(patchedBytes)

        // Confirm header-only inspection is indeed fooled (0 bytes), proving unzip() cannot rely on it
        assertEquals(0L, FileUtils.getUnzippedSize(zipFile.absolutePath))

        val result = FileUtils.unzip(
            source = zipFile.absolutePath,
            destination = destDir.absolutePath,
            maxDecompressedSize = 4096L
        )
        assertTrue(result.isFailure, "Streaming unzip must reject payload exceeding maxDecompressedSize even when header size is spoofed to 0")
        assertFalse(File(destDir, "bomb.txt").exists(), "Partially extracted overflowing file must be cleaned up")
    }

    @Test
    fun testUnzipEnforcesMaxEntryCount() {
        val zipFile = File(tempDir, "many_entries.zip")
        val destDir = File(tempDir, "many_dest")
        val entries = (1..8).map { "file_$it.txt" to "content-$it".toByteArray(Charsets.UTF_8) }
        writeRawZip(zipFile, entries)

        val rejected = FileUtils.unzip(
            source = zipFile.absolutePath,
            destination = destDir.absolutePath,
            maxDecompressedSize = 1024 * 1024L,
            maxEntries = 5
        )
        assertTrue(rejected.isFailure, "unzip() must reject archives exceeding maxEntries")

        val destAllowed = File(tempDir, "many_dest_ok")
        val accepted = FileUtils.unzip(
            source = zipFile.absolutePath,
            destination = destAllowed.absolutePath,
            maxDecompressedSize = 1024 * 1024L,
            maxEntries = 8
        )
        assertTrue(accepted.isSuccess, "unzip() should succeed when entry count equals maxEntries")
        assertEquals("content-8", File(destAllowed, "file_8.txt").readText())
    }

    @Test
    fun testUnzipEntriesAndBytesEntriesEnforceByteCapAndEntryCap() {
        val largeContent = "B".repeat(64 * 1024)
        val bombZipBytes = FileUtils.zipEntries(mapOf("flow.json" to largeContent.toByteArray(Charsets.UTF_8)))

        assertFailsWith<IOException>("unzipEntries must enforce streaming maxDecompressedSize") {
            FileUtils.unzipEntries(bombZipBytes, maxDecompressedSize = 4096L)
        }
        assertFailsWith<IOException>("unzipBytesEntries must enforce streaming maxDecompressedSize") {
            FileUtils.unzipBytesEntries(bombZipBytes, maxDecompressedSize = 4096L)
        }

        // Cumulative multi-entry cap check
        val multiEntries = mapOf(
            "a.txt" to "X".repeat(2000).toByteArray(Charsets.UTF_8),
            "b.txt" to "Y".repeat(2000).toByteArray(Charsets.UTF_8),
            "c.txt" to "Z".repeat(2000).toByteArray(Charsets.UTF_8)
        )
        val multiZip = FileUtils.zipEntries(multiEntries)
        assertFailsWith<IOException>("Cumulative decompressed bytes across entries must enforce maxDecompressedSize") {
            FileUtils.unzipEntries(multiZip, maxDecompressedSize = 5000L)
        }
        assertFailsWith<IOException>("unzipEntries must enforce maxEntries") {
            FileUtils.unzipEntries(multiZip, maxDecompressedSize = 10_000L, maxEntries = 2)
        }

        // Normal extraction within limits succeeds
        val ok = FileUtils.unzipEntries(multiZip, maxDecompressedSize = 6000L, maxEntries = 3)
        assertEquals(3, ok.size)
        assertEquals("X".repeat(2000), ok["a.txt"])
    }

    @Test
    fun testDownloadFileRejectsNonHttpSchemes() {
        val localSecret = File(tempDir, "local_secret.txt").apply { writeText("top-secret") }
        val destFile = File(tempDir, "downloaded.txt")

        val blockedUrls = listOf(
            localSecret.toURI().toString(),
            "file:///etc/passwd",
            "ftp://example.com/resource.bin",
            "jar:file:///tmp/test.jar!/manifest.json",
            "data:text/plain,hello",
            "http:///missing-host"
        )

        for (blockedUrl in blockedUrls) {
            val result = FileUtils.downloadFile(blockedUrl, destFile.absolutePath)
            assertTrue(result.isFailure, "downloadFile must reject unsupported/unsafe URL: $blockedUrl")
            assertFalse(destFile.exists(), "Destination file must not be created for rejected URL: $blockedUrl")
        }
    }

    @Test
    fun testDownloadFileHttpSuccessRedirectValidationAndTimeout() {
        val payload = "hello-http-download"
        val destOk = File(tempDir, "http_ok.txt")

        // 1. Valid HTTP 200 download over loopback
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val thread = Thread {
                server.accept().use { client ->
                    drainHttpRequest(client)
                    val out = OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8)
                    out.write(
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Length: ${payload.length}\r\n" +
                            "Connection: close\r\n\r\n" +
                            payload
                    )
                    out.flush()
                }
            }.apply { isDaemon = true; start() }

            val result = FileUtils.downloadFile(
                url = "http://127.0.0.1:${server.localPort}/file.txt",
                destination = destOk.absolutePath,
                connectTimeoutMs = 2000,
                readTimeoutMs = 2000
            )
            thread.join(2000)
            assertTrue(result.isSuccess, "Expected HTTP 200 download to succeed: ${result.exceptionOrNull()}")
            assertEquals(payload, destOk.readText(Charsets.UTF_8))
        }

        // 2. HTTP 302 redirecting to file:// must be blocked
        val destRedirect = File(tempDir, "http_bad_redirect.txt")
        val secretFile = File(tempDir, "secret_redirect_target.txt").apply { writeText("secret") }
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val thread = Thread {
                server.accept().use { client ->
                    drainHttpRequest(client)
                    val out = OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8)
                    out.write(
                        "HTTP/1.1 302 Found\r\n" +
                            "Location: ${secretFile.toURI()}\r\n" +
                            "Content-Length: 0\r\n" +
                            "Connection: close\r\n\r\n"
                    )
                    out.flush()
                }
            }.apply { isDaemon = true; start() }

            val result = FileUtils.downloadFile(
                url = "http://127.0.0.1:${server.localPort}/redirect",
                destination = destRedirect.absolutePath,
                connectTimeoutMs = 2000,
                readTimeoutMs = 2000
            )
            thread.join(2000)
            assertTrue(result.isFailure, "Redirect to file:// must be rejected")
            assertFalse(destRedirect.exists(), "Destination file must not exist after blocked redirect")
        }

        // 3. Stalled server triggers explicit read timeout
        val destTimeout = File(tempDir, "http_timeout.txt")
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val thread = Thread {
                try {
                    server.accept().use {
                        Thread.sleep(2000)
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }

            val result = FileUtils.downloadFile(
                url = "http://127.0.0.1:${server.localPort}/hang",
                destination = destTimeout.absolutePath,
                connectTimeoutMs = 1000,
                readTimeoutMs = 200
            )
            assertTrue(result.isFailure, "Stalled HTTP server must time out")
            val error = result.exceptionOrNull()
            assertNotNull(error)
            assertTrue(
                error is SocketTimeoutException || error.cause is SocketTimeoutException,
                "Expected SocketTimeoutException, got ${error::class.java.name}: ${error.message}"
            )
            assertFalse(destTimeout.exists())
            thread.interrupt()
        }
    }

    @Test
    fun testDeleteDirectoryDoesNotTraverseSymlinksOrJunctions() {
        val externalDir = File(tempDir, "external_protected").apply { mkdirs() }
        val externalFile = File(externalDir, "keep_me.txt").apply { writeText("do-not-delete") }
        val externalNested = File(externalDir, "sub/nested_keep.txt").apply {
            parentFile.mkdirs()
            writeText("nested-do-not-delete")
        }

        var testedAtLeastOneLinkType = false

        // Test 1: POSIX / Windows symbolic link (when OS privileges allow)
        val symlinkSandbox = File(tempDir, "sandbox_symlink").apply { mkdirs() }
        File(symlinkSandbox, "local_temp.txt").writeText("delete-me")
        val linkPath = File(symlinkSandbox, "link_to_external").toPath()
        val symlinkCreated = try {
            Files.createSymbolicLink(linkPath, externalDir.toPath())
            true
        } catch (_: Exception) {
            false
        }

        if (symlinkCreated) {
            testedAtLeastOneLinkType = true
            // Also include a broken symlink inside the sandbox
            val brokenLink = File(symlinkSandbox, "broken_link").toPath()
            Files.createSymbolicLink(brokenLink, File(tempDir, "nonexistent_target").toPath())

            assertTrue(FileUtils.deleteDirectory(symlinkSandbox.absolutePath))
            assertFalse(symlinkSandbox.exists(), "Sandbox directory must be deleted")
            assertTrue(externalDir.exists(), "External directory targeted by symlink must remain intact")
            assertTrue(externalFile.exists(), "External file must not be deleted through symlink")
            assertEquals("do-not-delete", externalFile.readText())
            assertTrue(externalNested.exists(), "External nested file must not be deleted through symlink")

            // Direct deletion of a symlink root must unlink only the symlink
            val directLink = File(tempDir, "direct_symlink").toPath()
            Files.createSymbolicLink(directLink, externalDir.toPath())
            assertTrue(FileUtils.deleteDirectory(directLink.toString()))
            assertFalse(Files.exists(directLink, LinkOption.NOFOLLOW_LINKS))
            assertTrue(externalFile.exists())
        }

        // Test 2: Windows NTFS directory junction (works without admin/Developer Mode)
        if (FileUtils.isWindows) {
            val junctionSandbox = File(tempDir, "sandbox_junction").apply { mkdirs() }
            File(junctionSandbox, "local_temp.txt").writeText("delete-me")
            val junctionLink = File(junctionSandbox, "junction_to_external")
            assertTrue(
                createWindowsJunction(junctionLink, externalDir),
                "Failed to create Windows NTFS junction for regression test"
            )
            testedAtLeastOneLinkType = true

            // Sanity check that the junction genuinely resolves to externalDir before deletion
            assertTrue(File(junctionLink, "keep_me.txt").exists(), "Junction should resolve to external file before deletion")

            assertTrue(FileUtils.deleteDirectory(junctionSandbox.absolutePath))
            assertFalse(junctionSandbox.exists(), "Junction sandbox directory must be deleted")
            assertTrue(externalDir.exists(), "External directory targeted by NTFS junction must remain intact")
            assertTrue(externalFile.exists(), "External file must not be deleted through NTFS junction")
            assertEquals("do-not-delete", externalFile.readText())
            assertTrue(externalNested.exists(), "External nested file must not be deleted through NTFS junction")

            // Direct deletion of a junction root must unlink only the junction
            val directJunction = File(tempDir, "direct_junction")
            assertTrue(createWindowsJunction(directJunction, externalDir))
            assertTrue(FileUtils.deleteDirectory(directJunction.absolutePath))
            assertFalse(Files.exists(directJunction.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertTrue(externalFile.exists())

            // Broken/dangling Windows NTFS junction inside sandbox must also be unlinked cleanly
            val danglingTarget = File(tempDir, "dangling_target").apply { mkdirs() }
            val brokenJunctionSandbox = File(tempDir, "sandbox_broken_junction").apply { mkdirs() }
            val brokenJunction = File(brokenJunctionSandbox, "broken_junction")
            assertTrue(createWindowsJunction(brokenJunction, danglingTarget))
            assertTrue(danglingTarget.delete(), "Target directory should be removed to make junction dangling")
            assertTrue(Files.exists(brokenJunction.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertTrue(
                FileUtils.deleteDirectory(brokenJunctionSandbox.absolutePath),
                "deleteDirectory must cleanly delete sandbox containing a broken NTFS junction"
            )
            assertFalse(Files.exists(brokenJunctionSandbox.toPath(), LinkOption.NOFOLLOW_LINKS))
        }

        assertTrue(testedAtLeastOneLinkType, "At least one symlink or junction non-traversal check must run")
    }

    @Test
    fun testUnzipRejectsSymlinkOrJunctionEscapeInsideDestination() {
        val outsideDir = File(tempDir, "unzip_outside_target").apply { mkdirs() }
        val destDir = File(tempDir, "unzip_link_dest").apply { mkdirs() }
        val linkSub = File(destDir, "sub")

        var createdLink = false
        try {
            Files.createSymbolicLink(linkSub.toPath(), outsideDir.toPath())
            createdLink = true
        } catch (_: Exception) {
            if (FileUtils.isWindows) {
                createdLink = createWindowsJunction(linkSub, outsideDir)
            }
        }
        assertTrue(createdLink, "Must create symlink or Windows NTFS junction for escape test")

        val zipFile = File(tempDir, "link_escape.zip")
        writeRawZip(zipFile, listOf("sub/nested/pwn.txt" to "escaped-via-link".toByteArray(Charsets.UTF_8)))

        val result = FileUtils.unzip(zipFile.absolutePath, destDir.absolutePath)
        assertTrue(result.isFailure, "unzip() must reject extraction through symlink or NTFS junction inside destination")
        assertFalse(File(outsideDir, "nested/pwn.txt").exists(), "File must NOT be written outside destination through link")
        assertFalse(File(outsideDir, "nested").exists(), "Nested directories must NOT be created outside destination through link")
    }

    @Test
    fun testUnzipRollsBackNewlyCreatedFilesOnMidArchiveFailure() {
        // 1. Pre-validation rejects Zip-Slip on entry #2 without writing entry #1, while preserving pre-existing files
        val destSlip = File(tempDir, "atomic_slip_dest").apply { mkdirs() }
        val preExisting = File(destSlip, "keep_me.txt").apply { writeText("pre-existing") }
        val zipSlipSecond = File(tempDir, "second_entry_slip.zip")
        writeRawZip(
            zipSlipSecond,
            listOf(
                "nested/good.txt" to "should-not-remain".toByteArray(Charsets.UTF_8),
                "../evil.txt" to "pwned".toByteArray(Charsets.UTF_8)
            )
        )
        val slipResult = FileUtils.unzip(zipSlipSecond.absolutePath, destSlip.absolutePath)
        assertTrue(slipResult.isFailure, "Archive with Zip-Slip in second entry must fail")
        assertFalse(File(destSlip, "nested/good.txt").exists(), "Entry #1 must not be left behind on archive rejection")
        assertTrue(preExisting.exists(), "Pre-existing files in destination must be preserved")
        assertEquals("pre-existing", preExisting.readText())

        // 2. Streaming byte cap failure on entry #2 rolls back entry #1 created during the same unzip()
        val destBomb = File(tempDir, "atomic_bomb_dest").apply { mkdirs() }
        val preExistingBomb = File(destBomb, "keep_me.txt").apply { writeText("pre-existing") }
        val zipBombSecond = File(tempDir, "second_entry_bomb.zip")
        writeRawZip(
            zipBombSecond,
            listOf(
                "first.txt" to "small-entry".toByteArray(Charsets.UTF_8),
                "second_bomb.txt" to ByteArray(32 * 1024) { 'Z'.code.toByte() }
            )
        )
        val bombResult = FileUtils.unzip(
            source = zipBombSecond.absolutePath,
            destination = destBomb.absolutePath,
            maxDecompressedSize = 2048L
        )
        assertTrue(bombResult.isFailure, "Archive exceeding maxDecompressedSize on entry #2 must fail")
        assertFalse(File(destBomb, "first.txt").exists(), "Entry #1 must be rolled back when entry #2 hits byte cap")
        assertFalse(File(destBomb, "second_bomb.txt").exists(), "Overflowing entry #2 must not remain")
        assertTrue(preExistingBomb.exists(), "Pre-existing file must not be touched during rollback")
    }

    @Test
    fun testUnzipHandlesBackslashDirectoryEntries() {
        val zipFile = File(tempDir, "backslash_dir.zip")
        val destDir = File(tempDir, "backslash_dest")
        writeRawZip(
            zipFile,
            listOf(
                "subdir\\" to ByteArray(0),
                "subdir\\hello.txt" to "hello-backslash".toByteArray(Charsets.UTF_8)
            )
        )
        val result = FileUtils.unzip(zipFile.absolutePath, destDir.absolutePath)
        assertTrue(result.isSuccess, "Expected backslash directory entries to extract cleanly: ${result.exceptionOrNull()}")
        assertEquals("hello-backslash", File(destDir, "subdir/hello.txt").readText())
    }

    @Test
    fun testDownloadFilePreservesExistingFileOnFailureAndValidatesRedirectsAndStatuses() {
        // 1. Mid-stream failure preserves pre-existing destination file and leaves no .tmp artifacts
        val existingDest = File(tempDir, "existing_preserve.txt").apply { writeText("original-content") }
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val thread = Thread {
                try {
                    server.accept().use { client ->
                        drainHttpRequest(client)
                        val out = OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8)
                        out.write(
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Length: 50000\r\n" +
                                "Connection: close\r\n\r\n" +
                                "partial-chunk"
                        )
                        out.flush()
                        Thread.sleep(1500)
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }

            val result = FileUtils.downloadFile(
                url = "http://127.0.0.1:${server.localPort}/partial",
                destination = existingDest.absolutePath,
                connectTimeoutMs = 1000,
                readTimeoutMs = 200
            )
            assertTrue(result.isFailure, "Mid-stream stalled download must fail")
            assertEquals(
                "original-content",
                existingDest.readText(Charsets.UTF_8),
                "Pre-existing destination file must not be corrupted or deleted on mid-stream download failure"
            )
            val leftoverTmps = tempDir.listFiles()?.filter { it.name.contains("existing_preserve.txt.") && it.name.endsWith(".tmp") }.orEmpty()
            assertTrue(leftoverTmps.isEmpty(), "No temporary download files should remain: $leftoverTmps")
            thread.interrupt()
        }

        // 2. Non-positive timeouts are rejected
        val destInvalidTimeout = File(tempDir, "invalid_timeout.txt")
        assertTrue(
            FileUtils.downloadFile("http://127.0.0.1:1/file", destInvalidTimeout.absolutePath, connectTimeoutMs = 0, readTimeoutMs = 1000).isFailure,
            "Zero connectTimeoutMs (infinite timeout) must be rejected"
        )
        assertTrue(
            FileUtils.downloadFile("http://127.0.0.1:1/file", destInvalidTimeout.absolutePath, connectTimeoutMs = 1000, readTimeoutMs = -1).isFailure,
            "Negative readTimeoutMs must be rejected"
        )

        // 3. Valid relative HTTP 302 redirect succeeds
        val destRelativeRedirect = File(tempDir, "relative_redirect.txt")
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val thread = Thread {
                repeat(2) { hop ->
                    server.accept().use { client ->
                        drainHttpRequest(client)
                        val out = OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8)
                        if (hop == 0) {
                            out.write(
                                "HTTP/1.1 302 Found\r\n" +
                                    "Location: /final.txt\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n"
                            )
                        } else {
                            val body = "redirected-body"
                            out.write(
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: ${body.length}\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    body
                            )
                        }
                        out.flush()
                    }
                }
            }.apply { isDaemon = true; start() }

            val result = FileUtils.downloadFile(
                url = "http://127.0.0.1:${server.localPort}/start",
                destination = destRelativeRedirect.absolutePath,
                connectTimeoutMs = 2000,
                readTimeoutMs = 2000
            )
            thread.join(2000)
            assertTrue(result.isSuccess, "Valid relative HTTP redirect should succeed: ${result.exceptionOrNull()}")
            assertEquals("redirected-body", destRelativeRedirect.readText(Charsets.UTF_8))
        }

        // 4. Redirect loop (>5 hops) fails cleanly
        val destLoop = File(tempDir, "redirect_loop.txt")
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { server ->
            val thread = Thread {
                repeat(6) {
                    try {
                        server.accept().use { client ->
                            drainHttpRequest(client)
                            val out = OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8)
                            out.write(
                                "HTTP/1.1 302 Found\r\n" +
                                    "Location: /loop\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n"
                            )
                            out.flush()
                        }
                    } catch (_: Throwable) {
                        return@Thread
                    }
                }
            }.apply { isDaemon = true; start() }

            val result = FileUtils.downloadFile(
                url = "http://127.0.0.1:${server.localPort}/loop",
                destination = destLoop.absolutePath,
                connectTimeoutMs = 2000,
                readTimeoutMs = 2000
            )
            thread.join(2000)
            assertTrue(result.isFailure, "Excessive redirect chain must fail")
            assertFalse(destLoop.exists())
        }

        // 5. HTTP 404 fails cleanly
        val dest404 = File(tempDir, "http_404.txt")
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val thread = Thread {
                server.accept().use { client ->
                    drainHttpRequest(client)
                    val out = OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8)
                    out.write(
                        "HTTP/1.1 404 Not Found\r\n" +
                            "Content-Length: 9\r\n" +
                            "Connection: close\r\n\r\n" +
                            "not found"
                    )
                    out.flush()
                }
            }.apply { isDaemon = true; start() }

            val result = FileUtils.downloadFile(
                url = "http://127.0.0.1:${server.localPort}/missing",
                destination = dest404.absolutePath,
                connectTimeoutMs = 2000,
                readTimeoutMs = 2000
            )
            thread.join(2000)
            assertTrue(result.isFailure, "HTTP 404 must return Result.failure")
            assertFalse(dest404.exists())
        }

        // 6. HTTP 302 missing Location header fails cleanly
        val destMissingLocation = File(tempDir, "http_302_no_loc.txt")
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val thread = Thread {
                server.accept().use { client ->
                    drainHttpRequest(client)
                    val out = OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8)
                    out.write(
                        "HTTP/1.1 302 Found\r\n" +
                            "Content-Length: 0\r\n" +
                            "Connection: close\r\n\r\n"
                    )
                    out.flush()
                }
            }.apply { isDaemon = true; start() }

            val result = FileUtils.downloadFile(
                url = "http://127.0.0.1:${server.localPort}/bad-redirect",
                destination = destMissingLocation.absolutePath,
                connectTimeoutMs = 2000,
                readTimeoutMs = 2000
            )
            thread.join(2000)
            assertTrue(result.isFailure, "HTTP 302 without Location header must return Result.failure")
            assertFalse(destMissingLocation.exists())
        }
    }

    private fun writeRawZip(file: File, entries: List<Pair<String, ByteArray>>) {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name)
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    /**
     * Zeroes out the uncompressed-size fields in both ZIP local file headers (0x04034b50) and
     * central directory headers (0x02014b50) to simulate a malicious ZIP with spoofed entry sizes.
     */
    private fun spoofZipUncompressedSizesToZero(zipBytes: ByteArray): ByteArray {
        val copy = zipBytes.copyOf()
        val buf = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i + 4 <= copy.size) {
            val sig = buf.getInt(i)
            if (sig == 0x04034b50 && i + 30 <= copy.size) {
                // Local file header: uncompressed size at offset +22 (4 bytes)
                buf.putInt(i + 22, 0)
            } else if (sig == 0x02014b50 && i + 46 <= copy.size) {
                // Central directory file header: uncompressed size at offset +24 (4 bytes)
                buf.putInt(i + 24, 0)
            }
            i++
        }
        return copy
    }

    private fun drainHttpRequest(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
        }
    }

    private fun createWindowsJunction(link: File, target: File): Boolean {
        val systemRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
        val powershellExe = File(systemRoot, "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
        val pb = ProcessBuilder(
            powershellExe.absolutePath,
            "-NoProfile",
            "-NonInteractive",
            "-Command",
            "New-Item -ItemType Junction -Path \$env:PTK_JUNC_LINK -Target \$env:PTK_JUNC_TARGET | Out-Null"
        )
        pb.environment()["PTK_JUNC_LINK"] = link.absolutePath
        pb.environment()["PTK_JUNC_TARGET"] = target.absolutePath
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().readText()
        val finished = proc.waitFor(15, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return false
        }
        if (proc.exitValue() != 0) {
            throw IllegalStateException("PowerShell junction creation failed (${proc.exitValue()}): $output")
        }
        return Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS)
    }
}
