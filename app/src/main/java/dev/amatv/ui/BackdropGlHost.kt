package dev.amatv.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import dev.amatv.integration.AudioSpectrum
import kotlin.math.roundToInt

/*
 * GPU host of the Now Playing background. It owns the render thread, the EGL output and
 * its recovery for whichever scene the listener chose; the scene only paints.
 */

/** Keep only the phase/envelopes while its native output is not on screen. */
internal class BackdropGlController(private val scene: BackdropScene) {
    private val worker = BackdropGlWorker(scene)
    private var lastColors = IntArray(0)
    private var lastRunning = false
    val bufferWidth: Int get() = scene.glBufferWidth

    fun update(colors: IntArray, running: Boolean, source: () -> AudioSpectrum) {
        worker.spectrum = source
        if (!colors.contentEquals(lastColors)) {
            lastColors = colors.copyOf()
            worker.palette(scene.palette(colors))
        }
        if (running != lastRunning) {
            lastRunning = running
            worker.running(running)
        }
    }

    fun attach(surface: SurfaceTexture, width: Int, height: Int) = worker.attach(surface, width, height)
    fun resize(surface: SurfaceTexture, width: Int, height: Int) = worker.resize(surface, width, height)
    fun detach(surface: SurfaceTexture) = worker.detach(surface)
    fun refresh(surface: SurfaceTexture) = worker.refresh(surface)
    fun close() = worker.close()
}

/** TextureView participates in the same composition as lyrics/focus; no separate surface hole. */
internal class BackdropTextureView(context: Context, private val renderer: BackdropGlController) : TextureView(context), TextureView.SurfaceTextureListener {
    private var ownedSurface: SurfaceTexture? = null
    private var released = false

    init {
        isOpaque = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        surfaceTextureListener = this
    }

    private fun bufferSize(width: Int, height: Int): Pair<Int, Int> {
        // Soft backgrounds need no full-HD producer texture. Keep the original aspect, and let
        // TextureView's hardware composition enlarge this bounded texture behind the UI.
        val scale = minOf(1f, renderer.bufferWidth.toFloat() / width.coerceAtLeast(1))
        val w = (width * scale).roundToInt().coerceAtLeast(1)
        val h = (height * scale).roundToInt().coerceAtLeast(1)
        return w to h
    }
    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        ownedSurface = surface
        if (released) return
        val (w, h) = bufferSize(width, height)
        renderer.attach(surface, w, h)
    }
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if (released || ownedSurface !== surface) return
        val (w, h) = bufferSize(width, height)
        renderer.resize(surface, w, h)
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // Returning from the launcher can recreate TextureView's layer, which
        // resets the SurfaceTexture to the full View size without a size-changed
        // callback. Re-measure the drawable instead of keeping a stale viewport.
        val surface = ownedSurface
        if (visibility == VISIBLE && surface != null && !released) {
            renderer.refresh(surface)
            refreshAfterNextDraw()
        }
    }

    private fun refreshAfterNextDraw() {
        // TextureView recreates its layer during the draw itself, resetting the
        // buffer size then; check again once that draw has completed.
        val observer = viewTreeObserver
        observer.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (observer.isAlive) observer.removeOnPreDrawListener(this)
                post { ownedSurface?.let { if (!released) renderer.refresh(it) } }
                return true
            }
        })
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (ownedSurface === surface) {
            ownedSurface = null
            renderer.detach(surface)
        }
        // Release only after the producer thread has stopped using this surface.
        return false
    }

    fun release() {
        released = true
        // TextureView destroys its HWUI layer before invoking Destroyed. Let
        // that callback hand off the SurfaceTexture, never free the consumer
        // early merely because Compose has begun removing its AndroidView.
    }
}

