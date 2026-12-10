package com.bindux.camera.filter

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Offline Full-Resolution Multi-Pass GPU Photo Engine (OpenGL ES 2.0 + EGL14 Pbuffer).
 *
 * Hardware & Memory Safety:
 * - Runs on a single dedicated GL worker thread (zero contention with CameraX SurfaceProcessor).
 * - Uses Ping-Pong FBO reuse (max 3-4 working textures) and deletes every FBO/texture immediately
 *   in a finally block after glReadPixels, preventing OOM on 3-4 GB RAM devices.
 * - Queries GL_MAX_TEXTURE_SIZE and caps max dimension safely (3072px on standard phones, 2048px on low-RAM phones).
 * - Graceful null fallback if EGL fails on exotic emulators so capture never crashes.
 */
class ProGpuPhotoRenderer(private val context: Context) {

    data class FilmGradeParams(
        val filterId: String = "normal",
        val colorMatrix20: FloatArray? = null,
        val filterIntensity: Int = 100,    // 0..100
        val brightnessPercent: Int = 0,    // -100..+100
        val contrastPercent: Int = 0,      // -100..+100
        val saturationValue: Int = 100,    // 0..200 (100 = neutral, 0 = B&W, 200 = vivid)
        val temperature: Int = 0,          // -100..+100
        val tint: Int = 0,                 // -100..+100
        val highlights: Int = 0,           // -100..+100
        val shadows: Int = 0,              // -100..+100
        val sharpness: Int = 0,            // 0..100
        val fade: Int = 0,                 // 0..100
        val vignette: Int = 0,             // 0..100
        val grain: Int = 0,                // 0..100
        val clarityAmount: Float = 0.12f,
        val grainAmount: Float = 0f,
        val vignetteAmount: Float = 0f,
        val halationAmount: Float = 0f,
        val anamorphicFlareAmount: Float = 0f
    )

    private val glThread = HandlerThread("ProGpuPhotoGL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var glReady = false
    private var maxTexSize = 2048

    private var progCopy = 0
    private var progSeparableBlur = 0
    private var progBilateral = 0
    private var progStructureTensor = 0
    private var progFlowDoG = 0
    private var progFlowSmooth = 0
    private var progAnisoKuwahara = 0
    private var progHighlightExtract = 0
    private var progFilmGrade = 0
    private var progOpticalComposite = 0
    private var progArtComposite = 0
    private var progToonComposite = 0
    private var progNatureComposite = 0

    private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

    private val quadTexCoords: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }

    // Flipped Y coordinates used only on final readback pass so glReadPixels matches upright Android Bitmap
    private val quadTexCoordsFlipY: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
            position(0)
        }

    private val isLowRamDevice: Boolean by lazy {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memClass = am?.memoryClass ?: 256
            (am?.isLowRamDevice == true) || memClass < 192
        } catch (_: Throwable) {
            false
        }
    }

    private fun <T> runOnGlSync(timeoutMs: Long = 8000L, block: () -> T?): T? {
        if (!glThread.isAlive) return null
        val ref = AtomicReference<T?>(null)
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                if (!glReady) initEglAndPrograms()
                if (glReady) {
                    ref.set(block())
                }
            } catch (t: Throwable) {
                Log.e(TAG, "GPU photo render error: ${t.message}", t)
            } finally {
                latch.countDown()
            }
        }
        return try {
            if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) ref.get() else null
        } catch (_: InterruptedException) {
            null
        }
    }

    private fun initEglAndPrograms() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return

        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            return
        }
        val cfg = configs[0] ?: return
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) return

        val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, cfg, surfAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) return

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return

        val maxArr = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxArr, 0)
        val cap = if (isLowRamDevice) 2048 else 3072
        maxTexSize = maxArr[0].coerceIn(1024, cap)

        progCopy = createProgram(VS_QUAD, FS_COPY)
        progSeparableBlur = createProgram(VS_QUAD, FS_SEPARABLE_BLUR)
        progBilateral = createProgram(VS_QUAD, FS_BILATERAL)
        progStructureTensor = createProgram(VS_QUAD, FS_STRUCTURE_TENSOR)
        progFlowDoG = createProgram(VS_QUAD, FS_FLOW_DOG)
        progFlowSmooth = createProgram(VS_QUAD, FS_FLOW_SMOOTH)
        progAnisoKuwahara = createProgram(VS_QUAD, FS_ANISO_KUWAHARA)
        progHighlightExtract = createProgram(VS_QUAD, FS_HIGHLIGHT_EXTRACT)
        progFilmGrade = createProgram(VS_QUAD, FS_FILM_GRADE)
        progOpticalComposite = createProgram(VS_QUAD, FS_OPTICAL_COMPOSITE)
        progArtComposite = createProgram(VS_QUAD, FS_ART_COMPOSITE)
        progToonComposite = createProgram(VS_QUAD, FS_TOON_COMPOSITE)
        progNatureComposite = createProgram(VS_QUAD, FS_NATURE_COMPOSITE)

        glReady = (progCopy != 0 && progFilmGrade != 0 && progOpticalComposite != 0 &&
            progArtComposite != 0 && progToonComposite != 0 && progNatureComposite != 0)
        Log.i(TAG, "ProGpuPhotoRenderer initialized (glReady=$glReady, maxTexSize=$maxTexSize, lowRam=$isLowRamDevice)")
    }

    fun release() {
        if (!glThread.isAlive) return
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                val progs = intArrayOf(
                    progCopy, progSeparableBlur, progBilateral, progStructureTensor,
                    progFlowDoG, progFlowSmooth, progAnisoKuwahara, progHighlightExtract,
                    progFilmGrade, progOpticalComposite, progArtComposite, progToonComposite,
                    progNatureComposite
                )
                for (p in progs) {
                    if (p != 0) GLES20.glDeleteProgram(p)
                }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            } catch (_: Throwable) {
            } finally {
                glReady = false
                eglDisplay = EGL14.EGL_NO_DISPLAY
                eglContext = EGL14.EGL_NO_CONTEXT
                eglSurface = EGL14.EGL_NO_SURFACE
                latch.countDown()
            }
        }
        try {
            latch.await(1500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {}
        glThread.quitSafely()
    }

    // =========================================================================
    // PUBLIC API 1: PRO FILMIC & CINEMA FILTER ENGINE
    // =========================================================================
    fun renderFilmicGrade(sourceBitmap: Bitmap, params: FilmGradeParams): Bitmap? {
        return runOnGlSync {
            val (w, h, workBmp, ownsWork) = prepareWorkBitmap(sourceBitmap)
            val texIds = mutableListOf<Int>()
            val fboIds = mutableListOf<Int>()
            try {
                val texOrig = uploadBitmapTexture(workBmp).also { texIds.add(it) }
                val (fboA, texA) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboB, texB) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }

                // Pass 1-2: Half-radius separable blur for optical Clarity (micro-contrast) + optional Highlight Bloom
                runSeparableBlurPass(texOrig, fboA, fboB, texA, w, h, radiusScale = 2.2f)
                // Now texB holds smooth base for Clarity unsharp mask

                // Optional Highlight Bloom Pyramid for Halation or Anamorphic Flare
                var texBloom = texOrig
                val needsBloom = params.halationAmount > 0.01f || params.anamorphicFlareAmount > 0.01f
                if (needsBloom) {
                    val bw = (w / 2).coerceAtLeast(128)
                    val bh = (h / 2).coerceAtLeast(128)
                    val (fboH1, texH1) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                    val (fboH2, texH2) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                    val isAnamorphic = params.anamorphicFlareAmount > params.halationAmount
                    runHighlightExtractPass(
                        texOrig, fboH1, bw, bh,
                        threshold = if (isAnamorphic) 0.78f else 0.72f,
                        tintR = if (isAnamorphic) 0.35f else 1.35f,
                        tintG = if (isAnamorphic) 0.85f else 0.48f,
                        tintB = if (isAnamorphic) 1.35f else 0.22f
                    )
                    if (isAnamorphic) {
                        // Wide horizontal optical streak blur (3 horizontal passes)
                        runDirectionalBlurPass(texH1, fboH2, bw, bh, 4.5f, 0f)
                        runDirectionalBlurPass(texH2, fboH1, bw, bh, 9.5f, 0f)
                        runDirectionalBlurPass(texH1, fboH2, bw, bh, 16.0f, 0.4f)
                        texBloom = texH2
                    } else {
                        // Multi-scale isotropic film halation bloom
                        runSeparableBlurPass(texH1, fboH2, fboH1, texH2, bw, bh, radiusScale = 3.2f)
                        runSeparableBlurPass(texH1, fboH2, fboH1, texH2, bw, bh, radiusScale = 6.4f)
                        texBloom = texH1
                    }
                }

                // Final Pass: Non-Linear Filmic S-Curve + 3-Way Split Toning + Skin Protection + Clarity + 35mm Grain
                val (fboOut, _) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
                val profile = resolveFilmProfile(params.filterId)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
                GLES20.glViewport(0, 0, w, h)
                GLES20.glUseProgram(progFilmGrade)
                bindTex(0, texOrig, progFilmGrade, "uTexOrig")
                bindTex(1, texB, progFilmGrade, "uTexSmooth")
                bindTex(2, texBloom, progFilmGrade, "uTexBloom")

                val useCustomMat = (profile.id == 0 && params.colorMatrix20 != null)
                GLES20.glUniform1f(GLES20.glGetUniformLocation(progFilmGrade, "uUseColorMat"), if (useCustomMat) 1f else 0f)
                if (useCustomMat && params.colorMatrix20 != null && params.colorMatrix20.size >= 20) {
                    val m = params.colorMatrix20
                    val mat3 = floatArrayOf(
                        m[0], m[5], m[10],
                        m[1], m[6], m[11],
                        m[2], m[7], m[12]
                    )
                    val off = floatArrayOf(m[4] / 255f, m[9] / 255f, m[14] / 255f)
                    GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(progFilmGrade, "uColorMat"), 1, false, mat3, 0)
                    GLES20.glUniform3fv(GLES20.glGetUniformLocation(progFilmGrade, "uColorOff"), 1, off, 0)
                }

                // Pack Base Film Profile Curve params: x=toeLift, y=sContrast, z=shoulderSoft, w=baseSaturation
                val baseIntensity = (params.filterIntensity.coerceIn(0, 100) / 100f)
                val userBri = (params.brightnessPercent.coerceIn(-100, 100) / 220f)
                val userCon = if (params.contrastPercent >= 0) {
                    1f + (params.contrastPercent.coerceIn(0, 100) / 125f)
                } else {
                    1f + (params.contrastPercent.coerceIn(-100, 0) / 185f)
                }
                val userSat = (params.saturationValue.coerceIn(0, 200) / 100f)
                val userTemp = (params.temperature.coerceIn(-100, 100) / 100f)
                val userTint = (params.tint.coerceIn(-100, 100) / 100f)
                val userHigh = (params.highlights.coerceIn(-100, 100) / 100f)
                val userShad = (params.shadows.coerceIn(-100, 100) / 100f)
                val userSharp = (params.sharpness.coerceIn(0, 100) / 100f)
                val userFade = (params.fade.coerceIn(0, 100) / 100f) * 0.16f
                val totalVig = ((params.vignette.coerceIn(0, 100) / 100f) * 0.82f + params.vignetteAmount + profile.vignetteBoost * baseIntensity).coerceIn(0f, 0.92f)
                val totalGrain = ((params.grain.coerceIn(0, 100) / 100f) * 0.28f + params.grainAmount + profile.grainBoost * baseIntensity).coerceIn(0f, 0.45f)

                GLES20.glUniform4f(
                    GLES20.glGetUniformLocation(progFilmGrade, "uCurveParams"),
                    profile.toeLift,
                    profile.sContrast,
                    profile.shoulderSoft,
                    if (profile.isMono) 0f else profile.saturation
                )
                GLES20.glUniform3f(GLES20.glGetUniformLocation(progFilmGrade, "uShadowTint"), profile.shadowR, profile.shadowG, profile.shadowB)
                GLES20.glUniform3f(GLES20.glGetUniformLocation(progFilmGrade, "uMidTint"), profile.midR, profile.midG, profile.midB)
                GLES20.glUniform3f(GLES20.glGetUniformLocation(progFilmGrade, "uHighTint"), profile.highR, profile.highG, profile.highB)
                GLES20.glUniform4f(
                    GLES20.glGetUniformLocation(progFilmGrade, "uDetailParams"),
                    (params.clarityAmount * baseIntensity + profile.clarityBoost * baseIntensity).coerceIn(0f, 0.65f),
                    totalGrain,
                    totalVig,
                    userBri
                )
                GLES20.glUniform4f(
                    GLES20.glGetUniformLocation(progFilmGrade, "uLabTone"),
                    baseIntensity,
                    userCon,
                    userHigh,
                    userShad
                )
                GLES20.glUniform4f(
                    GLES20.glGetUniformLocation(progFilmGrade, "uLabColor"),
                    userSat,
                    userTemp,
                    userTint,
                    userFade
                )
                GLES20.glUniform1f(GLES20.glGetUniformLocation(progFilmGrade, "uLabSharpness"), userSharp)
                GLES20.glUniform4f(
                    GLES20.glGetUniformLocation(progFilmGrade, "uExtraParams"),
                    if (profile.isMono) 1f else 0f,
                    profile.skinProtect,
                    params.halationAmount.coerceIn(0f, 1.2f),
                    params.anamorphicFlareAmount.coerceIn(0f, 1.2f)
                )
                GLES20.glUniform2f(GLES20.glGetUniformLocation(progFilmGrade, "uTexSize"), w.toFloat(), h.toFloat())
                GLES20.glUniform1f(GLES20.glGetUniformLocation(progFilmGrade, "uSeed"), ((System.nanoTime() and 0xFFFFL) / 65535f))

                drawQuad(progFilmGrade, flipY = false)
                readFboToBitmap(w, h)
            } finally {
                deleteGlResources(fboIds, texIds)
                if (ownsWork && !workBmp.isRecycled) workBmp.recycle()
            }
        }
    }

    // =========================================================================
    // PUBLIC API 2: PRO OPTICAL, FINE ART & STUDIO TOON MULTI-PASS ENGINE
    // =========================================================================
    fun renderCreativeEffect(
        sourceBitmap: Bitmap,
        effectId: String,
        intensity: Float = 0.90f,
        halftoneDensity: Float = 1.0f,
        halftoneDotSize: Float = 1.0f,
        subjectMaskBitmap: Bitmap? = null,
        styleParams: FloatArray = floatArrayOf(intensity, 0.55f, 0.60f, 0.50f)
    ): Bitmap? {
        val effInt = intensity.coerceIn(0f, 1f)
        val lower = effectId.lowercase(Locale.ROOT)
        val isBeautyEffect = lower.startsWith("beauty_")
        if (!isBeautyEffect && effInt <= 0.01f) return null
        val p0 = styleParams.getOrElse(0) { effInt }.coerceIn(0f, 1f)
        val p1 = styleParams.getOrElse(1) { 0.55f }.coerceIn(0f, 1f)
        val p2 = styleParams.getOrElse(2) { 0.60f }.coerceIn(0f, 1f)
        val p3 = styleParams.getOrElse(3) { 0.50f }.coerceIn(0f, 1f)
        val safeParams = floatArrayOf(p0, p1, p2, p3)
        return when (lower) {
            // --- STUDIO TOON & COMIC (3-Iter Anti-ISP Bilateral + Coherent Flow FDoG + 5-Stage Cel) ---
            "cel_shaded_studio", "comic_book", "comic", "cartoon",
            "graphic_novel_noir", "noir_graphic_novel",
            "manga_ink", "pop_art_print",
            "line_art_minimalist", "ligne_claire" ->
                renderProToon(sourceBitmap, lower, effInt, halftoneDensity, halftoneDotSize, safeParams)

            // --- FINE ART (Pre-Smoothed Structure Tensor + 2-Pass Anisotropic Kuwahara + Medium Physics) ---
            "oil_canvas", "watercolor_wash", "charcoal_sketch", "ink_and_line",
            "pastel_chalk", "woodcut_engraving", "lithograph", "cyanotype",
            "halftone_print", "clay_vinyl_3d", "neon_edge", "solarize", "thermal_vision" ->
                renderProArt(sourceBitmap, lower, effInt, halftoneDensity, halftoneDotSize, safeParams)

            // --- OPTICAL, RETRO, MACRO & CINEMA EFFECTS (Pyramid Bloom + Specular Disc Bokeh + Analog Optics + 4-Dial Control) ---
            "soft_halation", "anamorphic_flare", "portrait_bokeh", "video_bokeh", "tilt_shift",
            "macro_focus", "motion_blur", "long_exposure", "double_exposure", "prism_refraction", "cyber_glitch", "vignette", "film_grain", "instant_leak",
            "vintage_super8", "super8_film", "film_16mm", "vhs_tape", "crt_monitor",
            // --- STUDIO BEAUTY ENGINE (Edge-Preserving Skin Bilateral + Softbox + Selective Makeup + Dewy Radiance) ---
            "beauty_skin_soft", "beauty_face_light", "beauty_makeup", "beauty_glow" ->
                renderProOptical(sourceBitmap, lower, effInt, subjectMaskBitmap, safeParams)

            // --- CINEMA VOLUMETRIC NATURE ENGINE (Volumetric God Rays, Refractive Rain, 3-Depth Bokeh Snow, FBM Mist, Bioluminescent Fireflies & Rose Petals) ---
            "nature_sunbeams", "nature_rain", "nature_snow", "nature_mist", "nature_fireflies" ->
                renderProNature(sourceBitmap, lower, effInt, safeParams)

            else -> null
        }
    }

    // =========================================================================
    // ENGINE A: PRO STUDIO 5-STAGE TOON (3-Iter Anti-ISP Bilateral + Coherent FDoG + Cel + Ink)
    // =========================================================================
    private fun renderProToon(
        sourceBitmap: Bitmap,
        effectId: String,
        intensity: Float,
        halftoneDensity: Float,
        halftoneDotSize: Float,
        styleParams: FloatArray
    ): Bitmap? = runOnGlSync {
        val (w, h, workBmp, ownsWork) = prepareWorkBitmap(sourceBitmap)
        val texIds = mutableListOf<Int>()
        val fboIds = mutableListOf<Int>()
        try {
            val texOrig = uploadBitmapTexture(workBmp).also { texIds.add(it) }
            val (fboSharp, texSharp) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
            val (fboA, texA) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
            val (fboB, texB) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
            val (fboTensor, texTensor) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
            val (fboEdge, texEdge) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }

            // Resolution-normalized scale so 12MP–50MP sensors match crisp studio anime proportions
            val baseScale = (Math.min(w, h) / 860f).coerceIn(0.90f, 2.75f)
            val inkWeight = styleParams[2].coerceIn(0f, 1f)

            // STAGE 0: Light anti-ISP pre-denoise ONLY (preserves 100% of eyes, eyebrows, nose, lips & beard for razor-sharp ink outlines!)
            runBilateralPass(texOrig, fboA, w, h, 1f, 0f, sigmaSpace = 1.15f * baseScale, sigmaColor = 0.085f)
            runBilateralPass(texA, fboSharp, w, h, 0f, 1f, sigmaSpace = 1.15f * baseScale, sigmaColor = 0.085f)

            // STAGE 1: 2-Pass Edge-Preserving Bilateral Smoothing for silky cel planes WITHOUT melting facial features
            runBilateralPass(texSharp, fboA, w, h, 1f, 0f, sigmaSpace = 1.95f * baseScale, sigmaColor = 0.125f)
            runBilateralPass(texA, fboB, w, h, 0f, 1f, sigmaSpace = 1.95f * baseScale, sigmaColor = 0.125f)
            runBilateralPass(texB, fboA, w, h, 1f, 0f, sigmaSpace = 1.35f * baseScale, sigmaColor = 0.090f)
            runBilateralPass(texA, fboB, w, h, 0f, 1f, sigmaSpace = 1.35f * baseScale, sigmaColor = 0.090f)
            // texB = silky studio cel surface with facial features fully intact

            // STAGE 2: Structure Tensor + Coherent FDoG Ink Outlines computed from CRISP texSharp (never over-blurred!)
            runStructureTensorPass(texSharp, fboA, w, h, stepScale = 1.05f * baseScale)
            runSeparableBlurPass(texA, fboEdge, fboTensor, texEdge, w, h, radiusScale = 1.85f * baseScale)

            val edgeScale = (0.85f + inkWeight * 0.55f) * baseScale
            val edgeSourceTex = if (effectId in setOf("manga_ink", "cel_shaded_studio", "comic_book", "comic", "cartoon")) texB else texSharp
            runFlowDoGPass(edgeSourceTex, texTensor, fboA, w, h, stepScale = edgeScale)
            runFlowSmoothPass(texA, texTensor, fboEdge, w, h, stepScale = 1.25f * baseScale)
            // texEdge.r = razor-sharp calligraphic ink outlines on eyes, eyebrows, beard, hair & clothing!

            // STAGES 3, 4 & 5: Color Quantization + Cel Shading + Outline Rendering
            val styleIdx = when (effectId) {
                "cel_shaded_studio", "comic_book", "comic", "cartoon" -> 1
                "graphic_novel_noir", "noir_graphic_novel" -> 2
                "manga_ink" -> 3
                "pop_art_print" -> 4
                "line_art_minimalist" -> 5
                "ligne_claire" -> 6
                else -> 1
            }

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboA)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glUseProgram(progToonComposite)
            bindTex(0, texOrig, progToonComposite, "uTexOrig")
            bindTex(1, texB, progToonComposite, "uTexSmooth")
            bindTex(2, texEdge, progToonComposite, "uTexEdge")
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progToonComposite, "uStyle"), styleIdx)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progToonComposite, "uIntensity"), intensity)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progToonComposite, "uTexSize"), w.toFloat(), h.toFloat())
            GLES20.glUniform2f(
                GLES20.glGetUniformLocation(progToonComposite, "uHalftoneParams"),
                halftoneDensity.coerceIn(0.4f, 2.2f),
                halftoneDotSize.coerceIn(0.4f, 2.0f)
            )
            GLES20.glUniform4f(
                GLES20.glGetUniformLocation(progToonComposite, "uStyleParams"),
                styleParams[0], styleParams[1], styleParams[2], styleParams[3]
            )
            drawQuad(progToonComposite, flipY = false)
            readFboToBitmap(w, h)
        } finally {
            deleteGlResources(fboIds, texIds)
            if (ownsWork && !workBmp.isRecycled) workBmp.recycle()
        }
    }

    // =========================================================================
    // ENGINE B: PRO FINE ART (Crisp Pre-Edge + Structure Tensor + Sharp Anisotropic Kuwahara + Medium Physics)
    // =========================================================================
    private fun renderProArt(
        sourceBitmap: Bitmap,
        effectId: String,
        intensity: Float,
        halftoneDensity: Float,
        halftoneDotSize: Float,
        styleParams: FloatArray
    ): Bitmap? = runOnGlSync {
        val (w, h, workBmp, ownsWork) = prepareWorkBitmap(sourceBitmap)
        val texIds = mutableListOf<Int>()
        val fboIds = mutableListOf<Int>()
        try {
            val texOrig = uploadBitmapTexture(workBmp).also { texIds.add(it) }
            val (fboSharp, texSharp) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
            val (fboA, texA) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
            val (fboB, texB) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
            val (fboTensor, texTensor) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
            val (fboEdge, texEdge) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }

            val baseScale = (Math.min(w, h) / 860f).coerceIn(0.90f, 2.75f)
            val needsPainterly = effectId in setOf("oil_canvas", "watercolor_wash", "pastel_chalk", "lithograph")
            val needsBilateral = effectId in setOf("clay_vinyl_3d", "charcoal_sketch", "ink_and_line", "woodcut_engraving", "neon_edge", "thermal_vision", "solarize", "halftone_print", "cyanotype")

            // 1. Light anti-ISP pre-denoise -> texSharp (preserves 100% of crisp eyes, beard & fine contours!)
            runBilateralPass(texOrig, fboA, w, h, 1f, 0f, sigmaSpace = 1.10f * baseScale, sigmaColor = 0.082f)
            runBilateralPass(texA, fboSharp, w, h, 0f, 1f, sigmaSpace = 1.10f * baseScale, sigmaColor = 0.082f)

            // 2. Structure Tensor + Smooth Tangent Flow Field computed from crisp texSharp
            runStructureTensorPass(texSharp, fboA, w, h, stepScale = 1.10f * baseScale)
            val tensorBlurScale = if (effectId == "oil_canvas") 3.2f * baseScale else 2.0f * baseScale
            runSeparableBlurPass(texA, fboEdge, fboTensor, texEdge, w, h, radiusScale = tensorBlurScale)

            // 3. Main Surface Pass (Sharp Flow-Aligned Anisotropic Kuwahara OR Controlled Edge-Preserving Bilateral)
            if (needsPainterly) {
                if (effectId == "oil_canvas") {
                    // 3-Pass Bold Coarse-to-Crisp Oil Painting Kuwahara (real unmistakable gallery brushstrokes, zero blur!)
                    val brushDial = 0.72f + styleParams[1] * 1.15f
                    val r1 = 3.15f * baseScale * brushDial
                    val r2 = 2.25f * baseScale * brushDial
                    val r3 = 1.38f * baseScale * brushDial
                    runAnisoKuwaharaPass(texSharp, texTensor, fboB, w, h, radius = r1)
                    runAnisoKuwaharaPass(texB, texTensor, fboA, w, h, radius = r2)
                    runAnisoKuwaharaPass(texA, texTensor, fboB, w, h, radius = r3)
                } else {
                    val radius = when (effectId) {
                        "watercolor_wash" -> 1.40f * baseScale
                        "pastel_chalk" -> 1.30f * baseScale
                        else -> 1.25f * baseScale
                    }
                    // Pass 1: Bold crisp Flow-Aligned Anisotropic Kuwahara brushstrokes
                    runAnisoKuwaharaPass(texSharp, texTensor, fboA, w, h, radius = radius)
                    // Pass 2: Refined second Kuwahara sweep merges micro-blocks cleanly WITHOUT post-blur mush!
                    runAnisoKuwaharaPass(texA, texTensor, fboB, w, h, radius = radius * 0.65f)
                }
            } else if (needsBilateral) {
                val sp = when (effectId) {
                    "clay_vinyl_3d" -> 2.8f * baseScale
                    "charcoal_sketch" -> 1.85f * baseScale
                    "neon_edge" -> 2.15f * baseScale
                    "thermal_vision" -> 1.35f * baseScale
                    "woodcut_engraving" -> 1.45f * baseScale
                    else -> 1.65f * baseScale
                }
                val sc = when (effectId) {
                    "clay_vinyl_3d" -> 0.16f
                    "charcoal_sketch" -> 0.12f
                    "neon_edge" -> 0.145f
                    "thermal_vision" -> 0.095f
                    else -> 0.11f
                }
                runBilateralPass(texSharp, fboA, w, h, 1f, 0f, sigmaSpace = sp, sigmaColor = sc)
                runBilateralPass(texA, fboB, w, h, 0f, 1f, sigmaSpace = sp, sigmaColor = sc)
                if (effectId == "clay_vinyl_3d" || effectId == "neon_edge") {
                    runBilateralPass(texB, fboA, w, h, 1f, 0f, sigmaSpace = sp * 0.85f, sigmaColor = sc)
                    runBilateralPass(texA, fboB, w, h, 0f, 1f, sigmaSpace = sp * 0.85f, sigmaColor = sc)
                }
            } else {
                runCopyPass(texSharp, fboB, w, h)
            }
            // texB = crisp painterly / smoothed base

            // 4. Coherent Flow-Guided Edge / Wet-Edge Contour Map computed from CRISP texSharp (charcoal_sketch & neon_edge use clean edge-preserving texB to eliminate plain-wall & beard noise!)
            val edgeSourceTex = if (effectId == "charcoal_sketch" || effectId == "neon_edge") texB else texSharp
            val edgeBoost = when (effectId) {
                "charcoal_sketch" -> 0.85f + styleParams[1] * 0.45f
                "neon_edge" -> 1.18f
                else -> 1.05f
            }
            runFlowDoGPass(edgeSourceTex, texTensor, fboA, w, h, stepScale = edgeBoost * baseScale)
            runFlowSmoothPass(texA, texTensor, fboEdge, w, h, stepScale = 1.25f * baseScale)

            // 4B. For NEON RIM: build a real 3-Pass Half-Res Optical Neon Glow Pyramid from clean contours (zero flat marker look!)
            var texAuxSlot = texTensor
            if (effectId == "neon_edge") {
                val bw = (w / 2).coerceAtLeast(160)
                val bh = (h / 2).coerceAtLeast(160)
                val (fboN1, texN1) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboN2, texN2) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                runSeparableBlurPass(texEdge, fboN2, fboN1, texN2, bw, bh, radiusScale = 2.6f)
                runSeparableBlurPass(texN1, fboN2, fboN1, texN2, bw, bh, radiusScale = 6.2f)
                runSeparableBlurPass(texN1, fboN2, fboN1, texN2, bw, bh, radiusScale = 11.5f)
                texAuxSlot = texN1
            }

            // 5. Medium Physics Composite (Zero-Haze Impasto / Watercolor Pooling / Diagonal Charcoal / Bold Woodcut / etc.)
            val artStyle = when (effectId) {
                "oil_canvas" -> 1
                "watercolor_wash" -> 2
                "charcoal_sketch" -> 3
                "ink_and_line" -> 4
                "pastel_chalk" -> 5
                "woodcut_engraving" -> 6
                "lithograph" -> 7
                "cyanotype" -> 8
                "halftone_print" -> 9
                "clay_vinyl_3d" -> 10
                "neon_edge" -> 11
                "solarize" -> 12
                "thermal_vision" -> 13
                else -> 1
            }

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboA)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glUseProgram(progArtComposite)
            bindTex(0, texOrig, progArtComposite, "uTexOrig")
            bindTex(1, texB, progArtComposite, "uTexPaint")
            bindTex(2, texAuxSlot, progArtComposite, "uTexTensor")
            bindTex(3, texEdge, progArtComposite, "uTexEdge")
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progArtComposite, "uArtStyle"), artStyle)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progArtComposite, "uIntensity"), intensity)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progArtComposite, "uTexSize"), w.toFloat(), h.toFloat())
            GLES20.glUniform2f(
                GLES20.glGetUniformLocation(progArtComposite, "uHalftoneParams"),
                halftoneDensity.coerceIn(0.4f, 2.2f),
                halftoneDotSize.coerceIn(0.4f, 2.0f)
            )
            GLES20.glUniform4f(
                GLES20.glGetUniformLocation(progArtComposite, "uStyleParams"),
                styleParams[0], styleParams[1], styleParams[2], styleParams[3]
            )
            drawQuad(progArtComposite, flipY = false)
            readFboToBitmap(w, h)
        } finally {
            deleteGlResources(fboIds, texIds)
            if (ownsWork && !workBmp.isRecycled) workBmp.recycle()
        }
    }

    // =========================================================================
    // ENGINE C: PRO OPTICAL & CINEMA EFFECTS (Pyramid Bloom + Specular Disc Bokeh)
    // =========================================================================
    private fun renderProOptical(
        sourceBitmap: Bitmap,
        effectId: String,
        intensity: Float,
        subjectMaskBitmap: Bitmap?,
        styleParams: FloatArray = floatArrayOf(intensity, 0.55f, 0.60f, 0.50f)
    ): Bitmap? = runOnGlSync {
        val (w, h, workBmp, ownsWork) = prepareWorkBitmap(sourceBitmap)
        val texIds = mutableListOf<Int>()
        val fboIds = mutableListOf<Int>()
        try {
            val texOrig = uploadBitmapTexture(workBmp).also { texIds.add(it) }
            val (fboOut, _) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }

            val p0 = styleParams.getOrElse(0) { intensity }.coerceIn(0f, 1f)
            val p1 = styleParams.getOrElse(1) { 0.55f }.coerceIn(0f, 1f)
            val p2 = styleParams.getOrElse(2) { 0.60f }.coerceIn(0f, 1f)
            val p3 = styleParams.getOrElse(3) { 0.50f }.coerceIn(0f, 1f)

            val optMode = when (effectId) {
                "soft_halation" -> 1
                "anamorphic_flare" -> 2
                "portrait_bokeh", "video_bokeh" -> 3
                "tilt_shift" -> 4
                "prism_refraction" -> 5
                "vignette" -> 6
                "film_grain" -> 7
                "vintage_super8", "super8_film" -> 8
                "film_16mm" -> 9
                "vhs_tape" -> 10
                "crt_monitor" -> 11
                "macro_focus" -> 12
                "instant_leak" -> 13
                "beauty_skin_soft" -> 14
                "beauty_face_light" -> 15
                "beauty_makeup" -> 16
                "beauty_glow" -> 17
                "motion_blur" -> 18
                "long_exposure" -> 19
                "double_exposure" -> 20
                "cyber_glitch" -> 21
                else -> 0
            }

            var texAux = texOrig
            var texMask = texOrig
            var hasSubjectMask = 0f

            if (subjectMaskBitmap != null && !subjectMaskBitmap.isRecycled && (optMode == 3 || optMode == 18 || optMode == 19)) {
                texMask = uploadBitmapTexture(subjectMaskBitmap).also { texIds.add(it) }
                hasSubjectMask = 1f
            }

            // Build Multi-Scale Highlight Bloom Pyramid for Halation / Anamorphic / Vintage Super 8
            if (optMode == 1 || optMode == 2 || optMode == 8) {
                val bw = (w / 2).coerceAtLeast(160)
                val bh = (h / 2).coerceAtLeast(160)
                val (fboH1, texH1) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboH2, texH2) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }

                if (optMode == 2) {
                    // MASTER PANAVISION ANAMORPHIC STREAK PYRAMID (Strict Specular Peak Extraction + Pure Horizontal 4-Pass Cinema Wings!)
                    val flareThresh = (0.96f - p1 * 0.22f).coerceIn(0.72f, 0.96f)
                    val lenScale = (0.45f + p2 * 1.25f)
                    val tintR = 0.20f + p3 * 1.25f
                    val tintG = 0.78f + p3 * 0.24f
                    val tintB = 1.48f - p3 * 1.18f
                    runHighlightExtractPass(texOrig, fboH1, bw, bh, threshold = flareThresh, tintR = tintR, tintG = tintG, tintB = tintB)
                    runDirectionalBlurPass(texH1, fboH2, bw, bh, 4.0f * lenScale, 0f)
                    runDirectionalBlurPass(texH2, fboH1, bw, bh, 10.5f * lenScale, 0f)
                    runDirectionalBlurPass(texH1, fboH2, bw, bh, 21.0f * lenScale, 0f)
                    runDirectionalBlurPass(texH2, fboH1, bw, bh, 34.0f * lenScale, 0f)
                    texAux = texH1
                } else {
                    // Cinestill 800T / Super 8 Halation Pyramid (honors THRESH p1, SPREAD p2, MIST<->RED p3)
                    val haloThresh = if (optMode == 1) (0.90f - p1 * 0.28f).coerceIn(0.56f, 0.92f) else 0.70f
                    val spreadScale = if (optMode == 1) (0.55f + p2 * 0.95f) else 1.0f
                    val warmDial = if (optMode == 1) p3 else 0.78f
                    val tintR = 1.05f + warmDial * 0.42f
                    val tintG = 1.02f - warmDial * 0.58f
                    val tintB = 0.98f - warmDial * 0.82f
                    runHighlightExtractPass(texOrig, fboH1, bw, bh, threshold = haloThresh, tintR = tintR, tintG = tintG, tintB = tintB)
                    runSeparableBlurPass(texH1, fboH2, fboH1, texH2, bw, bh, radiusScale = 2.8f * spreadScale)
                    runSeparableBlurPass(texH1, fboH2, fboH1, texH2, bw, bh, radiusScale = 5.8f * spreadScale)
                    runSeparableBlurPass(texH1, fboH2, fboH1, texH2, bw, bh, radiusScale = 9.5f * spreadScale)
                texAux = texH1
                }
            } else if (optMode == 3) {
                // Multi-Pass Half-Res Optical Pre-Blur Pyramid for Creamy Ring-Free f/1.4 DSLR Portrait Bokeh (honors BLUR p0 & RADIUS p1)
                val bw = (w / 2).coerceAtLeast(160)
                val bh = (h / 2).coerceAtLeast(160)
                val (fboH1, texH1) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboH2, texH2) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val aperture = (0.55f + p1 * 1.25f) * (0.45f + p0 * 0.65f)
                runSeparableBlurPass(texOrig, fboH2, fboH1, texH2, bw, bh, radiusScale = 2.6f * aperture)
                runSeparableBlurPass(texH1, fboH2, fboH1, texH2, bw, bh, radiusScale = 4.6f * aperture)
                texAux = texH1
            } else if (optMode == 4) {
                // Multi-Pass Half-Res Optical Blur Pyramid for Deep Creamy Miniature Tilt-Shift Lens Melt (honors BLUR p0)
                val bw = (w / 2).coerceAtLeast(160)
                val bh = (h / 2).coerceAtLeast(160)
                val (fboH1, texH1) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboH2, texH2) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val tiltAmt = 0.65f + p0 * 1.45f
                runSeparableBlurPass(texOrig, fboH2, fboH1, texH2, bw, bh, radiusScale = 2.8f * tiltAmt)
                runSeparableBlurPass(texH1, fboH2, fboH1, texH2, bw, bh, radiusScale = 5.2f * tiltAmt)
                texAux = texH1
            } else if (optMode == 12) {
                // Multi-Pass Half-Res Optical Blur Pyramid for 100mm f/2.8 Macro Shallow Depth-of-Field Melt (honors STRENGTH p0)
                val bw = (w / 2).coerceAtLeast(160)
                val bh = (h / 2).coerceAtLeast(160)
                val (fboH1, texH1) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboH2, texH2) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val macroAmt = 0.65f + p0 * 1.45f
                runSeparableBlurPass(texOrig, fboH2, fboH1, texH2, bw, bh, radiusScale = 2.6f * macroAmt)
                runSeparableBlurPass(texH1, fboH2, fboH1, texH2, bw, bh, radiusScale = 4.8f * macroAmt)
                texAux = texH1
            } else if (optMode == 18) {
                // 4-Pass Multi-Scale Directional Cinema Speed Streak Pyramid for Action Pan / Shutter-Drag Motion Blur (honors INTENSE p0, SPREAD p1, ANGLE p2, SMOOTH p3)
                val bw = (w / 2).coerceAtLeast(160)
                val bh = (h / 2).coerceAtLeast(160)
                val (fboH1, texH1) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboH2, texH2) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val angRad = Math.toRadians(((p2 - 0.5f) * 180f).toDouble())
                val dx = Math.cos(angRad).toFloat()
                val dy = Math.sin(angRad).toFloat()
                val spreadScale = (0.45f + p1 * 1.45f) * (0.40f + p0 * 0.85f) * (0.72f + p3 * 0.62f)
                runDirectionalBlurPass(texOrig, fboH1, bw, bh, dx * 3.0f * spreadScale, dy * 3.0f * spreadScale)
                runDirectionalBlurPass(texH1, fboH2, bw, bh, dx * 6.8f * spreadScale, dy * 6.8f * spreadScale)
                runDirectionalBlurPass(texH2, fboH1, bw, bh, dx * 12.5f * spreadScale, dy * 12.5f * spreadScale)
                runDirectionalBlurPass(texH1, fboH2, bw, bh, dx * 20.0f * spreadScale, dy * 20.0f * spreadScale)
                texAux = texH2
            } else if (optMode == 19) {
                // Multi-Pass Real Highlight Light-Trail & Atmospheric Bloom Pyramid for DSLR Long Exposure (honors TRAIL p0, THRESH p1, SMOOTH p2, GLOW p3)
                val bw = (w / 2).coerceAtLeast(160)
                val bh = (h / 2).coerceAtLeast(160)
                val (fboH1, texH1) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboH2, texH2) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val hiThresh = (0.90f - p1 * 0.34f).coerceIn(0.48f, 0.90f)
                val trailLen = (0.55f + p0 * 1.20f)
                val glowSpread = (0.55f + p3 * 1.15f)
                // Extract ONLY real bright scene highlights (natural warm-neutral fidelity, zero fake stripes!)
                runHighlightExtractPass(texOrig, fboH1, bw, bh, threshold = hiThresh, tintR = 1.06f, tintG = 1.02f, tintB = 0.96f)
                // Stretch extracted highlights into long silky luminous light trails + soft dreamy bloom
                runDirectionalBlurPass(texH1, fboH2, bw, bh, 4.5f * trailLen, 0.5f * trailLen)
                runDirectionalBlurPass(texH2, fboH1, bw, bh, 11.5f * trailLen, 1.2f * trailLen)
                runDirectionalBlurPass(texH1, fboH2, bw, bh, 20.0f * trailLen, 2.0f * trailLen)
                runSeparableBlurPass(texH2, fboH1, fboH2, texH1, bw, bh, radiusScale = 3.2f * glowSpread)
                texAux = texH2
            } else if (optMode == 20) {
                // Soft-Focus Dreamy Ghost Exposure Layer for 35mm Analog Double Exposure (zero harsh copy-paste edges!)
                val bw = (w / 2).coerceAtLeast(160)
                val bh = (h / 2).coerceAtLeast(160)
                val (fboH1, texH1) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboH2, texH2) = createFboTexture(bw, bh).also { fboIds.add(it.first); texIds.add(it.second) }
                runSeparableBlurPass(texOrig, fboH2, fboH1, texH2, bw, bh, radiusScale = 1.9f)
                runSeparableBlurPass(texH1, fboH2, fboH1, texH2, bw, bh, radiusScale = 3.4f)
                texAux = texH1
            } else if (optMode == 14 || optMode == 16 || optMode == 17) {
                // Calibrated Resolution-Independent Edge-Preserving Skin Bilateral Pass (1:1 matched to live preview)
                val (fboB1, texB1) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboB2, texB2) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
                val baseScale = (Math.min(w, h) / 1080f).coerceIn(0.75f, 3.00f)
                val sp = when (optMode) {
                    14 -> (1.65f + p0 * 1.45f) * baseScale
                    17 -> (1.75f + p0 * 1.15f) * baseScale
                    else -> 1.85f * baseScale
                }
                val sc = when (optMode) {
                    14 -> 0.080f + p0 * 0.060f
                    17 -> 0.095f + p0 * 0.040f
                    else -> 0.095f
                }
                runBilateralPass(texOrig, fboB1, w, h, 1f, 0f, sigmaSpace = sp, sigmaColor = sc)
                runBilateralPass(texB1, fboB2, w, h, 0f, 1f, sigmaSpace = sp, sigmaColor = sc)
                texAux = texB2
            }

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glUseProgram(progOpticalComposite)
            bindTex(0, texOrig, progOpticalComposite, "uTexOrig")
            bindTex(1, texAux, progOpticalComposite, "uTexAux")
            bindTex(2, texMask, progOpticalComposite, "uTexMask")
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progOpticalComposite, "uOptMode"), optMode)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progOpticalComposite, "uIntensity"), intensity)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progOpticalComposite, "uHasMask"), hasSubjectMask)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progOpticalComposite, "uTexSize"), w.toFloat(), h.toFloat())
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progOpticalComposite, "uSeed"), ((System.nanoTime() and 0xFFFFL) / 65535f))
            val locStyle = GLES20.glGetUniformLocation(progOpticalComposite, "uStyleParams")
            if (locStyle >= 0) {
                GLES20.glUniform4f(locStyle, p0, p1, p2, p3)
            }

            drawQuad(progOpticalComposite, flipY = false)
            readFboToBitmap(w, h)
        } finally {
            deleteGlResources(fboIds, texIds)
            if (ownsWork && !workBmp.isRecycled) workBmp.recycle()
        }
    }

    // =========================================================================
    // ENGINE D: CINEMA VOLUMETRIC NATURE SUITE (SUNBEAMS, RAIN, SNOW, MIST, FIREFLIES)
    // =========================================================================
    private fun renderProNature(
        sourceBitmap: Bitmap,
        effectId: String,
        intensity: Float,
        styleParams: FloatArray
    ): Bitmap? = runOnGlSync {
        val (w, h, workBmp, ownsWork) = prepareWorkBitmap(sourceBitmap)
        val texIds = mutableListOf<Int>()
        val fboIds = mutableListOf<Int>()
        try {
            val texOrig = uploadBitmapTexture(workBmp).also { texIds.add(it) }
            val (fboOut, texOut) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }

            val natureMode = when (effectId) {
                "nature_sunbeams" -> 1
                "nature_rain" -> 2
                "nature_snow" -> 3
                "nature_mist" -> 4
                "nature_fireflies" -> 5
                else -> 0
            }

            val p0 = styleParams.getOrElse(0) { intensity }.coerceIn(0f, 1f)
            val p1 = styleParams.getOrElse(1) { 0.50f }.coerceIn(0f, 1f)
            val p2 = styleParams.getOrElse(2) { 0.50f }.coerceIn(0f, 1f)
            val p3 = styleParams.getOrElse(3) { 0.50f }.coerceIn(0f, 1f)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glUseProgram(progNatureComposite)
            bindTex(0, texOrig, progNatureComposite, "uTexOrig")
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progNatureComposite, "uNatureMode"), natureMode)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progNatureComposite, "uIntensity"), intensity)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progNatureComposite, "uTexSize"), w.toFloat(), h.toFloat())
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progNatureComposite, "uSeed"), ((System.nanoTime() and 0xFFFFL) / 65535f))
            val locStyle = GLES20.glGetUniformLocation(progNatureComposite, "uStyleParams")
            if (locStyle >= 0) {
                GLES20.glUniform4f(locStyle, p0, p1, p2, p3)
            }

            drawQuad(progNatureComposite, flipY = false)
            readFboToBitmap(w, h)
        } finally {
            deleteGlResources(fboIds, texIds)
            if (ownsWork && !workBmp.isRecycled) workBmp.recycle()
        }
    }

    // =========================================================================
    // INTERNAL MULTI-PASS HELPERS
    // =========================================================================
    private data class WorkBitmapResult(val w: Int, val h: Int, val bmp: Bitmap, val ownsBmp: Boolean)

    private fun prepareWorkBitmap(src: Bitmap): WorkBitmapResult {
        val sw = src.width.coerceAtLeast(1)
        val sh = src.height.coerceAtLeast(1)
        val maxDim = Math.max(sw, sh)
        if (maxDim <= maxTexSize) {
            return WorkBitmapResult(sw, sh, src, false)
        }
        val scale = maxTexSize.toFloat() / maxDim.toFloat()
        val nw = (sw * scale).toInt().coerceAtLeast(64)
        val nh = (sh * scale).toInt().coerceAtLeast(64)
        val scaled = Bitmap.createScaledBitmap(src, nw, nh, true)
        return WorkBitmapResult(nw, nh, scaled, scaled !== src)
    }

    private fun runCopyPass(texIn: Int, fboOut: Int, w: Int, h: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progCopy)
        bindTex(0, texIn, progCopy, "uTex")
        drawQuad(progCopy, flipY = false)
    }

    private fun runDirectionalBlurPass(texIn: Int, fboOut: Int, w: Int, h: Int, stepX: Float, stepY: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progSeparableBlur)
        bindTex(0, texIn, progSeparableBlur, "uTex")
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progSeparableBlur, "uDir"), stepX / w.toFloat(), stepY / h.toFloat())
        drawQuad(progSeparableBlur, flipY = false)
    }

    private fun runSeparableBlurPass(texIn: Int, fboMid: Int, fboOut: Int, texMid: Int, w: Int, h: Int, radiusScale: Float) {
        runDirectionalBlurPass(texIn, fboMid, w, h, radiusScale, 0f)
        runDirectionalBlurPass(texMid, fboOut, w, h, 0f, radiusScale)
    }

    private fun runBilateralPass(texIn: Int, fboOut: Int, w: Int, h: Int, dirX: Float, dirY: Float, sigmaSpace: Float, sigmaColor: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progBilateral)
        bindTex(0, texIn, progBilateral, "uTex")
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progBilateral, "uDir"), dirX / w.toFloat(), dirY / h.toFloat())
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progBilateral, "uSigmas"), sigmaSpace, sigmaColor)
        drawQuad(progBilateral, flipY = false)
    }

    private fun runStructureTensorPass(texIn: Int, fboOut: Int, w: Int, h: Int, stepScale: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progStructureTensor)
        bindTex(0, texIn, progStructureTensor, "uTex")
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progStructureTensor, "uTexel"), stepScale / w.toFloat(), stepScale / h.toFloat())
        drawQuad(progStructureTensor, flipY = false)
    }

    private fun runFlowDoGPass(texColor: Int, texTensor: Int, fboOut: Int, w: Int, h: Int, stepScale: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progFlowDoG)
        bindTex(0, texColor, progFlowDoG, "uTexColor")
        bindTex(1, texTensor, progFlowDoG, "uTexTensor")
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progFlowDoG, "uTexel"), stepScale / w.toFloat(), stepScale / h.toFloat())
        drawQuad(progFlowDoG, flipY = false)
    }

    private fun runFlowSmoothPass(texDog: Int, texTensor: Int, fboOut: Int, w: Int, h: Int, stepScale: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progFlowSmooth)
        bindTex(0, texDog, progFlowSmooth, "uTexDog")
        bindTex(1, texTensor, progFlowSmooth, "uTexTensor")
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progFlowSmooth, "uTexel"), stepScale / w.toFloat(), stepScale / h.toFloat())
        drawQuad(progFlowSmooth, flipY = false)
    }

    private fun runAnisoKuwaharaPass(texColor: Int, texTensor: Int, fboOut: Int, w: Int, h: Int, radius: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progAnisoKuwahara)
        bindTex(0, texColor, progAnisoKuwahara, "uTexColor")
        bindTex(1, texTensor, progAnisoKuwahara, "uTexTensor")
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progAnisoKuwahara, "uTexel"), 1f / w.toFloat(), 1f / h.toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progAnisoKuwahara, "uRadius"), radius)
        drawQuad(progAnisoKuwahara, flipY = false)
    }

    private fun runHighlightExtractPass(
        texIn: Int, fboOut: Int, w: Int, h: Int,
        threshold: Float, tintR: Float, tintG: Float, tintB: Float
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboOut)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progHighlightExtract)
        bindTex(0, texIn, progHighlightExtract, "uTex")
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progHighlightExtract, "uThreshold"), threshold)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(progHighlightExtract, "uTint"), tintR, tintG, tintB)
        drawQuad(progHighlightExtract, flipY = false)
    }

    private fun uploadBitmapTexture(bmp: Bitmap): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val tex = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        return tex
    }

    private fun createFboTexture(w: Int, h: Int): Pair<Int, Int> {
        val fboArr = IntArray(1)
        val texArr = IntArray(1)
        GLES20.glGenFramebuffers(1, fboArr, 0)
        GLES20.glGenTextures(1, texArr, 0)
        val fbo = fboArr[0]
        val tex = texArr[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0)
        return Pair(fbo, tex)
    }

    private fun bindTex(unit: Int, texId: Int, program: Int, uniformName: String) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        val loc = GLES20.glGetUniformLocation(program, uniformName)
        if (loc >= 0) GLES20.glUniform1i(loc, unit)
    }

    private fun drawQuad(program: Int, flipY: Boolean) {
        val posLoc = GLES20.glGetAttribLocation(program, "aPos")
        val uvLoc = GLES20.glGetAttribLocation(program, "aUv")
        if (posLoc >= 0) {
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        }
        if (uvLoc >= 0) {
            GLES20.glEnableVertexAttribArray(uvLoc)
            GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 0, if (flipY) quadTexCoordsFlipY else quadTexCoords)
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (posLoc >= 0) GLES20.glDisableVertexAttribArray(posLoc)
        if (uvLoc >= 0) GLES20.glDisableVertexAttribArray(uvLoc)
    }

    private fun readFboToBitmap(w: Int, h: Int): Bitmap {
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.copyPixelsFromBuffer(buf)
        return out
    }

    private fun deleteGlResources(fboIds: List<Int>, texIds: List<Int>) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (fboIds.isNotEmpty()) {
            val arr = fboIds.toIntArray()
            GLES20.glDeleteFramebuffers(arr.size, arr, 0)
        }
        if (texIds.isNotEmpty()) {
            val arr = texIds.toIntArray()
            GLES20.glDeleteTextures(arr.size, arr, 0)
        }
        GLES20.glFlush()
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile error: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun createProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        if (vs == 0 || fs == 0) return 0
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] == 0) {
            Log.e(TAG, "Program link error: ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    // =========================================================================
    // FILMIC STOCK PROFILES (Non-Linear Toe/S-Curve/Shoulder + 3-Way Split Toning)
    // Shared publicly so OpenGLSurfaceProcessor (Live Preview/Video) & ProGpuPhotoRenderer match 1:1
    // =========================================================================
    data class FilmStockProfile(
        val id: Int,
        val toeLift: Float,
        val sContrast: Float,
        val shoulderSoft: Float,
        val saturation: Float,
        val shadowR: Float, val shadowG: Float, val shadowB: Float,
        val midR: Float, val midG: Float, val midB: Float,
        val highR: Float, val highG: Float, val highB: Float,
        val clarityBoost: Float = 0.08f,
        val grainBoost: Float = 0.0f,
        val vignetteBoost: Float = 0.0f,
        val isMono: Boolean = false,
        val skinProtect: Float = 0.65f
    )

    private fun resolveFilmProfile(filterId: String): FilmStockProfile = resolveSharedFilmProfile(filterId)

    companion object {
        fun resolveSharedFilmProfile(filterId: String): FilmStockProfile {
            return when (filterId.lowercase(Locale.ROOT)) {
            "portra_400", "filter_portra_400" -> FilmStockProfile(
                id = 1, toeLift = 0.032f, sContrast = 1.06f, shoulderSoft = 0.24f, saturation = 1.08f,
                shadowR = 0.01f, shadowG = 0.022f, shadowB = 0.028f,
                midR = 0.045f, midG = 0.018f, midB = -0.028f,
                highR = 0.04f, highG = 0.025f, highB = -0.015f,
                clarityBoost = 0.08f, grainBoost = 0.06f, vignetteBoost = 0.14f, skinProtect = 0.85f
            )
            "fuji_400h", "filter_fuji_400h" -> FilmStockProfile(
                id = 2, toeLift = 0.038f, sContrast = 1.04f, shoulderSoft = 0.26f, saturation = 1.04f,
                shadowR = -0.025f, shadowG = 0.035f, shadowB = 0.040f,
                midR = 0.010f, midG = 0.020f, midB = 0.005f,
                highR = 0.015f, highG = 0.028f, highB = 0.018f,
                clarityBoost = 0.07f, grainBoost = 0.055f, vignetteBoost = 0.12f, skinProtect = 0.80f
            )
            "lut_teal_orange", "filter_lut_blockbuster_teal_orange", "teal_orange", "filter_teal_orange", "cinematic" -> FilmStockProfile(
                id = 3, toeLift = 0.012f, sContrast = 1.24f, shoulderSoft = 0.22f, saturation = 1.22f,
                shadowR = -0.09f, shadowG = 0.035f, shadowB = 0.095f,
                midR = 0.055f, midG = 0.015f, midB = -0.045f,
                highR = 0.085f, highG = 0.035f, highB = -0.055f,
                clarityBoost = 0.16f, grainBoost = 0.045f, vignetteBoost = 0.24f, skinProtect = 0.82f
            )
            "lut_bleach_bypass", "filter_lut_bleach_bypass" -> FilmStockProfile(
                id = 4, toeLift = 0.0f, sContrast = 1.48f, shoulderSoft = 0.14f, saturation = 0.50f,
                shadowR = -0.02f, shadowG = 0.01f, shadowB = 0.035f,
                midR = 0.01f, midG = 0.01f, midB = 0.0f,
                highR = 0.03f, highG = 0.025f, highB = 0.01f,
                clarityBoost = 0.28f, grainBoost = 0.08f, vignetteBoost = 0.26f, skinProtect = 0.40f
            )
            "lut_matte_cinema", "filter_lut_matte_cinema" -> FilmStockProfile(
                id = 5, toeLift = 0.085f, sContrast = 0.94f, shoulderSoft = 0.30f, saturation = 0.86f,
                shadowR = 0.02f, shadowG = 0.022f, shadowB = 0.032f,
                midR = 0.025f, midG = 0.014f, midB = -0.018f,
                highR = 0.030f, highG = 0.020f, highB = -0.012f,
                clarityBoost = 0.06f, grainBoost = 0.06f, vignetteBoost = 0.18f, skinProtect = 0.78f
            )
            "lut_anamorphic_cyan", "filter_lut_anamorphic_cyan" -> FilmStockProfile(
                id = 6, toeLift = 0.014f, sContrast = 1.22f, shoulderSoft = 0.20f, saturation = 1.14f,
                shadowR = -0.08f, shadowG = 0.045f, shadowB = 0.11f,
                midR = -0.02f, midG = 0.025f, midB = 0.055f,
                highR = 0.03f, highG = 0.05f, highB = 0.07f,
                clarityBoost = 0.15f, grainBoost = 0.05f, vignetteBoost = 0.24f, skinProtect = 0.75f
            )
            "lut_midnight_neon", "filter_lut_midnight_neon", "cyberpunk", "cyber" -> FilmStockProfile(
                id = 7, toeLift = 0.008f, sContrast = 1.32f, shoulderSoft = 0.16f, saturation = 1.42f,
                shadowR = 0.03f, shadowG = -0.035f, shadowB = 0.14f,
                midR = 0.07f, midG = -0.025f, midB = 0.09f,
                highR = 0.02f, highG = 0.08f, highB = 0.12f,
                clarityBoost = 0.22f, grainBoost = 0.05f, vignetteBoost = 0.26f, skinProtect = 0.55f
            )
            "lut_warm_documentary", "filter_lut_warm_documentary", "golden_nostalgia", "filter_golden_nostalgia", "sunset_warmth", "filter_sunset_warmth" -> FilmStockProfile(
                id = 8, toeLift = 0.028f, sContrast = 1.12f, shoulderSoft = 0.24f, saturation = 1.18f,
                shadowR = 0.035f, shadowG = 0.010f, shadowB = -0.035f,
                midR = 0.065f, midG = 0.030f, midB = -0.055f,
                highR = 0.085f, highG = 0.048f, highB = -0.045f,
                clarityBoost = 0.12f, grainBoost = 0.055f, vignetteBoost = 0.20f, skinProtect = 0.85f
            )
            "velvia_landscape", "filter_velvia_landscape", "hdr" -> FilmStockProfile(
                id = 9, toeLift = 0.004f, sContrast = 1.28f, shoulderSoft = 0.20f, saturation = 1.38f,
                shadowR = -0.02f, shadowG = 0.015f, shadowB = 0.04f,
                midR = 0.02f, midG = 0.035f, midB = 0.02f,
                highR = 0.03f, highG = 0.02f, highB = 0.0f,
                clarityBoost = 0.26f, grainBoost = 0.02f, vignetteBoost = 0.16f, skinProtect = 0.72f
            )
            "nordic_slate", "filter_nordic_slate", "nordic_blue", "filter_nordic_blue", "filter_nordic_mood", "arctic_mist", "filter_arctic_mist" -> FilmStockProfile(
                id = 10, toeLift = 0.035f, sContrast = 1.10f, shoulderSoft = 0.25f, saturation = 0.70f,
                shadowR = -0.055f, shadowG = 0.010f, shadowB = 0.085f,
                midR = -0.020f, midG = 0.012f, midB = 0.055f,
                highR = 0.01f, highG = 0.025f, highB = 0.050f,
                clarityBoost = 0.14f, grainBoost = 0.045f, vignetteBoost = 0.20f, skinProtect = 0.76f
            )
            "lut_noir_cinema", "filter_lut_noir_cinema", "high_contrast_noir", "filter_high_contrast_noir", "noir_contrast", "filter_noir_contrast" -> FilmStockProfile(
                id = 11, toeLift = 0.0f, sContrast = 1.62f, shoulderSoft = 0.14f, saturation = 0f,
                shadowR = -0.015f, shadowG = -0.008f, shadowB = 0.015f,
                midR = 0f, midG = 0f, midB = 0f,
                highR = 0.025f, highG = 0.022f, highB = 0.015f,
                clarityBoost = 0.26f, grainBoost = 0.10f, vignetteBoost = 0.32f, isMono = true
            )
            "ilford_grain", "filter_ilford_grain", "classic_mono", "filter_classic_mono", "bw", "black_and_white", "mono", "silver_gelatin", "filter_silver_gelatin" -> FilmStockProfile(
                id = 12, toeLift = 0.018f, sContrast = 1.28f, shoulderSoft = 0.22f, saturation = 0f,
                shadowR = 0.005f, shadowG = 0.005f, shadowB = 0.012f,
                midR = 0.008f, midG = 0.006f, midB = 0.0f,
                highR = 0.02f, highG = 0.016f, highB = 0.008f,
                clarityBoost = 0.20f, grainBoost = 0.12f, vignetteBoost = 0.22f, isMono = true
            )
            "antique_sepia", "filter_antique_sepia", "vintage", "super8_vintage", "filter_super8_vintage", "filter_super8_retro" -> FilmStockProfile(
                id = 13, toeLift = 0.048f, sContrast = 1.12f, shoulderSoft = 0.26f, saturation = 0.62f,
                shadowR = 0.045f, shadowG = 0.018f, shadowB = -0.045f,
                midR = 0.075f, midG = 0.036f, midB = -0.065f,
                highR = 0.085f, highG = 0.055f, highB = -0.045f,
                clarityBoost = 0.10f, grainBoost = 0.10f, vignetteBoost = 0.28f, skinProtect = 0.70f
            )
            "matrix_code", "filter_matrix_code" -> FilmStockProfile(
                id = 14, toeLift = 0.006f, sContrast = 1.28f, shoulderSoft = 0.18f, saturation = 0.78f,
                shadowR = -0.06f, shadowG = 0.065f, shadowB = -0.03f,
                midR = -0.04f, midG = 0.08f, midB = -0.02f,
                highR = -0.02f, highG = 0.09f, highB = 0.01f,
                clarityBoost = 0.20f, grainBoost = 0.05f, vignetteBoost = 0.24f, skinProtect = 0.30f
            )
            "pastel_dream", "filter_pastel_dream" -> FilmStockProfile(
                id = 15, toeLift = 0.075f, sContrast = 0.90f, shoulderSoft = 0.32f, saturation = 0.84f,
                shadowR = 0.035f, shadowG = 0.020f, shadowB = 0.055f,
                midR = 0.040f, midG = 0.025f, midB = 0.045f,
                highR = 0.045f, highG = 0.035f, highB = 0.055f,
                clarityBoost = 0.04f, grainBoost = 0.04f, vignetteBoost = 0.10f, skinProtect = 0.85f
            )
            "lut_rec709", "filter_lut_rec709" -> FilmStockProfile(
                id = 16, toeLift = 0.008f, sContrast = 1.15f, shoulderSoft = 0.22f, saturation = 1.10f,
                shadowR = 0f, shadowG = 0f, shadowB = 0.01f,
                midR = 0.01f, midG = 0.005f, midB = 0f,
                highR = 0.01f, highG = 0.01f, highB = 0f,
                clarityBoost = 0.14f, grainBoost = 0.0f, vignetteBoost = 0.08f, skinProtect = 0.85f
            )
            "lut_flat_log", "filter_lut_flat_log" -> FilmStockProfile(
                id = 17, toeLift = 0.095f, sContrast = 0.72f, shoulderSoft = 0.35f, saturation = 0.65f,
                shadowR = 0f, shadowG = 0f, shadowB = 0f,
                midR = 0f, midG = 0f, midB = 0f,
                highR = 0f, highG = 0f, highB = 0f,
                clarityBoost = 0.0f, grainBoost = 0.0f, vignetteBoost = 0.0f, skinProtect = 0.90f
            )
            else -> FilmStockProfile(
                id = 0, toeLift = 0.0f, sContrast = 1.0f, shoulderSoft = 0.12f, saturation = 1.0f,
                shadowR = 0f, shadowG = 0f, shadowB = 0f,
                midR = 0f, midG = 0f, midB = 0f,
                highR = 0f, highG = 0f, highB = 0f,
                clarityBoost = 0.0f, grainBoost = 0.0f, vignetteBoost = 0.0f, skinProtect = 0.70f
            )
            }
        }

        private const val TAG = "ProGpuPhotoRenderer"

        private const val VS_QUAD = """
            attribute vec2 aPos;
            attribute vec2 aUv;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
            }
        """

        private const val FS_COPY = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            void main() {
                gl_FragColor = texture2D(uTex, vUv);
            }
        """

        // 9-tap Separable Gaussian Blur (used for Clarity, Structure Tensor smoothing, Pyramid Bloom)
        private const val FS_SEPARABLE_BLUR = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTex;
            uniform vec2 uDir;
            void main() {
                vec4 acc = texture2D(uTex, vUv) * 0.227027;
                acc += texture2D(uTex, clamp(vUv + uDir * 1.384615, 0.0, 1.0)) * 0.316216;
                acc += texture2D(uTex, clamp(vUv - uDir * 1.384615, 0.0, 1.0)) * 0.316216;
                acc += texture2D(uTex, clamp(vUv + uDir * 3.230769, 0.0, 1.0)) * 0.070270;
                acc += texture2D(uTex, clamp(vUv - uDir * 3.230769, 0.0, 1.0)) * 0.070270;
                gl_FragColor = acc;
            }
        """

        // 11-tap Separable Edge-Preserving Bilateral Abstraction (Perceptual Luma + Chroma weighting)
        private const val FS_BILATERAL = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTex;
            uniform vec2 uDir;
            uniform vec2 uSigmas;
            void main() {
                vec3 center = texture2D(uTex, vUv).rgb;
                float invTwoColor = 1.0 / max(2.0 * uSigmas.y * uSigmas.y, 0.001);
                vec3 acc = center;
                float wSum = 1.0;
                for (int k = -5; k <= 5; k++) {
                    if (k == 0) continue;
                    float fk = float(k);
                    vec3 s = texture2D(uTex, clamp(vUv + uDir * (fk * uSigmas.x * 0.65), 0.0, 1.0)).rgb;
                    vec3 diff = s - center;
                    // Perceptual weight emphasizes luminance + green fidelity for silky skin preservation
                    float dc2 = dot(diff * vec3(0.85, 1.15, 0.80), diff * vec3(0.85, 1.15, 0.80));
                    float w = exp(-fk * fk * 0.14 - dc2 * invTwoColor);
                    acc += s * w;
                    wSum += w;
                }
                gl_FragColor = vec4(acc / max(wSum, 0.001), 1.0);
            }
        """

        // Structure Tensor Pass: computes Sobel (gx, gy) -> packs (gx*gx, gy*gy, gx*gy + 0.5, luma)
        private const val FS_STRUCTURE_TENSOR = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTex;
            uniform vec2 uTexel;
            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
            void main() {
                vec3 tl = texture2D(uTex, clamp(vUv + vec2(-uTexel.x, -uTexel.y), 0.0, 1.0)).rgb;
                vec3 tc = texture2D(uTex, clamp(vUv + vec2( 0.0,      -uTexel.y), 0.0, 1.0)).rgb;
                vec3 tr = texture2D(uTex, clamp(vUv + vec2( uTexel.x, -uTexel.y), 0.0, 1.0)).rgb;
                vec3 ml = texture2D(uTex, clamp(vUv + vec2(-uTexel.x,  0.0     ), 0.0, 1.0)).rgb;
                vec3 mc = texture2D(uTex, vUv).rgb;
                vec3 mr = texture2D(uTex, clamp(vUv + vec2( uTexel.x,  0.0     ), 0.0, 1.0)).rgb;
                vec3 bl = texture2D(uTex, clamp(vUv + vec2(-uTexel.x,  uTexel.y), 0.0, 1.0)).rgb;
                vec3 bc = texture2D(uTex, clamp(vUv + vec2( 0.0,       uTexel.y), 0.0, 1.0)).rgb;
                vec3 br = texture2D(uTex, clamp(vUv + vec2( uTexel.x,  uTexel.y), 0.0, 1.0)).rgb;
                vec3 gx = (-tl - 2.0 * ml - bl + tr + 2.0 * mr + br) * 0.25;
                vec3 gy = (-tl - 2.0 * tc - tr + bl + 2.0 * bc + br) * 0.25;
                float jx = clamp(dot(gx, gx) * 2.4, 0.0, 1.0);
                float jy = clamp(dot(gy, gy) * 2.4, 0.0, 1.0);
                float jxy = clamp(dot(gx, gy) * 2.4 * 0.5 + 0.5, 0.0, 1.0);
                gl_FragColor = vec4(jx, jy, jxy, luma(mc));
            }
        """

        // Flow-Based Difference of Gaussians (FDoG Pass 1: Gradient-Normal DoG + Color Vector Edge)
        private const val FS_FLOW_DOG = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTexColor;
            uniform sampler2D uTexTensor;
            uniform vec2 uTexel;
            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
            void main() {
                vec4 t = texture2D(uTexTensor, vUv);
                float E = t.r;
                float G = t.g;
                float F = (t.b - 0.5) * 2.0;
                float disc = sqrt(max((E - G) * (E - G) + 4.0 * F * F, 0.0));
                float lambda1 = 0.5 * (E + G + disc);
                vec2 gradDir = vec2(lambda1 - G, F);
                float gl = length(gradDir);
                vec2 nDir = (gl > 0.0005) ? (gradDir / gl) : vec2(1.0, 0.0);

                // 1D Difference of Gaussians perpendicular to contour tangent (sharp ink stroke across edge)
                float c0 = luma(texture2D(uTexColor, vUv).rgb);
                float fineAcc = c0 * 0.44;
                float wideAcc = c0 * 0.24;
                float c1p = luma(texture2D(uTexColor, clamp(vUv + nDir * uTexel * 1.0, 0.0, 1.0)).rgb);
                float c1m = luma(texture2D(uTexColor, clamp(vUv - nDir * uTexel * 1.0, 0.0, 1.0)).rgb);
                float c2p = luma(texture2D(uTexColor, clamp(vUv + nDir * uTexel * 2.2, 0.0, 1.0)).rgb);
                float c2m = luma(texture2D(uTexColor, clamp(vUv - nDir * uTexel * 2.2, 0.0, 1.0)).rgb);
                float c3p = luma(texture2D(uTexColor, clamp(vUv + nDir * uTexel * 3.6, 0.0, 1.0)).rgb);
                float c3m = luma(texture2D(uTexColor, clamp(vUv - nDir * uTexel * 3.6, 0.0, 1.0)).rgb);

                fineAcc += (c1p + c1m) * 0.28;
                wideAcc += (c1p + c1m) * 0.19 + (c2p + c2m) * 0.13 + (c3p + c3m) * 0.06;

                // Dark-side contour response (XDoG) + crisp omni-directional Sobel + dual-scale chroma boundary
                float dogResp = max(0.0, (wideAcc - fineAcc * 0.988) * 12.5);
                vec3 colP1 = texture2D(uTexColor, clamp(vUv + nDir * uTexel * 1.10, 0.0, 1.0)).rgb;
                vec3 colM1 = texture2D(uTexColor, clamp(vUv - nDir * uTexel * 1.10, 0.0, 1.0)).rgb;
                vec3 colP2 = texture2D(uTexColor, clamp(vUv + nDir * uTexel * 2.20, 0.0, 1.0)).rgb;
                vec3 colM2 = texture2D(uTexColor, clamp(vUv - nDir * uTexel * 2.20, 0.0, 1.0)).rgb;
                float lL = luma(texture2D(uTexColor, clamp(vUv - vec2(uTexel.x * 1.15, 0.0), 0.0, 1.0)).rgb);
                float lR = luma(texture2D(uTexColor, clamp(vUv + vec2(uTexel.x * 1.15, 0.0), 0.0, 1.0)).rgb);
                float lU = luma(texture2D(uTexColor, clamp(vUv - vec2(0.0, uTexel.y * 1.15), 0.0, 1.0)).rgb);
                float lD = luma(texture2D(uTexColor, clamp(vUv + vec2(0.0, uTexel.y * 1.15), 0.0, 1.0)).rgb);
                float sobelMag = length(vec2(lR - lL, lD - lU)) * 2.15;
                float chromaEdge = length(colP1 - colM1) * 1.20 + length(colP2 - colM2) * 0.65;
                float rawEdge = max(max(dogResp, sobelMag), chromaEdge);
                // Crisp facial features (eyes, eyebrows, nose, beard) lock cleanly while skin pores stay suppressed
                float edgeStrength = clamp(smoothstep(0.085, 0.40, rawEdge), 0.0, 1.0);
                gl_FragColor = vec4(edgeStrength, chromaEdge, dogResp, 1.0);
            }
        """

        // Flow-Based Coherent Line Integration (FDoG Pass 2: smooths ink ALONG contour tangent -> hand-inked strokes!)
        private const val FS_FLOW_SMOOTH = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTexDog;
            uniform sampler2D uTexTensor;
            uniform vec2 uTexel;
            vec2 tangentAt(vec2 uv) {
                vec4 t = texture2D(uTexTensor, uv);
                float E = t.r;
                float G = t.g;
                float F = (t.b - 0.5) * 2.0;
                float disc = sqrt(max((E - G) * (E - G) + 4.0 * F * F, 0.0));
                float lambda1 = 0.5 * (E + G + disc);
                vec2 v = vec2(F, -(lambda1 - G));
                float len = length(v);
                return (len > 0.0005) ? (v / len) : vec2(0.0, 1.0);
            }
            void main() {
                float acc = texture2D(uTexDog, vUv).r * 0.28;
                float wSum = 0.28;
                vec2 pPos = vUv;
                vec2 pNeg = vUv;
                vec2 tPos = tangentAt(vUv);
                vec2 tNeg = -tPos;
                for (int k = 1; k <= 4; k++) {
                    float w = exp(-float(k * k) * 0.14);
                    pPos = clamp(pPos + tPos * uTexel, 0.0, 1.0);
                    pNeg = clamp(pNeg + tNeg * uTexel, 0.0, 1.0);
                    vec2 nextP = tangentAt(pPos);
                    if (dot(nextP, tPos) < 0.0) nextP = -nextP;
                    tPos = normalize(mix(tPos, nextP, 0.55));
                    vec2 nextN = tangentAt(pNeg);
                    if (dot(nextN, tNeg) < 0.0) nextN = -nextN;
                    tNeg = normalize(mix(tNeg, nextN, 0.55));
                    acc += (texture2D(uTexDog, pPos).r + texture2D(uTexDog, pNeg).r) * w;
                    wSum += 2.0 * w;
                }
                float coherent = acc / max(wSum, 0.001);
                gl_FragColor = vec4(coherent, coherent, coherent, 1.0);
            }
        """

        // Anisotropic Flow-Aligned Kuwahara Filter (Oil Paint / Watercolor / Pastel curved brushstrokes!)
        private const val FS_ANISO_KUWAHARA = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTexColor;
            uniform sampler2D uTexTensor;
            uniform vec2 uTexel;
            uniform float uRadius;
            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
            void main() {
                vec4 t = texture2D(uTexTensor, vUv);
                float E = t.r;
                float G = t.g;
                float F = (t.b - 0.5) * 2.0;
                float disc = sqrt(max((E - G) * (E - G) + 4.0 * F * F, 0.0));
                float lambda1 = 0.5 * (E + G + disc);
                float lambda2 = max(0.0, 0.5 * (E + G - disc));
                float aniso = clamp((lambda1 - lambda2) / (lambda1 + lambda2 + 0.002), 0.0, 0.85);
                vec2 tang = vec2(F, -(lambda1 - G));
                float tl = length(tang);
                vec2 tDir = (tl > 0.0005) ? (tang / tl) : vec2(1.0, 0.0);
                vec2 nDir = vec2(-tDir.y, tDir.x);

                // Stretch ellipse along tangent flow and compress across edge -> crisp curved brushstrokes!
                float scaleT = uRadius * (1.0 + aniso * 0.95);
                float scaleN = uRadius * (1.0 - aniso * 0.42);

                vec3 m0 = vec3(0.0); vec3 m1 = vec3(0.0); vec3 m2 = vec3(0.0); vec3 m3 = vec3(0.0);
                float q0 = 0.0; float q1 = 0.0; float q2 = 0.0; float q3 = 0.0;
                for (int dy = -2; dy <= 0; dy++) {
                    for (int dx = -2; dx <= 0; dx++) {
                        float fx = float(dx);
                        float fy = float(dy);
                        vec2 off0 = (tDir * (fx * scaleT) + nDir * (fy * scaleN)) * uTexel;
                        vec2 off1 = (tDir * (-fx * scaleT) + nDir * (fy * scaleN)) * uTexel;
                        vec2 off2 = (tDir * (fx * scaleT) + nDir * (-fy * scaleN)) * uTexel;
                        vec2 off3 = (tDir * (-fx * scaleT) + nDir * (-fy * scaleN)) * uTexel;

                        vec3 c0 = texture2D(uTexColor, clamp(vUv + off0, 0.0, 1.0)).rgb;
                        vec3 c1 = texture2D(uTexColor, clamp(vUv + off1, 0.0, 1.0)).rgb;
                        vec3 c2 = texture2D(uTexColor, clamp(vUv + off2, 0.0, 1.0)).rgb;
                        vec3 c3 = texture2D(uTexColor, clamp(vUv + off3, 0.0, 1.0)).rgb;

                        m0 += c0; float l0 = luma(c0); q0 += l0 * l0;
                        m1 += c1; float l1 = luma(c1); q1 += l1 * l1;
                        m2 += c2; float l2 = luma(c2); q2 += l2 * l2;
                        m3 += c3; float l3 = luma(c3); q3 += l3 * l3;
                    }
                }
                m0 /= 9.0; m1 /= 9.0; m2 /= 9.0; m3 /= 9.0;
                float v0 = max(0.0, q0 / 9.0 - pow(luma(m0), 2.0));
                float v1 = max(0.0, q1 / 9.0 - pow(luma(m1), 2.0));
                float v2 = max(0.0, q2 / 9.0 - pow(luma(m2), 2.0));
                float v3 = max(0.0, q3 / 9.0 - pow(luma(m3), 2.0));
                // True sharp Anisotropic Kuwahara weighting: snaps crisply to lowest-variance quadrant (real oil brushstrokes, zero blur!)
                float w0 = 1.0 / (1.0 + v0 * 520.0 + v0 * v0 * 650000.0);
                float w1 = 1.0 / (1.0 + v1 * 520.0 + v1 * v1 * 650000.0);
                float w2 = 1.0 / (1.0 + v2 * 520.0 + v2 * v2 * 650000.0);
                float w3 = 1.0 / (1.0 + v3 * 520.0 + v3 * v3 * 650000.0);
                vec3 painted = (m0 * w0 + m1 * w1 + m2 * w2 + m3 * w3) / max(w0 + w1 + w2 + w3, 0.0001);
                gl_FragColor = vec4(painted, 1.0);
            }
        """

        // Highlight Specular Extractor for Halation & Anamorphic Optical Bloom Pyramid
        private const val FS_HIGHLIGHT_EXTRACT = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTex;
            uniform float uThreshold;
            uniform vec3 uTint;
            void main() {
                vec3 c = texture2D(uTex, vUv).rgb;
                float lum = dot(c, vec3(0.299, 0.587, 0.114));
                float bright = smoothstep(uThreshold, min(0.995, uThreshold + 0.22), lum);
                float energy = bright * bright;
                gl_FragColor = vec4(clamp(c * uTint * energy * 1.45, 0.0, 1.0), 1.0);
            }
        """

        // PILLAR 1: PRO FILMIC & CINEMA 12-CONTROL FILTER ENGINE SHADER
        private const val FS_FILM_GRADE = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTexOrig;
            uniform sampler2D uTexSmooth;
            uniform sampler2D uTexBloom;
            uniform float uUseColorMat;
            uniform mat3 uColorMat;
            uniform vec3 uColorOff;
            uniform vec4 uCurveParams;  // base: toeLift, sContrast, shoulderSoft, baseSat
            uniform vec3 uShadowTint;
            uniform vec3 uMidTint;
            uniform vec3 uHighTint;
            uniform vec4 uDetailParams; // clarity, totalGrain, totalVignette, userBrightness
            uniform vec4 uLabTone;      // filterIntensity(0..1), userContrast, highlights(-1..1), shadows(-1..1)
            uniform vec4 uLabColor;     // userSaturation(0..2), temperature(-1..1), tint(-1..1), userFade(0..0.16)
            uniform float uLabSharpness; // edge-aware micro-sharpness (0..1)
            uniform vec4 uExtraParams;  // isMono, skinProtect, halationAmt, flareAmt
            uniform vec2 uTexSize;
            uniform float uSeed;

            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

            // Soft filmic S-curve with matte toe lift & creamy highlight shoulder roll-off
            vec3 filmCurve(vec3 x, float toe, float con, float shoulder) {
                vec3 c = clamp(x, 0.0, 1.0);
                vec3 centered = c - 0.48;
                float damp = max(0.0, con - 1.0) * 0.55;
                vec3 s = clamp(0.48 + centered * con / (1.0 + abs(centered) * damp), 0.0, 1.0);
                vec3 softHi = s / (1.0 + shoulder * max(vec3(0.0), s - 0.55));
                softHi = softHi * (1.0 + shoulder * 0.45);
                return clamp(toe + softHi * (1.0 - toe), 0.0, 1.0);
            }

            // Soft organic multi-frequency silver-halide film grain
            float analogGrain(vec2 uv, float seed) {
                vec2 p = uv * uTexSize * 0.48;
                float n1 = fract(sin(dot(p + seed * 13.7, vec2(127.1, 311.7))) * 43758.5453);
                float n2 = fract(sin(dot(p * 0.52 - seed * 7.3, vec2(269.5, 183.3))) * 43758.5453);
                return (n1 * 0.62 + n2 * 0.38) - 0.5;
            }

            void main() {
                vec3 orig = texture2D(uTexOrig, vUv).rgb;
                vec3 smoothC = texture2D(uTexSmooth, vUv).rgb;

                // 1. Edge-Aware Micro-Sharpness (0..100) + Optical Local Clarity (avoids skin-pore / night-sky noise)
                float origLum = luma(orig);
                float midWeight = 4.0 * origLum * (1.0 - origLum);
                vec3 detail = orig - smoothC;
                float edgeMag = length(detail);
                float noiseGate = smoothstep(0.012, 0.065, edgeMag);
                float sharpBoost = uLabSharpness * 1.15 * noiseGate;
                float clarityBoost = uDetailParams.x * (0.45 + 0.75 * midWeight);
                vec3 c = clamp(orig + detail * (clarityBoost + sharpBoost), 0.0, 1.0);

                // 2. Perceptual Temperature & Tint White-Balance (luminance-preserving)
                float temp = uLabColor.y;
                float tint = uLabColor.z;
                if (abs(temp) > 0.002 || abs(tint) > 0.002) {
                    float preL = luma(c);
                    vec3 wb = vec3(
                        c.r * (1.0 + temp * 0.24 + tint * 0.12),
                        c.g * (1.0 + temp * 0.03 - tint * 0.18),
                        c.b * (1.0 - temp * 0.26 + tint * 0.12)
                    );
                    float postL = max(luma(wb), 0.001);
                    c = clamp(mix(wb, wb * (preL / postL), 0.45), 0.0, 1.0);
                }

                // 3. Luminance-Masked Highlights & Shadows Recovery/Lift
                float hiAdj = uLabTone.z;
                float shAdj = uLabTone.w;
                if (abs(hiAdj) > 0.002 || abs(shAdj) > 0.002) {
                    float curL = luma(c);
                    float hiMask = smoothstep(0.45, 0.96, curL);
                    float shMask = 1.0 - smoothstep(0.04, 0.56, curL);
                    float hiShift = hiAdj * 0.28 * hiMask * hiMask;
                    float shShift = shAdj * 0.30 * shMask * shMask;
                    float targetL = clamp(curL + hiShift + shShift, 0.0, 1.0);
                    float ratio = (curL > 0.004) ? (targetL / curL) : 1.0;
                    vec3 scaled = mix(c + vec3(hiShift + shShift), c * ratio, 0.65);
                    c = clamp(scaled, 0.0, 1.0);
                }

                // Skin-tone protection mask (keeps faces natural under split-toning & high saturation)
                float curSkinLum = luma(c);
                float skinScore = smoothstep(0.02, 0.20, c.r - c.b) *
                                  smoothstep(-0.02, 0.14, c.r - c.g) *
                                  smoothstep(0.14, 0.35, curSkinLum) *
                                  (1.0 - smoothstep(0.76, 0.94, curSkinLum));
                float skinKeep = skinScore * uExtraParams.y;

                // 4. Base Filter Profile (Filmic Curve + 3-Way Split Toning + Panchromatic B&W), blended by Filter Intensity
                float fInt = clamp(uLabTone.x, 0.0, 1.0);
                if (fInt > 0.002) {
                    vec3 graded = c;
                    if (uUseColorMat > 0.5) {
                        graded = clamp(uColorMat * graded + uColorOff, 0.0, 1.0);
                        graded = filmCurve(graded, 0.0, 1.04, 0.14);
                    } else {
                        graded = filmCurve(graded, uCurveParams.x, uCurveParams.y, uCurveParams.z);
                        float l = luma(graded);
                        float wShadow = pow(clamp(1.0 - l * 1.45, 0.0, 1.0), 1.6);
                        float wHigh = pow(clamp((l - 0.35) * 1.54, 0.0, 1.0), 1.5);
                        float wMid = clamp(1.0 - wShadow - wHigh, 0.0, 1.0);
                        vec3 splitShift = uShadowTint * wShadow * (1.0 - skinKeep * 0.65)
                                        + uMidTint * wMid * (1.0 - skinKeep * 0.35)
                                        + uHighTint * wHigh * (1.0 - skinKeep * 0.45);
                        graded = clamp(graded + splitShift, 0.0, 1.0);

                        if (uExtraParams.x > 0.5) {
                            float bw = dot(graded, vec3(0.36, 0.54, 0.10));
                            graded = clamp(vec3(bw) + splitShift * 0.6, 0.0, 1.0);
                        } else {
                            float lg = luma(graded);
                            float baseSat = mix(uCurveParams.w, min(uCurveParams.w, 1.14), skinKeep * 0.55);
                            graded = clamp(mix(vec3(lg), graded, baseSat), 0.0, 1.0);
                        }
                    }
                    c = mix(c, graded, fInt);
                }

                // 5. User Brightness (-100..+100), Filmic S-Curve Contrast (-100..+100), Skin-Protected Saturation (0..200), Matte Fade (0..100)
                c = clamp(c + vec3(uDetailParams.w), 0.0, 1.0);
                if (abs(uLabTone.y - 1.0) > 0.002 || uLabColor.w > 0.001) {
                    c = filmCurve(c, uLabColor.w, uLabTone.y, 0.12);
                }
                if (abs(uLabColor.x - 1.0) > 0.002) {
                    float lg2 = luma(c);
                    float effUserSat = (uLabColor.x > 1.0)
                        ? mix(uLabColor.x, 1.0 + (uLabColor.x - 1.0) * 0.45, skinKeep * 0.72)
                        : uLabColor.x;
                    c = clamp(mix(vec3(lg2), c, effUserSat), 0.0, 1.0);
                }

                // 6. Optional Real Highlight Bloom (Halation or Anamorphic Streak)
                if (uExtraParams.z > 0.01 || uExtraParams.w > 0.01) {
                    vec3 bloom = texture2D(uTexBloom, vUv).rgb;
                    float amt = max(uExtraParams.z, uExtraParams.w);
                    c = 1.0 - (1.0 - c) * (1.0 - clamp(bloom * amt * 1.25, 0.0, 0.92));
                }

                // 7. Optical Cosine^4 Lens Vignette (preserves corner color richness)
                if (uDetailParams.z > 0.01) {
                    vec2 d = (vUv - 0.5) * 1.32;
                    float cosTheta = 1.0 / sqrt(1.0 + dot(d, d));
                    float falloff = pow(cosTheta, 3.6);
                    float vMix = mix(1.0, falloff, uDetailParams.z);
                    c *= vMix;
                }

                // 8. Luminance-Weighted 35mm Analog Micro-Grain (peak in midtones, clean blacks/highlights)
                if (uDetailParams.y > 0.005) {
                    float gLum = luma(c);
                    float gMask = 0.25 + 0.95 * (4.0 * gLum * (1.0 - gLum));
                    float gVal = analogGrain(vUv, uSeed) * uDetailParams.y * gMask;
                    c = clamp(c + vec3(gVal), 0.0, 1.0);
                }

                gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
            }
        """

        // PILLAR 2: PRO OPTICAL & CINEMA EFFECTS COMPOSITE (37-Tap Specular Disc Bokeh + Pyramid Bloom)
        private const val FS_OPTICAL_COMPOSITE = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTexOrig;
            uniform sampler2D uTexAux;
            uniform sampler2D uTexMask;
            uniform int uOptMode;
            uniform float uIntensity;
            uniform float uHasMask;
            uniform vec2 uTexSize;
            uniform float uSeed;
            uniform vec4 uStyleParams;

            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

            float skinMaskOf(vec3 c) {
                // Precision YCbCr + Chromatic Skin Ellipse (rejects beige walls, blue shirts, grey beard & dark hair)
                float lum = luma(c);
                float cb = -0.168736 * c.r - 0.331264 * c.g + 0.500000 * c.b + 0.5;
                float cr =  0.500000 * c.r - 0.418688 * c.g - 0.081312 * c.b + 0.5;
                float cbM = smoothstep(0.28, 0.36, cb) * (1.0 - smoothstep(0.475, 0.525, cb));
                float crM = smoothstep(0.528, 0.558, cr) * (1.0 - smoothstep(0.675, 0.725, cr));
                float rDom = smoothstep(0.025, 0.095, c.r - c.g) * smoothstep(0.055, 0.15, c.r - c.b);
                float lumOk = smoothstep(0.10, 0.24, lum) * (1.0 - smoothstep(0.84, 0.96, lum));
                return clamp(cbM * crM * rDom * lumOk, 0.0, 1.0);
            }

            float analogGrain(vec2 uv, float seed) {
                vec2 p = uv * uTexSize * 0.48;
                float n1 = fract(sin(dot(p + seed * 19.3, vec2(127.1, 311.7))) * 43758.5453);
                float n2 = fract(sin(dot(p * 0.54 - seed * 11.1, vec2(269.5, 183.3))) * 43758.5453);
                return (n1 * 0.62 + n2 * 0.38) - 0.5;
            }

            float hash21(vec2 p) {
                p = fract(p * vec2(123.34, 456.21));
                p += dot(p, p + 45.32);
                return fract(p.x * p.y);
            }

            // 37-Tap Golden-Angle Optical Disc Bokeh with Specular Highlight Expansion (creamy f/1.4 bokeh orbs!)
            vec3 specularDiscBokeh(vec2 uv, float maxRadiusPx, float specPop) {
                vec2 invSize = 1.0 / uTexSize;
                vec3 acc = vec3(0.0);
                float wSum = 0.0;
                float goldenAngle = 2.39996323;
                for (int i = 0; i < 37; i++) {
                    float fi = float(i);
                    float r = sqrt((fi + 0.5) / 37.0) * maxRadiusPx;
                    float ang = fi * goldenAngle;
                    vec2 off = vec2(cos(ang), sin(ang)) * r * invSize;
                    vec3 s = clamp(texture2D(uTexOrig, clamp(uv + off, 0.0, 1.0)).rgb, 0.001, 1.0);
                    float specW = 1.0 + pow(luma(s), 4.0) * (2.2 + specPop * 4.5);
                    acc += pow(s, vec3(2.4)) * specW;
                    wSum += specW;
                }
                return pow(clamp(acc / max(wSum, 0.001), 0.0001, 1.0), vec3(1.0 / 2.4));
            }

            // Dedicated 48-Tap Mask-Aware f/1.4 Optical Disc Bokeh for Portrait Mode (ZERO shoulder halo bleed + creamy deep melt + glowing bokeh orbs!)
            vec3 portraitDiscBokeh(vec2 uv, float maxRadiusPx, float specPop, float useMask) {
                vec2 invSize = 1.0 / uTexSize;
                vec3 acc = vec3(0.0);
                float wSum = 0.0;
                float goldenAngle = 2.39996323;
                for (int i = 0; i < 48; i++) {
                    float fi = float(i);
                    float normR = sqrt((fi + 0.5) / 48.0);
                    float r = normR * maxRadiusPx;
                    float ang = fi * goldenAngle;
                    vec2 sUv = clamp(uv + vec2(cos(ang), sin(ang)) * r * invSize, 0.0, 1.0);
                    float bgWeight = 1.0;
                    float auxMix = 0.62;
                    if (useMask > 0.5) {
                        float sSubj = texture2D(uTexMask, sUv).a;
                        // Reject foreground subject pixels when blurring background -> eliminates dark hair / shirt halo bleed!
                        bgWeight = mix(1.0, 0.04, smoothstep(0.32, 0.70, sSubj));
                        // Use deep silky pyramid texture cleanly away from subject edge, sharp orig near edge
                        auxMix = (1.0 - smoothstep(0.18, 0.55, sSubj)) * 0.68;
                    }
                    vec3 sOrig = texture2D(uTexOrig, sUv).rgb;
                    vec3 sAux = texture2D(uTexAux, sUv).rgb;
                    vec3 s = clamp(mix(sOrig, sAux, auxMix), 0.001, 1.0);
                    float sLum = luma(s);
                    float specW = 1.0 + pow(sLum, 3.4) * (2.5 + specPop * 7.2);
                    float w = bgWeight * specW;
                    acc += pow(s, vec3(2.4)) * w;
                    wSum += w;
                }
                return pow(clamp(acc / max(wSum, 0.0001), 0.0001, 1.0), vec3(1.0 / 2.4));
            }

            void main() {
                vec2 invSize = 1.0 / max(uTexSize, vec2(1.0));
                vec3 orig = texture2D(uTexOrig, vUv).rgb;
                vec3 outC = orig;

                if (uOptMode == 1) {
                    // MASTER CINESTILL 800T / PRO-MIST HALATION (Edge-Wrapping Coral-Red Backscatter + Creamy Highlight Shoulder Roll-Off!)
                    vec3 halo = texture2D(uTexAux, vUv).rgb;
                    float origLum = luma(orig);
                    // Full dreamy glow wrapping into hair, shadows & high-contrast edges while preventing uniform white walls from blowing out flat
                    float edgeWrap = 1.0 - smoothstep(0.76, 0.98, origLum) * 0.50;
                    vec3 haloScaled = clamp(halo * (1.20 * uIntensity * edgeWrap), 0.0, 0.88);
                    vec3 screened = 1.0 - (1.0 - orig) * (1.0 - haloScaled);
                    // Cinestill ruby-coral dye backscatter into darker bordering edges (WARMTH: 0% neutral Pro-Mist <-> 100% Cinestill 800T red)
                    vec3 dyeTint = mix(vec3(0.08, 0.08, 0.09), vec3(0.24, 0.052, 0.014), uStyleParams.w);
                    float dyeMask = 1.0 - smoothstep(0.60, 0.94, origLum);
                    vec3 hFinal = screened + halo * dyeTint * uIntensity * (0.42 + 0.58 * dyeMask);
                    // Gentle filmic shoulder compression so bright highlights stay creamy & luminous
                    hFinal = hFinal / (vec3(1.0) + max(hFinal - vec3(0.88), vec3(0.0)) * 0.65);
                    outC = clamp(hFinal, 0.0, 1.0);
                } else if (uOptMode == 2) {
                    // MASTER PANAVISION ANAMORPHIC LENS FLARE (Crisp White-Hot Horizontal Core + Silky Blue<->Gold Wings + Zero White-Wall Fog!)
                    float th = clamp(0.96 - uStyleParams.y * 0.22, 0.72, 0.96);
                    float shortS = max(min(uTexSize.x, uTexSize.y), 1.0);
                    float coreSpan = shortS * (0.045 + uStyleParams.z * 0.16);
                    vec2 stepUv = vec2((coreSpan / 8.0) * invSize.x, 0.0);
                    vec3 coreAcc = vec3(0.0);
                    float coreW = 0.0;
                    for (int k = -8; k <= 8; k++) {
                        float fk = float(k);
                        vec3 sp = texture2D(uTexOrig, clamp(vUv + stepUv * fk, 0.0, 1.0)).rgb;
                        float br = smoothstep(th, min(0.995, th + 0.14), luma(sp));
                        float env = exp(-(fk * fk) / 18.0);
                        coreAcc += sp * (br * br * br) * env;
                        coreW += env;
                    }
                    vec3 wing = texture2D(uTexAux, vUv).rgb;
                    vec3 fTint = mix(vec3(0.20, 0.78, 1.48), vec3(1.45, 0.94, 0.26), uStyleParams.w);
                    vec3 coreTint = mix(fTint, vec3(1.15, 1.15, 1.18), 0.45);
                    vec3 needle = (coreAcc / max(coreW * 0.32, 0.0001)) * coreTint;
                    // Guard against tinting uniform flat white walls while letting intense streaks blaze cleanly across dark/midtone areas
                    float wingGuard = 1.0 - smoothstep(0.82, 0.99, luma(orig)) * 0.48;
                    vec3 totalFlare = (wing * (1.28 * wingGuard) + needle * 0.95) * uIntensity;
                    vec3 screened = 1.0 - (1.0 - orig) * (1.0 - clamp(totalFlare, 0.0, 0.92));
                    // Gentle filmic highlight shoulder roll-off
                    screened = screened / (vec3(1.0) + max(screened - vec3(0.90), vec3(0.0)) * 0.55);
                    outC = clamp(screened, 0.0, 1.0);
                } else if (uOptMode == 3) {
                    // MASTER DSLR f/1.4 PORTRAIT BOKEH (Mask-Aware Halo-Free Blur + Full RADIUS Aperture + SOFT Feather + GLOW Specular Orbs)
                    float blurFactor;
                    float apertureRadius;
                    if (uHasMask > 0.5) {
                        float subj = texture2D(uTexMask, vUv).a;
                        float edgeSoft = 0.14 + uStyleParams.z * 0.40;
                        blurFactor = smoothstep(0.72, max(0.08, 0.72 - edgeSoft), subj);
                        // RADIUS dial now controls true lens aperture f/4.0 -> f/1.2 in AI Portrait mode!
                        apertureRadius = min(uTexSize.x, uTexSize.y) * (0.018 + uStyleParams.y * 0.042) * uIntensity;
                    } else {
                        float focusR = 0.13 + uStyleParams.y * 0.26;
                        float feather = 0.16 + uStyleParams.z * 0.34;
                        float d = length((vUv - vec2(0.5, 0.44)) * vec2(1.0, 1.12));
                        blurFactor = smoothstep(focusR, focusR + feather, d);
                        apertureRadius = min(uTexSize.x, uTexSize.y) * (0.022 + uStyleParams.y * 0.032) * uIntensity;
                    }
                    if (blurFactor > 0.005) {
                        vec3 bokeh = portraitDiscBokeh(vUv, apertureRadius * (0.35 + 0.65 * blurFactor), uStyleParams.w, uHasMask);
                        // Subtle creamy background highlight lift from GLOW dial
                        float bHi = smoothstep(0.66, 0.96, luma(bokeh)) * uStyleParams.w * 0.14 * blurFactor;
                        bokeh = clamp(bokeh + vec3(bHi), 0.0, 1.0);
                        outC = mix(orig, bokeh, clamp(blurFactor * (0.45 + 0.55 * uIntensity), 0.0, 1.0));
                    } else {
                        outC = orig;
                    }
                } else if (uOptMode == 4) {
                    // MASTER OPTICAL TILT-SHIFT MINIATURE LENS (Multi-Pass Creamy Lens Melt + Aspect-True ANGLE + Crisp BAND & POS!)
                    float ang = (uStyleParams.w - 0.5) * 3.14159;
                    float shortS = max(min(uTexSize.x, uTexSize.y), 1.0);
                    vec2 aspect = uTexSize / shortS;
                    vec2 p = (vUv - vec2(0.5, clamp(uStyleParams.z, 0.12, 0.88))) * aspect;
                    float bandDist = abs(p.y * cos(ang) - p.x * sin(ang)) / max(aspect.y, 1.0);
                    float halfBand = 0.045 + uStyleParams.y * 0.16;
                    float feather = 0.12 + uStyleParams.y * 0.07;
                    float blurFactor = smoothstep(halfBand, halfBand + feather, bandDist);
                    vec3 blended = orig;
                    if (blurFactor > 0.005) {
                        float maxR = shortS * 0.042 * uIntensity * (0.35 + 0.65 * blurFactor);
                        // Combine creamy multi-pass half-res pyramid (uTexAux) with specular disc bokeh -> deep ring-free lens melt!
                        vec3 discB = portraitDiscBokeh(vUv, maxR, 0.65, 0.0);
                        vec3 deepPyr = texture2D(uTexAux, vUv).rgb;
                        vec3 creamyTilt = mix(discB, deepPyr, clamp(blurFactor * 0.45, 0.0, 0.45));
                        blended = mix(orig, creamyTilt, clamp(blurFactor * (0.45 + 0.55 * uIntensity), 0.0, 1.0));
                    }
                    // Iconic miniature toy-world vibrance & crisp micro-contrast pop
                    float lg = luma(blended);
                    vec3 vivid = mix(vec3(lg), blended, 1.0 + 0.24 * uIntensity);
                    outC = clamp((vivid - 0.5) * (1.0 + 0.08 * uIntensity) + 0.5, 0.0, 1.0);
                } else if (uOptMode == 5) {
                    // MASTER K9 OPTICAL CRYSTAL PRISM (Center-Safe 5-Band Spectral Dispersion + Angled Glass Facet Refraction + Rainbow Bevel Caustics!)
                    vec2 d = vUv - vec2(0.5, 0.46);
                    float rad = length(d * vec2(1.05, 1.0));
                    float edgeZone = smoothstep(0.16, 0.56, rad);
                    float axisAng = (uStyleParams.z - 0.5) * 3.14159;
                    vec2 axisVec = vec2(cos(axisAng), sin(axisAng));
                    vec2 perpVec = vec2(-axisVec.y, axisVec.x);

                    // 1. Center-safe 5-band wavelength dispersion (face stays razor-sharp while outer edges split optically!)
                    vec2 dispDir = mix(d, axisVec * (0.30 + rad * 0.72), 0.52) * ((0.006 + uStyleParams.y * 0.030) * uIntensity * (0.12 + edgeZone * 1.38));
                    float r = texture2D(uTexOrig, clamp(vUv + dispDir * 1.20, 0.0, 1.0)).r;
                    vec3 sY = texture2D(uTexOrig, clamp(vUv + dispDir * 0.58, 0.0, 1.0)).rgb;
                    float y = sY.r * 0.38 + sY.g * 0.62;
                    float g = orig.g;
                    vec3 sC = texture2D(uTexOrig, clamp(vUv - dispDir * 0.58, 0.0, 1.0)).rgb;
                    float c = sC.g * 0.52 + sC.b * 0.48;
                    float b = texture2D(uTexOrig, clamp(vUv - dispDir * 1.20, 0.0, 1.0)).b;
                    vec3 spec = vec3(r * 0.76 + y * 0.24, g * 0.68 + y * 0.16 + c * 0.16, b * 0.76 + c * 0.24);

                    // 2. Real angled K9 crystal glass facet internal reflection along outer bevel (rotates live with ANGLE dial!)
                    float facetPos = dot(d, perpVec);
                    float absFacet = abs(facetPos);
                    float facetMask = smoothstep(0.20, 0.44, absFacet) * (0.45 + 0.55 * edgeZone);
                    vec2 refUv = clamp(vUv - perpVec * (facetPos * 0.44) + axisVec * 0.055, 0.0, 1.0);
                    vec2 refSplit = axisVec * ((0.008 + uStyleParams.y * 0.018) * uIntensity);
                    vec3 refCol = vec3(
                        texture2D(uTexOrig, clamp(refUv + refSplit, 0.0, 1.0)).r,
                        texture2D(uTexOrig, refUv).g,
                        texture2D(uTexOrig, clamp(refUv - refSplit, 0.0, 1.0)).b
                    );
                    vec3 glassMix = mix(spec, 1.0 - (1.0 - spec) * (1.0 - refCol * 0.48), facetMask * (0.28 + uStyleParams.w * 0.46) * uIntensity);

                    // 3. Highlight-reactive spectral rainbow caustic strictly along crystal bevel (never crosses face or tints flat white walls!)
                    float bevelLine = exp(-pow((absFacet - 0.30) * 11.0, 2.0)) * smoothstep(0.18, 0.46, rad);
                    float ph = (absFacet - 0.22) * 28.0 + dot(d, axisVec) * 4.0;
                    vec3 causticRgb = clamp(vec3(0.5) + 0.5 * cos(ph + vec3(0.0, 2.094, 4.188)), 0.0, 1.0);
                    float brightDrive = 0.42 + 0.58 * luma(refCol);
                    float wallGuard = 1.0 - smoothstep(0.84, 0.99, luma(orig)) * 0.48;
                    vec3 causticLight = causticRgb * bevelLine * brightDrive * wallGuard * (0.26 + uStyleParams.w * 0.58) * uIntensity;
                    vec3 screened = 1.0 - (1.0 - glassMix) * (1.0 - clamp(causticLight, 0.0, 0.78));
                    outC = mix(orig, clamp(screened, 0.0, 1.0), clamp(uIntensity * 1.05, 0.0, 1.0));
                } else if (uOptMode == 6) {
                    // Cosine^4 Natural Optical Lens Vignette
                    vec2 d = (vUv - 0.5) * 1.42;
                    float cosT = 1.0 / sqrt(1.0 + dot(d, d));
                    float falloff = pow(cosT, 4.2);
                    outC = orig * mix(1.0, falloff, 0.85 * uIntensity);
                } else if (uOptMode == 7) {
                    // Real 35mm Silver-Halide Film Grain
                    float gLum = luma(orig);
                    float gMask = 0.28 + 0.95 * (4.0 * gLum * (1.0 - gLum));
                    float g = analogGrain(vUv, uSeed) * (0.20 * uIntensity) * gMask;
                    outC = clamp(orig + vec3(g), 0.0, 1.0);
                } else if (uOptMode == 8) {
                    // MASTER SUPER 8MM KODACHROME FILM (1:1 Static WYSIWYG Parity with Live Photo Preview!)
                    float pInt   = uIntensity;
                    float pGate  = uStyleParams.y;
                    float pDust  = uStyleParams.z;
                    float pExp   = uStyleParams.w;
                    vec3 halo = texture2D(uTexAux, vUv).rgb;
                    float l8 = luma(orig);
                    // Rich Kodachrome 40 palette (warm highlights, gentle shadow toe lift — never muddy/crushed!)
                    vec3 c = mix(vec3(l8), orig, 0.84);
                    c = clamp((c - 0.46) * 1.18 + 0.48, 0.0, 1.0);
                    float expGain = mix(0.86, 1.12, pExp);
                    c = clamp(c * vec3(1.07, 1.00, 0.84) * expGain + vec3(0.024, 0.015, -0.008), 0.0, 1.0);
                    c = 1.0 - (1.0 - c) * (1.0 - clamp(halo * 0.22, 0.0, 0.28));
                    // Warm corner film kiss (screen-blended)
                    float leak8 = exp(-length((vUv - vec2(0.95, 0.12)) * vec2(1.50, 1.05)) * 3.1) * 0.28;
                    c = 1.0 - (1.0 - c) * (1.0 - clamp(vec3(1.0, 0.48, 0.14) * leak8, 0.0, 0.55));
                    // Optical 8mm projector lens vignette
                    vec2 vd8 = (vUv - 0.5) * 1.38;
                    c *= clamp(1.0 - dot(vd8, vd8) * 0.48, 0.42, 1.0);
                    // Fine silver-halide emulsion grain + microscopic irregular dust motes + 2 delicate hairline scratches
                    float gMask = 0.35 + 0.85 * (4.0 * l8 * (1.0 - l8));
                    float gr = (hash21(floor(vUv * vec2(280.0, 380.0)) + vec2(11.3, 7.1)) - 0.5) * (0.065 + pDust * 0.11) * gMask;
                    vec2 dGrid = vUv * vec2(44.0, 62.0);
                    vec2 dCell = floor(dGrid);
                    vec2 dF = fract(dGrid);
                    float dR1 = hash21(dCell + vec2(3.7, 9.1));
                    float dR2 = hash21(dCell + vec2(19.4, 5.3));
                    vec2 dPos = vec2(0.24 + dR1 * 0.52, 0.24 + dR2 * 0.52);
                    float dRad = 0.028 + dR2 * 0.042;
                    float dustLight = step(0.982 - pDust * 0.030, dR1) * smoothstep(dRad, dRad * 0.2, length(dF - dPos)) * (0.35 + pDust * 0.55);
                    float dustDark  = step(0.986 - pDust * 0.022, dR2) * smoothstep(dRad * 0.85, dRad * 0.15, length(dF - dPos)) * (0.28 + pDust * 0.40);
                    float scr1 = (1.0 - smoothstep(0.0, 0.0018, abs(vUv.x - 0.29))) * smoothstep(0.12, 0.45, hash21(vec2(floor(vUv.y * 14.0), 4.2))) * pDust * 0.26;
                    float scr2 = (1.0 - smoothstep(0.0, 0.0014, abs(vUv.x - 0.74))) * smoothstep(0.28, 0.62, hash21(vec2(floor(vUv.y * 11.0), 8.9))) * pDust * 0.18;
                    c = clamp(c + vec3(gr) + vec3(0.98, 0.94, 0.84) * (dustLight * 0.55 + scr1) - vec3(dustDark * 0.35 + scr2 * 0.55), 0.0, 1.0);
                    // Iconic Super-8 Left Film Rail + Tall Rounded Cream Sprockets + Rounded Gate Corners (honors GATE p1)
                    float gateOn = smoothstep(0.04, 0.22, pGate);
                    float railW = 0.056 * (0.68 + pGate * 0.42);
                    if (gateOn > 0.01) {
                        if (vUv.x < railW) {
                            vec3 railCol = vec3(0.022, 0.022, 0.028);
                            float spY = fract(vUv.y * 5.5 + 0.22);
                            vec2 spD = abs(vec2((vUv.x - railW * 0.50) / max(railW * 0.29, 0.001), (spY - 0.5) / 0.20)) - vec2(0.70, 0.72);
                            float hole = 1.0 - smoothstep(0.0, 0.16, length(max(spD, 0.0)) - 0.18);
                            vec3 stripCol = mix(railCol, vec3(0.95, 0.92, 0.84), hole * 0.92);
                            c = mix(c, stripCol, gateOn);
                        } else if (vUv.x > 1.0 - railW * 0.26) {
                            c = mix(c, vec3(0.022, 0.022, 0.028), gateOn);
                        } else {
                            float innerX = (vUv.x - railW) / max(1.0 - railW * 1.26, 0.5);
                            vec2 q = abs(vec2(innerX, vUv.y) - 0.5) - vec2(0.455, 0.462);
                            float gMask8 = 1.0 - smoothstep(0.0, 0.012, length(max(q, 0.0)) - 0.036);
                            c = mix(c, c * gMask8, gateOn);
                        }
                    }
                    outC = mix(orig, clamp(c, 0.0, 1.0), pInt);
                } else if (uOptMode == 9) {
                    // 16mm Documentary Film
                    float l = luma(orig);
                    vec3 c = mix(vec3(l), orig, 1.0 - 0.14 * uIntensity);
                    c = clamp((c - 0.48) * (1.0 + 0.18 * uIntensity) + 0.50, 0.0, 1.0);
                    c = clamp(c + vec3(0.015, 0.010, -0.010) * uIntensity, 0.0, 1.0);
                    float gMask = 0.25 + 0.95 * (4.0 * l * (1.0 - l));
                    c = clamp(c + vec3(analogGrain(vUv, uSeed) * 0.14 * uIntensity * gMask), 0.0, 1.0);
                    vec2 d = (vUv - 0.5) * 1.3;
                    float v = pow(1.0 / sqrt(1.0 + dot(d, d)), 3.2);
                    outC = c * mix(1.0, v, 0.55 * uIntensity);
                } else if (uOptMode == 10) {
                    // MASTER 1990s ANALOG VHS CAMCORDER (1:1 Static WYSIWYG Parity with Live Photo Preview!)
                    float pInt   = uIntensity;
                    float pBleed = uStyleParams.y;
                    float pTrack = uStyleParams.z;
                    float pSoft  = uStyleParams.w;
                    float bleedAmt = (0.004 + pBleed * 0.017) * pInt;
                    float trackOn = smoothstep(0.03, 0.15, pTrack);
                    float trackBand1 = exp(-pow((vUv.y - 0.78) / 0.024, 2.0)) * (0.24 + pTrack * 0.76) * trackOn;
                    float trackBand2 = exp(-pow((vUv.y - 0.962) / 0.016, 2.0)) * (0.34 + pTrack * 0.66) * trackOn;
                    float lineRow = floor(vUv.y * 220.0);
                    float rowRand = hash21(vec2(lineRow, 17.3));
                    float tearWave = (rowRand - 0.5) * (0.002 + (trackBand1 + trackBand2) * 0.024) * pInt;
                    vec2 u = clamp(vUv + vec2(tearWave, 0.0), 0.0, 1.0);
                    float rShift = texture2D(uTexOrig, clamp(u + vec2(-bleedAmt, 0.0), 0.0, 1.0)).r;
                    float gBase  = texture2D(uTexOrig, u).g;
                    float bShift = texture2D(uTexOrig, clamp(u + vec2( bleedAmt, 0.0), 0.0, 1.0)).b;
                    vec3 chromaRgb = vec3(rShift, gBase, bShift);
                    // Magnetic tape horizontal softness (honors SOFT p3 without washing into flat gray)
                    float softSpan = max(bleedAmt * 0.62, 0.0035 * pSoft);
                    vec3 softTap = (texture2D(uTexOrig, clamp(u - vec2(softSpan, 0.0), 0.0, 1.0)).rgb +
                                    texture2D(uTexOrig, clamp(u + vec2(softSpan, 0.0), 0.0, 1.0)).rgb) * 0.5;
                    vec3 vhs = mix(chromaRgb, mix(chromaRgb, softTap, 0.58) * vec3(1.03, 0.99, 1.04) + vec3(0.022, 0.018, 0.028), pSoft * 0.68);
                    // Crisp 240-line VHS scanlines + white horizontal static dashes inside tracking bands
                    float scan = 1.0 - 0.13 * (0.5 + 0.5 * sin(vUv.y * 620.0));
                    float snowDash = step(0.74 - pTrack * 0.24, hash21(floor(vec2(vUv.x * 48.0, vUv.y * 220.0)) + vec2(13.7, 5.1)));
                    float snowStr = (trackBand1 * (0.32 + snowDash * 0.68) + trackBand2 * (0.38 + snowDash * 0.80)) * 0.56;
                    float tapeNoise = (hash21(floor(vUv * vec2(300.0, 240.0)) + vec2(9.1, 21.7)) - 0.5) * 0.065;
                    vec3 vhsOut = clamp(vhs * scan + vec3(snowStr + tapeNoise), 0.0, 1.0);
                    outC = mix(orig, vhsOut, pInt);
                } else if (uOptMode == 11) {
                    // MASTER RETRO TRINITRON CRT TV (1:1 Parity: Barrel Curvature + 960-Line Scanlines + RGB Aperture Grille + Glass Sheen!)
                    float pInt   = uIntensity;
                    float pScan  = uStyleParams.y;
                    float pCurve = uStyleParams.z;
                    float pGlow  = uStyleParams.w;
                    vec2 dc = vUv - 0.5;
                    float curveAmt = (0.04 + pCurve * 0.34) * pInt;
                    vec2 curved = vUv + dc * dot(dc, dc) * curveAmt;
                    if (curved.x < 0.010 || curved.x > 0.990 || curved.y < 0.010 || curved.y > 0.990) {
                        outC = mix(orig, vec3(0.016, 0.020, 0.028), pInt);
                    } else {
                        float conv = dot(dc, dc) * 0.007 * pInt;
                        vec2 rDir = normalize(dc + vec2(1e-4, 0.0)) * conv;
                        float rC = texture2D(uTexOrig, clamp(curved + rDir, 0.0, 1.0)).r;
                        float gC = texture2D(uTexOrig, curved).g;
                        float bC = texture2D(uTexOrig, clamp(curved - rDir, 0.0, 1.0)).b;
                        vec3 c = vec3(rC, gC, bC);
                        float scanDepth = (0.12 + pScan * 0.44) * pInt;
                        float scan = 1.0 - scanDepth * (0.5 + 0.5 * sin(curved.y * 960.0));
                        float triadX = curved.x * 1020.0;
                        vec3 triad = vec3(
                            0.74 + 0.42 * (0.5 + 0.5 * sin(triadX)),
                            0.74 + 0.42 * (0.5 + 0.5 * sin(triadX + 2.0944)),
                            0.74 + 0.42 * (0.5 + 0.5 * sin(triadX + 4.1888))
                        );
                        vec3 phosphorMask = mix(vec3(1.0), triad, (0.26 + pGlow * 0.54) * pInt);
                        float vig = clamp(1.06 - dot(dc, dc) * 1.85, 0.24, 1.0);
                        vec3 glowBoost = c * vec3(1.02, 1.0 + pGlow * 0.12 * pInt, 1.04) * (1.08 + pGlow * 0.24 * pInt);
                        // Subtle curved glass dome reflection on upper-left CRT glass
                        float glassRefl = exp(-length((curved - vec2(0.26, 0.20)) * vec2(1.6, 2.2)) * 3.4) * 0.055 * pInt;
                        vec3 tube = glowBoost * phosphorMask * scan * mix(1.0, vig, 0.82 * pInt) + vec3(glassRefl);
                        vec2 q = abs(curved - 0.5) - vec2(0.455, 0.455);
                        float bezel = 1.0 - smoothstep(0.0, 0.036, length(max(q, 0.0)) - 0.022) * pInt;
                        outC = mix(orig, clamp(tube * bezel, 0.0, 1.0), pInt);
                    }
                } else if (uOptMode == 12) {
                    // MASTER 100MM f/2.8 MACRO LENS OPTICS
                    // Matching optical close-up magnification + circular aspect-locked sweet-spot + multi-pass creamy DOF melt + tactile macro clarity!
                    float mZoom = 1.14 + uIntensity * 0.18;
                    vec2 mUv = clamp((vUv - 0.5) / mZoom + 0.5, 0.0, 1.0);
                    vec3 mOrig = texture2D(uTexOrig, mUv).rgb;

                    float shortS = max(min(uTexSize.x, uTexSize.y), 1.0);
                    float resScale = clamp(shortS / 860.0, 0.85, 2.75);
                    vec2 aspect = uTexSize / shortS;
                    float d = length((vUv - vec2(0.5, 0.5)) * aspect);
                    float coreR = 0.12 + uStyleParams.y * 0.24;
                    float falloff = 0.12 + uStyleParams.z * 0.22;
                    float blurFactor = smoothstep(coreR, coreR + falloff, d);

                    // Resolution-scaled 2-ring micro-clarity inside sharp macro focus core (tactile hair/iris/texture pop!)
                    vec2 inv = 1.0 / uTexSize;
                    vec2 s1 = inv * (1.6 * resScale);
                    vec2 s2 = inv * (3.8 * resScale);
                    vec3 bFine = (texture2D(uTexOrig, clamp(mUv + vec2(s1.x, 0.0), 0.0, 1.0)).rgb +
                                  texture2D(uTexOrig, clamp(mUv - vec2(s1.x, 0.0), 0.0, 1.0)).rgb +
                                  texture2D(uTexOrig, clamp(mUv + vec2(0.0, s1.y), 0.0, 1.0)).rgb +
                                  texture2D(uTexOrig, clamp(mUv - vec2(0.0, s1.y), 0.0, 1.0)).rgb) * 0.25;
                    vec3 bMed  = (texture2D(uTexOrig, clamp(mUv + vec2( s2.x,  s2.y), 0.0, 1.0)).rgb +
                                  texture2D(uTexOrig, clamp(mUv + vec2(-s2.x,  s2.y), 0.0, 1.0)).rgb +
                                  texture2D(uTexOrig, clamp(mUv + vec2( s2.x, -s2.y), 0.0, 1.0)).rgb +
                                  texture2D(uTexOrig, clamp(mUv + vec2(-s2.x, -s2.y), 0.0, 1.0)).rgb) * 0.25;
                    float clarityAmt = (0.28 + uStyleParams.w * 0.92) * uIntensity * (1.0 - blurFactor);
                    vec3 crispCore = clamp(mOrig + (mOrig - bFine) * (clarityAmt * 0.85) + (mOrig - bMed) * (clarityAmt * 0.35), 0.0, 1.0);

                    vec3 macroCol = crispCore;
                    if (blurFactor > 0.005) {
                        float maxR = shortS * 0.044 * uIntensity * (0.35 + 0.65 * blurFactor);
                        vec3 discB = portraitDiscBokeh(mUv, maxR, 0.72, 0.0);
                        vec3 deepPyr = texture2D(uTexAux, mUv).rgb;
                        vec3 creamyMacro = mix(discB, deepPyr, clamp(blurFactor * 0.44, 0.0, 0.44));
                        macroCol = mix(crispCore, creamyMacro, clamp(blurFactor * (0.48 + 0.52 * uIntensity), 0.0, 1.0));
                    }
                    // Subtle optical barrel vignette draws focus cleanly into the macro sweet-spot
                    float mVig = 1.0 - smoothstep(0.42, 0.92, d) * 0.16 * uIntensity;
                    outC = clamp(macroCol * mVig, 0.0, 1.0);
                } else if (uOptMode == 13) {
                    // MASTER 35MM ANALOG FILM LIGHT LEAK & INSTANT BORDER (1:1 Static WYSIWYG Parity with Live Preview!)
                    float pInt   = uIntensity;
                    float pLeak  = uStyleParams.y;
                    float pWarm  = uStyleParams.z;
                    float pFrame = uStyleParams.w;
                    // Subtle warm analog emulsion base
                    vec3 c = mix(orig, clamp(orig * vec3(1.03, 1.00, 0.94) + vec3(0.015, 0.008, 0.002), 0.0, 1.0), 0.35 * pInt);
                    // Multi-layered organic 35mm light-seal leak ribbons (hot core + wide fiery/rose plume)
                    float w1 = 0.08 + pLeak * 0.22;
                    float coreL  = exp(-pow((vUv.x - 0.03) / (w1 * 0.65), 2.0)) * exp(-pow((vUv.y - 0.42) / 0.52, 2.0));
                    float plumeL = exp(-pow((vUv.x - 0.06) / (w1 * 1.45), 2.0)) * exp(-pow((vUv.y - 0.46) / 0.68, 2.0));
                    float plumeR = exp(-length((vUv - vec2(0.96, 0.74)) * vec2(1.45, 0.95)) * (3.2 - pLeak * 1.35));
                    vec3 coreCol  = mix(vec3(1.0, 0.84, 0.36), vec3(1.0, 0.66, 0.78), pWarm);
                    vec3 plumeCol = mix(vec3(1.0, 0.36, 0.06), vec3(0.96, 0.14, 0.44), pWarm);
                    float leakGain = (0.42 + pLeak * 0.78) * pInt;
                    vec3 leakRgb = (coreCol * coreL * 0.68 + plumeCol * (plumeL * 0.62 + plumeR * 0.48)) * leakGain;
                    c = 1.0 - (1.0 - c) * (1.0 - clamp(leakRgb, 0.0, 0.92));
                    // Classic Instant-Print Cream Matte Frame with authentic slightly wider bottom chin (honors FRAME p3)
                    if (pFrame > 0.06) {
                        float fOn = smoothstep(0.06, 0.18, pFrame) * pInt;
                        float bw = 0.016 + pFrame * 0.026;
                        float botW = bw * 1.85;
                        float inB = max(max(smoothstep(bw + 0.002, bw - 0.002, vUv.x), smoothstep(1.0 - bw - 0.002, 1.0 - bw + 0.002, vUv.x)),
                                        max(smoothstep(bw + 0.002, bw - 0.002, vUv.y), smoothstep(1.0 - botW - 0.002, 1.0 - botW + 0.002, vUv.y)));
                        float hair = smoothstep(0.003, 0.0, abs(vUv.x - bw)) + smoothstep(0.003, 0.0, abs(vUv.x - (1.0 - bw))) +
                                     smoothstep(0.003, 0.0, abs(vUv.y - bw)) + smoothstep(0.003, 0.0, abs(vUv.y - (1.0 - botW)));
                        vec3 paper = vec3(0.965, 0.952, 0.918) + (hash21(floor(vUv * 420.0)) - 0.5) * 0.018;
                        c *= (1.0 - clamp(hair, 0.0, 1.0) * 0.18 * fOn);
                        c = mix(c, paper, inB * fOn);
                    }
                    outC = clamp(c, 0.0, 1.0);
                } else if (uOptMode == 14) {
                    // BEAUTY 1: STUDIO SKIN SOFT (Frequency-Separation Smooth + Neutral Even Tone + Translucent Soft Light + Eye/Lash Crisp)
                    float pSmooth = uStyleParams.x;
                    float pTone   = uStyleParams.y;
                    float pSoft   = uStyleParams.z;
                    float pCrisp  = uStyleParams.w;
                    vec3 smoothC = texture2D(uTexAux, vUv).rgb;
                    float sm = skinMaskOf(orig);
                    vec3 highFreq = orig - smoothC;
                    // Retain subtle natural skin micro-pores so high smoothing stays editorial, never plastic/waxy
                    vec3 microPore = clamp(highFreq, vec3(-0.016), vec3(0.016));
                    vec3 c = mix(orig, clamp(smoothC + microPore * 0.24, 0.0, 1.0), sm * pSmooth * 0.86);
                    // EVEN TONE: calm excess reddish blotches + gently harmonize uneven skin luma without pink cast
                    if (pTone > 0.005) {
                        float redEx = max(0.0, (c.r - c.g) - 0.140);
                        c.r = max(0.0, c.r - redEx * pTone * 0.28 * sm);
                        float cLum = luma(c);
                        float evenL = mix(cLum, luma(smoothC), pTone * 0.30 * sm);
                        c *= evenL / max(cLum, 0.001);
                        float skinMid = 4.0 * cLum * (1.0 - cLum);
                        c += vec3(0.030, 0.028, 0.023) * skinMid * pTone * sm;
                    }
                    // SOFT LIGHT: photographic screen-weighted silk diffusion on skin only (preserves deep blacks)
                    if (pSoft > 0.005) {
                        float cLum2 = luma(c);
                        vec3 silk = (1.0 - c) * c * vec3(0.18, 0.17, 0.15) * pSoft * sm;
                        float hiSheen = smoothstep(0.45, 0.85, cLum2) * 0.050 * pSoft * sm;
                        c += silk + vec3(1.0, 0.98, 0.95) * hiSheen;
                    }
                    // EYE CRISP: razor unsharp mask strictly on non-skin portrait details (eyes, lashes, brows, beard)
                    if (pCrisp > 0.005) {
                        vec3 fineD = clamp(highFreq, vec3(-0.14), vec3(0.14));
                        float nonSkin = 1.0 - sm * 0.90;
                        vec2 ed = (vUv - vec2(0.50, 0.39)) * vec2(1.7, 2.6);
                        float eyeZone = exp(-dot(ed, ed) * 1.2);
                        float eyePop = smoothstep(0.16, 0.56, luma(orig)) * (1.0 - sm) * eyeZone * pCrisp * 0.055;
                        c += fineD * nonSkin * pCrisp * 0.68 + vec3(eyePop);
                    }
                    outC = clamp(c, 0.0, 1.0);
                } else if (uOptMode == 15) {
                    // BEAUTY 2: STUDIO SOFTBOX FACE LIGHT (Photographic Exposure Key + 6500K-3800K Warmth + Clean Shadow Fill + Eye Catch)
                    float pBright  = uStyleParams.x;
                    float pWarm    = uStyleParams.y;
                    float pFill    = uStyleParams.z;
                    float pSparkle = uStyleParams.w;
                    float sm = skinMaskOf(orig);
                    float lum = luma(orig);
                    vec2 fd = (vUv - vec2(0.50, 0.43)) * vec2(1.25, 1.05);
                    float softbox = exp(-dot(fd, fd) * 2.15);
                    float faceWeight = softbox * (0.48 + 0.52 * sm);
                    // Photographic exposure lift with smooth filmic highlight shoulder (zero milky blacks!)
                    float evGain = 1.0 + pBright * 0.34 * faceWeight;
                    vec3 lit = orig * evGain;
                    lit = lit / (1.0 + max(lit - vec3(0.82), vec3(0.0)) * 0.65);
                    // True Studio Key Color Temperature (6500K daylight <-> 5200K neutral <-> 3800K golden softbox)
                    vec3 coolKey = vec3(0.92, 0.98, 1.08);
                    vec3 neutKey = vec3(1.01, 1.00, 0.98);
                    vec3 warmKey = vec3(1.10, 1.00, 0.86);
                    vec3 keyTint = (pWarm < 0.5)
                        ? mix(coolKey, neutKey, pWarm * 2.0)
                        : mix(neutKey, warmKey, (pWarm - 0.5) * 2.0);
                    float tempAmt = softbox * (0.30 + 0.70 * pBright) * 0.78;
                    lit *= mix(vec3(1.0), keyTint, tempAmt);
                    // Mid-shadow fill that lifts under-eye/chin shadows while keeping pupils & true blacks rich
                    if (pFill > 0.005) {
                        float fillMask = smoothstep(0.04, 0.15, lum) * (1.0 - smoothstep(0.20, 0.58, lum)) * softbox;
                        lit *= (1.0 + fillMask * pFill * 0.48);
                    }
                    // Crisp eye catchlight sparkle + micro-contrast in upper-center eye band
                    if (pSparkle > 0.005) {
                        vec2 bs = invSize * max(min(uTexSize.x, uTexSize.y) / 540.0, 1.0);
                        vec3 a4 = (texture2D(uTexOrig, clamp(vUv + vec2(-bs.x, 0.0), 0.0, 1.0)).rgb +
                                   texture2D(uTexOrig, clamp(vUv + vec2( bs.x, 0.0), 0.0, 1.0)).rgb +
                                   texture2D(uTexOrig, clamp(vUv + vec2(0.0, -bs.y), 0.0, 1.0)).rgb +
                                   texture2D(uTexOrig, clamp(vUv + vec2(0.0,  bs.y), 0.0, 1.0)).rgb) * 0.25;
                        vec2 ed = (vUv - vec2(0.50, 0.39)) * vec2(1.75, 2.75);
                        float eyeZone = exp(-dot(ed, ed) * 1.25);
                        float catchSpk = smoothstep(0.66, 0.94, lum) * (1.0 - sm * 0.52) * softbox * pSparkle * 0.28;
                        vec3 eyeMicro = clamp(orig - a4, vec3(-0.10), vec3(0.10)) * (1.0 - sm * 0.85) * eyeZone * pSparkle * 0.60;
                        lit += vec3(catchSpk) + eyeMicro;
                    }
                    outC = clamp(lit, 0.0, 1.0);
                } else if (uOptMode == 16) {
                    // BEAUTY 3: EDITORIAL MAKEUP (Lip-Zone Isolated Rose-to-Berry + Twin Cheekbone Blush + Upper-Face Eye Define)
                    float pLip   = uStyleParams.x;
                    float pShade = uStyleParams.y;
                    float pBlush = uStyleParams.z;
                    float pEyes  = uStyleParams.w;
                    vec3 smoothC = texture2D(uTexAux, vUv).rgb;
                    float sm = skinMaskOf(orig);
                    float lum = luma(orig);
                    vec3 highFreq = orig - smoothC;
                    // Subtle satin skin prep proportional to active makeup
                    float prepAmt = max(pLip, pBlush) * 0.34;
                    vec3 c = mix(orig, clamp(smoothC + clamp(highFreq, vec3(-0.015), vec3(0.015)) * 0.26, 0.0, 1.0), sm * prepAmt);
                    // 1. LIP TINT: strict mouth-zone spatial prior + rose/mucosa chroma signature (zero nose/ear/shirt bleed!)
                    if (pLip > 0.005) {
                        vec2 ld = (vUv - vec2(0.50, 0.56)) * vec2(2.6, 2.2);
                        float lipZone = exp(-dot(ld, ld) * 1.35);
                        float crLip = 0.500000 * orig.r - 0.418688 * orig.g - 0.081312 * orig.b + 0.5;
                        float lipChroma = smoothstep(0.545, 0.585, crLip) *
                                          smoothstep(0.075, 0.20, orig.r - orig.g) *
                                          smoothstep(0.055, 0.18, orig.r - orig.b) *
                                          smoothstep(0.12, 0.28, lum) * (1.0 - smoothstep(0.60, 0.78, lum));
                        float lipMask = clamp(lipChroma * lipZone, 0.0, 1.0);
                        vec3 roseCol  = vec3(0.92, 0.38, 0.46);
                        vec3 midCol   = vec3(0.82, 0.22, 0.36);
                        vec3 berryCol = vec3(0.58, 0.10, 0.28);
                        vec3 lipHue = (pShade < 0.5)
                            ? mix(roseCol, midCol, pShade * 2.0)
                            : mix(midCol, berryCol, (pShade - 0.5) * 2.0);
                        float lipGloss = smoothstep(0.52, 0.84, lum) * 0.11;
                        vec3 tintedLip = clamp(lipHue * (0.36 + 0.86 * lum) + vec3(lipGloss), 0.0, 1.0);
                        c = mix(c, tintedLip, lipMask * pLip * 0.72);
                    }
                    // 2. TWIN CHEEKBONE SOFT BLUSH (flanks left & right cheekbones with clean nose-bridge cutout!)
                    if (pBlush > 0.005) {
                        vec2 lChk = (vUv - vec2(0.36, 0.47)) * vec2(4.2, 4.6);
                        vec2 rChk = (vUv - vec2(0.64, 0.47)) * vec2(4.2, 4.6);
                        float twinCheeks = max(exp(-dot(lChk, lChk) * 1.45), exp(-dot(rChk, rChk) * 1.45));
                        float noseCut = smoothstep(0.04, 0.11, abs(vUv.x - 0.50));
                        float blushMask = twinCheeks * noseCut * sm;
                        vec3 blushTint = mix(vec3(1.06, 0.90, 0.92), vec3(1.04, 0.86, 0.92), pShade);
                        vec3 blushed = clamp(c * blushTint + vec3(0.048, 0.004, 0.016) * (1.0 - c), 0.0, 1.0);
                        c = mix(c, blushed, blushMask * pBlush * 0.78);
                    }
                    // 3. UPPER-FACE EYE & BROW DEFINITION (scoped strictly to eye band, never darkens beard/shirt!)
                    if (pEyes > 0.005) {
                        vec2 ed = (vUv - vec2(0.50, 0.37)) * vec2(1.75, 3.1);
                        float eyeZone = exp(-dot(ed, ed) * 1.20);
                        float lashDark = (1.0 - sm) * (1.0 - smoothstep(0.08, 0.40, lum)) * eyeZone;
                        c *= (1.0 - lashDark * pEyes * 0.28);
                        vec3 eyeFine = clamp(highFreq, vec3(-0.12), vec3(0.12));
                        c += eyeFine * (1.0 - sm * 0.85) * eyeZone * pEyes * 0.76;
                    }
                    outC = clamp(c, 0.0, 1.0);
                } else if (uOptMode == 17) {
                    // BEAUTY 4: EDITORIAL RADIANCE (Translucent Skin Glow + Skin-Only Sculpt + Cheek Highlighter + True Matte<->Dewy)
                    float pGlow    = uStyleParams.x;
                    float pContour = uStyleParams.y;
                    float pCheek   = uStyleParams.z;
                    float pDewy    = uStyleParams.w;
                    vec3 smoothC = texture2D(uTexAux, vUv).rgb;
                    float sm = skinMaskOf(orig);
                    float lum = luma(orig);
                    vec3 highFreq = orig - smoothC;
                    // Luminous skin prep with micro-pore retention
                    vec3 c = mix(orig, clamp(smoothC + clamp(highFreq, vec3(-0.016), vec3(0.016)) * 0.24, 0.0, 1.0), sm * (0.14 + pGlow * 0.38));
                    // 1. TRUE MATTE <-> DEWY FINISH (low = velvety oil-control matte; high = glass-skin specular sheen!)
                    float matteAmt = clamp((0.42 - pDewy) / 0.42, 0.0, 1.0);
                    float dewyAmt  = clamp((pDewy - 0.38) / 0.62, 0.0, 1.0);
                    if (matteAmt > 0.005) {
                        float oilGlare = smoothstep(0.60, 0.88, lum) * sm;
                        c = mix(c, smoothC * 0.93, oilGlare * matteAmt * 0.62);
                    }
                    if (dewyAmt > 0.005) {
                        float glassSpec = smoothstep(0.46, 0.86, lum) * sm;
                        vec3 dewySheen = vec3(1.0, 0.97, 0.93) * glassSpec * dewyAmt * (0.14 + pGlow * 0.14);
                        c = 1.0 - (1.0 - c) * (1.0 - clamp(dewySheen, 0.0, 0.55));
                    }
                    // 2. TRANSLUCENT SKIN GLOW (warm champagne editorial bloom from within skin highlights)
                    if (pGlow > 0.005) {
                        float sLum = luma(smoothC);
                        vec3 bloomCol = smoothC * vec3(1.04, 0.98, 0.90) * smoothstep(0.32, 0.82, sLum) * sm * pGlow * 0.24;
                        c = 1.0 - (1.0 - c) * (1.0 - clamp(bloomCol, 0.0, 0.45));
                    }
                    // 3. TWIN UPPER-CHEEKBONE & NOSE-BRIDGE CHAMPAGNE HIGHLIGHTER (strictly on skin!)
                    if (pCheek > 0.005) {
                        vec2 lHi = (vUv - vec2(0.37, 0.44)) * vec2(4.4, 5.2);
                        vec2 rHi = (vUv - vec2(0.63, 0.44)) * vec2(4.4, 5.2);
                        vec2 nHi = (vUv - vec2(0.50, 0.44)) * vec2(11.0, 3.6);
                        float hiZone = max(max(exp(-dot(lHi, lHi) * 1.5), exp(-dot(rHi, rHi) * 1.5)), exp(-dot(nHi, nHi) * 1.6) * 0.72);
                        float hiMask = hiZone * sm * smoothstep(0.30, 0.84, lum);
                        vec3 champ = vec3(1.0, 0.94, 0.84) * hiMask * pCheek * 0.24;
                        c = 1.0 - (1.0 - c) * (1.0 - clamp(champ, 0.0, 0.45));
                    }
                    // 4. SKIN-ONLY FACIAL SCULPT CONTOUR (warm bronzer perimeter, NEVER darkens background/shirt!)
                    if (pContour > 0.005) {
                        float jawRim = smoothstep(0.18, 0.46, length((vUv - vec2(0.50, 0.45)) * vec2(1.25, 0.95))) * sm;
                        vec3 bronzer = mix(vec3(1.0), vec3(0.86, 0.80, 0.74), jawRim * pContour * 0.72);
                        c *= bronzer;
                    }
                    outC = clamp(c, 0.0, 1.0);
                } else if (uOptMode == 18) {
                    // MASTER CINEMA ACTION-PAN & DIRECTIONAL SHUTTER-DRAG (Subject-Protected + 4-Pass Silky Speed Streaks + Specular Trails!)
                    float ang = (uStyleParams.z - 0.5) * 3.14159;
                    vec2 dirPx = vec2(cos(ang), sin(ang));
                    float shortS = max(min(uTexSize.x, uTexSize.y), 1.0);
                    float sweepPx = shortS * (0.016 + uStyleParams.y * 0.056) * (0.38 + uIntensity * 0.85);
                    vec2 stepUv = (dirPx * (sweepPx / 8.0)) * invSize;
                    float sigmaDen = 16.0 + uStyleParams.w * 32.0;

                    vec3 acc = vec3(0.0);
                    float wSum = 0.0;
                    float maxNearFg = 0.0;
                    for (int k = -8; k <= 8; k++) {
                        float fk = float(k);
                        vec2 sUv = clamp(vUv + stepUv * fk, 0.0, 1.0);
                        vec3 sCol = texture2D(uTexOrig, sUv).rgb;
                        float env = exp(-(fk * fk) / sigmaDen);
                        float hiBoost = 1.0 + pow(luma(sCol), 3.0) * 1.45;
                        float fgReject = 1.0;
                        if (uHasMask > 0.5) {
                            float sSubj = texture2D(uTexMask, sUv).a;
                            maxNearFg = max(maxNearFg, sSubj);
                            fgReject = 1.0 - smoothstep(0.32, 0.72, sSubj) * 0.94;
                        }
                        float wt = env * hiBoost * fgReject;
                        acc += sCol * wt;
                        wSum += wt;
                    }
                    vec3 fineStreak = acc / max(wSum, 0.0001);
                    vec3 pyrStreak = texture2D(uTexAux, vUv).rgb;
                    // Suppress long-pyramid bleed right beside subject silhouette; unleash full 4-pass silky streaks across open background!
                    float bgClean = (uHasMask > 0.5) ? (1.0 - smoothstep(0.22, 0.72, maxNearFg) * 0.82) : 1.0;
                    float pyrMix = clamp((0.30 + uStyleParams.w * 0.54) * bgClean, 0.0, 0.84);
                    vec3 cinemaStreak = mix(fineStreak, pyrStreak, pyrMix);

                    if (uHasMask > 0.5) {
                        // Softly feathered MediaPipe subject lock: face, eyes & shoulders stay tack-sharp while background rushes in motion!
                        vec2 mOff = invSize * 2.2;
                        float mC = texture2D(uTexMask, vUv).a;
                        float mAvg = mC * 0.52 + (
                            texture2D(uTexMask, clamp(vUv + vec2(mOff.x, 0.0), 0.0, 1.0)).a +
                            texture2D(uTexMask, clamp(vUv - vec2(mOff.x, 0.0), 0.0, 1.0)).a +
                            texture2D(uTexMask, clamp(vUv + vec2(0.0, mOff.y), 0.0, 1.0)).a +
                            texture2D(uTexMask, clamp(vUv - vec2(0.0, mOff.y), 0.0, 1.0)).a
                        ) * 0.12;
                        float bgPan = smoothstep(0.68, 0.16, mAvg);
                        // Tiny organic speed kiss only on outer silhouette tips so subject sits physically in the motion
                        float edgeKiss = smoothstep(0.90, 0.44, mAvg) * uStyleParams.w * 0.06 * uIntensity;
                        float panMix = clamp(max(bgPan * (0.48 + 0.52 * uIntensity), edgeKiss), 0.0, 1.0);
                        // Subtle editorial clarity pop on sharp subject so Action Pan portraits look gallery-grade
                        vec3 sharpSubj = clamp(orig + (orig - pyrStreak) * (0.09 * uIntensity) * (1.0 - bgPan), 0.0, 1.0);
                        outC = mix(sharpSubj, cinemaStreak, panMix);
                    } else {
                        // Non-human scene (cars, street, landscape): full-frame directional cinema shutter drag with subtle core anchor
                        float rad = length((vUv - vec2(0.5, 0.48)) * vec2(1.0, 1.05));
                        float panMix = clamp((0.40 + 0.60 * uIntensity) * (0.72 + 0.28 * smoothstep(0.08, 0.46, rad)), 0.0, 1.0);
                        outC = mix(orig, cinemaStreak, panMix);
                    }
                } else if (uOptMode == 19) {
                    // MASTER DSLR LONG EXPOSURE (Real Highlight Light Trails + Silky ND-Filter Water/Background Smooth + Subject Protection + Dreamy Glow!)
                    float shortS = max(min(uTexSize.x, uTexSize.y), 1.0);
                    float hiCut = clamp(0.90 - uStyleParams.y * 0.34, 0.48, 0.90);
                    float silkPx = shortS * (0.010 + uStyleParams.z * 0.034) * (0.38 + uIntensity * 0.72);
                    vec2 silkStep = vec2(silkPx / 6.0, 0.0) * invSize;
                    float origLum = luma(orig);

                    vec3 silkAcc = vec3(0.0);
                    float silkW = 0.0;
                    vec3 ribbonAcc = vec3(0.0);
                    float ribbonW = 0.0;
                    for (int k = -6; k <= 6; k++) {
                        float fk = float(k);
                        vec2 sUv = clamp(vUv + silkStep * fk, 0.0, 1.0);
                        vec3 sCol = texture2D(uTexOrig, sUv).rgb;
                        float sLum = luma(sCol);
                        float env = exp(-(fk * fk) / 22.0);

                        // Edge-preserving ND-filter silk weight: melts water/clouds/background smoothly while keeping stationary edges crisp
                        float colDiff = length(sCol - orig);
                        float edgePres = exp(-colDiff * (5.2 - uStyleParams.z * 2.4));
                        float fgReject = 1.0;
                        if (uHasMask > 0.5) {
                            float sSubj = texture2D(uTexMask, sUv).a;
                            fgReject = 1.0 - smoothstep(0.35, 0.72, sSubj) * 0.92;
                        }
                        float sw = env * edgePres * fgReject;
                        silkAcc += sCol * sw;
                        silkW += sw;

                        // Real bright-light ribbon trail core (strictly gated above THRESH, zero fake stripes!)
                        float hiM = smoothstep(hiCut, min(0.99, hiCut + 0.16), sLum);
                        float rw = env * (hiM * hiM);
                        ribbonAcc += sCol * rw;
                        ribbonW += env;
                    }
                    vec3 silkCol = silkAcc / max(silkW, 0.0001);
                    vec3 fineRibbon = ribbonAcc / max(ribbonW * 0.45, 0.0001);
                    vec3 pyrTrail = texture2D(uTexAux, vUv).rgb;

                    // Keep foreground subject razor-sharp when MediaPipe mask is present; smooth water/background into ND silk!
                    float silkBlend = clamp(uStyleParams.z * (0.45 + 0.55 * uIntensity), 0.0, 0.92);
                    vec3 baseCol = orig;
                    if (uHasMask > 0.5) {
                        vec2 mOff = invSize * 2.2;
                        float mC = texture2D(uTexMask, vUv).a;
                        float mAvg = mC * 0.52 + (
                            texture2D(uTexMask, clamp(vUv + vec2(mOff.x, 0.0), 0.0, 1.0)).a +
                            texture2D(uTexMask, clamp(vUv - vec2(mOff.x, 0.0), 0.0, 1.0)).a +
                            texture2D(uTexMask, clamp(vUv + vec2(0.0, mOff.y), 0.0, 1.0)).a +
                            texture2D(uTexMask, clamp(vUv - vec2(0.0, mOff.y), 0.0, 1.0)).a
                        ) * 0.12;
                        float bgZone = smoothstep(0.66, 0.16, mAvg);
                        baseCol = mix(orig, silkCol, bgZone * silkBlend);
                    } else {
                        baseCol = mix(orig, silkCol, silkBlend * 0.85);
                    }

                    // Rich tripod long-shutter tonal depth (deep clean shadows so real light trails pop!)
                    float deepShadow = 1.0 - (1.0 - smoothstep(0.0, 0.42, origLum)) * 0.14 * uIntensity;
                    baseCol = clamp(baseCol * deepShadow, 0.0, 1.0);

                    // Optical screen blend of real highlight ribbons + multi-pass luminous bloom (honors TRAIL & GLOW)
                    vec3 trailEnergy = fineRibbon * (0.42 + uIntensity * 0.85) + pyrTrail * (0.35 + uStyleParams.w * 1.15) * (0.45 + uIntensity * 0.75);
                    vec3 screened = 1.0 - (1.0 - baseCol) * (1.0 - clamp(trailEnergy, 0.0, 0.92));
                    outC = clamp(screened, 0.0, 1.0);
                } else if (uOptMode == 20) {
                    // MASTER 35MM ANALOG DOUBLE EXPOSURE (Aspect-True Rotation/Offset + Dreamy Soft Ghost + Optical Silver-Halide Film Blend + Smooth CONTR!)
                    float shortS = max(min(uTexSize.x, uTexSize.y), 1.0);
                    vec2 aspect = uTexSize / shortS;
                    float ang = (uStyleParams.z - 0.5) * 1.0472;
                    float ca = cos(ang);
                    float sa = sin(ang);
                    float zoom = 1.06 + uStyleParams.y * 0.14;
                    vec2 p = ((vUv - vec2(0.5)) * aspect) / zoom;
                    vec2 rotP = vec2(p.x * ca - p.y * sa, p.x * sa + p.y * ca);
                    vec2 shift = vec2(0.015 + uStyleParams.y * 0.115, -(0.008 + uStyleParams.y * 0.052)) * (0.35 + 0.65 * uIntensity);
                    vec2 gUv = (rotP / aspect) + vec2(0.5) - shift;
                    vec2 gClamped = clamp(gUv, 0.0, 1.0);

                    // Seamless feathered border mask so rotated ghost NEVER leaves a hard rectangular seam in corners!
                    float edgeMask = smoothstep(0.0, 0.07, gUv.x) * smoothstep(1.0, 0.93, gUv.x) *
                                     smoothstep(0.0, 0.07, gUv.y) * smoothstep(1.0, 0.93, gUv.y);
                    float radFeather = smoothstep(0.95, 0.22, length((vUv - vec2(0.5)) * vec2(1.0, 1.04)));
                    float ghostVis = edgeMask * (0.72 + 0.28 * radFeather);

                    // Combine crisp & dreamy half-res soft-focus ghost so primary subject stays sharp while second exposure floats ethereally
                    vec3 gSharp = texture2D(uTexOrig, gClamped).rgb;
                    vec3 gSoft = texture2D(uTexAux, gClamped).rgb;
                    vec3 ghostRaw = mix(gSharp, gSoft, 0.42);

                    // Subtle analog editorial dual-tone split (warm primary film vs cool dreamy silver-indigo ghost) for clean visual separation
                    float tintStr = (0.14 + uStyleParams.w * 0.22) * uIntensity;
                    vec3 primaryFilm = clamp(orig * mix(vec3(1.0), vec3(1.04, 1.01, 0.96), tintStr), 0.0, 1.0);
                    float gLum = luma(ghostRaw);
                    vec3 ghostToned = clamp(mix(ghostRaw, vec3(gLum * 0.92, gLum * 0.99, gLum * 1.12), tintStr * 0.85), 0.0, 1.0);

                    // True silver-halide optical exposure physics: weaves bright ghost details into shadows while protecting white walls from blowout
                    float blendW = clamp(uIntensity * 0.64 * ghostVis, 0.0, 0.68);
                    vec3 alphaMix = mix(primaryFilm, ghostToned, blendW);
                    vec3 screenMix = 1.0 - (1.0 - primaryFilm) * (1.0 - ghostToned * (blendW * 0.92));
                    float shadowRoom = 1.0 - smoothstep(0.32, 0.88, luma(primaryFilm));
                    float screenShare = clamp((0.36 + uStyleParams.w * 0.44) * (0.45 + 0.55 * shadowRoom), 0.0, 0.86);
                    vec3 exposed = mix(alphaMix, screenMix, screenShare);

                    // Smooth filmic S-curve contrast pop (CONTR dial) so 2X EXP never looks washed-out grey
                    float cPop = 1.0 + (uStyleParams.w - 0.30) * 0.46 * uIntensity;
                    vec3 graded = clamp((exposed - 0.5) * cPop + 0.5, 0.0, 1.0);
                    // Gentle film highlight shoulder roll-off
                    graded = graded / (graded + vec3(0.06 * uIntensity)) * (1.0 + 0.06 * uIntensity);
                    outC = mix(orig, clamp(graded, 0.0, 1.0), clamp(uIntensity * 1.15, 0.0, 1.0));
                } else if (uOptMode == 21) {
                    // MASTER CYBERPUNK VHS GLITCH (Multi-Width Horizontal Signal Tears + Macroblock Datamosh + Dynamic RGB Split + CRT Scanlines + Static Snow!)
                    float waveAmt = uStyleParams.z;
                    float rgbAmt = uStyleParams.y;
                    float noiseAmt = uStyleParams.w;
                    float seedPhase = floor(uSeed * 37.0) + 1.7;

                    // 1. Multi-width horizontal VHS tear bands + fine cyber glitch slices
                    float bandCoarse = floor(vUv.y * 14.0);
                    float hCoarse = hash21(vec2(bandCoarse, seedPhase));
                    float trigCoarse = step(0.84 - waveAmt * 0.24, hCoarse);
                    float tearCoarse = trigCoarse * (hash21(vec2(bandCoarse * 3.7, seedPhase + 5.1)) - 0.5) * (0.045 + waveAmt * 0.11) * uIntensity;

                    float bandFine = floor(vUv.y * 46.0);
                    float hFine = hash21(vec2(bandFine, seedPhase + 11.3));
                    float trigFine = step(0.88 - waveAmt * 0.22, hFine);
                    float tearFine = trigFine * (hash21(vec2(bandFine * 5.3, seedPhase + 19.7)) - 0.5) * (0.032 + waveAmt * 0.085) * uIntensity;

                    // 2. Sporadic digital macroblock datamosh corruption
                    vec2 blkCell = floor(vUv * vec2(16.0, 30.0));
                    float hBlk = hash21(blkCell + vec2(seedPhase * 2.3, seedPhase * 4.1));
                    float trigBlk = step(0.955 - waveAmt * 0.075, hBlk);
                    float tearBlk = trigBlk * (hash21(blkCell * 1.9 + vec2(7.1, seedPhase)) - 0.5) * (0.045 + waveAmt * 0.075) * uIntensity;

                    // Subtle organic VHS tracking wave wobble
                    float trackWave = sin(vUv.y * 34.0 + seedPhase * 3.0) * 0.0032 * waveAmt * uIntensity;
                    float totalShiftX = tearCoarse + tearFine + tearBlk + trackWave;
                    float tornMask = clamp(trigCoarse + trigFine + trigBlk, 0.0, 1.0);

                    // 3. True per-channel R/G/B chromatic split (crisp globally + 2.4x explosive cyber separation inside torn slices!)
                    float baseRgb = (0.0022 + rgbAmt * 0.0115) * uIntensity;
                    float rgbOff = baseRgb * (1.0 + tornMask * 2.35);
                    float rgbY = baseRgb * 0.18 * (trigFine - trigCoarse);
                    vec2 gUv = vec2(clamp(vUv.x + totalShiftX, 0.0, 1.0), vUv.y);
                    float cR = texture2D(uTexOrig, clamp(gUv + vec2(rgbOff, rgbY), 0.0, 1.0)).r;
                    float cG = texture2D(uTexOrig, gUv).g;
                    float cB = texture2D(uTexOrig, clamp(gUv - vec2(rgbOff, -rgbY), 0.0, 1.0)).b;
                    vec3 glitchCol = vec3(cR, cG, cB);

                    // Electric cyan / hot-magenta chroma edge accent strictly inside torn slices & datamosh blocks
                    float polarity = step(0.5, hash21(vec2(bandFine + bandCoarse, seedPhase + 23.0)));
                    vec3 cyberTint = mix(vec3(0.06, 0.92, 1.0), vec3(1.0, 0.16, 0.72), polarity);
                    glitchCol = mix(glitchCol, glitchCol * (0.86 + cyberTint * 0.34) + cyberTint * 0.09, tornMask * (0.30 + rgbAmt * 0.42) * uIntensity);

                    // 4. Fine CRT horizontal scanlines + chromatic snow static bursts (honors NOISE dial!)
                    float scanLine = sin(vUv.y * 520.0) * (0.032 + noiseAmt * 0.055) * uIntensity;
                    float snowR = hash21(floor(vUv * vec2(420.0, 420.0)) + vec2(seedPhase * 13.0, 1.7)) - 0.5;
                    float snowG = hash21(floor(vUv * vec2(420.0, 420.0)) + vec2(seedPhase * 13.0 + 4.3, 9.1)) - 0.5;
                    float snowB = hash21(floor(vUv * vec2(420.0, 420.0)) + vec2(seedPhase * 13.0 + 8.7, 3.5)) - 0.5;
                    float snowGain = (0.08 + noiseAmt * 0.28) * (0.65 + tornMask * 1.15) * uIntensity;
                    glitchCol = clamp(glitchCol + vec3(snowR, snowG, snowB) * snowGain - vec3(scanLine), 0.0, 1.0);

                    // Punchy cyber micro-contrast so glitch frames look electric and crisp
                    glitchCol = clamp((glitchCol - 0.5) * (1.0 + 0.14 * uIntensity) + 0.5, 0.0, 1.0);
                    outC = mix(orig, glitchCol, clamp(uIntensity * 1.05, 0.0, 1.0));
                }

                gl_FragColor = vec4(clamp(outC, 0.0, 1.0), 1.0);
            }
        """

        // PILLAR 3: PRO FINE ART MEDIUM PHYSICS COMPOSITE (Oil Impasto / Watercolor Pooling / Charcoal Color-Dodge / etc.)
        private const val FS_ART_COMPOSITE = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTexOrig;
            uniform sampler2D uTexPaint;
            uniform sampler2D uTexTensor;
            uniform sampler2D uTexEdge;
            uniform int uArtStyle;
            uniform float uIntensity;
            uniform vec2 uTexSize;
            uniform vec2 uHalftoneParams;
            uniform vec4 uStyleParams;

            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

            // Procedural multi-octave paper / canvas weave
            float canvasWeave(vec2 uv) {
                vec2 p = uv * uTexSize * 0.28;
                float warp = sin(p.x * 1.6 + sin(p.y * 0.22) * 0.6);
                float weft = sin(p.y * 1.6 + sin(p.x * 0.22) * 0.6);
                return (warp * 0.5 + weft * 0.5) * 0.5;
            }

            float paperTooth(vec2 uv) {
                vec2 p = uv * uTexSize * 0.32;
                float a = fract(sin(dot(floor(p), vec2(127.1, 311.7))) * 43758.5453);
                float b = fract(sin(dot(floor(p * 0.45), vec2(269.5, 183.3))) * 43758.5453);
                return (a * 0.55 + b * 0.45) - 0.5;
            }

            float rotatedDot(vec2 uv, float darkness, float angleRad, float pitchPx) {
                vec2 p = uv * uTexSize / max(pitchPx, 2.0);
                float ca = cos(angleRad);
                float sa = sin(angleRad);
                vec2 rot = vec2(p.x * ca - p.y * sa, p.x * sa + p.y * ca);
                vec2 cell = fract(rot) - 0.5;
                float rad = sqrt(clamp(darkness, 0.0, 1.0)) * 0.52 * uHalftoneParams.y;
                return 1.0 - smoothstep(rad - 0.08, rad + 0.08, length(cell));
            }

            void main() {
                vec3 orig = texture2D(uTexOrig, vUv).rgb;
                vec3 paint = texture2D(uTexPaint, vUv).rgb;
                vec4 tensor = texture2D(uTexTensor, vUv);
                float edge = texture2D(uTexEdge, vUv).r;
                float pLum = luma(paint);
                vec2 invSize = 1.0 / uTexSize;

                // Extract local flow tangent for flow-aligned impasto bristles & cross-hatching
                float E = tensor.r;
                float G = tensor.g;
                float F = (tensor.b - 0.5) * 2.0;
                float disc = sqrt(max((E - G) * (E - G) + 4.0 * F * F, 0.0));
                float lambda1 = 0.5 * (E + G + disc);
                vec2 tang = vec2(F, -(lambda1 - G));
                float tl = length(tang);
                vec2 tDir = (tl > 0.0005) ? (tang / tl) : vec2(1.0, 0.0);
                vec2 nDir = vec2(-tDir.y, tDir.x);

                vec3 styled = paint;

                if (uArtStyle == 1) {
                    // MASTER GALLERY OIL PAINTING <-> WET WATERCOLOR
                    // Bold 3-Pass Flow-Aligned Brushstrokes + Flow-Guided Bristle Grooves + Zero-Haze 3D Impasto Relief + Woven Linen Canvas
                    float canvasGain = 0.45 + uStyleParams.z * 1.35;
                    float shortS = max(min(uTexSize.x, uTexSize.y), 1.0);
                    float resScale = clamp(shortS / 860.0, 0.85, 2.75);
                    vec2 normUv = vUv * (uTexSize / shortS);

                    // Resolution-independent impasto gradient step (~5-9px on gallery photos so paint ridges read clearly!)
                    vec2 eps = invSize * ((3.2 + uStyleParams.y * 3.6) * resScale);
                    float lL = luma(texture2D(uTexPaint, clamp(vUv - vec2(eps.x, 0.0), 0.0, 1.0)).rgb);
                    float lR = luma(texture2D(uTexPaint, clamp(vUv + vec2(eps.x, 0.0), 0.0, 1.0)).rgb);
                    float lU = luma(texture2D(uTexPaint, clamp(vUv - vec2(0.0, eps.y), 0.0, 1.0)).rgb);
                    float lD = luma(texture2D(uTexPaint, clamp(vUv + vec2(0.0, eps.y), 0.0, 1.0)).rgb);
                    float gradMag = length(vec2(lL - lR, lU - lD));

                    // Flow-aligned hog-bristle hair grooves following local brushstroke tangent tDir / normal nDir
                    float alongT = dot(normUv, tDir);
                    float acrossN = dot(normUv, nDir);
                    float bristleHair = sin(acrossN * 320.0 + sin(alongT * 38.0) * 1.45) * 0.58
                                      + sin(acrossN * 165.0 + sin(alongT * 20.0) * 1.85) * 0.42;
                    float bristleRel = bristleHair * (0.044 * canvasGain);

                    // Authentic cross-woven artist linen canvas warp & weft (stronger on midtones/highlights, clean in deep blacks)
                    float warp = sin(normUv.x * 215.0) * (0.65 + 0.35 * sin(normUv.y * 107.5));
                    float weft = sin(normUv.y * 215.0) * (0.65 + 0.35 * sin(normUv.x * 107.5));
                    float shadowProtect = smoothstep(0.05, 0.30, pLum);
                    float linenRel = (warp + weft) * (0.026 * canvasGain * (0.35 + 0.65 * shadowProtect));

                    // 3D Impasto paint ridge normal combining paint-dab step + bristle height slope (zero flat-surface haze!)
                    float bSlope = cos(acrossN * 320.0 + sin(alongT * 38.0) * 1.45) * (0.38 * canvasGain);
                    vec3 bumpN = normalize(vec3(
                        (lL - lR) * (6.2 * canvasGain) + nDir.x * bSlope,
                        (lU - lD) * (6.2 * canvasGain) + nDir.y * bSlope,
                        0.58
                    ));
                    vec3 lightDir = normalize(vec3(-0.52, -0.60, 0.61));
                    vec3 halfDir = normalize(lightDir + vec3(0.0, 0.0, 1.0));
                    float impastoDiff = (dot(bumpN, lightDir) - lightDir.z) * (0.44 * canvasGain);
                    float impastoSpec = pow(max(0.0, dot(bumpN, halfDir)), 24.0) * smoothstep(0.022, 0.105, gradMag) * (0.34 * canvasGain);

                    // Subtle painterly pigment grouping (smooth palette-knife tone planes without harsh posterization)
                    float qSteps = 9.0;
                    float qL = (floor(pLum * qSteps) + smoothstep(0.22, 0.78, fract(pLum * qSteps))) / qSteps;
                    vec3 dabPaint = paint * mix(1.0, qL / max(pLum, 0.04), 0.34);

                    // Rich museum oil pigment grading + crisp burnt-umber underdrawing contour
                    float crispEdge = smoothstep(0.18, 0.44, edge) * 0.22;
                    vec3 richOil = mix(vec3(luma(dabPaint)), dabPaint, 1.44);
                    richOil = clamp((richOil - 0.5) * 1.10 + 0.5, 0.0, 1.0);
                    float reliefSum = clamp(impastoDiff + impastoSpec + bristleRel + linenRel, -0.16, 0.19);
                    richOil = clamp(richOil * vec3(1.025, 1.005, 0.955) * (1.0 - crispEdge) + vec3(reliefSum), 0.0, 1.0);

                    // Translucent Wet-on-Wet Watercolor blend controlled by 4th dial (OIL <-> WATER) — rich pigment, no milky washout
                    float paperBleach = smoothstep(0.78, 0.97, pLum) * 0.58;
                    vec3 paperCol = vec3(0.982, 0.972, 0.942);
                    vec3 vividPigment = clamp(mix(vec3(pLum), paint, 1.52) * 1.02, 0.0, 1.0);
                    float wetEdgePool = smoothstep(0.15, 0.42, edge);
                    vec3 pooled = vividPigment * (1.0 - wetEdgePool * 0.36) - vec3(0.024, 0.016, 0.006) * wetEdgePool;
                    float granulation = paperTooth(vUv) * (0.055 * canvasGain * (1.0 - paperBleach * 0.65));
                    vec3 waterCol = clamp(mix(pooled, paperCol, paperBleach) + vec3(granulation), 0.0, 1.0);
                    styled = mix(richOil, waterCol, clamp(uStyleParams.w, 0.0, 1.0));
                } else if (uArtStyle == 2) {
                    // WET-ON-WET WATERCOLOR: Anisotropic Pigment Wash + Darkened Wet-Edge Pooling + Cold-Pressed Paper
                    float paperBleach = smoothstep(0.80, 0.98, pLum) * 0.54;
                    vec3 paperCol = vec3(0.982, 0.972, 0.942);
                    vec3 vividPigment = clamp(mix(vec3(pLum), paint, 1.48) * 1.02, 0.0, 1.0);
                    float wetEdgePool = smoothstep(0.16, 0.44, edge);
                    vec3 pooled = vividPigment * (1.0 - wetEdgePool * 0.30) - vec3(0.020, 0.014, 0.005) * wetEdgePool;
                    float granulation = paperTooth(vUv) * (0.046 * (1.0 - paperBleach * 0.65));
                    styled = clamp(mix(pooled, paperCol, paperBleach) + vec3(granulation), 0.0, 1.0);
                } else if (uArtStyle == 3) {
                    // MASTER CHARCOAL PENCIL <-> FOUNTAIN INK: Clean Wall-Speckle-Free Outlines + Airy Readable Cross-Hatching
                    float oLum = mix(luma(orig), pLum, 0.35);
                    float invBlur = 1.0 - clamp(pLum, 0.02, 0.98);
                    float dodge = clamp(oLum / max(1.0 - invBlur * 0.84, 0.095), 0.0, 1.0);
                    float shortSide = max(min(uTexSize.x, uTexSize.y), 1.0);
                    vec2 aUv = vUv * (uTexSize / shortSide);
                    float h1 = 0.5 + 0.5 * sin((aUv.x + aUv.y) * 440.0);
                    float h2 = 0.5 + 0.5 * sin((aUv.x - aUv.y) * 440.0);
                    // Open breathing graphite shading so face, eyes, moustache & hands stay expressive and readable
                    float midShadow = (1.0 - smoothstep(0.20, 0.58, pLum)) * (0.12 + 0.54 * h1);
                    float deepShadow = (1.0 - smoothstep(0.04, 0.25, pLum)) * (0.18 + 0.62 * h2);
                    // Clean threshold with bright-wall speckle gate: preserves bold subject silhouettes while erasing plain-wall pores
                    float brightGate = smoothstep(0.62, 0.90, pLum) * 0.13;
                    float inkTh = mix(0.34, 0.19, uStyleParams.y) + brightGate;
                    float stroke = smoothstep(inkTh, inkTh + 0.16, edge) * (0.74 + uStyleParams.y * 0.26);
                    float tooth = paperTooth(vUv) * (0.022 + uStyleParams.z * 0.068);
                    float graphite = clamp(dodge * (1.0 - max(midShadow * 0.56, deepShadow * 0.72)) * (1.0 - stroke * 0.86), 0.06, 0.99);
                    vec3 paperTint = vec3(0.976, 0.964, 0.934);
                    vec3 charcoalCol = clamp(paperTint * graphite + vec3(tooth), 0.05, 0.98);

                    // Crisp Fountain Pen & Ink morph via 4th dial (SHADE): airy cross-hatching on mid/dark tones, solid ink only in deepest blacks
                    float hatch1 = smoothstep(0.56, 0.86, h1);
                    float hatch2 = smoothstep(0.58, 0.88, h2);
                    float midHatch = (1.0 - smoothstep(0.18, 0.44, pLum)) * hatch1 * 0.76;
                    float crossHatch = (1.0 - smoothstep(0.06, 0.24, pLum)) * hatch2 * 0.82;
                    float coreBlack = (1.0 - smoothstep(0.02, 0.11, pLum)) * 0.78;
                    float inkH = max(stroke, max(midHatch, max(crossHatch, coreBlack)));
                    vec3 inkCol = mix(paperTint + vec3(tooth * 0.5), vec3(0.045, 0.050, 0.072), clamp(inkH, 0.0, 1.0));
                    styled = mix(charcoalCol, inkCol, clamp(uStyleParams.w, 0.0, 1.0));
                } else if (uArtStyle == 4) {
                    // FOUNTAIN PEN & INK ILLUSTRATION: Crisp Calligraphic Nib + Resolution-Independent Diagonal Cross-Hatching
                    float shortSide = max(min(uTexSize.x, uTexSize.y), 1.0);
                    vec2 aUv = vUv * (uTexSize / shortSide);
                    float hatch1 = smoothstep(0.56, 0.88, 0.5 + 0.5 * sin((aUv.x + aUv.y) * 480.0));
                    float hatch2 = smoothstep(0.58, 0.90, 0.5 + 0.5 * sin((aUv.x - aUv.y) * 480.0));
                    float nib = smoothstep(0.15, 0.34, edge);
                    float midH = (1.0 - smoothstep(0.22, 0.48, pLum)) * hatch1 * 0.82;
                    float deepH = (1.0 - smoothstep(0.08, 0.25, pLum)) * max(hatch2, 0.78);
                    float ink = clamp(max(nib, max(midH, deepH)), 0.0, 1.0);
                    vec3 ivoryPaper = vec3(0.982, 0.972, 0.946) + vec3(paperTooth(vUv) * 0.025);
                    styled = mix(ivoryPaper, vec3(0.04, 0.045, 0.07), ink);
                } else if (uArtStyle == 5) {
                    // SOFT CHALK PASTEL: Velvety Anisotropic Pigment + Chalk Lift + Textured Tooth Paper
                    float bands = 7.0;
                    float sc = pLum * bands;
                    float b = floor(sc);
                    float qLum = (b + smoothstep(0.26, 0.74, sc - b)) / bands;
                    vec3 chalk = mix(vec3(qLum), paint * (qLum / max(pLum, 0.03)), 0.92);
                    chalk = chalk * 0.82 + vec3(0.16, 0.155, 0.145);
                    float tooth = paperTooth(vUv) * 0.060;
                    float contour = smoothstep(0.18, 0.42, edge) * 0.24;
                    styled = clamp((chalk + vec3(tooth)) * (1.0 - contour), 0.08, 0.99);
                } else if (uArtStyle == 6) {
                    // MASTER WOODCUT / BANKNOTE ENGRAVING <-> CYANOTYPE SUN PRINT
                    // Fine contour-wrapping engraving lines + carved shadow detail (no flat black blobs, crystal-readable portraits!)
                    float shortSide = max(min(uTexSize.x, uTexSize.y), 1.0);
                    vec2 aUv = vUv * (uTexSize / shortSide);
                    float detailLum = mix(pLum, luma(orig), 0.25);
                    float conLum = clamp((detailLum - 0.5) * (0.88 + uStyleParams.z * 0.62) + 0.5, 0.0, 1.0);
                    float freq = 380.0 + uStyleParams.y * 420.0;
                    // Subtle luminance contour wrap makes carved lines sculpt 3D facial features & fabric folds!
                    float wave = 0.5 + 0.5 * sin(aUv.y * freq + sin(aUv.x * 28.0) * 1.45 + pLum * 3.8);
                    float crossWave = 0.5 + 0.5 * sin((aUv.x * 0.85 - aUv.y * 0.52) * (freq * 0.72));
                    // Keep thin carved white grooves alive even in dark garments; only truest blacks fill solid ink
                    float carveTone = clamp(conLum * 0.90 + 0.06, 0.05, 0.95);
                    float carve = smoothstep(carveTone - 0.13, carveTone + 0.13, wave);
                    float shadowCross = (1.0 - smoothstep(0.10, 0.34, conLum)) * smoothstep(0.42, 0.72, crossWave) * 0.72;
                    float coreBlack = 1.0 - smoothstep(0.02, 0.075, conLum);
                    float brightGate = smoothstep(0.64, 0.92, pLum) * 0.14;
                    float borderInk = smoothstep(0.18 + brightGate, 0.38 + brightGate, edge);
                    float highlightFade = 1.0 - smoothstep(0.82, 0.94, conLum);
                    float ink = clamp(max(borderInk, max(coreBlack, max(carve * highlightFade, shadowCross))), 0.0, 1.0);
                    vec3 ragPaper = vec3(0.968, 0.944, 0.892) + vec3(paperTooth(vUv) * 0.022);
                    vec3 woodCol = mix(ragPaper, vec3(0.052, 0.046, 0.044), ink);
                    float s = conLum * conLum * (3.0 - 2.0 * conLum);
                    vec3 cyanCol = clamp(mix(vec3(0.025, 0.115, 0.295), vec3(0.94, 0.97, 0.995), pow(clamp(s * 1.05, 0.0, 1.0), 0.86)) + vec3(paperTooth(vUv) * 0.030), 0.02, 0.99);
                    styled = mix(woodCol, cyanCol, clamp(uStyleParams.w, 0.0, 1.0));
                } else if (uArtStyle == 7) {
                    // STONE LITHOGRAPH: Muted Archival Pigment + Fine Limestone Grain + Crayon Outlines
                    float sc = pLum * 5.0;
                    float qLum = (floor(sc) + smoothstep(0.28, 0.72, sc - floor(sc))) / 5.0;
                    vec3 muted = mix(vec3(qLum), paint * (qLum / max(pLum, 0.03)), 0.46);
                    float stone = paperTooth(vUv) * 0.06;
                    float crayon = smoothstep(0.19, 0.40, edge) * 0.50;
                    styled = clamp((muted * 0.92 + vec3(0.06, 0.052, 0.042) + vec3(stone)) * (1.0 - crayon), 0.06, 0.96);
                } else if (uArtStyle == 8) {
                    // PRUSSIAN BLUE CYANOTYPE SUN PRINT: Filmic Ferric S-Curve + Cotton Paper Texture
                    float s = pLum * pLum * (3.0 - 2.0 * pLum);
                    float cLum = pow(clamp(s * 1.05, 0.0, 1.0), 0.86);
                    vec3 prussian = mix(vec3(0.025, 0.115, 0.295), vec3(0.94, 0.97, 0.995), cLum);
                    styled = clamp(prussian + vec3(paperTooth(vUv) * 0.038), 0.02, 0.99);
                } else if (uArtStyle == 9) {
                    // CMYK RISOGRAPH / OFFSET HALFTONE PRINT (Authentic 15 / 75 / 0 / 45 degree screens!)
                    float pitch = max(4.2, min(uTexSize.x, uTexSize.y) / (115.0 * uHalftoneParams.x));
                    float cDot = rotatedDot(vUv, 1.0 - paint.r, 0.2618, pitch);
                    float mDot = rotatedDot(vUv, 1.0 - paint.g, 1.3090, pitch);
                    float yDot = rotatedDot(vUv, 1.0 - paint.b, 0.0, pitch);
                    float kDot = rotatedDot(vUv, max(0.0, 0.35 - pLum) * 2.2, 0.7854, pitch);
                    vec3 paper = vec3(0.975, 0.962, 0.930);
                    vec3 cmy = paper - vec3(cDot * 0.82, mDot * 0.80, yDot * 0.78) - vec3(kDot * 0.45);
                    styled = clamp(mix(cmy, paint, 0.18), 0.04, 0.98);
                } else if (uArtStyle == 10) {
                    // SCULPTED 3D CLAY / VINYL TOY: Smooth Studio Lighting + Subsurface Bounce + Rim Glow
                    vec2 eps = invSize * 3.2;
                    float lL = luma(texture2D(uTexPaint, clamp(vUv - vec2(eps.x, 0.0), 0.0, 1.0)).rgb);
                    float lR = luma(texture2D(uTexPaint, clamp(vUv + vec2(eps.x, 0.0), 0.0, 1.0)).rgb);
                    float lU = luma(texture2D(uTexPaint, clamp(vUv - vec2(0.0, eps.y), 0.0, 1.0)).rgb);
                    float lD = luma(texture2D(uTexPaint, clamp(vUv + vec2(0.0, eps.y), 0.0, 1.0)).rgb);
                    vec3 n = normalize(vec3((lL - lR) * 4.0, (lU - lD) * 4.0, 0.70));
                    vec3 keyDir = normalize(vec3(-0.42, -0.54, 0.73));
                    vec3 halfDir = normalize(keyDir + vec3(0.0, 0.0, 1.0));
                    float diff = max(0.0, dot(n, keyDir));
                    float sss = pow(1.0 - abs(dot(n, keyDir)), 2.0) * 0.14;
                    float spec = pow(max(0.0, dot(n, halfDir)), 22.0) * 0.38;
                    float rim = pow(1.0 - max(0.0, n.z), 2.4) * 0.24;
                    vec3 vinyl = mix(vec3(pLum), paint, 1.24) * (0.64 + 0.50 * diff) + paint * sss + vec3(spec + rim * 0.9);
                    styled = clamp(vinyl, 0.0, 1.0);
                } else if (uArtStyle == 11) {
                    // MASTER CYBERPUNK NEON RIM: 3-Layer Glowing Gas-Tube Physics (White-Hot Core + Inner Tube Rim + Multi-Pass Optical Aura + Deep Midnight Studio Grade!)
                    float edgeTh = mix(0.32, 0.12, uStyleParams.y);
                    float core = smoothstep(edgeTh, edgeTh + 0.22, edge);
                    // Tight saturated inner neon tube rim via 4-tap spatial halo around clean edge
                    vec2 eOff = invSize * (2.6 + (min(uTexSize.x, uTexSize.y) / 1080.0) * 1.8);
                    float eRing = (
                        texture2D(uTexEdge, clamp(vUv + vec2(eOff.x, 0.0), 0.0, 1.0)).r +
                        texture2D(uTexEdge, clamp(vUv - vec2(eOff.x, 0.0), 0.0, 1.0)).r +
                        texture2D(uTexEdge, clamp(vUv + vec2(0.0, eOff.y), 0.0, 1.0)).r +
                        texture2D(uTexEdge, clamp(vUv - vec2(0.0, eOff.y), 0.0, 1.0)).r
                    ) * 0.25;
                    float innerHalo = smoothstep(max(0.04, edgeTh - 0.10), edgeTh + 0.18, eRing);
                    // Wide buttery multi-pass optical neon corona radiating out onto face & backdrop (bound to uTexTensor.r!)
                    float wideAura = smoothstep(0.02, 0.34, tensor.r) * (0.55 + uStyleParams.y * 0.55);

                    // Smooth continuous dual-color cyber neon spectrum (1:1 match with live preview HUE dial!)
                    float hPhase = uStyleParams.z * 0.85;
                    vec3 cA = clamp(vec3(0.5) + 0.5 * cos(6.28318 * (hPhase + vec3(0.55, 0.22, 0.02))), 0.02, 1.0);
                    vec3 cB = clamp(vec3(0.5) + 0.5 * cos(6.28318 * (hPhase + 0.34 + vec3(0.55, 0.22, 0.02))), 0.02, 1.0);
                    cA = pow(cA, vec3(0.72));
                    cB = pow(cB, vec3(0.72));
                    vec3 neonCol = mix(cA, cB, clamp(vUv.x * 0.58 + vUv.y * 0.42, 0.0, 1.0));
                    vec3 hotCoreCol = mix(neonCol, vec3(1.0, 0.98, 1.0), 0.68);

                    // Deep cyberpunk midnight-indigo studio backdrop (eliminates dull flat grey walls when DARK BG rises!)
                    float darkAmt = clamp(uStyleParams.w, 0.0, 1.0);
                    vec3 deepGrade = pow(clamp(paint, 0.0, 1.0), vec3(1.0 + darkAmt * 1.45)) * mix(1.0, 0.24, darkAmt);
                    vec3 cyberTint = vec3(0.018, 0.024, 0.068) * darkAmt;
                    vec3 backdrop = clamp(deepGrade * mix(vec3(1.0), vec3(0.84, 0.90, 1.12), darkAmt * 0.72) + cyberTint, 0.0, 1.0);

                    // Physical optical neon light emission (wide atmospheric spill + saturated tube halo + incandescent filament core)
                    vec3 spillLight = neonCol * (wideAura * 0.78 + innerHalo * 0.62);
                    vec3 litBase = 1.0 - (1.0 - backdrop) * (1.0 - clamp(spillLight, 0.0, 0.92));
                    styled = clamp(litBase + hotCoreCol * (core * 0.96) + neonCol * (innerHalo * 0.28), 0.0, 1.0);
                } else if (uArtStyle == 12) {
                    // SABATTIER SILVER SOLARIZE: Smooth Archival Photographic Reversal Curve
                    vec3 s = vec3(
                        sin(3.1415926 * pow(clamp(paint.r, 0.0, 1.0), 0.88)),
                        sin(3.1415926 * pow(clamp(paint.g, 0.0, 1.0), 0.90)),
                        sin(3.1415926 * pow(clamp(paint.b, 0.0, 1.0), 0.92))
                    );
                    styled = clamp(s * 0.96 + vec3(0.02, 0.025, 0.04), 0.0, 1.0);
                } else if (uArtStyle == 13) {
                    // FLIR IRONBOW THERMAL <-> SABATTIER SOLARIZE (Deep Indigo/Purple Shadows + Crisp Glowing Thermal Contours)
                    float rawLum = mix(luma(orig), pLum, 0.45);
                    float t = clamp((rawLum - 0.5) * (0.85 + uStyleParams.y * 0.85) + 0.47, 0.0, 1.0);
                    vec3 th = t < 0.25 ? mix(vec3(0.03, 0.02, 0.22), vec3(0.46, 0.04, 0.60), t / 0.25)
                            : (t < 0.52 ? mix(vec3(0.46, 0.04, 0.60), vec3(0.94, 0.18, 0.22), (t - 0.25) / 0.27)
                            : (t < 0.80 ? mix(vec3(0.94, 0.18, 0.22), vec3(0.99, 0.80, 0.08), (t - 0.52) / 0.28)
                            : mix(vec3(0.99, 0.80, 0.08), vec3(1.0, 1.0, 0.97), (t - 0.80) / 0.20)));
                    th = clamp(th + vec3(0.98, 0.84, 0.35) * smoothstep(0.16, 0.40, edge) * uStyleParams.z * 0.65, 0.0, 1.0);
                    vec3 sol = vec3(
                        sin(3.1415926 * pow(clamp(paint.r, 0.0, 1.0), 0.88)),
                        sin(3.1415926 * pow(clamp(paint.g, 0.0, 1.0), 0.90)),
                        sin(3.1415926 * pow(clamp(paint.b, 0.0, 1.0), 0.92))
                    ) * 0.96 + vec3(0.02, 0.025, 0.04);
                    styled = mix(th, clamp(sol, 0.0, 1.0), clamp(uStyleParams.w, 0.0, 1.0));
                }

                gl_FragColor = vec4(mix(orig, styled, uIntensity), 1.0);
            }
        """

        // PILLAR 4: PRO 5-STAGE STUDIO TOON & COMIC COMPOSITE (Bilateral + FDoG + Color Quant + Cel Shading + Ink Outline)
        private const val FS_TOON_COMPOSITE = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTexOrig;
            uniform sampler2D uTexSmooth;
            uniform sampler2D uTexEdge;
            uniform int uStyle;
            uniform float uIntensity;
            uniform vec2 uTexSize;
            uniform vec2 uHalftoneParams;
            uniform vec4 uStyleParams;

            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

            // Crisp studio anime luminance quantization with smooth anti-aliased cel step transitions
            float celBand(float lum, float bands) {
                float sc = clamp(lum, 0.0, 1.0) * bands;
                float b = floor(sc);
                float f = sc - b;
                return clamp((b + smoothstep(0.42, 0.58, f)) / bands * 0.90 + 0.07, 0.07, 0.985);
            }

            float screenDot(vec2 uv, float darkness, float pitchPx) {
                vec2 p = uv * uTexSize / max(pitchPx, 2.0);
                vec2 rot = vec2(p.x * 0.7071 - p.y * 0.7071, p.x * 0.7071 + p.y * 0.7071);
                vec2 cell = fract(rot) - 0.5;
                float rad = sqrt(clamp(darkness, 0.0, 1.0)) * 0.50 * uHalftoneParams.y;
                return 1.0 - smoothstep(rad - 0.08, rad + 0.08, length(cell));
            }

            void main() {
                vec3 orig = texture2D(uTexOrig, vUv).rgb;
                vec3 smoothC = texture2D(uTexSmooth, vUv).rgb;
                float edge = texture2D(uTexEdge, vUv).r;
                float lum = luma(smoothC);
                float pitch = max(3.6, min(uTexSize.x, uTexSize.y) / (118.0 * uHalftoneParams.x));
                vec3 styled = smoothC;

                if (uStyle == 1) {
                    // 5-STAGE STUDIO CEL TOON:
                    // Stage 1 (Bilateral) & Stage 2 (FDoG Edge) already computed cleanly in FBOs!
                    // Stage 3: Perceptual Color Quantization (user BANDS dial 2.5..7.0)
                    float bands = 2.5 + uStyleParams.y * 4.5;
                    float bandL = celBand(lum, bands);
                    vec3 qRgb = floor(smoothC * (bands + 2.0) + vec3(0.5)) / (bands + 2.0);
                    vec3 chrom = mix(smoothC * (bandL / max(lum, 0.025)), qRgb * (bandL / max(luma(qRgb), 0.025)), 0.28);
                    // Skin-tone protection keeps faces creamy & flattering while clothing/skies pop
                    float skinMask = smoothstep(0.03, 0.18, smoothC.r - smoothC.b) * smoothstep(-0.02, 0.14, smoothC.r - smoothC.g);
                    float satBoost = mix(1.06 + uStyleParams.w * 0.68, 1.04 + uStyleParams.w * 0.26, skinMask);
                    vec3 cel = mix(vec3(bandL), chrom, satBoost);

                    // Stage 4: Studio Cel Shading (cool indigo shadow planes + warm sunlit rim step + subtle shadow dots)
                    float shadowT = 1.0 - smoothstep(0.18, 0.44, bandL);
                    float highT = smoothstep(0.76, 0.92, bandL);
                    cel += vec3(-0.036 * shadowT, -0.012 * shadowT, 0.062 * shadowT);
                    cel += vec3(0.058 * highT, 0.044 * highT, 0.016 * highT);
                    float htWeight = smoothstep(0.46, 0.16, lum) * 0.18;
                    if (htWeight > 0.01) {
                        float dotDark = screenDot(vUv, clamp(0.65 - lum, 0.0, 1.0), pitch * 1.15);
                        cel *= (1.0 - dotDark * htWeight);
                    }

                    // Stage 5: Bold Coherent Ink Outline Rendering (user OUTLINE dial + bright-wall speckle gate for clean animation backgrounds)
                    float brightWallGate = smoothstep(0.62, 0.90, lum) * 0.11;
                    float inkTh = mix(0.38, 0.17, uStyleParams.z) + brightWallGate;
                    float ink = smoothstep(inkTh, inkTh + 0.15, edge) * clamp(0.35 + uStyleParams.z * 0.72, 0.0, 1.0);
                    styled = mix(clamp(cel, 0.0, 1.0), vec3(0.028, 0.032, 0.058), ink);
                } else if (uStyle == 2) {
                    // GRAPHIC NOVEL NOIR (Sin City / Mignola): Bold Ink Pools + Crisp Halftone Midtones + Coherent Ink
                    float ink = smoothstep(0.18, 0.34, edge);
                    float deepBlack = 1.0 - smoothstep(0.20, 0.30, lum);
                    float midZone = (1.0 - smoothstep(0.45, 0.62, lum)) * (1.0 - deepBlack);
                    float midDot = screenDot(vUv, clamp(0.75 - lum, 0.0, 1.0), pitch * 1.1);
                    float tone = mix(0.985, 0.56 - midDot * 0.24, midZone);
                    tone = mix(tone, 0.025, deepBlack);
                    tone = mix(tone, 0.02, ink);
                    float redAccent = smoothstep(0.22, 0.42, smoothC.r - max(smoothC.g, smoothC.b)) * (1.0 - deepBlack) * (1.0 - ink);
                    vec3 bwCol = vec3(tone * 0.985, tone * 0.988, tone);
                    styled = mix(bwCol, vec3(0.86, 0.08, 0.14) * (0.45 + 0.55 * tone), redAccent * 0.85);
                } else if (uStyle == 3) {
                    // MASTER JAPANESE MANGA INK <-> COMIC TINT <-> POP ART PRINT
                    // Crisp resolution-independent Ben-Day screentone dots + smooth shadow ramp (no hard black face blotches!) + clean wall outlines
                    float dialPitch = max(3.0, min(uTexSize.x, uTexSize.y) / mix(195.0, 88.0, uStyleParams.y));
                    float brightGate = smoothstep(0.58, 0.88, lum) * 0.12;
                    float inkTh = mix(0.32, 0.16, uStyleParams.z) + brightGate;
                    float ink = smoothstep(inkTh, inkTh + 0.15, edge);
                    float dotDensity = clamp(0.88 - lum * 1.12, 0.0, 0.88);
                    float dotDark = screenDot(vUv, dotDensity, dialPitch);
                    // Smooth 3-tier manga tone: clean bright paper -> progressive halftone dots -> deep India ink only in truest blacks
                    float toneMask = smoothstep(0.72, 0.54, lum);
                    float deepInk = 1.0 - smoothstep(0.045, 0.135, lum);
                    float dotPaper = mix(0.985, 0.14, dotDark * toneMask);
                    float paper = mix(dotPaper, 0.032, deepInk);
                    float finalV = mix(paper, 0.022, ink);
                    vec3 mangaCol = vec3(finalV * 0.992, finalV * 0.985, finalV * 0.968);

                    // Stage A (COLOR 1%..45%): Authentic natural-hue graphic novel tint with readable shaded faces (no neon cyan wall!)
                    vec3 natComic = clamp(mix(vec3(lum), smoothC, 1.28) * (0.46 + 0.62 * paper), 0.0, 1.0);
                    vec3 tintedManga = mix(natComic, vec3(0.024, 0.026, 0.048), ink);

                    // Stage B (COLOR 45%..100%): Full Lichtenstein / Warhol Pop Art color planes
                    float chroma = max(max(smoothC.r, smoothC.g), smoothC.b) - min(min(smoothC.r, smoothC.g), smoothC.b);
                    vec3 pop = lum > 0.78 ? vec3(0.99, 0.94, 0.38)
                             : (lum < 0.22 ? vec3(0.05, 0.08, 0.24)
                             : (chroma < 0.10 ? vec3(0.20, 0.75, 0.98)
                             : (smoothC.r >= smoothC.g && smoothC.r >= smoothC.b
                                 ? (smoothC.r > smoothC.g + 0.15 ? vec3(0.94, 0.14, 0.24) : vec3(0.99, 0.76, 0.58))
                                 : (smoothC.b >= smoothC.r && smoothC.b >= smoothC.g ? vec3(0.12, 0.40, 0.94) : vec3(0.06, 0.74, 0.52)))));
                    float benDay = screenDot(vUv, clamp(0.84 - lum * 0.74, 0.0, 1.0), dialPitch * 1.15);
                    vec3 popCol = mix(mix(pop, pop * 0.68, benDay * 0.75), vec3(0.022, 0.024, 0.045), ink);

                    float colDial = clamp(uStyleParams.w, 0.0, 1.0);
                    if (colDial <= 0.45) {
                        styled = mix(mangaCol, tintedManga, colDial / 0.45);
                    } else {
                        styled = mix(tintedManga, popCol, (colDial - 0.45) / 0.55);
                    }
                } else if (uStyle == 4) {
                    // POP ART PRINT (Lichtenstein / Warhol): Vibrant Screenprint Planes + Bold Ben-Day Dots + Thick Ink
                    float chroma = max(max(smoothC.r, smoothC.g), smoothC.b) - min(min(smoothC.r, smoothC.g), smoothC.b);
                    vec3 pop = lum > 0.77 ? vec3(0.99, 0.94, 0.38)
                             : (lum < 0.22 ? vec3(0.05, 0.08, 0.24)
                             : (chroma < 0.10 ? vec3(0.20, 0.75, 0.98)
                             : (smoothC.r >= smoothC.g && smoothC.r >= smoothC.b
                                 ? (smoothC.r > smoothC.g + 0.15 ? vec3(0.94, 0.14, 0.24) : vec3(0.99, 0.76, 0.58))
                                 : (smoothC.b >= smoothC.r && smoothC.b >= smoothC.g ? vec3(0.12, 0.40, 0.94) : vec3(0.06, 0.74, 0.52)))));
                    float benDay = screenDot(vUv, clamp(0.85 - lum * 0.75, 0.0, 1.0), pitch * 1.35);
                    vec3 shadedPop = mix(pop, pop * 0.68, benDay * 0.75);
                    float ink = smoothstep(0.18, 0.34, edge);
                    styled = mix(shadedPop, vec3(0.025, 0.025, 0.045), ink);
                } else if (uStyle == 5) {
                    // MINIMALIST STUDIO LINE ART: Ultra-Clean Coherent Ink Drawing on Warm Archival Paper
                    float ink = smoothstep(0.18, 0.34, edge);
                    styled = mix(vec3(0.988, 0.980, 0.958), vec3(0.045, 0.052, 0.075), ink);
                } else if (uStyle == 6) {
                    // EUROPEAN LIGNE CLAIRE (Tintin / Moebius): Luminous Flat Matte Planes + Uniform Hairline Ink
                    float bandL = celBand(lum, 3.0) * 0.78 + 0.19;
                    vec3 clean = mix(vec3(bandL), smoothC * (bandL / max(lum, 0.025)), 1.22);
                    float ink = smoothstep(0.18, 0.33, edge) * 0.95;
                    styled = mix(clamp(clean, 0.0, 1.0), vec3(0.065, 0.06, 0.052), ink);
                }

                gl_FragColor = vec4(mix(orig, styled, uIntensity), 1.0);
            }
        """

        // PILLAR 5: CINEMA VOLUMETRIC NATURE SUITE (1:1 with Live Preview — Sunbeams, Refractive Rain, 3-Depth Bokeh Snow, FBM Rolling Mist, Bioluminescent Fireflies & Rose Petals)
        private const val FS_NATURE_COMPOSITE = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vUv;
            uniform sampler2D uTexOrig;
            uniform int uNatureMode;
            uniform float uIntensity;
            uniform vec2 uTexSize;
            uniform float uSeed;
            uniform vec4 uStyleParams;

            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

            float nHash(vec2 p) {
                return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453);
            }

            vec2 nHash2(vec2 p) {
                return fract(sin(vec2(dot(p, vec2(127.1, 311.7)), dot(p, vec2(269.5, 183.3)))) * 43758.5453);
            }

            float nValue(vec2 p) {
                vec2 i = floor(p);
                vec2 f = fract(p);
                vec2 u = f * f * (3.0 - 2.0 * f);
                float a = nHash(i);
                float b = nHash(i + vec2(1.0, 0.0));
                float c = nHash(i + vec2(0.0, 1.0));
                float d = nHash(i + vec2(1.0, 1.0));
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

            void main() {
                vec3 orig = texture2D(uTexOrig, vUv).rgb;
                vec3 color = orig;
                float aInt = clamp(uIntensity, 0.0, 1.0);
                float p1 = uStyleParams.y;
                float p2 = uStyleParams.z;
                float p3 = uStyleParams.w;
                float asp = clamp(uTexSize.x / max(uTexSize.y, 1.0), 0.45, 2.2);
                float t = 14.5;
                vec2 sUv = vUv;
                float faceClear = smoothstep(0.11, 0.34, length((sUv - vec2(0.5, 0.44)) * vec2(1.15, 0.95)));

                if (uNatureMode == 1) {
                    // 1. MASTER GOLDEN-HOUR VOLUMETRIC SUNBEAMS: Multi-Shaft God Rays + Shadow-Gap Depth + In-Place Dust Sprinkle Control
                    vec2 src = vec2(0.06 + p1 * 0.88, -0.10);
                    vec2 d = (sUv - src) * vec2(asp, 1.0);
                    float ang = atan(d.y, d.x);
                    float dist = length(d);

                    float r1 = pow(0.5 + 0.5 * sin(ang * 10.5 + 0.4), 3.2);
                    float r2 = pow(0.5 + 0.5 * sin(ang * 19.0 - 1.3), 4.5);
                    float r3 = pow(0.5 + 0.5 * sin(ang * 31.0 + 2.1), 5.5);
                    float hazeTurb = 0.72 + 0.28 * nValue(vec2(ang * 5.0, dist * 3.4 - t * 0.12));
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

                    // 2-Layer fixed-grid backlit bokeh dust motes: DUST dial cleanly adds/removes sprinkles in place!
                    if (p3 > 0.01) {
                        vec2 mUv1 = vec2(sUv.x * asp, sUv.y) * 9.5 + vec2(t * 0.06, -t * 0.09);
                        vec2 mc1 = floor(mUv1);
                        vec2 mf1 = fract(mUv1);
                        vec2 j1 = nHash2(mc1 + vec2(4.1, 9.7));
                        float d1 = length(mf1 - (0.18 + j1 * 0.64));
                        float rSz1 = 0.055 + j1.x * 0.095;
                        float mote1 = smoothstep(rSz1, rSz1 * 0.18, d1) * step(0.96 - p3 * 0.44, nHash(mc1 + vec2(17.3, 2.9)));

                        vec2 mUv2 = vec2(sUv.x * asp, sUv.y) * 19.0 + vec2(-t * 0.04, -t * 0.14);
                        vec2 mc2 = floor(mUv2);
                        vec2 mf2 = fract(mUv2);
                        vec2 j2 = nHash2(mc2 + vec2(23.7, 5.3));
                        float d2 = length(mf2 - (0.16 + j2 * 0.68));
                        float rSz2 = 0.045 + j2.y * 0.065;
                        float mote2 = smoothstep(rSz2, rSz2 * 0.15, d2) * step(0.97 - p3 * 0.42, nHash(mc2 + vec2(8.1, 31.4)));

                        float beamBoost = 0.52 + clamp(shafts * 1.65 + solarCore, 0.0, 1.15);
                        float dustGain = clamp(0.42 + p3 * 0.68, 0.0, 1.0);
                        float dustGlow = (mote1 * 0.72 + mote2 * 0.58) * dustGain * beamBoost * aInt;
                        vec3 dustCol = mix(warmTint, vec3(1.0, 0.98, 0.86), 0.55);
                        outC = 1.0 - (1.0 - outC) * (1.0 - clamp(dustCol * dustGlow, 0.0, 0.86));
                        outC = mix(outC, clamp(outC + dustCol * 0.24, 0.0, 1.0), clamp(dustGlow * 0.55, 0.0, 0.6));
                    }
                    outC = outC / (vec3(1.0) + max(outC - vec3(0.90), vec3(0.0)) * 0.55);
                    color = clamp(outC, 0.0, 1.0);
                } else if (uNatureMode == 2) {
                    // 2. MASTER CINEMA MONSOON RAIN: Stable In-Place Sprinkle Count + Overcast Mood + Face-Clear Refractive Lens Droplets!
                    float slant = (p2 - 0.5) * 0.62;

                    float dropRim = 0.0;
                    float dropSpec = 0.0;
                    float dropShade = 0.0;
                    vec3 baseCol = color;
                    if (p3 > 0.01) {
                        vec2 dGrid = vec2(sUv.x * asp, sUv.y) * vec2(5.2, 5.2) + vec2(0.0, -t * 0.05);
                        vec2 dCell = floor(dGrid);
                        vec2 dF = fract(dGrid);
                        vec2 dj = nHash2(dCell + vec2(7.3, 14.9));
                        float dActive = step(0.97 - p3 * 0.52, nHash(dCell + vec2(3.1, 29.4)));
                        vec2 dCenter = 0.22 + dj * 0.56;
                        vec2 dp = dF - dCenter;
                        float tearY = dp.y * (dp.y < 0.0 ? 1.18 : 0.86);
                        float dRad = 0.10 + dj.x * 0.11;
                        float dDist = length(vec2(dp.x, tearY));
                        float inDrop = smoothstep(dRad, dRad * 0.72, dDist) * dActive * (0.28 + 0.72 * faceClear);
                        if (inDrop > 0.01) {
                            vec2 refrOff = -(dp / max(dRad, 0.01)) * 0.024 * inDrop * aInt;
                            vec3 refrCol = texture2D(uTexOrig, clamp(vUv + refrOff, 0.0, 1.0)).rgb;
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

                    // Fixed 3-depth streak grids: DENSITY (p1) smoothly adds/removes rain streaks in place!
                    float streakVal = 0.0;
                    if (p1 > 0.01) {
                        vec2 rUv1 = vec2((sUv.x - sUv.y * slant) * asp, sUv.y) * vec2(22.0, 4.8) - vec2(0.0, t * 4.4);
                        vec2 rc1 = floor(rUv1);
                        vec2 rf1 = fract(rUv1);
                        vec2 rj1 = nHash2(rc1 + vec2(2.7, 11.3));
                        float x1 = abs(rf1.x - (0.18 + rj1.x * 0.64));
                        float len1 = smoothstep(0.05, 0.34, rf1.y) * (1.0 - smoothstep(0.68, 0.96, rf1.y));
                        float s1 = smoothstep(0.085, 0.014, x1) * len1 * step(0.98 - p1 * 0.62, nHash(rc1 + vec2(15.1, 3.7)));

                        vec2 rUv2 = vec2((sUv.x - sUv.y * slant) * asp, sUv.y) * vec2(33.0, 6.8) - vec2(0.0, t * 3.1);
                        vec2 rc2 = floor(rUv2);
                        vec2 rf2 = fract(rUv2);
                        vec2 rj2 = nHash2(rc2 + vec2(19.3, 7.7));
                        float x2 = abs(rf2.x - (0.16 + rj2.x * 0.68));
                        float len2 = smoothstep(0.08, 0.38, rf2.y) * (1.0 - smoothstep(0.66, 0.94, rf2.y));
                        float s2 = smoothstep(0.095, 0.018, x2) * len2 * step(0.98 - p1 * 0.58, nHash(rc2 + vec2(27.9, 9.1)));

                        vec2 rUv3 = vec2((sUv.x - sUv.y * slant) * asp, sUv.y) * vec2(48.0, 9.6) - vec2(0.0, t * 2.1);
                        vec2 rc3 = floor(rUv3);
                        vec2 rf3 = fract(rUv3);
                        vec2 rj3 = nHash2(rc3 + vec2(41.2, 5.4));
                        float x3 = abs(rf3.x - (0.15 + rj3.x * 0.70));
                        float s3 = smoothstep(0.11, 0.025, x3) * smoothstep(0.10, 0.45, rf3.y) * (1.0 - smoothstep(0.62, 0.92, rf3.y)) * step(0.98 - p1 * 0.54, nHash(rc3 + vec2(8.3, 37.1)));

                        streakVal = clamp((s1 * 0.72 + s2 * 0.46 + s3 * 0.26) * aInt, 0.0, 0.95);
                    }
                    vec3 streakCol = vec3(0.84, 0.93, 1.0);
                    vec3 outR = mix(rainBase, vec3(0.92, 0.97, 1.0), streakVal * 0.56) + streakCol * (streakVal * 0.34);
                    outR = outR * (1.0 - dropShade * 0.26 * aInt) + vec3(0.95, 0.99, 1.0) * (dropSpec * 0.74 + dropRim * 0.30) * aInt;
                    color = clamp(outR, 0.0, 1.0);
                } else if (uNatureMode == 3) {
                    // 3. MASTER 3-DEPTH OPTICAL BOKEH SNOWFALL: Fixed-Grid In-Place Sprinkle Count + Face-Friendly Framing + Static Wind Slant!
                    float drift = (p3 - 0.5) * 0.85;
                    float sz = 0.055 + p1 * 0.135;

                    vec3 winterBase = mix(color, color * vec3(0.91, 0.95, 1.02) * 0.94, 0.24 * aInt);

                    float flk1 = 0.0;
                    float rim1 = 0.0;
                    float flk2 = 0.0;
                    float flk3 = 0.0;
                    if (p2 > 0.01) {
                        // Layer 1: Close foreground creamy bokeh flakes (softened around center face so eyes/nose stay crisp!)
                        vec2 pUv1 = vec2((sUv.x - sUv.y * drift * 0.35) * asp, sUv.y) * 5.2 + vec2(sin(sUv.y * 3.2 + t * 0.7) * 0.20, -t * 0.85);
                        vec2 c1 = floor(pUv1);
                        vec2 f1 = fract(pUv1);
                        vec2 j1 = nHash2(c1 + vec2(11.7, 3.3));
                        float r1 = sz * (1.10 + j1.y * 0.65);
                        float d1 = length(f1 - (0.20 + j1 * 0.60));
                        float h1 = step(0.97 - p2 * 0.48, nHash(c1 + vec2(21.1, 6.7))) * (0.18 + 0.82 * faceClear);
                        flk1 = smoothstep(r1 * 1.18, r1 * 0.28, d1) * h1;
                        rim1 = smoothstep(r1 * 1.24, r1 * 0.88, d1) * (1.0 - smoothstep(r1 * 0.90, r1 * 0.45, d1)) * h1;

                        // Layer 2: Midground crisp falling snowflakes (in-place sprinkle count!)
                        vec2 pUv2 = vec2((sUv.x - sUv.y * drift * 0.28) * asp, sUv.y) * 11.5 + vec2(cos(sUv.y * 4.5 + t * 0.9) * 0.22, -t * 1.18);
                        vec2 c2 = floor(pUv2);
                        vec2 f2 = fract(pUv2);
                        vec2 j2 = nHash2(c2 + vec2(31.7, 17.1));
                        float r2 = sz * (0.60 + j2.x * 0.48);
                        float d2 = length(f2 - (0.18 + j2 * 0.64));
                        flk2 = smoothstep(r2, r2 * 0.22, d2) * step(0.96 - p2 * 0.56, nHash(c2 + vec2(5.9, 29.3)));

                        // Layer 3: Distant fine winter flurry crystals
                        vec2 pUv3 = vec2((sUv.x - sUv.y * drift * 0.20) * asp, sUv.y) * 21.5 + vec2(sin(sUv.y * 6.0 - t * 0.6) * 0.18, -t * 0.68);
                        vec2 c3 = floor(pUv3);
                        vec2 f3 = fract(pUv3);
                        vec2 j3 = nHash2(c3 + vec2(47.3, 12.9));
                        float r3 = sz * (0.38 + j3.y * 0.34);
                        float d3 = length(f3 - (0.16 + j3 * 0.68));
                        flk3 = smoothstep(r3, r3 * 0.20, d3) * step(0.96 - p2 * 0.58, nHash(c3 + vec2(13.7, 41.1)));
                    }

                    float snowAlpha = clamp((flk1 * 0.72 + flk2 * 0.88 + flk3 * 0.54) * aInt, 0.0, 0.96);
                    vec3 snowCol = vec3(0.97, 0.99, 1.0);
                    vec3 outS = winterBase * (1.0 - rim1 * 0.14 * aInt);
                    outS = mix(outS, snowCol, snowAlpha * 0.78) + snowCol * (snowAlpha * 0.24);
                    color = clamp(outS, 0.0, 1.0);
                } else if (uNatureMode == 4) {
                    // 4. MASTER VOLUMETRIC ROLLING FBM MIST: Static WYSIWYG Organic Cloud Banks + Atmospheric Horizon Scatter
                    float fogLine = 1.0 - clamp(0.14 + p1 * 0.78, 0.14, 0.92);
                    float softSpan = 0.14 + p2 * 0.42;

                    float cloudA = nFbm(vec2(sUv.x * asp * 2.6 + t * 0.07, sUv.y * 3.1 - t * 0.03));
                    float cloudB = nFbm(vec2(sUv.x * asp * 4.8 - t * 0.05 + cloudA * 0.8, sUv.y * 5.2 + t * 0.02));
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
                } else if (uNatureMode == 5) {
                    // 5. MASTER BIOLUMINESCENT FIREFLIES & ROSE PETALS: Fixed-Grid In-Place Count Control + Face-Friendly Framing!
                    float orbRad = 0.065 + p2 * 0.135;
                    float petalBlend = clamp(p3, 0.0, 1.0);

                    vec3 twiTint = mix(vec3(0.86, 0.90, 1.02), vec3(0.98, 0.90, 0.95), petalBlend);
                    vec3 baseF = mix(color, pow(clamp(color, 0.0, 1.0), vec3(1.12)) * twiTint, 0.26 * aInt);

                    vec3 glowAcc = vec3(0.0);
                    vec3 petalColAcc = vec3(0.0);
                    float petalMaskAcc = 0.0;

                    if (p1 > 0.01) {
                        // Layer 1: Foreground dreamy fireflies / cupped rose petals (softened in center face zone)
                        vec2 g1 = vec2(sUv.x * asp, sUv.y) * 5.4 + vec2(sin(t * 0.38 + sUv.y * 2.8) * 0.26, cos(t * 0.32 + sUv.x * 2.4) * 0.22 - t * 0.14);
                        vec2 c1 = floor(g1);
                        vec2 f1 = fract(g1);
                        vec2 j1 = nHash2(c1 + vec2(9.1, 17.3));
                        float id1 = nHash(c1 + vec2(3.7, 25.1));
                        float active1 = step(0.96 - p1 * 0.54, id1);
                        vec2 pos1 = 0.22 + j1 * 0.56 + vec2(sin(t * 1.1 + id1 * 18.0), cos(t * 0.9 + id1 * 14.0)) * 0.08;
                        vec2 dp1 = f1 - pos1;
                        float pulse1 = 0.80 + 0.20 * sin(t * 2.4 + id1 * 24.0);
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
                                float rot1 = id1 * 6.283 + t * 0.7;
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

                        // Layer 2: Midground crisp twinkling fireflies / delicate sakura petals
                        vec2 g2 = vec2(sUv.x * asp, sUv.y) * 10.8 + vec2(cos(t * 0.45 + sUv.y * 3.8) * 0.22, sin(t * 0.40 + sUv.x * 3.2) * 0.20 - t * 0.20);
                        vec2 c2 = floor(g2);
                        vec2 f2 = fract(g2);
                        vec2 j2 = nHash2(c2 + vec2(27.4, 5.9));
                        float id2 = nHash(c2 + vec2(14.9, 39.2));
                        float active2 = step(0.96 - p1 * 0.58, id2);
                        vec2 pos2 = 0.20 + j2 * 0.60 + vec2(cos(t * 1.3 + id2 * 22.0), sin(t * 1.1 + id2 * 16.0)) * 0.07;
                        vec2 dp2 = f2 - pos2;
                        float pulse2 = 0.80 + 0.20 * sin(t * 3.1 + id2 * 31.0);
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
                                float rot2 = id2 * 6.283 - t * 0.9;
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

                gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
            }
        """
    }
}
