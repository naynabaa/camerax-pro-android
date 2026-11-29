package com.lumevra.camera.filter

import kotlin.math.abs
import kotlin.math.roundToInt

object FilterRecipeMatcher {

    enum class DialTab(val label: String) {
        BASE("BASE"),
        LIGHT("LIGHT"),
        COLOR("COLOR"),
        FINISH("FINISH")
    }

    enum class ControlId(
        val shortLabel: String,
        val fullLabel: String,
        val tab: DialTab,
        val min: Int,
        val max: Int,
        val neutral: Int,
        val unitSuffix: String,
        val accentHex: String
    ) {
        INTENSITY("INTENSE", "FILTER INTENSITY", DialTab.COLOR, 0, 100, 100, "%", "#FACC15"),
        BRIGHTNESS("BRIGHT", "BRIGHTNESS", DialTab.LIGHT, -100, 100, 0, "", "#38BDF8"),
        CONTRAST("CONTR", "CONTRAST", DialTab.LIGHT, -100, 100, 0, "", "#38BDF8"),
        HIGHLIGHTS("HIGHLT", "HIGHLIGHTS", DialTab.LIGHT, -100, 100, 0, "", "#38BDF8"),
        SHADOWS("SHADOW", "SHADOWS", DialTab.LIGHT, -100, 100, 0, "", "#38BDF8"),
        SATURATION("SATUR", "SATURATION", DialTab.COLOR, 0, 200, 100, "", "#F472B6"),
        TEMPERATURE("TEMP", "TEMPERATURE", DialTab.COLOR, -100, 100, 0, "", "#FBBF24"),
        TINT("TINT", "TINT", DialTab.COLOR, -100, 100, 0, "", "#E879F9"),
        SHARPNESS("SHARP", "SHARPNESS", DialTab.FINISH, 0, 100, 0, "", "#34D399"),
        FADE("FADE", "MATTE FADE", DialTab.FINISH, 0, 100, 0, "", "#CBD5E1"),
        VIGNETTE("VIGNET", "VIGNETTE", DialTab.FINISH, 0, 100, 0, "", "#CBD5E1"),
        GRAIN("GRAIN", "35MM GRAIN", DialTab.FINISH, 0, 100, 0, "", "#CBD5E1");

        companion object {
            fun controlsForTab(tab: DialTab): List<ControlId> = when (tab) {
                DialTab.LIGHT -> listOf(BRIGHTNESS, CONTRAST, HIGHLIGHTS, SHADOWS)
                DialTab.COLOR -> listOf(INTENSITY, SATURATION, TEMPERATURE, TINT)
                DialTab.FINISH -> listOf(SHARPNESS, FADE, VIGNETTE, GRAIN)
                DialTab.BASE -> listOf(INTENSITY)
            }
        }
    }

    data class FilterLabState(
        val baseFilterId: String,
        val filterIntensity: Int,
        val brightness: Int,
        val contrast: Int,
        val saturation: Int,
        val temperature: Int,
        val tint: Int,
        val highlights: Int,
        val shadows: Int,
        val sharpness: Int,
        val fade: Int,
        val vignette: Int,
        val grain: Int
    ) {
        fun getValue(control: ControlId): Int = when (control) {
            ControlId.INTENSITY -> filterIntensity
            ControlId.BRIGHTNESS -> brightness
            ControlId.CONTRAST -> contrast
            ControlId.SATURATION -> saturation
            ControlId.TEMPERATURE -> temperature
            ControlId.TINT -> tint
            ControlId.HIGHLIGHTS -> highlights
            ControlId.SHADOWS -> shadows
            ControlId.SHARPNESS -> sharpness
            ControlId.FADE -> fade
            ControlId.VIGNETTE -> vignette
            ControlId.GRAIN -> grain
        }

        fun isModified(control: ControlId): Boolean = getValue(control) != control.neutral

        fun modifiedCount(): Int = ControlId.values().count { isModified(it) }
    }

    data class TargetPin(
        val control: ControlId,
        val target: Int,
        val tolerance: Int = 12,
        val weight: Float = 1.0f
    )

