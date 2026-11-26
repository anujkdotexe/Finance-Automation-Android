package com.financeautomation.presentation.components

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncStatusLineTest {

    @Test
    fun nullOrNonPositiveTimestampShowsNotSyncedYet() {
        val fixedNow = 1_700_000_000_000L
        assertEquals("Not synced yet", formatLastSyncWording(null, nowMillis = fixedNow))
        assertEquals("Not synced yet", formatLastSyncWording(0L, nowMillis = fixedNow))
        assertEquals("Not synced yet", formatLastSyncWording(-1L, nowMillis = fixedNow))
        assertEquals("Not synced yet", formatLastSyncWording(-100_000L, nowMillis = fixedNow))
    }

    @Test
    fun recentSyncUnderOneMinuteShowsSyncedJustNow() {
        val fixedNow = 1_700_000_000_000L
        assertEquals("Synced just now", formatLastSyncWording(fixedNow, nowMillis = fixedNow))
        assertEquals("Synced just now", formatLastSyncWording(fixedNow - 30_000L, nowMillis = fixedNow))
        assertEquals("Synced just now", formatLastSyncWording(fixedNow - 59_999L, nowMillis = fixedNow))
    }

    @Test
    fun minutesAgoWordingAtBoundaries() {
        val fixedNow = 1_700_000_000_000L
        assertEquals("Synced 1m ago", formatLastSyncWording(fixedNow - 60_000L, nowMillis = fixedNow))
        assertEquals("Synced 2m ago", formatLastSyncWording(fixedNow - 120_000L, nowMillis = fixedNow))
        assertEquals("Synced 5m ago", formatLastSyncWording(fixedNow - 5 * 60_000L, nowMillis = fixedNow))
        assertEquals("Synced 59m ago", formatLastSyncWording(fixedNow - 59 * 60_000L, nowMillis = fixedNow))
        assertEquals("Synced 59m ago", formatLastSyncWording(fixedNow - (60 * 60_000L - 1L), nowMillis = fixedNow))
    }

    @Test
    fun hoursAgoWordingAtBoundaries() {
        val fixedNow = 1_700_000_000_000L
        assertEquals("Synced 1h ago", formatLastSyncWording(fixedNow - 3_600_000L, nowMillis = fixedNow))
        assertEquals("Synced 2h ago", formatLastSyncWording(fixedNow - 2 * 3_600_000L, nowMillis = fixedNow))
        assertEquals("Synced 23h ago", formatLastSyncWording(fixedNow - 23 * 3_600_000L, nowMillis = fixedNow))
        assertEquals("Synced 23h ago", formatLastSyncWording(fixedNow - (24 * 3_600_000L - 1L), nowMillis = fixedNow))
    }

    @Test
    fun daysAgoWordingAtBoundaries() {
        val fixedNow = 1_700_000_000_000L
        assertEquals("Synced 1d ago", formatLastSyncWording(fixedNow - 86_400_000L, nowMillis = fixedNow))
        assertEquals("Synced 2d ago", formatLastSyncWording(fixedNow - 2 * 86_400_000L, nowMillis = fixedNow))
        assertEquals("Synced 10d ago", formatLastSyncWording(fixedNow - 10 * 86_400_000L, nowMillis = fixedNow))
    }

    @Test
    fun futureTimestampTreatedAsJustNow() {
        val fixedNow = 1_700_000_000_000L
        assertEquals("Synced just now", formatLastSyncWording(fixedNow + 10_000L, nowMillis = fixedNow))
    }
}
