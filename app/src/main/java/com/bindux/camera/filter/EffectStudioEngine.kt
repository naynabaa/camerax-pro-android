package com.bindux.camera.filter

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

object EffectStudioEngine {

    enum class EffectCategory(val label: String) {
        OPTICS("OPTICS"),
        LIGHTS("LIGHTS"),
        NATURE("NATURE"),
        BEAUTY("BEAUTY"),
        RETRO("RETRO"),
        ART_TOON("ART")
    }

    enum class StackSlot(val label: String) {
        STYLE("STYLE"),   // OPTICS, RETRO, ART_TOON (max 1 active -> prevents heavy multi-pass collisions)
        ATMOS("ATMOS"),   // LIGHTS, NATURE (max 1 active -> cinema glow, neon, or animated weather)
        FACE("FACE")      // BEAUTY (optional independent face/skin layer)
    }

    enum class ModeCompat {
        ULTRA_LIGHT, // Safe in PHOTO, VIDEO, SLOW_MO, PORTRAIT, NIGHT
        ALL_LIVE,    // Safe in PHOTO, VIDEO, PORTRAIT (auto-paused in SLOW_MO & PANORAMA)
        PHOTO_ONLY,  // Safe in PHOTO & NIGHT only (auto-paused in VIDEO / SLOW_MO / PANORAMA)
        VIDEO_ONLY   // Shown in VIDEO mode only (e.g., Video Bokeh, Dolly Zoom)
    }

    data class ParamDef(
        val shortLabel: String,
        val fullLabel: String,
        val min: Int,
        val max: Int,
        val defaultVal: Int,
        val suffix: String = "",
        val accentHex: String = "#38BDF8"
    )

    data class EffectSpec(
        val id: String,
        val label: String,
        val category: EffectCategory,
        val slot: StackSlot,
        val compat: ModeCompat,
        val gpuCode: Int,
        val params: List<ParamDef>
    )

    data class CinemaComboPreset(
        val id: String,
        val name: String,
        val subtitle: String,
        val styleId: String = "none",
        val atmosId: String = "none",
        val beautyId: String = "none"
    )

