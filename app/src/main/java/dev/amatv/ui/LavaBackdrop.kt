package dev.amatv.ui

import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import kotlin.math.roundToInt

/** The music-reactive lava: merged blobs in the cover's colors under a heavy blur. */
internal class LavaScene : BackdropScene {
    override val tag = "AMATV-lava"
    // Heavy blur needs no full-HD producer texture.
    override val glBufferWidth = 960
    override fun palette(artwork: IntArray): FloatArray = LavaPalette.from(artwork)
    override fun background(artwork: IntArray): Int = 0xFF171722.toInt()
    override fun glPainter(width: Int, height: Int): BackdropGlPainter = LavaGlPainter(width, height)
    override fun cpuPainter(): BackdropCpuPainter = LavaCpuField()
}

/** Four bounded GPU passes: field, horizontal blur, vertical blur, output-resolution dither. */
private class LavaGlPainter(private var width: Int, private var height: Int) : BackdropGlPainter {
    private val quad = BackdropQuad()
    private val field = program(FIELD)
    private val blur = program(BLUR)
    private val output = program(OUTPUT)
    private val textures = IntArray(2)
    private val targets = IntArray(2)
    private val timeLocation = GLES20.glGetUniformLocation(field, "t")
    private val aspectLocation = GLES20.glGetUniformLocation(field, "aspect")
    private val colorsLocation = GLES20.glGetUniformLocation(field, "colors[0]")
    private val energyLocation = GLES20.glGetUniformLocation(field, "energy")
    private val bassImpactLocation = GLES20.glGetUniformLocation(field, "bassImpact")
    private val blurStepLocation = GLES20.glGetUniformLocation(blur, "stepSize")
    private var bufferWidth = 0
    private var bufferHeight = 0
    private val halfFloatType: Int
    private val halfFloatFormat: Int
    private val gpuTimer: LavaGpuTimer?

