package dev.amatv.ui

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One Now Playing background style. The hosts own the thread, the output and its recovery;
 * a scene only maps cover colors to its palette and paints frames: on the GPU, or into a
 * small bitmap on memory-constrained devices. One instance serves one host.
 */
internal interface BackdropScene {
    /** Log tag and render thread name. */
    val tag: String

    /** Zero paints at the display rate. */
    val frameIntervalNanos: Long get() = 0L

    /** Width of the GPU buffer; the window's composition enlarges it behind the UI. */
    val glBufferWidth: Int

    fun palette(artwork: IntArray): FloatArray

    /** ARGB shown behind the output until its first frame arrives. */
    fun background(artwork: IntArray): Int

    /** Called on the render thread with its EGL context current. */
    fun glPainter(width: Int, height: Int): BackdropGlPainter

    fun cpuPainter(): BackdropCpuPainter
}

/** Lives on the render thread, between an EGL context's creation and its release. */
internal interface BackdropGlPainter {
    fun resize(width: Int, height: Int)
    fun draw(motion: BackdropMotion, colors: FloatArray, measureGpu: Boolean)
    fun gpuTiming(): String = "GPU timer unavailable"
    fun release()
}

/**
 * The full-screen quad a painter covers its viewport with, as attribute 0. GL owns a copy:
 * a client-side array is read from Java memory at every draw, and nothing would keep that
 * memory alive once the optimizer drops a field that only the constructor reads.
 */
internal class BackdropQuad {
    private val buffer = IntArray(1)

    init {
        val corners = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val bytes = corners.size * Float.SIZE_BYTES
        val vertices = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
        vertices.put(corners).position(0)
        GLES20.glGenBuffers(1, buffer, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buffer[0])
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, bytes, vertices, GLES20.GL_STATIC_DRAW)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0)
    }

    fun draw() = GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

    fun release() = GLES20.glDeleteBuffers(1, buffer, 0)
}

internal interface BackdropCpuPainter {
    val width: Int
    val height: Int

    /** Fills [pixels] (width * height, opaque ARGB) without allocating. */
    fun render(motion: BackdropMotion, colors: FloatArray, aspect: Float, pixels: IntArray)
}

/** Lets a slow scene skip display callbacks instead of painting at the display rate. */
internal class BackdropFramePacer(private val intervalNanos: Long) {
    private var nextNanos = 0L

    fun reset() { nextNanos = 0L }

    /** True when the display callback at [timestamp] should paint. */
    fun due(timestamp: Long): Boolean {
        if (intervalNanos == 0L) return true
        if (nextNanos != 0L && timestamp + VSYNC_TOLERANCE < nextNanos) return false
        // A late callback moves the grid forward rather than bunching the next frames.
        nextNanos = if (nextNanos == 0L) timestamp + intervalNanos else
            maxOf(nextNanos + intervalNanos, timestamp + intervalNanos / 2)
        return true
    }

    private companion object {
        const val VSYNC_TOLERANCE = 250_000L
    }
}

/** The cover has not been decoded yet. */
internal const val NEUTRAL_ARTWORK = 0xFF33333B.toInt()