    data class SignatureLookRecipe(
        val id: String,
        val name: String,
        val category: String,
        val subtitle: String,
        val recommendedBaseId: String,
        val pins: List<TargetPin>
    )

    enum class MatchStatus {
        FREE,
        NEAR,
        UNLOCKED
    }

    data class MatchResult(
        val status: MatchStatus,
        val recipe: SignatureLookRecipe?,
        val scorePercent: Int,
        val lockedPins: Int,
        val totalPins: Int,
        val isGuided: Boolean
    )

    val signatureLooks: List<SignatureLookRecipe> = listOf(
        SignatureLookRecipe(
            id = "golden_hour",
            name = "GOLDEN HOUR",
            category = "WARM",
            subtitle = "Sunset amber warmth + lifted shadows + soft fade",
            recommendedBaseId = "portra_400",
            pins = listOf(
                TargetPin(ControlId.TEMPERATURE, 32, 12, 1.4f),
                TargetPin(ControlId.SHADOWS, 24, 14, 1.1f),
                TargetPin(ControlId.FADE, 18, 12, 1.0f),
                TargetPin(ControlId.GRAIN, 16, 12, 0.9f)
            )
        ),
        SignatureLookRecipe(
            id = "kodak_90s",
            name = "90s KODAK FILM",
            category = "FILM",
            subtitle = "Classic warm analog stock with matte blacks & 35mm grain",
            recommendedBaseId = "lut_matte_cinema",
            pins = listOf(
                TargetPin(ControlId.TEMPERATURE, 20, 12, 1.2f),
                TargetPin(ControlId.CONTRAST, 18, 12, 1.1f),
                TargetPin(ControlId.FADE, 28, 12, 1.3f),
                TargetPin(ControlId.GRAIN, 36, 14, 1.3f)
            )
        ),
        SignatureLookRecipe(
            id = "moody_nordic",
            name = "MOODY NORDIC",
            category = "MOODY",
            subtitle = "Cool slate tones, deep highlights & muted color",
            recommendedBaseId = "nordic_slate",
            pins = listOf(
                TargetPin(ControlId.TEMPERATURE, -28, 12, 1.4f),
                TargetPin(ControlId.SATURATION, 72, 14, 1.3f),
                TargetPin(ControlId.HIGHLIGHTS, -26, 14, 1.1f),
                TargetPin(ControlId.VIGNETTE, 34, 14, 1.0f)
            )
        ),
        SignatureLookRecipe(
            id = "street_noir",
            name = "STREET NOIR",
            category = "B&W",
            subtitle = "Punchy monochrome contrast, dark shadows & film grain",
            recommendedBaseId = "silver_gelatin",
            pins = listOf(
                TargetPin(ControlId.CONTRAST, 42, 14, 1.4f),
                TargetPin(ControlId.SHADOWS, -24, 14, 1.2f),
                TargetPin(ControlId.VIGNETTE, 38, 14, 1.1f),
                TargetPin(ControlId.GRAIN, 32, 14, 1.2f)
            )
        ),
        SignatureLookRecipe(
            id = "urban_matte",
            name = "URBAN MATTE",
            category = "CINEMA",
            subtitle = "Lifted charcoal blacks with crisp street micro-sharpness",
            recommendedBaseId = "lut_teal_orange",
            pins = listOf(
                TargetPin(ControlId.FADE, 38, 12, 1.4f),
                TargetPin(ControlId.SATURATION, 80, 14, 1.2f),
                TargetPin(ControlId.SHARPNESS, 32, 14, 1.1f),
                TargetPin(ControlId.VIGNETTE, 24, 12, 1.0f)
            )
        ),
        SignatureLookRecipe(
            id = "dreamy_pastel",
            name = "DREAMY PASTEL",
            category = "SOFT",
            subtitle = "Airy bright exposure, cool rose tint & lifted shadows",
            recommendedBaseId = "fuji_400h",
            pins = listOf(
                TargetPin(ControlId.BRIGHTNESS, 18, 12, 1.2f),
                TargetPin(ControlId.SHADOWS, 32, 14, 1.3f),
                TargetPin(ControlId.TINT, 18, 12, 1.2f),
                TargetPin(ControlId.FADE, 26, 12, 1.2f)
            )
        ),
        SignatureLookRecipe(
            id = "desert_warmth",
            name = "DESERT WARMTH",
            category = "WARM",
            subtitle = "Sun-baked terracotta hues & crisp golden contrast",
            recommendedBaseId = "portra_400",
            pins = listOf(
                TargetPin(ControlId.TEMPERATURE, 44, 14, 1.4f),
                TargetPin(ControlId.CONTRAST, 24, 12, 1.2f),
                TargetPin(ControlId.SATURATION, 122, 14, 1.2f),
                TargetPin(ControlId.HIGHLIGHTS, -18, 12, 1.0f)
            )
        ),
        SignatureLookRecipe(
            id = "vintage_sepia",
            name = "VINTAGE SEPIA",
            category = "FILM",
            subtitle = "Warm antique print with desaturated nostalgia & vignette",
            recommendedBaseId = "lut_matte_cinema",
            pins = listOf(
                TargetPin(ControlId.SATURATION, 36, 14, 1.4f),
                TargetPin(ControlId.TEMPERATURE, 38, 14, 1.4f),
                TargetPin(ControlId.FADE, 34, 12, 1.2f),
                TargetPin(ControlId.VIGNETTE, 46, 14, 1.1f)
            )
        ),
        SignatureLookRecipe(
            id = "vivid_travel",
            name = "VIVID TRAVEL",
            category = "COLOR",
            subtitle = "Rich postcard saturation, recovered skies & crisp detail",
            recommendedBaseId = "normal",
            pins = listOf(
                TargetPin(ControlId.SATURATION, 136, 14, 1.4f),
                TargetPin(ControlId.CONTRAST, 22, 12, 1.2f),
                TargetPin(ControlId.HIGHLIGHTS, -24, 14, 1.1f),
                TargetPin(ControlId.SHARPNESS, 40, 14, 1.2f)
            )
        ),
        SignatureLookRecipe(
            id = "twilight_neon",
            name = "TWILIGHT NEON",
            category = "NIGHT",
            subtitle = "Cool blue dusk with electric magenta tint & deep shadows",
            recommendedBaseId = "lut_midnight_neon",
            pins = listOf(
                TargetPin(ControlId.TEMPERATURE, -34, 14, 1.4f),
                TargetPin(ControlId.TINT, 34, 14, 1.4f),
                TargetPin(ControlId.SATURATION, 128, 14, 1.2f),
                TargetPin(ControlId.SHADOWS, -22, 14, 1.0f)
            )
        ),
        SignatureLookRecipe(
            id = "bleach_grit",
            name = "BLEACH GRIT",
            category = "CINEMA",
            subtitle = "Silver-retained cinema look: harsh contrast, low color, sharp",
            recommendedBaseId = "nordic_slate",
            pins = listOf(
                TargetPin(ControlId.CONTRAST, 48, 14, 1.4f),
                TargetPin(ControlId.SATURATION, 54, 14, 1.4f),
                TargetPin(ControlId.SHARPNESS, 46, 14, 1.2f),
                TargetPin(ControlId.GRAIN, 26, 12, 1.0f)
            )
        ),
        SignatureLookRecipe(
            id = "soft_portrait",
            name = "SOFT PORTRAIT",
            category = "PORTRAIT",
            subtitle = "Flattering warm skin, gentle highlights & soft shadow lift",
            recommendedBaseId = "portra_400",
            pins = listOf(
                TargetPin(ControlId.BRIGHTNESS, 10, 10, 1.1f),
                TargetPin(ControlId.CONTRAST, -14, 12, 1.2f),
                TargetPin(ControlId.HIGHLIGHTS, -18, 12, 1.2f),
                TargetPin(ControlId.SHADOWS, 24, 12, 1.2f)
            )
        ),
        SignatureLookRecipe(
            id = "emerald_lofi",
            name = "EMERALD LO-FI",
            category = "FILM",
            subtitle = "Indie green-tinted shadows, hazy matte fade & grain",
            recommendedBaseId = "fuji_400h",
            pins = listOf(
                TargetPin(ControlId.TINT, -30, 14, 1.4f),
                TargetPin(ControlId.TEMPERATURE, -12, 12, 1.1f),
                TargetPin(ControlId.FADE, 32, 12, 1.3f),
                TargetPin(ControlId.GRAIN, 30, 14, 1.2f)
            )
        ),
        SignatureLookRecipe(
            id = "dusk_magenta",
            name = "DUSK MAGENTA",
            category = "NIGHT",
            subtitle = "Dreamy purple-pink afterglow with soft dark vignette",
            recommendedBaseId = "lut_midnight_neon",
            pins = listOf(
                TargetPin(ControlId.TINT, 44, 14, 1.4f),
                TargetPin(ControlId.TEMPERATURE, -16, 12, 1.1f),
                TargetPin(ControlId.FADE, 20, 12, 1.0f),
                TargetPin(ControlId.VIGNETTE, 32, 14, 1.1f)
            )
        ),
        SignatureLookRecipe(
            id = "crisp_editorial",
            name = "CRISP EDITORIAL",
            category = "PRO",
            subtitle = "Magazine-clean clarity, balanced highlights & refined color",
            recommendedBaseId = "normal",
            pins = listOf(
                TargetPin(ControlId.CONTRAST, 18, 12, 1.2f),
                TargetPin(ControlId.HIGHLIGHTS, -22, 12, 1.2f),
                TargetPin(ControlId.SHADOWS, 16, 12, 1.1f),
                TargetPin(ControlId.SHARPNESS, 48, 14, 1.4f)
            )
        ),
        SignatureLookRecipe(
            id = "velvet_bw",
            name = "VELVET B&W",
            category = "B&W",
            subtitle = "Silky low-contrast monochrome with matte shadow veil",
            recommendedBaseId = "silver_gelatin",
            pins = listOf(
                TargetPin(ControlId.CONTRAST, -12, 12, 1.2f),
                TargetPin(ControlId.SHADOWS, 28, 14, 1.2f),
                TargetPin(ControlId.FADE, 36, 14, 1.4f),
                TargetPin(ControlId.GRAIN, 22, 12, 1.1f)
            )
        ),
        SignatureLookRecipe(
            id = "rainy_tokyo",
            name = "RAINY TOKYO",
            category = "NIGHT",
            subtitle = "Cool cyan street reflections, deep contrast & crisp edges",
            recommendedBaseId = "lut_teal_orange",
            pins = listOf(
                TargetPin(ControlId.TEMPERATURE, -36, 14, 1.4f),
                TargetPin(ControlId.TINT, -16, 12, 1.1f),
                TargetPin(ControlId.CONTRAST, 28, 12, 1.2f),
                TargetPin(ControlId.SHARPNESS, 36, 14, 1.1f)
            )
        ),
        SignatureLookRecipe(
            id = "coffeehouse_warm",
            name = "COFFEEHOUSE",
            category = "WARM",
            subtitle = "Cozy amber interior glow, muted saturation & soft vignette",
            recommendedBaseId = "lut_matte_cinema",
            pins = listOf(
                TargetPin(ControlId.TEMPERATURE, 30, 12, 1.4f),
                TargetPin(ControlId.SATURATION, 76, 14, 1.2f),
                TargetPin(ControlId.BRIGHTNESS, -10, 10, 1.1f),
                TargetPin(ControlId.VIGNETTE, 40, 14, 1.2f)
            )
        ),
        SignatureLookRecipe(
            id = "sunlit_fuji",
            name = "SUNLIT FUJI",
            category = "FILM",
            subtitle = "Bright airy daylight with fresh emerald greens & clean skin",
            recommendedBaseId = "fuji_400h",
            pins = listOf(
                TargetPin(ControlId.BRIGHTNESS, 14, 10, 1.2f),
                TargetPin(ControlId.TINT, -16, 12, 1.2f),
                TargetPin(ControlId.SATURATION, 114, 12, 1.1f),
                TargetPin(ControlId.GRAIN, 18, 12, 1.0f)
            )
        ),
        SignatureLookRecipe(
            id = "cinema_blockbuster",
            name = "BLOCKBUSTER",
            category = "CINEMA",
            subtitle = "Punchy teal-and-amber theatrical grade with moody edges",
            recommendedBaseId = "lut_teal_orange",
            pins = listOf(
                TargetPin(ControlId.CONTRAST, 30, 12, 1.3f),
                TargetPin(ControlId.SHADOWS, -20, 12, 1.2f),
                TargetPin(ControlId.SATURATION, 118, 14, 1.1f),
                TargetPin(ControlId.VIGNETTE, 30, 12, 1.2f)
            )
        ),
        SignatureLookRecipe(
            id = "analog_disposable",
            name = "DISPOSABLE CAM",
            category = "FILM",
            subtitle = "Flashy punchy warm snapshot with heavy grain & fade",
            recommendedBaseId = "normal",
            pins = listOf(
                TargetPin(ControlId.TEMPERATURE, 22, 12, 1.2f),
                TargetPin(ControlId.TINT, -14, 12, 1.1f),
                TargetPin(ControlId.FADE, 42, 14, 1.3f),
                TargetPin(ControlId.GRAIN, 58, 16, 1.4f)
            )
        ),
        SignatureLookRecipe(
            id = "high_key_studio",
            name = "HIGH-KEY STUDIO",
            category = "PORTRAIT",
            subtitle = "Bright luminous clean whites with gentle lifted shadows",
            recommendedBaseId = "normal",
            pins = listOf(
                TargetPin(ControlId.BRIGHTNESS, 30, 14, 1.4f),
                TargetPin(ControlId.HIGHLIGHTS, 24, 14, 1.2f),
                TargetPin(ControlId.SHADOWS, 36, 14, 1.3f),
                TargetPin(ControlId.SATURATION, 88, 12, 1.0f)
            )
        ),
        SignatureLookRecipe(
            id = "misty_forest",
            name = "MISTY FOREST",
            category = "MOODY",
            subtitle = "Deep pine greens, moody shadows & atmospheric veil",
            recommendedBaseId = "nordic_slate",
            pins = listOf(
                TargetPin(ControlId.TINT, -24, 12, 1.3f),
                TargetPin(ControlId.SHADOWS, -26, 14, 1.2f),
                TargetPin(ControlId.FADE, 24, 12, 1.2f),
                TargetPin(ControlId.VIGNETTE, 36, 14, 1.1f)
            )
        ),
        SignatureLookRecipe(
            id = "midnight_chrome",
            name = "MIDNIGHT CHROME",
            category = "B&W",
            subtitle = "Razor-sharp metallic monochrome with gleaming highlights",
            recommendedBaseId = "silver_gelatin",
            pins = listOf(
                TargetPin(ControlId.CONTRAST, 36, 14, 1.3f),
                TargetPin(ControlId.HIGHLIGHTS, 28, 14, 1.3f),
                TargetPin(ControlId.SHARPNESS, 54, 16, 1.4f),
                TargetPin(ControlId.GRAIN, 14, 12, 0.9f)
            )
        )
    )

