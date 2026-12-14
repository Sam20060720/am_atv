package dev.amatv.ui

import android.content.Context
import dev.amatv.integration.AudioSpectrum
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/*
 * Silk ribbon player background, ported from the "Ribbon" home background of
 * the AM Folio fork (github.com/SakiTomato822/am_atv, RC32-RC34, MIT).
 * Four translucent bands in the cover's hues drift on slow, unrelated periods.
 */

/** Base, primary and secondary colors of one ribbon frame. */
internal data class RibbonColors(val base: Color, val primary: Color, val secondary: Color) {
    companion object {
        /** Keeps the cover's hue; muted covers are lifted to a visible saturation on a deep base. */
        fun from(artwork: IntArray): RibbonColors {
            val p = LavaPalette.ribbon(artwork)
            return RibbonColors(Color(p[0], p[1], p[2]), Color(p[3], p[4], p[5]), Color(p[6], p[7], p[8]))
        }
    }
}

@Composable
internal fun RibbonPlayerBackdrop(
    artwork: IntArray,
    running: Boolean,
    visible: Boolean,
    staticOnly: Boolean,
    modifier: Modifier = Modifier,
    audioSpectrum: () -> AudioSpectrum = { AudioSpectrum() },
) {
    if (!visible) return
    val target = remember(artwork.contentHashCode()) { RibbonColors.from(artwork) }
    var glFailed by remember { mutableStateOf(false) }
    if (staticOnly || glFailed) {
        StaticRibbonBackdrop(target, modifier)
        return
    }
    val base by animateColorAsState(target.base, tween(1_400), label = "ribbon-base")
    val primary by animateColorAsState(target.primary, tween(1_400), label = "ribbon-primary")
    val secondary by animateColorAsState(target.secondary, tween(1_400), label = "ribbon-secondary")
    val colors = RibbonColors(base, primary, secondary)
    AndroidView(
        factory = { RibbonBackdropView(it) { glFailed = true } },
        update = { it.update(colors, running, audioSpectrum) },
        onRelease = RibbonBackdropView::release,
        modifier = modifier.background(target.base),
    )
}

/** A cached still for low-memory devices and as the fallback when GL is unavailable. */
@Composable
internal fun StaticRibbonBackdrop(colors: RibbonColors, modifier: Modifier = Modifier) {
    Box(modifier.drawWithCache {
        val scale = (RIBBON_BUFFER_WIDTH / size.width).coerceAtMost(1f)
        val drawSize = Size(
            (size.width * scale).roundToInt().coerceAtLeast(1).toFloat(),
            (size.height * scale).roundToInt().coerceAtLeast(1).toFloat(),
        )
        val bandCount = 32
        val bands = ribbons.flatMap { ribbon ->
            val color = androidx.compose.ui.graphics.lerp(colors.primary, colors.secondary, ribbon.colorMix)
            // Nested translucent paths approximate the shader's distance falloff.
            (0 until bandCount).map { band ->
                val feather = ribbon.feather * FEATHER_SCALE
                val radius = 1f + .4f * feather - (band + .5f) / bandCount * 1.4f * feather
                val path = Path().apply {
                    for (i in 0..64) {
                        val x = i / 64f
                        val y = ribbon.center(x) - ribbon.width * radius
                        if (i == 0) moveTo(0f, y * drawSize.height) else lineTo(x * drawSize.width, y * drawSize.height)
                    }
                    for (i in 64 downTo 0) {
                        val x = i / 64f
                        lineTo(x * drawSize.width, (ribbon.center(x) + ribbon.width * radius) * drawSize.height)
                    }
                    close()
                }
                val stops = (0..8).map { i ->
                    val x = i / 8f
                    val light = ribbon.lightAt(x)
                    val strength = ribbon.opacity * light * BAND_STRENGTH
                    val outer = strength * smoothstep(band.toFloat() / bandCount)
                    val inner = strength * smoothstep((band + 1f) / bandCount)
                    val shade = .76f + .24f * light
                    x to Color(color.red * shade, color.green * shade, color.blue * shade, (inner - outer) / (1f - outer))
                }.toTypedArray()
                path to Brush.horizontalGradient(*stops, endX = drawSize.width)
            }
        }
        val drawBands: DrawScope.() -> Unit = {
            drawRect(colors.base)
            for ((path, brush) in bands) drawPath(path, brush)
        }
        // Rasterize the fine feathering once; every later frame only scales this image.
        val image = ImageBitmap(drawSize.width.toInt(), drawSize.height.toInt())
        CanvasDrawScope().draw(this, layoutDirection, Canvas(image), drawSize, drawBands)
        onDrawBehind { drawImage(image, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt())) }
    })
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
    fun center(x: Float): Float = height + slope * (x - .5f) +
        .098f * sin(5.4f * x + phase) + .031f * sin(10f * x - phase) + .024f * sin(phase)

    fun lightAt(x: Float): Float {
        val side = ((abs(x - .5f) - .10f) / .35f).coerceIn(0f, 1f)
        return (.64f + .36f * cos(5.3f * x + phase)) * (.46f + .54f * smoothstep(side))
    }
}

