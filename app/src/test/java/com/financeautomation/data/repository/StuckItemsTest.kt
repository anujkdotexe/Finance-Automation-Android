package com.financeautomation.data.repository

import com.financeautomation.core.model.Result
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.core.utils.SyncErrorKind
import com.financeautomation.domain.utils.AccountingUtils
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.data.remote.AccountingPlanJsonAdapter
import com.financeautomation.data.remote.AccountingRequestJsonAdapter
import com.financeautomation.domain.model.AccountingPlan
import com.financeautomation.domain.model.CarryForwardRequest
import com.financeautomation.domain.model.CellEdit
import com.financeautomation.domain.model.LogPayableRequest
import com.financeautomation.testutil.SyncHarness
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StuckItemsTest {

    @Test
    fun voidWaitingBehindFailedHalfDeliveredPayableShowsReasonAndRemainsRecoverable() = runBlocking {
        val h = SyncHarness()
        val expenseId = "txn_friend_paid"
        val linkedPayId = AccountingUtils.linkedPayableIdForExpense(expenseId) ?: "pay_$expenseId"

        val txn = h.expense(expenseId).copy(
            merchant = "Dinner",
            category = "Food & Drink",
            totalAmount = 500.0,
            myShare = 250.0,
            owedToMe = 0.0,
            status = TransactionStatus.PERSONAL,
            syncState = SyncState.SYNCED,
            sheetRowIndex = 4
        )
        h.tDao.insert(TransactionEntity.fromDomain(txn))

        // Create a half-delivered payable in the queue that failed permanently
        val plan = AccountingPlan(edits = listOf(CellEdit("Nov26", 4, "G", "Repaid", linkedPayId)))
        val payReq = LogPayableRequest(
            requestId = linkedPayId,
            creditor = "Alice",
            amount = 250.0,
            whatFor = "Dinner",
            transactionId = expenseId
        )
        val halfDeliveredPayable = SyncQueueEntity(
            transactionId = linkedPayId,
            operationType = SyncQueueEntity.OP_LOG_PAYABLE,
            payloadJson = AccountingRequestJsonAdapter.payableRequestToJson(payReq),
            status = SyncQueueEntity.STATUS_FAILED,
            retryCount = 999,
            planJson = AccountingPlanJsonAdapter.toJson(plan),
            lastErrorKind = SyncErrorKind.PARTLY_SENT.name,
            lastErrorDetail = "The sheet changed after this was first sent"
        )
        h.qDao.insert(halfDeliveredPayable)

        // Enqueue a void for the expense
        val voidReq = com.financeautomation.domain.model.VoidExpenseRequest(
            id = expenseId,
            deleteSheetRow = false,
            linkedPayableId = linkedPayId
        )
        val voidQueueId = h.qDao.insert(
            SyncQueueEntity(
                transactionId = expenseId,
                operationType = SyncQueueEntity.OP_VOID,
                payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(voidReq),
                status = SyncQueueEntity.STATUS_PENDING
            )
        )

        // Run sync
        h.repo.syncPendingTransactions()

        // The void waiting behind the failed half-delivered payable must show the reason
        val voidItem = h.qDao.getById(voidQueueId)
        assertNotNull(voidItem)
        assertEquals("Void should be marked FAILED with reason", SyncQueueEntity.STATUS_FAILED, voidItem?.status)
        assertEquals(SyncErrorKind.WAITING_ON_FAILED.name, voidItem?.lastErrorKind)
        assertTrue(
            "Reason must explain that it is waiting for earlier failed entry to be discarded or retried",
            voidItem?.lastErrorDetail?.contains("Waiting behind an earlier failed entry") == true
        )
    }

    @Test
    fun failedCarryForwardCanBeQueuedAgain() = runBlocking {
        val h = SyncHarness()
        val targetTab = "Dec26"
        val sourceTab = "Nov26"

        // Insert a failed carry forward item
        val failedReq = CarryForwardRequest(targetTab = targetTab, sourceTab = sourceTab)
        val failedItem = SyncQueueEntity(
            transactionId = "cf_failed123",
            operationType = SyncQueueEntity.OP_CARRY_FORWARD,
            payloadJson = AccountingRequestJsonAdapter.carryForwardRequestToJson(failedReq),
            status = SyncQueueEntity.STATUS_FAILED,
            retryCount = 999,
            lastErrorKind = SyncErrorKind.CARRY_CONFLICT.name,
            lastErrorDetail = "A carried copy no longer matches its open original"
        )
        h.qDao.insert(failedItem)

        // Now call carryForward again for the same target and source tabs
        val res = h.repo.carryForward(targetTab = targetTab, sourceTab = sourceTab)
        assertTrue("carryForward should succeed", res is Result.Success)

        // Queue must have a new PENDING carry forward, not remain stuck with only the failed one
        val allQueued = h.qDao.getAllQueueFlow().first()
        val carries = allQueued.filter { it.operationType == SyncQueueEntity.OP_CARRY_FORWARD }
        assertEquals(1, carries.size)
        assertEquals("New carry forward must be PENDING", SyncQueueEntity.STATUS_PENDING, carries.single().status)
    }

    @Test
    fun voidWaitingBehindFailedEarlierEntryRunsAutomaticallyWhenEarlierEntryRetriedSuccessfully() = runBlocking {
        val h = SyncHarness()
        val expenseId = "txn_friend_paid_retry_test"
        val linkedPayId = AccountingUtils.linkedPayableIdForExpense(expenseId) ?: "pay_$expenseId"

        val txn = h.expense(expenseId).copy(
            merchant = "Dinner",
            category = "Food & Drink",
            totalAmount = 500.0,
            myShare = 250.0,
            owedToMe = 0.0,
            status = TransactionStatus.PERSONAL,
            syncState = SyncState.SYNCED,
            sheetRowIndex = 4
        )
        h.tDao.insert(TransactionEntity.fromDomain(txn))

        // Create a half-delivered payable in the queue that failed
        val plan = AccountingPlan(edits = listOf(CellEdit("Nov26", 4, "G", "Repaid", linkedPayId)))
        val payReq = LogPayableRequest(
            requestId = linkedPayId,
            creditor = "Alice",
            amount = 250.0,
            whatFor = "Dinner",
            transactionId = expenseId
        )
        val halfDeliveredPayable = SyncQueueEntity(
            transactionId = linkedPayId,
            operationType = SyncQueueEntity.OP_LOG_PAYABLE,
            payloadJson = AccountingRequestJsonAdapter.payableRequestToJson(payReq),
            status = SyncQueueEntity.STATUS_FAILED,
            retryCount = 999,
            planJson = null,
            lastErrorKind = SyncErrorKind.PARTLY_SENT.name,
            lastErrorDetail = "Failed on first delivery"
        )
        val payQueueId = h.qDao.insert(halfDeliveredPayable)

        // Enqueue a void for the expense
        val voidReq = com.financeautomation.domain.model.VoidExpenseRequest(
            id = expenseId,
            deleteSheetRow = false,
            linkedPayableId = linkedPayId
        )
        val voidQueueId = h.qDao.insert(
            SyncQueueEntity(
                transactionId = expenseId,
                operationType = SyncQueueEntity.OP_VOID,
                payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(voidReq),
                status = SyncQueueEntity.STATUS_PENDING
            )
        )

        // Run sync: void waiting behind the failed payable gets marked WAITING_ON_FAILED
        h.repo.syncPendingTransactions()

        val voidItemBefore = h.qDao.getById(voidQueueId)
        assertNotNull(voidItemBefore)
        assertEquals(SyncQueueEntity.STATUS_FAILED, voidItemBefore?.status)
        assertEquals(SyncErrorKind.WAITING_ON_FAILED.name, voidItemBefore?.lastErrorKind)

        // Retry the earlier failed entry (reset it to PENDING with 0 retries)
        h.qDao.resetQueueItem(payQueueId)

        // Run sync again: earlier payable succeeds and is deleted; waiting void runs by itself without a second tap!
        h.repo.syncPendingTransactions()

        // Both items should be processed and removed from queue
        val remainingQueue = h.qDao.getAllQueueFlow().first()
        assertTrue("Queue must be empty after both items succeed", remainingQueue.isEmpty())

        // The transaction locally is marked void
        val localTxn = h.tDao.getById(expenseId)
        assertNotNull(localTxn)
        assertTrue("Transaction must be voided without needing a second tap", localTxn?.status == TransactionStatus.VOID.value || localTxn?.syncState == SyncState.VOID.name)
    }

    @Test
    fun debtChangingPathSetsWaitingOnFailedWhenEarlierDebtPlanFailed() = runBlocking {
        val h = SyncHarness()
        // Blocker: an earlier item with a saved debt plan that is STATUS_FAILED
        val blockerPlan = AccountingPlan(edits = listOf(CellEdit("Nov26", 5, "G", "Repaid", "ref_blocker")))
        val blockerItem = SyncQueueEntity(
            id = 100L,
            createdAt = 1000L,
            transactionId = "txn_earlier_credit",
            operationType = SyncQueueEntity.OP_LOG_CREDIT,
            payloadJson = "{}",
            status = SyncQueueEntity.STATUS_FAILED,
            retryCount = 999,
            planJson = AccountingPlanJsonAdapter.toJson(blockerPlan),
            lastErrorKind = SyncErrorKind.PARTLY_SENT.name,
            lastErrorDetail = "Earlier debt plan failed"
        )
        h.qDao.insert(blockerItem)

        // The other debt-changing path: OP_LOG_REPAYMENT
        val repReq = com.financeautomation.domain.model.LogRepaymentRequest(
            requestId = "rep_req_1",
            creditor = "Bob",
            amount = 200.0
        )
        val repItem = SyncQueueEntity(
            id = 200L,
            createdAt = 2000L,
            transactionId = "txn_repayment_1",
            operationType = SyncQueueEntity.OP_LOG_REPAYMENT,
            payloadJson = AccountingRequestJsonAdapter.repaymentRequestToJson(repReq),
            status = SyncQueueEntity.STATUS_PENDING,
            retryCount = 0
        )
        val repQueueId = h.qDao.insert(repItem)

        // Run sync
        h.repo.syncPendingTransactions()

        // The repayment item must be marked WAITING_ON_FAILED by waitsForUnfinishedPlan
        val updatedRepItem = h.qDao.getById(repQueueId)
        assertNotNull(updatedRepItem)
        assertEquals(SyncQueueEntity.STATUS_FAILED, updatedRepItem?.status)
        assertEquals(SyncErrorKind.WAITING_ON_FAILED.name, updatedRepItem?.lastErrorKind)
        assertTrue(
            "Reason must explain waiting behind earlier failed entry",
            updatedRepItem?.lastErrorDetail?.contains("Waiting behind an earlier failed entry") == true
        )
    }
}
