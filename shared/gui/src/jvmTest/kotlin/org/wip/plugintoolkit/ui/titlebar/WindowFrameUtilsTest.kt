package org.wip.plugintoolkit.ui.titlebar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowFrameUtilsTest {
    @Test
    fun returnsDefaultBorderWhenColorPrevalenceDisabled() {
        assertEquals(
            WindowFrameUtils.DWMWA_COLOR_DEFAULT,
            WindowFrameUtils.resolveActiveBorderColorRef(
                colorPrevalence = 0,
                accentColorAbgr = 0xFF3366CC.toInt()
            )
        )
    }

    @Test
    fun stripsAlphaFromWindowsAccentAbgrToProduceColorRef() {
        // Registry AccentColor is 0xAABBGGRR; Win32 COLORREF is 0x00BBGGRR
        assertEquals(
            0x001E42D9,
            WindowFrameUtils.resolveActiveBorderColorRef(
                colorPrevalence = 1,
                accentColorAbgr = 0xFF1E42D9.toInt()
            )
        )
    }

    @Test
    fun convertsColorizationArgbFallbackToColorRef() {
        // ColorizationColor is 0xAARRGGBB (R=0xD9, G=0x42, B=0x1E) -> COLORREF 0x001E42D9
        assertEquals(
            0x001E42D9,
            WindowFrameUtils.resolveActiveBorderColorRef(
                colorPrevalence = 1,
                accentColorAbgr = null,
                colorizationArgb = 0xC4D9421E.toInt()
            )
        )
    }

    @Test
    fun returnsDefaultWhenNoRegistryColorAvailable() {
        assertEquals(
            WindowFrameUtils.DWMWA_COLOR_DEFAULT,
            WindowFrameUtils.resolveActiveBorderColorRef(
                colorPrevalence = 1,
                accentColorAbgr = null,
                colorizationArgb = null
            )
        )
    }

    @Test
    fun accentCacheRefreshHonorsTtlWindow() {
        assertTrue(WindowFrameUtils.shouldRefreshAccentCache(cached = null, nowMs = 1_000L))

        val fresh = WindowFrameUtils.CachedAccentColor(colorRef = 0x001E42D9, timestampMs = 1_000L)
        assertFalse(
            WindowFrameUtils.shouldRefreshAccentCache(
                cached = fresh,
                nowMs = 1_000L + WindowFrameUtils.ACCENT_CACHE_TTL_MS - 1L
            )
        )
        assertTrue(
            WindowFrameUtils.shouldRefreshAccentCache(
                cached = fresh,
                nowMs = 1_000L + WindowFrameUtils.ACCENT_CACHE_TTL_MS
            )
        )
    }
}