    fun findById(id: String?): SignatureLookRecipe? =
        if (id == null) null else signatureLooks.find { it.id == id }

    fun getPinForControl(recipe: SignatureLookRecipe?, control: ControlId): TargetPin? =
        recipe?.pins?.find { it.control == control }

    fun isPinLocked(pin: TargetPin, state: FilterLabState): Boolean =
        abs(state.getValue(pin.control) - pin.target) <= pin.tolerance

    fun tabHasPendingPins(recipe: SignatureLookRecipe?, tab: DialTab, state: FilterLabState): Boolean {
        if (recipe == null) return false
        if (tab == DialTab.BASE) {
            return recipe.recommendedBaseId != "normal" && state.baseFilterId != recipe.recommendedBaseId
        }
        return recipe.pins.any { it.control.tab == tab && !isPinLocked(it, state) }
    }

    fun tabAllPinsLocked(recipe: SignatureLookRecipe?, tab: DialTab, state: FilterLabState): Boolean {
        if (recipe == null) return false
        if (tab == DialTab.BASE) {
            return recipe.recommendedBaseId != "normal" && state.baseFilterId == recipe.recommendedBaseId
        }
        val tabPins = recipe.pins.filter { it.control.tab == tab }
        return tabPins.isNotEmpty() && tabPins.all { isPinLocked(it, state) }
    }

