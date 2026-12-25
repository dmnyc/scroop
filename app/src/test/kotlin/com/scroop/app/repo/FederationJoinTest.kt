package com.scroop.app.repo

import com.scroop.app.repo.scruple.guardianHosts
import com.scroop.app.repo.scruple.joinResultMessage
import com.scroop.app.repo.scruple.normalizeGuardianUrl
import money.scruple.ecash.GuardianInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class FederationJoinTest {

    private val guardians = listOf(
        GuardianInfo(1, "satoshirouter", "https://scruple.satoshirouter.com"),
        GuardianInfo(2, "grownostr", "https://scruple.grownostr.org")
    )

    @Test
    fun `a bare host gets https`() {
        assertEquals("https://scruple.grownostr.org", normalizeGuardianUrl(" scruple.grownostr.org/ "))
        assertEquals("https://scruple.grownostr.org", normalizeGuardianUrl("https://scruple.grownostr.org/"))
        assertEquals("http://10.0.2.2:8080", normalizeGuardianUrl("http://10.0.2.2:8080"))
        assertEquals("", normalizeGuardianUrl("  "))
    }

    @Test
    fun `hosts are listed once each`() {
        assertEquals(
            listOf("scruple.grownostr.org", "scruple.satoshirouter.com"),
            guardianHosts(listOf("https://scruple.grownostr.org", "https://scruple.satoshirouter.com", "https://Scruple.GrowNostr.org/"))
        )
    }

    @Test
    fun `joining through another guardian says so`() {
        assertEquals(
            "You're already in this federation. grownostr is one of its 2 guardians.",
            joinResultMessage("https://scruple.grownostr.org", guardians, alreadyJoined = true)
        )
        assertEquals(
            "You're already in this federation.",
            joinResultMessage("https://proxy.example.com", guardians, alreadyJoined = true)
        )
        assertEquals(
            "Joined a federation with 2 guardians.",
            joinResultMessage("https://scruple.grownostr.org", guardians, alreadyJoined = false)
        )
    }
}