    init {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DITHER)
        GLES20.glGenTextures(2, textures, 0)
        GLES20.glGenFramebuffers(2, targets, 0)
        for (texture in textures) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        val extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty()
        val es3 = GLES20.glGetString(GLES20.GL_VERSION).orEmpty().contains("OpenGL ES 3")
        gpuTimer = if (es3 && extensions.split(' ').contains("GL_EXT_disjoint_timer_query")) LavaGpuTimer.create() else null
        halfFloatType = when {
            es3 -> 0x140B // GL_HALF_FLOAT
            listOf("GL_OES_texture_half_float", "GL_OES_texture_half_float_linear", "GL_EXT_color_buffer_half_float").all(extensions::contains) -> 0x8D61
            else -> 0
        }
        halfFloatFormat = if (es3) 0x881A else GLES20.GL_RGBA // GL_RGBA16F on ES3
        Log.i("AMATV-lava", "Native ${GLES20.glGetString(GLES20.GL_VERSION)} ${GLES20.glGetString(GLES20.GL_RENDERER)}; half-float candidate=${halfFloatType != 0}; nonblocking GPU timer=${gpuTimer != null}")
    }

    override fun resize(width: Int, height: Int) {
        this.width = width.coerceAtLeast(1)
        this.height = height.coerceAtLeast(1)
    }

    private fun allocate(type: Int, format: Int = GLES20.GL_RGBA): Boolean {
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, format, bufferWidth, bufferHeight, 0, GLES20.GL_RGBA, type, null)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targets[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, textures[i], 0)
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) return false
        }
        return GLES20.glGetError() == GLES20.GL_NO_ERROR
    }

    override fun draw(motion: BackdropMotion, colors: FloatArray, measureGpu: Boolean) {
        val aspect = width.toFloat() / height.coerceAtLeast(1)
        val lowHeight = 128
        val lowWidth = (lowHeight * aspect).roundToInt().coerceIn(64, 512)
        if (lowWidth != bufferWidth || lowHeight != bufferHeight) {
            bufferWidth = lowWidth; bufferHeight = lowHeight
            val highPrecision = halfFloatType != 0 && allocate(halfFloatType, halfFloatFormat)
            if (!highPrecision) {
                repeat(8) { GLES20.glGetError() }
                check(allocate(GLES20.GL_UNSIGNED_BYTE)) { "Unable to allocate lava targets" }
            }
            Log.i("AMATV-lava", "Field ${bufferWidth}x$bufferHeight; intermediate=${if (highPrecision) "RGBA16F" else "RGBA8"}; output=${width}x$height")
        }
        // The diagnostic window is bounded too: no query polling once its report
        // has been emitted. Unsupported devices use exactly the normal draw path.
        if (measureGpu) gpuTimer?.begin()
        GLES20.glUseProgram(field)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targets[0])
        GLES20.glViewport(0, 0, bufferWidth, bufferHeight)
        GLES20.glUniform1f(timeLocation, motion.elapsedNanos / 1_000_000_000f * 2.4f)
        GLES20.glUniform1f(aspectLocation, aspect)
        GLES20.glUniform3fv(colorsLocation, 5, colors, 0)
        GLES20.glUniform3f(energyLocation, motion.bass, motion.mid, motion.treble)
        GLES20.glUniform1f(bassImpactLocation, motion.bassImpact)
        quad.draw()
        // Heavy blur in height-normalized units, independent of display resolution.
        GLES20.glUseProgram(blur)
        GLES20.glUniform2f(blurStepLocation, .02475f / aspect, 0f)
        sample(blur, textures[0], targets[1], bufferWidth, bufferHeight)
        GLES20.glUniform2f(blurStepLocation, 0f, .02475f)
        sample(blur, textures[1], targets[0], bufferWidth, bufferHeight)
        sample(output, textures[0], 0, width, height)
        if (measureGpu) gpuTimer?.end()
    }

    override fun gpuTiming(): String = gpuTimer?.report() ?: super.gpuTiming()

    private fun sample(program: Int, texture: Int, destination: Int, w: Int, h: Int) {
        GLES20.glUseProgram(program)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, destination)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        // Samplers default to unit zero. No uniform lookup or new objects on the frame path.
        quad.draw()
    }

    override fun release() {
        quad.release()
        gpuTimer?.release()
        GLES20.glDeleteFramebuffers(2, targets, 0)
        GLES20.glDeleteTextures(2, textures, 0)
        GLES20.glDeleteProgram(field); GLES20.glDeleteProgram(blur); GLES20.glDeleteProgram(output)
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

    private fun program(fragment: String): Int {
        val vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
        val shader = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex); GLES20.glAttachShader(program, shader)
        GLES20.glBindAttribLocation(program, 0, "a")
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { GLES20.glGetProgramInfoLog(program) }
        GLES20.glDeleteShader(vertex); GLES20.glDeleteShader(shader)
        return program
    }

    private companion object {
        const val VERTEX = "attribute vec2 a; varying vec2 uv; void main(){uv=a*.5+.5;gl_Position=vec4(a,0.,1.);}"
        val FIELD = """
            precision highp float;
            varying vec2 uv; uniform float t; uniform float aspect; uniform vec3 colors[5]; uniform vec3 energy; uniform float bassImpact;
            float ellipse(vec2 p, vec2 c, vec2 r){return (length((p-c)/r)-1.)*min(r.x,r.y);}
            float merge(float a,float b,float k){float h=clamp(.5+.5*(b-a)/k,0.,1.);return mix(b,a,h)-k*h*(1.-h);}
            void main(){
              vec2 p=vec2(uv.x*aspect,1.-uv.y);float x=p.x;
              p.x+=.06*sin(p.y*5.+t*.16)+.03*sin(p.y*9.-t*.11);
              p.y+=.045*sin(x*3.8-t*.12);
              float center=aspect*.61;
              float hit=bassImpact;
              float g=ellipse(p,vec2(center+.19*sin(t*.17)-.07*hit,.07+.15*sin(t*.12)),vec2(.165+.06*energy.x+.14*hit,.49+.025*energy.x+.04*hit));
              g=merge(g,ellipse(p,vec2(center+.21*sin(t*.13+.8)+.09*hit,.43+.14*sin(t*.18)),vec2(.18+.055*energy.x+.12*hit,.30-.025*hit)),.12);
              g=merge(g,ellipse(p,vec2(center-.08+.25*sin(t*.11+2.),.91+.20*cos(t*.17)-.07*hit),vec2(.12+.035*energy.x+.08*hit,.15)),.10);
              float side=ellipse(p,vec2(-.13+.18*sin(t*.12+.7),.79+.18*sin(t*.10)),vec2(.34+.04*hit,.61));
              side=merge(side,ellipse(p,vec2(aspect+.14+.07*cos(t*.13),.24+.12*cos(t*.11)),vec2(.27,.70)),.08);
              float m=ellipse(p,vec2(aspect*.34+.18*sin(t*.1)-.05*hit,1.07+.18*cos(t*.14)),vec2(.31-.025*hit,.45));
              m=merge(m,ellipse(p,vec2(aspect*.85+.16*sin(t*.11+2.),.17+.16*cos(t*.15)),vec2(.16,.57)),.08);
              m=merge(m,ellipse(p,vec2(aspect*.94+.14*cos(t*.09),1.19+.10*sin(t*.12)),vec2(.37,.43)),.1);
              float gm=1.-smoothstep(-.012,.018,g),sm=1.-smoothstep(-.012,.018,side),mm=1.-smoothstep(-.012,.018,m);
              vec3 ink=colors[0]*(.96+.045*sin(p.y*2.+p.x)+.012*energy.y+.006*energy.z);
              vec3 edgeColor=mix(colors[1],mix(colors[3],colors[4],smoothstep(0.,aspect,p.x)),.24);
              vec3 color=mix(ink,edgeColor,sm*.9);
              color=mix(color,colors[1]*(.84+.16*(1.-smoothstep(-.15,.05,g))),gm);
              color=mix(color,colors[2]*(.84+.16*(1.-smoothstep(-.18,.05,m))),mm*(1.-gm*.65));
              gl_FragColor=vec4(color,1.);
            }
        """.trimIndent()
        val BLUR = """
            precision mediump float; varying vec2 uv; uniform sampler2D image; uniform vec2 stepSize;
            void main(){vec3 color=texture2D(image,uv).rgb*.227027027;
              color+=(texture2D(image,uv+stepSize).rgb+texture2D(image,uv-stepSize).rgb)*.194594595;
              color+=(texture2D(image,uv+stepSize*2.).rgb+texture2D(image,uv-stepSize*2.).rgb)*.121621622;
              color+=(texture2D(image,uv+stepSize*3.).rgb+texture2D(image,uv-stepSize*3.).rgb)*.054054054;
              color+=(texture2D(image,uv+stepSize*4.).rgb+texture2D(image,uv-stepSize*4.).rgb)*.016216216;
              gl_FragColor=vec4(color,1.);}
        """.trimIndent()
        val OUTPUT = """
            precision mediump float; varying vec2 uv; uniform sampler2D image;
            void main(){vec3 color=texture2D(image,uv).rgb;
              float n=fract(52.9829189*fract(dot(gl_FragCoord.xy,vec2(.06711056,.00583715))))-.5;
              gl_FragColor=vec4(clamp(color+n/255.,0.,1.),1.);}
        """.trimIndent()
    }
}