    val allEffects: List<EffectSpec> = listOf(
        // =========================================================================
        // 1. OPTICS (Lens Glass, Focus & Motion) -> StackSlot.STYLE
        // =========================================================================
        EffectSpec(
            id = "portrait_bokeh",
            label = "BOKEH",
            category = EffectCategory.OPTICS,
            slot = StackSlot.STYLE,
            compat = ModeCompat.PHOTO_ONLY,
            gpuCode = 24,
            params = listOf(
                ParamDef("BLUR", "BOKEH BLUR", 0, 100, 80, "%", "#38BDF8"),
                ParamDef("RADIUS", "FOCUS ZONE", 0, 100, 48, "%", "#38BDF8"),
                ParamDef("SOFT", "EDGE FEATHER", 0, 100, 62, "%", "#38BDF8"),
                ParamDef("GLOW", "BOKEH POP", 0, 100, 45, "%", "#FACC15")
            )
        ),
        EffectSpec(
            id = "video_bokeh",
            label = "VID BOKEH",
            category = EffectCategory.OPTICS,
            slot = StackSlot.STYLE,
            compat = ModeCompat.VIDEO_ONLY,
            gpuCode = 24,
            params = listOf(
                ParamDef("BLUR", "VIDEO BOKEH", 0, 100, 74, "%", "#38BDF8"),
                ParamDef("RADIUS", "FOCUS ZONE", 0, 100, 52, "%", "#38BDF8"),
                ParamDef("SOFT", "FALLOFF", 0, 100, 65, "%", "#38BDF8"),
                ParamDef("GLOW", "HIGHLIGHT", 0, 100, 40, "%", "#FACC15")
            )
        ),
        EffectSpec(
            id = "tilt_shift",
            label = "TILT-SHIFT",
            category = EffectCategory.OPTICS,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 25,
            params = listOf(
                ParamDef("BLUR", "TILT BLUR", 0, 100, 82, "%", "#38BDF8"),
                ParamDef("BAND", "BAND WIDTH", 0, 100, 38, "%", "#38BDF8"),
                ParamDef("POS", "FOCUS POS", 0, 100, 50, "%", "#FACC15"),
                ParamDef("ANGLE", "TILT ANGLE", -45, 45, 0, "°", "#34D399")
            )
        ),
        EffectSpec(
            id = "macro_focus",
            label = "MACRO",
            category = EffectCategory.OPTICS,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 24,
            params = listOf(
                ParamDef("STRNGTH", "MACRO DEPTH", 0, 100, 76, "%", "#38BDF8"),
                ParamDef("CENTER", "SHARP CORE", 0, 100, 44, "%", "#38BDF8"),
                ParamDef("FALLOFF", "SOFT EDGE", 0, 100, 58, "%", "#38BDF8"),
                ParamDef("CLARITY", "MICRO POP", 0, 100, 60, "%", "#34D399")
            )
        ),
        EffectSpec(
            id = "motion_blur",
            label = "MOTION",
            category = EffectCategory.OPTICS,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 28,
            params = listOf(
                ParamDef("INTENSE", "MOTION BLUR", 0, 100, 75, "%", "#38BDF8"),
                ParamDef("SPREAD", "SHUTTER ARC", 0, 100, 60, "%", "#38BDF8"),
                ParamDef("ANGLE", "BLUR ANGLE", -90, 90, 0, "°", "#FACC15"),
                ParamDef("SMOOTH", "TRAIL SOFT", 0, 100, 55, "%", "#CBD5E1")
            )
        ),
        EffectSpec(
            id = "dolly_zoom",
            label = "DOLLY",
            category = EffectCategory.OPTICS,
            slot = StackSlot.STYLE,
            compat = ModeCompat.VIDEO_ONLY,
            gpuCode = 24,
            params = listOf(
                ParamDef("DEPTH", "DOLLY PULL", 0, 100, 75, "%", "#38BDF8"),
                ParamDef("SPEED", "ZOOM PACE", 0, 100, 55, "%", "#FACC15"),
                ParamDef("EDGE", "EDGE BLUR", 0, 100, 35, "%", "#38BDF8"),
                ParamDef("SMOOTH", "EASE CURVE", 0, 100, 70, "%", "#CBD5E1")
            )
        ),
        EffectSpec(
            id = "long_exposure",
            label = "LONG EXP",
            category = EffectCategory.OPTICS,
            slot = StackSlot.STYLE,
            compat = ModeCompat.PHOTO_ONLY,
            gpuCode = 33,
            params = listOf(
                ParamDef("TRAIL", "LIGHT TRAIL", 0, 100, 82, "%", "#FACC15"),
                ParamDef("THRESH", "HIGHLIGHT", 0, 100, 60, "%", "#FBBF24"),
                ParamDef("SMOOTH", "WATER SILK", 0, 100, 68, "%", "#38BDF8"),
                ParamDef("GLOW", "TRAIL GLOW", 0, 100, 55, "%", "#F472B6")
            )
        ),
        EffectSpec(
            id = "double_exposure",
            label = "2X EXP",
            category = EffectCategory.OPTICS,
            slot = StackSlot.STYLE,
            compat = ModeCompat.PHOTO_ONLY,
            gpuCode = 30,
            params = listOf(
                ParamDef("BLEND", "GHOST MIX", 0, 100, 75, "%", "#E879F9"),
                ParamDef("OFFSET", "SHIFT X/Y", 0, 100, 50, "%", "#38BDF8"),
                ParamDef("ANGLE", "ROTATION", -30, 30, 8, "°", "#FACC15"),
                ParamDef("CONTR", "GHOST POP", 0, 100, 55, "%", "#CBD5E1")
            )
        ),

        // =========================================================================
        // 2. LIGHTS (Cinema Glow, Neon & Cyber) -> StackSlot.ATMOS (uAtmosMode 1..5)
        // =========================================================================
        EffectSpec(
            id = "soft_halation",
            label = "HALATION",
            category = EffectCategory.LIGHTS,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 1,
            params = listOf(
                ParamDef("INTENSE", "HALATION", 0, 100, 78, "%", "#F97316"),
                ParamDef("THRESH", "THRESHOLD", 0, 100, 62, "%", "#FACC15"),
                ParamDef("RADIUS", "GLOW SPREAD", 0, 100, 56, "%", "#FB923C"),
                ParamDef("WARMTH", "MIST ↔ RED", 0, 100, 74, "%", "#EF4444")
            )
        ),
        EffectSpec(
            id = "anamorphic_flare",
            label = "FLARE",
            category = EffectCategory.LIGHTS,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 2,
            params = listOf(
                ParamDef("INTENSE", "CINE FLARE", 0, 100, 80, "%", "#38BDF8"),
                ParamDef("THRESH", "THRESHOLD", 0, 100, 68, "%", "#FACC15"),
                ParamDef("LENGTH", "STREAK LEN", 0, 100, 65, "%", "#38BDF8"),
                ParamDef("HUE", "BLUE ↔ GOLD", 0, 100, 18, "%", "#FBBF24")
            )
        ),
        EffectSpec(
            id = "neon_edge",
            label = "NEON RIM",
            category = EffectCategory.LIGHTS,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 3,
            params = listOf(
                ParamDef("INTENSE", "NEON GLOW", 0, 100, 82, "%", "#E879F9"),
                ParamDef("SENSE", "EDGE SENSE", 0, 100, 58, "%", "#22D3EE"),
                ParamDef("HUE", "NEON COLOR", 0, 100, 35, "%", "#E879F9"),
                ParamDef("DARK BG", "NIGHT DIM", 0, 100, 55, "%", "#94A3B8")
            )
        ),
        EffectSpec(
            id = "prism_refraction",
            label = "PRISM",
            category = EffectCategory.LIGHTS,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 4,
            params = listOf(
                ParamDef("INTENSE", "PRISM GLASS", 0, 100, 76, "%", "#F472B6"),
                ParamDef("SPLIT", "RGB SPLIT", 0, 100, 54, "%", "#38BDF8"),
                ParamDef("ANGLE", "PRISM AXIS", -90, 90, 20, "°", "#FACC15"),
                ParamDef("RAINBOW", "SPECTRUM", 0, 100, 64, "%", "#E879F9")
            )
        ),
        EffectSpec(
            id = "cyber_glitch",
            label = "GLITCH",
            category = EffectCategory.LIGHTS,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 5,
            params = listOf(
                ParamDef("INTENSE", "CYBER GLITCH", 0, 100, 72, "%", "#22D3EE"),
                ParamDef("RGB", "CHROMA SHIFT", 0, 100, 58, "%", "#F472B6"),
                ParamDef("WAVE", "SIGNAL TEAR", 0, 100, 48, "%", "#22D3EE"),
                ParamDef("NOISE", "STATIC", 0, 100, 35, "%", "#94A3B8")
            )
        ),

        // =========================================================================
        // 3. NATURE (Animated Volumetric Rays, Weather & Particles) -> StackSlot.ATMOS (uAtmosMode 6..10)
        // =========================================================================
        EffectSpec(
            id = "nature_sunbeams",
            label = "SUNBEAMS",
            category = EffectCategory.NATURE,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 6,
            params = listOf(
                ParamDef("INTENSE", "SUNBEAMS", 0, 100, 76, "%", "#FBBF24"),
                ParamDef("ANGLE", "RAY ANGLE", 0, 100, 36, "%", "#FACC15"),
                ParamDef("WARMTH", "GOLDEN HUE", 0, 100, 72, "%", "#F59E0B"),
                ParamDef("DUST", "DUST MOTES", 0, 100, 52, "%", "#FDE68A")
            )
        ),
        EffectSpec(
            id = "nature_rain",
            label = "RAIN",
            category = EffectCategory.NATURE,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 7,
            params = listOf(
                ParamDef("INTENSE", "RAIN FALL", 0, 100, 78, "%", "#38BDF8"),
                ParamDef("DENSITY", "RAIN HEAVY", 0, 100, 62, "%", "#38BDF8"),
                ParamDef("WIND", "WIND SLANT", -45, 45, 14, "°", "#94A3B8"),
                ParamDef("DROPS", "LENS DROPS", 0, 100, 55, "%", "#7DD3FC")
            )
        ),
        EffectSpec(
            id = "nature_snow",
            label = "SNOW",
            category = EffectCategory.NATURE,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 8,
            params = listOf(
                ParamDef("INTENSE", "SNOWFALL", 0, 100, 80, "%", "#E2E8F0"),
                ParamDef("SIZE", "FLAKE SIZE", 0, 100, 54, "%", "#F8FAFC"),
                ParamDef("DENSITY", "SNOW HEAVY", 0, 100, 60, "%", "#CBD5E1"),
                ParamDef("DRIFT", "WIND DRIFT", -45, 45, 10, "°", "#94A3B8")
            )
        ),
        EffectSpec(
            id = "nature_mist",
            label = "MIST",
            category = EffectCategory.NATURE,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 9,
            params = listOf(
                ParamDef("INTENSE", "DREAM MIST", 0, 100, 68, "%", "#CBD5E1"),
                ParamDef("HEIGHT", "FOG HEIGHT", 0, 100, 58, "%", "#94A3B8"),
                ParamDef("SOFT", "HAZE SOFT", 0, 100, 70, "%", "#E2E8F0"),
                ParamDef("WARMTH", "COOL ↔ GOLD", 0, 100, 42, "%", "#FBBF24")
            )
        ),
        EffectSpec(
            id = "nature_fireflies",
            label = "FIREFLIES",
            category = EffectCategory.NATURE,
            slot = StackSlot.ATMOS,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 10,
            params = listOf(
                ParamDef("INTENSE", "GLOW ORBS", 0, 100, 82, "%", "#FACC15"),
                ParamDef("DENSITY", "COUNT", 0, 100, 58, "%", "#FDE047"),
                ParamDef("SIZE", "BOKEH SIZE", 0, 100, 54, "%", "#FBBF24"),
                ParamDef("PETALS", "ORBS ↔ ROSE", 0, 100, 20, "%", "#F472B6")
            )
        ),

        // =========================================================================
        // 4. BEAUTY (Natural Retouch & Editorial Makeup) -> StackSlot.FACE (uBeautyMode 1..4)
        // =========================================================================
        EffectSpec(
            id = "beauty_skin_soft",
            label = "SKIN SOFT",
            category = EffectCategory.BEAUTY,
            slot = StackSlot.FACE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 1,
            params = listOf(
                ParamDef("SMOOTH", "SKIN SMOOTH", 0, 100, 58, "%", "#F9A8D4"),
                ParamDef("TONE", "EVEN TONE", 0, 100, 45, "%", "#FBCFE8"),
                ParamDef("SOFT", "SOFT LIGHT", 0, 100, 38, "%", "#FDE68A"),
                ParamDef("CLARITY", "EYE CRISP", 0, 100, 52, "%", "#38BDF8")
            )
        ),
        EffectSpec(
            id = "beauty_face_light",
            label = "FACE LITE",
            category = EffectCategory.BEAUTY,
            slot = StackSlot.FACE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 2,
            params = listOf(
                ParamDef("BRIGHT", "SOFTBOX", 0, 100, 62, "%", "#FDE047"),
                ParamDef("WARMTH", "KEY WARMTH", 0, 100, 54, "%", "#FBBF24"),
                ParamDef("FILL", "SHADOW FILL", 0, 100, 48, "%", "#E2E8F0"),
                ParamDef("SPARKLE", "EYE CATCH", 0, 100, 42, "%", "#38BDF8")
            )
        ),
        EffectSpec(
            id = "beauty_makeup",
            label = "MAKEUP",
            category = EffectCategory.BEAUTY,
            slot = StackSlot.FACE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 3,
            params = listOf(
                ParamDef("LIP", "LIP TINT", 0, 100, 60, "%", "#FB7185"),
                ParamDef("SHADE", "ROSE ↔ BERRY", 0, 100, 42, "%", "#F43F5E"),
                ParamDef("BLUSH", "SOFT BLUSH", 0, 100, 46, "%", "#F9A8D4"),
                ParamDef("EYES", "EYE DEFINE", 0, 100, 50, "%", "#C084FC")
            )
        ),
        EffectSpec(
            id = "beauty_glow",
            label = "RADIANCE",
            category = EffectCategory.BEAUTY,
            slot = StackSlot.FACE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 4,
            params = listOf(
                ParamDef("GLOW", "SKIN GLOW", 0, 100, 64, "%", "#FBBF24"),
                ParamDef("CONTOUR", "SCULPT", 0, 100, 42, "%", "#F59E0B"),
                ParamDef("CHEEK", "HIGHLIGHT", 0, 100, 52, "%", "#FDE68A"),
                ParamDef("DEWY", "MATTE ↔ DEWY", 0, 100, 66, "%", "#F9A8D4")
            )
        ),

        // =========================================================================
        // 5. RETRO (Living Analog Film & Vintage Video) -> StackSlot.STYLE
        // =========================================================================
        EffectSpec(
            id = "vintage_super8",
            label = "SUPER 8",
            category = EffectCategory.RETRO,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 23,
            params = listOf(
                ParamDef("INTENSE", "SUPER 8MM", 0, 100, 82, "%", "#FBBF24"),
                ParamDef("GATE", "FILM GATE", 0, 100, 58, "%", "#F59E0B"),
                ParamDef("DUST", "DUST/SCRATCH", 0, 100, 46, "%", "#CBD5E1"),
                ParamDef("FLICKER", "EXPOSURE", 0, 100, 52, "%", "#FACC15")
            )
        ),
        EffectSpec(
            id = "vhs_tape",
            label = "VHS 90S",
            category = EffectCategory.RETRO,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 21,
            params = listOf(
                ParamDef("INTENSE", "VHS TAPE", 0, 100, 80, "%", "#22D3EE"),
                ParamDef("BLEED", "COLOR BLEED", 0, 100, 62, "%", "#F472B6"),
                ParamDef("TRACK", "TRACK BARS", 0, 100, 50, "%", "#38BDF8"),
                ParamDef("SOFT", "TAPE SOFT", 0, 100, 45, "%", "#94A3B8")
            )
        ),
        EffectSpec(
            id = "crt_monitor",
            label = "CRT TV",
            category = EffectCategory.RETRO,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 22,
            params = listOf(
                ParamDef("INTENSE", "CRT SCREEN", 0, 100, 78, "%", "#34D399"),
                ParamDef("SCAN", "SCANLINES", 0, 100, 65, "%", "#22D3EE"),
                ParamDef("CURVE", "TUBE CURVE", 0, 100, 40, "%", "#94A3B8"),
                ParamDef("GLOW", "PHOSPHOR", 0, 100, 55, "%", "#34D399")
            )
        ),
        EffectSpec(
            id = "instant_leak",
            label = "FILM LEAK",
            category = EffectCategory.RETRO,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 38,
            params = listOf(
                ParamDef("INTENSE", "LIGHT LEAK", 0, 100, 78, "%", "#FB923C"),
                ParamDef("LEAK", "EDGE BURN", 0, 100, 66, "%", "#F97316"),
                ParamDef("WARMTH", "AMBER ↔ ROSE", 0, 100, 42, "%", "#F472B6"),
                ParamDef("FRAME", "INSTANT EDGE", 0, 100, 48, "%", "#FDE68A")
            )
        ),

        // =========================================================================
        // 6. ART & TOON (6 Master Stylizers Merging All Art & Toon Styles) -> StackSlot.STYLE
        // =========================================================================
        EffectSpec(
            id = "oil_canvas",
            label = "OIL/WATER",
            category = EffectCategory.ART_TOON,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 8,
            params = listOf(
                ParamDef("INTENSE", "PAINT MIX", 0, 100, 88, "%", "#FBBF24"),
                ParamDef("BRUSH", "BRUSH SIZE", 0, 100, 58, "%", "#F59E0B"),
                ParamDef("TEXTURE", "CANVAS", 0, 100, 50, "%", "#CBD5E1"),
                ParamDef("WATER", "OIL ↔ WATER", 0, 100, 20, "%", "#38BDF8")
            )
        ),
        EffectSpec(
            id = "charcoal_sketch",
            label = "SKETCH",
            category = EffectCategory.ART_TOON,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 9,
            params = listOf(
                ParamDef("INTENSE", "SKETCH MIX", 0, 100, 90, "%", "#E2E8F0"),
                ParamDef("INK", "LINE DARK", 0, 100, 66, "%", "#CBD5E1"),
                ParamDef("PAPER", "PAPER GRAIN", 0, 100, 52, "%", "#94A3B8"),
                ParamDef("SHADE", "PENCIL ↔ INK", 0, 100, 45, "%", "#F8FAFC")
            )
        ),
        EffectSpec(
            id = "manga_ink",
            label = "MANGA/POP",
            category = EffectCategory.ART_TOON,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 3,
            params = listOf(
                ParamDef("INTENSE", "COMIC MIX", 0, 100, 90, "%", "#F472B6"),
                ParamDef("DOTS", "HALFTONE", 0, 100, 62, "%", "#FACC15"),
                ParamDef("CONTR", "INK PUNCH", 0, 100, 64, "%", "#F8FAFC"),
                ParamDef("COLOR", "B&W ↔ POP", 0, 100, 25, "%", "#38BDF8")
            )
        ),
        EffectSpec(
            id = "cel_shaded_studio",
            label = "CEL TOON",
            category = EffectCategory.ART_TOON,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 1,
            params = listOf(
                ParamDef("INTENSE", "CEL TOON", 0, 100, 88, "%", "#38BDF8"),
                ParamDef("BANDS", "COLOR STEPS", 0, 100, 54, "%", "#FACC15"),
                ParamDef("OUTLINE", "INK WEIGHT", 0, 100, 62, "%", "#E2E8F0"),
                ParamDef("VIBR", "SATURATION", 0, 100, 68, "%", "#F472B6")
            )
        ),
        EffectSpec(
            id = "woodcut_engraving",
            label = "PRINT",
            category = EffectCategory.ART_TOON,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ALL_LIVE,
            gpuCode = 14,
            params = listOf(
                ParamDef("INTENSE", "PRINT MIX", 0, 100, 88, "%", "#38BDF8"),
                ParamDef("CARVE", "LINE CARVE", 0, 100, 60, "%", "#CBD5E1"),
                ParamDef("CONTR", "CONTRAST", 0, 100, 62, "%", "#F8FAFC"),
                ParamDef("BLUE", "WOOD ↔ CYAN", 0, 100, 20, "%", "#38BDF8")
            )
        ),
        EffectSpec(
            id = "thermal_vision",
            label = "THERMAL",
            category = EffectCategory.ART_TOON,
            slot = StackSlot.STYLE,
            compat = ModeCompat.ULTRA_LIGHT,
            gpuCode = 20,
            params = listOf(
                ParamDef("INTENSE", "THERMAL MIX", 0, 100, 88, "%", "#F97316"),
                ParamDef("PALETTE", "HEAT SHIFT", 0, 100, 50, "%", "#EF4444"),
                ParamDef("EDGE", "EDGE GLOW", 0, 100, 45, "%", "#FACC15"),
                ParamDef("SOLAR", "HEAT ↔ SOLAR", 0, 100, 15, "%", "#E879F9")
            )
        )
    )

