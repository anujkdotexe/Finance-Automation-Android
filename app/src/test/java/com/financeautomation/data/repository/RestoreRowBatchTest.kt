package com.financeautomation.data.repository

import com.financeautomation.core.model.Result
import com.financeautomation.domain.model.TableType
import com.financeautomation.money.FakeSheetApplier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** The grouped copy on its own: running it again must never add a row twice. */
class RestoreRowBatchTest {

    private val sheet = FakeSheetApplier(mutableListOf("Nov26", "Config", "Subscriptions", "Trips"))
    private val batch = RestoreRowBatch(sheet.client())

    private fun debit(queueId: Long, id: String) = RestoreRow(
        queueId, "Nov26", TableType.DEBIT, id,
        listOf(46346, 0.5, "Cash", "Item $id", "", "Food & Drink", 10.0, "Personal", 10.0, 0.0, "Personal", "")
    )

    private fun ids() = (4..20).mapNotNull { sheet.getCell("Nov26", it, "AD") }

    @Test
    fun rowsAlreadyThereAreNotWrittenAgain_andNewOnesGoBelow() = runBlocking {
        val first = batch.write("workbook", listOf(debit(1, "txn_a"), debit(2, "txn_b")))

        val again = batch.write("workbook", listOf(debit(1, "txn_a"), debit(2, "txn_b"), debit(3, "txn_c")))

        assertEquals(mapOf(1L to 4, 2L to 5), (first as Result.Success).data)
        assertEquals(mapOf(1L to 4, 2L to 5, 3L to 6), (again as Result.Success).data)
        assertEquals(listOf("txn_a", "txn_b", "txn_c"), ids())
    }

    @Test
    fun aRefusedWriteAddsNothing() = runBlocking {
        sheet.forceValueWriteStatus = 429

        val result = batch.write("workbook", listOf(debit(1, "txn_a"), debit(2, "txn_b")))

        assertEquals(true, result is Result.Error)
        assertEquals(emptyList<Any>(), ids())
    }
}
