package org.wip.plugintoolkit.features.job.utils

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProcessGpuUtilsNvmlTest {

    @Test
    fun testWindowsNvmlLoadsStrictlyFromSystemRootSystem32() {
        val fakeWinRoot = Files.createTempDirectory("ptk_winroot_").toFile()
        try {
            val system32Dir = File(fakeWinRoot, "System32").apply { mkdirs() }

            // Missing nvml.dll in System32 must return null (never bare "nvml")
            assertNull(
                ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = fakeWinRoot.absolutePath),
                "Windows must NOT fall back to bare 'nvml' when System32\\nvml.dll is absent"
            )

            // Existing System32\nvml.dll must resolve strictly to canonical absolute path
            val fakeNvmlDll = File(system32Dir, "nvml.dll").apply { writeBytes(byteArrayOf(0x4D, 0x5A)) }
            val resolved = ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = fakeWinRoot.absolutePath)
            assertEquals(fakeNvmlDll.canonicalPath, resolved)
        } finally {
            fakeWinRoot.deleteRecursively()
        }
    }

    @Test
    fun testWindowsNvmlRejectsBlankOrRelativeSystemRoot() {
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = null))
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = ""))
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = "   "))
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = "."))
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = "Windows"))
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = "\\\\attacker-server\\share"))
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = "//attacker-server/share"))
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = "C:Windows"))
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = "C:\\Windows\\..\\evil"))
        assertNull(ProcessGpuUtils.resolveNvmlLibraryName(isWindows = true, systemRoot = "C:\\Windows\u0000"))
    }

    @Test
    fun testNonWindowsKeepsStandardNvmlLibraryName() {
        assertEquals("nvml", ProcessGpuUtils.resolveNvmlLibraryName(isWindows = false, systemRoot = null))
    }
}
