package org.wip.plugintoolkit.features.flows.logic

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PathPatternResolverTest {

    @Test
    fun testCanResolve() {
        val pattern = "{input_file.dir}/{input_file.nameWithoutExtension}_out.{input_file.ext}"

        // Missing
        assertFalse(PathPatternResolver.canResolve(pattern, setOf("other_param")))

        // Provided
        assertTrue(PathPatternResolver.canResolve(pattern, setOf("input_file", "other_param")))
    }

    @Test
    fun testResolveModifiersUnix() {
        val pattern = "{file.dir}/{file.nameWithoutExtension}_out.{file.ext}"
        val values = mapOf("file" to "/usr/home/user/video.mp4")

        val result = PathPatternResolver.resolve(pattern, values)
        assertEquals("/usr/home/user/video_out.mp4", result)
    }

    @Test
    fun testResolveModifiersWindows() {
        val pattern = "{file.dir}\\{file.nameWithoutExtension}_out.{file.ext}"
        val values = mapOf("file" to "C:\\home\\user\\video.mp4")

        val result = PathPatternResolver.resolve(pattern, values)
        assertEquals("C:\\home\\user\\video_out.mp4", result)
    }

    @Test
    fun testResolveModifierWindowsRoot() {
        val pattern = "{file.dir}\\{file.nameWithoutExtension}_out.{file.ext}"
        val values = mapOf("file" to "C:\\video.mp4")

        val result = PathPatternResolver.resolve(pattern, values)
        assertEquals("C:\\video_out.mp4", result)
    }

    @Test
    fun testMissingVariableThrows() {
        val pattern = "{file.dir}/out.mp4"
        val values = mapOf("other" to "value")

        val exception = assertFailsWith<IllegalArgumentException> {
            PathPatternResolver.resolve(pattern, values)
        }
        assertTrue(exception.message!!.contains("Missing required parameter"))
    }

    @Test
    fun testInvalidTraversalThrows() {
        val pattern = "{file.dir}/../../../../out.mp4"
        val values = mapOf("file" to "/home/user/video.mp4")

        // /home/user/../../../../ -> escapes root
        val exception = assertFailsWith<IllegalArgumentException> {
            PathPatternResolver.resolve(pattern, values)
        }
        assertTrue(exception.message!!.contains("escapes root"))
    }

    @Test
    fun testValidTraversal() {
        val pattern = "{file.dir}/../other/out.mp4"
        val values = mapOf("file" to "/home/user/video.mp4")

        // /home/user/../other/out.mp4 -> /home/other/out.mp4
        val result = PathPatternResolver.resolve(pattern, values)
        assertEquals("/home/other/out.mp4", result)
    }

    @Test
    fun testResolveConfinedBlocksUpwardTraversalAndLiteralAbsolutePatterns() {
        val tempRoot = Files.createTempDirectory("ptk_pattern_test_").toFile()
        val inputDir = File(tempRoot, "input_dir").apply { mkdirs() }
        val sandboxDir = File(tempRoot, "sandbox").apply { mkdirs() }
        val inputFile = File(inputDir, "video.mp4").absolutePath

        try {
            // Allowed within inputDir
            val ok = PathPatternResolver.resolveConfined(
                pattern = "{file.dir}/{file.nameWithoutExtension}_out.{file.ext}",
                values = mapOf("file" to inputFile),
                allowedBaseDirs = listOf(inputDir.absolutePath),
                sandboxPath = sandboxDir.absolutePath
            )
            assertEquals(File(inputDir, "video_out.mp4").canonicalPath, File(ok).canonicalPath)

            // Upward traversal blocked
            assertFailsWith<SecurityException> {
                PathPatternResolver.resolveConfined(
                    pattern = "{file.dir}/../escape.mp4",
                    values = mapOf("file" to inputFile),
                    allowedBaseDirs = listOf(inputDir.absolutePath),
                    sandboxPath = sandboxDir.absolutePath
                )
            }

            // Literal absolute path blocked
            assertFailsWith<SecurityException> {
                PathPatternResolver.resolveConfined(
                    pattern = "/etc/passwd",
                    values = mapOf("file" to inputFile),
                    allowedBaseDirs = listOf(inputDir.absolutePath),
                    sandboxPath = sandboxDir.absolutePath
                )
            }

            // Relative pattern confined to sandbox when sandboxPath is provided
            val relOk = PathPatternResolver.resolveConfined(
                pattern = "sub/result.txt",
                values = emptyMap(),
                allowedBaseDirs = emptyList(),
                sandboxPath = sandboxDir.absolutePath
            )
            assertTrue(File(relOk).canonicalPath.startsWith(sandboxDir.canonicalPath))

            // Leading empty variable + literal absolute path bypass must be blocked
            assertFailsWith<SecurityException> {
                PathPatternResolver.resolveConfined(
                    pattern = "{empty}/etc/passwd",
                    values = mapOf("empty" to ""),
                    allowedBaseDirs = listOf("/"),
                    sandboxPath = sandboxDir.absolutePath
                )
            }
            assertFailsWith<SecurityException> {
                PathPatternResolver.resolveConfined(
                    pattern = "{empty}C:\\Windows\\evil.txt",
                    values = mapOf("empty" to ""),
                    allowedBaseDirs = listOf("C:\\"),
                    sandboxPath = sandboxDir.absolutePath
                )
            }
            assertFailsWith<SecurityException> {
                PathPatternResolver.resolveConfined(
                    pattern = "{drive}:\\Windows\\evil.txt",
                    values = mapOf("drive" to "C"),
                    allowedBaseDirs = listOf("C:\\"),
                    sandboxPath = sandboxDir.absolutePath
                )
            }
            assertFailsWith<SecurityException> {
                PathPatternResolver.resolveConfined(
                    pattern = "{rel}",
                    values = mapOf("rel" to "C:drive_relative.txt"),
                    allowedBaseDirs = listOf(inputDir.absolutePath),
                    sandboxPath = sandboxDir.absolutePath
                )
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
