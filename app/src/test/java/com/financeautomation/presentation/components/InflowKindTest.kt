package com.financeautomation.presentation.components

import org.junit.Assert.assertEquals
import org.junit.Test

class InflowKindTest {

    @Test
    fun theSavedWordsAreToldApart() {
        assertEquals(InflowKind.SETTLEMENT, inflowKind("Friend Settlement"))
        assertEquals(InflowKind.TRANSFER, inflowKind("Self Transfer"))
        assertEquals(InflowKind.TRANSFER, inflowKind("Transfer"))
        assertEquals(InflowKind.REFUND, inflowKind("Refund / Return"))
        assertEquals(InflowKind.INCOME, inflowKind("Income / Salary"))
        assertEquals(InflowKind.INCOME, inflowKind("Income"))
    }

    @Test
    fun olderCodesAreStillUnderstood() {
        assertEquals(InflowKind.SETTLEMENT, inflowKind("FRIEND_SETTLEMENT"))
        assertEquals(InflowKind.TRANSFER, inflowKind("SELF_TRANSFER"))
        assertEquals(InflowKind.REFUND, inflowKind("REFUND"))
    }
}