    fun evaluate(state: FilterLabState, guidedRecipeId: String?): MatchResult {
        val guided = findById(guidedRecipeId)
        if (guided != null) {
            return scoreRecipe(guided, state, isGuided = true)
        }

        // In free-spin mode, stay clean until user modifies at least 2 controls
        if (state.modifiedCount() < 2) {
            return MatchResult(MatchStatus.FREE, null, 0, 0, 0, isGuided = false)
        }

        var best: MatchResult? = null
        for (recipe in signatureLooks) {
            // Only match B&W recipes when on MONO base or very low saturation (<20)
            if (recipe.category == "B&W" && state.baseFilterId != "silver_gelatin" && state.saturation > 25) {
                continue
            }
            val result = scoreRecipe(recipe, state, isGuided = false)
            if (best == null || result.scorePercent > best.scorePercent) {
                best = result
            }
        }

        val top = best ?: return MatchResult(MatchStatus.FREE, null, 0, 0, 0, isGuided = false)
        return when {
            top.scorePercent >= 90 -> top.copy(status = MatchStatus.UNLOCKED)
            top.scorePercent >= 68 -> top.copy(status = MatchStatus.NEAR)
            else -> MatchResult(MatchStatus.FREE, null, top.scorePercent, 0, top.totalPins, isGuided = false)
        }
    }

