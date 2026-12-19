package com.andblink.displayoffset.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.Log
import android.view.Surface
import com.andblink.displayoffset.input.InputCoordinateMapper
import com.andblink.displayoffset.state.OffsetStore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * OpenGL ES 2.0 renderer that receives frames directly from the Shizuku VirtualDisplay via a
 * zero-copy OES external [SurfaceTexture], shifts the quad by pixel-accurate (offsetX, offsetY)
 * coordinates, and renders onto pure black (transparent/off on micro-OLED display glasses).
 */
class OffsetGLRenderer(
    private val offsetStore: OffsetStore,
    private val fitToViewport: Boolean,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onRequestRender: () -> Unit
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    private var oesTextureId: Int = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var outputSurface: Surface? = null

    private var texProgram: Int = 0
    private var texPosHandle: Int = 0
    private var texCoordHandle: Int = 0
    private var texMatrixHandle: Int = 0
    private var texSamplerHandle: Int = 0

    private var guideProgram: Int = 0
    private var guidePosHandle: Int = 0
    private var guideColorHandle: Int = 0

    private val stMatrix = FloatArray(16)
    private val frameAvailable = AtomicBoolean(false)

    private var surfaceBufferWidth: Int = 0
    private var surfaceBufferHeight: Int = 0

    @Volatile
    var viewportWidth: Int = 1920
        private set

    @Volatile
    var viewportHeight: Int = 1080
        private set

    @Volatile
    var lastDisplayRect: InputCoordinateMapper.DisplayRect =
        InputCoordinateMapper.DisplayRect(0f, 0f, 1920f, 1080f, 1f)
        private set

    // 4 vertices (x, y) for triangle strip: BL, BR, TL, TR
    private val quadVertices: FloatBuffer = createFloatBuffer(8)
    private val texCoords: FloatBuffer = createFloatBuffer(8).apply {
        put(
            floatArrayOf(
                0f, 0f, // BL
                1f, 0f, // BR
                0f, 1f, // TL
                1f, 1f  // TR
            )
        )
        position(0)
    }

    // 4 vertices (x, y) for GL_LINE_LOOP border guide
    private val borderVertices: FloatBuffer = createFloatBuffer(8)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)

        texProgram = buildProgram(TEX_VERTEX_SHADER, TEX_FRAGMENT_SHADER)
        texPosHandle = GLES20.glGetAttribLocation(texProgram, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(texProgram, "aTexCoord")
        texMatrixHandle = GLES20.glGetUniformLocation(texProgram, "uTexMatrix")
        texSamplerHandle = GLES20.glGetUniformLocation(texProgram, "uTexture")

        guideProgram = buildProgram(GUIDE_VERTEX_SHADER, GUIDE_FRAGMENT_SHADER)
        guidePosHandle = GLES20.glGetAttribLocation(guideProgram, "aPosition")
        guideColorHandle = GLES20.glGetUniformLocation(guideProgram, "uColor")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )

        val state = offsetStore.current
        releaseSurfaceResources()
        val st = SurfaceTexture(oesTextureId).apply {
            setDefaultBufferSize(state.virtualWidth, state.virtualHeight)
            setOnFrameAvailableListener(this@OffsetGLRenderer)
        }
        surfaceBufferWidth = state.virtualWidth
        surfaceBufferHeight = state.virtualHeight
        val surface = Surface(st)
        surfaceTexture = st
        outputSurface = surface

        Log.i(TAG, "GL surface created, delivering VirtualDisplay Surface (${state.virtualWidth}x${state.virtualHeight})")
        onSurfaceReady(surface)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        Log.i(TAG, "Viewport changed: ${viewportWidth}x${viewportHeight}")
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture?) {
        frameAvailable.set(true)
        onRequestRender()
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        val state = offsetStore.current
        if (state.virtualWidth != surfaceBufferWidth || state.virtualHeight != surfaceBufferHeight) {
            st.setDefaultBufferSize(state.virtualWidth, state.virtualHeight)
            surfaceBufferWidth = state.virtualWidth
            surfaceBufferHeight = state.virtualHeight
            Log.i(TAG, "Updated SurfaceTexture buffer size to ${surfaceBufferWidth}x${surfaceBufferHeight}")
        }
        if (frameAvailable.compareAndSet(true, false)) {
            runCatching { st.updateTexImage() }
        }
        st.getTransformMatrix(stMatrix)

        // Pure black background — turns OLED pixels completely off on display glasses
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val rect = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            virtualWidth = state.virtualWidth,
            virtualHeight = state.virtualHeight,
            offsetX = state.offsetX,
            offsetY = state.offsetY,
            scale = state.scale,
            fitToViewport = fitToViewport
        )
        lastDisplayRect = rect

        // Convert screen pixel coordinates (top-left origin, Y down) to OpenGL NDC ([-1, 1], Y up)
        val ndcLeft = (rect.leftPx / viewportWidth) * 2f - 1f
        val ndcRight = (rect.rightPx / viewportWidth) * 2f - 1f
        val ndcTop = 1f - (rect.topPx / viewportHeight) * 2f
        val ndcBottom = 1f - (rect.bottomPx / viewportHeight) * 2f

        quadVertices.position(0)
        quadVertices.put(
            floatArrayOf(
                ndcLeft, ndcBottom,  // BL
                ndcRight, ndcBottom, // BR
                ndcLeft, ndcTop,     // TL
                ndcRight, ndcTop     // TR
            )
        )
        quadVertices.position(0)

        // 1. Draw shifted virtual desktop texture
        GLES20.glUseProgram(texProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(texSamplerHandle, 0)
        GLES20.glUniformMatrix4fv(texMatrixHandle, 1, false, stMatrix, 0)

        GLES20.glEnableVertexAttribArray(texPosHandle)
        GLES20.glVertexAttribPointer(texPosHandle, 2, GLES20.GL_FLOAT, false, 0, quadVertices)

        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoords)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(texPosHandle)
        GLES20.glDisableVertexAttribArray(texCoordHandle)

        // 2. Optional alignment border guide (cyan, amber when Offset-Lock is active)
        if (state.showGuides) {
            borderVertices.position(0)
            borderVertices.put(
                floatArrayOf(
                    ndcLeft, ndcBottom,
                    ndcRight, ndcBottom,
                    ndcRight, ndcTop,
                    ndcLeft, ndcTop
                )
            )
            borderVertices.position(0)

            GLES20.glUseProgram(guideProgram)
            GLES20.glLineWidth(3f)
            if (state.offsetLockMode) {
                GLES20.glUniform4f(guideColorHandle, 0.98f, 0.75f, 0.14f, 0.9f) // Amber
            } else {
                GLES20.glUniform4f(guideColorHandle, 0.22f, 0.74f, 0.97f, 0.65f) // Cyan
            }
            GLES20.glEnableVertexAttribArray(guidePosHandle)
            GLES20.glVertexAttribPointer(guidePosHandle, 2, GLES20.GL_FLOAT, false, 0, borderVertices)
            GLES20.glDrawArrays(GLES20.GL_LINE_LOOP, 0, 4)
            GLES20.glDisableVertexAttribArray(guidePosHandle)
        }
    }

    fun release() {
        releaseSurfaceResources()
        if (texProgram != 0) {
            GLES20.glDeleteProgram(texProgram)
            texProgram = 0
        }
        if (guideProgram != 0) {
            GLES20.glDeleteProgram(guideProgram)
            guideProgram = 0
        }
        if (oesTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            oesTextureId = 0
        }
    }

    private fun releaseSurfaceResources() {
        runCatching { outputSurface?.release() }
        outputSurface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        surfaceBufferWidth = 0
        surfaceBufferHeight = 0
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val info = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw IllegalStateException("GL program link error: $info")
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
        if (status[0] == 0) {
            val info = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("GL shader compile error: $info")
        }
        return shader
    }

    private fun createFloatBuffer(floatCount: Int): FloatBuffer =
        ByteBuffer.allocateDirect(floatCount * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

    companion object {
        private const val TAG = "OffsetGLRenderer"

        private const val TEX_VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val TEX_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        private const val GUIDE_VERTEX_SHADER = """
            attribute vec2 aPosition;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        private const val GUIDE_FRAGMENT_SHADER = """
            precision mediump float;
            uniform vec4 uColor;
            void main() {
                gl_FragColor = uColor;
            }
        """
    }
}

