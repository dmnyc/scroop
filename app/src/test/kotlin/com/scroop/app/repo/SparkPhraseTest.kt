package com.scroop.app.repo

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A stored wallet recovery phrase is only replaced when the user asks for it, and is then kept: it
 * may be the only copy of that wallet's money. All phrases here are made up.
 */
class SparkPhraseTest {
    private val prefs = FakeSharedPreferences()

    private val current get() = prefs.getString("spark_mnemonic", null)
    private val kept get() = prefs.getString("spark_kept_mnemonics", null)?.lines().orEmpty()

    /** Like a phone with a full disk: a commit changes the copy in memory, then reports a failure. */
    private class FullDisk(private val prefs: SharedPreferences) : SharedPreferences by prefs {
        override fun edit(): SharedPreferences.Editor {
            val real = prefs.edit()
            return object : SharedPreferences.Editor by real {
                override fun putString(key: String, value: String?) = apply { real.putString(key, value) }
                override fun putBoolean(key: String, value: Boolean) = apply { real.putBoolean(key, value) }
                override fun remove(key: String) = apply { real.remove(key) }
                override fun commit(): Boolean {
                    real.commit()
                    return false
                }
            }
        }
    }

    /** What EncryptedSharedPreferences does with a value it can't decrypt. */
    private class Unreadable(
        private val prefs: SharedPreferences,
        private val badKey: String,
    ) : SharedPreferences by prefs {
        override fun getString(key: String, defValue: String?): String? =
            if (key == badKey) throw SecurityException("Could not decrypt value") else prefs.getString(key, defValue)
    }

    @Test
    fun `a replaced phrase is kept`() {
        replacePhrase(prefs, "old phrase")
        prefs.edit().putBoolean("seed_backup_acked", true).apply()

        assertTrue(replacePhrase(prefs, "new phrase"))

        assertEquals("new phrase", current)
        assertEquals(listOf("old phrase"), kept)
        assertFalse("the new one isn't backed up yet", prefs.getBoolean("seed_backup_acked", false))
    }

    @Test
    fun `every replaced phrase is kept, oldest first`() {
        for (phrase in listOf("first phrase", "second phrase", "third phrase")) replacePhrase(prefs, phrase)

        assertEquals("third phrase", current)
        assertEquals(listOf("first phrase", "second phrase"), kept)
    }

    @Test
    fun `the same phrase again keeps no copy`() {
        replacePhrase(prefs, "one two three")

        assertTrue(replacePhrase(prefs, "  One two   THREE "))

        assertEquals(emptyList<String>(), kept)
    }

    @Test
    fun `a kept phrase that is current again is no longer a kept one`() {
        for (phrase in listOf("first phrase", "second phrase", "first phrase")) replacePhrase(prefs, phrase)

        assertEquals("first phrase", current)
        assertEquals(listOf("second phrase"), kept)
    }

    @Test
    fun `if the phrases can't be saved nothing changes`() {
        replacePhrase(prefs, "first phrase")
        replacePhrase(prefs, "second phrase")
        prefs.edit().putBoolean("seed_backup_acked", true).apply()
        val before = HashMap(prefs.values)

        assertFalse(replacePhrase(FullDisk(prefs), "third phrase"))

        assertEquals(before, prefs.values)
    }

    @Test
    fun `if there was no phrase a failed save leaves none`() {
        assertFalse(replacePhrase(FullDisk(prefs), "new phrase"))

        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun `if a stored phrase can't be read nothing is written`() {
        replacePhrase(prefs, "first phrase")
        replacePhrase(prefs, "second phrase")
        val before = HashMap(prefs.values)
        val edits = prefs.edits

        for (key in listOf("spark_mnemonic", "spark_kept_mnemonics")) {
            assertFalse(key, replacePhrase(Unreadable(prefs, key), "third phrase"))
        }

        assertEquals(before, prefs.values)
        assertEquals(edits, prefs.edits)
    }

    @Test
    fun `a wallet set aside keeps its phrase and can be used again`() {
        replacePhrase(prefs, "first phrase")

        assertTrue(replacePhrase(prefs, null))

        assertEquals(null, current)
        assertEquals("first phrase", keptPhrases(prefs).last())
        assertTrue(replacePhrase(prefs, keptPhrases(prefs).last()))
        assertEquals("first phrase", current)
        assertEquals(emptyList<String>(), keptPhrases(prefs))
    }

    @Test
    fun `going back again and again reaches every kept phrase`() {
        for (phrase in listOf("first phrase", "second phrase", "third phrase")) replacePhrase(prefs, phrase)

        val seen = List(3) {
            replacePhrase(prefs, keptPhrases(prefs).last())
            current
        }

        assertEquals(listOf("second phrase", "first phrase", "third phrase"), seen)
        assertEquals(listOf("first phrase", "second phrase"), kept.sorted())
    }

    @Test
    fun `deleting a wallet deletes only its phrase`() {
        for (phrase in listOf("first phrase", "second phrase")) replacePhrase(prefs, phrase)

        assertTrue(deletePhrases(prefs, kept = false))

        assertEquals(null, current)
        assertEquals(listOf("first phrase"), keptPhrases(prefs))
    }

    @Test
    fun `logging out leaves no phrase to go back to`() {
        for (phrase in listOf("first phrase", "second phrase")) replacePhrase(prefs, phrase)
        prefs.edit().putBoolean("seed_backup_acked", true).apply()

        assertTrue(deletePhrases(prefs, kept = true))

        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun `phrases that couldn't be deleted are reported`() {
        replacePhrase(prefs, "first phrase")

        assertFalse(deletePhrases(FullDisk(prefs), kept = true))
    }

    @Test
    fun `setting aside nothing changes nothing`() {
        assertTrue(replacePhrase(prefs, null))

        assertTrue(prefs.values.isEmpty())
    }
}
