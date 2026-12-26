package me.rerere.rikkahub.ui.theme

import androidx.compose.material3.ColorScheme
import dynamiccolor.ColorSpec
import dynamiccolor.ColorSpecs
import dynamiccolor.DynamicScheme
import dynamiccolor.Variant
import hct.Hct
import me.rerere.material3.toColorScheme
import me.rerere.rikkahub.data.datastore.CustomTheme
import palettes.TonalPalette

internal fun CustomTheme.generateColorScheme(dark: Boolean): ColorScheme {
    val sourceHct = Hct.fromInt(primaryColorArgb.toInt())
    val specVersion = ColorSpec.SpecVersion.SPEC_2025
    val platform = DynamicScheme.DEFAULT_PLATFORM
    val contrastLevel = 0.0
    val colorSpec = ColorSpecs.get(specVersion)

    val primaryPalette = colorSpec.getPrimaryPalette(
        Variant.TONAL_SPOT, sourceHct, dark, platform, contrastLevel,
    )
    val secondaryPalette = if (secondaryColorArgb != null) {
        TonalPalette.fromInt(secondaryColorArgb.toInt())
    } else {
        colorSpec.getSecondaryPalette(
            Variant.TONAL_SPOT, sourceHct, dark, platform, contrastLevel,
        )
    }
    val tertiaryPalette = if (tertiaryColorArgb != null) {
        TonalPalette.fromInt(tertiaryColorArgb.toInt())
    } else {
        colorSpec.getTertiaryPalette(
            Variant.TONAL_SPOT, sourceHct, dark, platform, contrastLevel,
        )
    }

    val scheme = DynamicScheme(
        sourceHct,
        Variant.TONAL_SPOT,
        dark,
        contrastLevel,
        platform,
        specVersion,
        primaryPalette,
        secondaryPalette,
        tertiaryPalette,
        colorSpec.getNeutralPalette(
            Variant.TONAL_SPOT, sourceHct, dark, platform, contrastLevel,
        ),
        colorSpec.getNeutralVariantPalette(
            Variant.TONAL_SPOT, sourceHct, dark, platform, contrastLevel,
        ),
        colorSpec.getErrorPalette(
            Variant.TONAL_SPOT, sourceHct, dark, platform, contrastLevel,
        ),
    )
    return scheme.toColorScheme()
}
