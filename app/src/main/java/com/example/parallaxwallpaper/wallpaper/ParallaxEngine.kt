package com.example.parallaxwallpaper.wallpaper

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.util.Log
import android.view.Surface
import com.example.parallaxwallpaper.data.Framing
import com.example.parallaxwallpaper.depth.Scene
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Manages the EGL context and OpenGL ES 2.0 rendering pipeline for the
 * parallax wallpaper effect.
 *
 */
class ParallaxEngine {

    // ── EGL handles ────────────────────────────────────────────────────────
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    // ── GL objects ─────────────────────────────────────────────────────────
    private var program = 0
    private var quadVbo = 0
    private val textures = IntArray(4)  // photo, subject, background, depth

    // ── Uniform locations ──────────────────────────────────────────────────
    private var uOffset = 0
    private var uUvScale = 0
    private var uCenter = 0
    private var uLayered = 0
    private var imageAspect = 1f
    private var layered = false

    // ── State ──────────────────────────────────────────────────────────────
    private var surfaceWidth = 1
    private var surfaceHeight = 1
    var parallaxStrength: Float = 0.04f   // tuneable
    var framing = Framing()

    companion object {
        private const val TAG = "ParallaxEngine"

        // Full-screen quad: position (x,y) + uv (u,v) interleaved
        private val QUAD_VERTICES = floatArrayOf(
            // x      y     u     v
            -1f,  -1f,  0f,   1f,
             1f,  -1f,  1f,   1f,
            -1f,   1f,  0f,   0f,
             1f,   1f,  1f,   0f,
        )

        private val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord   = aTexCoord;
            }
        """.trimIndent()

        /**
         * Draws the background layer, then the subject cutout on top. Each layer
         * slides by its own smooth depth, so the outline never tears.
         */
        private val FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uPhoto;
            uniform sampler2D uSubject;
            uniform sampler2D uBackground;
            uniform sampler2D uDepth;
            uniform vec2  uOffset;
            uniform vec2  uUvScale;
            uniform vec2  uCenter;
            uniform float uLayered;
            varying vec2  vTexCoord;

            // Bias picks the sharper mipmap; the default blends in a half-size copy.
            vec3 photo(vec2 p) { return texture2D(uPhoto, p, -0.6).rgb; }

            vec2 mirrorUv(vec2 p) { return 1.0 - abs(mod(p, 2.0) - 1.0); }

            float depthAt(vec2 p, vec4 pick) { return dot(texture2D(uDepth, mirrorUv(p)), pick); }

            vec2 slide(vec2 uv, vec4 pick) {
                vec2 p = uv;
                for (int i = 0; i < 4; i++) p = uv + uOffset * (depthAt(p, pick) - 0.5);
                return mirrorUv(p);
            }

            void main() {
                vec2 uv = (vTexCoord - 0.5) * uUvScale + uCenter;
                if (uLayered < 0.5) { gl_FragColor = vec4(photo(uv), 1.0); return; }

                const float HI = 65280.0 / 65535.0;
                const float LO = 255.0 / 65535.0;
                vec2 b = slide(uv, vec4(0.0, 0.0, HI, LO));
                vec4 back = texture2D(uBackground, b);
                vec3 backCol = mix(back.rgb, photo(b), smoothstep(0.6, 1.0, back.a));

                vec2 f = slide(uv, vec4(HI, LO, 0.0, 0.0));
                vec4 subj = texture2D(uSubject, f);
                vec3 subjCol = mix(subj.rgb, photo(f), smoothstep(0.75, 0.97, subj.a));

                gl_FragColor = vec4(mix(backCol, subjCol, subj.a), 1.0);
            }
        """.trimIndent()
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────

    /** Must be called from the render thread. */
    fun init(surface: Surface, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height

        setupEgl(surface)
        setupShaders()
        setupQuad()
        setupTextures()
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        GLES20.glViewport(0, 0, width, height)
    }