    val cinemaCombos: List<CinemaComboPreset> = listOf(
        CinemaComboPreset(
            id = "cinestill_night",
            name = "CINESTILL 800T NIGHT",
            subtitle = "Super 8mm film + warm Halation highlight glow",
            styleId = "vintage_super8",
            atmosId = "soft_halation"
        ),
        CinemaComboPreset(
            id = "golden_dream_portrait",
            name = "GOLDEN DREAM PORTRAIT",
            subtitle = "Portrait Bokeh + Golden Sunbeams + Natural Skin Soft",
            styleId = "portrait_bokeh",
            atmosId = "nature_sunbeams",
            beautyId = "beauty_skin_soft"
        ),
        CinemaComboPreset(
            id = "rainy_neon_tokyo",
            name = "RAINY NEON TOKYO",
            subtitle = "Tilt-Shift street depth + Animated Rain & Lens Drops",
            styleId = "tilt_shift",
            atmosId = "nature_rain"
        ),
        CinemaComboPreset(
            id = "camcorder_90s",
            name = "90s HOME CAMCORDER",
            subtitle = "VHS 90s tape texture + Soft Halation bloom",
            styleId = "vhs_tape",
            atmosId = "soft_halation"
        ),
        CinemaComboPreset(
            id = "winter_fairytale",
            name = "WINTER FAIRYTALE",
            subtitle = "Soft Snowfall + Radiant Editorial Glow",
            styleId = "none",
            atmosId = "nature_snow",
            beautyId = "beauty_glow"
        ),
        CinemaComboPreset(
            id = "studio_editorial_selfie",
            name = "STUDIO EDITORIAL",
            subtitle = "Soft Halation mist + Editorial Makeup & Glow",
            styleId = "none",
            atmosId = "soft_halation",
            beautyId = "beauty_makeup"
        ),
        CinemaComboPreset(
            id = "anime_sunlit_film",
            name = "ANIME SUNLIT FILM",
            subtitle = "Studio Cel-Toon + Floating Golden Sunbeams",
            styleId = "cel_shaded_studio",
            atmosId = "nature_sunbeams"
        ),
        CinemaComboPreset(
            id = "scifi_blockbuster",
            name = "SCI-FI BLOCKBUSTER",
            subtitle = "CRT / Anamorphic Flare cinema streak look",
            styleId = "tilt_shift",
            atmosId = "anamorphic_flare"
        )
    )

