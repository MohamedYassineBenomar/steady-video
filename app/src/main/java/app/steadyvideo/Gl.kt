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
            if (ok[0] != 0) return p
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
    private val places: FloatBuffer by lazy {
        floats((N + 1) * (N + 1) * 2).apply { for (r in 0..N) for (c in 0..N) { put(2f * c / N - 1); put(1 - 2f * r / N) }; position(0) }
    }
    private val corners: ShortBuffer by lazy {
        ByteBuffer.allocateDirect(N * N * 12).order(ByteOrder.nativeOrder()).asShortBuffer().apply {
            for (r in 0 until N) for (c in 0 until N) { val a = r * (N + 1) + c; val b = a + N + 1; for (i in intArrayOf(a, b, a + 1, a + 1, b, b + 1)) put(i.toShort()) }
            position(0)
        }
    }

    /** Draws the current picture bent by [mesh] and hands it to the encoder. */
    fun draw(matrix: FloatArray, mesh: FloatBuffer, w: Int, h: Int, micros: Long) {
        glViewport(0, 0, w, h)
        glUseProgram(sharp)
        glUniformMatrix4fv(glGetUniformLocation(sharp, "film"), 1, false, matrix, 0)
        val place = glGetAttribLocation(sharp, "place"); val from = glGetAttribLocation(sharp, "from")
        glEnableVertexAttribArray(place); glEnableVertexAttribArray(from)
        glVertexAttribPointer(place, 2, GL_FLOAT, false, 0, places); glVertexAttribPointer(from, 2, GL_FLOAT, false, 0, mesh)
        glDrawElements(GL_TRIANGLES, N * N * 6, GL_UNSIGNED_SHORT, corners)
        glGetError().let { check(it == GL_NO_ERROR) { "GL error $it" } }
        EGLExt.eglPresentationTimeANDROID(display, surface, micros * 1000)
        check(EGL14.eglSwapBuffers(display, surface)) { "the encoder took no picture: ${EGL14.eglGetError()}" }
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
            in vec2 place; in vec2 from; uniform mat4 film; out vec2 at;
            void main() { gl_Position = vec4(place, 0., 1.); at = (film * vec4(from.x, 1. - from.y, 0., 1.)).xy; }"""
        /** Catmull-Rom over 4x4 pixels in nine reads: enlarging a little does not blur. */
        const val SHARP = HEAD + """
            in vec2 at; out vec4 color;
            void main() {
                vec2 size = vec2(textureSize(picture, 0)), p = at * size, c = floor(p - .5) + .5, f = p - c;
                vec2 w0 = f * (-.5 + f * (1. - .5 * f)), w1 = 1. + f * f * (-2.5 + 1.5 * f), w2 = f * (.5 + f * (2. - 1.5 * f)), w3 = f * f * (-.5 + .5 * f);
                vec2 w = w1 + w2, a = (c - 1.) / size, b = (c + w2 / w) / size, d = (c + 2.) / size;
                vec3 sum = (texture(picture, vec2(a.x, a.y)).rgb * w0.x + texture(picture, vec2(b.x, a.y)).rgb * w.x + texture(picture, vec2(d.x, a.y)).rgb * w3.x) * w0.y
                    + (texture(picture, vec2(a.x, b.y)).rgb * w0.x + texture(picture, vec2(b.x, b.y)).rgb * w.x + texture(picture, vec2(d.x, b.y)).rgb * w3.x) * w.y
                    + (texture(picture, vec2(a.x, d.y)).rgb * w0.x + texture(picture, vec2(b.x, d.y)).rgb * w.x + texture(picture, vec2(d.x, d.y)).rgb * w3.x) * w3.y;
                color = vec4(clamp(sum, 0., 1.), 1.);
            }"""
        const val PLAIN = HEAD + "in vec2 at; out vec4 color; void main() { color = vec4(texture(picture, at).rgb, 1.); }"
    }
}
