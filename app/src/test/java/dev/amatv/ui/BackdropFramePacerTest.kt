package dev.amatv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackdropFramePacerTest {
    private val vsync = 16_666_667L

    private fun painted(pacer: BackdropFramePacer, callbacks: Int, step: Long = vsync, start: Long = 1_000_000_000L) =
        (0 until callbacks).count { pacer.due(start + it * step) }

    @Test fun aSceneWithoutAnIntervalPaintsEveryDisplayFrame() {
        assertEquals(120, painted(BackdropFramePacer(0L), 120))
    }

    @Test fun aThirtyHertzScenePaintsEveryOtherFrameOfASixtyHertzDisplay() {
        assertEquals(60, painted(BackdropFramePacer(1_000_000_000L / 30), 120))
    }

    @Test fun aSlowerDisplayIsNeverHeldBack() {
        // 24 Hz callbacks are already further apart than the scene's interval.
        assertEquals(48, painted(BackdropFramePacer(1_000_000_000L / 30), 48, step = 1_000_000_000L / 24))
    }

    @Test fun aLateCallbackDoesNotBunchTheFramesAfterIt() {
        val pacer = BackdropFramePacer(1_000_000_000L / 30)
        assertTrue(pacer.due(0L + 1))
        // The display stalls for a second; the grid moves on instead of catching up.
        assertTrue(pacer.due(1_000_000_000L))
        assertEquals(false, pacer.due(1_000_000_000L + vsync / 2))
        assertTrue(pacer.due(1_000_000_000L + 2 * vsync))
    }

    @Test fun resettingPaintsTheNextCallbackAtOnce() {
        val pacer = BackdropFramePacer(1_000_000_000L / 30)
        assertTrue(pacer.due(1_000_000_000L))
        assertEquals(false, pacer.due(1_000_000_000L + vsync / 4))
        pacer.reset()
        assertTrue(pacer.due(1_000_000_000L + vsync / 2))
    }
}