    private val byIdMap: Map<String, EffectSpec> = allEffects.associateBy { it.id }

    fun findById(id: String?): EffectSpec? = if (id == null || id == "none") null else byIdMap[id]

    fun defaultParamsFor(id: String): IntArray {
        val spec = findById(id) ?: return intArrayOf(80, 50, 50, 50)
        return IntArray(4) { i -> spec.params.getOrNull(i)?.defaultVal ?: 50 }
    }

    fun normalizeParams(id: String, raw: IntArray?): FloatArray {
        val spec = findById(id) ?: return floatArrayOf(0.8f, 0.5f, 0.5f, 0.5f)
        val vals = raw ?: defaultParamsFor(id)
        return FloatArray(4) { i ->
            val def = spec.params.getOrNull(i)
            if (def == null) 0.5f else {
                val span = (def.max - def.min).coerceAtLeast(1).toFloat()
                ((vals.getOrElse(i) { def.defaultVal } - def.min).toFloat() / span).coerceIn(0f, 1f)
            }
        }
    }

    /**
     * Cross-Mode Hardware & Image-Quality Guard:
     * - PHOTO: All non-video-only effects (3-Slot stacking)
     * - VIDEO: Live animated GPU effects only (2-Slot stacking cap for locked FPS & cool battery)
     * - SLOW_MO: Ultra-Light GPU only (1-Slot cap for 120-240fps headroom)
     * - PORTRAIT: Beauty, Lights, Nature, Retro (Portrait owns Bokeh!)
     * - NIGHT: Lights, Nature, Retro, Long Exposure
     * - PANORAMA / AR_LENS: Effects auto-paused so stitches have zero seams & AR never fights GPU
     */
    fun isAllowedInMode(spec: EffectSpec, modeName: String): Boolean {
        return when (modeName) {
            "PHOTO" -> spec.compat != ModeCompat.VIDEO_ONLY
            "VIDEO" -> spec.compat != ModeCompat.PHOTO_ONLY
            "SLOW_MO" -> spec.compat == ModeCompat.ULTRA_LIGHT
            "PORTRAIT" -> spec.compat != ModeCompat.VIDEO_ONLY &&
                spec.id != "portrait_bokeh" &&
                spec.category != EffectCategory.ART_TOON
            "NIGHT" -> spec.compat != ModeCompat.VIDEO_ONLY &&
                spec.id != "portrait_bokeh" &&
                spec.id != "double_exposure" &&
                spec.category != EffectCategory.ART_TOON
            "PANORAMA", "AR_LENS" -> false
            else -> spec.compat != ModeCompat.VIDEO_ONLY
        }
    }

