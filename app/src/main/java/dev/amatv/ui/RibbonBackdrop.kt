package dev.amatv.ui

import android.opengl.GLES20
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/*
 * Silk ribbon player background, ported from the "Ribbon" home background of
 * the AM Folio fork (github.com/SakiTomato822/am_atv, RC32-RC34, MIT).
 * Four translucent bands in the cover's hues drift on slow, unrelated periods.
 */

/** Ribbons swell and lift with the music when a capture exists, and drift calmly otherwise. */
internal class RibbonScene : BackdropScene {
    override val tag = "AMATV-ribbon"
    // Soft, slow bands need little resolution or rate; this keeps the fragment cost tiny on 4K.
    override val glBufferWidth = 480
    override val frameIntervalNanos = 1_000_000_000L / 30
    // One clock for whichever painter the host creates, so a new output keeps the phase.
    private val flow = RibbonFlow()

    /** Base, primary and secondary: the cover's hue on a deep base of the same hue. */
    override fun palette(artwork: IntArray): FloatArray = LavaPalette.ribbon(artwork)

    override fun background(artwork: IntArray): Int {
        val base = palette(artwork)
        fun channel(index: Int) = (base[index] * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
    }

    override fun glPainter(width: Int, height: Int): BackdropGlPainter = RibbonGlPainter(flow, width, height)
    override fun cpuPainter(): BackdropCpuPainter = RibbonCpuField(flow)
}

internal data class Ribbon(
    val height: Float,
    val phase: Float,
    val slope: Float,
    val width: Float,
    val feather: Float,
    val opacity: Float,
    val period: Float,
    val colorMix: Float,
) {
    /** A slow shimmer along the band, dimmed towards the middle where the lyrics sit. */
    fun lightAt(x: Float): Float {
        val side = ((abs(x - .5f) - .10f) / .35f).coerceIn(0f, 1f)
        return (.64f + .36f * cos(5.3f * x + phase)) * (.46f + .54f * side * side * (3f - 2f * side))
    }
}

// Back to front, with distinct motion periods and progressively narrower edges.
internal val ribbons = listOf(
    Ribbon(.20f, .35f, -.16f, .117f, .94f, .43f, 20f, .88f),
    Ribbon(.81f, 3.30f, -.16f, .124f, .88f, .51f, 18f, .20f),
    Ribbon(.27f, 2.10f, .12f, .072f, .74f, .68f, 16f, .30f),
    Ribbon(.76f, -.55f, .17f, .083f, .64f, .77f, 14f, .79f),
)

// The fork's dark "Home" preset: softer crests, wider feathering, 1.5x slower drift.
internal const val RIBBON_BAND_STRENGTH = .85f
internal const val RIBBON_CREST_STRENGTH = .80f
internal const val RIBBON_FEATHER_SCALE = 1.45f
internal const val RIBBON_PERIOD_SCALE = 1.5f

/**
 * The ribbons' clock. Mid energy quickens the flow by scaling the clock's increment, not
 * the clock, so the ribbons never jump when the music changes.
 */
internal class RibbonFlow {
    private var motionNanos = 0L
    private var flowNanos = 0L
    var seconds = 0f
        private set

    /** Once per painted frame. */
    fun advance(motion: BackdropMotion): Float {
        val elapsed = motion.elapsedNanos - motionNanos
        motionNanos = motion.elapsedNanos
        flowNanos = (flowNanos + (elapsed * (1.0 + FLOW_BOOST * motion.mid)).toLong()) % PHASE_CYCLE_NANOS
        seconds = flowNanos / 1_000_000_000f
        return seconds
    }

