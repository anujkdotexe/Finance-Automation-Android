package com.financeautomation.data.repository

import com.financeautomation.testutil.SyncHarness
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The monthly carry task also runs when the app starts on a fresh install. Before sign in there is no ledger, so it
 * must queue nothing: queued steps made the first sign in warn that unsent entries would be lost.
 */
class SignedOutCarryTest {

    private val november = ZonedDateTime.of(2026, 11, 29, 12, 0, 0, 0, ZoneId.of("Asia/Kolkata"))

    @Test
    fun nothingIsPlannedBeforeSignIn() = runBlocking {
        val h = SyncHarness()
        h.googleEmail = null

        assertEquals(emptyList<Pair<String, String>>(), h.repo.planMonthlyCarry(november))
    }

    @Test
    fun theCarryIsStillPlannedWhenSignedIn() = runBlocking {
        val h = SyncHarness()

        assertEquals("Nov26" to "Oct26", h.repo.planMonthlyCarry(november).last())
    }
}