private class BackdropGlWorker(private val scene: BackdropScene) {
    private val thread = HandlerThread(scene.tag, Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val choreographer by lazy { Choreographer.getInstance() }
    @Volatile var spectrum: () -> AudioSpectrum = { SILENCE }
    @Volatile private var closed = false
    private var surface: SurfaceTexture? = null
    private var surfaceWidth = 1
    private var surfaceHeight = 1
    private val recovery = BackdropRecovery()
    private val recover = Runnable {
        if (!closed && surface != null && egl == null) createSession()
    }
    private var egl: BackdropEglSession? = null
    private var enabled = false
    private var scheduled = false
    private var previousFrame = 0L
    private var settlingFrames = 0
    private var resizeRetries = 0
    private val motion = BackdropMotion()
    private val pacer = BackdropFramePacer(scene.frameIntervalNanos)
    private val palette = LavaPaletteTransition(scene.palette(intArrayOf(NEUTRAL_ARTWORK)))
    private var activeFrames = 0
    private var drawNanos = 0L
    private var maximumDrawNanos = 0L
    private var swapNanos = 0L
    private var maximumSwapNanos = 0L
    private var cadenceNanos = 0L
    private var cadenceSamples = 0
    private var maximumCadenceNanos = 0L
    private val bandMaximum = FloatArray(3)
    private var responseFrames = 0
    private var responseWindows = 0
    private val responseRange = floatArrayOf(1f, 0f, 1f, 0f)

    private val frame = Choreographer.FrameCallback { timestamp ->
        scheduled = false
        val session = egl
        if (!closed && session != null) {
            if (enabled && !pacer.due(timestamp)) {
                requestFrame()
                return@FrameCallback
            }
            try {
                val measured = if (enabled) spectrum() else SILENCE
                if (enabled && previousFrame != 0L) {
                    val interval = timestamp - previousFrame
                    motion.advance(interval, measured)
                    if (activeFrames < 300) {
                        cadenceNanos += interval
                        maximumCadenceNanos = maxOf(maximumCadenceNanos, interval)
                        cadenceSamples++
                    }
                }
                previousFrame = if (enabled) timestamp else 0L
                val measureFrame = enabled && activeFrames < 300
                val start = if (measureFrame) System.nanoTime() else 0L
                session.draw(motion, palette.sample(timestamp), measureFrame)
                val duration = if (measureFrame) System.nanoTime() - start else 0L
                val swapStart = if (measureFrame) System.nanoTime() else 0L
                if (!session.swap()) resizeRetries = 0
                else if (resizeRetries++ < MAX_RESIZE_RETRIES) settlingFrames = maxOf(settlingFrames, 2)
                val swapDuration = if (measureFrame) System.nanoTime() - swapStart else 0L
                if (measureFrame) {
                    drawNanos += duration
                    maximumDrawNanos = maxOf(maximumDrawNanos, duration)
                    swapNanos += swapDuration
                    maximumSwapNanos = maxOf(maximumSwapNanos, swapDuration)
                    bandMaximum[0] = maxOf(bandMaximum[0], motion.bass)
                    bandMaximum[1] = maxOf(bandMaximum[1], motion.mid)
                    bandMaximum[2] = maxOf(bandMaximum[2], motion.treble)
                    activeFrames++
                    if (activeFrames == 300) {
                        Log.i(scene.tag, "300 frames; CPU submit mean=${drawNanos / 300_000}us max=${maximumDrawNanos / 1_000}us; " +
                            "swap mean=${swapNanos / 300_000}us max=${maximumSwapNanos / 1_000}us; " +
                            "${session.gpuTiming()}; " +
                            "display callback mean=${if (cadenceSamples > 0) cadenceNanos / cadenceSamples / 1_000 else -1}us max=${maximumCadenceNanos / 1_000}us; " +
                            "measured band maxima=${bandMaximum.joinToString { (it * 100).roundToInt().toString() }}%")
                    }
                }
                if (enabled && measured.available && motion.elapsedNanos > 2_000_000_000L && responseWindows < 4) {
                    responseRange[0] = minOf(responseRange[0], measured.bass)
                    responseRange[1] = maxOf(responseRange[1], measured.bass)
                    responseRange[2] = minOf(responseRange[2], motion.bassImpact)
                    responseRange[3] = maxOf(responseRange[3], motion.bassImpact)
                    responseFrames++
                    if (responseFrames == 120) {
                        Log.i(scene.tag, "Bass response: measured=${(responseRange[0] * 100).roundToInt()}..${(responseRange[1] * 100).roundToInt()}%, impact=${(responseRange[2] * 100).roundToInt()}..${(responseRange[3] * 100).roundToInt()}%")
                        responseWindows++
                        responseFrames = 0
                        responseRange[0] = 1f; responseRange[1] = 0f
                        responseRange[2] = 1f; responseRange[3] = 0f
                    }
                }
                recovery.succeeded()
                settlingFrames = (settlingFrames - 1).coerceAtLeast(0)
                if (enabled || settlingFrames > 0 || palette.isChanging(timestamp)) requestFrame()
            } catch (error: Throwable) {
                // Keep the last complete texture instead of clearing/retrying every frame.
                Log.e(scene.tag, "Native background renderer interrupted", error)
                destroySession()
                scheduleRecovery()
            }
        }
    }

    private fun requestFrame() {
        if (!scheduled && !closed && egl != null) {
            scheduled = true
            choreographer.postFrameCallback(frame)
        }
    }

    fun palette(colors: FloatArray) { handler.post {
        if (!closed) { palette.retarget(colors, System.nanoTime()); requestFrame() }
    } }

    fun running(value: Boolean) { handler.post {
        enabled = value
        previousFrame = 0L
        pacer.reset()
        if (value && egl == null && surface != null) {
            // A new visible playback visit may retry a route whose previous
            // consecutive failures exhausted the bounded recovery allowance.
            recovery.succeeded()
            handler.removeCallbacks(recover)
            createSession()
        } else requestFrame()
    } }

    private fun createSession() {
        val texture = surface ?: return
        if (closed) return
        try {
            egl = BackdropEglSession(texture, surfaceWidth, surfaceHeight, scene)
            settlingFrames = 2
            requestFrame()
        } catch (error: Throwable) {
            Log.e(scene.tag, "Native background initialization failed", error)
            scheduleRecovery()
        }
    }

    private fun scheduleRecovery() {
        if (closed || surface == null) return
        val delay = recovery.retryDelayMs() ?: return
        handler.removeCallbacks(recover)
        handler.postDelayed(recover, delay)
    }

    fun attach(texture: SurfaceTexture, width: Int, height: Int) {
        handler.post {
            // The View still owns its live consumer until Destroyed; that
            // callback also releases a texture when this worker has quit.
            if (closed) return@post
            handler.removeCallbacks(recover)
            recovery.succeeded()
            destroySession()
            surface = texture
            surfaceWidth = width
            surfaceHeight = height
            createSession()
            Log.i(scene.tag, "Output attached ${width}x$height; retained phase=${motion.elapsedNanos}ns")
        }
    }

    fun resize(texture: SurfaceTexture, width: Int, height: Int) { handler.post {
        if (closed || surface !== texture) return@post
        surfaceWidth = width
        surfaceHeight = height
        try {
            if (egl == null) {
                handler.removeCallbacks(recover)
                recovery.succeeded()
                createSession()
                return@post
            }
            egl?.resize(width, height)
            // A paused player also needs the resized producer's first complete buffers.
            settlingFrames = 2
            requestFrame()
        } catch (error: Throwable) {
            Log.e(scene.tag, "Native background resize failed", error)
            destroySession()
            scheduleRecovery()
        }
    } }

    fun refresh(texture: SurfaceTexture) { handler.post {
        if (closed || surface !== texture) return@post
        settlingFrames = maxOf(settlingFrames, 2)
        requestFrame()
    } }

    fun detach(texture: SurfaceTexture) {
        if (!handler.post {
            if (surface === texture) {
                handler.removeCallbacks(recover)
                destroySession()
                surface = null
                Log.i(scene.tag, "Output released; retained phase=${motion.elapsedNanos}ns")
            }
            texture.release()
        }) texture.release()
    }

    fun close() {
        if (closed) return
        closed = true
        handler.post {
            handler.removeCallbacks(recover)
            destroySession()
            surface = null
            thread.quitSafely()
        }
    }

    private fun destroySession() {
        if (scheduled) choreographer.removeFrameCallback(frame)
        scheduled = false
        previousFrame = 0L
        pacer.reset()
        settlingFrames = 0
        egl?.release()
        egl = null
    }

    private companion object {
        const val MAX_RESIZE_RETRIES = 8
        val SILENCE = AudioSpectrum()
    }
}

private class BackdropEglSession(
    private val texture: SurfaceTexture,
    width: Int,
    height: Int,
    private val scene: BackdropScene,
) {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var configuration: EGLConfig? = null
    private val surfaceSize = IntArray(2)
    private val window = Surface(texture)
    private var renderer: BackdropGlPainter? = null
    private var requestedWidth = width.coerceAtLeast(1)
    private var requestedHeight = height.coerceAtLeast(1)

    init {
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY)
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1))
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            fun chooseConfig(bit: Int): EGLConfig? {
                val attributes = intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, bit, EGL14.EGL_NONE,
                )
                return if (EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) configs[0] else null
            }
            var config = chooseConfig(0x40) // EGL_OPENGL_ES3_BIT_KHR, when the device supports it.
            if (config != null) {
                context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            }
            if (context == EGL14.EGL_NO_CONTEXT) {
                EGL14.eglGetError()
                config = checkNotNull(chooseConfig(EGL14.EGL_OPENGL_ES2_BIT))
                context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            }
            check(context != EGL14.EGL_NO_CONTEXT)
            configuration = checkNotNull(config)
            createWindowSurface(width, height)
            renderer = scene.glPainter(surfaceSize[0], surfaceSize[1])
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    private fun createWindowSurface(width: Int, height: Int) {
        requestedWidth = width.coerceAtLeast(1)
        requestedHeight = height.coerceAtLeast(1)
        texture.setDefaultBufferSize(requestedWidth, requestedHeight)
        eglSurface = EGL14.eglCreateWindowSurface(
            display, configuration, window, intArrayOf(EGL14.EGL_NONE), 0,
        )
        check(eglSurface != EGL14.EGL_NO_SURFACE)
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context))
        check(EGL14.eglSwapInterval(display, 1))
        synchronizeViewport()
    }

    private fun querySurface() {
        check(EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, surfaceSize, 0))
        check(EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, surfaceSize, 1))
        check(surfaceSize[0] > 0 && surfaceSize[1] > 0)
    }

    private fun synchronizeViewport() {
        // Requested TextureView dimensions are not the EGL drawable's dimensions.
        // A 960x540 viewport in a 1920x1080 drawable paints only its lower-left quarter.
        querySurface()
        renderer?.resize(surfaceSize[0], surfaceSize[1])
    }

    fun resize(width: Int, height: Int) {
        // SurfaceTexture requires a new EGL window surface for a new default buffer
        // size to take effect reliably. Retain the context, shaders and last latched
        // TextureView frame so the scene keeps its phase without a black clear.
        check(EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT))
        check(EGL14.eglDestroySurface(display, eglSurface))
        eglSurface = EGL14.EGL_NO_SURFACE
        createWindowSurface(width, height)
    }

    fun draw(motion: BackdropMotion, colors: FloatArray, measureGpu: Boolean) {
        // TextureView silently resets the default buffer size to the full View size
        // whenever it recreates its layer (e.g. on return from HOME). Reassert ours
        // before the next buffer is dequeued, then match the drawable actually used.
        texture.setDefaultBufferSize(requestedWidth, requestedHeight)
        synchronizeViewport()
        renderer?.draw(motion, colors, measureGpu)
    }
    fun gpuTiming(): String = renderer?.gpuTiming() ?: "GPU timer unavailable"
    /** Swaps, and reports whether the drawable no longer matches the frame just drawn. */
    fun swap(): Boolean {
        val drawnWidth = surfaceSize[0]
        val drawnHeight = surfaceSize[1]
        check(EGL14.eglSwapBuffers(display, eglSurface)) { "EGL swap failed: ${EGL14.eglGetError()}" }
        querySurface()
        val moved = surfaceSize[0] != drawnWidth || surfaceSize[1] != drawnHeight ||
            surfaceSize[0] != requestedWidth || surfaceSize[1] != requestedHeight
        if (moved) Log.i(scene.tag, "Drawable ${drawnWidth}x$drawnHeight -> ${surfaceSize[0]}x${surfaceSize[1]}; requested ${requestedWidth}x$requestedHeight")
        return moved
    }
    fun release() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            renderer?.release()
            renderer = null
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
            display = EGL14.EGL_NO_DISPLAY
        }
        window.release()
    }
}
