package dev.amatv.ui

import dev.amatv.integration.AudioSpectrum
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RibbonCpuFieldTest {
    private val colors = floatArrayOf(.05f, .03f, .11f, .46f, .20f, .62f, .52f, .18f, .30f)

    private fun motion(milliseconds: Int, spectrum: AudioSpectrum = AudioSpectrum()) = BackdropMotion().apply {
        repeat(milliseconds / 16) { advance(16_000_000L, spectrum) }
    }

    private fun render(field: RibbonCpuField, motion: BackdropMotion) =
        IntArray(field.width * field.height).also { field.render(motion, colors, 16f / 9f, it) }

    private fun smoothstep(low: Float, high: Float, value: Float): Float {
        val p = ((value - low) / (high - low)).coerceIn(0f, 1f)
        return p * p * (3f - 2f * p)
    }

    private fun mix(from: Float, to: Float, fraction: Float) = from + (to - from) * fraction

    /** The fragment shader, statement for statement, at one pixel centre. */
    private fun shader(x: Float, y: Float, seconds: Float, motion: BackdropMotion): FloatArray {
        val result = floatArrayOf(colors[0], colors[1], colors[2])
        for (ribbon in ribbons) {
            val t = 6.2831853f * seconds / (ribbon.period * RIBBON_PERIOD_SCALE)
            val feather = ribbon.feather * RIBBON_FEATHER_SCALE
            val swell = 1f + .22f * motion.bass + .55f * motion.bassImpact
            val wave = ribbon.height + ribbon.slope * (x - .5f) +
                swell * (.098f * sin(5.4f * x + ribbon.phase + t) +
                    .031f * sin(10f * x - ribbon.phase - t) +
                    .024f * sin(t + ribbon.phase)) -
                .028f * motion.bassImpact * (.65f + .35f * sin(ribbon.phase * 1.7f))
            val width = ribbon.width * (1f + .08f * motion.bass + .24f * motion.bassImpact)
            val d = (y - wave) / width
            val body = 1f - smoothstep(1f - feather, 1f + .40f * feather, abs(d))
            val crest = 1f - smoothstep(0f, .31f + .44f * feather, abs(d + .28f))
            val light = (.64f + .36f * cos(5.3f * x + ribbon.phase)) *
                mix(.46f, 1f, smoothstep(.10f, .45f, abs(x - .5f)))
            val alpha = body * light * ribbon.opacity * RIBBON_BAND_STRENGTH
            val sheen = 1f + .9f * motion.treble + .7f * motion.bassImpact
            val tint = min(1f, crest * RIBBON_CREST_STRENGTH * (.14f + .22f * light) * sheen)
            val highlight = floatArrayOf(.84f, .87f, .98f)
            for (channel in 0..2) {
                val color = mix(mix(colors[3 + channel], colors[6 + channel], ribbon.colorMix) *
                    (.76f + .24f * light), highlight[channel], tint)
                result[channel] = color * alpha + result[channel] * (1f - alpha)
            }
        }
        return result
    }

    private fun assertMatchesShader(motion: BackdropMotion) {
        val flow = RibbonFlow()
        val field = RibbonCpuField(flow, 64, 36)
        val pixels = render(field, motion)
        for (row in 0 until field.height) for (column in 0 until field.width) {
            val expected = shader((column + .5f) / field.width, (row + .5f) / field.height, flow.seconds, motion)
            val pixel = pixels[row * field.width + column]
            assertEquals(0xFF, pixel ushr 24)
            for (channel in 0..2) {
                val level = pixel shr (16 - 8 * channel) and 0xFF
                assertEquals("column $column row $row channel $channel", expected[channel] * 255f, level.toFloat(), 1.01f)
            }
        }
    }

    @Test fun theBitmapIsTheShaderPictureInSilence() {
        assertMatchesShader(motion(0))
        assertMatchesShader(motion(47_000))
    }

    @Test fun theBitmapIsTheShaderPictureWhileTheMusicMovesIt() {
        val loud = AudioSpectrum(bass = .9f, mid = .7f, treble = .8f, available = true, captured = true)
        val motion = motion(3_000, AudioSpectrum(bass = .2f, mid = .3f, treble = .1f, available = true, captured = true))
        // A kick right before the frame: impact, swell, lift and sheen are all in play.
        repeat(4) { motion.advance(16_000_000L, loud) }
        assertTrue(motion.bassImpact > .05f)
        assertMatchesShader(motion)
    }

    @Test fun theRibbonsDriftWhilePlaying() {
        val field = RibbonCpuField(RibbonFlow())
        val motion = motion(1_000)
        val before = render(field, motion)
        repeat(63) { motion.advance(16_000_000L, AudioSpectrum()) }
        val after = render(field, motion)
        assertTrue(before.indices.count { before[it] != after[it] } > before.size / 4)
    }

    @Test fun aPausedPlayerKeepsItsPicture() {
        val field = RibbonCpuField(RibbonFlow())
        val motion = motion(1_000)
        assertTrue(render(field, motion).contentEquals(render(field, motion)))
    }

    @Test fun midEnergyQuickensTheFlowWithoutJumpingTheClock() {
        val calm = RibbonFlow()
        val lively = RibbonFlow()
        val silence = BackdropMotion()
        val music = BackdropMotion()
        val mid = AudioSpectrum(bass = 0f, mid = 1f, treble = 0f, available = true, captured = true)
        var previous = 0f
        repeat(120) {
            silence.advance(16_000_000L, AudioSpectrum())
            music.advance(16_000_000L, mid)
            calm.advance(silence)
            val now = lively.advance(music)
            // Never more than one boosted frame ahead of the last one.
            assertTrue(now - previous in 0f..(.016f * 1.46f))
            previous = now
        }
        assertEquals(1.92f, calm.seconds, .001f)
        assertTrue(lively.seconds > calm.seconds * 1.3f)
    }
}
