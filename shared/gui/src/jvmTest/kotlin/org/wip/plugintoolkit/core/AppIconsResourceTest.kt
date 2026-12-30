package org.wip.plugintoolkit.core

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppIconsResourceTest {

    private val pngMagic = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    private fun readResourceBytes(path: String): ByteArray {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("Missing bundled resource: $path")
        return stream.use { it.readBytes() }
    }

    @Test
    fun testLinuxIconPngIsValid512x512Png() {
        val bytes = readResourceBytes("composeResources/plugintoolkit.composeapp.generated.resources/drawable/icon.png")
        assertTrue(bytes.size > 24)
        assertTrue(bytes.copyOfRange(0, 8).contentEquals(pngMagic))
        val buffer = ByteBuffer.wrap(bytes)
        assertEquals(512, buffer.getInt(16))
        assertEquals(512, buffer.getInt(20))
    }

    @Test
    fun testMacIconIcnsIsValidWithPngChunks() {
        val bytes = readResourceBytes("composeResources/plugintoolkit.composeapp.generated.resources/drawable/icon.icns")
        assertTrue(bytes.size > 16)
        val buffer = ByteBuffer.wrap(bytes)
        assertEquals("icns", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals(bytes.size, buffer.getInt(4))

        val seenTypes = mutableSetOf<String>()
        var offset = 8
        while (offset < bytes.size) {
            val type = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkLen = buffer.getInt(offset + 4)
            assertTrue(chunkLen >= 16, "ICNS chunk $type is too small: $chunkLen")
            assertTrue(offset + chunkLen <= bytes.size, "ICNS chunk $type overflows file")
            val payloadMagic = bytes.copyOfRange(offset + 8, offset + 16)
            assertTrue(payloadMagic.contentEquals(pngMagic), "ICNS chunk $type payload is not PNG")
            seenTypes.add(type)
            offset += chunkLen
        }
        assertEquals(bytes.size, offset)
        assertTrue(seenTypes.containsAll(setOf("ic07", "ic08", "ic09", "ic10")))
    }
}
