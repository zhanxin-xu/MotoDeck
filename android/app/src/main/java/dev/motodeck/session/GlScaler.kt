// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.view.Surface
import dev.motodeck.cluster.vehicle.ScreenInsets
import dev.motodeck.launch.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 把虚拟屏整屏缩放到输出尺寸：守护进程把虚拟屏画进 [inputSurface]（逻辑尺寸，例如 3110×1710），
 * 这里用 GPU 画进输出 Surface（仪表尺寸，例如 640×352），后面的取帧、预览、编码都按小尺寸走，CPU 开销与原来相同。
 *
 * 用户收过边（[insets]）时只画进中间那块区域，四周是黑的；正在调整时另外盖上 [draft] 的黑边和四条橙线。
 *
 * 为什么要自己缩：2026-12-10 实测，虚拟屏尺寸与 Surface 尺寸不一致时系统不会缩放，一帧都不出。
 *
 * 只能在 [handler] 的线程上创建、调用和释放（GL 上下文绑定线程）。
 */
internal class GlScaler(handler: Handler, inWidth: Int, inHeight: Int) {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private lateinit var config: EGLConfig
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var output: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outWidth = 0
    private var outHeight = 0
    private var program = 0
    private var texture = 0
    private var aPosition = 0
    private var aUv = 0
    private var uMatrix = 0
    private val matrix = FloatArray(16)
    private val quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)); position(0) }
    private val surfaceTexture: SurfaceTexture
    /** 交给守护进程建屏用的 Surface；整个会话期间不变，调整尺寸只改 [setInputSize]。 */
    val inputSurface: Surface
    @Volatile private var released = false
    private var drawFailed = false
    /** 已生效的显示区域：和虚拟屏现在的尺寸对应，画面画在这里面。 */
    var insets = ScreenInsets.NONE
    /** 正在拖的四条线；null 表示不在调整。画面位置不动，只在上面盖黑边和橙线，松手后才换 [insets]。 */
    var draft: ScreenInsets? = null
    /** 还没有画面时也画过橙线：撤线时要再画一次黑屏，否则线会留在仪表上。 */
    private var drewDraft = false

    init {
        try {
            setupEgl()
            makeCurrent(pbuffer)
            setupProgram()
            surfaceTexture = SurfaceTexture(texture).apply {
                setDefaultBufferSize(inWidth, inHeight)
                setOnFrameAvailableListener({
                    // 出错只记一次日志，不让出帧线程崩溃（App 崩了虚拟屏和仪表都会断）
                    runCatching { draw() }.onFailure { if (!drawFailed) { drawFailed = true; AppLog.e("虚拟屏画面缩放失败", it) } }
                }, handler)
            }
            inputSurface = Surface(surfaceTexture)
        } catch (e: RuntimeException) {
            releaseEgl()
            throw e
        }
    }

    /** 虚拟屏改尺寸前调用：让系统按新尺寸分配缓冲区。 */
    fun setInputSize(width: Int, height: Int) = surfaceTexture.setDefaultBufferSize(width, height)

    /** 换输出 Surface（输出尺寸变化时）；传 null 时只消费帧、不出画面。 */
    fun setOutput(surface: Surface?, width: Int, height: Int) {
        if (output != EGL14.EGL_NO_SURFACE) {
            makeCurrent(pbuffer)
            EGL14.eglDestroySurface(display, output)
            output = EGL14.EGL_NO_SURFACE
        }
        if (surface == null) return
        output = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        require(output != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface")
        // 输出 ImageReader 也由本线程取帧：交换缓冲区不能等它空出缓冲，否则出帧线程可能自己卡住自己
        makeCurrent(output)
        EGL14.eglSwapInterval(display, 0)
        outWidth = width
        outHeight = height
    }

    /** 不等新帧、把最近一帧再画一次（画面冻结结束时用，否则画面静止时仪表会一直停在提示上）。 */
    fun redraw() {
        if (released || output == EGL14.EGL_NO_SURFACE || (!hasFrame && draft == null && !drewDraft)) return
        runCatching { draw(update = false) }.onFailure { AppLog.e("虚拟屏画面重画失败", it) }
    }

    private var hasFrame = false

    private fun draw(update: Boolean = true) {
        if (released) return
        if (output == EGL14.EGL_NO_SURFACE) {
            makeCurrent(pbuffer)
            if (update) surfaceTexture.updateTexImage()
            return
        }
        makeCurrent(output)
        if (update) {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(matrix)
            hasFrame = true
        }
        // 每帧都先整屏涂黑：输出缓冲区轮流用，不涂的话四周会留着之前的画面
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (hasFrame) drawFrame()
        draft?.let(::drawDraft)
        drewDraft = draft != null
        EGL14.eglSwapBuffers(display, output)
    }

    private fun drawFrame() {
        val area = insets.area(outWidth, outHeight)
        // OpenGL 的原点在左下角
        GLES20.glViewport(area.left, outHeight - area.bottom, area.width, area.height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniformMatrix4fv(uMatrix, 1, false, matrix, 0)
        quad.position(0)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPosition)
        quad.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** 橙线画在区域里侧、紧贴边缘：仪表上看得到完整的线，就说明里面的画面没被挡住。 */
    private fun drawDraft(insets: ScreenInsets) {
        val a = insets.area(outWidth, outHeight)
        val line = maxOf(minOf(outWidth, outHeight) / 120, 3)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        fill(0, 0, outWidth, a.top)
        fill(0, a.bottom, outWidth, outHeight)
        fill(0, 0, a.left, outHeight)
        fill(a.right, 0, outWidth, outHeight)
        GLES20.glClearColor(1f, 0x7A / 255f, 0x1A / 255f, 1f)
        fill(a.left, a.top, a.right, a.top + line)
        fill(a.left, a.bottom - line, a.right, a.bottom)
        fill(a.left, a.top, a.left + line, a.bottom)
        fill(a.right - line, a.top, a.right, a.bottom)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    }

    /** 用当前的清屏颜色填一个矩形（原点在左上角）。 */
    private fun fill(left: Int, top: Int, right: Int, bottom: Int) {
        if (right <= left || bottom <= top) return
        GLES20.glScissor(left, outHeight - bottom, right - left, bottom - top)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    fun release() {
        if (released) return
        released = true
        surfaceTexture.setOnFrameAvailableListener(null)
        inputSurface.release()
        surfaceTexture.release()
        releaseEgl()
    }

    private fun setupEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        require(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, version, 0, version, 1), "eglInitialize")
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        require(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0, "eglChooseConfig")
        config = configs[0]!!
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        require(context != EGL14.EGL_NO_CONTEXT, "eglCreateContext")
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        require(pbuffer != EGL14.EGL_NO_SURFACE, "eglCreatePbufferSurface")
    }

    private fun setupProgram() {
        val vertex = "uniform mat4 uMatrix;attribute vec2 aPosition;attribute vec2 aUv;varying vec2 vUv;" +
            "void main(){gl_Position=vec4(aPosition,0.0,1.0);vUv=(uMatrix*vec4(aUv,0.0,1.0)).xy;}"
        val fragment = "#extension GL_OES_EGL_image_external : require\nprecision mediump float;" +
            "uniform samplerExternalOES uTexture;varying vec2 vUv;void main(){gl_FragColor=texture2D(uTexture,vUv);}"
        val vs = shader(GLES20.GL_VERTEX_SHADER, vertex)
        val fs = shader(GLES20.GL_FRAGMENT_SHADER, fragment)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        require(linked[0] != 0, "GL link: " + GLES20.glGetProgramInfoLog(program))
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aUv = GLES20.glGetAttribLocation(program, "aUv")
        uMatrix = GLES20.glGetUniformLocation(program, "uMatrix")
        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        texture = names[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val error = GLES20.glGetError()
        require(error == GLES20.GL_NO_ERROR, "GL setup 0x" + Integer.toHexString(error))
    }

    private fun shader(kind: Int, source: String): Int {
        val s = GLES20.glCreateShader(kind)
        GLES20.glShaderSource(s, source)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw IllegalStateException("GL shader: $log")
        }
        return s
    }

    private fun makeCurrent(surface: EGLSurface) =
        require(EGL14.eglMakeCurrent(display, surface, surface, context), "eglMakeCurrent")

    private fun releaseEgl() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        if (context != EGL14.EGL_NO_CONTEXT && pbuffer != EGL14.EGL_NO_SURFACE &&
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        ) {
            if (texture != 0) GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            if (program != 0) GLES20.glDeleteProgram(program)
        }
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (output != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, output)
        if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
        output = EGL14.EGL_NO_SURFACE; pbuffer = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT; display = EGL14.EGL_NO_DISPLAY
        texture = 0; program = 0
    }

    private fun require(ok: Boolean, what: String) {
        if (!ok) throw IllegalStateException("$what failed (EGL 0x${Integer.toHexString(EGL14.eglGetError())})")
    }
}
