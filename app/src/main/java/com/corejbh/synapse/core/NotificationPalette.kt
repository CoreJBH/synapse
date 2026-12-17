package com.corejbh.synapse.core

/**
 * Colours for the one-line background-learning card in the notification shade.
 *
 * PocketCore paints its node card ocean blue (`0xFF0369A1`) while it syncs and
 * near-black slate (`0xFF0F172A`) at rest. Synapse keeps that colorized-card
 * approach but sits one step further towards cyan than PocketCore, so the two
 * apps are told apart at a glance in the shade; the card words
 * ("Synapse · Learning") stay the primary signal.
 *
 * The system draws its own white title and body text over a colorized card, so
 * both values are dark enough for that text: `NotificationPaletteTest` pins the
 * white-on-card contrast at WCAG AA (>= 4.5:1), which measures 5.4:1 for the
 * active teal and 13.3:1 for the idle slate.
 */
object NotificationPalette {

    /** Learning (and the throttled duty cycle): deep cyan-teal, hue 193°. */
    const val COLOR_ACTIVE = 0xFF0E7490.toInt()

    /** Idle start, cooldown, thermal guard pause: dark cyan-slate. */
    const val COLOR_IDLE = 0xFF083344.toInt()

    /** The three words the service puts in the card title. */
    const val STATE_IDLE = "Idle"
    const val STATE_LEARNING = "Learning"
    const val STATE_COOLDOWN = "Cooldown"

    /**
     * The card the service lends to a one-touch Auto Run: work is happening right
     * now, so it lights up like Learning, but the word says which work.
     */
    const val STATE_AUTO_RUN = "Auto Run"

    /**
     * The card colour for the state word that goes in the title. Only an actual
     * learning cycle lights the card up; anything else (idle, cooling down from
     * the guard) stays dark, so the shade reads "working" or "resting" without
     * opening the app. A pause by the user has no colour at all: the card is gone.
     */
    fun colorFor(state: String): Int = when (state) {
        STATE_LEARNING, STATE_AUTO_RUN -> COLOR_ACTIVE
        else -> COLOR_IDLE
    }
}