// Back to front, with distinct motion periods and progressively narrower edges.
internal val ribbons = listOf(
    Ribbon(.20f, .35f, -.16f, .117f, .94f, .43f, 20f, .88f),
    Ribbon(.81f, 3.30f, -.16f, .124f, .88f, .51f, 18f, .20f),
    Ribbon(.27f, 2.10f, .12f, .072f, .74f, .68f, 16f, .30f),
    Ribbon(.76f, -.55f, .17f, .083f, .64f, .77f, 14f, .79f),
)

private fun smoothstep(t: Float) = t * t * (3f - 2f * t)

// The fork's dark "Home" preset: softer crests, wider feathering, 1.5x slower drift.
private const val BAND_STRENGTH = .85f
private const val CREST_STRENGTH = .80f
private const val FEATHER_SCALE = 1.45f
private const val PERIOD_SCALE = 1.5f
private const val RIBBON_BUFFER_WIDTH = 480f

internal class RibbonBackdropView(context: Context, onFailure: () -> Unit) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private val worker = RibbonRenderWorker {
        // Report on the main thread; Compose then swaps in the static still.
        Handler(Looper.getMainLooper()).post(onFailure)
    }

    init {
        isOpaque = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        surfaceTextureListener = this
    }

    fun update(colors: RibbonColors, running: Boolean, spectrum: () -> AudioSpectrum) {
        worker.spectrum = spectrum
        worker.update(colors, running)
    }

    private fun bufferSize(width: Int, height: Int): Pair<Int, Int> {
        // Soft bands need little resolution; 480 px wide keeps the fragment cost tiny on 4K.
        val scale = minOf(1f, RIBBON_BUFFER_WIDTH / width.coerceAtLeast(1))
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        val (w, h) = bufferSize(width, height)
        worker.attach(surface, w, h)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        val (w, h) = bufferSize(width, height)
        worker.resize(surface, w, h)
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // TextureView recreates its layer on return from HOME and silently resets the
        // buffer to the full View size; repaint now and again once that draw is done.
        if (visibility == VISIBLE) {
            worker.redraw()
            val observer = viewTreeObserver
            observer.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (observer.isAlive) observer.removeOnPreDrawListener(this)
                    post { worker.redraw() }
                    return true
                }
            })
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        worker.detach(surface)
        return false
    }

    fun release() = worker.close()
}