    fun maxActiveSlotsForMode(modeName: String): Int = when (modeName) {
        "PHOTO", "PORTRAIT", "NIGHT" -> 3
        "VIDEO" -> 2
        "SLOW_MO" -> 1
        else -> 0
    }

    fun effectsForCategoryAndMode(category: EffectCategory, modeName: String): List<EffectSpec> {
        return allEffects.filter { it.category == category && isAllowedInMode(it, modeName) }
    }

    fun resolvePhotoRendererId(effectId: String, p3Norm: Float): String = when (effectId) {
        "oil_canvas" -> if (p3Norm > 0.55f) "watercolor_wash" else "oil_canvas"
        "charcoal_sketch" -> if (p3Norm > 0.60f) "ink_and_line" else "charcoal_sketch"
        "manga_ink" -> if (p3Norm > 0.55f) "pop_art_print" else "manga_ink"
        "woodcut_engraving" -> if (p3Norm > 0.55f) "cyanotype" else "woodcut_engraving"
        "thermal_vision" -> if (p3Norm > 0.55f) "solarize" else "thermal_vision"
        else -> effectId
    }

    /**
     * Full-Resolution Offline Photo Compositor for Slot 2 (LIGHTS / NATURE) & Slot 3 (BEAUTY)
     * plus Instant Film Leak, ensuring captured JPEGs match the live OpenGL ES viewfinder 1:1.
     */
    fun renderStackedEffectsOnPhoto(
        bitmap: Bitmap,
        styleId: String,
        styleNorm: FloatArray,
        atmosId: String,
        atmosNorm: FloatArray,
        beautyId: String,
        beautyNorm: FloatArray,
        skipBeauty: Boolean = false,
        skipInstantLeak: Boolean = false
    ) {
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        if (w < 16f || h < 16f) return
        val canvas = Canvas(bitmap)
        val diag = kotlin.math.hypot(w.toDouble(), h.toDouble()).toFloat()

        // 1. Instant Film Leak edge burn if active on Style slot (skipped when already GPU-baked)
        if (!skipInstantLeak && styleId == "instant_leak" && styleNorm[0] > 0.02f) {
            val strength = styleNorm[0]
            val leak = styleNorm[1]
            val warmth = styleNorm[2]
            val frame = styleNorm[3]
            val cCore = Color.argb(
                (strength * (95 + leak * 120)).toInt().coerceIn(0, 215),
                255,
                (145 - warmth * 65).toInt().coerceIn(50, 210),
                (55 + warmth * 95).toInt().coerceIn(30, 180)
            )
            val leakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                shader = RadialGradient(
                    w * 0.08f, h * 0.35f, diag * (0.38f + leak * 0.32f),
                    intArrayOf(cCore, Color.TRANSPARENT),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, w, h, leakPaint)
            if (frame > 0.12f) {
                val borderW = (min(w, h) * 0.032f * frame).coerceAtLeast(4f)
                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = borderW
                    color = Color.argb((frame * 210).toInt().coerceIn(0, 220), 248, 244, 232)
                }
                canvas.drawRect(borderW * 0.5f, borderW * 0.5f, w - borderW * 0.5f, h - borderW * 0.5f, borderPaint)
            }
        }

