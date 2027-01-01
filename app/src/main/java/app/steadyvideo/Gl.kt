package app.steadyvideo

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

fun floats(count: Int): FloatBuffer = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

/** Drawing on the graphics chip: into [window] (the new film), or without one just small grey pictures. Stays on one thread. */
class Gl(window: Surface?) : AutoCloseable {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: android.opengl.EGLContext
    private val surface: android.opengl.EGLSurface
    val picture: Int

    init {
        EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)
        val configs = arrayOfNulls<EGLConfig>(1)
        val wish = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, if (window == null) EGL14.EGL_PBUFFER_BIT else EGL14.EGL_WINDOW_BIT,
            if (window == null) EGL14.EGL_NONE else RECORDABLE, 1, EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(display, wish, 0, configs, 0, 1, IntArray(1), 0) && configs[0] != null) { "no EGL config" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        surface = if (window == null) EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        else EGL14.eglCreateWindowSurface(display, configs[0], window, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "no GL: ${EGL14.eglGetError()}" }
        picture = IntArray(1).also { glGenTextures(1, it, 0) }[0]
        glBindTexture(OES, picture)
        glTexParameteri(OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    }

    private fun program(vertex: String, vararg fragments: String): Int {
        fun part(kind: Int, text: String): Int {
            val s = glCreateShader(kind); glShaderSource(s, text); glCompileShader(s)
            val ok = IntArray(1); glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) { android.util.Log.w("Steady", "shader: " + glGetShaderInfoLog(s)); glDeleteShader(s); return 0 }
            return s
        }
        for (text in fragments) {                            // the first that this phone understands
            val f = part(GL_FRAGMENT_SHADER, text); if (f == 0) continue
            val p = glCreateProgram(); glAttachShader(p, part(GL_VERTEX_SHADER, vertex)); glAttachShader(p, f); glLinkProgram(p)
            val ok = IntArray(1); glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) continue
            // "picture" reads from slot 0 and "canvas" from slot 1. Told later, the first picture drawn would be black on some phones.
            glUseProgram(p); glUniform1i(glGetUniformLocation(p, "canvas"), 1); glUseProgram(0)
            return p
        }
        error("no shader works: ${glGetError()}")
    }

    // ------------------------------------------------ small grey pictures for the core

    private val grey by lazy { program(FULL, GREY) }
    private var room = 0

    /** The current picture in grey, [w] x [h], the top row first. Four pixels travel as one. */
    fun small(matrix: FloatArray, w: Int, h: Int, into: ByteBuffer) {
        if (room == 0) {
            val t = IntArray(1); glGenTextures(1, t, 0); glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, t[0])
            glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, w / 4, h); glActiveTexture(GL_TEXTURE0)
            val f = IntArray(1); glGenFramebuffers(1, f, 0); room = f[0]
            glBindFramebuffer(GL_FRAMEBUFFER, room); glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t[0], 0)
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "no room for small pictures" }
        }
        glViewport(0, 0, w / 4, h)
        glUseProgram(grey)
        glUniformMatrix4fv(glGetUniformLocation(grey, "film"), 1, false, matrix, 0)
        glUniform2f(glGetUniformLocation(grey, "size"), w.toFloat(), h.toFloat())
        glDrawArrays(GL_TRIANGLES, 0, 3)
        into.position(0)
        glReadPixels(0, 0, w / 4, h, GL_RGBA, GL_UNSIGNED_BYTE, into)
    }

    // ------------------------------------------------ the new film

    private val sharp by lazy { program(BENT, SHARP, PLAIN) }
    private val filled by lazy { program(BENT, FILL) }
    private val shown by lazy { program(FULL, SHOW) }
    private val places: FloatBuffer by lazy {
        floats((N + 1) * (N + 1) * 2).apply { for (r in 0..N) for (c in 0..N) { put(2f * c / N - 1); put(1 - 2f * r / N) }; position(0) }
    }
    private val corners: ShortBuffer by lazy {
        ByteBuffer.allocateDirect(N * N * 12).order(ByteOrder.nativeOrder()).asShortBuffer().apply {
            for (r in 0 until N) for (c in 0 until N) { val a = r * (N + 1) + c; val b = a + N + 1; for (i in intArrayOf(a, b, a + 1, a + 1, b, b + 1)) put(i.toShort()) }
            position(0)
        }
    }

    private fun bend(program: Int, matrix: FloatArray, mesh: FloatBuffer, past: FloatBuffer?, w: Int, h: Int) {
        glViewport(0, 0, w, h)
        glUseProgram(program)
        glUniformMatrix4fv(glGetUniformLocation(program, "film"), 1, false, matrix, 0)
        glEnableVertexAttribArray(0); glEnableVertexAttribArray(1)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, places); glVertexAttribPointer(1, 2, GL_FLOAT, false, 0, mesh)
        if (past != null) { glEnableVertexAttribArray(2); glVertexAttribPointer(2, 2, GL_FLOAT, false, 0, past) }
    }

    private fun show(micros: Long) {
        glGetError().let { check(it == GL_NO_ERROR) { "GL error $it" } }
        EGLExt.eglPresentationTimeANDROID(display, surface, micros * 1000)
        check(EGL14.eglSwapBuffers(display, surface)) { "the encoder took no picture: ${EGL14.eglGetError()}" }
    }

    /** Draws the current picture bent by [mesh] and hands it to the encoder. */
    fun draw(matrix: FloatArray, mesh: FloatBuffer, w: Int, h: Int, micros: Long, extra: Float) {
        bend(sharp, matrix, mesh, null, w, h)
        glUniform1f(glGetUniformLocation(sharp, "extra"), extra)
        glDrawElements(GL_TRIANGLES, N * N * 6, GL_UNSIGNED_SHORT, corners)
        show(micros)
    }

    // ------------------------------------------------ the new film with nothing cut

    /** The new picture before this one, and room for the next. What it shows at its edges is not lost. */
    private var canvas = intArrayOf()
    private var desk = intArrayOf()
    private var last = 0

    /**
     * Lays the current picture over the last new one, or with [under] beneath it: what the current one does not show
     * stays as it was seen at another moment. What nobody has seen yet is a soft mirror image of the edge.
     */
    fun blend(matrix: FloatArray, mesh: FloatBuffer, past: FloatBuffer, w: Int, h: Int, under: Boolean) {
        glActiveTexture(GL_TEXTURE1)
        if (canvas.isEmpty()) {
            canvas = IntArray(2); desk = IntArray(2); glGenTextures(2, canvas, 0); glGenFramebuffers(2, desk, 0)
            for (i in 0..1) {
                glBindTexture(GL_TEXTURE_2D, canvas[i]); glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, w, h)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                glBindFramebuffer(GL_FRAMEBUFFER, desk[i]); glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, canvas[i], 0)
                check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "no room to fill the edges" }
                glClearColor(0f, 0f, 0f, 0f); glClear(GL_COLOR_BUFFER_BIT)
            }
        }
        glBindTexture(GL_TEXTURE_2D, canvas[last])
        glActiveTexture(GL_TEXTURE0)                          // where the film's pictures arrive
        last = 1 - last
        glBindFramebuffer(GL_FRAMEBUFFER, desk[last])
        bend(filled, matrix, mesh, past, w, h)
        glUniform1f(glGetUniformLocation(filled, "under"), if (under) 1f else 0f)
        glDrawElements(GL_TRIANGLES, N * N * 6, GL_UNSIGNED_SHORT, corners)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
    }

    /** Hands what [blend] made to the encoder. */
    fun drawBlended(w: Int, h: Int, micros: Long, extra: Float) {
        glViewport(0, 0, w, h)
        glUseProgram(shown)
        glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, canvas[last]); glActiveTexture(GL_TEXTURE0)
        glUniform1f(glGetUniformLocation(shown, "extra"), extra)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        show(micros)
    }

    override fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface); EGL14.eglDestroyContext(display, context); EGL14.eglReleaseThread()
    }

    private companion object {
        const val N = Study.MESH
        const val OES = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        const val RECORDABLE = 0x3142
        const val HEAD = "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\nprecision highp float;\nuniform highp samplerExternalOES picture;\n"
        const val FULL = "#version 300 es\nvoid main() { gl_Position = vec4(gl_VertexID == 1 ? 3. : -1., gl_VertexID == 2 ? 3. : -1., 0., 1.); }"
        const val GREY = HEAD + """
            uniform mat4 film; uniform vec2 size; out vec4 color;
            float one(vec2 p) { vec2 at = p / size; return dot(texture(picture, (film * vec4(at.x, 1. - at.y, 0., 1.)).xy).rgb, vec3(.299, .587, .114)); }
            float area(vec2 p) { return .25 * (one(p + vec2(-.25, -.25)) + one(p + vec2(.25, -.25)) + one(p + vec2(-.25, .25)) + one(p + vec2(.25, .25))); }
            void main() { vec2 p = vec2((gl_FragCoord.x - .5) * 4. + .5, gl_FragCoord.y);
                color = vec4(area(p), area(p + vec2(1., 0.)), area(p + vec2(2., 0.)), area(p + vec2(3., 0.))); }"""
        const val BENT = """#version 300 es
            layout(location = 0) in vec2 place; layout(location = 1) in vec2 from; layout(location = 2) in vec2 past;
            uniform mat4 film; out vec2 at; out vec2 spot; out vec2 old;
            void main() { gl_Position = vec4(place, 0., 1.); at = (film * vec4(from.x, 1. - from.y, 0., 1.)).xy; spot = from; old = vec2(past.x, 1. - past.y); }"""
        /** Catmull-Rom over 4x4 pixels in nine reads: enlarging a little does not blur. */
        private fun cubic(name: String, kind: String, texture: String) = """
            vec4 $name(vec2 at) {
                vec2 size = vec2(textureSize($texture, 0)), p = at * size, c = floor(p - .5) + .5, f = p - c;
                vec2 w0 = f * (-.5 + f * (1. - .5 * f)), w1 = 1. + f * f * (-2.5 + 1.5 * f), w2 = f * (.5 + f * (2. - 1.5 * f)), w3 = f * f * (-.5 + .5 * f);
                vec2 w = w1 + w2, a = (c - 1.) / size, b = (c + w2 / w) / size, d = (c + 2.) / size;
                vec4 sum = (texture($texture, vec2(a.x, a.y)) * w0.x + texture($texture, vec2(b.x, a.y)) * w.x + texture($texture, vec2(d.x, a.y)) * w3.x) * w0.y
                    + (texture($texture, vec2(a.x, b.y)) * w0.x + texture($texture, vec2(b.x, b.y)) * w.x + texture($texture, vec2(d.x, b.y)) * w3.x) * w.y
                    + (texture($texture, vec2(a.x, d.y)) * w0.x + texture($texture, vec2(b.x, d.y)) * w.x + texture($texture, vec2(d.x, d.y)) * w3.x) * w3.y;
                $kind
            }"""
        const val CRISP = """
            uniform float extra;
            vec3 crisp(vec3 c, vec3 a, vec3 b, vec3 d, vec3 e) { return clamp(c + extra * (c - (a + b + d + e) * .25), 0., 1.); }"""
        val SHARP = HEAD + cubic("film4", "return clamp(sum, 0., 1.);", "picture") + CRISP + """
            in vec2 at; out vec4 color;
            void main() {
                vec3 c = film4(at).rgb;
                if (extra > 0.) { vec2 s = 1.2 / vec2(textureSize(picture, 0)); c = crisp(c, texture(picture, at + s).rgb, texture(picture, at - s).rgb, texture(picture, at + vec2(s.x, -s.y)).rgb, texture(picture, at - vec2(s.x, -s.y)).rgb); }
                color = vec4(c, 1.);
            }"""
        /** See blend(). The fourth value of a pixel says how truly it was seen: 1 filmed, 0 made up. */
        val FILL = HEAD + "uniform highp sampler2D canvas; uniform mat4 film; uniform float under;\n" + cubic("film4", "return clamp(sum, 0., 1.);", "picture") +
            cubic("canvas4", """ivec2 i = ivec2(c - .5), top = ivec2(size) - 1;   // the same picture is read again and again: no overshooting
                vec4 k = texelFetch(canvas, clamp(i, ivec2(0), top), 0), l = texelFetch(canvas, clamp(i + ivec2(1, 0), ivec2(0), top), 0), m = texelFetch(canvas, clamp(i + ivec2(0, 1), ivec2(0), top), 0), n = texelFetch(canvas, clamp(i + 1, ivec2(0), top), 0);
                return clamp(sum, min(min(k, l), min(m, n)), max(max(k, l), max(m, n)));""", "canvas") + """
            in vec2 spot; in vec2 old; out vec4 color;
            vec2 there(vec2 p) { return (film * vec4(p.x, 1. - p.y, 0., 1.)).xy; }
            void main() {
                vec2 size = vec2(textureSize(canvas, 0)), d = min(spot, 1. - spot) * size / min(size.x, size.y);
                float seen = smoothstep(.006, .026, min(d.x, d.y));   // the outermost pixels of many films are dark
                vec3 now = film4(there(clamp(spot, 0., 1.))).rgb;
                vec3 made = now;
                if (seen < 1.) {
                    vec2 mirror = 1. - abs(1. - abs(clamp(spot, -.9, 1.9)));
                    made = vec3(0.);
                    for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) made += texture(picture, there(clamp(mirror + vec2(x, y) * .006, .008, .992))).rgb;
                    made /= 25.;
                }
                vec4 was = canvas4(old);
                was.a *= .99 * step(0., min(min(old.x, old.y), min(1. - old.x, 1. - old.y)));
                vec3 c = under > .5 ? mix(mix(made, now, seen), was.rgb, was.a) : mix(mix(made, was.rgb, was.a), now, seen);
                color = vec4(c, max(seen, was.a));
            }"""
        const val SHOW = "#version 300 es\nprecision highp float; uniform highp sampler2D canvas; out vec4 color;" + CRISP + """
            void main() {
                vec2 s = 1. / vec2(textureSize(canvas, 0)), at = gl_FragCoord.xy * s; vec3 c = texture(canvas, at).rgb;
                if (extra > 0.) { s *= 1.2; c = crisp(c, texture(canvas, at + s).rgb, texture(canvas, at - s).rgb, texture(canvas, at + vec2(s.x, -s.y)).rgb, texture(canvas, at - vec2(s.x, -s.y)).rgb); }
                color = vec4(c, 1.);
            }"""
        const val PLAIN = HEAD + "in vec2 at; out vec4 color; void main() { color = vec4(texture(picture, at).rgb, 1.); }"
    }
}
