package com.financeautomation.data.repository

import com.financeautomation.core.model.Result
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.data.local.entity.InflowEntity
import com.financeautomation.data.local.entity.PayableEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.data.remote.AccountingRequestJsonAdapter
import com.financeautomation.data.remote.GoogleDriveClient
import com.financeautomation.data.remote.WorkbookResolver
import com.financeautomation.domain.model.VoidExpenseRequest
import com.financeautomation.domain.model.VoidPriorState
import com.financeautomation.testutil.SyncHarness
import okhttp3.OkHttpClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * Money and data loss paths found by the independent review: undo of an unsent void, a replaced workbook with changes
 * still waiting, and what is copied into the new workbook. Real repository over in-memory tables.
 */
class ReviewFindingsTest {

    private val h = SyncHarness()
    private val year = Instant.ofEpochMilli(h.now).atZone(ZoneId.of("Asia/Kolkata")).year

    private fun queued(id: String) = h.qDao.queue.values.filter { it.transactionId == id }

    private suspend fun deliveredSplit(id: String, owed: Double) {
        val expense = h.expense(id, merchant = "T Dinner", amount = 900.0)
        h.tDao.insert(
            TransactionEntity.fromDomain(expense).copy(
                companions = "Asha", myShare = 450.0, owedToMe = owed, status = TransactionStatus.PENDING.value,
                sheetRowIndex = 4, syncState = "SYNCED"
            )
        )
    }

    private fun debt(id: String, amount: Double, status: String = "Pending", what: String = "T Tea") = PayableEntity(
        uuid = id, dateIncurredSerial = com.financeautomation.core.utils.DateSerialUtils.toDateSerial(h.now - 60_000L),
        timeSerial = 0.5, paidBy = "Asha", whatFor = what, amountIOwe = amount, dateRepaidSerial = null,
        repaymentStatus = status, tabName = com.financeautomation.testutil.ScriptedSheetsServer.currentTab(), sheetRowIndex = 4
    )

    @Test
    fun undoingTheVoidOfAnUnsentExpenseSendsItAgain() = runBlocking {
        val expense = h.expense("txn_undo")
        assertTrue(h.repo.insertTransaction(expense) is Result.Success)
        assertTrue(h.repo.voidTransaction(expense.id) is Result.Success)
        assertEquals(emptyList<String>(), queued(expense.id).map { it.operationType })

        assertTrue(h.repo.updateTransaction(expense) is Result.Success)

        assertEquals(listOf(SyncQueueEntity.OP_INSERT), queued(expense.id).map { it.operationType })
    }

    @Test
    fun aPartlyPaidSplitWaitingToBeCopiedStillCannotBeVoided() = runBlocking {
        deliveredSplit("txn_split", owed = 250.0)
        h.repo.requeueYearForNewWorkbook(year)

        val result = h.repo.voidTransaction("txn_split")

        assertTrue("must be refused: $result", result is Result.Error)
        assertEquals("the copy is still waiting", 1, queued("txn_split").size)
    }

    @Test
    fun discardingAFailedCopyKeepsTheExpense() = runBlocking {
        deliveredSplit("txn_copy", owed = 450.0)
        h.repo.requeueYearForNewWorkbook(year)

        assertTrue(h.repo.discardQueueItem(queued("txn_copy").single().id) is Result.Success)

        assertNotEquals("Void", h.tDao.getById("txn_copy")!!.status)
        assertEquals(900.0, h.tDao.getById("txn_copy")!!.totalAmount, 0.001)
    }

    @Test
    fun aWaitingRepaymentIsNotAppliedASecondTimeToTheCopiedDebt() = runBlocking {
        h.pDao.upsert(debt("pay_owe", 500.0))
        assertTrue(h.repo.logRepayment("Asha", 200.0) is Result.Success)
        assertEquals(300.0, h.pDao.getByUuid("pay_owe")!!.amountIOwe, 0.001)

        h.repo.requeueYearForNewWorkbook(year)

        // The copy takes 300 to the new sheet, so the repayment must not run against it
        assertEquals(
            emptyList<String>(),
            h.qDao.queue.values.filter {
                it.operationType == SyncQueueEntity.OP_LOG_REPAYMENT && it.status == SyncQueueEntity.STATUS_PENDING
            }.map { it.transactionId }
        )
    }

    @Test
    fun aRepaymentOfMoreThanIsOwedIsHeldBackForTheOwnerToCheck() = runBlocking {
        h.pDao.upsert(debt("pay_owe", 500.0))
        assertTrue(h.repo.logRepayment("Asha", 700.0) is Result.Success)

        h.repo.requeueYearForNewWorkbook(year)

        val held = h.qDao.queue.values.single { it.operationType == SyncQueueEntity.OP_LOG_REPAYMENT }
        assertEquals(SyncQueueEntity.STATUS_FAILED, held.status)
    }

    @Test
    fun theDebtOfAWaitingVoidIsCopiedToTheNewWorkbook() = runBlocking {
        h.tDao.insert(
            TransactionEntity.fromDomain(h.expense("txn_fp", amount = 100.0)).copy(
                status = TransactionStatus.VOID.value, merchant = "[Void] T Tea", totalAmount = 0.0, myShare = 0.0,
                sheetRowIndex = 4, syncState = "VOID"
            )
        )
        h.pDao.upsert(debt("pay_fp", 0.0, status = "Void", what = "[Void] T Tea"))
        val prior = VoidPriorState(
            totalAmount = 100.0, myShare = 100.0, owedToMe = 0.0, status = "Personal", merchant = "T Tea",
            syncState = "SYNCED", reviewState = "CONFIRMED", debtId = "pay_fp", debtAmount = 100.0,
            debtStatus = "Pending", debtWhatFor = "T Tea"
        )
        h.qDao.insert(
            SyncQueueEntity(
                transactionId = "txn_fp", operationType = SyncQueueEntity.OP_VOID,
                payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(
                    VoidExpenseRequest(id = "txn_fp", linkedPayableId = "pay_fp", prior = prior)
                )
            )
        )

        h.repo.requeueYearForNewWorkbook(year)

        assertEquals(listOf(SyncQueueEntity.OP_RESTORE_PAYABLE), queued("pay_fp").map { it.operationType })
    }

    @Test
    fun aWorkbookReplacedDuringASyncSendsTheCopiesBeforeTheOtherWaitingItems() = runBlocking {
        lateinit var harness: SyncHarness
        var replaced = false
        harness = SyncHarness(resolverFactory = { prefs, sheets ->
            object : WorkbookResolver(GoogleDriveClient(OkHttpClient(), null), sheets, prefs) {
                override suspend fun resolveForYear(
                    year: Int, forceValidateTabs: Boolean, createBackup: Boolean, archiveOlderBackups: Boolean
                ): Result<String> {
                    if (!replaced) {
                        replaced = true
                        harness.repo.requeueYearForNewWorkbook(year)
                    }
                    return Result.Success("test_sheet_id")
                }
            }
        })
        harness.tDao.insert(
            TransactionEntity.fromDomain(harness.expense("txn_saved", ageMillis = 120_000L))
                .copy(sheetRowIndex = 4, syncState = "SYNCED")
        )
        val payback = (harness.repo.logCredit("Ben", 50.0, emptyList(), "Cash", "Income", "T waits", harness.now - 1_000L)
            as Result.Success).data

        harness.repo.syncPendingTransactions(userInitiated = true)

        assertTrue(
            "the payback waits for the copies",
            harness.qDao.queue.values.any { it.transactionId == payback && it.operationType == SyncQueueEntity.OP_LOG_CREDIT }
        )
    }
}