        // 2. Slot 2: ATMOSPHERE (NATURE & LIGHTS overlay polish)
        if (atmosId != "none" && atmosNorm[0] > 0.02f) {
            val intensity = atmosNorm[0]
            val p1 = atmosNorm[1]
            val p2 = atmosNorm[2]
            val p3 = atmosNorm[3]
            val rng = Random(4217L)

            when (atmosId) {
                "nature_sunbeams" -> {
                    val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    }
                    val originX = w * (0.10f + p1 * 0.80f)
                    val originY = -h * 0.12f
                    val rCol = 255
                    val gCol = (212 + p2 * 28).toInt().coerceIn(180, 245)
                    val bCol = (120 + (1f - p2) * 105).toInt().coerceIn(90, 235)
                    for (i in 0 until 7) {
                        val spread = (i - 3) * 0.18f
                        val endX = originX + w * (spread + (0.5f - p1) * 0.7f)
                        val beamW = w * (0.09f + (i % 3) * 0.045f)
                        val alpha = (intensity * (34 + (i % 2) * 20)).toInt().coerceIn(0, 120)
                        val path = Path().apply {
                            moveTo(originX - beamW * 0.18f, originY)
                            lineTo(originX + beamW * 0.18f, originY)
                            lineTo(endX + beamW, h * 1.05f)
                            lineTo(endX - beamW, h * 1.05f)
                            close()
                        }
                        rayPaint.shader = LinearGradient(
                            originX, originY, endX, h * 0.92f,
                            intArrayOf(Color.argb(alpha, rCol, gCol, bCol), Color.TRANSPARENT),
                            floatArrayOf(0f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        canvas.drawPath(path, rayPaint)
                    }
                    // Floating golden dust motes
                    val moteCount = (25 + p3 * 65).toInt()
                    val motePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    }
                    for (i in 0 until moteCount) {
                        val mx = rng.nextFloat() * w
                        val my = rng.nextFloat() * h * 0.85f
                        val mr = (diag * 0.0028f) * (0.5f + rng.nextFloat() * 1.5f)
                        val ma = (intensity * p3 * (75 + rng.nextInt(110))).toInt().coerceIn(0, 185)
                        motePaint.color = Color.argb(ma, 255, gCol, bCol)
                        canvas.drawCircle(mx, my, mr, motePaint)
                    }
                }
                "nature_rain" -> {
                    val windRad = Math.toRadians(((p2 - 0.5f) * 44f).toDouble())
                    val dx = sin(windRad).toFloat()
                    val dy = cos(windRad).toFloat()
                    val streakCount = (70 + p1 * 180).toInt()
                    val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        strokeCap = Paint.Cap.ROUND
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    }
                    for (i in 0 until streakCount) {
                        val rx = rng.nextFloat() * w
                        val ry = rng.nextFloat() * h
                        val len = diag * (0.025f + rng.nextFloat() * 0.048f)
                        rainPaint.strokeWidth = (diag * 0.0009f) * (0.6f + rng.nextFloat() * 0.9f)
                        val alpha = (intensity * (45 + rng.nextInt(95))).toInt().coerceIn(0, 160)
                        rainPaint.color = Color.argb(alpha, 200, 228, 255)
                        canvas.drawLine(rx, ry, rx + dx * len, ry + dy * len, rainPaint)
                    }
                    // Bokeh lens droplets
                    val dropCount = (p3 * 28).toInt()
                    val dropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    }
                    for (i in 0 until dropCount) {
                        val bx = rng.nextFloat() * w
                        val by = rng.nextFloat() * h
                        val br = diag * (0.009f + rng.nextFloat() * 0.018f)
                        dropPaint.shader = RadialGradient(
                            bx - br * 0.25f, by - br * 0.25f, br,
                            intArrayOf(
                                Color.argb((intensity * p3 * 95).toInt().coerceIn(0, 120), 225, 242, 255),
                                Color.argb((intensity * p3 * 24).toInt().coerceIn(0, 45), 180, 215, 255),
                                Color.TRANSPARENT
                            ),
                            floatArrayOf(0f, 0.72f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        canvas.drawCircle(bx, by, br, dropPaint)
                    }
                }
                "nature_snow" -> {
                    val count = (45 + p2 * 140).toInt()
                    val snowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    }
                    for (i in 0 until count) {
                        val sx = rng.nextFloat() * w
                        val sy = rng.nextFloat() * h
                        val depth = 0.35f + rng.nextFloat() * 0.95f
                        val sr = diag * (0.0022f + p1 * 0.0085f) * depth
                        val alpha = (intensity * (70 + depth * 125)).toInt().coerceIn(0, 220)
                        snowPaint.shader = RadialGradient(
                            sx, sy, sr.coerceAtLeast(2f),
                            intArrayOf(Color.argb(alpha, 248, 252, 255), Color.TRANSPARENT),
                            floatArrayOf(0.25f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        canvas.drawCircle(sx, sy, sr, snowPaint)
                    }
                }
                "nature_mist" -> {
                    val mistTop = h * (0.72f - p1 * 0.62f)
                    val rM = (210 + p3 * 42).toInt().coerceIn(180, 255)
                    val gM = (224 + p3 * 16).toInt().coerceIn(190, 248)
                    val bM = (242 - p3 * 48).toInt().coerceIn(165, 250)
                    val maxAlpha = (intensity * (85 + p2 * 85)).toInt().coerceIn(0, 185)
                    val mistPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                        shader = LinearGradient(
                            0f, mistTop, 0f, h,
                            intArrayOf(Color.TRANSPARENT, Color.argb(maxAlpha / 2, rM, gM, bM), Color.argb(maxAlpha, rM, gM, bM)),
                            floatArrayOf(0f, 0.55f, 1f),
                            Shader.TileMode.CLAMP
                        )
                    }
                    canvas.drawRect(0f, mistTop.coerceAtLeast(0f), w, h, mistPaint)
                }
                "nature_fireflies" -> {
                    val count = (24 + p1 * 68).toInt()
                    val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    }
                    for (i in 0 until count) {
                        val fx = rng.nextFloat() * w
                        val fy = rng.nextFloat() * h
                        val fr = diag * (0.006f + p2 * 0.018f) * (0.5f + rng.nextFloat())
                        val isPetal = p3 > 0.52f
                        val cInner = if (isPetal) {
                            Color.argb((intensity * 185).toInt().coerceIn(0, 210), 255, 178, 205)
                        } else {
                            Color.argb((intensity * 210).toInt().coerceIn(0, 235), 255, 232, 132)
                        }
                        orbPaint.shader = RadialGradient(
                            fx, fy, fr.coerceAtLeast(3f),
                            intArrayOf(cInner, Color.TRANSPARENT),
                            floatArrayOf(0.18f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        if (isPetal) {
                            canvas.save()
                            canvas.rotate(rng.nextFloat() * 180f, fx, fy)
                            canvas.drawOval(RectF(fx - fr, fy - fr * 0.58f, fx + fr, fy + fr * 0.58f), orbPaint)
                            canvas.restore()
                        } else {
                            canvas.drawCircle(fx, fy, fr, orbPaint)
                        }
                    }
                }
                "cyber_glitch" -> {
                    val srcCopy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    val rgbShift = (w * (0.008f + p1 * 0.022f) * intensity)
                    // Global cyan/magenta chromatic channel offset matching live GLSL cyber_glitch
                    val redShiftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        alpha = (intensity * (58f + p1 * 65f)).toInt().coerceIn(0, 125)
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                        colorFilter = android.graphics.PorterDuffColorFilter(Color.rgb(255, 64, 180), PorterDuff.Mode.MULTIPLY)
                    }
                    val cyanShiftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        alpha = (intensity * (58f + p1 * 65f)).toInt().coerceIn(0, 125)
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                        colorFilter = android.graphics.PorterDuffColorFilter(Color.rgb(40, 230, 255), PorterDuff.Mode.MULTIPLY)
                    }
                    canvas.drawBitmap(srcCopy, rgbShift, 0f, redShiftPaint)
                    canvas.drawBitmap(srcCopy, -rgbShift, 0f, cyanShiftPaint)

                    val sliceCount = (8 + p2 * 16).toInt()
                    val tearPaint = Paint(Paint.ANTI_ALIAS_FLAG)
                    for (i in 0 until sliceCount) {
                        val sy = (rng.nextFloat() * h * 0.92f).toInt().coerceIn(0, (h - 4f).toInt().coerceAtLeast(1))
                        val sh = (h * (0.012f + rng.nextFloat() * 0.042f)).toInt().coerceAtLeast(4).coerceAtMost(bitmap.height - sy)
                        val shiftX = ((rng.nextFloat() - 0.5f) * 2f * rgbShift * 2.2f).toInt()
                        val srcRect = android.graphics.Rect(0, sy, bitmap.width, sy + sh)
                        val dstRect = android.graphics.Rect(shiftX, sy, bitmap.width + shiftX, sy + sh)
                        canvas.drawBitmap(srcCopy, srcRect, dstRect, tearPaint)
                        val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                            color = if (i % 2 == 0) {
                                Color.argb((intensity * 92).toInt().coerceIn(0, 125), 34, 211, 238)
                            } else {
                                Color.argb((intensity * 86).toInt().coerceIn(0, 118), 244, 114, 182)
                            }
                        }
                        canvas.drawRect(0f, sy.toFloat(), w, (sy + sh).toFloat(), tintPaint)
                    }
                    if (!srcCopy.isRecycled) srcCopy.recycle()
                }
            }
        }

        // 3. Slot 3: BEAUTY fallback (skipped when ProGpuPhotoRenderer already baked GPU skin-masked beauty)
        if (!skipBeauty && beautyId != "none" && beautyNorm[0] > 0.02f) {
            val strength = beautyNorm[0]
            val p1 = beautyNorm[1]
            val p2 = beautyNorm[2]
            val p3 = beautyNorm[3]
            when (beautyId) {
                "beauty_face_light", "beauty_glow" -> {
                    val isGlow = beautyId == "beauty_glow"
                    val cx = w * 0.5f
                    val cy = h * 0.42f
                    val radius = diag * (if (isGlow) 0.44f else 0.52f)
                    val warm = if (isGlow) p2 else p1
                    val alpha = (strength * (if (isGlow) 74f else 90f)).toInt().coerceIn(0, 128)
                    val softbox = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                        shader = RadialGradient(
                            cx, cy, radius,
                            intArrayOf(
                                Color.argb(alpha, 255, (238 + warm * 14).toInt().coerceIn(210, 255), (218 + (1f - warm) * 32).toInt().coerceIn(180, 255)),
                                Color.TRANSPARENT
                            ),
                            floatArrayOf(0.15f, 1f),
                            Shader.TileMode.CLAMP
                        )
                    }
                    canvas.drawRect(0f, 0f, w, h, softbox)
                }
                "beauty_skin_soft", "beauty_makeup" -> {
                    // Genuine downscaled portrait skin diffusion blend + subtle studio warmth/blush
                    val sw = (bitmap.width / 12).coerceIn(48, 220)
                    val sh = (bitmap.height / 12).coerceIn(48, 220)
                    val softThumb = Bitmap.createScaledBitmap(bitmap, sw, sh, true)
                    val softFull = Bitmap.createScaledBitmap(softThumb, bitmap.width, bitmap.height, true)
                    if (softThumb != softFull && !softThumb.isRecycled) softThumb.recycle()
                    val diffAlpha = (strength * (if (beautyId == "beauty_skin_soft") 92f else 52f)).toInt().coerceIn(0, 115)
                    canvas.drawBitmap(softFull, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = diffAlpha })
                    if (!softFull.isRecycled) softFull.recycle()

                    val sheenAlpha = (strength * (36 + p2 * 42)).toInt().coerceIn(0, 92)
                    val rose = if (beautyId == "beauty_makeup") (195 - p1 * 42).toInt() else 232
                    val sheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                        shader = RadialGradient(
                            w * 0.5f, h * 0.44f, diag * 0.48f,
                            intArrayOf(Color.argb(sheenAlpha, 255, rose.coerceIn(145, 240), 215), Color.TRANSPARENT),
                            floatArrayOf(0.1f, 1f),
                            Shader.TileMode.CLAMP
                        )
                    }
                    canvas.drawRect(0f, 0f, w, h, sheen)
                }
            }
        }
    }
}
