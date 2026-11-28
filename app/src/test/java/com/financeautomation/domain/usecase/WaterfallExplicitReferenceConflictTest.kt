package com.financeautomation.domain.usecase

import com.financeautomation.domain.model.LedgerDebit
import com.financeautomation.domain.model.LedgerPayable
import org.junit.Assert.assertEquals
import org.junit.Test

class WaterfallExplicitReferenceConflictTest {

    @Test
    fun settlementWaterfall_referenceWithIdDoesNotMatchRowWithDifferentNonBlankId() {
        val useCase = SettlementWaterfallUseCase()
        val debitWithDifferentId = LedgerDebit(
            tab = "Nov26",
            row = 4,
            uuid = "uuid_actual_row_4",
            total = 100.0,
            owed = 50.0,
            status = "Pending",
            companions = "Charlie",
            dateSerial = 46340,
            timeSerial = 0.5,
            account = "SBI",
            item = "Dinner",
            category = "Food & Drink",
            myShare = 50.0,
            tripTag = ""
        )

        val plan = useCase(
            settler = "",
            amount = 50.0,
            creditDateSerial = 46340,
            creditTimeSerial = 0.5,
            account = "SBI",
            inflowType = "Friend Settlement",
            reason = "Settlement",
            tabName = "Nov26",
            allDebits = listOf(debitWithDifferentId),
            explicitRefs = listOf("'Nov26'!Row4[uuid_other_reference]")
        )

        // The reference specifies [uuid_other_reference], which differs from debit's uuid_actual_row_4.
        // It must NOT match row 4 by tab and row fallback!
        assertEquals("Must not settle row with conflicting uuid", 0, plan.settled.size)
        assertEquals("Full amount becomes excess", 50.0, plan.excess, 0.001)
    }

    @Test
    fun repaymentWaterfall_referenceWithIdDoesNotMatchRowWithDifferentNonBlankId() {
        val useCase = RepaymentWaterfallUseCase()
        val payableWithDifferentId = LedgerPayable(
            tab = "Nov26",
            row = 4,
            uuid = "uuid_actual_payable_4",
            dateIncurredSerial = 46340,
            timeSerial = 0.5,
            paidBy = "Asha",
            whatFor = "Dinner",
            amountOwed = 60.0,
            dateRepaidSerial = null,
            status = "Pending"
        )

        val plan = useCase(
            creditor = "",
            amount = 60.0,
            explicitRef = "'Nov26'!Row4[uuid_other_reference]",
            dateSerial = 46340,
            timeSerial = 0.5,
            tabName = "Nov26",
            allPayables = listOf(payableWithDifferentId)
        )

        // The reference specifies [uuid_other_reference], which differs from payable's uuid_actual_payable_4.
        // It must NOT match row 4 by tab and row fallback!
        assertEquals("Must not match or edit row with conflicting uuid", 0, plan.edits.size)
        assertEquals("Must report remaining unapplied repayment", 60.0, plan.excess, 0.001)
    }
}
