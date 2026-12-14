package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The background-learning card is colorized: the shade paints the whole card
 * with [NotificationPalette] and draws its own white text on top. These tests
 * pin the two things that decision depends on - the colour follows the state,
 * and white text stays readable on it.
 */
class NotificationPaletteTest {

    private fun red(c: Int) = (c shr 16) and 0xFF
    private fun green(c: Int) = (c shr 8) and 0xFF
    private fun blue(c: Int) = c and 0xFF

    /** WCAG 2.x relative luminance of an sRGB colour. */
    private fun luminance(c: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(red(c)) + 0.7152 * channel(green(c)) + 0.0722 * channel(blue(c))
    }

    /** Contrast ratio of white (luminance 1.0) on [c]. */
    private fun whiteContrast(c: Int): Double = (1.0 + 0.05) / (luminance(c) + 0.05)

    /** HSV hue in degrees, the measure the colour was picked by. */
    private fun hue(c: Int): Double {
        val r = red(c) / 255.0
        val g = green(c) / 255.0
        val b = blue(c) / 255.0
        val hi = maxOf(r, g, b)
        val lo = minOf(r, g, b)
        val d = hi - lo
        if (d == 0.0) return 0.0
        val h = when (hi) {
            r -> ((g - b) / d) % 6
            g -> (b - r) / d + 2
            else -> (r - g) / d + 4
        }
        return (60 * h + 360) % 360
    }

    @Test
    fun aLearningCycleLightsTheCardWithTheActiveTeal() {
        assertEquals(NotificationPalette.COLOR_ACTIVE, NotificationPalette.colorFor("Learning"))
        assertEquals(NotificationPalette.STATE_LEARNING, "Learning")
    }

    @Test
    fun idleCooldownAndPausedCardsStayOnTheDarkSlate() {
        assertEquals(NotificationPalette.COLOR_IDLE, NotificationPalette.colorFor("Idle"))
        assertEquals(NotificationPalette.COLOR_IDLE, NotificationPalette.colorFor("Cooldown"))
        // A state the service does not know must never paint a half-lit card.
        assertEquals(NotificationPalette.COLOR_IDLE, NotificationPalette.colorFor(""))
        assertEquals(NotificationPalette.COLOR_IDLE, NotificationPalette.colorFor("Starting"))
    }

    @Test
    fun learningAndRestingAreToldApartAtAGlance() {
        assertNotEquals(NotificationPalette.COLOR_ACTIVE, NotificationPalette.COLOR_IDLE)
        // Not just a different name: the two cards differ by a large luminance
        // step (5.4:1 vs 13.3:1 against white), so the shade shows a change.
        val step = whiteContrast(NotificationPalette.COLOR_IDLE) /
            whiteContrast(NotificationPalette.COLOR_ACTIVE)
        assertTrue("luminance step too small: $step", step > 2.0)
    }

    @Test
    fun whiteTextStaysLegibleOnBothCards() {
        // WCAG AA for normal-size text.
        assertTrue(whiteContrast(NotificationPalette.COLOR_ACTIVE) >= 4.5)
        assertTrue(whiteContrast(NotificationPalette.COLOR_IDLE) >= 4.5)
    }

    @Test
    fun theActiveCardIsCloserToCyanThanPocketCoresOceanBlue() {
        // PocketCore's syncing card: 0xFF0369A1, hue 201°.
        val pocketCore = 0xFF0369A1.toInt()
        val ours = abs(hue(NotificationPalette.COLOR_ACTIVE) - 180.0)
        val theirs = abs(hue(pocketCore) - 180.0)
        assertTrue("ours $ours° from cyan, PocketCore $theirs°", ours < theirs)
        // ...and it is still a blue-leaning teal, not green or pure cyan.
        assertTrue(hue(NotificationPalette.COLOR_ACTIVE) in 180.0..200.0)
    }

    @Test
    fun theDarkCardKeepsTheSameCyanFamily() {
        assertTrue(hue(NotificationPalette.COLOR_IDLE) in 180.0..220.0)
        assertTrue(luminance(NotificationPalette.COLOR_IDLE) < luminance(NotificationPalette.COLOR_ACTIVE))
    }

    @Test
    fun bothCardsAreFullyOpaque() {
        // The system composites the card colour itself; an alpha here would
        // let the wallpaper through and break the white-text contrast.
        assertEquals(0xFF, (NotificationPalette.COLOR_ACTIVE ushr 24) and 0xFF)
        assertEquals(0xFF, (NotificationPalette.COLOR_IDLE ushr 24) and 0xFF)
    }
}
