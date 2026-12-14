package com.ocubea.camera

import android.annotation.SuppressLint
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Frame source for constrained high-speed capture.
 *
 * Camera2 accepts only PRIVATE surfaces in that mode and this device's PRIVATE
 * Images have no readable planes. The SurfaceTexture is rendered by one GLSL pass
 * that writes Y, U and V into RGB channels. One readPixels call returns all
 * three planes, so no per-pixel arithmetic runs on the CPU.
 */
@SuppressLint("NewApi")
class HighSpeedFrameReader(
    private val width: Int,
    private val height: Int,
    private val onFrame: (ImageProxy) -> Unit,
) : Thread("ocubea-highspeed-gl") {
    private val listenerThread = HandlerThread("ocubea-highspeed-frame").apply { start() }
    private val listenerHandler = Handler(listenerThread.looper)
    private val running = AtomicBoolean(true)
    private val frameReady = AtomicBoolean(false)
    private val lock = java.lang.Object()
    private val ready = CountDownLatch(1)
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var eglSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var framebuffer = 0
    private var externalTexture = 0
    private val targetTextures = IntArray(1)
    private val chromaW = (width + 1) / 2
    private val chromaH = (height + 1) / 2
    private val freeBuffers = ConcurrentLinkedQueue<PlaneBuffers>().apply {
        repeat(10) { add(PlaneBuffers(width, height)) }
    }
    private val transform = FloatArray(16)

    private class PlaneBuffers(width: Int, height: Int) {
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        val y = ByteBuffer.allocateDirect(width * height)
        val u = ByteBuffer.allocateDirect(cw * ch)
        val v = ByteBuffer.allocateDirect(cw * ch)
    }

    val outputSurface: Surface
        get() {
            ready.await()
            return surface ?: error("high-speed GL surface not ready")
        }

    override fun run() {
        try {
            initGl()
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            externalTexture = textures[0]
            GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, externalTexture)
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            val st = SurfaceTexture(externalTexture, false)
            st.setDefaultBufferSize(width, height)
            st.setOnFrameAvailableListener(
                { synchronized(lock) { frameReady.set(true); lock.notifyAll() } },
                listenerHandler,
            )
            surfaceTexture = st
            surface = Surface(st)
            program = createProgram()
            createTarget()
            ready.countDown()
            while (running.get()) {
                synchronized(lock) {
                    while (running.get() && !frameReady.get()) lock.wait()
                }
                if (!running.get()) break
                frameReady.set(false)
                st.updateTexImage()
                st.getTransformMatrix(transform)
                val timestamp = st.timestamp
                val buffers = freeBuffers.poll()
                if (buffers == null) {
                    continue
                }
                renderPlane(0, width, height, buffers.y)
                renderPlane(1, chromaW, chromaH, buffers.u)
                renderPlane(2, chromaW, chromaH, buffers.v)
                val proxy = YuvFrameImage(
                    width, height, timestamp, buffers.y, buffers.u, buffers.v,
                    onClose = { freeBuffers.offer(buffers) },
                )
                try {
                    onFrame(proxy)
                } catch (e: Exception) {
                    Log.w(TAG, "high-speed frame dropped", e)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "high-speed GL failed", e)
            ready.countDown()
        } finally {
            releaseGl()
        }
    }

    fun stopReader() {
        running.set(false)
        synchronized(lock) { lock.notifyAll() }
        try { join(2000) } catch (_: InterruptedException) {}
        listenerThread.quitSafely()
    }

    private fun initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(EGL14.eglInitialize(display, null, 0, null, 0)) { "eglInitialize failed" }
        val attrs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "eglChooseConfig failed"
        }
        context = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        eglSurface = EGL14.eglCreatePbufferSurface(
            display, configs[0],
            intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0,
        )
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed" }
    }

    private fun createProgram(): Int {
        val vertex = compile(
            GLES20.GL_VERTEX_SHADER,
            """attribute vec2 aPosition;
               attribute vec2 aTexCoord;
               uniform mat4 uTransform;
               varying vec2 vTexCoord;
               void main() {
                 gl_Position = vec4(aPosition, 0.0, 1.0);
                 vTexCoord = (uTransform * vec4(aTexCoord, 0.0, 1.0)).xy;
               }""",
        )
        val fragment = compile(
            GLES20.GL_FRAGMENT_SHADER,
            """#extension GL_OES_EGL_image_external : require
               precision mediump float;
               uniform samplerExternalOES uTexture;
               uniform int uMode;
               varying vec2 vTexCoord;
               void main() {
                 vec3 c = texture2D(uTexture, vTexCoord).rgb;
                 float y = dot(c, vec3(0.257, 0.504, 0.098)) + 0.0625;
                 float u = dot(c, vec3(-0.148, -0.291, 0.439)) + 0.5;
                 float v = dot(c, vec3(0.439, -0.368, -0.071)) + 0.5;
                 float selected = y;
                 if (uMode == 1) selected = u;
                 if (uMode == 2) selected = v;
                 gl_FragColor = vec4(selected, selected, selected, 1.0);
               }""",
        )
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vertex)
        GLES20.glAttachShader(p, fragment)
        GLES20.glLinkProgram(p)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "shader link failed: ${GLES20.glGetProgramInfoLog(p)}" }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        return p
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        check(compiled[0] != 0) { "shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }

    private fun createTarget() {
        GLES20.glGenTextures(1, targetTextures, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, targetTextures[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        val buffers = IntArray(1)
        GLES20.glGenFramebuffers(1, buffers, 0)
        framebuffer = buffers[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, targetTextures[0], 0,
        )
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
            "framebuffer incomplete"
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun renderPlane(mode: Int, planeW: Int, planeH: Int, out: ByteBuffer) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
        GLES20.glViewport(0, 0, planeW, planeH)
        GLES20.glUseProgram(program)
        val pos = GLES20.glGetAttribLocation(program, "aPosition")
        val tex = GLES20.glGetAttribLocation(program, "aTexCoord")
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTransform"), 1, false, transform, 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uMode"), mode)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, QUAD_POS)
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, QUAD_TEX)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, externalTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTexture"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        out.clear()
        GLES20.glReadPixels(
            0, 0, planeW, planeH, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, out,
        )
        out.limit(planeW * planeH)
        out.position(0)
    }

    private fun releaseGl() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT,
            )
            if (framebuffer != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
            GLES20.glDeleteTextures(1, targetTextures, 0)
            if (externalTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(externalTexture), 0)
            if (program != 0) GLES20.glDeleteProgram(program)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        surface?.release()
        surfaceTexture?.release()
        surface = null
        surfaceTexture = null
    }

    companion object {
        private const val TAG = "OcuBeaHighSpeedGL"
        private const val GL_TEXTURE_EXTERNAL_OES = 0x8D65
        private val QUAD_POS = ByteBuffer.allocateDirect(32)
            .putFloat(-1f).putFloat(-1f).putFloat(1f).putFloat(-1f)
            .putFloat(-1f).putFloat(1f).putFloat(1f).putFloat(1f)
            .also { it.flip() }.asFloatBuffer()
        private val QUAD_TEX = ByteBuffer.allocateDirect(32)
            .putFloat(0f).putFloat(0f).putFloat(1f).putFloat(0f)
            .putFloat(0f).putFloat(1f).putFloat(1f).putFloat(1f)
            .also { it.flip() }.asFloatBuffer()
    }
}
