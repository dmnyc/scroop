package com.scroop.app.repo

import android.content.SharedPreferences
import com.scroop.app.repo.scruple.GRAINS_PER_XSL
import com.scroop.app.repo.scruple.formatScruples

/**
 * Unit for the balance on the Scruple wallet home. Tapping the balance
 * switches between the two; the choice is saved per account in the
 * `wisp_settings` SharedPreferences file.
 */
enum class ScrupleBalanceUnit {
    GRAINS, SCRUPLES;

    fun next(): ScrupleBalanceUnit = when (this) {
        GRAINS -> SCRUPLES
        SCRUPLES -> GRAINS
    }

    /** The number alone, without its unit. */
    fun formatAmount(grains: Long): String = when (this) {
        GRAINS -> "%,d".format(grains)
        SCRUPLES -> formatScruples(grains)
    }

    /** The unit name to show with [grains], e.g. "grains" or "scruple". */
    fun label(grains: Long): String = when (this) {
        GRAINS -> if (grains == 1L) "grain" else "grains"
        SCRUPLES -> if (grains == GRAINS_PER_XSL) "scruple" else "scruples"
    }

    companion object {
        private fun storageKey(pubkey: String): String = "scrupleBalanceUnit_$pubkey"

        fun read(prefs: SharedPreferences, pubkey: String?): ScrupleBalanceUnit {
            if (pubkey.isNullOrBlank()) return GRAINS
            val saved = prefs.getString(storageKey(pubkey), null)
            return entries.firstOrNull { it.name.equals(saved, ignoreCase = true) } ?: GRAINS
        }

        fun write(prefs: SharedPreferences, pubkey: String?, unit: ScrupleBalanceUnit) {
            if (pubkey.isNullOrBlank()) return
            prefs.edit().putString(storageKey(pubkey), unit.name.lowercase()).apply()
        }
    }
}