private class RibbonRenderWorker(private val onFailure: () -> Unit) {
    private val thread = HandlerThread("AMATV-ribbons", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val choreographer by lazy { Choreographer.getInstance() }
    @Volatile private var closed = false
    /** Without a capture (music motion off, Atmos, video) this is silence: the ribbons keep their calm drift. */
    @Volatile var spectrum: () -> AudioSpectrum = { SILENCE }
    private val motion = BackdropMotion()
    private var failed = false
    private var surface: SurfaceTexture? = null
    private var width = 1
    private var height = 1
    private var egl: RibbonEglSession? = null
    private var colors: RibbonColors? = null
    private var running = false
    private var scheduled = false
    private var previousFrame = 0L
    private var nextRenderNanos = 0L
    private var elapsedNanos = 0L
    private var resizeRetries = 0

    private val frame = Choreographer.FrameCallback { timestamp ->
        scheduled = false
        if (closed || egl == null) return@FrameCallback
        if (running) {
            if (nextRenderNanos != 0L && timestamp + VSYNC_TOLERANCE < nextRenderNanos) {
                requestFrame()
                return@FrameCallback
            }
            nextRenderNanos = if (nextRenderNanos == 0L) timestamp + FRAME_INTERVAL else
                maxOf(nextRenderNanos + FRAME_INTERVAL, timestamp + FRAME_INTERVAL / 2)
            if (previousFrame != 0L) {
                val interval = timestamp - previousFrame
                motion.advance(interval, runCatching { spectrum() }.getOrDefault(SILENCE))
                // Mid energy quickens the flow. It scales the clock's increment, not the
                // clock, so the ribbons never jump when the music changes.
                val advance = (interval.coerceIn(0L, 64_000_000L) * (1f + FLOW_BOOST * motion.mid)).toLong()
                elapsedNanos = (elapsedNanos + advance) % PHASE_CYCLE_NANOS
            }
            previousFrame = timestamp
        }
        val unsettled = draw()
        if (!unsettled) resizeRetries = 0
        if (running || unsettled && resizeRetries++ < MAX_RESIZE_RETRIES) requestFrame()
    }

    /** Returns true when the drawable changed size under the frame, so another is needed. */
    private fun draw(): Boolean {
        val session = egl ?: return false
        val parameters = colors ?: return false
        return try {
            session.draw(parameters, elapsedNanos / 1_000_000_000f, motion)
        } catch (error: Throwable) {
            fail("Ribbon background frame failed", error)
            false
        }
    }

    private fun requestFrame() {
        if (!scheduled && !closed && egl != null) {
            scheduled = true
            choreographer.postFrameCallback(frame)
        }
    }

    fun update(colors: RibbonColors, running: Boolean) { handler.post {
        if (closed) return@post
        val changed = colors != this.colors
        this.colors = colors
        if (this.running != running) {
            this.running = running
            previousFrame = 0L
            nextRenderNanos = 0L
        }
        // A paused player still shows a frame, and a palette change repaints it.
        if (running || changed) requestFrame()
    } }

    fun attach(texture: SurfaceTexture, width: Int, height: Int) { handler.post {
        if (closed) return@post
        destroySession()
        surface = texture
        this.width = width
        this.height = height
        startSession()
    } }

    fun resize(texture: SurfaceTexture, width: Int, height: Int) { handler.post {
        if (closed || surface !== texture) return@post
        this.width = width
        this.height = height
        try {
            egl?.resize(width, height)
        } catch (error: Throwable) {
            fail("Ribbon background resize failed", error)
            return@post
        }
        requestFrame()
    } }

    fun redraw() { handler.post { if (!closed) requestFrame() } }

    private fun startSession() {
        val texture = surface ?: return
        if (failed || egl != null) return
        try {
            egl = RibbonEglSession(texture, width, height)
        } catch (error: Throwable) {
            fail("Ribbon background unavailable", error)
            return
        }
        requestFrame()
    }

    fun detach(texture: SurfaceTexture) {
        if (!handler.post {
            if (surface === texture) {
                destroySession()
                surface = null
            }
            texture.release()
        }) texture.release()
    }

    fun close() {
        closed = true
        handler.post {
            destroySession()
            surface = null
            thread.quitSafely()
        }
    }

    private fun fail(message: String, error: Throwable) {
        Log.e(TAG, message, error)
        destroySession()
        if (!failed) {
            failed = true
            onFailure()
        }
    }

    private fun destroySession() {
        if (scheduled) choreographer.removeFrameCallback(frame)
        scheduled = false
        previousFrame = 0L
        nextRenderNanos = 0L
        runCatching { egl?.release() }
        egl = null
    }

    private companion object {
        const val TAG = "AMATV-Ribbon"
        const val FRAME_INTERVAL = 1_000_000_000L / 30
        const val FLOW_BOOST = .45f
        val SILENCE = AudioSpectrum()
        const val VSYNC_TOLERANCE = 250_000L
        const val MAX_RESIZE_RETRIES = 8
        // 7560 s is a common multiple of the four ribbon periods (30, 27, 24, 21 s).
        const val PHASE_CYCLE_NANOS = 7_560_000_000_000L
    }
}

private class RibbonEglSession(private val texture: SurfaceTexture, width: Int, height: Int) {
    private var bufferWidth = width
    private var bufferHeight = height
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val configuration: EGLConfig
    private val context: EGLContext
    private var surface = EGL14.EGL_NO_SURFACE
    private val surfaceSize = IntArray(2)
    private val window = Surface(texture)
    private val renderer: RibbonGlRenderer

