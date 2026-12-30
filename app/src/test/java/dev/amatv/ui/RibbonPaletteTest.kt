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

    /** Base, primary and secondary of the scene's palette. */
    private fun palette(vararg artwork: Int): List<FloatArray> =
        RibbonScene().palette(artwork).toList().chunked(3).map { it.toFloatArray() }

    @Test fun ribbonsKeepTheCoverHueOnADeepBaseOfTheSameHue() {
        // A muted blue cover with a warmer accent.
        val (base, primary) = palette(0xFF3A4A66.toInt(), 0xFF1C2230.toInt(), 0xFFB08050.toInt())
        assertEquals(hue(.227f, .290f, .400f), hue(primary[0], primary[1], primary[2]), 4f)
        // Muted covers are lifted to a visible saturation.
        assertTrue(primary.max() - primary.min() > .3f)
        // White lyrics stay legible: the base stays deep.
        assertTrue(base.max() < .2f)
    }

    @Test fun grayCoversStayNeutral() {
        val (_, primary) = palette(0xFF808080.toInt(), 0xFF202020.toInt())
        assertEquals(primary[0], primary[2], .01f)
        assertEquals(primary[0], primary[1], .01f)
    }

    @Test fun theSceneRestsOnItsOwnBaseColorUntilTheFirstFrame() {
        val artwork = intArrayOf(0xFF3A4A66.toInt(), 0xFF1C2230.toInt(), 0xFFB08050.toInt())
        val (base) = palette(*artwork)
        val background = RibbonScene().background(artwork)
        assertEquals(0xFF, background ushr 24)
        assertEquals(base[0], (background shr 16 and 0xFF) / 255f, 1f / 255)
        assertEquals(base[1], (background shr 8 and 0xFF) / 255f, 1f / 255)
        assertEquals(base[2], (background and 0xFF) / 255f, 1f / 255)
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
