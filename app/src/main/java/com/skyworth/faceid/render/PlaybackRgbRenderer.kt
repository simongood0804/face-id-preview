package com.skyworth.faceid.render

import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.Log
import com.skyworth.faceid.recording.FramePool
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * 回放帧渲染器：把 [FramePool] 中已解压的 **RGB888** 原始帧直接上传为纹理上屏。
 *
 * 为什么不复用 `EvsGL20CameraRenderer`：
 * - 它只接受 `EvsBufferDesc` 包装的 `HardwareBuffer`；
 * - Java 侧无法把 CPU 像素写进 `HardwareBuffer`——`Bitmap.wrapHardwareBuffer()`
 *   得到的是 **HARDWARE（不可变）** bitmap，`setPixels()` 会抛
 *   `IllegalStateException`，因此回放链路改为直接 RGB 纹理上传，零 EVS 依赖。
 *
 * 线程约束：`onSurfaceCreated/onSurfaceChanged/onDrawFrame` 在 GL 线程；
 * [setSource] / [clearSource] 在主线程调用（字段均为 @Volatile）。
 */
class PlaybackRgbRenderer : GLSurfaceView.Renderer {

    /** 当前回放数据源；null 表示无会话（只清屏）。 */
    @Volatile private var mPool: FramePool? = null

    @Volatile private var mWidth = 0
    @Volatile private var mHeight = 0

    /** 已上传的帧号与对应池（避免同一帧重复上传；换会话时重置）。 */
    private var mUploadedIndex = -1
    private var mUploadedPool: FramePool? = null

    private var mProgram = 0
    private var mTexId = 0
    private var mPosLoc = 0
    private var mTexCoordLoc = 0
    private var mSamplerLoc = 0

    /** 纹理上传用的复用缓冲（仅 GL 线程访问）。 */
    private var mPixelBuffer: ByteBuffer? = null
    private var mPixelBufferSize = 0

    /** 当前 Surface 尺寸（GL 线程），用于按录制分辨率等比 letterbox。 */
    private var mSurfaceWidth = 0
    private var mSurfaceHeight = 0

    /** 全屏四边形顶点（TRIANGLE_STRIP）。 */
    private val mVertexBuffer: FloatBuffer = floatBufferOf(
        -1f, -1f,
        1f, -1f,
        -1f, 1f,
        1f, 1f
    )

    /**
     * 纹理坐标：图像第 0 行（v=0）对应屏幕顶部。
     *
     * 相机/录像的 RGB888 行序为**从上到下**（native 读取时未翻转），
     * 因此这里把屏幕顶部映射到 v=0，保证画面正立。
     */
    private val mTexCoordBuffer: FloatBuffer = floatBufferOf(
        0f, 1f,
        1f, 1f,
        0f, 0f,
        1f, 0f
    )

    /** 设置回放数据源（打开录像会话时调用）。 */
    fun setSource(pool: FramePool, width: Int, height: Int) {
        mUploadedIndex = -1
        mUploadedPool = null
        mWidth = width
        mHeight = height
        mPool = pool
    }