    init {
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL initialize failed" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "No RGBA8888 ES2 EGL config"
        }
        configuration = checkNotNull(configs[0])
        context = EGL14.eglCreateContext(display, configuration, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "EGL context failed" }
        createWindowSurface(width, height)
        renderer = RibbonGlRenderer()
    }

    private fun createWindowSurface(width: Int, height: Int) {
        texture.setDefaultBufferSize(width, height)
        surface = EGL14.eglCreateWindowSurface(display, configuration, window, intArrayOf(EGL14.EGL_NONE), 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "EGL window surface failed" }
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "EGL make current failed" }
        EGL14.eglSwapInterval(display, 1)
    }

    fun resize(width: Int, height: Int) {
        if (width == bufferWidth && height == bufferHeight) return
        // Recreate the window surface so the new default buffer size takes effect.
        destroyWindowSurface()
        createWindowSurface(width, height)
        bufferWidth = width
        bufferHeight = height
    }

    fun draw(colors: RibbonColors, seconds: Float, motion: BackdropMotion): Boolean {
        // TextureView resets the default buffer size to the full View size whenever it
        // recreates its layer, without a callback. Reassert ours before the next buffer
        // is dequeued, draw with the drawable's real size, and report a late change.
        texture.setDefaultBufferSize(bufferWidth, bufferHeight)
        querySurface()
        val drawnWidth = surfaceSize[0]
        val drawnHeight = surfaceSize[1]
        renderer.draw(drawnWidth, drawnHeight, colors, seconds, motion)
        check(EGL14.eglSwapBuffers(display, surface)) { "EGL swap failed: ${EGL14.eglGetError()}" }
        querySurface()
        val moved = surfaceSize[0] != drawnWidth || surfaceSize[1] != drawnHeight ||
            surfaceSize[0] != bufferWidth || surfaceSize[1] != bufferHeight
        if (moved) Log.i("AMATV-Ribbon", "Drawable ${drawnWidth}x$drawnHeight -> ${surfaceSize[0]}x${surfaceSize[1]}; requested ${bufferWidth}x$bufferHeight")
        return moved
    }

    private fun querySurface() {
        check(EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, surfaceSize, 0))
        check(EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, surfaceSize, 1))
    }

    private fun destroyWindowSurface() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
    }

    fun release() {
        renderer.release()
        destroyWindowSurface()
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        window.release()
    }
}

private class RibbonGlRenderer {
    private val vertices = ByteBuffer.allocateDirect(8 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    private val program = linkProgram()
    private val time = GLES20.glGetUniformLocation(program, "seconds")
    private val energy = GLES20.glGetUniformLocation(program, "energy")
    private val impact = GLES20.glGetUniformLocation(program, "impact")
    private val base = GLES20.glGetUniformLocation(program, "base")
    private val primary = GLES20.glGetUniformLocation(program, "primary")
    private val secondary = GLES20.glGetUniformLocation(program, "secondary")

    init {
        GLES20.glDisable(GLES20.GL_DITHER)
        GLES20.glEnableVertexAttribArray(0)
    }

    fun draw(width: Int, height: Int, colors: RibbonColors, seconds: Float, motion: BackdropMotion) {
        GLES20.glUseProgram(program)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUniform1f(time, seconds)
        GLES20.glUniform3f(energy, motion.bass, motion.mid, motion.treble)
        GLES20.glUniform1f(impact, motion.bassImpact)
        GLES20.glUniform3f(base, colors.base.red, colors.base.green, colors.base.blue)
        GLES20.glUniform3f(primary, colors.primary.red, colors.primary.green, colors.primary.blue)
        GLES20.glUniform3f(secondary, colors.secondary.red, colors.secondary.green, colors.secondary.blue)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() = GLES20.glDeleteProgram(program)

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
                float t = 6.2831853 * seconds / (period * $PERIOD_SCALE);
                feather *= $FEATHER_SCALE;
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
                float alpha = body * light * opacity * $BAND_STRENGTH;
                vec3 color = mix(primary, secondary, colorMix) * (.76 + .24 * light);
                // Treble catches the crest light; a kick flashes it briefly.
                float sheen = 1. + .9 * energy.z + .7 * impact;
                color = mix(color, vec3(.84, .87, .98), min(1., crest * $CREST_STRENGTH * (.14 + .22 * light) * sheen));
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
