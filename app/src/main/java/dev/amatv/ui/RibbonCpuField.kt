package dev.amatv.ui

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * CPU equivalent of the ribbon fragment shader, for memory-constrained devices. The bands
 * are soft, so a small bitmap enlarged by Canvas filtering shows the same picture, without
 * the shader's output-resolution dither. No Android/GLES state and no frame allocations.
 */
internal class RibbonCpuField(
    private val flow: RibbonFlow,
    override val width: Int = 160,
    override val height: Int = 90,
) : BackdropCpuPainter {
    /** Everything about one band that does not change with time, per column. */
    private inner class Band(val ribbon: Ribbon) {
        // sin(a + t) = sin a cos t + cos a sin t: two sines a frame instead of two a column.
        val wideSin = FloatArray(width)
        val wideCos = FloatArray(width)
        val fineSin = FloatArray(width)
        val fineCos = FloatArray(width)
        val rest = FloatArray(width)
        val light = FloatArray(width)

        init {
            for (column in 0 until width) {
                val x = (column + .5f) / width
                wideSin[column] = sin(5.4f * x + ribbon.phase)
                wideCos[column] = cos(5.4f * x + ribbon.phase)
                fineSin[column] = sin(10f * x - ribbon.phase)
                fineCos[column] = cos(10f * x - ribbon.phase)
                rest[column] = ribbon.height + ribbon.slope * (x - .5f)
                light[column] = ribbon.lightAt(x)
            }
        }
    }

    private val bands = Array(ribbons.size) { Band(ribbons[it]) }
    private val rows = FloatArray(height) { (it + .5f) / height }
    private val field = FloatArray(width * height * 3)

    override fun render(motion: BackdropMotion, colors: FloatArray, aspect: Float, pixels: IntArray) {
        require(colors.size == 9 && pixels.size == width * height)
        val seconds = flow.advance(motion)
        val bass = motion.bass
        val impact = motion.bassImpact
        // Bass pressure swells the swing a little; a kick swells it more, widens the band
        // and flashes the crest that treble already catches.
        val swell = 1f + .22f * bass + .55f * impact
        val widen = 1f + .08f * bass + .24f * impact
        val sheen = 1f + .9f * motion.treble + .7f * impact
        var offset = 0
        while (offset < field.size) {
            field[offset++] = colors[0]; field[offset++] = colors[1]; field[offset++] = colors[2]
        }
        for (band in bands) {
            val ribbon = band.ribbon
            val turn = TWO_PI * seconds / (ribbon.period * RIBBON_PERIOD_SCALE)
            val turnSin = sin(turn)
            val turnCos = cos(turn)
            val sway = .024f * sin(turn + ribbon.phase)
            // A kick lifts each ribbon by its own amount so they do not move as one sheet.
            val lift = .028f * impact * (.65f + .35f * sin(ribbon.phase * 1.7f))
            val feather = ribbon.feather * RIBBON_FEATHER_SCALE
            val bodyLow = 1f - feather
            val bodyHigh = 1f + .40f * feather
            val crestHigh = .31f + .44f * feather
            val bandWidth = ribbon.width * widen
            // Past this distance from the wave the band is fully transparent.
            val reach = bandWidth * bodyHigh
            val strength = ribbon.opacity * RIBBON_BAND_STRENGTH
            val red = mix(colors[3], colors[6], ribbon.colorMix)
            val green = mix(colors[4], colors[7], ribbon.colorMix)
            val blue = mix(colors[5], colors[8], ribbon.colorMix)
            for (column in 0 until width) {
                val wave = band.rest[column] + swell * (
                    .098f * (band.wideSin[column] * turnCos + band.wideCos[column] * turnSin) +
                        .031f * (band.fineSin[column] * turnCos - band.fineCos[column] * turnSin) + sway) - lift
                val first = ceil((wave - reach) * height - .5f).toInt().coerceAtLeast(0)
                val last = floor((wave + reach) * height - .5f).toInt().coerceAtMost(height - 1)
                val light = band.light[column]
                val shade = .76f + .24f * light
                val glint = RIBBON_CREST_STRENGTH * (.14f + .22f * light) * sheen
                for (row in first..last) {
                    val distance = (rows[row] - wave) / bandWidth
                    val alpha = (1f - smooth(bodyLow, bodyHigh, abs(distance))) * light * strength
                    val crest = min(1f, (1f - smooth(0f, crestHigh, abs(distance + .28f))) * glint)
                    val keep = 1f - alpha
                    val index = (row * width + column) * 3
                    field[index] = mix(red * shade, .84f, crest) * alpha + field[index] * keep
                    field[index + 1] = mix(green * shade, .87f, crest) * alpha + field[index + 1] * keep
                    field[index + 2] = mix(blue * shade, .98f, crest) * alpha + field[index + 2] * keep
                }
            }
        }
        for (pixel in pixels.indices) {
            val channel = pixel * 3
            pixels[pixel] = -0x1000000 or (level(field[channel]) shl 16) or
                (level(field[channel + 1]) shl 8) or level(field[channel + 2])
        }
    }

    private companion object {
        const val TWO_PI = 6.2831853f
        fun mix(from: Float, to: Float, fraction: Float) = from + (to - from) * fraction
        fun level(value: Float) = (value.coerceIn(0f, 1f) * 255f + .5f).toInt()
        fun smooth(low: Float, high: Float, value: Float): Float {
            val p = ((value - low) / (high - low)).coerceIn(0f, 1f)
            return p * p * (3f - 2f * p)
        }
    }
}
