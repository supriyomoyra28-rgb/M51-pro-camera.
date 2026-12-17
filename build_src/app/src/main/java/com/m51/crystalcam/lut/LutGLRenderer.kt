package com.m51.crystalcam.lut

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Size
import com.m51.crystalcam.camera.ColorEngineMode
import com.m51.crystalcam.camera.FocusPeakingMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class LutGLSurfaceView(
    context: Context,
    onSurfaceTextureReady: (SurfaceTexture) -> Unit
) : GLSurfaceView(context) {

    val renderer: LutGLRenderer

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        renderer = LutGLRenderer(
            requestRenderCallback = { requestRender() },
            onSurfaceTextureReady = onSurfaceTextureReady
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun updateRenderConfig(
        previewSize: Size?,
        lut: CubeLut3D?,
        intensity: Float,
        peakingMode: FocusPeakingMode,
        mirrorHorizontal: Boolean,
        portraitBlurStrength: Float = 0f,
        portraitLightingCode: Int = 0,
        zoomFactor: Float = 1.0f,
        colorEngine: ColorEngineMode = ColorEngineMode.TRUE,
        zebraEnabled: Boolean = false,
        loupeZoom: Float = 0f,
        styleWarmth: Float = 0f,
        styleTone: Float = 0f,
        falseColorEnabled: Boolean = false
    ) {
        queueEvent {
            previewSize?.let { renderer.setPreviewBufferSize(it) }
            renderer.setActiveLut(lut, intensity)
            renderer.setPeakingMode(peakingMode)
            renderer.setMirrorHorizontal(mirrorHorizontal)
            renderer.setPortraitBlurStrength(portraitBlurStrength)
            renderer.setPortraitLightingCode(portraitLightingCode)
            renderer.setZoomFactor(zoomFactor)
            renderer.setColorEngine(colorEngine)
            renderer.setZebraEnabled(zebraEnabled)
            renderer.setLoupeZoom(loupeZoom)
            renderer.setPhotographicStyle(styleWarmth, styleTone)
            renderer.setFalseColorEnabled(falseColorEnabled)
            requestRender()
        }
    }

    fun releaseSurface() {
        queueEvent { renderer.release() }
    }
}

class LutGLRenderer(
    private val requestRenderCallback: () -> Unit,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer {

    private var programId = 0
    private var oesTextureId = 0
    private var lutTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val frameAvailable = AtomicBoolean(false)

    private val stMatrix = FloatArray(16)
    private var viewWidth = 1
    private var viewHeight = 1
    private var previewWidth = 1440
    private var previewHeight = 1080

    private var activeLut: CubeLut3D? = null
    private var lutDirty = false
    private var lutIntensity = 0f
    private var lutSizeUniform = 17f
    private var peakingMode = FocusPeakingMode.OFF
    private var mirrorHorizontal = false
    private var portraitBlurStrength = 0f
    private var portraitLightingCode = 0
    private var zoomFactor = 1.0f
    private var colorEngine = ColorEngineMode.TRUE
    private var zebraEnabled = false
    private var zebraFrameCounter = 0f
    private var loupeZoom = 0f
    private var styleWarmth = 0f
    private var styleTone = 0f
    private var falseColorEnabled = false
    private val gpuIspEngine = GpuIspEngine()

    private var uStMatrixLoc = -1
    private var uScaleLoc = -1
    private var uMirrorXLoc = -1
    private var uCamTexLoc = -1
    private var uLutTexLoc = -1
    private var uLutEnabledLoc = -1
    private var uLutIntensityLoc = -1
    private var uLutSizeLoc = -1
    private var uPeakingModeLoc = -1
    private var uTexelSizeLoc = -1
    private var uPortraitBlurLoc = -1
    private var uPortraitLightingLoc = -1
    private var uZoomFactorLoc = -1
    private var uColorEngineLoc = -1
    private var uZebraEnabledLoc = -1
    private var uZebraPhaseLoc = -1
    private var uLoupeZoomLoc = -1
    private var uViewSizeLoc = -1
    private var uStyleWarmthLoc = -1
    private var uStyleToneLoc = -1
    private var uFalseColorLoc = -1

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
                )
            )
            position(0)
        }

    fun setPreviewBufferSize(size: Size) {
        previewWidth = size.height.coerceAtLeast(1)
        previewHeight = size.width.coerceAtLeast(1)
    }

    fun setActiveLut(lut: CubeLut3D?, intensity: Float) {
        if (activeLut != lut) {
            activeLut = lut
            lutDirty = true
        }
        lutIntensity = intensity.coerceIn(0f, 1f)
    }

    fun setPeakingMode(mode: FocusPeakingMode) {
        peakingMode = mode
    }

    fun setMirrorHorizontal(mirror: Boolean) {
        mirrorHorizontal = mirror
    }

    fun setPortraitBlurStrength(strength: Float) {
        portraitBlurStrength = strength.coerceIn(0f, 1f)
    }

    fun setPortraitLightingCode(code: Int) {
        portraitLightingCode = code.coerceIn(0, 2)
    }

    fun setZoomFactor(zoom: Float) {
        zoomFactor = zoom.coerceIn(1.0f, 10.0f)
    }

    fun setColorEngine(engine: ColorEngineMode) {
        colorEngine = engine
    }

    fun setZebraEnabled(enabled: Boolean) {
        zebraEnabled = enabled
    }

    fun setLoupeZoom(zoom: Float) {
        loupeZoom = zoom.coerceIn(0f, 5.0f)
    }

    fun setPhotographicStyle(warmth: Float, tone: Float) {
        styleWarmth = warmth.coerceIn(-1f, 1f)
        styleTone = tone.coerceIn(-1f, 1f)
    }

    fun setFalseColorEnabled(enabled: Boolean) {
        falseColorEnabled = enabled
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)

        uStMatrixLoc = GLES30.glGetUniformLocation(programId, "uSTMatrix")
        uScaleLoc = GLES30.glGetUniformLocation(programId, "uScale")
        uMirrorXLoc = GLES30.glGetUniformLocation(programId, "uMirrorX")
        uCamTexLoc = GLES30.glGetUniformLocation(programId, "uCamTex")
        uLutTexLoc = GLES30.glGetUniformLocation(programId, "uLutTex")
        uLutEnabledLoc = GLES30.glGetUniformLocation(programId, "uLutEnabled")
        uLutIntensityLoc = GLES30.glGetUniformLocation(programId, "uLutIntensity")
        uLutSizeLoc = GLES30.glGetUniformLocation(programId, "uLutSize")
        uPeakingModeLoc = GLES30.glGetUniformLocation(programId, "uPeakingMode")
        uTexelSizeLoc = GLES30.glGetUniformLocation(programId, "uTexelSize")
        uPortraitBlurLoc = GLES30.glGetUniformLocation(programId, "uPortraitBlur")
        uPortraitLightingLoc = GLES30.glGetUniformLocation(programId, "uPortraitLighting")
        uZoomFactorLoc = GLES30.glGetUniformLocation(programId, "uZoomFactor")
        uColorEngineLoc = GLES30.glGetUniformLocation(programId, "uColorEngine")
        uZebraEnabledLoc = GLES30.glGetUniformLocation(programId, "uZebraEnabled")
        uZebraPhaseLoc = GLES30.glGetUniformLocation(programId, "uZebraPhase")
        uLoupeZoomLoc = GLES30.glGetUniformLocation(programId, "uLoupeZoom")
        uViewSizeLoc = GLES30.glGetUniformLocation(programId, "uViewSize")
        uStyleWarmthLoc = GLES30.glGetUniformLocation(programId, "uStyleWarmth")
        uStyleToneLoc = GLES30.glGetUniformLocation(programId, "uStyleTone")
        uFalseColorLoc = GLES30.glGetUniformLocation(programId, "uFalseColor")

        val texIds = IntArray(2)
        GLES30.glGenTextures(2, texIds, 0)
        oesTextureId = texIds[0]
        lutTextureId = texIds[1]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        if (activeLut != null) lutDirty = true

        val oldSt = surfaceTexture
        val st = SurfaceTexture(oesTextureId).apply {
            setOnFrameAvailableListener {
                frameAvailable.set(true)
                requestRenderCallback()
            }
        }
        surfaceTexture = st
        onSurfaceTextureReady(st)
        runCatching { oldSt?.release() }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val st = surfaceTexture ?: return
        if (frameAvailable.compareAndSet(true, false)) {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
        }

        if (lutDirty) {
            uploadLutTexture(activeLut)
            lutDirty = false
        }

        GLES30.glUseProgram(programId)

        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val bufAspect = previewWidth.toFloat() / previewHeight.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (viewAspect > bufAspect) {
            scaleX = 1.0f
            scaleY = viewAspect / bufAspect
        } else {
            scaleX = bufAspect / viewAspect
            scaleY = 1.0f
        }

        GLES30.glUniform2f(uScaleLoc, scaleX, scaleY)
        GLES30.glUniform1f(uMirrorXLoc, if (mirrorHorizontal) -1.0f else 1.0f)
        GLES30.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(uCamTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glUniform1i(uLutTexLoc, 1)

        val enabled = activeLut != null && lutIntensity > 0.001f
        GLES30.glUniform1i(uLutEnabledLoc, if (enabled) 1 else 0)
        GLES30.glUniform1f(uLutIntensityLoc, lutIntensity)
        GLES30.glUniform1f(uLutSizeLoc, lutSizeUniform)
        GLES30.glUniform1i(uPeakingModeLoc, peakingMode.shaderCode)
        GLES30.glUniform2f(uTexelSizeLoc, 1.0f / previewHeight.toFloat(), 1.0f / previewWidth.toFloat())
        GLES30.glUniform1f(uPortraitBlurLoc, portraitBlurStrength)
        GLES30.glUniform1i(uPortraitLightingLoc, portraitLightingCode)
        GLES30.glUniform1f(uZoomFactorLoc, zoomFactor)
        GLES30.glUniform1i(uColorEngineLoc, colorEngine.shaderCode)
        GLES30.glUniform1i(uZebraEnabledLoc, if (zebraEnabled) 1 else 0)
        if (zebraEnabled) zebraFrameCounter = (zebraFrameCounter + 0.18f) % 6.283185f
        GLES30.glUniform1f(uZebraPhaseLoc, zebraFrameCounter)
        GLES30.glUniform1f(uLoupeZoomLoc, loupeZoom)
        GLES30.glUniform2f(uViewSizeLoc, viewWidth.toFloat(), viewHeight.toFloat())
        GLES30.glUniform1f(uStyleWarmthLoc, styleWarmth)
        GLES30.glUniform1f(uStyleToneLoc, styleTone)
        GLES30.glUniform1i(uFalseColorLoc, if (falseColorEnabled) 1 else 0)

        quadVertices.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadVertices)

        quadVertices.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadVertices)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun uploadLutTexture(lut: CubeLut3D?) {
        if (lut == null || lut.size < 2) return
        val expectedBytes = lut.size * lut.size * lut.size * 3
        if (lut.rgbBytes.size < expectedBytes) return
        lutSizeUniform = lut.size.toFloat()
        val directBuf = ByteBuffer.allocateDirect(lut.rgbBytes.size)
            .order(ByteOrder.nativeOrder())
            .apply {
                put(lut.rgbBytes)
                position(0)
            }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB8,
            lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, directBuf
        )
    }

    fun release() {
        gpuIspEngine.release()
        surfaceTexture?.release()
        surfaceTexture = null
        if (oesTextureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            oesTextureId = 0
        }
        if (lutTextureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(lutTextureId), 0)
            lutTextureId = 0
        }
        if (programId != 0) {
            GLES30.glDeleteProgram(programId)
            programId = 0
        }
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val vShader = compileShader(GLES30.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fs)
        return GLES30.glCreateProgram().also { prog ->
            GLES30.glAttachShader(prog, vShader)
            GLES30.glAttachShader(prog, fShader)
            GLES30.glLinkProgram(prog)
            GLES30.glDeleteShader(vShader)
            GLES30.glDeleteShader(fShader)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        return GLES30.glCreateShader(type).also { shader ->
            GLES30.glShaderSource(shader, src)
            GLES30.glCompileShader(shader)
        }
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPosition;
            layout(location = 1) in vec2 aTexCoord;
            uniform mat4 uSTMatrix;
            uniform vec2 uScale;
            uniform float uMirrorX;
            out vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition.x * uScale.x * uMirrorX, aPosition.y * uScale.y, 0.0, 1.0);
                vTexCoord = (uSTMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            precision highp sampler3D;

            in vec2 vTexCoord;
            uniform samplerExternalOES uCamTex;
            uniform sampler3D uLutTex;
            uniform int uLutEnabled;
            uniform float uLutIntensity;
            uniform float uLutSize;
            uniform int uPeakingMode;
            uniform vec2 uTexelSize;
            uniform float uPortraitBlur;
            uniform int uPortraitLighting;
            uniform float uZoomFactor;
            uniform int uColorEngine;
            uniform int uZebraEnabled;
            uniform float uZebraPhase;
            uniform float uLoupeZoom;
            uniform vec2 uViewSize;
            uniform float uStyleWarmth;
            uniform float uStyleTone;
            uniform int uFalseColor;

            out vec4 fragColor;

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            void main() {
                vec2 uv = (vTexCoord - vec2(0.5, 0.5)) / max(uZoomFactor, 1.0) + vec2(0.5, 0.5);
                vec3 color = texture(uCamTex, uv).rgb;

                // Real-time Edge-Preserving Portrait Preview (ZERO circular spotlight blur)
                if (uPortraitBlur > 0.01) {
                    vec2 pDx = vec2(uTexelSize.x * 2.0, 0.0);
                    vec2 pDy = vec2(0.0, uTexelSize.y * 2.0);
                    float gxP = luma(texture(uCamTex, uv + pDx).rgb) - luma(texture(uCamTex, uv - pDx).rgb);
                    float gyP = luma(texture(uCamTex, uv + pDy).rgb) - luma(texture(uCamTex, uv - pDy).rgb);
                    float edgeSharp = clamp((abs(gxP) + abs(gyP)) * 5.0, 0.0, 1.0);
                    float bgMask = (1.0 - edgeSharp) * smoothstep(0.55, 0.05, uv.y) * uPortraitBlur * 0.75;
                    if (bgMask > 0.02) {
                        vec2 stepUv = uTexelSize * (3.0 + 7.0 * bgMask);
                        vec3 acc = color * 0.20;
                        acc += texture(uCamTex, uv + vec2(stepUv.x, 0.0)).rgb * 0.10;
                        acc += texture(uCamTex, uv - vec2(stepUv.x, 0.0)).rgb * 0.10;
                        acc += texture(uCamTex, uv + vec2(0.0, stepUv.y)).rgb * 0.10;
                        acc += texture(uCamTex, uv - vec2(0.0, stepUv.y)).rgb * 0.10;
                        acc += texture(uCamTex, uv + vec2(stepUv.x, stepUv.y)).rgb * 0.10;
                        acc += texture(uCamTex, uv + vec2(-stepUv.x, stepUv.y)).rgb * 0.10;
                        acc += texture(uCamTex, uv + vec2(stepUv.x, -stepUv.y)).rgb * 0.10;
                        acc += texture(uCamTex, uv + vec2(-stepUv.x, -stepUv.y)).rgb * 0.10;
                        color = mix(color, acc, clamp(bgMask, 0.0, 0.85));
                    }
                    if (uPortraitLighting == 1) {
                        // Studio live preview: subtle warm lift on sharp subject
                        color *= mix(vec3(0.88), vec3(1.06, 1.04, 1.01), edgeSharp);
                    } else if (uPortraitLighting == 2) {
                        // Stage Mono live preview: pure neutral R=G=B luminance
                        float m = clamp((luma(color) - 0.5) * 1.18 + 0.52, 0.0, 1.0);
                        color = vec3(m);
                    }
                }

                // Live Tri-Engine Color Science Preview (0=TRUE Sony, 1=VIVID Samsung, 2=HDR+ GCam)
                if (uColorEngine == 1) {
                    float y = luma(color);
                    color = clamp(mix(vec3(y), color, 1.16), 0.0, 1.0);
                    color = clamp((color - 0.5) * 1.10 + 0.5, 0.0, 1.0);
                } else if (uColorEngine == 2) {
                    float y = luma(color);
                    float shadowLift = (1.0 - smoothstep(0.0, 0.45, y)) * 0.06;
                    color = clamp(color + vec3(shadowLift), 0.0, 1.0);
                }

                // 16-bit Linear Light iPhone 16 Pro 2D Photographic Styles + Skin-Tone Protection
                if (abs(uStyleWarmth) > 0.01 || abs(uStyleTone) > 0.01) {
                    vec3 lin = pow(clamp(color, 0.0, 1.0), vec3(2.2));
                    float skinW = 0.0;
                    if (color.r > color.g && color.g > color.b) {
                        float w1 = clamp(1.0 - abs((color.r - color.g) - 0.16) * 3.8, 0.0, 1.0);
                        float w2 = clamp(1.0 - abs((color.g - color.b) - 0.12) * 3.8, 0.0, 1.0);
                        skinW = w1 * w2;
                    }
                    float toneEff = uStyleTone * (1.0 - 0.55 * skinW);
                    float gammaExp = clamp(1.0 - toneEff * 0.34, 0.62, 1.48);
                    lin = pow(lin, vec3(gammaExp));
                    float warmEff = uStyleWarmth * (1.0 - 0.42 * skinW);
                    lin.r *= (1.0 + warmEff * 0.18);
                    lin.g *= (1.0 + warmEff * 0.03);
                    lin.b *= (1.0 - warmEff * 0.18);
                    color = pow(clamp(lin, 0.0, 1.0), vec3(1.0 / 2.2));
                }

                if (uLutEnabled == 1) {
                    float scale = (uLutSize - 1.0) / uLutSize;
                    float offset = 0.5 / uLutSize;
                    vec3 lutCoord = clamp(color, 0.0, 1.0) * scale + offset;
                    vec3 graded = texture(uLutTex, lutCoord).rgb;
                    color = mix(color, graded, uLutIntensity);
                }

                // Real-time 3x3 Sobel Focus Peaking (preview-only)
                if (uPeakingMode > 0) {
                    vec2 dx = vec2(uTexelSize.x, 0.0);
                    vec2 dy = vec2(0.0, uTexelSize.y);

                    float tl = luma(texture(uCamTex, uv - dx + dy).rgb);
                    float tc = luma(texture(uCamTex, uv + dy).rgb);
                    float tr = luma(texture(uCamTex, uv + dx + dy).rgb);
                    float ml = luma(texture(uCamTex, uv - dx).rgb);
                    float mr = luma(texture(uCamTex, uv + dx).rgb);
                    float bl = luma(texture(uCamTex, uv - dx - dy).rgb);
                    float bc = luma(texture(uCamTex, uv - dy).rgb);
                    float br = luma(texture(uCamTex, uv + dx - dy).rgb);

                    float gx = -tl - 2.0 * ml - bl + tr + 2.0 * mr + br;
                    float gy = -tl - 2.0 * tc - tr + bl + 2.0 * bc + br;
                    float edge = sqrt(gx * gx + gy * gy);

                    if (edge > 0.28) {
                        vec3 peakColor = vec3(0.10, 1.0, 0.35);
                        if (uPeakingMode == 2) {
                            peakColor = vec3(1.0, 0.15, 0.25);
                        } else if (uPeakingMode == 3) {
                            peakColor = vec3(1.0, 0.92, 0.10);
                        }
                        float blend = clamp((edge - 0.28) * 3.2, 0.0, 0.92);
                        color = mix(color, peakColor, blend);
                    }
                }

                // Highlight Clipping Zebra Stripes (>95% luminance warning)
                if (uZebraEnabled == 1) {
                    float yClip = luma(color);
                    if (yClip > 0.95) {
                        float stripe = sin((gl_FragCoord.x + gl_FragCoord.y) * 0.42 + uZebraPhase);
                        if (stripe > 0.15) {
                            color = mix(color, vec3(0.08, 0.08, 0.10), 0.72);
                        } else {
                            color = mix(color, vec3(1.0, 0.84, 0.18), 0.35);
                        }
                    }
                }

                // DSLR 1:1 Pixel Focus Magnifier Loupe (2.5x / 5x) with live Sobel Peaking
                if (uLoupeZoom > 1.05 && uViewSize.x > 1.0 && uViewSize.y > 1.0) {
                    vec2 fragNorm = gl_FragCoord.xy / uViewSize;
                    vec2 centerNorm = vec2(0.5, 0.56);
                    float aspect = uViewSize.x / uViewSize.y;
                    vec2 delta = vec2((fragNorm.x - centerNorm.x) * aspect, fragNorm.y - centerNorm.y);
                    float dist = length(delta);
                    float radius = 0.22;
                    float borderW = 0.006;

                    if (dist < radius) {
                        vec2 loupeUv = (vTexCoord - vec2(0.5, 0.5)) / (max(uZoomFactor, 1.0) * uLoupeZoom) + vec2(0.5, 0.5);
                        vec3 lCol = texture(uCamTex, loupeUv).rgb;
                        vec2 ldx = vec2(uTexelSize.x, 0.0);
                        vec2 ldy = vec2(0.0, uTexelSize.y);
                        float ltl = luma(texture(uCamTex, loupeUv - ldx + ldy).rgb);
                        float ltc = luma(texture(uCamTex, loupeUv + ldy).rgb);
                        float ltr = luma(texture(uCamTex, loupeUv + ldx + ldy).rgb);
                        float lml = luma(texture(uCamTex, loupeUv - ldx).rgb);
                        float lmr = luma(texture(uCamTex, loupeUv + ldx).rgb);
                        float lbl = luma(texture(uCamTex, loupeUv - ldx - ldy).rgb);
                        float lbc = luma(texture(uCamTex, loupeUv - ldy).rgb);
                        float lbr = luma(texture(uCamTex, loupeUv + ldx - ldy).rgb);
                        float lgx = -ltl - 2.0 * lml - lbl + ltr + 2.0 * lmr + lbr;
                        float lgy = -ltl - 2.0 * ltc - ltr + lbl + 2.0 * lbc + lbr;
                        float ledge = sqrt(lgx * lgx + lgy * lgy);
                        if (ledge > 0.26) {
                            vec3 pCol = (uPeakingMode == 2) ? vec3(1.0, 0.15, 0.25)
                                : ((uPeakingMode == 3) ? vec3(1.0, 0.92, 0.10) : vec3(0.10, 1.0, 0.35));
                            lCol = mix(lCol, pCol, clamp((ledge - 0.26) * 3.0, 0.0, 0.88));
                        }
                        // Fine center crosshair inside loupe
                        if ((abs(delta.x) < 0.002 && abs(delta.y) < 0.025) || (abs(delta.y) < 0.002 && abs(delta.x) < 0.025)) {
                            lCol = mix(lCol, vec3(0.96, 0.72, 0.0), 0.75);
                        }
                        color = lCol;
                    } else if (dist < radius + borderW) {
                        color = vec3(0.96, 0.72, 0.0);
                    }
                }

                // Cinema False Color Exposure Map (IRE 0..100% ramp for Video)
                if (uFalseColor == 1) {
                    float ire = luma(color);
                    vec3 fc;
                    if (ire < 0.05) fc = vec3(0.48, 0.08, 0.72);         // Crushed blacks (Purple)
                    else if (ire < 0.20) fc = vec3(0.10, 0.35, 0.95);    // Deep shadows (Blue)
                    else if (ire < 0.42) fc = vec3(ire * 0.85);          // Low midtones (Gray)
                    else if (ire < 0.52) fc = vec3(0.16, 0.82, 0.28);    // Middle gray 18% (Green)
                    else if (ire < 0.66) fc = vec3(0.98, 0.58, 0.74);    // Skin-tone sweet spot (Pink)
                    else if (ire < 0.86) fc = vec3(ire * 0.92);          // Upper midtones (Light Gray)
                    else if (ire < 0.95) fc = vec3(0.98, 0.86, 0.14);    // Near-clip warning (Yellow)
                    else fc = vec3(0.96, 0.12, 0.12);                    // Clipped highlight (Red)
                    color = fc;
                }

                fragColor = vec4(color, 1.0);
            }
        """
    }
}