/** Optional diagnostics: consume only completed queries; never wait for the GPU or call glFinish. */
private class LavaGpuTimer private constructor() {
    private val queries = IntArray(4)
    private val pending = BooleanArray(4)
    private val valid = BooleanArray(4)
    private val completed = BooleanArray(4)
    private val value = IntArray(1)
    private var next = 0
    private var active = -1
    private var samples = 0
    private var totalNanos = 0L
    private var maximumNanos = 0L

    init { GLES30.glGenQueries(queries.size, queries, 0) }

    fun begin() {
        // A query older than this frame may still be queued behind other GPU work.
        // Leave it alone until availability is true rather than serializing rendering.
        for (index in queries.indices) {
            completed[index] = false
            if (pending[index]) {
                GLES30.glGetQueryObjectuiv(queries[index], GLES30.GL_QUERY_RESULT_AVAILABLE, value, 0)
                completed[index] = value[0] != 0
            }
        }
        GLES20.glGetIntegerv(GPU_DISJOINT, value, 0)
        if (value[0] != 0) valid.fill(false)
        for (index in queries.indices) {
            if (!completed[index]) continue
            GLES30.glGetQueryObjectuiv(queries[index], GLES30.GL_QUERY_RESULT, value, 0)
            pending[index] = false
            // The Java ES3 API exposes the 32-bit getter. A saturated result is
            // not a usable sub-frame duration, and must not be reported as one.
            if (valid[index] && value[0] != 0 && value[0] != -1) {
                val duration = value[0].toLong() and 0xffffffffL
                totalNanos += duration
                maximumNanos = maxOf(maximumNanos, duration)
                samples++
            }
        }
        if (!pending[next]) {
            active = next
            valid[active] = true
            GLES30.glBeginQuery(TIME_ELAPSED, queries[next])
            next = (next + 1) % queries.size
        }
    }

    fun end() {
        if (active < 0) return
        GLES30.glEndQuery(TIME_ELAPSED)
        pending[active] = true
        active = -1
    }

    fun release() { GLES30.glDeleteQueries(queries.size, queries, 0) }

    fun report(): String = if (samples == 0) "GPU timer unavailable: no positive valid results"
        else "GPU samples=$samples mean=${totalNanos / samples / 1_000}us max=${maximumNanos / 1_000}us"

    companion object {
        const val TIME_ELAPSED = 0x88BF // GL_TIME_ELAPSED_EXT
        const val GPU_DISJOINT = 0x8FBB // GL_GPU_DISJOINT_EXT
        private const val QUERY_COUNTER_BITS = 0x8864 // GL_QUERY_COUNTER_BITS_EXT

        fun create(): LavaGpuTimer? {
            val bits = IntArray(1)
            GLES30.glGetQueryiv(TIME_ELAPSED, QUERY_COUNTER_BITS, bits, 0)
            // EXT allows a zero-bit counter, which cannot provide timings.
            return if (bits[0] >= 30) LavaGpuTimer() else null
        }
    }
}