    fun release() {
        if (program != 0) GLES20.glDeleteProgram(program)
        if (quadVbo != 0) GLES20.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
        GLES20.glDeleteTextures(textures.size, textures, 0)

        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(eglDisplay, eglSurface)
        EGL14.eglDestroyContext(eglDisplay, eglContext)
        EGL14.eglTerminate(eglDisplay)

        program = 0; quadVbo = 0; layered = false
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    // ── Texture uploads ────────────────────────────────────────────────────

    /** Upload source wallpaper image. Safe to call from the render thread. */
    fun uploadImage(bitmap: Bitmap) {
        layered = false
        imageAspect = bitmap.width.toFloat() / bitmap.height
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
        android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
    }

    fun uploadScene(scene: Scene) {
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        listOf(scene.fg, scene.bg, scene.depth).forEachIndexed { i, bytes ->
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i + 1])
            // No mipmaps: averaging would mix cutout colours with the hidden fill.
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, scene.w, scene.h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
                ByteBuffer.allocateDirect(bytes.size).put(bytes).apply { rewind() }
            )
        }
        layered = true
    }

    // ── Render ─────────────────────────────────────────────────────────────

    /**
     * Draw one frame. [tiltX] and [tiltY] are normalized gyro offsets in [-1, 1].
     * Must be called from the render thread.
     */
    fun draw(tiltX: Float, tiltY: Float) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        textures.forEachIndexed { i, tex ->
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)

        // gyro pitch (tiltX) moves vertically, roll (tiltY) moves horizontally
        GLES20.glUniform2f(uOffset, -tiltY * parallaxStrength, -tiltX * parallaxStrength)
        GLES20.glUniform1f(uLayered, if (layered) 1f else 0f)
        val screen = surfaceWidth.toFloat() / surfaceHeight
        val view = framing.clamped(imageAspect, screen)
        val (spanX, spanY) = view.span(imageAspect, screen)
        GLES20.glUniform2f(uUvScale, spanX, spanY)
        GLES20.glUniform2f(uCenter, view.x, view.y)

        // Quad
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadVbo)
        val stride = 4 * 4  // 4 floats × 4 bytes
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val uvLoc  = GLES20.glGetAttribLocation(program, "aTexCoord")
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glEnableVertexAttribArray(uvLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, stride, 0)
        GLES20.glVertexAttribPointer(uvLoc,  2, GLES20.GL_FLOAT, false, stride, 2 * 4)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(uvLoc)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)

        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    // ── Private helpers ────────────────────────────────────────────────────

    private fun setupEgl(surface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        EGL14.eglInitialize(eglDisplay, null, 0, null, 0)

        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x40 /* ES3: allows mipmaps on any image size */,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 0,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(
            eglDisplay, configs[0]!!, EGL14.EGL_NO_CONTEXT, contextAttribs, 0
        )
        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, configs[0]!!, surface, intArrayOf(EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
    }

    private fun setupShaders() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)

        uOffset = GLES20.glGetUniformLocation(program, "uOffset")
        uUvScale = GLES20.glGetUniformLocation(program, "uUvScale")
        uCenter = GLES20.glGetUniformLocation(program, "uCenter")
        uLayered = GLES20.glGetUniformLocation(program, "uLayered")
        GLES20.glUseProgram(program)
        listOf("uPhoto", "uSubject", "uBackground", "uDepth").forEachIndexed { i, name ->
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, name), i)
        }
    }

    private fun setupQuad() {
        val buf: FloatBuffer = ByteBuffer.allocateDirect(QUAD_VERTICES.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(QUAD_VERTICES); rewind()
            }
        val ids = IntArray(1)
        GLES20.glGenBuffers(1, ids, 0)
        quadVbo = ids[0]
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadVbo)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, QUAD_VERTICES.size * 4, buf, GLES20.GL_STATIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    }

    private fun setupTextures() {
        GLES20.glGenTextures(textures.size, textures, 0)
        for (tex in textures) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == GLES20.GL_FALSE) {
            Log.e(TAG, "Shader compile error: ${GLES20.glGetShaderInfoLog(shader)}")
        }
        return shader
    }
}
