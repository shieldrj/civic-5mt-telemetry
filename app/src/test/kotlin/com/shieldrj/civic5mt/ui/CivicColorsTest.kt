package com.shieldrj.civic5mt.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CivicColorsTest {

    private fun contrast(a: Color, b: Color): Float {
        val (light, dark) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (light + 0.05f) / (dark + 0.05f)
    }

    @Test
    @DisplayName("every text colour is readable on both backgrounds")
    fun textContrast() {
        val text = mapOf(
            "Ink" to CivicColors.Ink, "Ink2" to CivicColors.Ink2, "Ink3" to CivicColors.Ink3,
            "Ink4" to CivicColors.Ink4, "Accent" to CivicColors.Accent,
            "Warn" to CivicColors.Warn, "Good" to CivicColors.Good, "Cold" to CivicColors.Cold,
        )
        for ((name, color) in text) for (ground in listOf(CivicColors.Ground, CivicColors.Surface)) {
            val ratio = contrast(color, ground)
            assertTrue(ratio >= 4.5f, "$name is only $ratio:1")
        }
    }

    @Test
    @DisplayName("the fuelling mode is what the car reported, and blank when it reported nothing")
    fun fuelLoop() {
        assertEquals("Open loop", fuelLoopLabel(1), "a cold engine is not in closed loop")
        assertEquals("Closed loop", fuelLoopLabel(2))
        assertEquals("Open loop", fuelLoopLabel(4))
        assertEquals("Closed loop", fuelLoopLabel(16))
        assertNull(fuelLoopLabel(null))
        assertNull(fuelLoopLabel(0))
    }
}
