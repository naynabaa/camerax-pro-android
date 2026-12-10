package com.bindux.camera.filter

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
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
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import androidx.core.util.Consumer
import com.bindux.camera.stabilization.GyroStabilizer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * OpenGLSurfaceProcessor: Full EGL14 + OpenGL ES 2.0 CameraX SurfaceProcessor
 *
 * Renders camera OES textures onto both Preview and VideoCapture SurfaceOutputs at 60fps
 * with GPU shaders for Filters, Brightness/Contrast/Saturation, Optical Effects, 20 Art Shaders,
 * and all 7 Toon Styles so recorded MP4 videos match the live viewfinder.
 */
class OpenGLSurfaceProcessor : SurfaceProcessor, SurfaceTexture.OnFrameAvailableListener {

    private val videoCaptureFramesRendered = AtomicInteger(0)
    private val glThread = HandlerThread("GLSurfaceProcessorThread").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val glExecutor = Executor { command -> glHandler.post(command) }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglFallbackConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var glProgram = 0
    private var progOesBilatH = 0
    private var progBilatV = 0
    private var progSobelEdge = 0
    private var progComicComposite = 0
    private var progOverlay = 0

    private val comicFboIds = IntArray(3)
    private val comicFboTexIds = IntArray(3)
    private var comicFboW = 0
    private var comicFboH = 0

    // Cached OpenGL attribute & uniform locations (eliminates JNI lookup overhead per frame)
    private var locMainAPos = -1
    private var locMainATex = -1
    private var locMainSTex = -1
    private var locMainMvp = -1
    private var locMainTexMtx = -1
    private var locMainFilterMode = -1
    private var locMainEffectMode = -1
    private var locMainEffectInt = -1
    private var locMainAdj = -1
    private var locMainNight = -1
    private var locMainTime = -1
    private var locMainTexelSize = -1
    private var locMainMotion = -1
    private var locMainExtraFlags = -1
    private var locMainCustomFilter = -1
    private var locMainColorMat = -1
    private var locMainColorOff = -1
    private var locMainUseColorMat = -1
    private var locMainDeSqueeze = -1
    private var locMainLabTone = -1
    private var locMainLabColor = -1
    private var locMainLabFinish = -1
    private var locMainBaseCurve = -1
    private var locMainBaseShadow = -1
    private var locMainBaseMid = -1
    private var locMainBaseHigh = -1
    private var locMainBaseFlags = -1
    private var locMainStyleParams = -1
    private var locMainAtmosMode = -1
    private var locMainAtmosParams = -1
    private var locMainBeautyMode = -1
    private var locMainBeautyParams = -1
    private var locMainVideoFlags = -1

    private var locBilatHAPos = -1
    private var locBilatHATex = -1
    private var locBilatHSTex = -1
    private var locBilatHMvp = -1
    private var locBilatHTexMtx = -1
    private var locBilatHFilter = -1
    private var locBilatHNight = -1
    private var locBilatHStep = -1
    private var locBilatHColorMat = -1
    private var locBilatHColorOff = -1
    private var locBilatHUseColorMat = -1

    private var locBilatVAPos = -1
    private var locBilatVATex = -1
    private var locBilatVTex2D = -1
    private var locBilatVStep = -1

    private var locSobelAPos = -1
    private var locSobelATex = -1
    private var locSobelTex2D = -1
    private var locSobelTexelSize = -1

    private var locCompAPos = -1
    private var locCompATex = -1
    private var locCompSmooth = -1
    private var locCompEdge = -1
    private var locCompOes = -1
    private var locCompMvp = -1
    private var locCompTexMtx = -1
    private var locCompMode = -1
    private var locCompEffInt = -1
    private var locCompHtDen = -1
    private var locCompHtDot = -1
    private var locCompNight = -1
    private var locCompAdj = -1
    private var locCompRes = -1

    private var locOvlAPos = -1
    private var locOvlATex = -1
    private var locOvlTex = -1
    private var locOvlRot = -1

