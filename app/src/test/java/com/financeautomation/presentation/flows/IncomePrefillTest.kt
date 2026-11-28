package com.financeautomation.presentation.flows

import com.financeautomation.data.local.entity.PendingCaptureEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IncomePrefillTest {

    private fun capture(kind: String, amount: Double?) = PendingCaptureEntity(
        id = "cap_1",
        sourcePackage = "test.pay",
        amount = amount,
        payee = "Wallet balance",
        inferredAccount = "SBI",
        timestamp = 1_000L,
        kind = kind,
        state = PendingCaptureEntity.STATE_DISMISSED,
        notificationKey = null,
        contentHash = null,
        updatedAt = 1_000L
    )

    @Test
    fun moneyReceivedKeepsWhatWasCaptured() {
        val prefill = IncomePrefill.from(capture(PendingCaptureEntity.KIND_CREDIT, 1000.0))!!

        assertEquals("1000", prefill.amountText)
        assertEquals("SBI", prefill.account)
        assertEquals("Wallet balance", prefill.sender)
        assertEquals(1_000L, prefill.timestamp)
    }

    @Test
    fun paiseAreKeptAndAMissingAmountStaysEmpty() {
        assertEquals("10.50", IncomePrefill.from(capture(PendingCaptureEntity.KIND_CREDIT, 10.5))!!.amountText)
        assertEquals("", IncomePrefill.from(capture(PendingCaptureEntity.KIND_CREDIT, null))!!.amountText)
    }

    @Test
    fun aPaymentHasNoIncomePrefill() {
        assertNull(IncomePrefill.from(capture(PendingCaptureEntity.KIND_DEBIT, 50.0)))
        assertNull(IncomePrefill.from(null))
    }
}
