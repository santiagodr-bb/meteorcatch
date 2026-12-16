package com.brad.meteorcatch

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Free version: sits between the camera and the video encoder. The camera draws into [inputSurface];
 * each frame is copied to the encoder with the FlashCatch mark on top, keeping the camera's
 * timestamps so clips line up exactly as before. Pro skips this and feeds the encoder directly.
 *
 * [rotation] is the clip's orientation hint, so the mark lands bottom-right when the clip plays.
 */
class VideoWatermark(
    private val encoderSurface: Surface,
    private val width: Int,
    private val height: Int,
    private val rotation: Int
) {
    private val thread = HandlerThread("watermark").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var camTex = 0
    private var markTex = 0
    private var camProgram = 0
    private var markProgram = 0
    private var texture: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private lateinit var fullQuad: FloatBuffer
    private lateinit var markQuad: FloatBuffer
    @Volatile private var released = false
    /** Frames passed to the encoder, and frames that failed, for the session report. */
    @Volatile var framesDrawn = 0L
        private set
    @Volatile var frameErrors = 0L
        private set

    /** Give this to the camera in place of the encoder's surface. */
    lateinit var inputSurface: Surface
        private set

    init {
        val done = CountDownLatch(1)
        var error: Throwable? = null
        handler.post {
            try { setup() } catch (t: Throwable) { error = t }
            done.countDown()
        }
        val finished = done.await(3, TimeUnit.SECONDS)
        val err = error
        if (!finished || err != null || !::inputSurface.isInitialized) {
            release()
            throw IllegalStateException("Video watermark unavailable: ${err?.message ?: "timed out"}", err)
        }
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) { "no EGL config" }
        val config = configs[0]!!
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglSurface = EGL14.eglCreateWindowSurface(display, config, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed" }

        camProgram = program(VERTEX, FRAGMENT_CAMERA)
        markProgram = program(VERTEX, FRAGMENT_MARK)

        val ids = IntArray(2)
        GLES20.glGenTextures(2, ids, 0)
        camTex = ids[0]
        markTex = ids[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        params(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)

        // The mark, sized for the clip as it will be shown (after rotation).
        val turned = rotation == 90 || rotation == 270
        val showW = if (turned) height else width
        val showH = if (turned) width else height
        val mark = Watermark.bitmap(Watermark.widthFor(showW))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, markTex)
        params(GLES20.GL_TEXTURE_2D)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, mark, 0)
        val mw = mark.width.toFloat()
        val mh = mark.height.toFloat()
        mark.recycle()

        // Corners in "as shown" screen coordinates (-1..1, y up), then turned into the
        // camera buffer's coordinates by undoing the playback rotation.
        val m = showH * Watermark.MARGIN_FRAC
        val x1 = 1f - 2f * m / showW
        val x0 = x1 - 2f * mw / showW
        val y0 = -1f + 2f * m / showH
        val y1 = y0 + 2f * mh / showH
        fun unturn(x: Float, y: Float): Pair<Float, Float> = when (rotation) {
            90 -> Pair(-y, x)
            180 -> Pair(-x, -y)
            270 -> Pair(y, -x)
            else -> Pair(x, y)
        }
        // Vertex: x, y, u, v. Bitmap row 0 is the top of the mark, so v = 0 at the top edge.
        val corners = listOf(
            Triple(x0, y0, floatArrayOf(0f, 1f)),
            Triple(x1, y0, floatArrayOf(1f, 1f)),
            Triple(x0, y1, floatArrayOf(0f, 0f)),
            Triple(x1, y1, floatArrayOf(1f, 0f))
        )
        val mq = FloatArray(16)
        corners.forEachIndexed { i, (x, y, uv) ->
            val (bx, by) = unturn(x, y)
            mq[i * 4] = bx; mq[i * 4 + 1] = by; mq[i * 4 + 2] = uv[0]; mq[i * 4 + 3] = uv[1]
        }
        markQuad = floats(mq)
        fullQuad = floats(floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        ))

        val st = SurfaceTexture(camTex)
        st.setDefaultBufferSize(width, height)
        st.setOnFrameAvailableListener({ drawFrame() }, handler)
        texture = st
        inputSurface = Surface(st)
    }

    private fun drawFrame() {
        if (released) return
        val st = texture ?: return
        try {
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
            GLES20.glViewport(0, 0, width, height)

            GLES20.glDisable(GLES20.GL_BLEND)
            draw(camProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex, fullQuad, texMatrix)

            GLES20.glEnable(GLES20.GL_BLEND)
            // The mark is premultiplied (that is how Android uploads bitmaps).
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            draw(markProgram, GLES20.GL_TEXTURE_2D, markTex, markQuad, identity)
            GLES20.glDisable(GLES20.GL_BLEND)

            EGLExt.eglPresentationTimeANDROID(display, eglSurface, st.timestamp)
            if (EGL14.eglSwapBuffers(display, eglSurface)) framesDrawn++ else frameErrors++
        } catch (e: Exception) {
            frameErrors++
            Log.w(TAG, "frame failed", e)
        }
    }

    private fun draw(prog: Int, target: Int, tex: Int, quad: FloatBuffer, tm: FloatArray) {
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "sTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTex"), 1, false, tm, 0)
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val aUv = GLES20.glGetAttribLocation(prog, "aUv")
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    /** Call after the camera has stopped, before the encoder is released. */
    fun release() {
        released = true
        val done = CountDownLatch(1)
        handler.post {
            try {
                texture?.setOnFrameAvailableListener(null)
                if (::inputSurface.isInitialized) inputSurface.release()
                texture?.release()
                texture = null
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglReleaseThread()
                    EGL14.eglTerminate(display)
                }
            } catch (e: Exception) {
                Log.w(TAG, "release failed", e)
            }
            display = EGL14.EGL_NO_DISPLAY
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private fun params(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
        return s
    }

    private fun program(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private fun floats(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(a); position(0)
        }

    companion object {
        private const val TAG = "VideoWatermark"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX = """
            uniform mat4 uTex;
            attribute vec4 aPos;
            attribute vec4 aUv;
            varying vec2 vUv;
            void main() {
                gl_Position = aPos;
                vUv = (uTex * aUv).xy;
            }
        """

        private const val FRAGMENT_CAMERA = """#extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform samplerExternalOES sTex;
            void main() { gl_FragColor = texture2D(sTex, vUv); }
        """

        private const val FRAGMENT_MARK = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D sTex;
            void main() { gl_FragColor = texture2D(sTex, vUv); }
        """
    }
}