    private var oesTextureId = 0
    private var overlayTextureId = 0
    private var hasOverlayTexture = false
    private var overlayBmpWidth = 0
    private var overlayBmpHeight = 0
    @Volatile
    private var overlayIsFrontCamera = false
    private val overlayLock = Any()
    private var pendingOverlayBitmap: Bitmap? = null
    private var overlayBitmapDirty = false
    private var activeSurfaceTexture: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)
    private val holderTexMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val mvpMatrix = FloatArray(16)
    private var inputWidth = 1280
    private var inputHeight = 720
    private var startTimeMs = System.currentTimeMillis()
    private var released = false

    private data class OutputHolder(
        val surfaceOutput: SurfaceOutput,
        val eglSurface: EGLSurface
    )
    private val outputSurfaces = mutableListOf<OutputHolder>()

    private val quadCoords = floatArrayOf(
        -1f, -1f, 0f, 0f,
         1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
         1f,  1f, 1f, 1f
    )
    private val quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(quadCoords.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(quadCoords); position(0) }

    @Volatile
    private var activePreset: FilterManager.FilterPreset = FilterManager.FilterPreset.NORMAL

    @Volatile
    private var activeEffectId: String = "none"

    @Volatile
    private var activeEffectIntensity: Float = 0.85f

    private val effectIntensities: MutableMap<String, Float> = mutableMapOf(
        "cel_shaded_studio" to 85f / 100f,
        "graphic_novel_noir" to 88f / 100f,
        "manga_ink" to 86f / 100f,
        "pop_art_print" to 86f / 100f,
        "line_art_minimalist" to 90f / 100f,
        "ligne_claire" to 84f / 100f,
        "clay_vinyl_3d" to 82f / 100f,
        "film_16mm" to 75f / 100f,
        "vhs_tape" to 82f / 100f,
        "crt_monitor" to 78f / 100f,
        "stop_motion" to 80f / 100f,
        "neon_edge" to 85f / 100f,
        "noir_graphic_novel" to 86f / 100f,
        "thermal_vision" to 88f / 100f,
        "oil_canvas" to 78f / 100f,
        "charcoal_sketch" to 80f / 100f,
        "watercolor_wash" to 75f / 100f,
        "ink_and_line" to 82f / 100f,
        "pastel_chalk" to 74f / 100f,
        "halftone_print" to 80f / 100f,
        "cyanotype" to 85f / 100f,
        "woodcut_engraving" to 84f / 100f,
        "lithograph" to 76f / 100f,
        "prism_refraction" to 78f / 100f,
        "kaleidoscope" to 85f / 100f,
        "solarize" to 82f / 100f,
        "video_bokeh" to 75f / 100f,
        "slow_motion_120_240" to 80f / 100f,
        "time_lapse" to 80f / 100f,
        "hyperlapse" to 75f / 100f,
        "anamorphic_flare" to 75f / 100f,
        "dolly_zoom" to 70f / 100f,
        "motion_blur" to 70f / 100f,
        "action_stabilization" to 85f / 100f,
        "vintage_super8" to 75f / 100f,
        "portrait_bokeh" to 75f / 100f,
        "long_exposure" to 70f / 100f,
        "light_painting" to 80f / 100f,
        "star_trails" to 75f / 100f,
        "night_sight" to 65f / 100f,
        "macro_focus" to 70f / 100f,
        "tilt_shift" to 75f / 100f,
        "double_exposure" to 55f / 100f,
        "panorama" to 80f / 100f,
        "film_grain" to 38f / 100f,
        "soft_halation" to 65f / 100f,
        "vignette" to 45f / 100f
    )

    @Volatile
    private var brightnessPct: Int = 0

    @Volatile
    private var contrastPct: Int = 0

    @Volatile
    private var saturationPct: Int = 0

    @Volatile
    private var labFilterId: String = "normal"

    @Volatile
    private var labFilterIntensity: Int = 100

    @Volatile
    private var labBrightness: Int = 0

    @Volatile
    private var labContrast: Int = 0

    @Volatile
    private var labSaturation: Int = 100

    @Volatile
    private var labTemperature: Int = 0

    @Volatile
    private var labTint: Int = 0

    @Volatile
    private var labHighlights: Int = 0

    @Volatile
    private var labShadows: Int = 0

    @Volatile
    private var labSharpness: Int = 0

    @Volatile
    private var labFade: Int = 0

    @Volatile
    private var labVignette: Int = 0

    @Volatile
    private var labGrain: Int = 0

    @Volatile
    private var labCompareBypass: Boolean = false

    private val stackedEffectsLock = Any()
    private val styleParamsNorm = floatArrayOf(0.85f, 0.50f, 0.50f, 0.50f)
    private val glStyleParamsBuf = FloatArray(4)
    @Volatile
    private var atmosModeCode: Int = 0
    private val atmosParamsNorm = floatArrayOf(0.75f, 0.55f, 0.55f, 0.50f)
    private val glAtmosParamsBuf = FloatArray(4)
    @Volatile
    private var beautyModeCode: Int = 0
    private val beautyParamsNorm = floatArrayOf(0.58f, 0.45f, 0.45f, 0.50f)
    private val glBeautyParamsBuf = FloatArray(4)
    @Volatile
    private var isVideoModeActive: Boolean = false
    @Volatile
    private var thermalEffectScale: Float = 1.0f

    @Volatile
    private var nightBoost: Boolean = false

    @Volatile
    private var halftoneDensity: Float = 1.0f

    @Volatile
    private var halftoneDotSize: Float = 1.0f

    @Volatile
    private var motionBlurDirX: Float = 1.0f

    @Volatile
    private var motionBlurDirY: Float = 0.0f

    @Volatile
    private var motionBlurMagnitude: Float = 0.18f

    @Volatile
    private var eisEnabled: Boolean = false

    @Volatile
    private var eisOverscanZoom: Float = 1.0f

    @Volatile
    private var eisTransX: Float = 0.0f

    @Volatile
    private var eisTransY: Float = 0.0f

    @Volatile
    private var eisRollDeg: Float = 0.0f

    fun getExecutor(): Executor = glExecutor

    fun setGyroEisTransform(
        enabled: Boolean,
        overscanZoom: Float,
        transXNorm: Float,
        transYNorm: Float,
        rollDeg: Float
    ) {
        eisEnabled = enabled
        eisOverscanZoom = overscanZoom.coerceIn(1.0f, 1.45f)
        eisTransX = transXNorm.coerceIn(-0.2f, 0.2f)
        eisTransY = transYNorm.coerceIn(-0.2f, 0.2f)
        eisRollDeg = rollDeg.coerceIn(-15f, 15f)
    }

    fun setComicHalftoneParams(density: Float, dotSize: Float) {
        halftoneDensity = density.coerceIn(0.4f, 2.2f)
        halftoneDotSize = dotSize.coerceIn(0.3f, 1.8f)
    }

    /**
     * Receives smoothed directional motion vectors computed on the CameraX ImageAnalysis
     * background thread and injects them into the real-time OpenGL ES video recording shader.
     */
    fun setMotionBlurVector(dirX: Float, dirY: Float, magnitude: Float) {
        motionBlurDirX = dirX.coerceIn(-1f, 1f)
        motionBlurDirY = dirY.coerceIn(-1f, 1f)
        motionBlurMagnitude = magnitude.coerceIn(0f, 1f)
    }

    @Volatile
    private var extraFilmGrainFlag: Boolean = false

    @Volatile
    private var extraVignetteFlag: Boolean = false

    @Volatile
    private var extraCineFlareFlag: Boolean = false

    @Volatile
    private var customFilterEnabled: Boolean = false

    @Volatile
    private var customFilterBri: Float = 0f

    @Volatile
    private var customFilterCon: Float = 1f

    @Volatile
    private var customFilterSat: Float = 1f

    @Volatile
    private var customFilterGray: Boolean = false

    private var lastStopMotionFrameMs: Long = 0L
    private var lastTimeLapseFrameMs: Long = 0L
    private var timeLapsePtsNs: Long = 0L

    @Volatile
    private var deSqueezeFactor: Float = 1.0f

    @Volatile
    private var horizonLockRollDeg: Float = 0.0f

    private val colorMatrixLock = Any()
    private var useExactColorMatrix: Boolean = false
    private val exactColorMat3 = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    )
    private val exactColorOff3 = floatArrayOf(0f, 0f, 0f)
    private val glColorMat3Buf = FloatArray(9)
    private val glColorOff3Buf = FloatArray(3)

    fun setFilterPreset(preset: FilterManager.FilterPreset) {
        activePreset = preset
    }

    /**
     * Uploads the exact Android 20-float ColorMatrix (from preset or custom filter with sepia/tint/grayscale)
     * so recorded MP4 videos & live OpenGL preview achieve 1:1 color parity with Photo capture.
     */
    fun setExactColorMatrix(matrix20: FloatArray?) {
        synchronized(colorMatrixLock) {
            if (matrix20 == null || matrix20.size < 20) {
                useExactColorMatrix = false
                exactColorMat3[0] = 1f; exactColorMat3[1] = 0f; exactColorMat3[2] = 0f
                exactColorMat3[3] = 0f; exactColorMat3[4] = 1f; exactColorMat3[5] = 0f
                exactColorMat3[6] = 0f; exactColorMat3[7] = 0f; exactColorMat3[8] = 1f
                exactColorOff3[0] = 0f; exactColorOff3[1] = 0f; exactColorOff3[2] = 0f
            } else {
                useExactColorMatrix = true
                // Convert row-major Android 4x5 ColorMatrix to column-major GLSL mat3 + vec3 offset
                exactColorMat3[0] = matrix20[0]; exactColorMat3[1] = matrix20[5]; exactColorMat3[2] = matrix20[10]
                exactColorMat3[3] = matrix20[1]; exactColorMat3[4] = matrix20[6]; exactColorMat3[5] = matrix20[11]
                exactColorMat3[6] = matrix20[2]; exactColorMat3[7] = matrix20[7]; exactColorMat3[8] = matrix20[12]
                exactColorOff3[0] = matrix20[4] / 255f
                exactColorOff3[1] = matrix20[9] / 255f
                exactColorOff3[2] = matrix20[14] / 255f
            }
        }
    }

    fun setDeSqueezeFactor(factor: Float) {
        deSqueezeFactor = factor.coerceIn(1.0f, 2.2f)
    }

    fun setHorizonLockRoll(rollDeg: Float) {
        horizonLockRollDeg = rollDeg.coerceIn(-45f, 45f)
    }

    fun resetVideoRecordingTiming() {
        lastTimeLapseFrameMs = 0L
        timeLapsePtsNs = 0L
        videoCaptureFramesRendered.set(0)
    }

    fun getVideoCaptureFramesRendered(): Int = videoCaptureFramesRendered.get()

    fun setCustomFilterParams(enabled: Boolean, brightnessPct: Int, contrastPct: Int, saturationPct: Int, grayscale: Boolean) {
        customFilterEnabled = enabled
        customFilterBri = (brightnessPct / 100f) * 0.45f
        customFilterCon = (1.0f + contrastPct / 100f).coerceIn(0.4f, 2.2f)
        customFilterSat = (1.0f + saturationPct / 100f).coerceIn(0f, 2.5f)
        customFilterGray = grayscale
    }

    fun setOverlayFlags(filmGrain: Boolean, vignette: Boolean, cineFlare: Boolean) {
        extraFilmGrainFlag = filmGrain
        extraVignetteFlag = vignette
        extraCineFlareFlag = cineFlare
    }

    fun setShootingEffect(effectId: String) {
        activeEffectId = effectId
        activeEffectIntensity = effectIntensities[effectId] ?: 0.85f
    }

    fun setEffectIntensity(effectId: String, intensityPercent: Int) {
        val norm = (intensityPercent.coerceIn(0, 100)) / 100f
        effectIntensities[effectId] = norm
        if (activeEffectId == effectId) {
            activeEffectIntensity = norm
        }
    }

    fun setAdjustments(brightness: Int, contrast: Int, saturation: Int) {
        brightnessPct = brightness
        contrastPct = contrast
        saturationPct = saturation
    }

    /**
     * Updates the full 12-control Pro Filter Lab parameters in real time for 60fps viewfinder & MP4 video.
     */
    fun setFilterLabParams(
        baseFilterId: String,
        filterIntensity: Int,
        brightness: Int,
        contrast: Int,
        saturation: Int,
        temperature: Int,
        tint: Int,
        highlights: Int,
        shadows: Int,
        sharpness: Int,
        fade: Int,
        vignette: Int,
        grain: Int
    ) {
        labFilterId = baseFilterId
        labFilterIntensity = filterIntensity.coerceIn(0, 100)
        labBrightness = brightness.coerceIn(-100, 100)
        labContrast = contrast.coerceIn(-100, 100)
        labSaturation = saturation.coerceIn(0, 200)
        labTemperature = temperature.coerceIn(-100, 100)
        labTint = tint.coerceIn(-100, 100)
        labHighlights = highlights.coerceIn(-100, 100)
        labShadows = shadows.coerceIn(-100, 100)
        labSharpness = sharpness.coerceIn(0, 100)
        labFade = fade.coerceIn(0, 100)
        labVignette = vignette.coerceIn(0, 100)
        labGrain = grain.coerceIn(0, 100)
    }

    fun setFilterCompareBypass(bypass: Boolean) {
        labCompareBypass = bypass
    }

    /**
     * Uploads the 3-slot Creative Effects stack (Slot 1 STYLE + Slot 2 ATMOS + Slot 3 FACE)
     * with normalized [0..1] 4-control dial parameters for locked 60fps viewfinder & MP4 video.
     */
    fun setStackedEffects(
        styleId: String,
        styleNorm: FloatArray,
        atmosCode: Int,
        atmosNorm: FloatArray,
        beautyCode: Int,
        beautyNorm: FloatArray
    ) {
        activeEffectId = styleId
        activeEffectIntensity = if (styleNorm.isNotEmpty()) styleNorm[0].coerceIn(0f, 1f) else 0.85f
        synchronized(stackedEffectsLock) {
            for (i in 0..3) {
                styleParamsNorm[i] = styleNorm.getOrElse(i) { 0.5f }.coerceIn(0f, 1f)
                atmosParamsNorm[i] = atmosNorm.getOrElse(i) { 0.5f }.coerceIn(0f, 1f)
                beautyParamsNorm[i] = beautyNorm.getOrElse(i) { 0.5f }.coerceIn(0f, 1f)
            }
            atmosModeCode = atmosCode.coerceIn(0, 10)
            beautyModeCode = beautyCode.coerceIn(0, 4)
        }
    }

    fun setVideoThermalFlags(isVideo: Boolean, thermalScale: Float) {
        isVideoModeActive = isVideo
        thermalEffectScale = thermalScale.coerceIn(0.35f, 1.0f)
    }

    fun setNightBoost(enabled: Boolean) {
        nightBoost = enabled
    }

    /**
     * Uploads an RGBA overlay bitmap (containing custom dragged AR text & active AR lenses)
     * so recorded VideoCapture MP4 frames composite it cleanly in OpenGL ES.
     * Live Preview uses ARFaceOverlayView directly on screen so it is never double-drawn.
     */
    fun updateOverlayBitmap(bitmap: Bitmap?) {
        synchronized(overlayLock) {
            pendingOverlayBitmap = bitmap
            overlayBitmapDirty = true
        }
    }

    fun setOverlayCameraFacing(isFrontCamera: Boolean) {
        overlayIsFrontCamera = isFrontCamera
    }

    private fun ensureGlInitialized() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) return

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribListRecordable = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val attribListNoAlpha = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val attribListBasic = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribListRecordable, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            EGL14.eglChooseConfig(eglDisplay, attribListNoAlpha, 0, configs, 0, 1, numConfigs, 0)
        }
        if (configs[0] == null) {
            EGL14.eglChooseConfig(eglDisplay, attribListBasic, 0, configs, 0, 1, numConfigs, 0)
        }
        eglConfig = configs[0] ?: throw RuntimeException("Unable to choose EGLConfig")

        val fbConfigs = arrayOfNulls<EGLConfig>(1)
        val fbNum = IntArray(1)
        if (EGL14.eglChooseConfig(eglDisplay, attribListNoAlpha, 0, fbConfigs, 0, 1, fbNum, 0) && fbNum[0] > 0) {
            eglFallbackConfig = fbConfigs[0]
        } else if (EGL14.eglChooseConfig(eglDisplay, attribListBasic, 0, fbConfigs, 0, 1, fbNum, 0) && fbNum[0] > 0) {
            eglFallbackConfig = fbConfigs[0]
        }

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)

        glProgram = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        locMainAPos = GLES20.glGetAttribLocation(glProgram, "aPosition")
        locMainATex = GLES20.glGetAttribLocation(glProgram, "aTexCoord")
        locMainSTex = GLES20.glGetUniformLocation(glProgram, "sTexture")
        locMainMvp = GLES20.glGetUniformLocation(glProgram, "uMvpMatrix")
        locMainTexMtx = GLES20.glGetUniformLocation(glProgram, "uTexMatrix")
        locMainFilterMode = GLES20.glGetUniformLocation(glProgram, "uFilterMode")
        locMainEffectMode = GLES20.glGetUniformLocation(glProgram, "uEffectMode")
        locMainEffectInt = GLES20.glGetUniformLocation(glProgram, "uEffectIntensity")
        locMainAdj = GLES20.glGetUniformLocation(glProgram, "uAdjustments")
        locMainNight = GLES20.glGetUniformLocation(glProgram, "uNightBoost")
        locMainTime = GLES20.glGetUniformLocation(glProgram, "uTime")
        locMainTexelSize = GLES20.glGetUniformLocation(glProgram, "uTexelSize")
        locMainMotion = GLES20.glGetUniformLocation(glProgram, "uMotionVector")
        locMainExtraFlags = GLES20.glGetUniformLocation(glProgram, "uExtraFlags")
        locMainCustomFilter = GLES20.glGetUniformLocation(glProgram, "uCustomFilter")
        locMainColorMat = GLES20.glGetUniformLocation(glProgram, "uColorMat")
        locMainColorOff = GLES20.glGetUniformLocation(glProgram, "uColorOff")
        locMainUseColorMat = GLES20.glGetUniformLocation(glProgram, "uUseColorMat")
        locMainDeSqueeze = GLES20.glGetUniformLocation(glProgram, "uDeSqueeze")
        locMainLabTone = GLES20.glGetUniformLocation(glProgram, "uLabTone")
        locMainLabColor = GLES20.glGetUniformLocation(glProgram, "uLabColor")
        locMainLabFinish = GLES20.glGetUniformLocation(glProgram, "uLabFinish")
        locMainBaseCurve = GLES20.glGetUniformLocation(glProgram, "uBaseCurve")
        locMainBaseShadow = GLES20.glGetUniformLocation(glProgram, "uBaseShadow")
        locMainBaseMid = GLES20.glGetUniformLocation(glProgram, "uBaseMid")
        locMainBaseHigh = GLES20.glGetUniformLocation(glProgram, "uBaseHigh")
        locMainBaseFlags = GLES20.glGetUniformLocation(glProgram, "uBaseFlags")
        locMainStyleParams = GLES20.glGetUniformLocation(glProgram, "uStyleParams")
        locMainAtmosMode = GLES20.glGetUniformLocation(glProgram, "uAtmosMode")
        locMainAtmosParams = GLES20.glGetUniformLocation(glProgram, "uAtmosParams")
        locMainBeautyMode = GLES20.glGetUniformLocation(glProgram, "uBeautyMode")
        locMainBeautyParams = GLES20.glGetUniformLocation(glProgram, "uBeautyParams")
        locMainVideoFlags = GLES20.glGetUniformLocation(glProgram, "uVideoFlags")

        progOesBilatH = createProgram(VERTEX_SHADER, OES_BILAT_H_FRAGMENT_SHADER)
        locBilatHAPos = GLES20.glGetAttribLocation(progOesBilatH, "aPosition")
        locBilatHATex = GLES20.glGetAttribLocation(progOesBilatH, "aTexCoord")
        locBilatHSTex = GLES20.glGetUniformLocation(progOesBilatH, "sTexture")
        locBilatHMvp = GLES20.glGetUniformLocation(progOesBilatH, "uMvpMatrix")
        locBilatHTexMtx = GLES20.glGetUniformLocation(progOesBilatH, "uTexMatrix")
        locBilatHFilter = GLES20.glGetUniformLocation(progOesBilatH, "uFilterMode")
        locBilatHNight = GLES20.glGetUniformLocation(progOesBilatH, "uNightBoost")
        locBilatHStep = GLES20.glGetUniformLocation(progOesBilatH, "uTexelStep")
        locBilatHColorMat = GLES20.glGetUniformLocation(progOesBilatH, "uColorMat")
        locBilatHColorOff = GLES20.glGetUniformLocation(progOesBilatH, "uColorOff")
        locBilatHUseColorMat = GLES20.glGetUniformLocation(progOesBilatH, "uUseColorMat")

        progBilatV = createProgram(PASS_VERTEX_SHADER, BILAT_V_FRAGMENT_SHADER)
        locBilatVAPos = GLES20.glGetAttribLocation(progBilatV, "aPosition")
        locBilatVATex = GLES20.glGetAttribLocation(progBilatV, "aTexCoord")
        locBilatVTex2D = GLES20.glGetUniformLocation(progBilatV, "uTexture2D")
        locBilatVStep = GLES20.glGetUniformLocation(progBilatV, "uTexelStep")

        progSobelEdge = createProgram(PASS_VERTEX_SHADER, SOBEL_2D_FRAGMENT_SHADER)
        locSobelAPos = GLES20.glGetAttribLocation(progSobelEdge, "aPosition")
        locSobelATex = GLES20.glGetAttribLocation(progSobelEdge, "aTexCoord")
        locSobelTex2D = GLES20.glGetUniformLocation(progSobelEdge, "uTexture2D")
        locSobelTexelSize = GLES20.glGetUniformLocation(progSobelEdge, "uTexelSize")

        progComicComposite = createProgram(VERTEX_SHADER, COMIC_COMPOSITE_FRAGMENT_SHADER)
        locCompAPos = GLES20.glGetAttribLocation(progComicComposite, "aPosition")
        locCompATex = GLES20.glGetAttribLocation(progComicComposite, "aTexCoord")
        locCompSmooth = GLES20.glGetUniformLocation(progComicComposite, "uSmoothedTex")
        locCompEdge = GLES20.glGetUniformLocation(progComicComposite, "uEdgeTex")
        locCompOes = GLES20.glGetUniformLocation(progComicComposite, "sTexture")
        locCompMvp = GLES20.glGetUniformLocation(progComicComposite, "uMvpMatrix")
        locCompTexMtx = GLES20.glGetUniformLocation(progComicComposite, "uTexMatrix")
        locCompMode = GLES20.glGetUniformLocation(progComicComposite, "uComicMode")
        locCompEffInt = GLES20.glGetUniformLocation(progComicComposite, "uEffectIntensity")
        locCompHtDen = GLES20.glGetUniformLocation(progComicComposite, "uHalftoneDensity")
        locCompHtDot = GLES20.glGetUniformLocation(progComicComposite, "uHalftoneDotSize")
        locCompNight = GLES20.glGetUniformLocation(progComicComposite, "uNightBoost")
        locCompAdj = GLES20.glGetUniformLocation(progComicComposite, "uAdjustments")
        locCompRes = GLES20.glGetUniformLocation(progComicComposite, "uResolution")

        progOverlay = createProgram(OVERLAY_VERTEX_SHADER, OVERLAY_FRAGMENT_SHADER)
        locOvlAPos = GLES20.glGetAttribLocation(progOverlay, "aPosition")
        locOvlATex = GLES20.glGetAttribLocation(progOverlay, "aTexCoord")
        locOvlTex = GLES20.glGetUniformLocation(progOverlay, "uOverlayTex")
        locOvlRot = GLES20.glGetUniformLocation(progOverlay, "uOverlayRot")

        val textures = IntArray(2)
        GLES20.glGenTextures(2, textures, 0)
        oesTextureId = textures[0]
        overlayTextureId = textures[1]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun ensureComicFbos(targetW: Int, targetH: Int) {
        val maxDim = 960f
        val scale = if (Math.max(targetW, targetH) > maxDim) maxDim / Math.max(targetW, targetH).toFloat() else 1f
        val w = Math.max(128, (targetW * scale).toInt())
        val h = Math.max(128, (targetH * scale).toInt())
        if (comicFboIds[0] != 0 && comicFboW == w && comicFboH == h) return
        destroyComicFbos()
        comicFboW = w
        comicFboH = h
        GLES20.glGenFramebuffers(3, comicFboIds, 0)
        GLES20.glGenTextures(3, comicFboTexIds, 0)
        for (i in 0 until 3) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, comicFboTexIds[i])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                comicFboW, comicFboH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, comicFboIds[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, comicFboTexIds[i], 0
            )
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun destroyComicFbos() {
        if (comicFboTexIds[0] != 0) {
            GLES20.glDeleteTextures(3, comicFboTexIds, 0)
            comicFboTexIds.fill(0)
        }
        if (comicFboIds[0] != 0) {
            GLES20.glDeleteFramebuffers(3, comicFboIds, 0)
            comicFboIds.fill(0)
        }
    }

    override fun onInputSurface(surfaceRequest: SurfaceRequest) {
        glExecutor.execute {
            if (released) {
                surfaceRequest.willNotProvideSurface()
                return@execute
            }
            try {
                ensureGlInitialized()
                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                inputWidth = surfaceRequest.resolution.width.coerceAtLeast(1)
                inputHeight = surfaceRequest.resolution.height.coerceAtLeast(1)

                // Allocate a dedicated OES texture per SurfaceRequest so rebinds never collide with an older SurfaceTexture
                val newTexArr = IntArray(1)
                GLES20.glGenTextures(1, newTexArr, 0)
                val reqOesTexId = newTexArr[0]
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, reqOesTexId)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                oesTextureId = reqOesTexId

                val st = SurfaceTexture(reqOesTexId)
                st.setDefaultBufferSize(inputWidth, inputHeight)
                st.setOnFrameAvailableListener(this, glHandler)
                activeSurfaceTexture = st

                val inputSurface = Surface(st)
                surfaceRequest.provideSurface(inputSurface, glExecutor) {
                    st.setOnFrameAvailableListener(null)
                    if (activeSurfaceTexture == st) activeSurfaceTexture = null
                    inputSurface.release()
                    st.release()
                    if (eglDisplay != EGL14.EGL_NO_DISPLAY && reqOesTexId != 0) {
                        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                        GLES20.glDeleteTextures(1, intArrayOf(reqOesTexId), 0)
                        if (oesTextureId == reqOesTexId) oesTextureId = 0
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error configuring input surface: ${e.message}", e)
                surfaceRequest.willNotProvideSurface()
            }
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        glExecutor.execute {
            if (released) {
                surfaceOutput.close()
                return@execute
            }
            try {
                ensureGlInitialized()
                val outSurface = surfaceOutput.getSurface(glExecutor) {
                    removeOutputSurface(surfaceOutput)
                }
                var eglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay,
                    eglConfig,
                    outSurface,
                    intArrayOf(EGL14.EGL_NONE),
                    0
                )
                if ((eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) && eglFallbackConfig != null) {
                    eglSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay,
                        eglFallbackConfig,
                        outSurface,
                        intArrayOf(EGL14.EGL_NONE),
                        0
                    )
                }
                if (eglSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
                    outputSurfaces.add(OutputHolder(surfaceOutput, eglSurface))
                } else {
                    Log.e(TAG, "Failed to create EGLWindowSurface for targets=${surfaceOutput.targets}")
                    surfaceOutput.close()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error configuring output surface: ${e.message}", e)
                surfaceOutput.close()
            }
        }
    }

    private fun removeOutputSurface(target: SurfaceOutput) {
        val it = outputSurfaces.iterator()
        while (it.hasNext()) {
            val holder = it.next()
            if (holder.surfaceOutput == target) {
                if (holder.eglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                    EGL14.eglDestroySurface(eglDisplay, holder.eglSurface)
                }
                holder.surfaceOutput.close()
                it.remove()
            }
        }
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture?) {
        if (released || surfaceTexture == null || surfaceTexture != activeSurfaceTexture || oesTextureId == 0) return
        try {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(texMatrix)
            val timestampNs = surfaceTexture.timestamp

            val nowMs = System.currentTimeMillis()
            val uTimeSec = (nowMs - startTimeMs) / 1000f
            val filterCode = mapFilterCode(activePreset)
            val effectCode = mapEffectCode(activeEffectId)
            // Stop-motion cadence: step rendered frames at ~7fps
            if (effectCode == 37) {
                if (nowMs - lastStopMotionFrameMs < 140L) return
                lastStopMotionFrameMs = nowMs
            }
            val briVal = brightnessPct / 100f * 0.45f
            val conVal = if (contrastPct >= 0) 1f + contrastPct / 100f else 1f + contrastPct / 200f
            val satVal = (1f + saturationPct / 100f).coerceIn(0f, 2.5f)
            var atmosNow = 0
            var beautyNow = 0
            synchronized(stackedEffectsLock) {
                System.arraycopy(styleParamsNorm, 0, glStyleParamsBuf, 0, 4)
                System.arraycopy(atmosParamsNorm, 0, glAtmosParamsBuf, 0, 4)
                System.arraycopy(beautyParamsNorm, 0, glBeautyParamsBuf, 0, 4)
                atmosNow = atmosModeCode
                beautyNow = beautyModeCode
            }

            val effectZoom = when (activeEffectId) {
                "macro_focus" -> 1.14f + glStyleParamsBuf[0] * 0.18f
                "action_stabilization" -> 1.15f
                "hyperlapse" -> 1.10f
                "dolly_zoom" -> {
                    val pace = 1.0 + glStyleParamsBuf[1] * 2.8
                    val depth = 0.10f + glStyleParamsBuf[0] * 0.32f
                    1.0f + ((Math.sin(uTimeSec * pace) + 1.0) * 0.5).toFloat() * depth
                }
                else -> 1.0f
            }

            val isMultiPassComic = (filterCode == 7 || effectCode == 2 || effectCode == 4 || effectCode == 5 || effectCode == 6) &&
                atmosNow == 0 && beautyNow == 0 && !labCompareBypass

            synchronized(overlayLock) {
                if (overlayBitmapDirty) {
                    val bmp = pendingOverlayBitmap
                    if (bmp != null && !bmp.isRecycled && overlayTextureId != 0) {
                        overlayBmpWidth = bmp.width
                        overlayBmpHeight = bmp.height
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
                        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                        hasOverlayTexture = true
                    } else {
                        overlayBmpWidth = 0
                        overlayBmpHeight = 0
                        hasOverlayTexture = false
                    }
                    overlayBitmapDirty = false
                }
            }

            var useMatNow = false
            synchronized(colorMatrixLock) {
                useMatNow = useExactColorMatrix
                if (useMatNow) {
                    System.arraycopy(exactColorMat3, 0, glColorMat3Buf, 0, 9)
                    System.arraycopy(exactColorOff3, 0, glColorOff3Buf, 0, 3)
                }
            }

            // Real Time-Lapse (12x) & Hyperlapse (5x) video encoder frame-skip cadence (Preview stays smooth!)
            val isTimeLapseVideoEffect = (activeEffectId == "time_lapse" || activeEffectId == "hyperlapse")
            val timeLapseIntervalMs = if (activeEffectId == "time_lapse") 400L else 166L
            var allowVideoFrameNow = true
            var encodedVideoPtsNs = timestampNs
            if (isTimeLapseVideoEffect) {
                if (lastTimeLapseFrameMs != 0L && (nowMs - lastTimeLapseFrameMs) < timeLapseIntervalMs) {
                    allowVideoFrameNow = false
                } else {
                    lastTimeLapseFrameMs = nowMs
                    if (timeLapsePtsNs == 0L) {
                        timeLapsePtsNs = timestampNs
                    } else {
                        timeLapsePtsNs += 33_333_333L // Compress to smooth 30fps playback
                    }
                    encodedVideoPtsNs = timeLapsePtsNs
                }
            } else {
                lastTimeLapseFrameMs = 0L
                timeLapsePtsNs = 0L
            }

            for (holder in outputSurfaces.toList()) {
                val out = holder.surfaceOutput
                if (holder.eglSurface == EGL14.EGL_NO_SURFACE) continue
                val isVideoCaptureTarget = (out.targets and CameraEffect.VIDEO_CAPTURE) != 0
                if (isVideoCaptureTarget && isTimeLapseVideoEffect && !allowVideoFrameNow) {
                    continue
                }
                try {
                if (!EGL14.eglMakeCurrent(eglDisplay, holder.eglSurface, holder.eglSurface, eglContext)) {
                    Log.w(TAG, "eglMakeCurrent skipped for target=${out.targets}")
                    continue
                }

                val effectiveZoom = (if (eisEnabled) eisOverscanZoom else 1.0f) * effectZoom
                val activeHorizonRoll = when (activeEffectId) {
                    "action_stabilization" -> -horizonLockRollDeg
                    "hyperlapse" -> -(horizonLockRollDeg * 0.45f).coerceIn(-18f, 18f)
                    else -> 0f
                }
                val combinedRollDeg = (if (eisEnabled) eisRollDeg else 0f) + activeHorizonRoll
                val useMvpTransform = eisEnabled || effectZoom > 1.001f || Math.abs(combinedRollDeg) > 0.05f
                GyroStabilizer.buildMvpMatrix(
                    outMatrix = mvpMatrix,
                    surfaceWidth = out.size.width,
                    surfaceHeight = out.size.height,
                    enabled = useMvpTransform,
                    overscanZoom = effectiveZoom,
                    transXNorm = if (eisEnabled) eisTransX else 0f,
                    transYNorm = if (eisEnabled) eisTransY else 0f,
                    rollDeg = combinedRollDeg
                )
                out.updateTransformMatrix(holderTexMatrix, texMatrix)

                if (isMultiPassComic) {
                    val comicMode = when (effectCode) {
                        1 -> 0 // Cel-Shaded / Comic Book
                        2 -> 1 // Graphic Novel Noir
                        3 -> 2 // Manga Ink
                        4 -> 3 // Pop-Art Print
                        5 -> 4 // Line Art Minimalist
                        6 -> 5 // Ligne Claire
                        else -> 0 // FilterPreset.COMIC_BOOK
                    }
                    val comicIntensity = activeEffectIntensity

                    ensureComicFbos(out.size.width, out.size.height)
                    val fboTexelX = 1f / comicFboW.toFloat()
                    val fboTexelY = 1f / comicFboH.toFloat()
                    val fboTexelScale = (Math.min(comicFboW, comicFboH).toFloat() / 720f).coerceIn(0.85f, 2.2f)

                    GLES20.glViewport(0, 0, comicFboW, comicFboH)

                    // PASS 1: OES Camera -> FBO 0 (NightBoost + Exact Filter + Horizontal 9-tap Bilateral Flatten)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, comicFboIds[0])
                    GLES20.glUseProgram(progOesBilatH)
                    bindQuadAttributes(locBilatHAPos, locBilatHATex)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                    GLES20.glUniform1i(locBilatHSTex, 0)
                    GLES20.glUniformMatrix4fv(locBilatHMvp, 1, false, identityMatrix, 0)
                    GLES20.glUniformMatrix4fv(locBilatHTexMtx, 1, false, holderTexMatrix, 0)
                    GLES20.glUniform1i(locBilatHFilter, filterCode)
                    GLES20.glUniform1f(locBilatHNight, if (nightBoost) 1f else 0f)
                    GLES20.glUniform2f(locBilatHStep, fboTexelX * 1.45f * fboTexelScale, 0f)
                    if (locBilatHUseColorMat >= 0) GLES20.glUniform1f(locBilatHUseColorMat, if (useMatNow) 1f else 0f)
                    if (useMatNow) {
                        if (locBilatHColorMat >= 0) GLES20.glUniformMatrix3fv(locBilatHColorMat, 1, false, glColorMat3Buf, 0)
                        if (locBilatHColorOff >= 0) GLES20.glUniform3f(locBilatHColorOff, glColorOff3Buf[0], glColorOff3Buf[1], glColorOff3Buf[2])
                    }
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                    // PASS 2: FBO 0 -> FBO 1 (Vertical 9-tap Bilateral Flatten)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, comicFboIds[1])
                    GLES20.glUseProgram(progBilatV)
                    bindQuadAttributes(locBilatVAPos, locBilatVATex)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, comicFboTexIds[0])
                    GLES20.glUniform1i(locBilatVTex2D, 0)
                    GLES20.glUniform2f(locBilatVStep, 0f, fboTexelY * 1.45f * fboTexelScale)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                    // PASS 3: FBO 1 -> FBO 2 (Dual-Scale 3x3 Sobel Filter Edge Detector on Flattened Image)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, comicFboIds[2])
                    GLES20.glUseProgram(progSobelEdge)
                    bindQuadAttributes(locSobelAPos, locSobelATex)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, comicFboTexIds[1])
                    GLES20.glUniform1i(locSobelTex2D, 0)
                    GLES20.glUniform2f(locSobelTexelSize, fboTexelX * fboTexelScale, fboTexelY * fboTexelScale)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                    // PASS 4: FBO 1 + FBO 2 + OES -> Window EGLSurface (Quantized Color Banding + Comic Ink Composite)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    GLES20.glViewport(0, 0, out.size.width, out.size.height)
                    GLES20.glUseProgram(progComicComposite)
                    bindQuadAttributes(locCompAPos, locCompATex)

                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, comicFboTexIds[1])
                    GLES20.glUniform1i(locCompSmooth, 0)

                    GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, comicFboTexIds[2])
                    GLES20.glUniform1i(locCompEdge, 1)

                    GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                    GLES20.glUniform1i(locCompOes, 2)

                    GLES20.glUniformMatrix4fv(locCompMvp, 1, false, mvpMatrix, 0)
                    GLES20.glUniformMatrix4fv(locCompTexMtx, 1, false, holderTexMatrix, 0)
                    GLES20.glUniform1i(locCompMode, comicMode)
                    GLES20.glUniform1f(locCompEffInt, comicIntensity)
                    GLES20.glUniform1f(locCompHtDen, halftoneDensity)
                    GLES20.glUniform1f(locCompHtDot, halftoneDotSize)
                    GLES20.glUniform1f(locCompNight, if (nightBoost) 1f else 0f)
                    GLES20.glUniform3f(locCompAdj, briVal, conVal, satVal)
                    GLES20.glUniform2f(locCompRes, comicFboW.toFloat(), comicFboH.toFloat())
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                } else {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    GLES20.glViewport(0, 0, out.size.width, out.size.height)

                    GLES20.glUseProgram(glProgram)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                    if (locMainSTex >= 0) GLES20.glUniform1i(locMainSTex, 0)
                    bindQuadAttributes(locMainAPos, locMainATex)

                    GLES20.glUniformMatrix4fv(locMainMvp, 1, false, mvpMatrix, 0)
                    GLES20.glUniformMatrix4fv(locMainTexMtx, 1, false, holderTexMatrix, 0)
                    GLES20.glUniform1i(locMainFilterMode, filterCode)
                    GLES20.glUniform1i(locMainEffectMode, effectCode)
                    GLES20.glUniform1f(locMainEffectInt, activeEffectIntensity)
                    GLES20.glUniform3f(locMainAdj, briVal, conVal, satVal)
                    GLES20.glUniform1f(locMainNight, if (nightBoost) 1f else 0f)
                    GLES20.glUniform1f(locMainTime, uTimeSec)
                    GLES20.glUniform2f(
                        locMainTexelSize,
                        1f / inputWidth.toFloat(),
                        1f / inputHeight.toFloat()
                    )
                    GLES20.glUniform3f(
                        locMainMotion,
                        motionBlurDirX,
                        motionBlurDirY,
                        motionBlurMagnitude
                    )
                    if (locMainExtraFlags >= 0) {
                        GLES20.glUniform3f(
                            locMainExtraFlags,
                            if (extraFilmGrainFlag) 1f else 0f,
                            if (extraVignetteFlag) 1f else 0f,
                            if (extraCineFlareFlag) 1f else 0f
                        )
                    }
                    if (locMainUseColorMat >= 0) GLES20.glUniform1f(locMainUseColorMat, if (useMatNow) 1f else 0f)
                    if (useMatNow) {
                        if (locMainColorMat >= 0) GLES20.glUniformMatrix3fv(locMainColorMat, 1, false, glColorMat3Buf, 0)
                        if (locMainColorOff >= 0) GLES20.glUniform3f(locMainColorOff, glColorOff3Buf[0], glColorOff3Buf[1], glColorOff3Buf[2])
                    }
                    if (locMainDeSqueeze >= 0) GLES20.glUniform1f(locMainDeSqueeze, deSqueezeFactor)
                    if (locMainCustomFilter >= 0) {
                        if (customFilterEnabled && !useMatNow) {
                            GLES20.glUniform4f(
                                locMainCustomFilter,
                                customFilterBri,
                                customFilterCon,
                                if (customFilterGray) 0f else customFilterSat,
                                1f
                            )
                        } else {
                            GLES20.glUniform4f(locMainCustomFilter, 0f, 1f, 1f, 0f)
                        }
                    }

                    // Upload 12-control Pro Filter Lab uniforms + shared Base Film Stock Profile (1:1 parity with Photo capture)
                    val baseProfile = ProGpuPhotoRenderer.resolveSharedFilmProfile(labFilterId)
                    val baseIntNorm = labFilterIntensity / 100f
                    val labBriNorm = labBrightness / 220f
                    val labConNorm = if (labContrast >= 0) 1f + labContrast / 125f else 1f + labContrast / 185f
                    val labSatNorm = labSaturation / 100f
                    val labTempNorm = labTemperature / 100f
                    val labTintNorm = labTint / 100f
                    val labHighNorm = labHighlights / 100f
                    val labShadNorm = labShadows / 100f
                    val labSharpNorm = labSharpness / 100f
                    val labFadeNorm = (labFade / 100f) * 0.16f
                    val labVigNorm = ((labVignette / 100f) * 0.82f + baseProfile.vignetteBoost * baseIntNorm).coerceIn(0f, 0.92f)
                    val labGrainNorm = ((labGrain / 100f) * 0.28f + baseProfile.grainBoost * baseIntNorm).coerceIn(0f, 0.45f)

                    if (locMainLabTone >= 0) {
                        GLES20.glUniform4f(locMainLabTone, baseIntNorm, labConNorm, labHighNorm, labShadNorm)
                    }
                    if (locMainLabColor >= 0) {
                        GLES20.glUniform4f(locMainLabColor, labSatNorm, labTempNorm, labTintNorm, labFadeNorm)
                    }
                    if (locMainLabFinish >= 0) {
                        GLES20.glUniform4f(locMainLabFinish, labSharpNorm, labVigNorm, labGrainNorm, labBriNorm)
                    }
                    if (locMainBaseCurve >= 0) {
                        GLES20.glUniform4f(
                            locMainBaseCurve,
                            baseProfile.toeLift,
                            baseProfile.sContrast,
                            baseProfile.shoulderSoft,
                            if (baseProfile.isMono) 0f else baseProfile.saturation
                        )
                    }
                    if (locMainBaseShadow >= 0) {
                        GLES20.glUniform3f(locMainBaseShadow, baseProfile.shadowR, baseProfile.shadowG, baseProfile.shadowB)
                    }
                    if (locMainBaseMid >= 0) {
                        GLES20.glUniform3f(locMainBaseMid, baseProfile.midR, baseProfile.midG, baseProfile.midB)
                    }
                    if (locMainBaseHigh >= 0) {
                        GLES20.glUniform3f(locMainBaseHigh, baseProfile.highR, baseProfile.highG, baseProfile.highB)
                    }
                    if (locMainBaseFlags >= 0) {
                        GLES20.glUniform4f(
                            locMainBaseFlags,
                            if (baseProfile.isMono) 1f else 0f,
                            baseProfile.skinProtect,
                            if (baseProfile.id != 0) 1f else 0f,
                            if (labCompareBypass) 1f else 0f
                        )
                    }
                    if (locMainStyleParams >= 0) {
                        GLES20.glUniform4f(
                            locMainStyleParams,
                            glStyleParamsBuf[0],
                            glStyleParamsBuf[1],
                            glStyleParamsBuf[2],
                            glStyleParamsBuf[3]
                        )
                    }
                    if (locMainAtmosMode >= 0) {
                        GLES20.glUniform1i(locMainAtmosMode, atmosNow)
                    }
                    if (locMainAtmosParams >= 0) {
                        GLES20.glUniform4f(
                            locMainAtmosParams,
                            glAtmosParamsBuf[0],
                            glAtmosParamsBuf[1],
                            glAtmosParamsBuf[2],
                            glAtmosParamsBuf[3]
                        )
                    }
                    if (locMainBeautyMode >= 0) {
                        GLES20.glUniform1i(locMainBeautyMode, beautyNow)
                    }
                    if (locMainBeautyParams >= 0) {
                        GLES20.glUniform4f(
                            locMainBeautyParams,
                            glBeautyParamsBuf[0],
                            glBeautyParamsBuf[1],
                            glBeautyParamsBuf[2],
                            glBeautyParamsBuf[3]
                        )
                    }
                    if (locMainVideoFlags >= 0) {
                        GLES20.glUniform2f(
                            locMainVideoFlags,
                            if (isVideoModeActive || isVideoCaptureTarget) 1f else 0f,
                            thermalEffectScale
                        )
                    }

                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                }

                // Alpha-composite AR Text, AR Lens, Date Stamp & Studio Watermark overlay ONLY onto VideoCapture surfaces
                // (Preview already displays ARFaceOverlayView & ProOverlayView upright on screen, so drawing on PREVIEW would duplicate!)
                if (isVideoCaptureTarget && hasOverlayTexture && progOverlay != 0 && overlayTextureId != 0) {
                    val rotMode = if (out.size.width > out.size.height && overlayBmpWidth > 0 && overlayBmpWidth < overlayBmpHeight) {
                        if (overlayIsFrontCamera) 3 else 1
                    } else {
                        0
                    }
                    GLES20.glEnable(GLES20.GL_BLEND)
                    GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                    GLES20.glUseProgram(progOverlay)
                    bindQuadAttributes(locOvlAPos, locOvlATex)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
                    GLES20.glUniform1i(locOvlTex, 0)
                    if (locOvlRot >= 0) GLES20.glUniform1i(locOvlRot, rotMode)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GLES20.glDisable(GLES20.GL_BLEND)
                }

                val outPtsNs = if (isVideoCaptureTarget && isTimeLapseVideoEffect) encodedVideoPtsNs else timestampNs
                EGLExt.eglPresentationTimeANDROID(eglDisplay, holder.eglSurface, outPtsNs)
                val swapped = EGL14.eglSwapBuffers(eglDisplay, holder.eglSurface)
                if (swapped && isVideoCaptureTarget) {
                    videoCaptureFramesRendered.incrementAndGet()
                }
                } catch (surfErr: Throwable) {
                    Log.w(TAG, "Surface render error (target=${out.targets}): ${surfErr.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Frame render error: ${e.message}", e)
        }
    }

    private fun bindQuadAttributes(aPos: Int, aTex: Int) {
        quadBuffer.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        GLES20.glEnableVertexAttribArray(aPos)
        quadBuffer.position(2)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        GLES20.glEnableVertexAttribArray(aTex)
    }

    fun release() {
        glExecutor.execute {
            released = true
            for (holder in outputSurfaces.toList()) {
                if (holder.eglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglDestroySurface(eglDisplay, holder.eglSurface)
                }
                holder.surfaceOutput.close()
            }
            outputSurfaces.clear()
            activeSurfaceTexture?.release()
            activeSurfaceTexture = null
            destroyComicFbos()
            if (oesTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                oesTextureId = 0
            }
            if (overlayTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(overlayTextureId), 0)
                overlayTextureId = 0
            }
            synchronized(overlayLock) {
                pendingOverlayBitmap = null
                hasOverlayTexture = false
            }
            if (glProgram != 0) { GLES20.glDeleteProgram(glProgram); glProgram = 0 }
            if (progOesBilatH != 0) { GLES20.glDeleteProgram(progOesBilatH); progOesBilatH = 0 }
            if (progBilatV != 0) { GLES20.glDeleteProgram(progBilatV); progBilatV = 0 }
            if (progSobelEdge != 0) { GLES20.glDeleteProgram(progSobelEdge); progSobelEdge = 0 }
            if (progComicComposite != 0) { GLES20.glDeleteProgram(progComicComposite); progComicComposite = 0 }
            if (progOverlay != 0) { GLES20.glDeleteProgram(progOverlay); progOverlay = 0 }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbufferSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
                eglContext = EGL14.EGL_NO_CONTEXT
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            glThread.quitSafely()
        }
    }

    /**
     * Hardware-Accelerated OpenGL ES MP4 Effect Baker (100% HAL-independent fallback):
     * Decodes a recorded raw MP4 via MediaCodec -> OES SurfaceTexture -> exact BinduX GPU Fragment Shader
     * (all 38 creative styles, Filter Lab 12 controls, Lights, Nature, Beauty, Night Boost, Watermark)
     * -> Hardware H.264 MediaCodec InputSurface -> MediaMuxer (with lossless original audio & rotation hint).
     */
    fun transcodeVideoWithActiveEffects(inputFile: File, outputFile: File): Boolean {
        if (!inputFile.exists() || inputFile.length() < 1024L) return false

        // Snapshot all active GPU shader parameters cleanly on entry (thread-safe, isolated from live preview thread)
        val snapFilterCode = mapFilterCode(activePreset)
        val snapEffectId = activeEffectId
        val snapEffectCode = mapEffectCode(snapEffectId)
        val snapEffectInt = activeEffectIntensity
        val snapBriVal = brightnessPct / 100f * 0.45f
        val snapConVal = if (contrastPct >= 0) 1f + contrastPct / 100f else 1f + contrastPct / 200f
        val snapSatVal = (1f + saturationPct / 100f).coerceIn(0f, 2.5f)
        val snapNight = nightBoost
        val snapDeSqueeze = deSqueezeFactor
        val snapFilmGrain = extraFilmGrainFlag
        val snapVignette = extraVignetteFlag
        val snapCineFlare = extraCineFlareFlag
        val snapCustomEnabled = customFilterEnabled
        val snapCustomBri = customFilterBri
        val snapCustomCon = customFilterCon
        val snapCustomSat = customFilterSat
        val snapCustomGray = customFilterGray
        val snapLabFilterId = labFilterId
        val snapLabFilterInt = labFilterIntensity
        val snapLabBri = labBrightness
        val snapLabCon = labContrast
        val snapLabSat = labSaturation
        val snapLabTemp = labTemperature
        val snapLabTint = labTint
        val snapLabHigh = labHighlights
        val snapLabShad = labShadows
        val snapLabSharp = labSharpness
        val snapLabFade = labFade
        val snapLabVig = labVignette
        val snapLabGrain = labGrain
        val snapCompareBypass = labCompareBypass
        val snapThermalScale = thermalEffectScale

        val snapStyleParams = FloatArray(4)
        val snapAtmosParams = FloatArray(4)
        val snapBeautyParams = FloatArray(4)
        var snapAtmosCode = 0
        var snapBeautyCode = 0
        synchronized(stackedEffectsLock) {
            System.arraycopy(styleParamsNorm, 0, snapStyleParams, 0, 4)
            System.arraycopy(atmosParamsNorm, 0, snapAtmosParams, 0, 4)
            System.arraycopy(beautyParamsNorm, 0, snapBeautyParams, 0, 4)
            snapAtmosCode = atmosModeCode
            snapBeautyCode = beautyModeCode
        }
        var snapUseMat = false
        val snapMat3 = FloatArray(9)
        val snapOff3 = FloatArray(3)
        synchronized(colorMatrixLock) {
            snapUseMat = useExactColorMatrix
            if (snapUseMat) {
                System.arraycopy(exactColorMat3, 0, snapMat3, 0, 9)
                System.arraycopy(exactColorOff3, 0, snapOff3, 0, 3)
            }
        }
        val snapOverlayBmp: Bitmap? = synchronized(overlayLock) {
            val bmp = pendingOverlayBitmap
            if (bmp != null && !bmp.isRecycled) {
                try { bmp.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null }
            } else {
                null
            }
        }
        val snapOverlayFront = overlayIsFrontCamera

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var encoderInputSurface: Surface? = null
        var decoderSurface: Surface? = null
        var decoderSurfaceTexture: SurfaceTexture? = null
        var syncThread: HandlerThread? = null

        var tDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var tContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var tSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var tProgram = 0
        var tOvlProgram = 0
        var tOesTex = 0
        var tOvlTex = 0
        var encodedFrameCount = 0

        try {
            extractor.setDataSource(inputFile.absolutePath)
            var videoTrackIndex = -1
            var audioTrackIndex = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") && videoTrackIndex < 0) {
                    videoTrackIndex = i
                    videoFormat = fmt
                } else if (mime.startsWith("audio/") && audioTrackIndex < 0) {
                    audioTrackIndex = i
                    audioFormat = fmt
                }
            }
            if (videoTrackIndex < 0 || videoFormat == null) return false

            var rotationDeg = 0
            try {
                if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    rotationDeg = videoFormat.getInteger(MediaFormat.KEY_ROTATION)
                }
            } catch (_: Throwable) {}
            if (rotationDeg == 0) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(inputFile.absolutePath)
                    rotationDeg = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                } catch (_: Throwable) {
                } finally {
                    try { mmr.release() } catch (_: Throwable) {}
                }
            }

            val rawW = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val rawH = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val encW = (rawW and 1.inv()).coerceAtLeast(16)
            val encH = (rawH and 1.inv()).coerceAtLeast(16)
            // Clear KEY_ROTATION on decoder format so Android 10-15 MediaCodec does not double-rotate
            // decoded SurfaceTexture buffers before MediaMuxer applies setOrientationHint(rotationDeg)
            try {
                if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    videoFormat.setInteger(MediaFormat.KEY_ROTATION, 0)
                }
            } catch (_: Throwable) {}
            val fps = try {
                if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(15, 60)
                } else 30
            } catch (_: Throwable) { 30 }
            val bitrate = (encW.toLong() * encH.toLong() * 6L).coerceIn(4_500_000L, 16_000_000L).toInt()

            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val activeEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder = activeEncoder
            activeEncoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encSurf = activeEncoder.createInputSurface()
            encoderInputSurface = encSurf
            activeEncoder.start()

            // Dedicated EGL14 context bound directly to MediaCodec's H.264 hardware encoder InputSurface
            tDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val eglVer = IntArray(2)
            EGL14.eglInitialize(tDisplay, eglVer, 0, eglVer, 1)
            val cfgAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val cfgFallback = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val nCfgs = IntArray(1)
            if (!EGL14.eglChooseConfig(tDisplay, cfgAttribs, 0, cfgs, 0, 1, nCfgs, 0) || nCfgs[0] <= 0) {
                EGL14.eglChooseConfig(tDisplay, cfgFallback, 0, cfgs, 0, 1, nCfgs, 0)
            }
            val chosenCfg = cfgs[0] ?: return false
            tContext = EGL14.eglCreateContext(
                tDisplay, chosenCfg, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            tSurface = EGL14.eglCreateWindowSurface(tDisplay, chosenCfg, encSurf, intArrayOf(EGL14.EGL_NONE), 0)
            if (tSurface == null || tSurface == EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(tDisplay, tSurface, tSurface, tContext)) return false

            tProgram = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            val locAPos = GLES20.glGetAttribLocation(tProgram, "aPosition")
            val locATex = GLES20.glGetAttribLocation(tProgram, "aTexCoord")
            val locSTex = GLES20.glGetUniformLocation(tProgram, "sTexture")
            val locMvp = GLES20.glGetUniformLocation(tProgram, "uMvpMatrix")
            val locTexMtx = GLES20.glGetUniformLocation(tProgram, "uTexMatrix")
            val locFilterMode = GLES20.glGetUniformLocation(tProgram, "uFilterMode")
            val locEffectMode = GLES20.glGetUniformLocation(tProgram, "uEffectMode")
            val locEffectInt = GLES20.glGetUniformLocation(tProgram, "uEffectIntensity")
            val locAdj = GLES20.glGetUniformLocation(tProgram, "uAdjustments")
            val locNight = GLES20.glGetUniformLocation(tProgram, "uNightBoost")
            val locTime = GLES20.glGetUniformLocation(tProgram, "uTime")
            val locTexelSize = GLES20.glGetUniformLocation(tProgram, "uTexelSize")
            val locMotion = GLES20.glGetUniformLocation(tProgram, "uMotionVector")
            val locExtraFlags = GLES20.glGetUniformLocation(tProgram, "uExtraFlags")
            val locCustomFilter = GLES20.glGetUniformLocation(tProgram, "uCustomFilter")
            val locColorMat = GLES20.glGetUniformLocation(tProgram, "uColorMat")
            val locColorOff = GLES20.glGetUniformLocation(tProgram, "uColorOff")
            val locUseColorMat = GLES20.glGetUniformLocation(tProgram, "uUseColorMat")
            val locDeSqueeze = GLES20.glGetUniformLocation(tProgram, "uDeSqueeze")
            val locLabTone = GLES20.glGetUniformLocation(tProgram, "uLabTone")
            val locLabColor = GLES20.glGetUniformLocation(tProgram, "uLabColor")
            val locLabFinish = GLES20.glGetUniformLocation(tProgram, "uLabFinish")
            val locBaseCurve = GLES20.glGetUniformLocation(tProgram, "uBaseCurve")
            val locBaseShadow = GLES20.glGetUniformLocation(tProgram, "uBaseShadow")
            val locBaseMid = GLES20.glGetUniformLocation(tProgram, "uBaseMid")
            val locBaseHigh = GLES20.glGetUniformLocation(tProgram, "uBaseHigh")
            val locBaseFlags = GLES20.glGetUniformLocation(tProgram, "uBaseFlags")
            val locStyleParams = GLES20.glGetUniformLocation(tProgram, "uStyleParams")
            val locAtmosMode = GLES20.glGetUniformLocation(tProgram, "uAtmosMode")
            val locAtmosParams = GLES20.glGetUniformLocation(tProgram, "uAtmosParams")
            val locBeautyMode = GLES20.glGetUniformLocation(tProgram, "uBeautyMode")
            val locBeautyParams = GLES20.glGetUniformLocation(tProgram, "uBeautyParams")
            val locVideoFlags = GLES20.glGetUniformLocation(tProgram, "uVideoFlags")

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            tOesTex = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tOesTex)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            var tOvlAPos = -1
            var tOvlATex = -1
            var tOvlTexLoc = -1
            var tOvlRotLoc = -1
            val activeOvlBmp = snapOverlayBmp
            if (activeOvlBmp != null) {
                tOvlProgram = createProgram(OVERLAY_VERTEX_SHADER, OVERLAY_FRAGMENT_SHADER)
                tOvlAPos = GLES20.glGetAttribLocation(tOvlProgram, "aPosition")
                tOvlATex = GLES20.glGetAttribLocation(tOvlProgram, "aTexCoord")
                tOvlTexLoc = GLES20.glGetUniformLocation(tOvlProgram, "uOverlayTex")
                tOvlRotLoc = GLES20.glGetUniformLocation(tOvlProgram, "uOverlayRot")
                val ovlArr = IntArray(1)
                GLES20.glGenTextures(1, ovlArr, 0)
                tOvlTex = ovlArr[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tOvlTex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, activeOvlBmp, 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            }

            val localQuad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
                ))
                position(0)
            }

            val frameSyncLock = Object()
            var frameAvailable = false
            val activeSyncThread = HandlerThread("BinduXVideoFxSync").apply { start() }
            syncThread = activeSyncThread
            val syncHandler = Handler(activeSyncThread.looper)
            val activeSt = SurfaceTexture(tOesTex).apply {
                setOnFrameAvailableListener({
                    synchronized(frameSyncLock) {
                        frameAvailable = true
                        frameSyncLock.notifyAll()
                    }
                }, syncHandler)
            }
            decoderSurfaceTexture = activeSt
            val decSurf = Surface(activeSt)
            decoderSurface = decSurf

            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME) ?: return false
            val activeDecoder = MediaCodec.createDecoderByType(videoMime)
            decoder = activeDecoder
            activeDecoder.configure(videoFormat, decSurf, null, 0)
            activeDecoder.start()

            extractor.selectTrack(videoTrackIndex)
            val activeMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = activeMuxer
            var muxerVideoTrack = -1
            var muxerAudioTrack = -1

            val baseProfile = ProGpuPhotoRenderer.resolveSharedFilmProfile(snapLabFilterId)
            val baseIntNorm = snapLabFilterInt / 100f
            val labBriNorm = snapLabBri / 220f
            val labConNorm = if (snapLabCon >= 0) 1f + snapLabCon / 125f else 1f + snapLabCon / 185f
            val labSatNorm = snapLabSat / 100f
            val labTempNorm = snapLabTemp / 100f
            val labTintNorm = snapLabTint / 100f
            val labHighNorm = snapLabHigh / 100f
            val labShadNorm = snapLabShad / 100f
            val labSharpNorm = snapLabSharp / 100f
            val labFadeNorm = (snapLabFade / 100f) * 0.16f
            val labVigNorm = ((snapLabVig / 100f) * 0.82f + baseProfile.vignetteBoost * baseIntNorm).coerceIn(0f, 0.92f)
            val labGrainNorm = ((snapLabGrain / 100f) * 0.28f + baseProfile.grainBoost * baseIntNorm).coerceIn(0f, 0.45f)

            val frameMvp = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
            val localTexMatrix = FloatArray(16)
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val snapMotionX = if (Math.abs(motionBlurDirX) + Math.abs(motionBlurDirY) > 0.05f) motionBlurDirX else 0.85f
            val snapMotionY = if (Math.abs(motionBlurDirX) + Math.abs(motionBlurDirY) > 0.05f) motionBlurDirY else 0.25f
            val snapMotionMag = if (motionBlurMagnitude > 0.05f) motionBlurMagnitude else 0.72f
            val isStopMotion = (snapEffectCode == 37)
            val isTimeLapseFx = (snapEffectId == "time_lapse" || snapEffectId == "hyperlapse")
            val timeLapseStepUs = if (snapEffectId == "time_lapse") 400_000L else 166_000L
            var lastEmittedSrcPtsUs = -1L
            var compressedOutPtsUs = 0L

            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var eosSignaledToEncoder = false
            var firstPtsUs = -1L

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream && !eosSignaledToEncoder) {
                    eosSignaledToEncoder = true
                    activeEncoder.signalEndOfInputStream()
                }
                var emptyPolls = 0
                while (true) {
                    val outIdx = activeEncoder.dequeueOutputBuffer(encInfo, if (endOfStream) 10_000L else 0L)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!endOfStream) break
                        emptyPolls++
                        if (emptyPolls > 250) {
                            encoderDone = true
                            break
                        }
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxerVideoTrack = activeMuxer.addTrack(activeEncoder.outputFormat)
                            if (audioFormat != null && !isTimeLapseFx) {
                                muxerAudioTrack = try { activeMuxer.addTrack(audioFormat) } catch (_: Throwable) { -1 }
                            }
                            if (rotationDeg == 90 || rotationDeg == 180 || rotationDeg == 270) {
                                activeMuxer.setOrientationHint(rotationDeg)
                            }
                            activeMuxer.start()
                            muxerStarted = true
                        }
                    } else if (outIdx >= 0) {
                        emptyPolls = 0
                        val encBuf = activeEncoder.getOutputBuffer(outIdx)
                        if (encBuf != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted && muxerVideoTrack >= 0) {
                            encBuf.position(encInfo.offset)
                            encBuf.limit(encInfo.offset + encInfo.size)
                            activeMuxer.writeSampleData(muxerVideoTrack, encBuf, encInfo)
                            encodedFrameCount++
                        }
                        val isEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        activeEncoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) {
                            encoderDone = true
                            break
                        }
                    }
                }
            }

            while (!encoderDone) {
                if (!inputDone) {
                    val inIdx = activeDecoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = activeDecoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                activeDecoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val ptsUs = extractor.sampleTime
                                val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                activeDecoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, flags)
                                extractor.advance()
                            }
                        }
                    }
                }

                if (!decoderDone) {
                    val decIdx = activeDecoder.dequeueOutputBuffer(decInfo, 10_000L)
                    if (decIdx >= 0) {
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val doRender = decInfo.size > 0 && !isEos
                        synchronized(frameSyncLock) { frameAvailable = false }
                        activeDecoder.releaseOutputBuffer(decIdx, doRender)
                        if (doRender) {
                            synchronized(frameSyncLock) {
                                val deadline = System.currentTimeMillis() + 600L
                                while (!frameAvailable && System.currentTimeMillis() < deadline) {
                                    frameSyncLock.wait(100L)
                                }
                            }
                            if (frameAvailable) {
                                if (firstPtsUs < 0L) firstPtsUs = decInfo.presentationTimeUs
                                val relPtsUs = (decInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                                val relTimeSec = relPtsUs / 1_000_000f
                                activeSt.updateTexImage()
                                activeSt.getTransformMatrix(localTexMatrix)

                                // Honor Time-Lapse / Hyperlapse speed compression and Stop-Motion 7fps cadence
                                if (isTimeLapseFx) {
                                    if (lastEmittedSrcPtsUs >= 0L && (relPtsUs - lastEmittedSrcPtsUs) < timeLapseStepUs) {
                                        drainEncoder(false)
                                        continue
                                    }
                                    lastEmittedSrcPtsUs = relPtsUs
                                } else if (isStopMotion) {
                                    if (lastEmittedSrcPtsUs >= 0L && (relPtsUs - lastEmittedSrcPtsUs) < 140_000L) {
                                        drainEncoder(false)
                                        continue
                                    }
                                    lastEmittedSrcPtsUs = relPtsUs
                                }

                                val frameEffectZoom = when (snapEffectId) {
                                    "macro_focus" -> 1.14f + snapStyleParams[0] * 0.18f
                                    "action_stabilization" -> 1.15f
                                    "hyperlapse" -> 1.10f
                                    "dolly_zoom" -> {
                                        val pace = 1.0 + snapStyleParams[1] * 2.8
                                        val depth = 0.10f + snapStyleParams[0] * 0.32f
                                        1.0f + ((Math.sin(relTimeSec * pace) + 1.0) * 0.5).toFloat() * depth
                                    }
                                    else -> 1.0f
                                }
                                GyroStabilizer.buildMvpMatrix(
                                    outMatrix = frameMvp,
                                    surfaceWidth = encW,
                                    surfaceHeight = encH,
                                    enabled = frameEffectZoom > 1.001f,
                                    overscanZoom = frameEffectZoom,
                                    transXNorm = 0f,
                                    transYNorm = 0f,
                                    rollDeg = 0f
                                )

                                GLES20.glViewport(0, 0, encW, encH)
                                GLES20.glUseProgram(tProgram)
                                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tOesTex)
                                if (locSTex >= 0) GLES20.glUniform1i(locSTex, 0)
                                localQuad.position(0)
                                GLES20.glVertexAttribPointer(locAPos, 2, GLES20.GL_FLOAT, false, 16, localQuad)
                                GLES20.glEnableVertexAttribArray(locAPos)
                                localQuad.position(2)
                                GLES20.glVertexAttribPointer(locATex, 2, GLES20.GL_FLOAT, false, 16, localQuad)
                                GLES20.glEnableVertexAttribArray(locATex)

                                GLES20.glUniformMatrix4fv(locMvp, 1, false, frameMvp, 0)
                                GLES20.glUniformMatrix4fv(locTexMtx, 1, false, localTexMatrix, 0)
                                GLES20.glUniform1i(locFilterMode, snapFilterCode)
                                GLES20.glUniform1i(locEffectMode, snapEffectCode)
                                GLES20.glUniform1f(locEffectInt, snapEffectInt)
                                GLES20.glUniform3f(locAdj, snapBriVal, snapConVal, snapSatVal)
                                GLES20.glUniform1f(locNight, if (snapNight) 1f else 0f)
                                GLES20.glUniform1f(locTime, relTimeSec)
                                GLES20.glUniform2f(locTexelSize, 1f / encW.toFloat(), 1f / encH.toFloat())
                                GLES20.glUniform3f(locMotion, snapMotionX, snapMotionY, snapMotionMag)
                                if (locExtraFlags >= 0) {
                                    GLES20.glUniform3f(
                                        locExtraFlags,
                                        if (snapFilmGrain) 1f else 0f,
                                        if (snapVignette) 1f else 0f,
                                        if (snapCineFlare) 1f else 0f
                                    )
                                }
                                if (locUseColorMat >= 0) GLES20.glUniform1f(locUseColorMat, if (snapUseMat) 1f else 0f)
                                if (snapUseMat) {
                                    if (locColorMat >= 0) GLES20.glUniformMatrix3fv(locColorMat, 1, false, snapMat3, 0)
                                    if (locColorOff >= 0) GLES20.glUniform3f(locColorOff, snapOff3[0], snapOff3[1], snapOff3[2])
                                }
                                if (locDeSqueeze >= 0) GLES20.glUniform1f(locDeSqueeze, snapDeSqueeze)
                                if (locCustomFilter >= 0) {
                                    if (snapCustomEnabled && !snapUseMat) {
                                        GLES20.glUniform4f(locCustomFilter, snapCustomBri, snapCustomCon, if (snapCustomGray) 0f else snapCustomSat, 1f)
                                    } else {
                                        GLES20.glUniform4f(locCustomFilter, 0f, 1f, 1f, 0f)
                                    }
                                }
                                if (locLabTone >= 0) GLES20.glUniform4f(locLabTone, baseIntNorm, labConNorm, labHighNorm, labShadNorm)
                                if (locLabColor >= 0) GLES20.glUniform4f(locLabColor, labSatNorm, labTempNorm, labTintNorm, labFadeNorm)
                                if (locLabFinish >= 0) GLES20.glUniform4f(locLabFinish, labSharpNorm, labVigNorm, labGrainNorm, labBriNorm)
                                if (locBaseCurve >= 0) GLES20.glUniform4f(locBaseCurve, baseProfile.toeLift, baseProfile.sContrast, baseProfile.shoulderSoft, if (baseProfile.isMono) 0f else baseProfile.saturation)
                                if (locBaseShadow >= 0) GLES20.glUniform3f(locBaseShadow, baseProfile.shadowR, baseProfile.shadowG, baseProfile.shadowB)
                                if (locBaseMid >= 0) GLES20.glUniform3f(locBaseMid, baseProfile.midR, baseProfile.midG, baseProfile.midB)
                                if (locBaseHigh >= 0) GLES20.glUniform3f(locBaseHigh, baseProfile.highR, baseProfile.highG, baseProfile.highB)
                                if (locBaseFlags >= 0) GLES20.glUniform4f(locBaseFlags, if (baseProfile.isMono) 1f else 0f, baseProfile.skinProtect, if (baseProfile.id != 0) 1f else 0f, if (snapCompareBypass) 1f else 0f)
                                if (locStyleParams >= 0) GLES20.glUniform4f(locStyleParams, snapStyleParams[0], snapStyleParams[1], snapStyleParams[2], snapStyleParams[3])
                                if (locAtmosMode >= 0) GLES20.glUniform1i(locAtmosMode, snapAtmosCode)
                                if (locAtmosParams >= 0) GLES20.glUniform4f(locAtmosParams, snapAtmosParams[0], snapAtmosParams[1], snapAtmosParams[2], snapAtmosParams[3])
                                if (locBeautyMode >= 0) GLES20.glUniform1i(locBeautyMode, snapBeautyCode)
                                if (locBeautyParams >= 0) GLES20.glUniform4f(locBeautyParams, snapBeautyParams[0], snapBeautyParams[1], snapBeautyParams[2], snapBeautyParams[3])
                                if (locVideoFlags >= 0) GLES20.glUniform2f(locVideoFlags, 1f, snapThermalScale)

                                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                                if (tOvlProgram != 0 && tOvlTex != 0 && activeOvlBmp != null) {
                                    val rotMode = if (encW > encH && activeOvlBmp.width < activeOvlBmp.height) {
                                        if (snapOverlayFront) 3 else 1
                                    } else 0
                                    GLES20.glEnable(GLES20.GL_BLEND)
                                    GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                                    GLES20.glUseProgram(tOvlProgram)
                                    localQuad.position(0)
                                    GLES20.glVertexAttribPointer(tOvlAPos, 2, GLES20.GL_FLOAT, false, 16, localQuad)
                                    GLES20.glEnableVertexAttribArray(tOvlAPos)
                                    localQuad.position(2)
                                    GLES20.glVertexAttribPointer(tOvlATex, 2, GLES20.GL_FLOAT, false, 16, localQuad)
                                    GLES20.glEnableVertexAttribArray(tOvlATex)
                                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tOvlTex)
                                    if (tOvlTexLoc >= 0) GLES20.glUniform1i(tOvlTexLoc, 0)
                                    if (tOvlRotLoc >= 0) GLES20.glUniform1i(tOvlRotLoc, rotMode)
                                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                                    GLES20.glDisable(GLES20.GL_BLEND)
                                }

                                val outPtsNs = if (isTimeLapseFx) {
                                    val p = compressedOutPtsUs * 1000L
                                    compressedOutPtsUs += 33_333L
                                    p
                                } else {
                                    decInfo.presentationTimeUs * 1000L
                                }
                                EGLExt.eglPresentationTimeANDROID(tDisplay, tSurface, outPtsNs)
                                EGL14.eglSwapBuffers(tDisplay, tSurface)
                                drainEncoder(false)
                            }
                        }
                        if (isEos) {
                            decoderDone = true
                            drainEncoder(true)
                        }
                    } else if (decIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        drainEncoder(false)
                    }
                } else {
                    drainEncoder(true)
                }
            }

            // Losslessly copy original AAC audio track into the GPU-baked MP4
            if (muxerStarted && muxerAudioTrack >= 0 && audioTrackIndex >= 0) {
                val audioExtractor = MediaExtractor()
                try {
                    audioExtractor.setDataSource(inputFile.absolutePath)
                    audioExtractor.selectTrack(audioTrackIndex)
                    val audioBuf = ByteBuffer.allocateDirect(256 * 1024)
                    val audioInfo = MediaCodec.BufferInfo()
                    while (true) {
                        audioBuf.clear()
                        val sz = audioExtractor.readSampleData(audioBuf, 0)
                        if (sz < 0) break
                        audioInfo.offset = 0
                        audioInfo.size = sz
                        audioInfo.presentationTimeUs = audioExtractor.sampleTime.coerceAtLeast(0L)
                        audioInfo.flags = if ((audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        activeMuxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                        if (!audioExtractor.advance()) break
                    }
                } catch (audioErr: Throwable) {
                    Log.w(TAG, "Audio passthrough copy skipped: ${audioErr.message}")
                } finally {
                    try { audioExtractor.release() } catch (_: Throwable) {}
                }
            }

            return encodedFrameCount > 0 && outputFile.exists() && outputFile.length() > 2048L
        } catch (t: Throwable) {
            Log.e(TAG, "GPU video effect transcode error: ${t.message}", t)
            return false
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
            try { decoderSurface?.release() } catch (_: Throwable) {}
            try { decoderSurfaceTexture?.release() } catch (_: Throwable) {}
            try { encoderInputSurface?.release() } catch (_: Throwable) {}
            try { syncThread?.quitSafely() } catch (_: Throwable) {}
            try { snapOverlayBmp?.let { if (!it.isRecycled) it.recycle() } } catch (_: Throwable) {}
            if (tDisplay != EGL14.EGL_NO_DISPLAY) {
                try {
                    if (tOesTex != 0) GLES20.glDeleteTextures(1, intArrayOf(tOesTex), 0)
                    if (tOvlTex != 0) GLES20.glDeleteTextures(1, intArrayOf(tOvlTex), 0)
                    if (tProgram != 0) GLES20.glDeleteProgram(tProgram)
                    if (tOvlProgram != 0) GLES20.glDeleteProgram(tOvlProgram)
                    EGL14.eglMakeCurrent(tDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (tSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(tDisplay, tSurface)
                    if (tContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(tDisplay, tContext)
                    EGL14.eglReleaseThread()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun mapFilterCode(preset: FilterManager.FilterPreset): Int = when (preset) {
        FilterManager.FilterPreset.NORMAL -> 0
        FilterManager.FilterPreset.BLACK_AND_WHITE,
        FilterManager.FilterPreset.CLASSIC_MONO,
        FilterManager.FilterPreset.HIGH_CONTRAST_NOIR,
        FilterManager.FilterPreset.ILFORD_GRAIN,
        FilterManager.FilterPreset.SILVER_GELATIN,
        FilterManager.FilterPreset.NOIR_CONTRAST,
        FilterManager.FilterPreset.LUT_NOIR_CINEMA -> 1
        FilterManager.FilterPreset.VINTAGE,
        FilterManager.FilterPreset.ANTIQUE_SEPIA,
        FilterManager.FilterPreset.GOLDEN_NOSTALGIA,
        FilterManager.FilterPreset.PORTRA_400,
        FilterManager.FilterPreset.SUNSET_WARMTH,
        FilterManager.FilterPreset.SUPER8_VINTAGE,
        FilterManager.FilterPreset.LUT_WARM_DOCUMENTARY -> 2
        FilterManager.FilterPreset.CINEMATIC,
        FilterManager.FilterPreset.LUT_TEAL_ORANGE,
        FilterManager.FilterPreset.TEAL_ORANGE -> 3
        FilterManager.FilterPreset.CYBERPUNK,
        FilterManager.FilterPreset.LUT_MIDNIGHT_NEON -> 4
        FilterManager.FilterPreset.HDR,
        FilterManager.FilterPreset.VELVIA_LANDSCAPE,
        FilterManager.FilterPreset.LUT_REC709,
        FilterManager.FilterPreset.LUT_BLEACH_BYPASS -> 5
        FilterManager.FilterPreset.LUT_FLAT_LOG,
        FilterManager.FilterPreset.LUT_MATTE_CINEMA,
        FilterManager.FilterPreset.FUJI_400H,
        FilterManager.FilterPreset.PASTEL_DREAM -> 6
        FilterManager.FilterPreset.COMIC_BOOK -> 7
        FilterManager.FilterPreset.MATRIX_CODE -> 8
        FilterManager.FilterPreset.NORDIC_BLUE,
        FilterManager.FilterPreset.NORDIC_SLATE,
        FilterManager.FilterPreset.ARCTIC_MIST,
        FilterManager.FilterPreset.LUT_ANAMORPHIC_CYAN -> 9
        else -> 0
    }

    private fun mapEffectCode(effectId: String): Int = when (effectId) {
        "cel_shaded_studio", "comic_book" -> 1
        "graphic_novel_noir", "noir_graphic_novel" -> 2
        "manga_ink" -> 3
        "pop_art_print" -> 4
        "line_art_minimalist" -> 5
        "ligne_claire" -> 6
        "clay_vinyl_3d" -> 7
        "oil_canvas" -> 8
        "charcoal_sketch" -> 9
        "watercolor_wash" -> 10
        "pastel_chalk" -> 29
        "ink_and_line" -> 11
        "halftone_print" -> 12
        "cyanotype" -> 13
        "woodcut_engraving" -> 14
        "lithograph" -> 15
        "prism_refraction" -> 16
        "kaleidoscope" -> 17
        "solarize" -> 18
        "neon_edge" -> 19
        "thermal_vision" -> 20
        "vhs_tape" -> 21
        "crt_monitor" -> 22
        "super8_film", "vintage_super8", "film_16mm" -> 23
        "portrait_bokeh", "video_bokeh", "macro_focus", "dolly_zoom" -> 24
        "tilt_shift" -> 25
        "vignette" -> 26
        "soft_halation" -> 27
        "motion_blur" -> 28
        "double_exposure" -> 30
        "film_grain" -> 31
        "anamorphic_flare" -> 32
        "long_exposure" -> 33
        "light_painting" -> 34
        "star_trails" -> 35
        "panorama" -> 36
        "stop_motion" -> 37
        "instant_leak" -> 38
        else -> 0
    }

    private fun createProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            Log.e(TAG, "OpenGL program link failed: ${GLES20.glGetProgramInfoLog(prog)}")
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            Log.e(TAG, "OpenGL shader compile failed (type=$type): ${GLES20.glGetShaderInfoLog(shader)}")
        }
        return shader
    }

    companion object {
        private const val TAG = "OpenGLSurfaceProcessor"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
            void main() {
                gl_Position = uMvpMatrix * vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                vScreenUv = aTexCoord;
            }
        """

        private const val PASS_VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        private const val OES_BILAT_H_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            uniform int uFilterMode;
            uniform float uNightBoost;
            uniform vec2 uTexelStep;
            uniform mat3 uColorMat;
            uniform vec3 uColorOff;
            uniform float uUseColorMat;

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec3 sampleFiltered(vec2 uv) {
                vec3 col = texture2D(sTexture, clamp(uv, 0.0, 1.0)).rgb;
                if (uNightBoost > 0.5) {
                    col = pow(max(col, vec3(0.001)), vec3(0.62)) + vec3(0.03);
                }
                if (uUseColorMat > 0.5) {
                    col = clamp(uColorMat * col + uColorOff, 0.0, 1.0);
                } else if (uFilterMode == 1) {
                    float g = luma(col);
                    col = vec3((g - 0.5) * 1.28 + 0.5);
                } else if (uFilterMode == 2) {
                    float g = luma(col);
                    col = mix(col, vec3(g * 1.08 + 0.05, g * 0.94 + 0.02, g * 0.72), 0.72);
                } else if (uFilterMode == 3) {
                    col = vec3(col.r * 1.16, col.g * 1.02, col.b * 0.90 + 0.05);
                } else if (uFilterMode == 4) {
                    col = vec3(col.r * 1.24, col.g * 0.92, col.b * 1.32);
                } else if (uFilterMode == 5) {
                    col = (col - 0.5) * 1.22 + 0.5;
                } else if (uFilterMode == 6) {
                    col = col * 0.72 + 0.12;
                } else if (uFilterMode == 8) {
                    float gM = luma(col);
                    col = vec3(gM * 0.25, clamp(gM * 1.38 + 0.05, 0.0, 1.0), gM * 0.35);
                } else if (uFilterMode == 9) {
                    col = vec3(col.r * 0.88, col.g * 1.04, col.b * 1.28 + 0.04);
                }
                return col;
            }

            void main() {
                vec3 center = sampleFiltered(vTexCoord);
                vec3 acc = center * 0.22;
                float wSum = 0.22;
                for (int k = 1; k <= 4; k++) {
                    float fk = float(k);
                    float spatial = exp(-(fk * fk) / 10.5);
                    vec2 off = uTexelStep * fk;
                    vec3 s1 = sampleFiltered(vTexCoord + off);
                    vec3 d1 = s1 - center;
                    float w1 = spatial * exp(-dot(d1, d1) * 24.0);
                    acc += s1 * w1; wSum += w1;

                    vec3 s2 = sampleFiltered(vTexCoord - off);
                    vec3 d2 = s2 - center;
                    float w2 = spatial * exp(-dot(d2, d2) * 24.0);
                    acc += s2 * w2; wSum += w2;
                }
                gl_FragColor = vec4(acc / max(wSum, 0.001), 1.0);
            }
        """

        private const val BILAT_V_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture2D;
            uniform vec2 uTexelStep;

            void main() {
                vec3 center = texture2D(uTexture2D, clamp(vTexCoord, 0.0, 1.0)).rgb;
                vec3 acc = center * 0.22;
                float wSum = 0.22;
                for (int k = 1; k <= 4; k++) {
                    float fk = float(k);
                    float spatial = exp(-(fk * fk) / 10.5);
                    vec2 off = uTexelStep * fk;
                    vec3 s1 = texture2D(uTexture2D, clamp(vTexCoord + off, 0.0, 1.0)).rgb;
                    vec3 d1 = s1 - center;
                    float w1 = spatial * exp(-dot(d1, d1) * 24.0);
                    acc += s1 * w1; wSum += w1;

                    vec3 s2 = texture2D(uTexture2D, clamp(vTexCoord - off, 0.0, 1.0)).rgb;
                    vec3 d2 = s2 - center;
                    float w2 = spatial * exp(-dot(d2, d2) * 24.0);
                    acc += s2 * w2; wSum += w2;
                }
                gl_FragColor = vec4(acc / max(wSum, 0.001), 1.0);
            }
        """

        private const val SOBEL_2D_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture2D;
            uniform vec2 uTexelSize;

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec2 sobelAtScale(vec2 uv, vec2 o) {
                vec3 tl = texture2D(uTexture2D, clamp(uv + vec2(-o.x, -o.y), 0.0, 1.0)).rgb;
                vec3 tc = texture2D(uTexture2D, clamp(uv + vec2( 0.0, -o.y), 0.0, 1.0)).rgb;
                vec3 tr = texture2D(uTexture2D, clamp(uv + vec2( o.x, -o.y), 0.0, 1.0)).rgb;
                vec3 ml = texture2D(uTexture2D, clamp(uv + vec2(-o.x,  0.0), 0.0, 1.0)).rgb;
                vec3 mr = texture2D(uTexture2D, clamp(uv + vec2( o.x,  0.0), 0.0, 1.0)).rgb;
                vec3 bl = texture2D(uTexture2D, clamp(uv + vec2(-o.x,  o.y), 0.0, 1.0)).rgb;
                vec3 bc = texture2D(uTexture2D, clamp(uv + vec2( 0.0,  o.y), 0.0, 1.0)).rgb;
                vec3 br = texture2D(uTexture2D, clamp(uv + vec2( o.x,  o.y), 0.0, 1.0)).rgb;

                float gxL = (-luma(tl) - 2.0 * luma(ml) - luma(bl)) + (luma(tr) + 2.0 * luma(mr) + luma(br));
                float gyL = (-luma(tl) - 2.0 * luma(tc) - luma(tr)) + (luma(bl) + 2.0 * luma(bc) + luma(br));
                float lumEdge = sqrt(gxL * gxL + gyL * gyL) * 0.55;

                vec3 gxRGB = (-tl - 2.0 * ml - bl) + (tr + 2.0 * mr + br);
                vec3 gyRGB = (-tl - 2.0 * tc - tr) + (bl + 2.0 * bc + br);
                float vecEdge = sqrt(dot(gxRGB, gxRGB) * 0.36 + dot(gyRGB, gyRGB) * 0.36);
                return vec2(lumEdge, vecEdge);
            }

            void main() {
                vec2 fine = sobelAtScale(vTexCoord, uTexelSize * 1.15);
                vec2 wide = sobelAtScale(vTexCoord, uTexelSize * 2.15);
                float cFine = max(fine.x, fine.y);
                float cWide = max(wide.x, wide.y);
                float strength = max(cFine, cWide * 0.86);
                gl_FragColor = vec4(cFine, cWide, strength, 1.0);
            }
        """

        private const val COMIC_COMPOSITE_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
            uniform sampler2D uSmoothedTex;
            uniform sampler2D uEdgeTex;
            uniform samplerExternalOES sTexture;
            uniform int uComicMode;
            uniform float uEffectIntensity;
            uniform float uHalftoneDensity;
            uniform float uHalftoneDotSize;
            uniform float uNightBoost;
            uniform vec3 uAdjustments;
            uniform vec2 uResolution;

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            float quantizeStep(float val, float levels, float feather) {
                float s = clamp(val, 0.0, 1.0) * levels;
                float b = floor(s);
                float f = s - b;
                return clamp((b + smoothstep(0.5 - feather, 0.5 + feather, f)) / levels, 0.0, 1.0);
            }

            vec3 rgb2hsv(vec3 c) {
                vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
                vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
                vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
                float d = q.x - min(q.w, q.y);
                float e = 1.0e-5;
                return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
            }

            vec3 hsv2rgb(vec3 c) {
                vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
                vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
                return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
            }

            float halftoneDot(vec2 px, float darkness, float pitch, float dotSize) {
                vec2 rot = vec2(px.x * 0.7071 - px.y * 0.7071, px.x * 0.7071 + px.y * 0.7071) / pitch;
                vec2 cell = fract(rot) - 0.5;
                float rad = min(0.76, sqrt(clamp(darkness, 0.0, 1.0)) * 0.50 * clamp(dotSize, 0.25, 2.0));
                return 1.0 - smoothstep(rad - 0.08, rad + 0.08, length(cell));
            }

            void main() {
                vec2 uv = clamp(vScreenUv, 0.0, 1.0);
                vec3 sm = texture2D(uSmoothedTex, uv).rgb;
                float sobelMag = texture2D(uEdgeTex, uv).b;
                vec3 orig = texture2D(sTexture, clamp(vTexCoord, 0.0, 1.0)).rgb;
                if (uNightBoost > 0.5) {
                    orig = pow(max(orig, vec3(0.001)), vec3(0.62)) + vec3(0.03);
                }

                float lum = luma(sm);
                float thresh = (uComicMode == 2 || uComicMode == 4) ? 0.15 : 0.17;
                float inkMask = smoothstep(thresh, thresh + 0.13, sobelMag);
                vec2 px = uv * uResolution;
                float htDensity = clamp(uHalftoneDensity, 0.4, 2.2);
                float htDotSize = clamp(uHalftoneDotSize, 0.3, 1.8);

                vec3 comicRgb;
                if (uComicMode == 1) {
                    float shadow = 1.0 - smoothstep(0.21, 0.30, lum);
                    float mid = 1.0 - smoothstep(0.46, 0.62, lum);
                    float dot = halftoneDot(px, mid * (0.40 + 0.16 * htDensity), max(2.1, max(4.0, uResolution.x / 88.0) / htDensity), htDotSize);
                    float g = mix(0.99, mix(0.72, 0.09, dot), mid);
                    g = mix(g, 0.03, shadow);
                    comicRgb = vec3(mix(g, 0.02, inkMask));
                } else if (uComicMode == 2) {
                    float darkFill = 1.0 - smoothstep(0.11, 0.22, lum);
                    float tone = lum < 0.44 ? 0.54 : (lum < 0.68 ? 0.28 : 0.0);
                    float dot = halftoneDot(px, tone * (0.7 + 0.3 * htDensity), max(2.0, max(3.8, uResolution.x / 94.0) / htDensity), htDotSize) * 0.88;
                    float shade = max(inkMask, max(darkFill, dot));
                    comicRgb = mix(vec3(0.99, 0.985, 0.96), vec3(0.04, 0.045, 0.07), shade);
                } else if (uComicMode == 3) {
                    float chroma = max(max(sm.r, sm.g), sm.b) - min(min(sm.r, sm.g), sm.b);
                    float qLum = quantizeStep(lum, 3.0, 0.04);
                    vec3 basePop = qLum > 0.72 ? vec3(0.99, 0.95, 0.44)
                                 : (qLum < 0.24 ? vec3(0.06, 0.09, 0.25)
                                 : (chroma < 0.10 ? vec3(0.22, 0.74, 0.97)
                                 : (sm.r >= sm.g && sm.r >= sm.b
                                     ? (sm.r > sm.g + 0.14 ? vec3(0.94, 0.14, 0.24) : vec3(0.99, 0.75, 0.56))
                                     : (sm.b >= sm.r && sm.b >= sm.g ? vec3(0.14, 0.39, 0.92) : vec3(0.06, 0.72, 0.51)))));
                    float dot = halftoneDot(px, (lum < 0.68 ? 0.42 : 0.20) * (0.72 + 0.28 * htDensity), max(2.3, max(4.4, uResolution.x / 72.0) / htDensity), htDotSize);
                    vec3 shaded = mix(basePop, basePop * 0.72 + vec3(0.12, 0.02, 0.05), dot * 0.85);
                    comicRgb = mix(shaded, vec3(0.03, 0.03, 0.05), inkMask);
                } else if (uComicMode == 4) {
                    comicRgb = mix(vec3(0.99, 0.985, 0.96), vec3(0.04, 0.05, 0.08), inkMask);
                } else if (uComicMode == 5) {
                    vec3 hsv = rgb2hsv(sm);
                    float qVal = quantizeStep(hsv.z, 3.0, 0.045) * 0.78 + 0.20;
                    float qSat = clamp(hsv.y * 1.18, 0.0, 1.0);
                    vec3 flatCol = hsv2rgb(vec3(hsv.x, qSat, qVal));
                    comicRgb = mix(flatCol, vec3(0.065, 0.06, 0.055), inkMask * 0.94);
                } else {
                    vec3 hsv = rgb2hsv(sm);
                    float qVal = quantizeStep(hsv.z, 4.0, 0.045) * 0.88 + 0.10;
                    float qSat = clamp(quantizeStep(hsv.y, 4.0, 0.12) * 0.35 + hsv.y * 1.15, 0.0, 1.0);
                    float qHue = fract(floor(hsv.x * 18.0 + 0.5) / 18.0);
                    float crispHue = mix(hsv.x, qHue, 0.42);
                    vec3 banded = hsv2rgb(vec3(crispHue, qSat, qVal));

                    float shadowZone = 1.0 - smoothstep(0.18, 0.42, qVal);
                    float hiZone = smoothstep(0.80, 0.94, qVal);
                    banded *= mix(vec3(1.0), vec3(1.0, 0.972, 0.915), 0.65);
                    banded += vec3(-0.035 * shadowZone, -0.015 * shadowZone, 0.055 * shadowZone) + vec3(hiZone * 0.06);

                    // Luminance-channel newspaper comic-book halftone dot pattern overlay (clean bright highlights, crisp shadows)
                    float lumDensity = 1.0 - smoothstep(0.14, 0.82, lum);
                    float newsPitch = max(2.2, max(4.2, uResolution.x / 92.0) / htDensity);
                    float newsDot = halftoneDot(px, lumDensity * (0.46 + 0.16 * htDensity), newsPitch, htDotSize);
                    float dotLuminanceDrop = newsDot * (0.08 + 0.30 * lumDensity);
                    float bandedLum = max(0.001, luma(banded));
                    float targetLum = bandedLum * (1.0 - dotLuminanceDrop);
                    banded *= (targetLum / bandedLum);

                    comicRgb = mix(clamp(banded, 0.0, 1.0), vec3(0.03, 0.035, 0.065), inkMask);
                }

                vec3 color = mix(orig, comicRgb, clamp(uEffectIntensity, 0.0, 1.0));
                float gFinal = luma(color);
                color = mix(vec3(gFinal), color, uAdjustments.z);
                color = (color - 0.5) * uAdjustments.y + 0.5 + uAdjustments.x;
                gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
            }
        """

        private const val FRAGMENT_SHADER_PART1 = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
            uniform samplerExternalOES sTexture;
            uniform int uFilterMode;
            uniform int uEffectMode;
            uniform float uEffectIntensity;
            uniform vec3 uAdjustments;
            uniform float uNightBoost;
            uniform float uTime;
            uniform vec2 uTexelSize;
            uniform vec3 uMotionVector;
            uniform vec3 uExtraFlags;
            uniform vec4 uCustomFilter;
            uniform mat3 uColorMat;
            uniform vec3 uColorOff;
            uniform float uUseColorMat;
            uniform float uDeSqueeze;
            uniform vec4 uLabTone;      // filterIntensity(0..1), userCon, highlights(-1..1), shadows(-1..1)
            uniform vec4 uLabColor;     // userSat(0..2), temperature(-1..1), tint(-1..1), fade(0..0.16)
            uniform vec4 uLabFinish;    // sharpness(0..1), vignette(0..0.92), grain(0..0.45), brightness(-0.45..0.45)
            uniform vec4 uBaseCurve;    // base toeLift, sContrast, shoulderSoft, baseSat
            uniform vec3 uBaseShadow;
            uniform vec3 uBaseMid;
            uniform vec3 uBaseHigh;
            uniform vec4 uBaseFlags;    // isMono, skinProtect, hasBaseProfile, compareBypass
            uniform vec4 uStyleParams;  // Slot 1 STYLE p0..p3 normalized 0..1
            uniform int uAtmosMode;     // Slot 2 ATMOS: 1..5 Lights, 6..10 Nature
            uniform vec4 uAtmosParams;  // Slot 2 ATMOS p0..p3 normalized 0..1
            uniform int uBeautyMode;    // Slot 3 FACE: 1..4 Beauty
            uniform vec4 uBeautyParams; // Slot 3 FACE p0..p3 normalized 0..1
            uniform vec2 uVideoFlags;   // x: isVideo (animated grain/weather), y: thermalScale (0.35..1.0)

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec3 filmCurve(vec3 x, float toe, float con, float shoulder) {
                vec3 c = clamp(x, 0.0, 1.0);
                vec3 centered = c - 0.48;
                float damp = max(0.0, con - 1.0) * 0.55;
                vec3 s = clamp(0.48 + centered * con / (1.0 + abs(centered) * damp), 0.0, 1.0);
                vec3 softHi = s / (1.0 + shoulder * max(vec3(0.0), s - 0.55));
                softHi = softHi * (1.0 + shoulder * 0.45);
                return clamp(toe + softHi * (1.0 - toe), 0.0, 1.0);
            }

            vec3 biTap(vec2 uv, vec2 off, vec3 center, float spatialW, inout float wSum) {
                vec3 s = texture2D(sTexture, clamp(uv + off, 0.0, 1.0)).rgb;
                vec3 diff = s - center;
                // Anti-ISP perceptual bilateral kernel: flattens modern sensor sharpening & pores while locking real contours
                float dc2 = dot(diff * vec3(0.88, 1.12, 0.82), diff * vec3(0.88, 1.12, 0.82));
                float w = spatialW * exp(-dc2 * 11.5);
                wSum += w;
                return s * w;
            }

            vec3 smoothSample(vec2 uv, float spread) {
                vec2 o = uTexelSize * spread;
                vec2 o2 = o * 2.15;
                vec3 center = texture2D(sTexture, uv).rgb;
                vec3 acc = center * 1.15;
                float wSum = 1.15;
                // Inner 8-neighbor ring
                acc += biTap(uv, vec2(-o.x, -o.y), center, 0.85, wSum);
                acc += biTap(uv, vec2( 0.0, -o.y), center, 1.00, wSum);
                acc += biTap(uv, vec2( o.x, -o.y), center, 0.85, wSum);
                acc += biTap(uv, vec2(-o.x,  0.0), center, 1.00, wSum);
                acc += biTap(uv, vec2( o.x,  0.0), center, 1.00, wSum);
                acc += biTap(uv, vec2(-o.x,  o.y), center, 0.85, wSum);
                acc += biTap(uv, vec2( 0.0,  o.y), center, 1.00, wSum);
                acc += biTap(uv, vec2( o.x,  o.y), center, 0.85, wSum);
                // Outer 8-neighbor ring melts ISP micro-grain into studio cel planes
                acc += biTap(uv, vec2(-o2.x,  0.0), center, 0.62, wSum);
                acc += biTap(uv, vec2( o2.x,  0.0), center, 0.62, wSum);
                acc += biTap(uv, vec2( 0.0, -o2.y), center, 0.62, wSum);
                acc += biTap(uv, vec2( 0.0,  o2.y), center, 0.62, wSum);
                acc += biTap(uv, vec2(-o2.x, -o2.y), center, 0.44, wSum);
                acc += biTap(uv, vec2( o2.x, -o2.y), center, 0.44, wSum);
                acc += biTap(uv, vec2(-o2.x,  o2.y), center, 0.44, wSum);
                acc += biTap(uv, vec2( o2.x,  o2.y), center, 0.44, wSum);
                return acc / max(wSum, 0.001);
            }

            float xdogEdge(vec2 uv, float spread) {
                vec2 o = uTexelSize * spread;
                vec2 oWide = uTexelSize * (spread * 2.5);
                vec3 tl = texture2D(sTexture, clamp(uv + vec2(-o.x, -o.y), 0.0, 1.0)).rgb;
                vec3 tc = texture2D(sTexture, clamp(uv + vec2( 0.0, -o.y), 0.0, 1.0)).rgb;
                vec3 tr = texture2D(sTexture, clamp(uv + vec2( o.x, -o.y), 0.0, 1.0)).rgb;
                vec3 ml = texture2D(sTexture, clamp(uv + vec2(-o.x,  0.0), 0.0, 1.0)).rgb;
                vec3 mc = texture2D(sTexture, uv).rgb;
                vec3 mr = texture2D(sTexture, clamp(uv + vec2( o.x,  0.0), 0.0, 1.0)).rgb;
                vec3 bl = texture2D(sTexture, clamp(uv + vec2(-o.x,  o.y), 0.0, 1.0)).rgb;
                vec3 bc = texture2D(sTexture, clamp(uv + vec2( 0.0,  o.y), 0.0, 1.0)).rgb;
                vec3 br = texture2D(sTexture, clamp(uv + vec2( o.x,  o.y), 0.0, 1.0)).rgb;
                vec3 gx = (-tl - 2.0 * ml - bl + tr + 2.0 * mr + br) * 0.25;
                vec3 gy = (-tl - 2.0 * tc - tr + bl + 2.0 * bc + br) * 0.25;
                float vecEdge = sqrt(dot(gx, gx) + dot(gy, gy)) * 1.45;

                float fineLum = (luma(mc) * 2.0 + luma(tc) + luma(bc) + luma(ml) + luma(mr)) / 6.0;
                float wideLum = (
                    luma(texture2D(sTexture, clamp(uv + vec2(-oWide.x, -oWide.y), 0.0, 1.0)).rgb) +
                    luma(texture2D(sTexture, clamp(uv + vec2( oWide.x, -oWide.y), 0.0, 1.0)).rgb) +
                    luma(texture2D(sTexture, clamp(uv + vec2(-oWide.x,  oWide.y), 0.0, 1.0)).rgb) +
                    luma(texture2D(sTexture, clamp(uv + vec2( oWide.x,  oWide.y), 0.0, 1.0)).rgb)
                ) * 0.25;
                float dog = max(0.0, wideLum - fineLum - 0.018) * 5.4;
                // Suppress modern ISP flat-surface speckle while snapping true contours cleanly to 1.0
                return clamp(smoothstep(0.075, 0.56, max(vecEdge, dog)), 0.0, 1.0);
            }

            float toonCelBand(float lum, float bands) {
                float scaled = clamp(lum, 0.0, 1.0) * bands;
                float b = floor(scaled);
                float f = scaled - b;
                return clamp((b + smoothstep(0.42, 0.58, f)) / bands * 0.90 + 0.07, 0.07, 0.985);
            }

            float softCelBand(float lum, float bands) {
                float scaled = clamp(lum, 0.0, 1.0) * bands;
                float b = floor(scaled);
                float f = scaled - b;
                return clamp((b + smoothstep(0.28, 0.72, f)) / bands * 0.94 + 0.04, 0.05, 0.99);
            }

            float halftone45(vec2 uv, float lum, float pitch) {
                vec2 p = uv * pitch;
                vec2 rot = vec2(p.x * 0.7071 - p.y * 0.7071, p.x * 0.7071 + p.y * 0.7071);
                vec2 cell = fract(rot) - 0.5;
                float radius = sqrt(clamp(1.0 - lum, 0.0, 1.0)) * 0.50;
                return smoothstep(radius - 0.06, radius + 0.06, length(cell));
            }

            float paperHash(vec2 uv) {
                vec3 p3 = fract(vec3(uv.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }

            vec2 nHash2(vec2 p) {
                return fract(sin(vec2(dot(p, vec2(127.1, 311.7)), dot(p, vec2(269.5, 183.3)))) * 43758.5453);
            }

            float nValue(vec2 p) {
                vec2 i = floor(p);
                vec2 f = fract(p);
                vec2 u = f * f * (3.0 - 2.0 * f);
                float a = paperHash(i);
                float b = paperHash(i + vec2(1.0, 0.0));
                float c = paperHash(i + vec2(0.0, 1.0));
                float d = paperHash(i + vec2(1.0, 1.0));
                return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
            }

            float nFbm(vec2 p) {
                float v = 0.0;
                v += 0.54 * nValue(p);
                p = p * 2.07 + vec2(13.1, 7.4);
                v += 0.30 * nValue(p);
                p = p * 2.05 + vec2(5.7, 19.3);
                v += 0.16 * nValue(p);
                return v;
            }

            vec3 kuwaharaOil(vec2 uv, float spread) {
                // Fast live Flow-Guided Kuwahara: aligns brushstroke quadrants to local edge tangent!
                vec2 gStep = uTexelSize * (spread * 1.4);
                float lL = luma(texture2D(sTexture, clamp(uv - vec2(gStep.x, 0.0), 0.0, 1.0)).rgb);
                float lR = luma(texture2D(sTexture, clamp(uv + vec2(gStep.x, 0.0), 0.0, 1.0)).rgb);
                float lU = luma(texture2D(sTexture, clamp(uv - vec2(0.0, gStep.y), 0.0, 1.0)).rgb);
                float lD = luma(texture2D(sTexture, clamp(uv + vec2(0.0, gStep.y), 0.0, 1.0)).rgb);
                vec2 grad = vec2(lR - lL, lD - lU);
                float gl = length(grad);
                vec2 nDir = (gl > 0.004) ? (grad / gl) : vec2(0.0, 1.0);
                vec2 tDir = vec2(-nDir.y, nDir.x);

                vec2 stepT = tDir * uTexelSize * (spread * 1.32);
                vec2 stepN = nDir * uTexelSize * (spread * 0.82);

                vec3 m0 = vec3(0.0); vec3 m1 = vec3(0.0); vec3 m2 = vec3(0.0); vec3 m3 = vec3(0.0);
                float q0 = 0.0; float q1 = 0.0; float q2 = 0.0; float q3 = 0.0;
                for (int dy = -2; dy <= 0; dy++) {
                    for (int dx = -2; dx <= 0; dx++) {
                        float fx = float(dx);
                        float fy = float(dy);
                        vec3 c0 = texture2D(sTexture, clamp(uv + stepT * fx + stepN * fy, 0.0, 1.0)).rgb;
                        m0 += c0; float l0 = luma(c0); q0 += l0 * l0;
                        vec3 c1 = texture2D(sTexture, clamp(uv - stepT * fx + stepN * fy, 0.0, 1.0)).rgb;
                        m1 += c1; float l1 = luma(c1); q1 += l1 * l1;
                        vec3 c2 = texture2D(sTexture, clamp(uv + stepT * fx - stepN * fy, 0.0, 1.0)).rgb;
                        m2 += c2; float l2 = luma(c2); q2 += l2 * l2;
                        vec3 c3 = texture2D(sTexture, clamp(uv - stepT * fx - stepN * fy, 0.0, 1.0)).rgb;
                        m3 += c3; float l3 = luma(c3); q3 += l3 * l3;
                    }
                }
                m0 /= 9.0; m1 /= 9.0; m2 /= 9.0; m3 /= 9.0;
                float v0 = max(0.0, q0 / 9.0 - pow(luma(m0), 2.0));
                float v1 = max(0.0, q1 / 9.0 - pow(luma(m1), 2.0));
                float v2 = max(0.0, q2 / 9.0 - pow(luma(m2), 2.0));
                float v3 = max(0.0, q3 / 9.0 - pow(luma(m3), 2.0));
                float w0 = 1.0 / (1.0 + v0 * v0 * 9200.0);
                float w1 = 1.0 / (1.0 + v1 * v1 * 9200.0);
                float w2 = 1.0 / (1.0 + v2 * v2 * 9200.0);
                float w3 = 1.0 / (1.0 + v3 * v3 * 9200.0);
                return (m0 * w0 + m1 * w1 + m2 * w2 + m3 * w3) / max(w0 + w1 + w2 + w3, 0.001);
            }

            float beautySkinMask(vec3 c) {
                // Precision YCbCr + Chromatic Skin Ellipse (1:1 matched with ProGpuPhotoRenderer)
                float lum = luma(c);
                float cb = -0.168736 * c.r - 0.331264 * c.g + 0.500000 * c.b + 0.5;
                float cr =  0.500000 * c.r - 0.418688 * c.g - 0.081312 * c.b + 0.5;
                float cbM = smoothstep(0.28, 0.36, cb) * (1.0 - smoothstep(0.475, 0.525, cb));
                float crM = smoothstep(0.528, 0.558, cr) * (1.0 - smoothstep(0.675, 0.725, cr));
                float rDom = smoothstep(0.025, 0.095, c.r - c.g) * smoothstep(0.055, 0.15, c.r - c.b);
                float lumOk = smoothstep(0.10, 0.24, lum) * (1.0 - smoothstep(0.84, 0.96, lum));
                return clamp(cbM * crM * rDom * lumOk, 0.0, 1.0);
            }

            vec3 beautyBilateralDelta(vec2 uv, vec3 rawC, float radScale, float sigmaColor) {
                float inv2C = 0.5 / max(sigmaColor * sigmaColor, 0.001);
                vec2 r1 = uTexelSize * (2.6 * radScale);
                vec2 r2 = uTexelSize * (5.8 * radScale);
                vec3 acc = rawC;
                float wSum = 1.0;
                vec3 s, df; float w;
                s = texture2D(sTexture, clamp(uv + vec2(-r1.x, -r1.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.18 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2( r1.x, -r1.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.18 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2(-r1.x,  r1.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.18 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2( r1.x,  r1.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.18 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2(-r2.x, 0.0), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.55 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2( r2.x, 0.0), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.55 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2(0.0, -r2.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.55 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2(0.0,  r2.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.55 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                vec2 r2d = r2 * 0.7071;
                s = texture2D(sTexture, clamp(uv + vec2(-r2d.x, -r2d.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.65 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2( r2d.x, -r2d.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.65 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2(-r2d.x,  r2d.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.65 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                s = texture2D(sTexture, clamp(uv + vec2( r2d.x,  r2d.y), 0.0, 1.0)).rgb; df = (s - rawC) * vec3(0.85, 1.15, 0.80); w = exp(-0.65 - dot(df, df) * inv2C); acc += s * w; wSum += w;
                return (acc / max(wSum, 0.001)) - rawC;
            }

            vec3 applyColorGrade(vec3 c, vec2 uv) {
                // Instant Hold-to-Compare Before/After bypass
                if (uBaseFlags.w > 0.5) {
                    return c;
                }
                vec3 outC = c;

                // 1. Edge-Aware Micro-Sharpness (gated so 0 = zero extra texture taps -> locked 60fps)
                if (uLabFinish.x > 0.005) {
                    vec2 ts = uTexelSize * 1.15;
                    vec3 sN = texture2D(sTexture, clamp(uv + vec2(0.0, -ts.y), 0.0, 1.0)).rgb;
                    vec3 sS = texture2D(sTexture, clamp(uv + vec2(0.0,  ts.y), 0.0, 1.0)).rgb;
                    vec3 sW = texture2D(sTexture, clamp(uv + vec2(-ts.x, 0.0), 0.0, 1.0)).rgb;
                    vec3 sE = texture2D(sTexture, clamp(uv + vec2( ts.x, 0.0), 0.0, 1.0)).rgb;
                    vec3 blur4 = (sN + sS + sW + sE) * 0.25;
                    vec3 det = outC - blur4;
                    float noiseGate = smoothstep(0.012, 0.065, length(det));
                    outC = clamp(outC + det * (uLabFinish.x * 1.15 * noiseGate), 0.0, 1.0);
                }

                // 2. Perceptual Temperature & Tint White-Balance (luminance-preserving)
                float temp = uLabColor.y;
                float tint = uLabColor.z;
                if (abs(temp) > 0.002 || abs(tint) > 0.002) {
                    float preL = luma(outC);
                    vec3 wb = vec3(
                        outC.r * (1.0 + temp * 0.24 + tint * 0.12),
                        outC.g * (1.0 + temp * 0.03 - tint * 0.18),
                        outC.b * (1.0 - temp * 0.26 + tint * 0.12)
                    );
                    float postL = max(luma(wb), 0.001);
                    outC = clamp(mix(wb, wb * (preL / postL), 0.45), 0.0, 1.0);
                }

                // 3. Luminance-Masked Highlights & Shadows Recovery/Lift
                float hiAdj = uLabTone.z;
                float shAdj = uLabTone.w;
                if (abs(hiAdj) > 0.002 || abs(shAdj) > 0.002) {
                    float curL = luma(outC);
                    float hiMask = smoothstep(0.45, 0.96, curL);
                    float shMask = 1.0 - smoothstep(0.04, 0.56, curL);
                    float hiShift = hiAdj * 0.28 * hiMask * hiMask;
                    float shShift = shAdj * 0.30 * shMask * shMask;
                    float targetL = clamp(curL + hiShift + shShift, 0.0, 1.0);
                    float ratio = (curL > 0.004) ? (targetL / curL) : 1.0;
                    outC = clamp(mix(outC + vec3(hiShift + shShift), outC * ratio, 0.65), 0.0, 1.0);
                }

                // Skin-tone protection mask
                float skinL = luma(outC);
                float skinScore = smoothstep(0.02, 0.20, outC.r - outC.b) *
                                  smoothstep(-0.02, 0.14, outC.r - outC.g) *
                                  smoothstep(0.14, 0.35, skinL) *
                                  (1.0 - smoothstep(0.76, 0.94, skinL));
                float skinKeep = skinScore * uBaseFlags.y;

                // 4. Base Filter Profile (Filmic Curve + 3-Way Split Toning + Panchromatic B&W) blended by Filter Intensity
                float fInt = clamp(uLabTone.x, 0.0, 1.0);
                if (fInt > 0.002) {
                    if (uBaseFlags.z > 0.5) {
                        vec3 graded = filmCurve(outC, uBaseCurve.x, uBaseCurve.y, uBaseCurve.z);
                        float l = luma(graded);
                        float wShadow = pow(clamp(1.0 - l * 1.45, 0.0, 1.0), 1.6);
                        float wHigh = pow(clamp((l - 0.35) * 1.54, 0.0, 1.0), 1.5);
                        float wMid = clamp(1.0 - wShadow - wHigh, 0.0, 1.0);
                        vec3 splitShift = uBaseShadow * wShadow * (1.0 - skinKeep * 0.65)
                                        + uBaseMid * wMid * (1.0 - skinKeep * 0.35)
                                        + uBaseHigh * wHigh * (1.0 - skinKeep * 0.45);
                        graded = clamp(graded + splitShift, 0.0, 1.0);
                        if (uBaseFlags.x > 0.5) {
                            float bw = dot(graded, vec3(0.36, 0.54, 0.10));
                            graded = clamp(vec3(bw) + splitShift * 0.6, 0.0, 1.0);
                        } else {
                            float lg = luma(graded);
                            float baseSat = mix(uBaseCurve.w, min(uBaseCurve.w, 1.14), skinKeep * 0.55);
                            graded = clamp(mix(vec3(lg), graded, baseSat), 0.0, 1.0);
                        }
                        outC = mix(outC, graded, fInt);
                    } else if (uUseColorMat > 0.5) {
                        vec3 graded = clamp(uColorMat * outC + uColorOff, 0.0, 1.0);
                        graded = filmCurve(graded, 0.0, 1.04, 0.14);
                        outC = mix(outC, graded, fInt);
                    }
                }

                // 5. User Brightness (-100..+100), Filmic S-Curve Contrast (-100..+100), Skin-Protected Saturation (0..200), Matte Fade (0..100)
                outC = clamp(outC + vec3(uLabFinish.w), 0.0, 1.0);
                if (abs(uLabTone.y - 1.0) > 0.002 || uLabColor.w > 0.001) {
                    outC = filmCurve(outC, uLabColor.w, uLabTone.y, 0.12);
                }
                if (abs(uLabColor.x - 1.0) > 0.002) {
                    float lg2 = luma(outC);
                    float effUserSat = (uLabColor.x > 1.0)
                        ? mix(uLabColor.x, 1.0 + (uLabColor.x - 1.0) * 0.45, skinKeep * 0.72)
                        : uLabColor.x;
                    outC = clamp(mix(vec3(lg2), outC, effUserSat), 0.0, 1.0);
                }
                return outC;
            }
        """

        private const val FRAGMENT_SHADER_PART2 = """
            void main() {
                vec2 uv = clamp(vTexCoord, 0.0, 1.0);
                // Upright screen-space UV (sUv.y = 0 at TOP, 1 at BOTTOM) so rain/snow fall vertically & bokeh/sunbeams align upright
                vec2 sUv = clamp(vec2(vScreenUv.x, 1.0 - vScreenUv.y), 0.0, 1.0);
                // Real Anamorphic De-Squeeze with clean cinema letterbox bars
                if (uDeSqueeze > 1.01) {
                    float dy = (uv.y - 0.5) * uDeSqueeze + 0.5;
                    if (dy < 0.0 || dy > 1.0) {
                        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                        return;
                    }
                    uv = vec2(uv.x, dy);
                }
                if (uEffectMode == 17) {
                    vec2 d = uv - 0.5;
                    float ang = abs(mod(atan(d.y, d.x) + 3.1415926, 0.785398) - 0.392699);
                    float rad = length(d);
                    uv = clamp(0.5 + vec2(cos(ang), sin(ang)) * rad, 0.0, 1.0);
                }

                vec3 color = texture2D(sTexture, uv).rgb;

                if (uNightBoost > 0.5) {
                    color = pow(max(color, vec3(0.001)), vec3(0.62)) + vec3(0.03);
                }

                color = applyColorGrade(color, uv);

                vec3 baseEffectColor = color;
                if (uEffectMode == 17) {
                    baseEffectColor = texture2D(sTexture, clamp(vTexCoord, 0.0, 1.0)).rgb;
                    if (uNightBoost > 0.5) {
                        baseEffectColor = pow(max(baseEffectColor, vec3(0.001)), vec3(0.62)) + vec3(0.03);
                    }
                    baseEffectColor = applyColorGrade(baseEffectColor, clamp(vTexCoord, 0.0, 1.0));
                }

                // Lazy-gate 17-tap bilateral & noise-suppressed XDoG edge sampling so normal camera stays 60fps
                float edge = 0.0;
                if ((uEffectMode >= 1 && uEffectMode <= 6) || (uEffectMode >= 8 && uEffectMode <= 11) || uEffectMode == 14 || uEffectMode == 15 || uEffectMode == 19 || uEffectMode == 20 || uEffectMode == 29) {
                    float edgeSpread = (uEffectMode == 1 || uEffectMode == 3) ? (1.45 + uStyleParams.z * 1.15) : 1.75;
                    edge = xdogEdge(uv, edgeSpread);
                }
                vec3 smoothed = color;
                float lum = luma(color);
                if ((uEffectMode >= 1 && uEffectMode <= 15) || (uEffectMode >= 18 && uEffectMode <= 20) || uEffectMode == 29) {
                    smoothed = smoothSample(uv, 2.85);
                    lum = luma(smoothed);
                }

                if (uBaseFlags.w < 0.5 && uEffectMode > 0) {
                if (uEffectMode == 1) {
                    // 5-STAGE LIVE STUDIO CEL TOON (Bilateral -> Edge -> Color Quant -> Cel Shading -> Bold Ink Outline)
                    float celBands = 2.5 + uStyleParams.y * 4.5;
                    float bandL = toonCelBand(lum, celBands);
                    vec3 qRgb = floor(smoothed * (celBands + 2.0) + vec3(0.5)) / (celBands + 2.0);
                    vec3 chrom = mix(smoothed * (bandL / max(lum, 0.025)), qRgb * (bandL / max(luma(qRgb), 0.025)), 0.28);
                    float skinMask = smoothstep(0.03, 0.18, smoothed.r - smoothed.b) * smoothstep(-0.02, 0.14, smoothed.r - smoothed.g);
                    float satBoost = mix(1.06 + uStyleParams.w * 0.68, 1.04 + uStyleParams.w * 0.26, skinMask);
                    vec3 vib = mix(vec3(bandL), chrom, satBoost);
                    float shadowT = 1.0 - smoothstep(0.18, 0.44, bandL);
                    float highT = smoothstep(0.76, 0.92, bandL);
                    vib += vec3(-0.036 * shadowT, -0.012 * shadowT, 0.062 * shadowT);
                    vib += vec3(0.058 * highT, 0.044 * highT, 0.016 * highT);
                    float htWeight = smoothstep(0.46, 0.16, lum) * 0.16;
                    if (htWeight > 0.01) {
                        float dotLight = halftone45(sUv, clamp(0.35 + lum, 0.0, 1.0), 130.0);
                        vib *= mix(1.0 - htWeight, 1.0, dotLight);
                    }
                    float inkTh = mix(0.36, 0.14, uStyleParams.z);
                    float ink = smoothstep(inkTh, inkTh + 0.16, edge) * clamp(0.35 + uStyleParams.z * 0.72, 0.0, 1.0);
                    color = mix(clamp(vib, 0.0, 1.0), vec3(0.028, 0.032, 0.058), ink);
                } else if (uEffectMode == 2) {
                    float ink = smoothstep(0.18, 0.34, edge);
                    float shadow = 1.0 - smoothstep(0.22, 0.32, lum);
                    float mid = 1.0 - smoothstep(0.48, 0.62, lum);
                    float baseG = mix(0.99, 0.50, mid);
                    baseG = mix(baseG, 0.03, shadow);
                    color = vec3(mix(baseG, 0.02, ink));
                } else if (uEffectMode == 3) {
                    float htPitch = mix(200.0, 92.0, uStyleParams.y);
                    float st = halftone45(sUv, lum, htPitch);
                    float inkTh = mix(0.30, 0.12, uStyleParams.z);
                    float ink = smoothstep(inkTh, inkTh + 0.16, edge);
                    float paper = lum > 0.66 ? 0.985 : (lum < 0.20 ? 0.032 : st);
                    float finalVal = mix(paper, 0.022, ink);
                    vec3 mangaCol = vec3(finalVal * 0.992, finalVal * 0.985, finalVal * 0.968);
                    vec3 natComic = clamp(mix(vec3(lum), smoothed, 1.25) * (0.42 + 0.65 * paper), 0.0, 1.0);
                    vec3 tintedManga = mix(natComic, vec3(0.022, 0.024, 0.045), ink);
                    float chroma = max(max(smoothed.r, smoothed.g), smoothed.b) - min(min(smoothed.r, smoothed.g), smoothed.b);
                    vec3 basePop = lum > 0.78 ? vec3(0.99, 0.94, 0.38)
                                 : (lum < 0.22 ? vec3(0.05, 0.08, 0.24)
                                 : (chroma < 0.10 ? vec3(0.20, 0.75, 0.98)
                                 : (smoothed.r >= smoothed.g && smoothed.r >= smoothed.b
                                     ? (smoothed.r > smoothed.g + 0.15 ? vec3(0.94, 0.14, 0.24) : vec3(0.99, 0.76, 0.58))
                                     : (smoothed.b >= smoothed.r && smoothed.b >= smoothed.g ? vec3(0.12, 0.40, 0.94) : vec3(0.06, 0.74, 0.52)))));
                    vec3 popCol = mix(mix(basePop * 0.70, basePop, st), vec3(0.022, 0.024, 0.045), ink);
                    float colDial = clamp(uStyleParams.w, 0.0, 1.0);
                    color = (colDial <= 0.45) ? mix(mangaCol, tintedManga, colDial / 0.45) : mix(tintedManga, popCol, (colDial - 0.45) / 0.55);
                } else if (uEffectMode == 4) {
                    float chroma = max(max(smoothed.r, smoothed.g), smoothed.b) - min(min(smoothed.r, smoothed.g), smoothed.b);
                    vec3 basePop = lum > 0.76 ? vec3(0.99, 0.94, 0.38)
                                 : (lum < 0.22 ? vec3(0.05, 0.08, 0.24)
                                 : (chroma < 0.10 ? vec3(0.20, 0.75, 0.98)
                                 : (smoothed.r >= smoothed.g && smoothed.r >= smoothed.b
                                     ? (smoothed.r > smoothed.g + 0.15 ? vec3(0.94, 0.14, 0.24) : vec3(0.99, 0.76, 0.58))
                                     : (smoothed.b >= smoothed.r && smoothed.b >= smoothed.g ? vec3(0.12, 0.40, 0.94) : vec3(0.06, 0.74, 0.52)))));
                    float dotMask = halftone45(sUv, clamp(lum * 1.15, 0.0, 1.0), 125.0);
                    vec3 shadedPop = mix(basePop * 0.72, basePop, dotMask);
                    float ink = smoothstep(0.18, 0.34, edge);
                    color = mix(shadedPop, vec3(0.025, 0.025, 0.045), ink);
                } else if (uEffectMode == 5) {
                    float ink = smoothstep(0.18, 0.34, edge);
                    color = mix(vec3(0.988, 0.980, 0.958), vec3(0.045, 0.052, 0.075), ink);
                } else if (uEffectMode == 6) {
                    float bandL = toonCelBand(lum, 3.0) * 0.78 + 0.19;
                    vec3 clean = mix(vec3(bandL), smoothed * (bandL / max(lum, 0.025)), 1.22);
                    float ink = smoothstep(0.18, 0.33, edge) * 0.95;
                    color = mix(clamp(clean, 0.0, 1.0), vec3(0.065, 0.06, 0.052), ink);
                } else if (uEffectMode == 7) {
                    vec2 eps = uTexelSize * 3.4;
                    float lL = luma(texture2D(sTexture, clamp(uv - vec2(eps.x, 0.0), 0.0, 1.0)).rgb);
                    float lR = luma(texture2D(sTexture, clamp(uv + vec2(eps.x, 0.0), 0.0, 1.0)).rgb);
                    float lU = luma(texture2D(sTexture, clamp(uv - vec2(0.0, eps.y), 0.0, 1.0)).rgb);
                    float lD = luma(texture2D(sTexture, clamp(uv + vec2(0.0, eps.y), 0.0, 1.0)).rgb);
                    vec3 n = normalize(vec3((lL - lR) * 3.2, (lU - lD) * 3.2, 0.72));
                    vec3 lightDir = normalize(vec3(-0.45, -0.55, 0.70));
                    vec3 halfDir = normalize(lightDir + vec3(0.0, 0.0, 1.0));
                    float diff = max(0.0, dot(n, lightDir));
                    float spec = pow(max(0.0, dot(n, halfDir)), 24.0) * 0.36;
                    float rim = pow(1.0 - max(0.0, n.z), 2.2) * 0.20;
                    vec3 clay = mix(vec3(lum), smoothed, 1.24) * (0.66 + 0.50 * diff) + vec3(spec + rim);
                    color = clamp(clay, 0.0, 1.0);
                } else if (uEffectMode == 8) {
                    // FLOW-GUIDED LIVE OIL PAINTING <-> WET-ON-WET WATERCOLOR (Crisp Impasto Strokes)
                    float brushSpread = 1.25 + uStyleParams.y * 2.15;
                    vec3 kuw = mix(kuwaharaOil(uv, brushSpread), smoothed, 0.08);
                    float sLum = luma(kuw);
                    vec2 gOff = uTexelSize * (1.5 + uStyleParams.y * 1.5);
                    float dxL = luma(texture2D(sTexture, clamp(uv + vec2(gOff.x, 0.0), 0.0, 1.0)).rgb) - luma(texture2D(sTexture, clamp(uv - vec2(gOff.x, 0.0), 0.0, 1.0)).rgb);
                    float dyL = luma(texture2D(sTexture, clamp(uv + vec2(0.0, gOff.y), 0.0, 1.0)).rgb) - luma(texture2D(sTexture, clamp(uv - vec2(0.0, gOff.y), 0.0, 1.0)).rgb);
                    float canvasGain = 0.42 + uStyleParams.z * 1.15;
                    float bristle = sin((sUv.x * 260.0 + sUv.y * 220.0) + sin((sUv.x - sUv.y) * 58.0) * 1.9) * (0.018 * canvasGain);
                    float linen = (sin(sUv.x * 340.0) * 0.5 + sin(sUv.y * 340.0) * 0.5) * (0.015 * canvasGain);
                    float relief = clamp((-dxL * 0.54 - dyL * 0.62) * (0.20 * canvasGain) + bristle + linen, -0.085, 0.11);
                    float crispEdge = smoothstep(0.14, 0.42, edge) * 0.18;
                    vec3 oilCol = clamp(mix(vec3(sLum), kuw, 1.44) * vec3(1.03, 1.01, 0.96) * (1.0 - crispEdge) + vec3(relief), 0.0, 1.0);
                    float bleach = smoothstep(0.75, 0.96, sLum) * 0.68;
                    float wetPool = smoothstep(0.16, 0.44, edge);
                    vec3 wBase = clamp(mix(vec3(sLum), kuw, 1.52) * 1.06 + vec3(0.038), 0.0, 1.0) * (1.0 - wetPool * 0.28);
                    vec3 waterCol = clamp(mix(wBase, vec3(0.985, 0.974, 0.942), bleach) + vec3((paperHash(sUv * 320.0) - 0.5) * 0.04 * canvasGain), 0.0, 1.0);
                    color = mix(oilCol, waterCol, clamp(uStyleParams.w, 0.0, 1.0));
                } else if (uEffectMode == 9) {
                    // COLOR-DODGE CHARCOAL SKETCH <-> FOUNTAIN PEN & INK (upright sUv hatching!)
                    float oLum = luma(color);
                    float invBlur = 1.0 - clamp(lum, 0.02, 0.98);
                    float dodge = clamp(oLum / max(1.0 - invBlur * 0.92, 0.05), 0.0, 1.0);
                    float h1 = 0.5 + 0.5 * sin((sUv.x + sUv.y) * 480.0);
                    float h2 = 0.5 + 0.5 * sin((sUv.x - sUv.y) * 480.0);
                    float midShade = (1.0 - smoothstep(0.24, 0.64, lum)) * (0.28 + 0.48 * h1);
                    float deepShade = (1.0 - smoothstep(0.06, 0.34, lum)) * (0.38 + 0.50 * h2);
                    float inkTh = mix(0.30, 0.12, uStyleParams.y);
                    float stroke = smoothstep(inkTh, inkTh + 0.20, edge) * (0.68 + uStyleParams.y * 0.32);
                    float grain = (paperHash(sUv * 320.0) - 0.5) * (0.025 + uStyleParams.z * 0.075);
                    float graphite = clamp(dodge * (1.0 - max(midShade * 0.60, deepShade * 0.78)) * (1.0 - stroke * 0.84), 0.05, 0.99);
                    vec3 paperTint = vec3(0.978, 0.966, 0.938);
                    vec3 charcoalCol = clamp(paperTint * graphite + vec3(grain), 0.04, 0.98);
                    float inkH = max(stroke, max((1.0 - smoothstep(0.22, 0.46, lum)) * smoothstep(0.56, 0.88, h1) * 0.78, (1.0 - smoothstep(0.08, 0.24, lum)) * 0.85));
                    vec3 inkCol = mix(paperTint + vec3(grain * 0.5), vec3(0.04, 0.045, 0.07), clamp(inkH, 0.0, 1.0));
                    color = mix(charcoalCol, inkCol, clamp(uStyleParams.w, 0.0, 1.0));
                } else if (uEffectMode == 10) {
                    vec3 wash = mix(kuwaharaOil(uv, 2.2), smoothed, 0.32);
                    float wLum = luma(wash);
                    float bleach = smoothstep(0.75, 0.96, wLum) * 0.68;
                    vec3 vibrant = clamp(mix(vec3(wLum), wash, 1.50) * 1.06 + vec3(0.038), 0.0, 1.0);
                    float pool = 1.0 - smoothstep(0.16, 0.44, edge) * 0.28;
                    float tooth = (paperHash(sUv * 320.0) - 0.5) * 0.045;
                    color = clamp(mix(vibrant * pool, vec3(0.985, 0.974, 0.942), bleach) + vec3(tooth), 0.0, 1.0);
                } else if (uEffectMode == 11) {
                    float nib = smoothstep(0.18, 0.36, edge);
                    float solid = 1.0 - smoothstep(0.08, 0.18, lum);
                    float w1 = smoothstep(0.60, 0.90, 0.5 + 0.5 * sin((sUv.x + sUv.y) * 520.0));
                    float h = max((1.0 - smoothstep(0.24, 0.44, lum)) * w1 * 0.80, solid);
                    float ink = max(nib, h);
                    color = mix(vec3(0.985, 0.975, 0.955), vec3(0.045, 0.05, 0.075), ink);
                } else if (uEffectMode == 12) {
                    float cInk = halftone45(sUv + vec2(0.001, 0.0), smoothed.r, 150.0);
                    float mInk = halftone45(sUv + vec2(0.0, 0.001), smoothed.g, 150.0);
                    float yInk = halftone45(sUv - vec2(0.001, 0.0), smoothed.b, 150.0);
                    color = clamp(vec3(cInk, mInk, yInk) * 0.85 + smoothed * 0.18, 0.0, 1.0);
                } else if (uEffectMode == 13) {
                    float s = lum * lum * (3.0 - 2.0 * lum);
                    float cLum = pow(clamp(s * 1.04, 0.0, 1.0), 0.88);
                    color = mix(vec3(0.03, 0.125, 0.30), vec3(0.92, 0.965, 1.0), cLum);
                } else if (uEffectMode == 14) {
                    float freq = 260.0 + uStyleParams.y * 380.0;
                    float wave = 0.5 + 0.5 * sin(sUv.y * freq + sin(sUv.x * 36.0) * 2.2);
                    float conLum = clamp((lum - 0.5) * (0.85 + uStyleParams.z * 0.75) + 0.5, 0.0, 1.0);
                    float burin = smoothstep(conLum - 0.14, conLum + 0.14, wave);
                    float borderInk = smoothstep(0.18, 0.36, edge);
                    float ink = conLum < 0.14 ? 1.0 : (conLum > 0.88 ? borderInk : max(borderInk, burin));
                    vec3 woodCol = mix(vec3(0.965, 0.937, 0.878), vec3(0.06, 0.05, 0.045), ink);
                    vec3 cyanCol = mix(vec3(0.025, 0.115, 0.295), vec3(0.94, 0.97, 0.995), clamp(conLum * 1.04, 0.0, 1.0));
                    color = mix(woodCol, cyanCol, clamp(uStyleParams.w, 0.0, 1.0));
                } else if (uEffectMode == 15) {
                    vec3 lithBase = mix(kuwaharaOil(uv, 1.8), smoothed, 0.42);
                    float stL = softCelBand(luma(lithBase), 5.0);
                    vec3 muted = mix(vec3(stL), lithBase * (stL / max(luma(lithBase), 0.02)), 0.42);
                    float line = smoothstep(0.19, 0.40, edge) * 0.44;
                    color = clamp((muted * 0.92 + vec3(0.06, 0.05, 0.04)) * (1.0 - line), 0.06, 0.96);
                } else if (uEffectMode == 16) {
                    float rC = texture2D(sTexture, clamp(uv + vec2(-0.014, -0.005), 0.0, 1.0)).r;
                    float gC = texture2D(sTexture, clamp(uv + vec2( 0.002,  0.002), 0.0, 1.0)).g;
                    float bC = texture2D(sTexture, clamp(uv + vec2( 0.014,  0.005), 0.0, 1.0)).b;
                    color = clamp(vec3(rC, gC, bC) * 1.06, 0.0, 1.0);
                } else if (uEffectMode == 18) {
                    color = vec3(
                        sin(3.1415926 * pow(clamp(smoothed.r, 0.0, 1.0), 0.88)) * 0.96 + 0.02,
                        sin(3.1415926 * pow(clamp(smoothed.g, 0.0, 1.0), 0.90)) * 0.95 + 0.03,
                        sin(3.1415926 * pow(clamp(smoothed.b, 0.0, 1.0), 0.92)) * 0.97 + 0.04
                    );
                } else if (uEffectMode == 19) {
                    float eGlow = smoothstep(0.16, 0.42, edge);
                    vec3 neon = mix(vec3(0.05, 0.92, 1.0), vec3(1.0, 0.18, 0.82), clamp(sUv.x * 0.65 + sUv.y * 0.35, 0.0, 1.0));
                    color = smoothed * 0.14 + vec3(0.02, 0.025, 0.06) + neon * eGlow;
                } else if (uEffectMode == 20) {
                    float t = clamp((luma(smoothed) - 0.5) * (0.75 + uStyleParams.y * 0.85) + 0.5, 0.0, 1.0);
                    vec3 irCol = t < 0.25 ? mix(vec3(0.03, 0.02, 0.22), vec3(0.46, 0.04, 0.60), t / 0.25)
                               : (t < 0.52 ? mix(vec3(0.46, 0.04, 0.60), vec3(0.94, 0.18, 0.22), (t - 0.25) / 0.27)
                               : (t < 0.80 ? mix(vec3(0.94, 0.18, 0.22), vec3(0.99, 0.80, 0.08), (t - 0.52) / 0.28)
                               : mix(vec3(0.99, 0.80, 0.08), vec3(1.0, 1.0, 0.97), (t - 0.80) / 0.20)));
                    irCol = clamp(irCol + vec3(0.98, 0.82, 0.35) * smoothstep(0.20, 0.45, edge) * uStyleParams.z * 0.55, 0.0, 1.0);
                    vec3 solCol = vec3(
                        sin(3.1415926 * pow(clamp(smoothed.r, 0.0, 1.0), 0.88)) * 0.96 + 0.02,
                        sin(3.1415926 * pow(clamp(smoothed.g, 0.0, 1.0), 0.90)) * 0.95 + 0.03,
                        sin(3.1415926 * pow(clamp(smoothed.b, 0.0, 1.0), 0.92)) * 0.97 + 0.04
                    );
                    color = mix(irCol, solCol, clamp(uStyleParams.w, 0.0, 1.0));
        """

        private const val FRAGMENT_SHADER_PART3 = """
                } else if (uEffectMode == 21) {
                    // MASTER 1990s ANALOG VHS CAMCORDER (Static WYSIWYG in Photo Mode / Rolling Tracking Bar in Video Mode — 1:1 with Saved Photo!)
                    float pInt   = clamp(uEffectIntensity, 0.0, 1.0);
                    float pBleed = uStyleParams.y;
                    float pTrack = uStyleParams.z;
                    float pSoft  = uStyleParams.w;
                    float isVid  = uVideoFlags.x;
                    float rTime  = (isVid > 0.5) ? mod(uTime, 600.0) : 0.0;
                    float tStep  = floor(rTime * 15.0);
                    float bleedAmt = (0.004 + pBleed * 0.017) * pInt;
                    float trackOn = smoothstep(0.03, 0.15, pTrack);
                    float trackCenter = (isVid > 0.5) ? fract(0.78 + rTime * 0.22) : 0.78;
                    float trackBand1 = exp(-pow((sUv.y - trackCenter) / 0.024, 2.0)) * (0.24 + pTrack * 0.76) * trackOn;
                    float trackBand2 = exp(-pow((sUv.y - 0.962) / 0.016, 2.0)) * (0.34 + pTrack * 0.66) * trackOn;
                    float lineRow = floor(sUv.y * 220.0);
                    float rowRand = paperHash(vec2(lineRow, 17.3 + tStep * 0.7));
                    float tearWave = (rowRand - 0.5) * (0.002 + (trackBand1 + trackBand2) * 0.024) * pInt;
                    vec2 u = clamp(uv + vec2(tearWave, 0.0), 0.0, 1.0);
                    float rShift = texture2D(sTexture, clamp(u + vec2(-bleedAmt, 0.0), 0.0, 1.0)).r;
                    float gBase  = texture2D(sTexture, u).g;
                    float bShift = texture2D(sTexture, clamp(u + vec2( bleedAmt, 0.0), 0.0, 1.0)).b;
                    vec3 chromaRgb = applyColorGrade(vec3(rShift, gBase, bShift), u);
                    float softSpan = max(bleedAmt * 0.62, 0.0035 * pSoft);
                    vec3 softTap = applyColorGrade(
                        (texture2D(sTexture, clamp(u - vec2(softSpan, 0.0), 0.0, 1.0)).rgb +
                         texture2D(sTexture, clamp(u + vec2(softSpan, 0.0), 0.0, 1.0)).rgb) * 0.5, u);
                    vec3 vhs = mix(chromaRgb, mix(chromaRgb, softTap, 0.58) * vec3(1.03, 0.99, 1.04) + vec3(0.022, 0.018, 0.028), pSoft * 0.68);
                    float scan = 1.0 - 0.13 * (0.5 + 0.5 * sin(sUv.y * 620.0));
                    float snowDash = step(0.74 - pTrack * 0.24, paperHash(floor(vec2(sUv.x * 48.0, sUv.y * 220.0)) + vec2(13.7 + tStep * 3.1, 5.1)));
                    float snowStr = (trackBand1 * (0.32 + snowDash * 0.68) + trackBand2 * (0.38 + snowDash * 0.80)) * 0.56;
                    float tapeNoise = (paperHash(floor(sUv * vec2(300.0, 240.0)) + vec2(9.1 + tStep * 2.3, 21.7)) - 0.5) * 0.065;
                    color = clamp(vhs * scan + vec3(snowStr + tapeNoise), 0.0, 1.0);
                } else if (uEffectMode == 22) {
                    // MASTER RETRO TRINITRON CRT TV (1:1 Parity: Barrel Curvature + 960-Line Scanlines + RGB Aperture Grille + Glass Sheen!)
                    float pInt   = clamp(uEffectIntensity, 0.0, 1.0);
                    float pScan  = uStyleParams.y;
                    float pCurve = uStyleParams.z;
                    float pGlow  = uStyleParams.w;
                    float isVid  = uVideoFlags.x;
                    float rTime  = (isVid > 0.5) ? mod(uTime, 600.0) : 0.0;
                    vec2 dc = sUv - 0.5;
                    float curveAmt = (0.04 + pCurve * 0.34) * pInt;
                    vec2 sWarped = sUv + dc * dot(dc, dc) * curveAmt;
                    vec2 uvWarped = clamp(uv + (uv - 0.5) * dot(dc, dc) * curveAmt, 0.0, 1.0);
                    if (sWarped.x < 0.010 || sWarped.x > 0.990 || sWarped.y < 0.010 || sWarped.y > 0.990) {
                        color = vec3(0.016, 0.020, 0.028);
                    } else {
                        float conv = dot(dc, dc) * 0.007 * pInt;
                        vec2 rDir = normalize((uv - 0.5) + vec2(1e-4, 0.0)) * conv;
                        float rC = texture2D(sTexture, clamp(uvWarped + rDir, 0.0, 1.0)).r;
                        float gC = texture2D(sTexture, uvWarped).g;
                        float bC = texture2D(sTexture, clamp(uvWarped - rDir, 0.0, 1.0)).b;
                        vec3 c = applyColorGrade(vec3(rC, gC, bC), uvWarped);
                        float scanDepth = (0.12 + pScan * 0.44) * pInt;
                        float scan = 1.0 - scanDepth * (0.5 + 0.5 * sin(sWarped.y * 960.0));
                        float triadX = sWarped.x * 1020.0;
                        vec3 triad = vec3(
                            0.74 + 0.42 * (0.5 + 0.5 * sin(triadX)),
                            0.74 + 0.42 * (0.5 + 0.5 * sin(triadX + 2.0944)),
                            0.74 + 0.42 * (0.5 + 0.5 * sin(triadX + 4.1888))
                        );
                        vec3 phosphorMask = mix(vec3(1.0), triad, (0.26 + pGlow * 0.54) * pInt);
                        float vig = clamp(1.06 - dot(dc, dc) * 1.85, 0.24, 1.0);
                        float refreshWave = (isVid > 0.5) ? (1.0 + 0.025 * sin(sWarped.y * 12.0 - rTime * 22.0)) : 1.0;
                        vec3 glowBoost = c * vec3(1.02, 1.0 + pGlow * 0.12 * pInt, 1.04) * (1.08 + pGlow * 0.24 * pInt) * refreshWave;
                        float glassRefl = exp(-length((sWarped - vec2(0.26, 0.20)) * vec2(1.6, 2.2)) * 3.4) * 0.055 * pInt;
                        vec3 tube = glowBoost * phosphorMask * scan * mix(1.0, vig, 0.82 * pInt) + vec3(glassRefl);
                        vec2 q = abs(sWarped - 0.5) - vec2(0.455, 0.455);
                        float bezel = 1.0 - smoothstep(0.0, 0.036, length(max(q, 0.0)) - 0.022) * pInt;
                        color = clamp(tube * bezel, 0.0, 1.0);
                    }
                } else if (uEffectMode == 23) {
                    // MASTER SUPER 8MM KODACHROME FILM (Overflow-Proof! Static WYSIWYG in Photo Mode / Live 18fps Projector in Video Mode!)
                    float pGate = uStyleParams.y;
                    float pDust = uStyleParams.z;
                    float pExp  = uStyleParams.w;
                    float isVid = uVideoFlags.x;
                    float rTime = (isVid > 0.5) ? mod(uTime, 600.0) : 0.0;
                    float fStep = floor(rTime * 18.0);
                    float flick = (isVid > 0.5)
                        ? (1.0 + sin(rTime * 19.0) * 0.028 * pExp + (paperHash(vec2(fStep, 3.7)) - 0.5) * 0.045 * pExp)
                        : 1.0;
                    float l8 = luma(color);
                    vec3 c = mix(vec3(l8), color, 0.84);
                    c = clamp((c - 0.46) * 1.18 + 0.48, 0.0, 1.0);
                    float expGain = mix(0.86, 1.12, pExp) * flick;
                    c = clamp(c * vec3(1.07, 1.00, 0.84) * expGain + vec3(0.024, 0.015, -0.008), 0.0, 1.0);
                    float leak8 = exp(-length((sUv - vec2(0.95, 0.12)) * vec2(1.50, 1.05)) * 3.1) * 0.28;
                    c = 1.0 - (1.0 - c) * (1.0 - clamp(vec3(1.0, 0.48, 0.14) * leak8, 0.0, 0.55));
                    vec2 vd8 = (sUv - 0.5) * 1.38;
                    c *= clamp(1.0 - dot(vd8, vd8) * 0.48, 0.42, 1.0);
                    float gMask = 0.35 + 0.85 * (4.0 * l8 * (1.0 - l8));
                    float gr = (paperHash(floor(sUv * vec2(280.0, 380.0)) + vec2(11.3 + fStep * 1.7, 7.1)) - 0.5) * (0.065 + pDust * 0.11) * gMask;
                    vec2 dGrid = sUv * vec2(44.0, 62.0);
                    vec2 dCell = floor(dGrid);
                    vec2 dF = fract(dGrid);
                    float dR1 = paperHash(dCell + vec2(3.7 + fStep * 2.1, 9.1));
                    float dR2 = paperHash(dCell + vec2(19.4, 5.3 + fStep * 1.3));
                    vec2 dPos = vec2(0.24 + dR1 * 0.52, 0.24 + dR2 * 0.52);
                    float dRad = 0.028 + dR2 * 0.042;
                    float dustLight = step(0.982 - pDust * 0.030, dR1) * smoothstep(dRad, dRad * 0.2, length(dF - dPos)) * (0.35 + pDust * 0.55);
                    float dustDark  = step(0.986 - pDust * 0.022, dR2) * smoothstep(dRad * 0.85, dRad * 0.15, length(dF - dPos)) * (0.28 + pDust * 0.40);
                    float scrOff1 = (isVid > 0.5) ? (paperHash(vec2(fStep, 1.9)) - 0.5) * 0.12 : 0.0;
                    float scrOff2 = (isVid > 0.5) ? (paperHash(vec2(fStep, 6.4)) - 0.5) * 0.10 : 0.0;
                    float scr1 = (1.0 - smoothstep(0.0, 0.0018, abs(sUv.x - (0.29 + scrOff1)))) * smoothstep(0.12, 0.45, paperHash(vec2(floor(sUv.y * 14.0), 4.2 + fStep * 0.5))) * pDust * 0.26;
                    float scr2 = (1.0 - smoothstep(0.0, 0.0014, abs(sUv.x - (0.74 + scrOff2)))) * smoothstep(0.28, 0.62, paperHash(vec2(floor(sUv.y * 11.0), 8.9 + fStep * 0.3))) * pDust * 0.18;
                    c = clamp(c + vec3(gr) + vec3(0.98, 0.94, 0.84) * (dustLight * 0.55 + scr1) - vec3(dustDark * 0.35 + scr2 * 0.55), 0.0, 1.0);
                    float gateOn = smoothstep(0.04, 0.22, pGate);
                    float railW = 0.056 * (0.68 + pGate * 0.42);
                    if (gateOn > 0.01) {
                        if (sUv.x < railW) {
                            vec3 railCol = vec3(0.022, 0.022, 0.028);
                            float spY = fract(sUv.y * 5.5 + 0.22 + rTime * 1.40);
                            vec2 spD = abs(vec2((sUv.x - railW * 0.50) / max(railW * 0.29, 0.001), (spY - 0.5) / 0.20)) - vec2(0.70, 0.72);
                            float hole = 1.0 - smoothstep(0.0, 0.16, length(max(spD, 0.0)) - 0.18);
                            vec3 stripCol = mix(railCol, vec3(0.95, 0.92, 0.84), hole * 0.92);
                            c = mix(c, stripCol, gateOn);
                        } else if (sUv.x > 1.0 - railW * 0.26) {
                            c = mix(c, vec3(0.022, 0.022, 0.028), gateOn);
                        } else {
                            float innerX = (sUv.x - railW) / max(1.0 - railW * 1.26, 0.5);
                            vec2 q = abs(vec2(innerX, sUv.y) - 0.5) - vec2(0.455, 0.462);
                            float gMask8 = 1.0 - smoothstep(0.0, 0.012, length(max(q, 0.0)) - 0.036);
                            c = mix(c, c * gMask8, gateOn);
                        }
                    }
                    color = clamp(c, 0.0, 1.0);
                } else if (uEffectMode == 24) {
                    float focusR = 0.12 + uStyleParams.y * 0.30;
                    float feather = 0.14 + uStyleParams.z * 0.36;
                    float dist = length((sUv - vec2(0.5, 0.45)) * vec2(1.0, 1.15));
                    float mask = smoothstep(focusR, focusR + feather, dist);
                    vec3 blurred = smoothSample(uv, 2.4 + uStyleParams.x * 3.4);
                    float hiPop = smoothstep(0.75, 0.96, luma(blurred)) * uStyleParams.w * 0.22;
                    color = mix(color, clamp(blurred + vec3(hiPop), 0.0, 1.0), mask);
                } else if (uEffectMode == 25) {
                    // TILT-SHIFT MINIATURE LENS: Strong 2-Ring Creamy Optical Blur + Crisp BAND / POS / ANGLE (baked into Preview & Video!)
                    float ang = (uStyleParams.w - 0.5) * 3.14159;
                    vec2 p = sUv - vec2(0.5, clamp(uStyleParams.z, 0.12, 0.88));
                    float rotY = abs(p.y * cos(ang) - p.x * sin(ang));
                    float halfBand = 0.045 + uStyleParams.y * 0.16;
                    float blurM = smoothstep(halfBand, halfBand + 0.14, rotY);
                    if (blurM > 0.005) {
                        float r1 = (4.5 + uEffectIntensity * 6.5) * (0.4 + 0.6 * blurM);
                        float r2 = (9.5 + uEffectIntensity * 12.0) * (0.4 + 0.6 * blurM);
                        vec3 tiltBlur = smoothSample(uv, r1) * 0.48 + smoothSample(uv, r2) * 0.52;
                        color = mix(color, tiltBlur, blurM);
                    }
                    float tLum = luma(color);
                    color = clamp(mix(vec3(tLum), color, 1.0 + 0.20 * uEffectIntensity), 0.0, 1.0);
                } else if (uEffectMode == 26) {
                    vec2 vd = (sUv - 0.5) * 1.42;
                    float falloff = pow(1.0 / sqrt(1.0 + dot(vd, vd)), 4.0);
                    color *= falloff;
                } else if (uEffectMode == 27) {
                    vec3 hAcc = vec3(0.0);
                    vec2 ho = uTexelSize * 5.0;
                    for (int k = -2; k <= 2; k++) {
                        float fk = float(k);
                        vec3 sh = texture2D(sTexture, clamp(uv + vec2(ho.x * fk, 0.0), 0.0, 1.0)).rgb;
                        vec3 sv = texture2D(sTexture, clamp(uv + vec2(0.0, ho.y * fk), 0.0, 1.0)).rgb;
                        float bh = smoothstep(0.72, 0.96, luma(sh));
                        float bv = smoothstep(0.72, 0.96, luma(sv));
                        hAcc += sh * (bh * bh) + sv * (bv * bv);
                    }
                    vec3 halo = (hAcc / 7.5) * vec3(1.38, 0.48, 0.18);
                    color = 1.0 - (1.0 - color) * (1.0 - clamp(halo, 0.0, 0.85));
                } else if (uEffectMode == 28) {
                    // CINEMA ACTION-PAN & SHUTTER-DRAG: 17-Tap Specular Directional Streaks + Center Subject Lock (INTENSE, SPREAD, ANGLE, SMOOTH)
                    float ang = (uStyleParams.z - 0.5) * 3.14159;
                    vec2 dir = vec2(cos(ang), sin(ang));
                    float velBoost = 1.0 + uMotionVector.z * 0.35;
                    float spread = (4.5 + 26.0 * uStyleParams.y) * (0.35 + 0.65 * clamp(uEffectIntensity, 0.10, 1.0)) * (0.78 + uStyleParams.w * 0.58) * velBoost;
                    vec2 stepUv = dir * uTexelSize * (spread * 0.34);
                    float sigmaDen = 15.0 + uStyleParams.w * 28.0;
                    vec3 acc = vec3(0.0);
                    float wSum = 0.0;
                    for (int k = -8; k <= 8; k++) {
                        float fk = float(k);
                        vec3 sCol = texture2D(sTexture, clamp(uv + stepUv * fk, 0.0, 1.0)).rgb;
                        float env = exp(-(fk * fk) / sigmaDen);
                        float hiW = 1.0 + pow(luma(sCol), 3.0) * 1.35;
                        float wt = env * hiW;
                        acc += sCol * wt;
                        wSum += wt;
                    }
                    vec3 streakCol = acc / max(wSum, 0.001);
                    // Keep portrait subject sweet-spot sharp during live Action Pan framing while streaking the background dramatically
                    float subjDist = length((sUv - vec2(0.5, 0.45)) * vec2(1.22, 0.86));
                    float panZone = smoothstep(0.18, 0.48, subjDist);
                    float livePanMix = clamp(panZone * (0.45 + 0.55 * uEffectIntensity), 0.0, 1.0);
                    color = mix(color, streakCol, livePanMix);
                } else if (uEffectMode == 29) {
                    float softL = softCelBand(lum, 7.0);
                    vec3 pastel = mix(vec3(softL), smoothed * (softL / max(lum, 0.02)), 0.88) * 0.78 + vec3(0.22);
                    float tooth = (sin(uv.x * 165.0 + uv.y * 125.0) * 0.014 + cos(uv.y * 280.0) * 0.009);
                    float outline = smoothstep(0.22, 0.50, edge) * 0.16;
                    color = clamp((pastel + vec3(tooth)) * (1.0 - outline), 0.10, 0.99);
                } else if (uEffectMode == 30) {
                    // 35MM ANALOG DOUBLE EXPOSURE: Soft Dreamy Ghost + Optical Film Exposure + Smooth CONTR (1:1 parity with Photo Capture!)
                    float ang = (uStyleParams.z - 0.5) * 1.0472;
                    float ca = cos(ang);
                    float sa = sin(ang);
                    float zoom = 1.06 + uStyleParams.y * 0.14;
                    vec2 d = (uv - vec2(0.5)) / zoom;
                    vec2 rotD = vec2(d.x * ca - d.y * sa, d.x * sa + d.y * ca);
                    vec2 shift = vec2(0.015 + uStyleParams.y * 0.115, -(0.008 + uStyleParams.y * 0.052)) * (0.35 + 0.65 * uEffectIntensity);
                    vec2 gUv = rotD + vec2(0.5) - shift;
                    vec2 gClamped = clamp(gUv, 0.0, 1.0);
                    float edgeMask = smoothstep(0.0, 0.07, gUv.x) * smoothstep(1.0, 0.93, gUv.x) *
                                     smoothstep(0.0, 0.07, gUv.y) * smoothstep(1.0, 0.93, gUv.y);
                    // Dreamy 5-tap soft-focus ghost sample
                    vec2 gOff = uTexelSize * 3.2;
                    vec3 ghostRaw = texture2D(sTexture, gClamped).rgb * 0.44 + (
                        texture2D(sTexture, clamp(gClamped + vec2(gOff.x, 0.0), 0.0, 1.0)).rgb +
                        texture2D(sTexture, clamp(gClamped - vec2(gOff.x, 0.0), 0.0, 1.0)).rgb +
                        texture2D(sTexture, clamp(gClamped + vec2(0.0, gOff.y), 0.0, 1.0)).rgb +
                        texture2D(sTexture, clamp(gClamped - vec2(0.0, gOff.y), 0.0, 1.0)).rgb
                    ) * 0.14;
                    float tintStr = (0.14 + uStyleParams.w * 0.22) * uEffectIntensity;
                    vec3 primaryFilm = clamp(color * mix(vec3(1.0), vec3(1.04, 1.01, 0.96), tintStr), 0.0, 1.0);
                    float gLum = luma(ghostRaw);
                    vec3 ghostToned = clamp(mix(ghostRaw, vec3(gLum * 0.92, gLum * 0.99, gLum * 1.12), tintStr * 0.85), 0.0, 1.0);
                    float blendW = clamp(uEffectIntensity * 0.64 * edgeMask, 0.0, 0.68);
                    vec3 alphaMix = mix(primaryFilm, ghostToned, blendW);
                    vec3 screenMix = 1.0 - (1.0 - primaryFilm) * (1.0 - ghostToned * (blendW * 0.92));
                    float shadowRoom = 1.0 - smoothstep(0.32, 0.88, lum);
                    float screenShare = clamp((0.36 + uStyleParams.w * 0.44) * (0.45 + 0.55 * shadowRoom), 0.0, 0.86);
                    vec3 exposed = mix(alphaMix, screenMix, screenShare);
                    float cPop = 1.0 + (uStyleParams.w - 0.30) * 0.46 * uEffectIntensity;
                    vec3 graded = clamp((exposed - 0.5) * cPop + 0.5, 0.0, 1.0);
                    color = mix(color, graded, clamp(uEffectIntensity * 1.15, 0.0, 1.0));
                } else if (uEffectMode == 31) {
                    float gMask = 0.28 + 0.95 * (4.0 * lum * (1.0 - lum));
                    float grain = (paperHash(uv * 512.0 + vec2(uTime * 19.7, uTime * 31.3)) - 0.5) * 0.18 * gMask;
                    color = clamp(color + vec3(grain), 0.0, 1.0);
                } else if (uEffectMode == 32) {
                    vec3 fAcc = vec3(0.0);
                    for (int k = -4; k <= 4; k++) {
                        float fk = float(k);
                        vec3 sp = texture2D(sTexture, clamp(uv + vec2(fk * 0.024, 0.0), 0.0, 1.0)).rgb;
                        float br = smoothstep(0.76, 0.98, luma(sp));
                        fAcc += sp * (br * br) * (1.0 - abs(fk) * 0.16);
                    }
                    vec3 streak = (fAcc / 3.8) * vec3(0.25, 0.85, 1.38);
                    color = 1.0 - (1.0 - color) * (1.0 - clamp(streak, 0.0, 0.88));
                } else if (uEffectMode == 33) {
                    // REAL DSLR LONG EXPOSURE: Highlight-Extracted Light Trails + Silky ND-Filter Smooth + Subject Clarity (zero fake stripes!)
                    float hiCut = clamp(0.90 - uStyleParams.y * 0.34, 0.48, 0.90);
                    float silkSpread = (3.0 + 18.0 * uStyleParams.z) * (0.35 + 0.65 * clamp(uEffectIntensity, 0.10, 1.0));
                    vec2 stepUv = vec2(silkSpread * 0.35, 0.0) * uTexelSize;
                    vec3 silkAcc = vec3(0.0);
                    float silkW = 0.0;
                    vec3 trailAcc = vec3(0.0);
                    float trailW = 0.0;
                    for (int k = -6; k <= 6; k++) {
                        float fk = float(k);
                        vec3 sCol = texture2D(sTexture, clamp(uv + stepUv * fk, 0.0, 1.0)).rgb;
                        float env = exp(-(fk * fk) / 20.0);
                        float colDiff = length(sCol - color);
                        float sw = env * exp(-colDiff * (5.5 - uStyleParams.z * 2.2));
                        silkAcc += sCol * sw;
                        silkW += sw;
                        float hiM = smoothstep(hiCut, min(0.99, hiCut + 0.16), luma(sCol));
                        trailAcc += sCol * (hiM * hiM) * env;
                        trailW += env;
                    }
                    vec3 silkCol = silkAcc / max(silkW, 0.001);
                    vec3 realTrail = (trailAcc / max(trailW * 0.42, 0.001)) * (0.45 + uStyleParams.w * 0.95) * (0.40 + uEffectIntensity * 0.75);
                    float subjDist = length((sUv - vec2(0.5, 0.45)) * vec2(1.20, 0.86));
                    float bgSilk = smoothstep(0.18, 0.48, subjDist) * uStyleParams.z * (0.40 + 0.55 * uEffectIntensity);
                    vec3 baseC = mix(color, silkCol, clamp(bgSilk, 0.0, 0.88));
                    float richDark = 1.0 - (1.0 - smoothstep(0.0, 0.40, lum)) * 0.12 * uEffectIntensity;
                    baseC = clamp(baseC * richDark, 0.0, 1.0);
                    color = clamp(1.0 - (1.0 - baseC) * (1.0 - clamp(realTrail, 0.0, 0.88)), 0.0, 1.0);
                } else if (uEffectMode == 34) {
                    float waveY = 0.48 + 0.18 * sin(uv.x * 7.5 + uTime * 1.8);
                    float dRib = abs(uv.y - waveY);
                    float core = exp(-dRib * 75.0);
                    float halo = exp(-dRib * 18.0);
                    color = clamp(color + vec3(0.95, 0.28, 0.62) * halo * 0.42 + vec3(0.25, 0.82, 1.0) * core * 0.78, 0.0, 1.0);
                } else if (uEffectMode == 35) {
                    vec2 dp = uv - vec2(0.5, 0.22);
                    float r = length(dp);
                    float ring = pow(max(0.0, sin(r * 68.0)), 14.0) * smoothstep(0.10, 0.18, r) * (0.45 + 0.55 * sin(atan(dp.y, dp.x) * 3.0 + uTime * 0.6));
                    color = clamp(color + vec3(1.0, 0.96, 0.82) * ring * 0.55, 0.0, 1.0);
                } else if (uEffectMode == 36) {
                    if (uv.y < 0.18 || uv.y > 0.82) {
                        color = vec3(0.0);
                    }
                } else if (uEffectMode == 37) {
                    float smL = luma(color);
                    color = clamp(mix(vec3(smL), color, 1.18), 0.0, 1.0);
                } else if (uEffectMode == 38) {
                    // MASTER 35MM ANALOG FILM LIGHT LEAK & INSTANT BORDER (Static WYSIWYG in Photo Mode / Gentle Drift in Video Mode!)
                    float pLeak  = uStyleParams.y;
                    float pWarm  = uStyleParams.z;
                    float pFrame = uStyleParams.w;
                    float isVid  = uVideoFlags.x;
                    float rTime  = (isVid > 0.5) ? mod(uTime, 600.0) : 0.0;
                    float drift  = (isVid > 0.5) ? sin(rTime * 1.1) * 0.035 : 0.0;
                    vec3 c = mix(color, clamp(color * vec3(1.03, 1.00, 0.94) + vec3(0.015, 0.008, 0.002), 0.0, 1.0), 0.35);
                    float w1 = 0.08 + pLeak * 0.22;
                    float coreL  = exp(-pow((sUv.x - (0.03 + drift)) / (w1 * 0.65), 2.0)) * exp(-pow((sUv.y - 0.42) / 0.52, 2.0));
                    float plumeL = exp(-pow((sUv.x - (0.06 + drift)) / (w1 * 1.45), 2.0)) * exp(-pow((sUv.y - 0.46) / 0.68, 2.0));
                    float plumeR = exp(-length((sUv - vec2(0.96 - drift, 0.74)) * vec2(1.45, 0.95)) * (3.2 - pLeak * 1.35));
                    vec3 coreCol  = mix(vec3(1.0, 0.84, 0.36), vec3(1.0, 0.66, 0.78), pWarm);
                    vec3 plumeCol = mix(vec3(1.0, 0.36, 0.06), vec3(0.96, 0.14, 0.44), pWarm);
                    float leakGain = 0.42 + pLeak * 0.78;
                    vec3 leakRgb = (coreCol * coreL * 0.68 + plumeCol * (plumeL * 0.62 + plumeR * 0.48)) * leakGain;
                    c = 1.0 - (1.0 - c) * (1.0 - clamp(leakRgb, 0.0, 0.92));
                    if (pFrame > 0.06) {
                        float fOn = smoothstep(0.06, 0.18, pFrame);
                        float bw = 0.016 + pFrame * 0.026;
                        float botW = bw * 1.85;
                        float inB = max(max(smoothstep(bw + 0.002, bw - 0.002, sUv.x), smoothstep(1.0 - bw - 0.002, 1.0 - bw + 0.002, sUv.x)),
                                        max(smoothstep(bw + 0.002, bw - 0.002, sUv.y), smoothstep(1.0 - botW - 0.002, 1.0 - botW + 0.002, sUv.y)));
                        float hair = smoothstep(0.003, 0.0, abs(sUv.x - bw)) + smoothstep(0.003, 0.0, abs(sUv.x - (1.0 - bw))) +
                                     smoothstep(0.003, 0.0, abs(sUv.y - bw)) + smoothstep(0.003, 0.0, abs(sUv.y - (1.0 - botW)));
                        vec3 paper = vec3(0.965, 0.952, 0.918) + (paperHash(floor(sUv * 420.0)) - 0.5) * 0.018;
                        c *= (1.0 - clamp(hair, 0.0, 1.0) * 0.18 * fOn);
                        c = mix(c, paper, inB * fOn);
                    }
                    color = clamp(c, 0.0, 1.0);
                }
                color = mix(baseEffectColor, color, clamp(uEffectIntensity, 0.0, 1.0));
                }

                // =========================================================================
                // SLOT 2: ATMOS LAYER (1..5 LIGHTS, 6..10 ANIMATED NATURE WEATHER)
                // Thermal-scaled via uVideoFlags.y and bypassed during RAW hold-to-compare
                // =========================================================================
                if (uBaseFlags.w < 0.5 && uAtmosMode > 0) {
                    float aInt = clamp(uAtmosParams.x, 0.0, 1.0) * clamp(uVideoFlags.y, 0.35, 1.0);
                    if (aInt > 0.01) {
                        if (uAtmosMode == 1) {
                            // 1. MASTER CINESTILL 800T / PRO-MIST HALATION: Dual-Ring 16-Tap Radial Optical Bloom (1:1 parity with Saved Photo!)
                            float th = mix(0.90, 0.62, uAtmosParams.y);
                            vec2 r1 = uTexelSize * (5.5 + uAtmosParams.z * 11.5);
                            vec2 r2 = uTexelSize * (15.0 + uAtmosParams.z * 34.0);
                            vec3 hInner = vec3(0.0);
                            vec3 hOuter = vec3(0.0);
                            for (int k = 0; k < 8; k++) {
                                float a1 = float(k) * 0.785398;
                                float a2 = a1 + 0.392699;
                                vec3 s1 = texture2D(sTexture, clamp(uv + vec2(cos(a1), sin(a1)) * r1, 0.0, 1.0)).rgb;
                                vec3 s2 = texture2D(sTexture, clamp(uv + vec2(cos(a2), sin(a2)) * r2, 0.0, 1.0)).rgb;
                                float b1 = smoothstep(th, min(0.99, th + 0.22), luma(s1));
                                float b2 = smoothstep(th, min(0.99, th + 0.22), luma(s2));
                                hInner += s1 * (b1 * b1);
                                hOuter += s2 * (b2 * b2);
                            }
                            vec3 rawBloom = (hInner * 0.56 + hOuter * 0.44) / 3.4;
                            vec3 tint = mix(vec3(1.05, 1.02, 0.98), vec3(1.46, 0.44, 0.16), uAtmosParams.w);
                            vec3 halo = rawBloom * tint;
                            float edgeWrap = 1.0 - smoothstep(0.76, 0.98, lum) * 0.50;
                            vec3 haloScaled = clamp(halo * (1.22 * aInt * edgeWrap), 0.0, 0.88);
                            vec3 screened = 1.0 - (1.0 - color) * (1.0 - haloScaled);
                            vec3 dyeTint = mix(vec3(0.08, 0.08, 0.09), vec3(0.24, 0.052, 0.014), uAtmosParams.w);
                            float dyeMask = 1.0 - smoothstep(0.60, 0.94, lum);
                            vec3 hFinal = screened + halo * dyeTint * aInt * (0.42 + 0.58 * dyeMask);
                            hFinal = hFinal / (vec3(1.0) + max(hFinal - vec3(0.88), vec3(0.0)) * 0.65);
                            color = clamp(hFinal, 0.0, 1.0);
                        } else if (uAtmosMode == 2) {
                            // 2. MASTER PANAVISION ANAMORPHIC STREAK FLARE: 17-Tap Specular Horizontal Beam + White-Hot Core (Blue <-> Gold, 1:1 with Photo!)
                            float th = mix(0.96, 0.74, uAtmosParams.y);
                            float span = 0.008 + uAtmosParams.z * 0.032;
                            vec3 wingAcc = vec3(0.0);
                            vec3 coreAcc = vec3(0.0);
                            float wingW = 0.0;
                            float coreW = 0.0;
                            for (int k = -8; k <= 8; k++) {
                                float fk = float(k);
                                vec3 sp = texture2D(sTexture, clamp(uv + vec2(fk * span, 0.0), 0.0, 1.0)).rgb;
                                float br = smoothstep(th, min(0.995, th + 0.14), luma(sp));
                                float peak = br * br * br;
                                float wWing = exp(-(fk * fk) / 36.0);
                                float wCore = exp(-(fk * fk) / 10.0);
                                wingAcc += sp * peak * wWing;
                                coreAcc += sp * peak * wCore;
                                wingW += wWing;
                                coreW += wCore;
                            }
                            vec3 fTint = mix(vec3(0.20, 0.78, 1.48), vec3(1.45, 0.94, 0.26), uAtmosParams.w);
                            vec3 coreTint = mix(fTint, vec3(1.15, 1.15, 1.18), 0.45);
                            float wingGuard = 1.0 - smoothstep(0.82, 0.99, lum) * 0.48;
                            vec3 wing = (wingAcc / max(wingW * 0.28, 0.001)) * fTint * wingGuard;
                            vec3 needle = (coreAcc / max(coreW * 0.26, 0.001)) * coreTint;
                            vec3 totalFlare = clamp((wing * 1.15 + needle * 0.95) * aInt, 0.0, 0.92);
                            vec3 screened = 1.0 - (1.0 - color) * (1.0 - totalFlare);
                            screened = screened / (vec3(1.0) + max(screened - vec3(0.90), vec3(0.0)) * 0.55);
                            color = clamp(screened, 0.0, 1.0);
                        } else if (uAtmosMode == 3) {
                            // 3. MASTER CYBERPUNK NEON RIM: Smoothed Beard-Safe Contours + Spatial Neon Tube Bloom + Deep Midnight Grade (1:1 with Photo!)
                            vec2 eStep = uTexelSize * 2.4;
                            float lTL = luma(smoothSample(clamp(uv + vec2(-eStep.x, -eStep.y), 0.0, 1.0), 1.6));
                            float lTR = luma(smoothSample(clamp(uv + vec2( eStep.x, -eStep.y), 0.0, 1.0), 1.6));
                            float lBL = luma(smoothSample(clamp(uv + vec2(-eStep.x,  eStep.y), 0.0, 1.0), 1.6));
                            float lBR = luma(smoothSample(clamp(uv + vec2( eStep.x,  eStep.y), 0.0, 1.0), 1.6));
                            float gx = (lTR + lBR) - (lTL + lBL);
                            float gy = (lBL + lBR) - (lTL + lTR);
                            float cleanEdge = clamp(sqrt(gx * gx + gy * gy) * 1.65, 0.0, 1.0);
                            float edgeTh = mix(0.34, 0.12, uAtmosParams.y);
                            float core = smoothstep(edgeTh, edgeTh + 0.24, cleanEdge);
                            // Real spatial neon aura around contours (4-direction halo glow)
                            vec2 hStep = uTexelSize * 6.5;
                            float hAvg = (
                                abs(luma(texture2D(sTexture, clamp(uv + vec2(hStep.x, 0.0), 0.0, 1.0)).rgb) - lum) +
                                abs(luma(texture2D(sTexture, clamp(uv - vec2(hStep.x, 0.0), 0.0, 1.0)).rgb) - lum) +
                                abs(luma(texture2D(sTexture, clamp(uv + vec2(0.0, hStep.y), 0.0, 1.0)).rgb) - lum) +
                                abs(luma(texture2D(sTexture, clamp(uv - vec2(0.0, hStep.y), 0.0, 1.0)).rgb) - lum)
                            ) * 0.52;
                            float aura = smoothstep(max(0.05, edgeTh * 0.65), edgeTh + 0.28, hAvg);
                            // Smooth continuous dual-color cyber neon spectrum (matches Photo Capture 1:1!)
                            float hPhase = uAtmosParams.z * 0.85;
                            vec3 cA = pow(clamp(vec3(0.5) + 0.5 * cos(6.28318 * (hPhase + vec3(0.55, 0.22, 0.02))), 0.02, 1.0), vec3(0.72));
                            vec3 cB = pow(clamp(vec3(0.5) + 0.5 * cos(6.28318 * (hPhase + 0.34 + vec3(0.55, 0.22, 0.02))), 0.02, 1.0), vec3(0.72));
                            vec3 neonCol = mix(cA, cB, clamp(sUv.x * 0.58 + sUv.y * 0.42, 0.0, 1.0));
                            vec3 hotCoreCol = mix(neonCol, vec3(1.0, 0.98, 1.0), 0.68);
                            // Deep cyberpunk midnight-indigo backdrop (zero dull grey wall!)
                            float darkAmt = clamp(uAtmosParams.w * aInt, 0.0, 1.0);
                            vec3 deepGrade = pow(clamp(color, 0.0, 1.0), vec3(1.0 + darkAmt * 1.45)) * mix(1.0, 0.24, darkAmt);
                            vec3 backdrop = clamp(deepGrade * mix(vec3(1.0), vec3(0.84, 0.90, 1.12), darkAmt * 0.72) + vec3(0.018, 0.024, 0.068) * darkAmt, 0.0, 1.0);
                            vec3 spill = neonCol * (aura * 0.82 * aInt);
                            vec3 litBase = 1.0 - (1.0 - backdrop) * (1.0 - clamp(spill, 0.0, 0.90));
                            color = clamp(litBase + hotCoreCol * (core * 0.95 * aInt) + neonCol * (aura * 0.24 * aInt), 0.0, 1.0);
                        } else if (uAtmosMode == 4) {
                            // 4. MASTER K9 OPTICAL CRYSTAL PRISM: Center-Safe 5-Band Dispersion + Angled Glass Facet + Bevel Caustics (1:1 with Photo!)
                            vec2 d = sUv - vec2(0.5, 0.46);
                            float rad = length(d * vec2(1.05, 1.0));
                            float edgeZone = smoothstep(0.16, 0.56, rad);
                            float axisAng = (uAtmosParams.z - 0.5) * 3.14159;
                            vec2 axisVec = vec2(cos(axisAng), sin(axisAng));
                            vec2 perpVec = vec2(-axisVec.y, axisVec.x);
                            vec2 dispDir = mix(uv - vec2(0.5), axisVec * (0.30 + rad * 0.72), 0.52) * ((0.006 + uAtmosParams.y * 0.030) * aInt * (0.12 + edgeZone * 1.38));
                            float r = texture2D(sTexture, clamp(uv + dispDir * 1.20, 0.0, 1.0)).r;
                            vec3 sY = texture2D(sTexture, clamp(uv + dispDir * 0.58, 0.0, 1.0)).rgb;
                            float y = sY.r * 0.38 + sY.g * 0.62;
                            float g = color.g;
                            vec3 sC = texture2D(sTexture, clamp(uv - dispDir * 0.58, 0.0, 1.0)).rgb;
                            float c = sC.g * 0.52 + sC.b * 0.48;
                            float b = texture2D(sTexture, clamp(uv - dispDir * 1.20, 0.0, 1.0)).b;
                            vec3 spec = vec3(r * 0.76 + y * 0.24, g * 0.68 + y * 0.16 + c * 0.16, b * 0.76 + c * 0.24);
                            float facetPos = dot(d, perpVec);
                            float absFacet = abs(facetPos);
                            float facetMask = smoothstep(0.20, 0.44, absFacet) * (0.45 + 0.55 * edgeZone);
                            vec2 refUv = clamp(uv - perpVec * (facetPos * 0.44) + axisVec * 0.055, 0.0, 1.0);
                            vec2 refSplit = axisVec * ((0.008 + uAtmosParams.y * 0.018) * aInt);
                            vec3 refCol = vec3(
                                texture2D(sTexture, clamp(refUv + refSplit, 0.0, 1.0)).r,
                                texture2D(sTexture, refUv).g,
                                texture2D(sTexture, clamp(refUv - refSplit, 0.0, 1.0)).b
                            );
                            vec3 glassMix = mix(spec, 1.0 - (1.0 - spec) * (1.0 - refCol * 0.48), facetMask * (0.28 + uAtmosParams.w * 0.46) * aInt);
                            float bevelLine = exp(-pow((absFacet - 0.30) * 11.0, 2.0)) * smoothstep(0.18, 0.46, rad);
                            float ph = (absFacet - 0.22) * 28.0 + dot(d, axisVec) * 4.0;
                            vec3 causticRgb = clamp(vec3(0.5) + 0.5 * cos(ph + vec3(0.0, 2.094, 4.188)), 0.0, 1.0);
                            float brightDrive = 0.42 + 0.58 * luma(refCol);
                            float wallGuard = 1.0 - smoothstep(0.84, 0.99, lum) * 0.48;
                            vec3 causticLight = causticRgb * bevelLine * brightDrive * wallGuard * (0.26 + uAtmosParams.w * 0.58) * aInt;
                            vec3 screened = 1.0 - (1.0 - glassMix) * (1.0 - clamp(causticLight, 0.0, 0.78));
                            color = mix(color, clamp(screened, 0.0, 1.0), clamp(aInt * 1.05, 0.0, 1.0));
                        } else if (uAtmosMode == 5) {
                            // 5. MASTER CYBERPUNK VHS GLITCH: Upright Multi-Width Signal Tears + Datamosh Blocks + Dynamic RGB Split + CRT Scanlines (1:1 with Photo!)
                            float rgbAmt = uAtmosParams.y;
                            float waveAmt = uAtmosParams.z;
                            float noiseAmt = uAtmosParams.w;
                            float tStep = floor(uTime * 11.0);

                            // Multi-width horizontal VHS tear bands aligned upright with screen sUv.y
                            float bandCoarse = floor(sUv.y * 14.0);
                            float trigCoarse = step(0.84 - waveAmt * 0.24, paperHash(vec2(bandCoarse, tStep * 0.73)));
                            float tearCoarse = trigCoarse * (paperHash(vec2(bandCoarse * 3.7, tStep + 5.1)) - 0.5) * (0.045 + waveAmt * 0.11) * aInt;

                            float bandFine = floor(sUv.y * 46.0);
                            float trigFine = step(0.88 - waveAmt * 0.22, paperHash(vec2(bandFine, tStep * 1.17 + 11.3)));
                            float tearFine = trigFine * (paperHash(vec2(bandFine * 5.3, tStep + 19.7)) - 0.5) * (0.032 + waveAmt * 0.085) * aInt;

                            vec2 blkCell = floor(sUv * vec2(16.0, 30.0));
                            float trigBlk = step(0.955 - waveAmt * 0.075, paperHash(blkCell + vec2(tStep * 1.9, tStep * 0.6)));
                            float tearBlk = trigBlk * (paperHash(blkCell * 1.9 + vec2(7.1, tStep)) - 0.5) * (0.045 + waveAmt * 0.075) * aInt;

                            float trackWave = sin(sUv.y * 34.0 + uTime * 7.5) * 0.0032 * waveAmt * aInt;
                            float totalShiftX = tearCoarse + tearFine + tearBlk + trackWave;
                            float tornMask = clamp(trigCoarse + trigFine + trigBlk, 0.0, 1.0);

                            float baseRgb = (0.0022 + rgbAmt * 0.0115) * aInt;
                            float rgbOff = baseRgb * (1.0 + tornMask * 2.35);
                            float rgbY = baseRgb * 0.18 * (trigFine - trigCoarse);
                            vec2 gUv = vec2(clamp(uv.x + totalShiftX, 0.0, 1.0), uv.y);
                            float gR = texture2D(sTexture, clamp(gUv + vec2(rgbOff, rgbY), 0.0, 1.0)).r;
                            float gG = texture2D(sTexture, gUv).g;
                            float gB = texture2D(sTexture, clamp(gUv - vec2(rgbOff, -rgbY), 0.0, 1.0)).b;
                            vec3 glitchCol = vec3(gR, gG, gB);

                            float polarity = step(0.5, paperHash(vec2(bandFine + bandCoarse, tStep + 23.0)));
                            vec3 cyberTint = mix(vec3(0.06, 0.92, 1.0), vec3(1.0, 0.16, 0.72), polarity);
                            glitchCol = mix(glitchCol, glitchCol * (0.86 + cyberTint * 0.34) + cyberTint * 0.09, tornMask * (0.30 + rgbAmt * 0.42) * aInt);

                            float scanLine = sin(sUv.y * 520.0) * (0.032 + noiseAmt * 0.055) * aInt;
                            float snowR = paperHash(floor(sUv * 420.0) + vec2(tStep * 13.0, 1.7)) - 0.5;
                            float snowG = paperHash(floor(sUv * 420.0) + vec2(tStep * 13.0 + 4.3, 9.1)) - 0.5;
                            float snowB = paperHash(floor(sUv * 420.0) + vec2(tStep * 13.0 + 8.7, 3.5)) - 0.5;
                            float snowGain = (0.08 + noiseAmt * 0.28) * (0.65 + tornMask * 1.15) * aInt;
                            glitchCol = clamp(glitchCol + vec3(snowR, snowG, snowB) * snowGain - vec3(scanLine), 0.0, 1.0);
                            glitchCol = clamp((glitchCol - 0.5) * (1.0 + 0.14 * aInt) + 0.5, 0.0, 1.0);
                            color = mix(color, glitchCol, clamp(aInt * 1.05, 0.0, 1.0));
        """

        private const val FRAGMENT_SHADER_PART4 = """
                        } else if (uAtmosMode == 6) {
                            // 6. MASTER GOLDEN-HOUR VOLUMETRIC SUNBEAMS: Static WYSIWYG in Photo Mode / Animated in Video Mode (1:1 with Saved Photo!)
                            float asp = 0.75;
                            float natT = (uVideoFlags.x > 0.5) ? (14.5 + uTime) : 14.5;
                            float animT = (uVideoFlags.x > 0.5) ? uTime : 0.0;
                            float p1 = uAtmosParams.y;
                            float p2 = uAtmosParams.z;
                            float p3 = uAtmosParams.w;
                            vec2 src = vec2(0.06 + p1 * 0.88, -0.10);
                            vec2 d = (sUv - src) * vec2(asp, 1.0);
                            float ang = atan(d.y, d.x);
                            float dist = length(d);

                            float r1 = pow(0.5 + 0.5 * sin(ang * 10.5 + 0.4 + animT * 0.14), 3.2);
                            float r2 = pow(0.5 + 0.5 * sin(ang * 19.0 - 1.3 - animT * 0.11), 4.5);
                            float r3 = pow(0.5 + 0.5 * sin(ang * 31.0 + 2.1 + animT * 0.08), 5.5);
                            float hazeTurb = 0.72 + 0.28 * nValue(vec2(ang * 5.0, dist * 3.4 - natT * 0.12));
                            float rayMask = clamp((r1 * 0.58 + r2 * 0.46 + r3 * 0.32) * hazeTurb, 0.0, 1.25);
                            float beamFalloff = exp(-dist * 1.18) * smoothstep(0.0, 0.12, dist);
                            float shafts = rayMask * beamFalloff;
                            float solarCore = exp(-dist * 2.55) * 0.62;
                            float softAura = exp(-dist * 1.35) * 0.24;

                            float gapShade = (1.0 - clamp(shafts * 1.15 + solarCore, 0.0, 1.0));
                            vec3 coolShadow = mix(vec3(1.0), vec3(0.84, 0.87, 0.94), gapShade * 0.36 * aInt);
                            vec3 litBase = color * coolShadow;

                            vec3 warmTint = mix(vec3(1.0, 0.94, 0.80), vec3(1.0, 0.68, 0.18), p2);
                            vec3 beamCoreCol = mix(warmTint, vec3(1.0, 0.98, 0.90), 0.32);

                            float glazeAmt = clamp((shafts * 0.58 + softAura * 0.42) * aInt, 0.0, 0.68);
                            vec3 glazed = mix(litBase, litBase * mix(vec3(1.0), warmTint * 1.14, 0.78) + warmTint * 0.14, glazeAmt);
                            vec3 lightAdd = (beamCoreCol * shafts * 0.62 + warmTint * solarCore * 0.54) * aInt;
                            vec3 outC = 1.0 - (1.0 - glazed) * (1.0 - clamp(lightAdd, 0.0, 0.84));

                            if (p3 > 0.01) {
                                vec2 mUv1 = vec2(sUv.x * asp, sUv.y) * 9.5 + vec2(natT * 0.06, -natT * 0.09);
                                vec2 mc1 = floor(mUv1);
                                vec2 mf1 = fract(mUv1);
                                vec2 j1 = nHash2(mc1 + vec2(4.1, 9.7));
                                float d1 = length(mf1 - (0.18 + j1 * 0.64));
                                float rSz1 = 0.055 + j1.x * 0.095;
                                float mote1 = smoothstep(rSz1, rSz1 * 0.18, d1) * step(0.96 - p3 * 0.44, paperHash(mc1 + vec2(17.3, 2.9)));

                                vec2 mUv2 = vec2(sUv.x * asp, sUv.y) * 19.0 + vec2(-natT * 0.04, -natT * 0.14);
                                vec2 mc2 = floor(mUv2);
                                vec2 mf2 = fract(mUv2);
                                vec2 j2 = nHash2(mc2 + vec2(23.7, 5.3));
                                float d2 = length(mf2 - (0.16 + j2 * 0.68));
                                float rSz2 = 0.045 + j2.y * 0.065;
                                float mote2 = smoothstep(rSz2, rSz2 * 0.15, d2) * step(0.97 - p3 * 0.42, paperHash(mc2 + vec2(8.1, 31.4)));

                                float beamBoost = 0.52 + clamp(shafts * 1.65 + solarCore, 0.0, 1.15);
                                float dustGain = clamp(0.42 + p3 * 0.68, 0.0, 1.0);
                                float dustGlow = (mote1 * 0.72 + mote2 * 0.58) * dustGain * beamBoost * aInt;
                                vec3 dustCol = mix(warmTint, vec3(1.0, 0.98, 0.86), 0.55);
                                outC = 1.0 - (1.0 - outC) * (1.0 - clamp(dustCol * dustGlow, 0.0, 0.86));
                                outC = mix(outC, clamp(outC + dustCol * 0.24, 0.0, 1.0), clamp(dustGlow * 0.55, 0.0, 0.6));
                            }
                            outC = outC / (vec3(1.0) + max(outC - vec3(0.90), vec3(0.0)) * 0.55);
                            color = clamp(outC, 0.0, 1.0);
                        } else if (uAtmosMode == 7) {
                            // 7. MASTER CINEMA MONSOON RAIN: Static WYSIWYG in Photo Mode / Falling in Video Mode + In-Place Count Control (1:1 with Photo!)
                            float asp = 0.75;
                            float natT = (uVideoFlags.x > 0.5) ? (14.5 + uTime) : 14.5;
                            float faceClear = smoothstep(0.11, 0.34, length((sUv - vec2(0.5, 0.44)) * vec2(1.15, 0.95)));
                            float p1 = uAtmosParams.y;
                            float p2 = uAtmosParams.z;
                            float p3 = uAtmosParams.w;
                            float slant = (p2 - 0.5) * 0.62;

                            float dropRim = 0.0;
                            float dropSpec = 0.0;
                            float dropShade = 0.0;
                            vec3 baseCol = color;
                            if (p3 > 0.01) {
                                vec2 dGrid = vec2(sUv.x * asp, sUv.y) * vec2(5.2, 5.2) + vec2(0.0, -natT * 0.05);
                                vec2 dCell = floor(dGrid);
                                vec2 dF = fract(dGrid);
                                vec2 dj = nHash2(dCell + vec2(7.3, 14.9));
                                float dActive = step(0.97 - p3 * 0.52, paperHash(dCell + vec2(3.1, 29.4)));
                                vec2 dCenter = 0.22 + dj * 0.56;
                                vec2 dp = dF - dCenter;
                                float tearY = dp.y * (dp.y < 0.0 ? 1.18 : 0.86);
                                float dRad = 0.10 + dj.x * 0.11;
                                float dDist = length(vec2(dp.x, tearY));
                                float inDrop = smoothstep(dRad, dRad * 0.72, dDist) * dActive * (0.28 + 0.72 * faceClear);
                                if (inDrop > 0.01) {
                                    vec2 refrOff = -(dp / max(dRad, 0.01)) * 0.024 * inDrop * aInt;
                                    vec3 refrCol = texture2D(sTexture, clamp(uv + refrOff, 0.0, 1.0)).rgb;
                                    baseCol = mix(baseCol, refrCol * 1.06, inDrop * clamp(0.85 * aInt, 0.0, 0.95));
                                    dropSpec = smoothstep(dRad * 0.44, dRad * 0.08, length(dp - vec2(-dRad * 0.28, -dRad * 0.30))) * inDrop;
                                    dropRim = smoothstep(dRad * 0.62, dRad * 0.94, dDist) * inDrop * smoothstep(-dRad, dRad * 0.5, dp.y);
                                    dropShade = smoothstep(dRad * 0.74, dRad * 1.02, dDist) * (1.0 - smoothstep(dRad * 0.96, dRad * 1.12, dDist)) * dActive * (0.28 + 0.72 * faceClear);
                                }
                            }

                            float bLum = luma(baseCol);
                            vec3 overcast = mix(vec3(bLum), baseCol, 0.84) * vec3(0.89, 0.94, 1.03);
                            overcast = clamp((overcast - 0.5) * 1.08 + 0.48, 0.0, 1.0);
                            vec3 rainBase = mix(baseCol, overcast, 0.34 * aInt);

                            float streakVal = 0.0;
                            if (p1 > 0.01) {
                                vec2 rUv1 = vec2((sUv.x - sUv.y * slant) * asp, sUv.y) * vec2(22.0, 4.8) - vec2(0.0, natT * 4.4);
                                vec2 rc1 = floor(rUv1);
                                vec2 rf1 = fract(rUv1);
                                vec2 rj1 = nHash2(rc1 + vec2(2.7, 11.3));
                                float x1 = abs(rf1.x - (0.18 + rj1.x * 0.64));
                                float len1 = smoothstep(0.05, 0.34, rf1.y) * (1.0 - smoothstep(0.68, 0.96, rf1.y));
                                float s1 = smoothstep(0.085, 0.014, x1) * len1 * step(0.98 - p1 * 0.62, paperHash(rc1 + vec2(15.1, 3.7)));

                                vec2 rUv2 = vec2((sUv.x - sUv.y * slant) * asp, sUv.y) * vec2(33.0, 6.8) - vec2(0.0, natT * 3.1);
                                vec2 rc2 = floor(rUv2);
                                vec2 rf2 = fract(rUv2);
                                vec2 rj2 = nHash2(rc2 + vec2(19.3, 7.7));
                                float x2 = abs(rf2.x - (0.16 + rj2.x * 0.68));
                                float len2 = smoothstep(0.08, 0.38, rf2.y) * (1.0 - smoothstep(0.66, 0.94, rf2.y));
                                float s2 = smoothstep(0.095, 0.018, x2) * len2 * step(0.98 - p1 * 0.58, paperHash(rc2 + vec2(27.9, 9.1)));

                                vec2 rUv3 = vec2((sUv.x - sUv.y * slant) * asp, sUv.y) * vec2(48.0, 9.6) - vec2(0.0, natT * 2.1);
                                vec2 rc3 = floor(rUv3);
                                vec2 rf3 = fract(rUv3);
                                vec2 rj3 = nHash2(rc3 + vec2(41.2, 5.4));
                                float x3 = abs(rf3.x - (0.15 + rj3.x * 0.70));
                                float s3 = smoothstep(0.11, 0.025, x3) * smoothstep(0.10, 0.45, rf3.y) * (1.0 - smoothstep(0.62, 0.92, rf3.y)) * step(0.98 - p1 * 0.54, paperHash(rc3 + vec2(8.3, 37.1)));

                                streakVal = clamp((s1 * 0.72 + s2 * 0.46 + s3 * 0.26) * aInt, 0.0, 0.95);
                            }
                            vec3 streakCol = vec3(0.84, 0.93, 1.0);
                            vec3 outR = mix(rainBase, vec3(0.92, 0.97, 1.0), streakVal * 0.56) + streakCol * (streakVal * 0.34);
                            outR = outR * (1.0 - dropShade * 0.26 * aInt) + vec3(0.95, 0.99, 1.0) * (dropSpec * 0.74 + dropRim * 0.30) * aInt;
                            color = clamp(outR, 0.0, 1.0);
                        } else if (uAtmosMode == 8) {
                            // 8. MASTER 3-DEPTH OPTICAL BOKEH SNOWFALL: Static WYSIWYG in Photo Mode / Drifting in Video Mode + In-Place Count Control (1:1 with Photo!)
                            float asp = 0.75;
                            float natT = (uVideoFlags.x > 0.5) ? (14.5 + uTime) : 14.5;
                            float animT = (uVideoFlags.x > 0.5) ? uTime : 0.0;
                            float faceClear = smoothstep(0.11, 0.34, length((sUv - vec2(0.5, 0.44)) * vec2(1.15, 0.95)));
                            float p1 = uAtmosParams.y;
                            float p2 = uAtmosParams.z;
                            float p3 = uAtmosParams.w;
                            float drift = (p3 - 0.5) * 0.85;
                            float sz = 0.055 + p1 * 0.135;

                            vec3 winterBase = mix(color, color * vec3(0.91, 0.95, 1.02) * 0.94, 0.24 * aInt);

                            float flk1 = 0.0;
                            float rim1 = 0.0;
                            float flk2 = 0.0;
                            float flk3 = 0.0;
                            if (p2 > 0.01) {
                                vec2 pUv1 = vec2((sUv.x - sUv.y * drift * 0.35) * asp, sUv.y) * 5.2 + vec2(sin(sUv.y * 3.2 + natT * 0.7) * 0.20 - animT * drift * 0.75, -natT * 0.85);
                                vec2 c1 = floor(pUv1);
                                vec2 f1 = fract(pUv1);
                                vec2 j1 = nHash2(c1 + vec2(11.7, 3.3));
                                float r1 = sz * (1.10 + j1.y * 0.65);
                                float d1 = length(f1 - (0.20 + j1 * 0.60));
                                float h1 = step(0.97 - p2 * 0.48, paperHash(c1 + vec2(21.1, 6.7))) * (0.18 + 0.82 * faceClear);
                                flk1 = smoothstep(r1 * 1.18, r1 * 0.28, d1) * h1;
                                rim1 = smoothstep(r1 * 1.24, r1 * 0.88, d1) * (1.0 - smoothstep(r1 * 0.90, r1 * 0.45, d1)) * h1;

                                vec2 pUv2 = vec2((sUv.x - sUv.y * drift * 0.28) * asp, sUv.y) * 11.5 + vec2(cos(sUv.y * 4.5 + natT * 0.9) * 0.22 - animT * drift, -natT * 1.18);
                                vec2 c2 = floor(pUv2);
                                vec2 f2 = fract(pUv2);
                                vec2 j2 = nHash2(c2 + vec2(31.7, 17.1));
                                float r2 = sz * (0.60 + j2.x * 0.48);
                                float d2 = length(f2 - (0.18 + j2 * 0.64));
                                flk2 = smoothstep(r2, r2 * 0.22, d2) * step(0.96 - p2 * 0.56, paperHash(c2 + vec2(5.9, 29.3)));

                                vec2 pUv3 = vec2((sUv.x - sUv.y * drift * 0.20) * asp, sUv.y) * 21.5 + vec2(sin(sUv.y * 6.0 - natT * 0.6) * 0.18 - animT * drift * 0.55, -natT * 0.68);
                                vec2 c3 = floor(pUv3);
                                vec2 f3 = fract(pUv3);
                                vec2 j3 = nHash2(c3 + vec2(47.3, 12.9));
                                float r3 = sz * (0.38 + j3.y * 0.34);
                                float d3 = length(f3 - (0.16 + j3 * 0.68));
                                flk3 = smoothstep(r3, r3 * 0.20, d3) * step(0.96 - p2 * 0.58, paperHash(c3 + vec2(13.7, 41.1)));
                            }

                            float snowAlpha = clamp((flk1 * 0.72 + flk2 * 0.88 + flk3 * 0.54) * aInt, 0.0, 0.96);
                            vec3 snowCol = vec3(0.97, 0.99, 1.0);
                            vec3 outS = winterBase * (1.0 - rim1 * 0.14 * aInt);
                            outS = mix(outS, snowCol, snowAlpha * 0.78) + snowCol * (snowAlpha * 0.24);
                            color = clamp(outS, 0.0, 1.0);
                        } else if (uAtmosMode == 9) {
                            // 9. MASTER VOLUMETRIC ROLLING FBM MIST: Static WYSIWYG in Photo Mode / Rolling in Video Mode (1:1 with Photo!)
                            float asp = 0.75;
                            float natT = (uVideoFlags.x > 0.5) ? (14.5 + uTime) : 14.5;
                            float p1 = uAtmosParams.y;
                            float p2 = uAtmosParams.z;
                            float p3 = uAtmosParams.w;
                            float fogLine = 1.0 - clamp(0.14 + p1 * 0.78, 0.14, 0.92);
                            float softSpan = 0.14 + p2 * 0.42;

                            float cloudA = nFbm(vec2(sUv.x * asp * 2.6 + natT * 0.07, sUv.y * 3.1 - natT * 0.03));
                            float cloudB = nFbm(vec2(sUv.x * asp * 4.8 - natT * 0.05 + cloudA * 0.8, sUv.y * 5.2 + natT * 0.02));
                            float billow = clamp(cloudA * 0.62 + cloudB * 0.38, 0.0, 1.0);

                            float organicTop = fogLine + (billow - 0.5) * (0.20 + p2 * 0.24);
                            float heightMask = smoothstep(organicTop - softSpan, organicTop + softSpan * 0.72, sUv.y);
                            float upperWisp = smoothstep(organicTop - softSpan * 1.55, organicTop + 0.04, sUv.y) * smoothstep(0.46, 0.86, billow) * 0.38;
                            float fogDensity = clamp((heightMask * (0.52 + 0.58 * billow) + upperWisp) * aInt * (0.64 + p2 * 0.36), 0.0, 0.90);

                            vec3 fogBase = mix(vec3(0.76, 0.85, 0.95), vec3(0.99, 0.88, 0.70), p3);
                            vec3 fogHighlight = mix(vec3(0.92, 0.96, 1.0), vec3(1.0, 0.95, 0.84), p3);
                            vec3 fogShade = mix(vec3(0.48, 0.58, 0.72), vec3(0.74, 0.60, 0.46), p3);

                            vec3 mistyScene = mix(color, color * mix(vec3(0.86, 0.90, 0.96), vec3(0.96, 0.91, 0.84), p3), aInt * 0.28);
                            vec3 cloudCol = mix(fogShade, mix(fogBase, fogHighlight, smoothstep(0.32, 0.78, billow)), 0.78);
                            float crestGlow = exp(-pow((sUv.y - organicTop) * 5.5, 2.0)) * billow * 0.24 * aInt;
                            vec3 outM = mix(mistyScene, cloudCol, fogDensity);
                            outM = 1.0 - (1.0 - outM) * (1.0 - clamp(fogHighlight * crestGlow, 0.0, 0.45));
                            color = clamp(outM, 0.0, 1.0);
                        } else if (uAtmosMode == 10) {
                            // 10. MASTER BIOLUMINESCENT FIREFLIES & ROSE PETALS: Static WYSIWYG in Photo Mode / Animated in Video Mode + In-Place Count Control (1:1 with Photo!)
                            float asp = 0.75;
                            float natT = (uVideoFlags.x > 0.5) ? (14.5 + uTime) : 14.5;
                            float faceClear = smoothstep(0.11, 0.34, length((sUv - vec2(0.5, 0.44)) * vec2(1.15, 0.95)));
                            float p1 = uAtmosParams.y;
                            float p2 = uAtmosParams.z;
                            float p3 = uAtmosParams.w;
                            float orbRad = 0.065 + p2 * 0.135;
                            float petalBlend = clamp(p3, 0.0, 1.0);

                            vec3 twiTint = mix(vec3(0.86, 0.90, 1.02), vec3(0.98, 0.90, 0.95), petalBlend);
                            vec3 baseF = mix(color, pow(clamp(color, 0.0, 1.0), vec3(1.12)) * twiTint, 0.26 * aInt);

                            vec3 glowAcc = vec3(0.0);
                            vec3 petalColAcc = vec3(0.0);
                            float petalMaskAcc = 0.0;

                            if (p1 > 0.01) {
                                vec2 g1 = vec2(sUv.x * asp, sUv.y) * 5.4 + vec2(sin(natT * 0.38 + sUv.y * 2.8) * 0.26, cos(natT * 0.32 + sUv.x * 2.4) * 0.22 - natT * 0.14);
                                vec2 c1 = floor(g1);
                                vec2 f1 = fract(g1);
                                vec2 j1 = nHash2(c1 + vec2(9.1, 17.3));
                                float id1 = paperHash(c1 + vec2(3.7, 25.1));
                                float active1 = step(0.96 - p1 * 0.54, id1);
                                vec2 pos1 = 0.22 + j1 * 0.56 + vec2(sin(natT * 1.1 + id1 * 18.0), cos(natT * 0.9 + id1 * 14.0)) * 0.08;
                                vec2 dp1 = f1 - pos1;
                                float pulse1 = (uVideoFlags.x > 0.5) ? (0.58 + 0.42 * sin(natT * 2.4 + id1 * 24.0)) : (0.80 + 0.20 * sin(natT * 2.4 + id1 * 24.0));
                                float isPetal1 = step(1.0 - petalBlend, fract(id1 * 7.13));
                                float fgKeep = 0.22 + 0.78 * faceClear;

                                if (active1 > 0.5) {
                                    if (isPetal1 < 0.5) {
                                        float d1 = length(dp1);
                                        float core1 = smoothstep(orbRad * 0.42, 0.0, d1);
                                        float inner1 = smoothstep(orbRad * 1.05, orbRad * 0.10, d1);
                                        float halo1 = exp(-d1 / max(orbRad * 0.95, 0.01)) * 0.55;
                                        vec3 ffCol = vec3(1.0, 0.98, 0.86) * core1 * 0.95 + vec3(1.0, 0.82, 0.22) * inner1 * 0.80 + vec3(0.98, 0.62, 0.10) * halo1;
                                        glowAcc += ffCol * pulse1 * fgKeep;
                                    } else {
                                        float rot1 = id1 * 6.283 + natT * 0.7;
                                        float cs1 = cos(rot1); float sn1 = sin(rot1);
                                        vec2 rp1 = vec2(dp1.x * cs1 - dp1.y * sn1, dp1.x * sn1 + dp1.y * cs1);
                                        float pSz1 = orbRad * (1.20 + j1.y * 0.58);
                                        float curveY = rp1.y - (rp1.x * rp1.x) / max(pSz1 * 2.4, 0.01);
                                        float pDist = length(vec2(rp1.x / max(pSz1 * 1.15, 0.01), curveY / max(pSz1 * 0.68, 0.01)));
                                        float pMask = smoothstep(1.0, 0.74, pDist) * fgKeep;
                                        float pShade = clamp(0.55 + 0.45 * (rp1.y / max(pSz1, 0.01)), 0.0, 1.0);
                                        vec3 roseCol = mix(vec3(0.86, 0.16, 0.42), vec3(1.0, 0.76, 0.86), pShade);
                                        petalColAcc = mix(petalColAcc, roseCol, pMask);
                                        petalMaskAcc = max(petalMaskAcc, pMask * 0.92);
                                        glowAcc += vec3(1.0, 0.45, 0.68) * smoothstep(1.6, 0.4, pDist) * 0.22 * fgKeep;
                                    }
                                }

                                vec2 g2 = vec2(sUv.x * asp, sUv.y) * 10.8 + vec2(cos(natT * 0.45 + sUv.y * 3.8) * 0.22, sin(natT * 0.40 + sUv.x * 3.2) * 0.20 - natT * 0.20);
                                vec2 c2 = floor(g2);
                                vec2 f2 = fract(g2);
                                vec2 j2 = nHash2(c2 + vec2(27.4, 5.9));
                                float id2 = paperHash(c2 + vec2(14.9, 39.2));
                                float active2 = step(0.96 - p1 * 0.58, id2);
                                vec2 pos2 = 0.20 + j2 * 0.60 + vec2(cos(natT * 1.3 + id2 * 22.0), sin(natT * 1.1 + id2 * 16.0)) * 0.07;
                                vec2 dp2 = f2 - pos2;
                                float pulse2 = (uVideoFlags.x > 0.5) ? (0.55 + 0.45 * sin(natT * 3.1 + id2 * 31.0)) : (0.80 + 0.20 * sin(natT * 3.1 + id2 * 31.0));
                                float isPetal2 = step(1.0 - petalBlend, fract(id2 * 5.79));

                                if (active2 > 0.5) {
                                    if (isPetal2 < 0.5) {
                                        float d2 = length(dp2);
                                        float r2 = orbRad * 0.78;
                                        float core2 = smoothstep(r2 * 0.45, 0.0, d2);
                                        float inner2 = smoothstep(r2 * 1.10, r2 * 0.10, d2);
                                        float halo2 = exp(-d2 / max(r2 * 0.90, 0.01)) * 0.48;
                                        vec3 ffCol2 = vec3(1.0, 0.99, 0.88) * core2 * 0.90 + vec3(0.98, 0.88, 0.28) * inner2 * 0.72 + vec3(0.92, 0.68, 0.12) * halo2;
                                        glowAcc += ffCol2 * pulse2;
                                    } else {
                                        float rot2 = id2 * 6.283 - natT * 0.9;
                                        float cs2 = cos(rot2); float sn2 = sin(rot2);
                                        vec2 rp2 = vec2(dp2.x * cs2 - dp2.y * sn2, dp2.x * sn2 + dp2.y * cs2);
                                        float pSz2 = orbRad * (0.95 + j2.x * 0.45);
                                        float curveY2 = rp2.y - (rp2.x * rp2.x) / max(pSz2 * 2.4, 0.01);
                                        float pDist2 = length(vec2(rp2.x / max(pSz2 * 1.12, 0.01), curveY2 / max(pSz2 * 0.66, 0.01)));
                                        float pMask2 = smoothstep(1.0, 0.72, pDist2);
                                        float pShade2 = clamp(0.55 + 0.45 * (rp2.y / max(pSz2, 0.01)), 0.0, 1.0);
                                        vec3 roseCol2 = mix(vec3(0.90, 0.22, 0.48), vec3(1.0, 0.82, 0.90), pShade2);
                                        petalColAcc = mix(petalColAcc, roseCol2, pMask2 * (1.0 - petalMaskAcc * 0.5));
                                        petalMaskAcc = max(petalMaskAcc, pMask2 * 0.85);
                                        glowAcc += vec3(1.0, 0.50, 0.72) * smoothstep(1.5, 0.4, pDist2) * 0.18;
                                    }
                                }
                            }

                            vec3 outF = mix(baseF, petalColAcc, petalMaskAcc * aInt);
                            vec3 scaledGlow = clamp(glowAcc * aInt * 0.95, 0.0, 0.94);
                            outF = 1.0 - (1.0 - outF) * (1.0 - scaledGlow);
                            outF = clamp(outF + glowAcc * aInt * 0.24, 0.0, 1.0);
                            color = outF;
                        }
                    }
                }

                // =========================================================================
                // SLOT 3: FACE / BEAUTY LAYER (1..4 PRO STUDIO PORTRAIT — 1:1 MATCHED WITH SAVED PHOTO)
                // =========================================================================
                if (uBaseFlags.w < 0.5 && uBeautyMode > 0) {
                    float bLum = luma(color);
                    float sm = beautySkinMask(color);
                    if (uBeautyMode == 1) {
                        // 1. STUDIO SKIN SOFT (12-Tap Frequency-Separation Smooth + Neutral Even Tone + Soft Light + Eye/Lash Crisp)
                        float pSmooth = uBeautyParams.x;
                        float pTone   = uBeautyParams.y;
                        float pSoft   = uBeautyParams.z;
                        float pCrisp  = uBeautyParams.w;
                        vec3 rawC = texture2D(sTexture, uv).rgb;
                        vec3 bDelta = beautyBilateralDelta(uv, rawC, 1.0 + pSmooth * 0.90, 0.080 + pSmooth * 0.060);
                        vec3 smoothC = clamp(color + bDelta, 0.0, 1.0);
                        vec3 highFreq = color - smoothC;
                        vec3 microPore = clamp(highFreq, vec3(-0.016), vec3(0.016));
                        vec3 c = mix(color, clamp(smoothC + microPore * 0.24, 0.0, 1.0), sm * pSmooth * 0.86);
                        if (pTone > 0.005) {
                            float redEx = max(0.0, (c.r - c.g) - 0.140);
                            c.r = max(0.0, c.r - redEx * pTone * 0.28 * sm);
                            float cLum = luma(c);
                            float evenL = mix(cLum, luma(smoothC), pTone * 0.30 * sm);
                            c *= evenL / max(cLum, 0.001);
                            float skinMid = 4.0 * cLum * (1.0 - cLum);
                            c += vec3(0.030, 0.028, 0.023) * skinMid * pTone * sm;
                        }
                        if (pSoft > 0.005) {
                            float cLum2 = luma(c);
                            vec3 silk = (1.0 - c) * c * vec3(0.18, 0.17, 0.15) * pSoft * sm;
                            float hiSheen = smoothstep(0.45, 0.85, cLum2) * 0.050 * pSoft * sm;
                            c += silk + vec3(1.0, 0.98, 0.95) * hiSheen;
                        }
                        if (pCrisp > 0.005) {
                            vec3 fineD = clamp(highFreq, vec3(-0.14), vec3(0.14));
                            float nonSkin = 1.0 - sm * 0.90;
                            vec2 ed = (sUv - vec2(0.50, 0.39)) * vec2(1.7, 2.6);
                            float eyeZone = exp(-dot(ed, ed) * 1.2);
                            float eyePop = smoothstep(0.16, 0.56, bLum) * (1.0 - sm) * eyeZone * pCrisp * 0.055;
                            c += fineD * nonSkin * pCrisp * 0.68 + vec3(eyePop);
                        }
                        color = clamp(c, 0.0, 1.0);
                    } else if (uBeautyMode == 2) {
                        // 2. STUDIO SOFTBOX FACE LIGHT (Photographic Exposure Key + 6500K-3800K Warmth + Clean Shadow Fill + Eye Catch)
                        float pBright  = uBeautyParams.x;
                        float pWarm    = uBeautyParams.y;
                        float pFill    = uBeautyParams.z;
                        float pSparkle = uBeautyParams.w;
                        vec2 fd = (sUv - vec2(0.50, 0.43)) * vec2(1.25, 1.05);
                        float softbox = exp(-dot(fd, fd) * 2.15);
                        float faceWeight = softbox * (0.48 + 0.52 * sm);
                        float evGain = 1.0 + pBright * 0.34 * faceWeight;
                        vec3 lit = color * evGain;
                        lit = lit / (1.0 + max(lit - vec3(0.82), vec3(0.0)) * 0.65);
                        vec3 coolKey = vec3(0.92, 0.98, 1.08);
                        vec3 neutKey = vec3(1.01, 1.00, 0.98);
                        vec3 warmKey = vec3(1.10, 1.00, 0.86);
                        vec3 keyTint = (pWarm < 0.5)
                            ? mix(coolKey, neutKey, pWarm * 2.0)
                            : mix(neutKey, warmKey, (pWarm - 0.5) * 2.0);
                        float tempAmt = softbox * (0.30 + 0.70 * pBright) * 0.78;
                        lit *= mix(vec3(1.0), keyTint, tempAmt);
                        if (pFill > 0.005) {
                            float fillMask = smoothstep(0.04, 0.15, bLum) * (1.0 - smoothstep(0.20, 0.58, bLum)) * softbox;
                            lit *= (1.0 + fillMask * pFill * 0.48);
                        }
                        if (pSparkle > 0.005) {
                            vec2 bs = uTexelSize * 1.5;
                            vec3 rawC = texture2D(sTexture, uv).rgb;
                            vec3 a4 = (texture2D(sTexture, clamp(uv + vec2(-bs.x, 0.0), 0.0, 1.0)).rgb +
                                       texture2D(sTexture, clamp(uv + vec2( bs.x, 0.0), 0.0, 1.0)).rgb +
                                       texture2D(sTexture, clamp(uv + vec2(0.0, -bs.y), 0.0, 1.0)).rgb +
                                       texture2D(sTexture, clamp(uv + vec2(0.0,  bs.y), 0.0, 1.0)).rgb) * 0.25;
                            vec2 ed = (sUv - vec2(0.50, 0.39)) * vec2(1.75, 2.75);
                            float eyeZone = exp(-dot(ed, ed) * 1.25);
                            float catchSpk = smoothstep(0.66, 0.94, bLum) * (1.0 - sm * 0.52) * softbox * pSparkle * 0.28;
                            vec3 eyeMicro = clamp(rawC - a4, vec3(-0.10), vec3(0.10)) * (1.0 - sm * 0.85) * eyeZone * pSparkle * 0.60;
                            lit += vec3(catchSpk) + eyeMicro;
                        }
                        color = clamp(lit, 0.0, 1.0);
                    } else if (uBeautyMode == 3) {
                        // 3. EDITORIAL MAKEUP (Lip-Zone Isolated Rose-to-Berry + Twin Cheekbone Blush + Upper-Face Eye Define)
                        float pLip   = uBeautyParams.x;
                        float pShade = uBeautyParams.y;
                        float pBlush = uBeautyParams.z;
                        float pEyes  = uBeautyParams.w;
                        vec3 rawC = texture2D(sTexture, uv).rgb;
                        vec3 bDelta = beautyBilateralDelta(uv, rawC, 1.15, 0.095);
                        vec3 smoothC = clamp(color + bDelta, 0.0, 1.0);
                        vec3 highFreq = color - smoothC;
                        float prepAmt = max(pLip, pBlush) * 0.34;
                        vec3 c = mix(color, clamp(smoothC + clamp(highFreq, vec3(-0.015), vec3(0.015)) * 0.26, 0.0, 1.0), sm * prepAmt);
                        if (pLip > 0.005) {
                            vec2 ld = (sUv - vec2(0.50, 0.56)) * vec2(2.6, 2.2);
                            float lipZone = exp(-dot(ld, ld) * 1.35);
                            float crLip = 0.500000 * color.r - 0.418688 * color.g - 0.081312 * color.b + 0.5;
                            float lipChroma = smoothstep(0.545, 0.585, crLip) *
                                              smoothstep(0.075, 0.20, color.r - color.g) *
                                              smoothstep(0.055, 0.18, color.r - color.b) *
                                              smoothstep(0.12, 0.28, bLum) * (1.0 - smoothstep(0.60, 0.78, bLum));
                            float lipMask = clamp(lipChroma * lipZone, 0.0, 1.0);
                            vec3 roseCol  = vec3(0.92, 0.38, 0.46);
                            vec3 midCol   = vec3(0.82, 0.22, 0.36);
                            vec3 berryCol = vec3(0.58, 0.10, 0.28);
                            vec3 lipHue = (pShade < 0.5)
                                ? mix(roseCol, midCol, pShade * 2.0)
                                : mix(midCol, berryCol, (pShade - 0.5) * 2.0);
                            float lipGloss = smoothstep(0.52, 0.84, bLum) * 0.11;
                            vec3 tintedLip = clamp(lipHue * (0.36 + 0.86 * bLum) + vec3(lipGloss), 0.0, 1.0);
                            c = mix(c, tintedLip, lipMask * pLip * 0.72);
                        }
                        if (pBlush > 0.005) {
                            vec2 lChk = (sUv - vec2(0.36, 0.47)) * vec2(4.2, 4.6);
                            vec2 rChk = (sUv - vec2(0.64, 0.47)) * vec2(4.2, 4.6);
                            float twinCheeks = max(exp(-dot(lChk, lChk) * 1.45), exp(-dot(rChk, rChk) * 1.45));
                            float noseCut = smoothstep(0.04, 0.11, abs(sUv.x - 0.50));
                            float blushMask = twinCheeks * noseCut * sm;
                            vec3 blushTint = mix(vec3(1.06, 0.90, 0.92), vec3(1.04, 0.86, 0.92), pShade);
                            vec3 blushed = clamp(c * blushTint + vec3(0.048, 0.004, 0.016) * (1.0 - c), 0.0, 1.0);
                            c = mix(c, blushed, blushMask * pBlush * 0.78);
                        }
                        if (pEyes > 0.005) {
                            vec2 ed = (sUv - vec2(0.50, 0.37)) * vec2(1.75, 3.1);
                            float eyeZone = exp(-dot(ed, ed) * 1.20);
                            float lashDark = (1.0 - sm) * (1.0 - smoothstep(0.08, 0.40, bLum)) * eyeZone;
                            c *= (1.0 - lashDark * pEyes * 0.28);
                            vec3 eyeFine = clamp(highFreq, vec3(-0.12), vec3(0.12));
                            c += eyeFine * (1.0 - sm * 0.85) * eyeZone * pEyes * 0.76;
                        }
                        color = clamp(c, 0.0, 1.0);
                    } else if (uBeautyMode == 4) {
                        // 4. EDITORIAL RADIANCE (Translucent Skin Glow + Skin-Only Sculpt + Cheek Highlighter + True Matte<->Dewy)
                        float pGlow    = uBeautyParams.x;
                        float pContour = uBeautyParams.y;
                        float pCheek   = uBeautyParams.z;
                        float pDewy    = uBeautyParams.w;
                        vec3 rawC = texture2D(sTexture, uv).rgb;
                        vec3 bDelta = beautyBilateralDelta(uv, rawC, 1.05 + pGlow * 0.70, 0.095 + pGlow * 0.040);
                        vec3 smoothC = clamp(color + bDelta, 0.0, 1.0);
                        vec3 highFreq = color - smoothC;
                        vec3 c = mix(color, clamp(smoothC + clamp(highFreq, vec3(-0.016), vec3(0.016)) * 0.24, 0.0, 1.0), sm * (0.14 + pGlow * 0.38));
                        float matteAmt = clamp((0.42 - pDewy) / 0.42, 0.0, 1.0);
                        float dewyAmt  = clamp((pDewy - 0.38) / 0.62, 0.0, 1.0);
                        if (matteAmt > 0.005) {
                            float oilGlare = smoothstep(0.60, 0.88, bLum) * sm;
                            c = mix(c, smoothC * 0.93, oilGlare * matteAmt * 0.62);
                        }
                        if (dewyAmt > 0.005) {
                            float glassSpec = smoothstep(0.46, 0.86, bLum) * sm;
                            vec3 dewySheen = vec3(1.0, 0.97, 0.93) * glassSpec * dewyAmt * (0.14 + pGlow * 0.14);
                            c = 1.0 - (1.0 - c) * (1.0 - clamp(dewySheen, 0.0, 0.55));
                        }
                        if (pGlow > 0.005) {
                            float sLum = luma(smoothC);
                            vec3 bloomCol = smoothC * vec3(1.04, 0.98, 0.90) * smoothstep(0.32, 0.82, sLum) * sm * pGlow * 0.24;
                            c = 1.0 - (1.0 - c) * (1.0 - clamp(bloomCol, 0.0, 0.45));
                        }
                        if (pCheek > 0.005) {
                            vec2 lHi = (sUv - vec2(0.37, 0.44)) * vec2(4.4, 5.2);
                            vec2 rHi = (sUv - vec2(0.63, 0.44)) * vec2(4.4, 5.2);
                            vec2 nHi = (sUv - vec2(0.50, 0.44)) * vec2(11.0, 3.6);
                            float hiZone = max(max(exp(-dot(lHi, lHi) * 1.5), exp(-dot(rHi, rHi) * 1.5)), exp(-dot(nHi, nHi) * 1.6) * 0.72);
                            float hiMask = hiZone * sm * smoothstep(0.30, 0.84, bLum);
                            vec3 champ = vec3(1.0, 0.94, 0.84) * hiMask * pCheek * 0.24;
                            c = 1.0 - (1.0 - c) * (1.0 - clamp(champ, 0.0, 0.45));
                        }
                        if (pContour > 0.005) {
                            float jawRim = smoothstep(0.18, 0.46, length((sUv - vec2(0.50, 0.45)) * vec2(1.25, 0.95))) * sm;
                            vec3 bronzer = mix(vec3(1.0), vec3(0.86, 0.80, 0.74), jawRim * pContour * 0.72);
                            c *= bronzer;
                        }
                        color = clamp(c, 0.0, 1.0);
                    }
                }

                // Apply Custom Filter preset adjustments if active
                if (uCustomFilter.w > 0.5) {
                    float gCust = luma(color);
                    color = mix(vec3(gCust), color, uCustomFilter.z);
                    color = (color - 0.5) * uCustomFilter.y + 0.5 + uCustomFilter.x;
                }

                // Apply Filter Lab Optical Cosine^4 Vignette & Organic Luminance-Weighted 35mm Grain (skip during Compare Bypass)
                if (uBaseFlags.w < 0.5) {
                    float vigAmt = max(uLabFinish.y, (uExtraFlags.y > 0.5 && uEffectMode != 26) ? 0.55 : 0.0);
                    if (vigAmt > 0.01 && uEffectMode != 26) {
                        vec2 vd = (sUv - 0.5) * 1.32;
                        float cosT = 1.0 / sqrt(1.0 + dot(vd, vd));
                        color *= mix(1.0, pow(cosT, 3.6), vigAmt);
                    }
                    float grainAmt = max(uLabFinish.z, (uExtraFlags.x > 0.5 && uEffectMode != 31) ? 0.14 : 0.0);
                    if (grainAmt > 0.005 && uEffectMode != 31) {
                        float gLum = luma(color);
                        float gMask = 0.25 + 0.95 * (4.0 * gLum * (1.0 - gLum));
                        // Organic animated 24fps film grain in Video mode vs fine steady preview grain in Photo mode
                        float grainClock = uVideoFlags.x > 0.5 ? floor(uTime * 24.0) : floor(uTime * 6.0);
                        float gNoise = (paperHash(uv * 520.0 + vec2(grainClock * 17.3, grainClock * 29.1)) - 0.5) * grainAmt * gMask;
                        color = clamp(color + vec3(gNoise), 0.0, 1.0);
                    }
                }
                if (uExtraFlags.z > 0.5 && uEffectMode != 32 && uAtmosMode != 2) {
                    float f1 = exp(-abs(uv.y - 0.48) * 42.0) * (1.0 - abs(uv.x - 0.5) * 1.35);
                    color += vec3(0.0, 0.82, 1.0) * max(0.0, f1) * 0.48;
                }

                gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
            }
        """

        // Joined at runtime via StringBuilder to stay well under JVM's 65,535-byte UTF-8 constant-pool limit
        private val FRAGMENT_SHADER: String by lazy {
            buildString(105000) {
                appendLine(FRAGMENT_SHADER_PART1)
                appendLine(FRAGMENT_SHADER_PART2)
                appendLine(FRAGMENT_SHADER_PART3)
                append(FRAGMENT_SHADER_PART4)
            }
        }

        private const val OVERLAY_VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform int uOverlayRot;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                if (uOverlayRot == 1) {
                    vTexCoord = vec2(aTexCoord.y, aTexCoord.x);
                } else if (uOverlayRot == 3) {
                    vTexCoord = vec2(1.0 - aTexCoord.y, 1.0 - aTexCoord.x);
                } else {
                    vTexCoord = vec2(aTexCoord.x, 1.0 - aTexCoord.y);
                }
            }
        """

        private const val OVERLAY_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uOverlayTex;
            void main() {
                gl_FragColor = texture2D(uOverlayTex, vTexCoord);
            }
        """

        /**
         * Creates a CameraEffect configuring this SurfaceProcessor for Preview and VideoCapture
         */
        fun createCameraEffect(processor: OpenGLSurfaceProcessor, executor: Executor): CameraEffect {
            return object : CameraEffect(
                CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
                executor,
                processor,
                Consumer { error: Throwable ->
                    Log.e(TAG, "CameraEffect processing error: ${error.message}", error)
                }
            ) {}
        }

        /**
         * Creates a VideoCapture-only CameraEffect fallback for HALs that reject simultaneous Preview + Video SurfaceProcessor sharing
         */
        fun createVideoOnlyCameraEffect(processor: OpenGLSurfaceProcessor, executor: Executor): CameraEffect {
            return object : CameraEffect(
                CameraEffect.VIDEO_CAPTURE,
                executor,
                processor,
                Consumer { error: Throwable ->
                    Log.e(TAG, "Video-only CameraEffect processing error: ${error.message}", error)
                }
            ) {}
        }

        /**
         * Creates a Preview-only CameraEffect configuring OpenGLSurfaceProcessor for live Preview EIS
         */
        fun createPreviewCameraEffect(processor: OpenGLSurfaceProcessor, executor: Executor): CameraEffect {
            return object : CameraEffect(
                CameraEffect.PREVIEW,
                executor,
                processor,
                Consumer { error: Throwable ->
                    Log.e(TAG, "Preview CameraEffect processing error: ${error.message}", error)
                }
            ) {}
        }
    }
}