    /** 清除数据源（关闭录像会话时调用，之后只清屏）。 */
    fun clearSource() {
        mPool = null
        mUploadedIndex = -1
        mUploadedPool = null
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        mProgram = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        mPosLoc = GLES20.glGetAttribLocation(mProgram, "aPos")
        mTexCoordLoc = GLES20.glGetAttribLocation(mProgram, "aTex")
        mSamplerLoc = GLES20.glGetUniformLocation(mProgram, "uTex")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        mTexId = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTexId)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )

        // 上下文重建后旧纹理内容失效，强制下一帧重新上传
        mUploadedIndex = -1
        mUploadedPool = null
        Log.i(TAG, "onSurfaceCreated: program=$mProgram tex=$mTexId")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        mSurfaceWidth = width
        mSurfaceHeight = height
        GLES20.glViewport(0, 0, width, height)
        Log.i(TAG, "onSurfaceChanged: ${width}x$height")
    }

    override fun onDrawFrame(gl: GL10?) {
        // 整屏清黑（glClear 不受 viewport 限制），letterbox 的黑边由此而来
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (mProgram == 0) return

        val pool = mPool
        val width = mWidth
        val height = mHeight
        if (pool == null || width <= 0 || height <= 0) return

        val index = pool.requestIndex
        if (index != mUploadedIndex || pool !== mUploadedPool) {
            if (uploadFrame(pool, index, width, height)) {
                mUploadedIndex = index
                mUploadedPool = pool
            }
        }

        // 尚未上传过任何帧：保持黑屏
        if (mUploadedIndex < 0) return

        // 按录制分辨率等比缩放并居中，避免 Surface 尺寸与录制尺寸不一致导致拉伸变形
        applyLetterboxViewport(width, height)

        GLES20.glUseProgram(mProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTexId)
        GLES20.glUniform1i(mSamplerLoc, 0)

        GLES20.glEnableVertexAttribArray(mPosLoc)
        GLES20.glVertexAttribPointer(
            mPosLoc, 2, GLES20.GL_FLOAT, false, 0, mVertexBuffer
        )
        GLES20.glEnableVertexAttribArray(mTexCoordLoc)
        GLES20.glVertexAttribPointer(
            mTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, mTexCoordBuffer
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(mPosLoc)
        GLES20.glDisableVertexAttribArray(mTexCoordLoc)
    }

    /** 上传一帧 RGB888 到纹理（GL 线程）；帧未就绪返回 false。 */
    private fun uploadFrame(pool: FramePool, index: Int, width: Int, height: Int): Boolean {
        val size = width * height * 3
        if (size <= 0) return false

        val buf: ByteBuffer = if (mPixelBuffer == null || mPixelBufferSize != size) {
            ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also {
                mPixelBuffer = it
                mPixelBufferSize = size
            }
        } else {
            mPixelBuffer!!
        }
        // 在池锁内直接拷入目标缓冲，避免生产者复用同一槽造成读写竞争
        if (!pool.pollInto(index, buf, size)) return false

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTexId)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0,
            GLES20.GL_RGB, width, height, 0,
            GLES20.GL_RGB, GLES20.GL_UNSIGNED_BYTE, buf
        )
        return true
    }

    /**
     * 按录制帧宽高比设置视口：Surface 与录制分辨率比例不一致时，居中显示并留黑边，
     * 避免整屏拉伸变形。
     */
    private fun applyLetterboxViewport(frameW: Int, frameH: Int) {
        val sw = mSurfaceWidth
        val sh = mSurfaceHeight
        if (sw <= 0 || sh <= 0) return

        val frameAspect = frameW.toFloat() / frameH.toFloat()
        val surfaceAspect = sw.toFloat() / sh.toFloat()
        var vw = sw
        var vh = sh
        if (frameAspect > surfaceAspect) {
            vh = (sw / frameAspect).toInt()
        } else {
            vw = (sh * frameAspect).toInt()
        }
        vw = vw.coerceAtLeast(1)
        vh = vh.coerceAtLeast(1)
        GLES20.glViewport((sw - vw) / 2, (sh - vh) / 2, vw, vh)
    }

    private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (vs == 0 || fs == 0) return 0
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "link program failed: ${GLES20.glGetProgramInfoLog(program)}")
            GLES20.glDeleteProgram(program)
            return 0
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "compile shader failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun floatBufferOf(vararg values: Float): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }

    private companion object {
        const val TAG = "PlaybackRgbRenderer"

        const val VERTEX_SHADER = """
            attribute vec4 aPos;
            attribute vec2 aTex;
            varying vec2 vTex;
            void main() {
                gl_Position = aPos;
                vTex = aTex;
            }
        """

        const val FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTex;
            uniform sampler2D uTex;
            void main() {
                gl_FragColor = texture2D(uTex, vTex);
            }
        """
    }
}