    private fun scoreRecipe(
        recipe: SignatureLookRecipe,
        state: FilterLabState,
        isGuided: Boolean
    ): MatchResult {
        var weightedSum = 0f
        var totalWeight = 0f
        var lockedCount = 0

        for (pin in recipe.pins) {
            val actual = state.getValue(pin.control)
            val diff = abs(actual - pin.target)
            if (diff <= pin.tolerance) {
                lockedCount++
            }
            val span = (pin.control.max - pin.control.min).toFloat().coerceAtLeast(100f)
            // Soft plateau inside tolerance -> 1.0; smooth linear falloff outside
            val pinScore = if (diff <= pin.tolerance) {
                1f - (diff.toFloat() / (pin.tolerance.toFloat() * 10f))
            } else {
                val excess = (diff - pin.tolerance).toFloat()
                (0.90f - (excess / (span * 0.42f))).coerceIn(0f, 0.90f)
            }
            weightedSum += pinScore * pin.weight
            totalWeight += pin.weight
        }

        // Mild base-filter bonus in free mode so matching base + sliders feels authentic
        var pct = if (totalWeight > 0f) ((weightedSum / totalWeight) * 100f) else 0f
        if (!isGuided && recipe.recommendedBaseId != "normal") {
            if (state.baseFilterId == recipe.recommendedBaseId) {
                pct = (pct + 5f).coerceAtMost(100f)
            } else {
                pct = (pct - 6f).coerceAtLeast(0f)
            }
        }

        val scoreInt = pct.roundToInt().coerceIn(0, 100)
        val status = when {
            lockedCount == recipe.pins.size || scoreInt >= 90 -> MatchStatus.UNLOCKED
            isGuided || scoreInt >= 68 -> MatchStatus.NEAR
            else -> MatchStatus.FREE
        }
        return MatchResult(
            status = status,
            recipe = recipe,
            scorePercent = scoreInt,
            lockedPins = lockedCount,
            totalPins = recipe.pins.size,
            isGuided = isGuided
        )
    }
}
