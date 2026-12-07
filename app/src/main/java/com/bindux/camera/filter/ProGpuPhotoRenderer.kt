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

        glReady = (progCopy != 0 && progFilmGrade != 0 && progOpticalComposite != 0 &&
            progArtComposite != 0 && progToonComposite != 0)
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
                    progFilmGrade, progOpticalComposite, progArtComposite, progToonComposite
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
        if (effInt <= 0.01f) return null
        val p0 = styleParams.getOrElse(0) { effInt }.coerceIn(0f, 1f)
        val p1 = styleParams.getOrElse(1) { 0.55f }.coerceIn(0f, 1f)
        val p2 = styleParams.getOrElse(2) { 0.60f }.coerceIn(0f, 1f)
        val p3 = styleParams.getOrElse(3) { 0.50f }.coerceIn(0f, 1f)
        val safeParams = floatArrayOf(p0, p1, p2, p3)
        val lower = effectId.lowercase(Locale.ROOT)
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
            "macro_focus", "prism_refraction", "vignette", "film_grain", "instant_leak",
            "vintage_super8", "super8_film", "film_16mm", "vhs_tape", "crt_monitor",
            // --- STUDIO BEAUTY ENGINE (Edge-Preserving Skin Bilateral + Softbox + Selective Makeup + Dewy Radiance) ---
            "beauty_skin_soft", "beauty_face_light", "beauty_makeup", "beauty_glow" ->
                renderProOptical(sourceBitmap, lower, effInt, subjectMaskBitmap, safeParams)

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
            runFlowDoGPass(texSharp, texTensor, fboA, w, h, stepScale = edgeScale)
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
            runSeparableBlurPass(texA, fboEdge, fboTensor, texEdge, w, h, radiusScale = 2.0f * baseScale)

            // 3. Main Surface Pass (Sharp Flow-Aligned Anisotropic Kuwahara OR Controlled Edge-Preserving Bilateral)
            if (needsPainterly) {
                val brushDial = if (effectId == "oil_canvas") (0.72f + styleParams[1] * 0.90f) else 1.0f
                val radius = when (effectId) {
                    "oil_canvas" -> 1.48f * baseScale * brushDial
                    "watercolor_wash" -> 1.40f * baseScale
                    "pastel_chalk" -> 1.30f * baseScale
                    else -> 1.25f * baseScale
                }
                // Pass 1: Bold crisp Flow-Aligned Anisotropic Kuwahara brushstrokes
                runAnisoKuwaharaPass(texSharp, texTensor, fboA, w, h, radius = radius)
                // Pass 2: Refined second Kuwahara sweep merges micro-blocks cleanly WITHOUT post-blur mush!
                runAnisoKuwaharaPass(texA, texTensor, fboB, w, h, radius = radius * 0.65f)
            } else if (needsBilateral) {
                val sp = when (effectId) {
                    "clay_vinyl_3d" -> 2.8f * baseScale
                    "charcoal_sketch" -> 1.85f * baseScale
                    "thermal_vision" -> 1.35f * baseScale
                    "woodcut_engraving" -> 1.45f * baseScale
                    else -> 1.65f * baseScale
                }
                val sc = when (effectId) {
                    "clay_vinyl_3d" -> 0.16f
                    "charcoal_sketch" -> 0.12f
                    "thermal_vision" -> 0.095f
                    else -> 0.11f
                }
                runBilateralPass(texSharp, fboA, w, h, 1f, 0f, sigmaSpace = sp, sigmaColor = sc)
                runBilateralPass(texA, fboB, w, h, 0f, 1f, sigmaSpace = sp, sigmaColor = sc)
                if (effectId == "clay_vinyl_3d") {
                    runBilateralPass(texB, fboA, w, h, 1f, 0f, sigmaSpace = sp * 0.85f, sigmaColor = sc)
                    runBilateralPass(texA, fboB, w, h, 0f, 1f, sigmaSpace = sp * 0.85f, sigmaColor = sc)
                }
            } else {
                runCopyPass(texSharp, fboB, w, h)
            }
            // texB = crisp painterly / smoothed base

            // 4. Coherent Flow-Guided Edge / Wet-Edge Contour Map computed from CRISP texSharp (never blurred out!)
            val edgeBoost = if (effectId == "charcoal_sketch") (0.85f + styleParams[1] * 0.50f) else 1.05f
            runFlowDoGPass(texSharp, texTensor, fboA, w, h, stepScale = edgeBoost * baseScale)
            runFlowSmoothPass(texA, texTensor, fboEdge, w, h, stepScale = 1.25f * baseScale)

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
            bindTex(2, texTensor, progArtComposite, "uTexTensor")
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
                else -> 0
            }

            var texAux = texOrig
            var texMask = texOrig
            var hasSubjectMask = 0f

            if (subjectMaskBitmap != null && !subjectMaskBitmap.isRecycled && (optMode == 3)) {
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
                    // Anamorphic Cinema Streak Extraction (honors THRESH p1, LENGTH p2, BLUE<->GOLD HUE p3)
                    val flareThresh = (0.90f - p1 * 0.28f).coerceIn(0.55f, 0.92f)
                    val lenScale = (0.55f + p2 * 1.05f)
                    val tintR = 0.25f + p3 * 1.15f
                    val tintG = 0.84f + p3 * 0.22f
                    val tintB = 1.40f - p3 * 1.05f
                    runHighlightExtractPass(texOrig, fboH1, bw, bh, threshold = flareThresh, tintR = tintR, tintG = tintG, tintB = tintB)
                    runDirectionalBlurPass(texH1, fboH2, bw, bh, 5.0f * lenScale, 0f)
                    runDirectionalBlurPass(texH2, fboH1, bw, bh, 11.0f * lenScale, 0f)
                    runDirectionalBlurPass(texH1, fboH2, bw, bh, 18.0f * lenScale, 0.35f)
                    texAux = texH2
                } else {
                    // Cinestill 800T / Super 8 Halation Pyramid (honors THRESH p1, SPREAD p2, MIST<->RED p3)
                    val haloThresh = if (optMode == 1) (0.86f - p1 * 0.30f).coerceIn(0.50f, 0.88f) else 0.70f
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
            } else if (optMode == 14 || optMode == 16 || optMode == 17) {
                // Edge-Preserving Skin Bilateral Pass for Studio Beauty (melts pores while preserving eyes/hair/lashes!)
                val (fboB1, texB1) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
                val (fboB2, texB2) = createFboTexture(w, h).also { fboIds.add(it.first); texIds.add(it.second) }
                val baseScale = (Math.min(w, h) / 960f).coerceIn(0.85f, 2.40f)
                val sp = (if (optMode == 14) (2.1f + p0 * 1.4f) else 1.8f) * baseScale
                val sc = if (optMode == 14) (0.095f + p0 * 0.055f) else 0.105f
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
                float rGb = smoothstep(0.03, 0.18, c.r - c.b);
                float rGg = smoothstep(-0.015, 0.14, c.r - c.g);
                float gGb = smoothstep(-0.02, 0.12, c.g - c.b);
                float lum = luma(c);
                float lumOk = smoothstep(0.14, 0.28, lum) * (1.0 - smoothstep(0.84, 0.96, lum));
                return clamp(rGb * rGg * gGb * lumOk, 0.0, 1.0);
            }

            float analogGrain(vec2 uv, float seed) {
                vec2 p = uv * uTexSize * 0.48;
                float n1 = fract(sin(dot(p + seed * 19.3, vec2(127.1, 311.7))) * 43758.5453);
                float n2 = fract(sin(dot(p * 0.54 - seed * 11.1, vec2(269.5, 183.3))) * 43758.5453);
                return (n1 * 0.62 + n2 * 0.38) - 0.5;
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

            void main() {
                vec3 orig = texture2D(uTexOrig, vUv).rgb;
                vec3 outC = orig;

                if (uOptMode == 1) {
                    // Cinestill 800T Real Highlight Halation Bloom (honors THRESH, SPREAD, MIST<->RED warmth)
                    vec3 halo = texture2D(uTexAux, vUv).rgb;
                    outC = 1.0 - (1.0 - orig) * (1.0 - clamp(halo * (1.35 * uIntensity), 0.0, 0.94));
                    vec3 warmTint = mix(vec3(0.10, 0.10, 0.11), vec3(0.20, 0.045, 0.012), uStyleParams.w);
                    outC = clamp(outC + halo * warmTint * uIntensity, 0.0, 1.0);
                } else if (uOptMode == 2) {
                    // Optical Anamorphic Lens Flare from real light sources (honors THRESH, LENGTH, BLUE<->GOLD hue)
                    vec3 streak = texture2D(uTexAux, vUv).rgb;
                    outC = 1.0 - (1.0 - orig) * (1.0 - clamp(streak * (1.55 * uIntensity), 0.0, 0.95));
                } else if (uOptMode == 3) {
                    // Portrait / Video Optical Disc Bokeh (MediaPipe Subject Mask aware + honors RADIUS p1, SOFT p2, GLOW p3)
                    float blurFactor;
                    if (uHasMask > 0.5) {
                        float subj = texture2D(uTexMask, vUv).a;
                        float edgeSoft = 0.25 + uStyleParams.z * 0.45;
                        blurFactor = smoothstep(0.68, max(0.08, 0.68 - edgeSoft), subj);
                    } else {
                        float focusR = 0.14 + uStyleParams.y * 0.26;
                        float feather = 0.18 + uStyleParams.z * 0.34;
                        float d = length((vUv - vec2(0.5, 0.44)) * vec2(1.0, 1.12));
                        blurFactor = smoothstep(focusR, focusR + feather, d);
                    }
                    float maxR = min(uTexSize.x, uTexSize.y) * 0.022 * uIntensity;
                    vec3 bokeh = specularDiscBokeh(vUv, maxR * blurFactor, uStyleParams.w);
                    outC = mix(orig, bokeh, clamp(blurFactor * uIntensity, 0.0, 1.0));
                } else if (uOptMode == 4) {
                    // Optical Tilt-Shift Miniature Lens (honors BAND p1, POS p2, ANGLE p3)
                    float ang = (uStyleParams.w - 0.5) * 1.5708;
                    vec2 p = vUv - vec2(0.5, clamp(uStyleParams.z, 0.15, 0.85));
                    float bandDist = abs(p.y * cos(ang) - p.x * sin(ang));
                    float halfBand = 0.06 + uStyleParams.y * 0.18;
                    float blurFactor = smoothstep(halfBand, halfBand + 0.22, bandDist);
                    float maxR = min(uTexSize.x, uTexSize.y) * 0.020 * uIntensity;
                    vec3 bokeh = specularDiscBokeh(vUv, maxR * blurFactor, 0.55);
                    vec3 blended = mix(orig, bokeh, blurFactor);
                    float lg = luma(blended);
                    outC = clamp(mix(vec3(lg), blended, 1.0 + 0.22 * uIntensity), 0.0, 1.0);
                } else if (uOptMode == 5) {
                    // Real Corner-Weighted Radial Prism Dispersion (honors SPLIT p1, AXIS p2, RAINBOW p3)
                    vec2 d = vUv - 0.5;
                    float rad = length(d);
                    float axisAng = (uStyleParams.z - 0.5) * 3.14159;
                    vec2 axisVec = vec2(cos(axisAng), sin(axisAng));
                    vec2 dir = mix(d, axisVec * (0.28 + rad * 0.75), 0.55) * ((0.012 + uStyleParams.y * 0.032) * uIntensity * (0.35 + rad * 1.4));
                    float r = texture2D(uTexOrig, clamp(vUv + dir * 1.15, 0.0, 1.0)).r;
                    float y = texture2D(uTexOrig, clamp(vUv + dir * 0.55, 0.0, 1.0)).r * 0.35 +
                              texture2D(uTexOrig, clamp(vUv + dir * 0.55, 0.0, 1.0)).g * 0.65;
                    float g = texture2D(uTexOrig, vUv).g;
                    float c = texture2D(uTexOrig, clamp(vUv - dir * 0.55, 0.0, 1.0)).g * 0.5 +
                              texture2D(uTexOrig, clamp(vUv - dir * 0.55, 0.0, 1.0)).b * 0.5;
                    float b = texture2D(uTexOrig, clamp(vUv - dir * 1.15, 0.0, 1.0)).b;
                    vec3 spec = vec3(r * 0.78 + y * 0.22, g * 0.72 + y * 0.14 + c * 0.14, b * 0.78 + c * 0.22);
                    float rainbowLift = 0.06 + uStyleParams.w * 0.22;
                    vec3 prismSheen = vec3(0.5 + 0.5 * sin(rad * 14.0), 0.5 + 0.5 * sin(rad * 14.0 + 2.1), 0.5 + 0.5 * sin(rad * 14.0 + 4.2));
                    outC = clamp(spec * 1.04 + prismSheen * smoothstep(0.24, 0.68, rad) * rainbowLift * uIntensity, 0.0, 1.0);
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
                    // Authentic Super 8mm Vintage Film (Left Sprocket Strip + Moody Kodachrome + Dust Motes + Vertical Scratch + Warm Leak!)
                    vec3 halo = texture2D(uTexAux, vUv).rgb;
                    vec3 c = orig;
                    float l = luma(c);
                    // Moody Kodachrome 8mm film contrast (rich deep shadows, warm amber midtones — never washed out!)
                    c = mix(vec3(l), c, 1.0 - 0.28 * uIntensity);
                    c = clamp((c - 0.48) * (1.0 + 0.28 * uIntensity) + 0.44, 0.0, 1.0);
                    float expMod = mix(0.84, 0.98, uStyleParams.w);
                    c = clamp(c * vec3(1.08, 0.98, 0.78) * expMod + vec3(0.022, 0.012, -0.015) * uIntensity, 0.0, 1.0);
                    c = 1.0 - (1.0 - c) * (1.0 - clamp(halo * (0.38 * uIntensity), 0.0, 0.42));
                    // Subtle warm corner film burn
                    float leak = exp(-length((vUv - vec2(0.94, 0.14)) * vec2(1.45, 1.05)) * 2.9) * 0.36 * uIntensity;
                    c = clamp(c + vec3(1.0, 0.46, 0.14) * leak, 0.0, 1.0);
                    // Projector lens vignette
                    vec2 vd = (vUv - 0.5) * 1.48;
                    float vig = clamp(1.0 - dot(vd, vd) * 0.62, 0.22, 1.0);
                    c *= mix(1.0, vig, 0.82 * uIntensity);
                    // Resolution-independent film grain + floating white dust specks + organic vertical projector scratch
                    float gCell = fract(sin(dot(floor(vUv * vec2(260.0, 340.0)) + uSeed * 17.0, vec2(127.1, 311.7))) * 43758.5453);
                    float grain = (gCell - 0.5) * (0.10 + uStyleParams.z * 0.16) * uIntensity;
                    vec2 dustGrid = vUv * vec2(32.0, 44.0);
                    vec2 dustCell = floor(dustGrid);
                    vec2 dustF = fract(dustGrid) - 0.5;
                    float dRand = fract(sin(dot(dustCell + vec2(uSeed * 31.0, uSeed * 19.0), vec2(127.1, 311.7))) * 43758.5453);
                    float dustSpot = step(0.965 - uStyleParams.z * 0.045, dRand) * (1.0 - smoothstep(0.04, 0.18, length(dustF))) * (0.45 + uStyleParams.z * 0.55) * uIntensity;
                    float scratchX = abs(vUv.x - (0.32 + fract(uSeed * 7.3) * 0.42));
                    float scratchLine = (1.0 - smoothstep(0.0, 0.0022, scratchX)) * uStyleParams.z * 0.36 * uIntensity;
                    c = clamp(c + vec3(grain) + vec3(0.98, 0.94, 0.84) * (dustSpot * 0.65 + scratchLine), 0.0, 1.0);
                    // Iconic 8mm Left Black Film Rail + Crisp Cream Sprocket Perforations + Right Gate Rail (honors GATE p1)
                    float gateOn = smoothstep(0.05, 0.25, uStyleParams.y) * uIntensity;
                    float railW = 0.058 * (0.65 + uStyleParams.y * 0.45);
                    if (gateOn > 0.01 && vUv.x < railW) {
                        vec3 railCol = vec3(0.025, 0.025, 0.032);
                        float spY = fract(vUv.y * 9.0 + 0.15);
                        float inSpX = step(railW * 0.22, vUv.x) * step(vUv.x, railW * 0.78);
                        float inSpY = step(0.32, spY) * step(spY, 0.68);
                        vec2 spD = abs(vec2((vUv.x - railW * 0.5) / max(railW * 0.28, 0.001), (spY - 0.5) / 0.18)) - vec2(0.75, 0.72);
                        float spRound = 1.0 - smoothstep(0.0, 0.18, length(max(spD, 0.0)) - 0.15);
                        float hole = clamp(inSpX * inSpY + spRound * 0.9, 0.0, 1.0);
                        vec3 stripCol = mix(railCol, vec3(0.95, 0.92, 0.84), hole * 0.90);
                        c = mix(c, stripCol, gateOn);
                    } else if (gateOn > 0.01 && vUv.x > 1.0 - railW * 0.32) {
                        c = mix(c, vec3(0.025, 0.025, 0.032), gateOn);
                    }
                    // Rounded inner film gate corners
                    vec2 q = abs(vec2((vUv.x - railW * 0.45) / max(1.0 - railW * 0.75, 0.5), vUv.y) - 0.5) - vec2(0.455, 0.465);
                    float gateDist = length(max(q, 0.0)) - 0.032;
                    float gateMask = 1.0 - smoothstep(0.0, 0.010, gateDist) * gateOn;
                    outC = c * gateMask;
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
                    // Analog 90s VHS Tape (True Horizontal R/B Chroma Bleed + Crisp 240-line Scanlines + White Tracking Bars & Tape Tear!)
                    float bleedAmt = (0.005 + uStyleParams.y * 0.022) * uIntensity;
                    float trackCenter = 0.24 + fract(uSeed * 3.7) * 0.46;
                    float trackBand1 = exp(-pow((vUv.y - trackCenter) / 0.026, 2.0)) * (0.28 + uStyleParams.z * 0.72) * uIntensity;
                    float trackBand2 = exp(-pow((vUv.y - 0.94) / 0.018, 2.0)) * (0.35 + uStyleParams.z * 0.65) * uIntensity;
                    float lineRow = floor(vUv.y * 220.0);
                    float rowRand = fract(sin(lineRow * 91.7 + uSeed * 41.0) * 43758.5453);
                    float tearWave = (rowRand - 0.5) * (0.003 + (trackBand1 + trackBand2) * 0.026) * uIntensity;
                    vec2 u = clamp(vUv + vec2(tearWave, 0.0), 0.0, 1.0);
                    // Authentic Red-left / Cyan-Blue-right analog chroma bleed (exact VHS color fringing!)
                    float rShift = texture2D(uTexOrig, clamp(u + vec2(-bleedAmt, 0.0), 0.0, 1.0)).r;
                    float gBase  = texture2D(uTexOrig, u).g;
                    float bShift = texture2D(uTexOrig, clamp(u + vec2( bleedAmt, 0.0), 0.0, 1.0)).b;
                    vec3 chromaRgb = vec3(rShift, gBase, bShift);
                    // Soft magnetic-tape glow (SOFT dial p3)
                    vec3 softTap = (texture2D(uTexOrig, clamp(u - vec2(bleedAmt * 0.55, 0.0), 0.0, 1.0)).rgb +
                                    texture2D(uTexOrig, clamp(u + vec2(bleedAmt * 0.55, 0.0), 0.0, 1.0)).rgb) * 0.5;
                    vec3 vhs = mix(chromaRgb, mix(chromaRgb, softTap, 0.55) + vec3(0.03, 0.025, 0.035), uStyleParams.w * 0.65 * uIntensity);
                    // Resolution-independent 240-line VHS scanlines (always crisp & visible on 12MP–50MP photos!)
                    float scan = 1.0 - (0.14 * uIntensity) * (0.5 + 0.5 * sin(vUv.y * 620.0));
                    // Horizontal white VHS static snow dashes inside tracking bars + subtle frame snow
                    float snowDash = step(0.76 - uStyleParams.z * 0.24, fract(sin(dot(floor(vec2(vUv.x * 46.0, vUv.y * 220.0)) + uSeed * 23.0, vec2(127.1, 311.7))) * 43758.5453));
                    float snowStr = (trackBand1 * (0.38 + snowDash * 0.72) + trackBand2 * (0.42 + snowDash * 0.85));
                    float tapeNoise = (fract(sin(dot(floor(vUv * vec2(320.0, 240.0)) + uSeed * 13.0, vec2(269.5, 183.3))) * 43758.5453) - 0.5) * 0.08 * uIntensity;
                    outC = clamp(vhs * scan + vec3(snowStr * 0.58 + tapeNoise), 0.0, 1.0);
                } else if (uOptMode == 11) {
                    // Retro Phosphor CRT TV Monitor (Bold Visible Scanlines + RGB Trinitron Aperture Grille + Curved Glass Bezel!)
                    vec2 dc = vUv - 0.5;
                    float curveAmt = (0.14 + uStyleParams.z * 0.34) * uIntensity;
                    vec2 curved = vUv + dc * dot(dc, dc) * curveAmt;
                    if (curved.x < 0.012 || curved.x > 0.988 || curved.y < 0.012 || curved.y > 0.988) {
                        outC = vec3(0.015, 0.020, 0.032);
                    } else {
                        // Subtle CRT electron-beam R/B convergence offset at edges
                        float conv = dot(dc, dc) * 0.008 * uIntensity;
                        float rC = texture2D(uTexOrig, clamp(curved + vec2(conv, 0.0), 0.0, 1.0)).r;
                        float gC = texture2D(uTexOrig, curved).g;
                        float bC = texture2D(uTexOrig, clamp(curved - vec2(conv, 0.0), 0.0, 1.0)).b;
                        vec3 c = vec3(rC, gC, bC);
                        // Bold resolution-independent horizontal CRT scanlines (~165 lines across height -> razor-crisp on gallery photos!)
                        float scanDepth = (0.18 + uStyleParams.y * 0.42) * uIntensity;
                        float scan = 1.0 - scanDepth * (0.5 + 0.5 * sin(curved.y * 1040.0));
                        // Visible vertical RGB Trinitron phosphor triad stripes (~175 triads across width!)
                        float triadX = curved.x * 1100.0;
                        float rMask = 0.72 + 0.42 * (0.5 + 0.5 * sin(triadX));
                        float gMask = 0.72 + 0.42 * (0.5 + 0.5 * sin(triadX + 2.0944));
                        float bMask = 0.72 + 0.42 * (0.5 + 0.5 * sin(triadX + 4.1888));
                        vec3 phosphorMask = mix(vec3(1.0), vec3(rMask, gMask, bMask), (0.38 + uStyleParams.w * 0.52) * uIntensity);
                        // Cathode glass vignette + subtle cyan-green phosphor lift
                        float vig = clamp(1.08 - dot(dc, dc) * 2.15, 0.14, 1.0);
                        vec3 glowBoost = c * vec3(1.02, 1.0 + uStyleParams.w * 0.14 * uIntensity, 1.04) * (1.06 + uStyleParams.w * 0.16 * uIntensity);
                        vec3 tube = glowBoost * phosphorMask * scan * mix(1.0, vig, 0.90 * uIntensity);
                        // Rounded TV glass tube inner bezel shadow
                        vec2 q = abs(curved - 0.5) - vec2(0.44, 0.44);
                        float bezel = 1.0 - smoothstep(0.0, 0.045, length(max(q, 0.0)) - 0.025) * uIntensity;
                        outC = clamp(tube * bezel, 0.0, 1.0);
                    }
                } else if (uOptMode == 12) {
                    // Macro Lens Optics: Razor-sharp micro-clarity core + creamy radial macro falloff
                    float coreR = 0.16 + uStyleParams.y * 0.24;
                    float falloff = 0.16 + uStyleParams.z * 0.30;
                    float d = length(vUv - vec2(0.5, 0.5));
                    float blurFactor = smoothstep(coreR, coreR + falloff, d);
                    float maxR = min(uTexSize.x, uTexSize.y) * 0.018 * uIntensity;
                    vec3 bokeh = specularDiscBokeh(vUv, maxR * blurFactor, 0.65);
                    vec2 inv = 1.0 / uTexSize;
                    vec3 blurN = (texture2D(uTexOrig, clamp(vUv + vec2(inv.x * 1.5, 0.0), 0.0, 1.0)).rgb +
                                  texture2D(uTexOrig, clamp(vUv - vec2(inv.x * 1.5, 0.0), 0.0, 1.0)).rgb +
                                  texture2D(uTexOrig, clamp(vUv + vec2(0.0, inv.y * 1.5), 0.0, 1.0)).rgb +
                                  texture2D(uTexOrig, clamp(vUv - vec2(0.0, inv.y * 1.5), 0.0, 1.0)).rgb) * 0.25;
                    vec3 crispCore = clamp(orig + (orig - blurN) * (0.45 + uStyleParams.w * 0.85) * uIntensity, 0.0, 1.0);
                    outC = mix(crispCore, bokeh, clamp(blurFactor * uIntensity, 0.0, 1.0));
                } else if (uOptMode == 13) {
                    // Instant Analog Film Leak (honors INTENSE p0, LEAK p1, AMBER<->ROSE p2, FRAME p3)
                    float edgeBurn = exp(-length((vUv - vec2(0.06, 0.38)) * vec2(1.5, 0.9)) * (3.1 - uStyleParams.y * 1.5));
                    float edgeBurn2 = exp(-length((vUv - vec2(0.95, 0.72)) * vec2(1.7, 1.1)) * (3.4 - uStyleParams.y * 1.4)) * 0.62;
                    vec3 leakHue = mix(vec3(1.0, 0.52, 0.16), vec3(1.0, 0.34, 0.56), uStyleParams.z);
                    vec3 leaked = 1.0 - (1.0 - orig) * (1.0 - clamp(leakHue * (edgeBurn + edgeBurn2) * uIntensity * (0.65 + uStyleParams.y * 0.55), 0.0, 0.92));
                    if (uStyleParams.w > 0.12) {
                        float bw = 0.028 * uStyleParams.w;
                        float inBorder = step(vUv.x, bw) + step(1.0 - bw, vUv.x) + step(vUv.y, bw) + step(1.0 - bw, vUv.y);
                        leaked = mix(leaked, vec3(0.97, 0.955, 0.915), clamp(inBorder, 0.0, 1.0) * min(0.92, uStyleParams.w * 1.1));
                    }
                    outC = clamp(leaked, 0.0, 1.0);
                } else if (uOptMode == 14) {
                    // BEAUTY 1: Skin-Masked Edge-Preserving Bilateral Smooth + Tone Even + Eye Clarity
                    vec3 smoothC = texture2D(uTexAux, vUv).rgb;
                    float sm = skinMaskOf(orig);
                    vec3 skinMix = mix(orig, smoothC, sm * uIntensity * (0.55 + uStyleParams.y * 0.35));
                    // Subtle warm porcelain lift on skin only
                    skinMix = mix(skinMix, clamp(skinMix * vec3(1.03, 1.015, 0.995) + vec3(0.024 * uStyleParams.z), 0.0, 1.0), sm * uIntensity * 0.65);
                    // Preserve & crisp non-skin micro-details (eyes, lashes, eyebrows, hair)
                    vec3 detail = orig - smoothC;
                    outC = clamp(skinMix + detail * (1.0 - sm * 0.82) * (0.28 + uStyleParams.w * 0.55) * uIntensity, 0.0, 1.0);
                } else if (uOptMode == 15) {
                    // BEAUTY 2: Studio Softbox Face Light (BRIGHT p0, WARMTH p1, SHADOW FILL p2, SPARKLE p3)
                    float d = length((vUv - vec2(0.5, 0.42)) * vec2(1.0, 1.15));
                    float falloff = exp(-d * d * 2.8);
                    float lum = luma(orig);
                    vec3 keyTint = mix(vec3(0.96, 0.98, 1.04), vec3(1.05, 1.01, 0.94), uStyleParams.y);
                    float fillBoost = (1.0 - smoothstep(0.12, 0.58, lum)) * uStyleParams.z * 0.20 * falloff * uIntensity;
                    vec3 lit = orig * mix(vec3(1.0), keyTint * (1.0 + 0.16 * uIntensity), falloff) + vec3(fillBoost);
                    float catchSpk = smoothstep(0.76, 0.96, lum) * falloff * uStyleParams.w * 0.18 * uIntensity;
                    outC = clamp(lit + vec3(catchSpk), 0.0, 1.0);
                } else if (uOptMode == 16) {
                    // BEAUTY 3: Editorial Makeup (LIP TINT p0, ROSE<->BERRY p1, BLUSH p2, EYE DEFINE p3)
                    vec3 smoothC = texture2D(uTexAux, vUv).rgb;
                    float sm = skinMaskOf(orig);
                    vec3 c = mix(orig, smoothC, sm * uIntensity * 0.38);
                    // Selective lip hue (natural warm pink/red mucosa region)
                    float lipScore = smoothstep(0.08, 0.24, orig.r - orig.g) * smoothstep(0.05, 0.20, orig.r - orig.b) *
                                     smoothstep(0.18, 0.40, orig.r) * (1.0 - smoothstep(0.74, 0.90, luma(orig)));
                    vec3 lipHue = mix(vec3(0.94, 0.34, 0.46), vec3(0.68, 0.14, 0.32), uStyleParams.y);
                    c = mix(c, mix(c, lipHue * (0.45 + 0.72 * luma(c)), 0.72), lipScore * uIntensity * 0.65);
                    // Soft cheek blush glow on upper-center skin
                    float cheekZone = exp(-length((vUv - vec2(0.5, 0.46)) * vec2(1.4, 1.6)) * 2.4) * sm;
                    c = mix(c, clamp(c * vec3(1.06, 0.95, 0.97) + vec3(0.04, 0.005, 0.015), 0.0, 1.0), cheekZone * uStyleParams.z * uIntensity * 0.55);
                    // Crisp eye & lash micro-contrast
                    vec3 detail = orig - smoothC;
                    c = clamp(c + detail * (1.0 - sm * 0.75) * (0.35 + uStyleParams.w * 0.75) * uIntensity, 0.0, 1.0);
                    outC = c;
                } else if (uOptMode == 17) {
                    // BEAUTY 4: Editorial Dewy Radiance & Sculpt (GLOW p0, CONTOUR p1, CHEEK HI p2, DEWY p3)
                    vec3 smoothC = texture2D(uTexAux, vUv).rgb;
                    float sm = skinMaskOf(orig);
                    float lum = luma(orig);
                    vec3 c = mix(orig, smoothC, sm * uIntensity * 0.42);
                    // Warm dewy specular highlight sheen on skin cheekbones
                    float dewySpec = smoothstep(0.52, 0.88, lum) * sm * (0.14 + uStyleParams.w * 0.24) * uIntensity;
                    float cheekZone = exp(-length((vUv - vec2(0.5, 0.44)) * vec2(1.2, 1.4)) * 2.1);
                    c = clamp(c + vec3(1.0, 0.94, 0.86) * (dewySpec + cheekZone * sm * uStyleParams.z * 0.10 * uIntensity), 0.0, 1.0);
                    // Subtle edge contour sculpt
                    float rim = smoothstep(0.28, 0.72, length(vUv - vec2(0.5, 0.45)));
                    c *= (1.0 - rim * uStyleParams.y * 0.16 * uIntensity);
                    outC = clamp(c, 0.0, 1.0);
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
                    // MASTER OIL <-> WATERCOLOR: Sharp Flow-Aligned Kuwahara + Zero-Haze 3D Impasto Relief / Wet-Edge Wash
                    float canvasGain = 0.40 + uStyleParams.z * 1.15;
                    vec2 eps = invSize * (1.8 + uStyleParams.y * 1.6);
                    float lL = luma(texture2D(uTexPaint, clamp(vUv - vec2(eps.x, 0.0), 0.0, 1.0)).rgb);
                    float lR = luma(texture2D(uTexPaint, clamp(vUv + vec2(eps.x, 0.0), 0.0, 1.0)).rgb);
                    float lU = luma(texture2D(uTexPaint, clamp(vUv - vec2(0.0, eps.y), 0.0, 1.0)).rgb);
                    float lD = luma(texture2D(uTexPaint, clamp(vUv + vec2(0.0, eps.y), 0.0, 1.0)).rgb);
                    float gradMag = length(vec2(lL - lR, lU - lD));
                    float shortS = max(min(uTexSize.x, uTexSize.y), 1.0);
                    vec2 normUv = vUv * (uTexSize / shortS);
                    float bristle = sin((normUv.x * 260.0 + normUv.y * 220.0) + sin((normUv.x - normUv.y) * 58.0) * 1.9) * (0.016 * canvasGain);
                    float linen = (sin(normUv.x * 340.0) * 0.5 + sin(normUv.y * 340.0) * 0.5) * (0.014 * canvasGain);
                    vec3 bumpN = normalize(vec3((lL - lR) * (4.2 * canvasGain), (lU - lD) * (4.2 * canvasGain), 0.65));
                    vec3 lightDir = normalize(vec3(-0.48, -0.58, 0.66));
                    vec3 halfDir = normalize(lightDir + vec3(0.0, 0.0, 1.0));
                    // Subtract flat-surface baseline lightDir.z -> ZERO milky fog on shadows/flat skin, crisp ridge highlights + shadow troughs!
                    float impastoDiff = (dot(bumpN, lightDir) - lightDir.z) * (0.36 * canvasGain);
                    float impastoSpec = pow(max(0.0, dot(bumpN, halfDir)), 28.0) * smoothstep(0.014, 0.085, gradMag) * (0.28 * canvasGain);
                    float crispEdge = smoothstep(0.18, 0.46, edge) * 0.16;
                    vec3 richOil = mix(vec3(pLum), paint, 1.40);
                    richOil = clamp(richOil * vec3(1.02, 1.005, 0.965) * (1.0 - crispEdge) + vec3(clamp(impastoDiff + impastoSpec + bristle + linen, -0.12, 0.14)), 0.0, 1.0);

                    // Translucent Wet-on-Wet Watercolor blend controlled by 4th dial (OIL <-> WATER) — rich pigment, no milky washout
                    float paperBleach = smoothstep(0.80, 0.98, pLum) * 0.52;
                    vec3 paperCol = vec3(0.982, 0.972, 0.942);
                    vec3 vividPigment = clamp(mix(vec3(pLum), paint, 1.48) * 1.02, 0.0, 1.0);
                    float wetEdgePool = smoothstep(0.16, 0.44, edge);
                    vec3 pooled = vividPigment * (1.0 - wetEdgePool * 0.30) - vec3(0.020, 0.014, 0.005) * wetEdgePool;
                    float granulation = paperTooth(vUv) * (0.044 * canvasGain * (1.0 - paperBleach * 0.65));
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
                    // MASTER CHARCOAL PENCIL <-> FOUNTAIN INK: Crisp Diagonal 45/-45 Cross-Hatching + Razor-Sharp Facial Lines
                    float oLum = luma(orig);
                    float invBlur = 1.0 - clamp(pLum, 0.02, 0.98);
                    float dodge = clamp(oLum / max(1.0 - invBlur * 0.88, 0.075), 0.0, 1.0);
                    float shortSide = max(min(uTexSize.x, uTexSize.y), 1.0);
                    vec2 aUv = vUv * (uTexSize / shortSide);
                    float h1 = 0.5 + 0.5 * sin((aUv.x + aUv.y) * 440.0);
                    float h2 = 0.5 + 0.5 * sin((aUv.x - aUv.y) * 440.0);
                    float midShadow = (1.0 - smoothstep(0.24, 0.66, pLum)) * (0.28 + 0.52 * h1);
                    float deepShadow = (1.0 - smoothstep(0.06, 0.36, pLum)) * (0.38 + 0.54 * h2);
                    float inkTh = mix(0.28, 0.11, uStyleParams.y);
                    float stroke = smoothstep(inkTh, inkTh + 0.18, edge) * (0.72 + uStyleParams.y * 0.28);
                    float tooth = paperTooth(vUv) * (0.025 + uStyleParams.z * 0.075);
                    float graphite = clamp(dodge * (1.0 - max(midShadow * 0.62, deepShadow * 0.80)) * (1.0 - stroke * 0.88), 0.04, 0.99);
                    vec3 paperTint = vec3(0.976, 0.964, 0.934);
                    vec3 charcoalCol = clamp(paperTint * graphite + vec3(tooth), 0.03, 0.98);

                    // Crisp Fountain Pen & Ink morph via 4th dial (PENCIL <-> INK)
                    float hatch1 = smoothstep(0.54, 0.86, h1);
                    float hatch2 = smoothstep(0.56, 0.88, h2);
                    float inkH = max(stroke, max((1.0 - smoothstep(0.22, 0.48, pLum)) * hatch1 * 0.82, (1.0 - smoothstep(0.08, 0.26, pLum)) * max(hatch2, 0.80)));
                    vec3 inkCol = mix(paperTint + vec3(tooth * 0.5), vec3(0.035, 0.040, 0.065), clamp(inkH, 0.0, 1.0));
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
                    // WOODCUT ENGRAVING <-> CYANOTYPE SUN PRINT (Bold Sweeping Horizontal Linocut Waves!)
                    float freq = 240.0 + uStyleParams.y * 360.0;
                    float wave = 0.5 + 0.5 * sin(vUv.y * freq + sin(vUv.x * 36.0) * 2.2);
                    float conLum = clamp((pLum - 0.5) * (0.85 + uStyleParams.z * 0.75) + 0.5, 0.0, 1.0);
                    float carve = smoothstep(conLum - 0.14, conLum + 0.14, wave);
                    float borderInk = smoothstep(0.16, 0.36, edge);
                    float ink = (conLum < 0.14) ? 1.0 : ((conLum > 0.88) ? borderInk : max(borderInk, carve));
                    vec3 ragPaper = vec3(0.965, 0.937, 0.878) + vec3(paperTooth(vUv) * 0.025);
                    vec3 woodCol = mix(ragPaper, vec3(0.055, 0.045, 0.040), ink);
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
                    // NEON CYBER EDGE: Coherent Flow Glow Lines (honors SENSE p1, NEON HUE p2, NIGHT DIM p3)
                    float edgeTh = mix(0.26, 0.09, uStyleParams.y);
                    float core = smoothstep(edgeTh, edgeTh + 0.20, edge);
                    float halo = smoothstep(max(0.02, edgeTh - 0.08), edgeTh + 0.18, edge) * 0.58;
                    float h = uStyleParams.z;
                    vec3 cA = h < 0.33 ? vec3(0.04, 0.94, 1.0) : (h < 0.66 ? vec3(1.0, 0.16, 0.84) : vec3(0.35, 1.0, 0.35));
                    vec3 cB = h < 0.33 ? vec3(1.0, 0.16, 0.84) : (h < 0.66 ? vec3(1.0, 0.72, 0.12) : vec3(0.10, 0.85, 1.0));
                    vec3 neonCol = mix(cA, cB, clamp(vUv.x * 0.6 + vUv.y * 0.4, 0.0, 1.0));
                    float bgKeep = mix(0.55, 0.10, uStyleParams.w);
                    styled = clamp(paint * bgKeep + vec3(0.015, 0.02, 0.055) * uStyleParams.w + neonCol * (core * 1.18 + halo * 0.48), 0.0, 1.0);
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

                    // Stage 5: Bold Coherent Ink Outline Rendering (user OUTLINE dial)
                    float inkTh = mix(0.36, 0.14, uStyleParams.z);
                    float ink = smoothstep(inkTh, inkTh + 0.16, edge) * clamp(0.35 + uStyleParams.z * 0.72, 0.0, 1.0);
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
                    // Crisp resolution-independent Ben-Day screentone dots matching live preview density!
                    float dialPitch = max(3.0, min(uTexSize.x, uTexSize.y) / mix(195.0, 88.0, uStyleParams.y));
                    float inkTh = mix(0.28, 0.11, uStyleParams.z);
                    float ink = smoothstep(inkTh, inkTh + 0.15, edge);
                    float dotDark = screenDot(vUv, clamp(0.92 - lum * 1.15, 0.0, 1.0), dialPitch);
                    float paper = 0.985;
                    if (lum < 0.20) {
                        paper = 0.032;
                    } else if (lum < 0.68) {
                        paper = mix(0.985, 0.08, dotDark);
                    }
                    float finalV = mix(paper, 0.020, ink);
                    vec3 mangaCol = vec3(finalV * 0.992, finalV * 0.985, finalV * 0.968);

                    // Stage A (COLOR 1%..45%): Authentic natural-hue graphic novel tint (no neon cyan wall at COLOR 25%!)
                    vec3 natComic = clamp(mix(vec3(lum), smoothC, 1.25) * (0.42 + 0.65 * paper), 0.0, 1.0);
                    vec3 tintedManga = mix(natComic, vec3(0.022, 0.024, 0.045), ink);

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
    }
}
