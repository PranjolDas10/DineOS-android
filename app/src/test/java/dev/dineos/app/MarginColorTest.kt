package dev.dineos.app

import androidx.compose.ui.graphics.Color
import dev.dineos.app.ui.marginColor
import dev.dineos.app.ui.theme.DarkTokens
import dev.dineos.app.ui.theme.LightTokens
import org.junit.Test
import org.junit.Assert.assertEquals

/** Emerald means money kept: only a margin above zero gets it. */
class MarginColorTest {
    private val ink = Color.Black

    @Test
    fun `a positive margin is the gain color`() {
        for (t in listOf(LightTokens, DarkTokens)) assertEquals(t.gain, marginColor(1, ink, t))
    }

    @Test
    fun `a zero margin is neutral ink, not gain`() {
        for (t in listOf(LightTokens, DarkTokens)) assertEquals(ink, marginColor(0, ink, t))
    }

    @Test
    fun `a negative margin is the problem color`() {
        for (t in listOf(LightTokens, DarkTokens)) assertEquals(t.danger, marginColor(-1, ink, t))
    }

    @Test
    fun `an unknown margin is neutral ink`() {
        assertEquals(ink, marginColor(null, ink, LightTokens))
    }
}
