package io.github.stream29.kodex.cli.components

import com.jakewharton.mosaic.ui.Color
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertTrue
import kotlin.math.pow

val tuiThemeTest by testSuite {
    test("generated semantic role pairs meet contrast targets") {
        listOf(LightTuiColorScheme, DarkTuiColorScheme).forEach { scheme ->
            assertContrast(scheme.onPrimary, scheme.primary, 4.5)
            assertContrast(scheme.onPrimaryContainer, scheme.primaryContainer, 4.5)
            assertContrast(scheme.onSecondaryContainer, scheme.secondaryContainer, 4.5)
            assertContrast(scheme.onTertiaryContainer, scheme.tertiaryContainer, 4.5)
            assertContrast(scheme.onSurface, scheme.surfaceContainer, 4.5)
            assertContrast(scheme.onSurface, scheme.surfaceContainerHigh, 4.5)
            assertContrast(scheme.onSurfaceVariant, scheme.surfaceContainer, 4.5)
            assertContrast(scheme.primary, scheme.surfaceContainerHigh, 4.5)
            assertContrast(scheme.error, scheme.surfaceContainer, 4.5)
            assertContrast(scheme.success, scheme.surfaceContainer, 4.5)
            assertContrast(scheme.outline, scheme.surfaceContainer, 3.0)
        }
    }
}

private fun assertContrast(foreground: Color, background: Color, minimum: Double) {
    val ratio = contrastRatio(foreground, background)
    assertTrue(
        ratio >= minimum,
        "Expected contrast >= $minimum but got $ratio for $foreground on $background",
    )
}

private fun contrastRatio(first: Color, second: Color): Double {
    val firstLuminance = relativeLuminance(first)
    val secondLuminance = relativeLuminance(second)
    val lighter = maxOf(firstLuminance, secondLuminance)
    val darker = minOf(firstLuminance, secondLuminance)
    return (lighter + 0.05) / (darker + 0.05)
}

private fun relativeLuminance(color: Color): Double {
    val (red, green, blue) = color
    fun linear(component: Float): Double {
        val value = component.toDouble()
        return if (value <= 0.04045) {
            value / 12.92
        } else {
            ((value + 0.055) / 1.055).pow(2.4)
        }
    }
    return 0.2126 * linear(red) +
        0.7152 * linear(green) +
        0.0722 * linear(blue)
}
