package dev.amatv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TvCanvasTest {
    @Test fun everyReportedDensityDrawsTheSameNineSixtyByFiveFortyCanvas() {
        // (window px, density the TV reports) -> the canvas is always 960 x 540 dp.
        for ((width, height, reported) in listOf(
            Triple(1920, 1080, 1f), Triple(1920, 1080, 1.33125f), Triple(1920, 1080, 1.5f),
            Triple(1920, 1080, 2f), Triple(3840, 2160, 2f), Triple(3840, 2160, 4f),
            Triple(1280, 720, 1f),
        )) {
            val density = tvCanvasDensity(width, height, reported)
            assertEquals(960f, width / density, 0.01f)
            assertEquals(540f, height / density, 0.01f)
        }
    }

    @Test fun otherAspectRatiosFitTheCanvasWithoutCroppingIt() {
        val ultraWide = tvCanvasDensity(2560, 1080, 1f)
        assertEquals(540f, 1080 / ultraWide, 0.01f)
        val fourByThree = tvCanvasDensity(1440, 1080, 1f)
        assertEquals(960f, 1440 / fourByThree, 0.01f)
        assertEquals(2f, tvCanvasDensity(1080, 1920, 1f), 0.001f)
    }

    @Test fun anUnmeasuredWindowKeepsTheSystemDensity() {
        assertEquals(1.5f, tvCanvasDensity(0, 1080, 1.5f), 0f)
    }
}
