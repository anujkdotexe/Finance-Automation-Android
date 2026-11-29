package com.financeautomation.presentation.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class ReviewCountTest {

    @Test
    fun dueSubscriptionsAreCountedWithTheEntries() {
        assertEquals(3, reviewTotal(inboxCount = 2, dashboardCount = 2, subscriptionsDue = 1))
    }

    @Test
    fun theLargerOfTheTwoEntryCountsIsUsedWhileOneIsStillLoading() {
        assertEquals(4, reviewTotal(inboxCount = 0, dashboardCount = 4, subscriptionsDue = 0))
        assertEquals(1, reviewTotal(inboxCount = 0, dashboardCount = 0, subscriptionsDue = 1))
    }
}
