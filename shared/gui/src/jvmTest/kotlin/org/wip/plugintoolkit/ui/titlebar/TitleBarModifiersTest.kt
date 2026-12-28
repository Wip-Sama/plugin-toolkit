package org.wip.plugintoolkit.ui.titlebar

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TitleBarModifiersTest {

    @Test
    fun deduplicatorSkipsUnchangedBoundsAndEmitsAfterChangeOrReset() {
        val deduplicator = TitleBarRectDeduplicator()
        val rectA = NativeDrag.TitleBarRect(x = 10, y = 20, width = 100, height = 32)
        val rectB = NativeDrag.TitleBarRect(x = 12, y = 20, width = 100, height = 32)

        assertTrue(deduplicator.shouldEmit(rectA))
        assertFalse(deduplicator.shouldEmit(rectA))
        assertFalse(deduplicator.shouldEmit(rectA.copy()))
        assertTrue(deduplicator.shouldEmit(rectB))

        deduplicator.reset()
        assertTrue(deduplicator.shouldEmit(rectB))
    }
}
