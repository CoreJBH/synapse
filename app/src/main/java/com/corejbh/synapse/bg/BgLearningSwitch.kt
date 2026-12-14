package com.corejbh.synapse.bg

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The user's background-learning switch, shared by the `Lab` card and
 * `BgLearningService` in the one app process.
 *
 * It is persisted, not just kept in the Compose state, for three reasons:
 *
 *  - the card still reads OFF after the app (and the service) were killed;
 *  - the card's Pause button and the Lab toggle are the same switch, so pausing
 *    from the shade must move the toggle too;
 *  - a sticky service restart can tell "the user paused me" (stay dead, no card)
 *    from "the system killed me while the switch was on" (start again).
 */
object BgLearningSwitch {

    /** The app's existing prefs file; only the key below belongs to this switch. */
    const val PREFS = "synapse"
    const val KEY_ENABLED = "bg_learning_enabled"

    private val _enabled = MutableStateFlow(false)

    /** Live value for Compose; every write goes through [setEnabled]. */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    /** Re-read the stored switch — called when `Lab` comes up, never per frame. */
    fun refresh(context: Context) {
        _enabled.value = isEnabled(context)
    }

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply()
        _enabled.value = on
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
