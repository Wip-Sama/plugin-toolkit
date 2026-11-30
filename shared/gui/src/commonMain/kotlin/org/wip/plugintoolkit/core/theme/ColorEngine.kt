package org.wip.plugintoolkit.core.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import com.materialkolor.Contrast
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamiccolor.ColorSpec
import com.materialkolor.hct.Hct as MaterialKolorHct
import com.materialkolor.ktx.toColor
import com.materialkolor.ktx.toHct
import com.materialkolor.material3.dynamicColorScheme
import org.wip.plugintoolkit.features.settings.model.ThemePaletteStyle

/**
 * Material 3 Expressive Color Engine.
 *
 * Delegates perceptual color math and dynamic scheme generation to MaterialKolor
 * (Google's Material Color Utilities CAM16 + CIE L* HCT solver), ensuring exact
 * Material 3 HCT parity and supporting all Material 3 [PaletteStyle] variants.
 */
object ColorEngine {

    /**
     * HCT representation:
     * - [hue]: 0.0 .. 360.0 (CAM16 perceptual hue angle)
     * - [chroma]: >= 0.0 (CAM16 colorfulness / saturation)
     * - [tone]: 0.0 .. 100.0 (CIE L* perceptual lightness)
     */
    data class Hct(val hue: Float, val chroma: Float, val tone: Float)

    private const val HUE_DEGREES = 360.0
    private const val MIN_CHROMA = 0.0
    private const val MIN_TONE = 0.0
    private const val MAX_TONE = 100.0

    /**
     * Convert an sRGB Compose [Color] to its Material 3 CAM16/L* [Hct] coordinates.
     */
    fun colorToHct(color: Color): Hct {
        val hct = color.toHct()
        return Hct(
            hue = hct.hue.toFloat(),
            chroma = hct.chroma.toFloat(),
            tone = hct.tone.toFloat()
        )
    }

    /**
     * Generate an sRGB Compose [Color] from Material 3 HCT coordinates:
     * [hue] (0..360), [chroma] (>=0), and [tone] (0..100).
     */
    fun hctToColor(hue: Float, chroma: Float, tone: Float): Color {
        val normalizedHue = ((hue.toDouble() % HUE_DEGREES) + HUE_DEGREES) % HUE_DEGREES
        val clampedChroma = chroma.toDouble().coerceAtLeast(MIN_CHROMA)
        val clampedTone = tone.toDouble().coerceIn(MIN_TONE, MAX_TONE)
        return MaterialKolorHct.from(normalizedHue, clampedChroma, clampedTone).toColor()
    }

    /**
     * Creates a Material 3 [ColorScheme] dynamically generated from [seedColor] using
     * the specified [style], [contrastLevel], and [specVersion].
     */
    fun createScheme(
        seedColor: Color,
        isDark: Boolean,
        isAmoled: Boolean = false,
        style: PaletteStyle = PaletteStyle.Expressive,
        contrastLevel: Double = Contrast.Default.value,
        specVersion: ColorSpec.SpecVersion = ColorSpec.SpecVersion.Default,
        neutral: Color? = null,
        neutralVariant: Color? = null
    ): ColorScheme {
        return dynamicColorScheme(
            seedColor = seedColor,
            isDark = isDark,
            isAmoled = isAmoled,
            neutral = neutral,
            neutralVariant = neutralVariant,
            style = style,
            contrastLevel = contrastLevel,
            specVersion = specVersion,
            modifyColorScheme = { scheme ->
                val base = scheme.copy(surfaceTint = Color.Transparent)
                if (isDark && isAmoled) {
                    base.copy(
                        background = Color.Black,
                        surface = Color.Black,
                        surfaceContainerLowest = Color.Black
                    )
                } else {
                    base
                }
            }
        )
    }

    /**
     * Creates a Material 3 [ColorScheme] for the user-selected [ThemePaletteStyle].
     */
    fun createSchemeForStyle(
        seedColor: Color,
        isDark: Boolean,
        isAmoled: Boolean = false,
        paletteStyle: ThemePaletteStyle = ThemePaletteStyle.Standard
    ): ColorScheme = when (paletteStyle) {
        ThemePaletteStyle.Standard -> createStandardScheme(seedColor, isDark = isDark, isAmoled = isAmoled)
        ThemePaletteStyle.TonalSpot -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.TonalSpot)
        ThemePaletteStyle.Expressive -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.Expressive)
        ThemePaletteStyle.Vibrant -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.Vibrant)
        ThemePaletteStyle.Neutral -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.Neutral)
        ThemePaletteStyle.Monochrome -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.Monochrome)
        ThemePaletteStyle.Fidelity -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.Fidelity)
        ThemePaletteStyle.Content -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.Content)
        ThemePaletteStyle.Rainbow -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.Rainbow)
        ThemePaletteStyle.FruitSalad -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.FruitSalad)
        ThemePaletteStyle.Cmf -> createScheme(seedColor, isDark = isDark, isAmoled = isAmoled, style = PaletteStyle.Cmf())
    }

    /**
     * Creates a Material 3 Expressive [ColorScheme] dynamically generated from [seedColor].
     */
    fun createExpressiveScheme(seedColor: Color, isDark: Boolean, isAmoled: Boolean = false): ColorScheme =
        createScheme(
            seedColor = seedColor,
            isDark = isDark,
            isAmoled = isAmoled,
            style = PaletteStyle.Expressive
        )

    /**
     * Creates a standard neutral scheme with [seedColor] applied to accents and
     * achromatic neutral surfaces derived from the same Material 3 HCT tonal ladder
     * as [createExpressiveScheme], so Light, Dark, and AMOLED maintain consistent
     * tonal contrast.
     */
    fun createStandardScheme(seedColor: Color, isDark: Boolean, isAmoled: Boolean = false): ColorScheme {
        val base = createScheme(
            seedColor = seedColor,
            isDark = isDark,
            isAmoled = isAmoled,
            style = PaletteStyle.TonalSpot
        )
        return base.copy(
            background = if (isDark && isAmoled) Color.Black else base.background.toAchromatic(),
            onBackground = base.onBackground.toAchromatic(),
            surface = if (isDark && isAmoled) Color.Black else base.surface.toAchromatic(),
            onSurface = base.onSurface.toAchromatic(),
            surfaceVariant = base.surfaceVariant.toAchromatic(),
            onSurfaceVariant = base.onSurfaceVariant.toAchromatic(),
            surfaceDim = base.surfaceDim.toAchromatic(),
            surfaceBright = base.surfaceBright.toAchromatic(),
            surfaceContainerLowest = if (isDark && isAmoled) Color.Black else base.surfaceContainerLowest.toAchromatic(),
            surfaceContainerLow = base.surfaceContainerLow.toAchromatic(),
            surfaceContainer = base.surfaceContainer.toAchromatic(),
            surfaceContainerHigh = base.surfaceContainerHigh.toAchromatic(),
            surfaceContainerHighest = base.surfaceContainerHighest.toAchromatic(),
            outline = base.outline.toAchromatic(),
            outlineVariant = base.outlineVariant.toAchromatic()
        )
    }

    private fun Color.toAchromatic(): Color = hctToColor(0f, 0f, colorToHct(this).tone)
}
