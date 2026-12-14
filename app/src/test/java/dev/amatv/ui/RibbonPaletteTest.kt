package dev.amatv.ui

import dev.amatv.integration.PlayerBackdropStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RibbonPaletteTest {
    private fun hue(r: Float, g: Float, b: Float): Float {
        val max = maxOf(r, g, b); val min = minOf(r, g, b); val d = max - min
        val h = when (max) { r -> ((g - b) / d).mod(6f); g -> (b - r) / d + 2f; else -> (r - g) / d + 4f }
        return h * 60f
    }

    @Test fun ribbonsKeepTheCoverHueOnADeepBaseOfTheSameHue() {
        // A muted blue cover with a warmer accent.
        val colors = RibbonColors.from(intArrayOf(0xFF3A4A66.toInt(), 0xFF1C2230.toInt(), 0xFFB08050.toInt()))
        val primary = colors.primary
        assertEquals(hue(.227f, .290f, .400f), hue(primary.red, primary.green, primary.blue), 4f)
        // Muted covers are lifted to a visible saturation.
        assertTrue(maxOf(primary.red, primary.green, primary.blue) - minOf(primary.red, primary.green, primary.blue) > .3f)
        // White lyrics stay legible: the base stays deep.
        assertTrue(maxOf(colors.base.red, colors.base.green, colors.base.blue) < .2f)
    }

    @Test fun grayCoversStayNeutral() {
        val colors = RibbonColors.from(intArrayOf(0xFF808080.toInt(), 0xFF202020.toInt()))
        assertEquals(colors.primary.red, colors.primary.blue, .01f)
        assertEquals(colors.primary.red, colors.primary.green, .01f)
    }

    @Test fun unknownStoredStylesFallBackToLava() {
        assertEquals(PlayerBackdropStyle.Ribbon, PlayerBackdropStyle.fromStoredValue("ribbon"))
        assertEquals(PlayerBackdropStyle.Lava, PlayerBackdropStyle.fromStoredValue(null))
        assertEquals(PlayerBackdropStyle.Lava, PlayerBackdropStyle.fromStoredValue("aurora"))
    }

    @Test fun eachRibbonPeriodDividesThePhaseCycleSoTimeWrapsSeamlessly() {
        for (ribbon in ribbons) assertEquals(0.0, 7_560.0 % (ribbon.period * 1.5), 1e-6)
    }
}