    private companion object {
        const val FLOW_BOOST = .45
        // 7560 s is a common multiple of the four ribbon periods (30, 27, 24, 21 s).
        const val PHASE_CYCLE_NANOS = 7_560_000_000_000L
    }
}

/** All four bands in one fragment shader pass. */
private class RibbonGlPainter(
    private val flow: RibbonFlow,
    private var width: Int,
    private var height: Int,
) : BackdropGlPainter {
    private val quad = BackdropQuad()
    private val program = linkProgram()
    private val time = GLES20.glGetUniformLocation(program, "seconds")
    private val energy = GLES20.glGetUniformLocation(program, "energy")
    private val impact = GLES20.glGetUniformLocation(program, "impact")
    private val base = GLES20.glGetUniformLocation(program, "base")
    private val primary = GLES20.glGetUniformLocation(program, "primary")
    private val secondary = GLES20.glGetUniformLocation(program, "secondary")

    init {
        GLES20.glDisable(GLES20.GL_DITHER)
        GLES20.glUseProgram(program)
    }

    override fun resize(width: Int, height: Int) {
        this.width = width
        this.height = height
    }

    override fun draw(motion: BackdropMotion, colors: FloatArray, measureGpu: Boolean) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUniform1f(time, flow.advance(motion))
        GLES20.glUniform3f(energy, motion.bass, motion.mid, motion.treble)
        GLES20.glUniform1f(impact, motion.bassImpact)
        GLES20.glUniform3fv(base, 1, colors, 0)
        GLES20.glUniform3fv(primary, 1, colors, 3)
        GLES20.glUniform3fv(secondary, 1, colors, 6)
        quad.draw()
    }

    override fun release() {
        quad.release()
        GLES20.glDeleteProgram(program)
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { GLES20.glGetShaderInfoLog(shader) }
        return shader
    }

    private fun linkProgram(): Int {
        val vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glBindAttribLocation(program, 0, "a")
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { GLES20.glGetProgramInfoLog(program) }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        return program
    }

    private companion object {
        const val VERTEX = "attribute vec2 a; varying vec2 uv; void main(){uv=a*.5+.5;gl_Position=vec4(a,0.,1.);}"
        val FRAGMENT = """
            precision highp float;
            varying vec2 uv;
            uniform float seconds;
            uniform vec3 base, primary, secondary;
            // Smoothed bass, mid, treble and the bass rise above its recent floor (a kick).
            // All zero without a capture, which leaves the original ambient motion untouched.
            uniform vec3 energy;
            uniform float impact;

            vec4 ribbon(vec2 p, float height, float phase, float slope, float width,
                        float feather, float opacity, float period, float colorMix) {
                float t = 6.2831853 * seconds / (period * $RIBBON_PERIOD_SCALE);
                feather *= $RIBBON_FEATHER_SCALE;
                // Bass pressure swells the swing a little; a kick swells it more and lifts the
                // band, each ribbon by its own amount so they do not move as one sheet.
                float swell = 1. + .22 * energy.x + .55 * impact;
                float wave = height + slope * (p.x - .5)
                    + swell * (.098 * sin(5.4 * p.x + phase + t)
                    + .031 * sin(10. * p.x - phase - t)
                    + .024 * sin(t + phase))
                    - .028 * impact * (.65 + .35 * sin(phase * 1.7));
                width *= 1. + .08 * energy.x + .24 * impact;
                float d = (p.y - wave) / width;
                float body = 1. - smoothstep(1. - feather, 1. + .40 * feather, abs(d));
                float crest = 1. - smoothstep(0., .31 + .44 * feather, abs(d + .28));
                float light = (.64 + .36 * cos(5.3 * p.x + phase))
                    * mix(.46, 1., smoothstep(.10, .45, abs(p.x - .5)));
                float alpha = body * light * opacity * $RIBBON_BAND_STRENGTH;
                vec3 color = mix(primary, secondary, colorMix) * (.76 + .24 * light);
                // Treble catches the crest light; a kick flashes it briefly.
                float sheen = 1. + .9 * energy.z + .7 * impact;
                color = mix(color, vec3(.84, .87, .98), min(1., crest * $RIBBON_CREST_STRENGTH * (.14 + .22 * light) * sheen));
                return vec4(color * alpha, alpha);
            }

            void main() {
                vec2 p = vec2(uv.x, 1. - uv.y);
                vec4 result = vec4(base, 1.);
                vec4 band;
                ${ribbons.joinToString("\n") {
                    "band = ribbon(p, ${it.height}, ${it.phase}, ${it.slope}, ${it.width}, ${it.feather}, " +
                        "${it.opacity}, ${it.period}, ${it.colorMix}); result = band + result * (1. - band.a);"
                }}
                // Screen-locked interleaved gradient noise prevents banding without temporal shimmer.
                float noise = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(.06711056, .00583715))));
                gl_FragColor = vec4(result.rgb + (noise - .5) / 255., 1.);
            }
        """.trimIndent()
    }
}
