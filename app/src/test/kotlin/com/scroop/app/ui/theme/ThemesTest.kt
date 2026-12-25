package com.scroop.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemesTest {

    @Test
    fun `brand themes lead the list`() {
        assertEquals(
            listOf("Scruple", "Bitcoin", "Nostr", "Custom"),
            Themes.themes.take(4).map { it.displayName }
        )
        assertEquals(Themes.themes.size, Themes.getThemeNames().distinct().size)
    }

    @Test
    fun `scruple is the default and the fallback`() {
        assertEquals("scruple", Themes.resolveName(saved = null, hasCustomAccent = false))
        assertEquals("scruple", Themes.getTheme("no-such-theme").name)
    }

    @Test
    fun `existing choices survive the renames`() {
        assertEquals("scruple", Themes.resolveName("srcery", hasCustomAccent = false))
        assertEquals("nostr", Themes.resolveName("amethyst", hasCustomAccent = true))
        assertEquals("nord", Themes.resolveName("nord", hasCustomAccent = true))
        assertEquals("custom", Themes.resolveName("custom", hasCustomAccent = false))
        assertEquals("custom", Themes.resolveName(saved = null, hasCustomAccent = true))
    }

    @Test
    fun `scruple and grayscale text meets AA contrast`() {
        val presets = listOf("scruple", "grayscale").map { Themes.getTheme(it) }
        for (colors in presets.flatMap { listOf(it.dark, it.light) }) {
            assertTrue(contrast(colors.onPrimary, colors.primary) >= 4.5f)
            assertTrue(contrast(colors.onSurface, colors.surface) >= 4.5f)
            assertTrue(contrast(colors.onSurfaceVariant, colors.surfaceVariant) >= 4.5f)
            assertTrue(contrast(colors.primary, colors.background) >= 4.5f)
        }
    }

    @Test
    fun `solarized accent is legible in both modes`() {
        val solarized = Themes.getTheme("solarized")
        for (colors in listOf(solarized.dark, solarized.light)) {
            assertTrue(contrast(colors.onPrimary, colors.primary) >= 4.5f)
            assertTrue(contrast(colors.primary, colors.background) >= 4.5f)
        }
    }

    @Test
    fun `button text meets AA contrast in every theme`() {
        for (theme in Themes.themes) {
            for (colors in listOf(theme.dark, theme.light)) {
                assertTrue(theme.name, contrast(colors.onPrimary, colors.primary) >= 4.5f)
            }
        }
    }

    @Test
    fun `button text is readable on any custom accent`() {
        for (r in 0..255 step 15) for (g in 0..255 step 15) for (b in 0..255 step 15) {
            val accent = Color(r, g, b)
            assertTrue("$r,$g,$b", contrast(readableOn(accent), accent) >= 4.5f)
        }
    }

    @Test
    fun `grayscale has no saturation`() {
        val grayscale = Themes.getTheme("grayscale")
        for (c in listOf(grayscale.dark, grayscale.light)) {
            val all = listOf(
                c.primary, c.onPrimary, c.secondary, c.background, c.surface, c.surfaceVariant, c.onBackground,
                c.onSurface, c.onSurfaceVariant, c.outline, c.zapColor, c.repostColor, c.bookmarkColor, c.paidColor
            )
            for (color in all) {
                assertEquals(color.red, color.green)
                assertEquals(color.green, color.blue)
            }
        }
    }

    private fun contrast(a: Color, b: Color): Float {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05f) / (lo + 0.05f)
    }
}
