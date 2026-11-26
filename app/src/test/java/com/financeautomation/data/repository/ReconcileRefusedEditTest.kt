package com.financeautomation.data.repository

import com.financeautomation.core.model.Result
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.utils.SyncErrorKind
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.testutil.ScriptedSheetsServer
import com.financeautomation.testutil.SyncHarness
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconcileRefusedEditTest {

    private fun snapshot(tab: String, description: String, category: String, amount: Double, uuid: String): String =
        """{"valueRanges":[
            {"range":"'$tab'!A4:L","majorDimension":"ROWS","values":[[46000,0.5,"SBI","$description","","$category",$amount,"Personal",$amount,0,"Personal",""]]},
            {"range":"'$tab'!AD4:AD","majorDimension":"ROWS","values":[["$uuid"]]},
            {"range":"'$tab'!N4:U","majorDimension":"ROWS","values":[]},
            {"range":"'$tab'!AE4:AE","majorDimension":"ROWS","values":[]},
            {"range":"'$tab'!W4:AC","majorDimension":"ROWS","values":[]},
            {"range":"'$tab'!AF4:AF","majorDimension":"ROWS","values":[]}
        ]}"""

    private fun SyncHarness.serveSnapshot(description: String, category: String, amount: Double, uuid: String) {
        val tab = ScriptedSheetsServer.currentTab()
        server.customRead = { call ->
            if (call.url.contains("values:batchGet")) snapshot(tab, description, category, amount, uuid) else null
        }
    }

    private suspend fun SyncHarness.saveSyncedRow(id: String, category: String, amount: Double) {
        val synced = expense(id).copy(category = category, totalAmount = amount, myShare = amount, syncState = SyncState.SYNCED, sheetRowIndex = 4)
        tDao.insert(TransactionEntity.fromDomain(synced))
    }

    @Test
    fun refusedEditReceivesSheetValuesWhilePreservingFailedQueueCardWithoutResending() = runBlocking {
        val h = SyncHarness()
        h.saveSyncedRow("txn_refused", category = "Travel", amount = 40.0)

        // Queue item representing an edit refused due to sheet having changed
        h.qDao.insert(
            SyncQueueEntity(
                transactionId = "txn_refused",
                operationType = SyncQueueEntity.OP_UPDATE,
                payloadJson = "txn_refused",
                status = SyncQueueEntity.STATUS_FAILED,
                retryCount = 999,
                lastErrorKind = SyncErrorKind.EDIT_SHEET_CHANGED.name,
                lastErrorDetail = "Sheet changed"
            )
        )

        // The sheet has newer values: category Food & Drink, amount 55.0
        h.serveSnapshot("Lunch", "Food & Drink", 55.0, uuid = "txn_refused")

        val res = h.repo.reconcileWithSheet()
        assertTrue("Reconcile should succeed", res is Result.Success)

        // Local transaction must receive the latest sheet values
        val local = h.tDao.rows["txn_refused"]
        assertEquals("Local row must update to sheet category", "Food & Drink", local?.category)
        assertEquals("Local row must update to sheet amount", 55.0, local?.totalAmount ?: 0.0, 0.001)
        assertEquals("Local row must update to sheet description", "Lunch", local?.merchant)

        // Failed card in queue must be preserved
        assertEquals("Queue item must be kept for failed card", 1, h.qDao.queue.size)
        val queueItem = h.qDao.queue.values.single()
        assertEquals("Queue item must remain in STATUS_FAILED so it is not resent", SyncQueueEntity.STATUS_FAILED, queueItem.status)
        assertEquals(SyncErrorKind.EDIT_SHEET_CHANGED.name, queueItem.lastErrorKind)
        assertEquals("Sheet changed", queueItem.lastErrorDetail)
    }

    @Test
    fun refusedEditDebtCarriedReceivesSheetValues() = runBlocking {
        val h = SyncHarness()
        h.saveSyncedRow("txn_carried", category = "General", amount = 100.0)

        // Queue item representing an edit refused due to debt being carried forward
        h.qDao.insert(
            SyncQueueEntity(
                transactionId = "txn_carried",
                operationType = SyncQueueEntity.OP_UPDATE,
                payloadJson = "txn_carried",
                status = SyncQueueEntity.STATUS_FAILED,
                retryCount = 999,
                lastErrorKind = SyncErrorKind.EDIT_CARRIED.name,
                lastErrorDetail = "Debt carried"
            )
        )

        h.serveSnapshot("Dinner", "Food & Drink", 120.0, uuid = "txn_carried")

        val res = h.repo.reconcileWithSheet()
        assertTrue("Reconcile should succeed", res is Result.Success)

        val local = h.tDao.rows["txn_carried"]
        assertEquals("Food & Drink", local?.category)
        assertEquals(120.0, local?.totalAmount ?: 0.0, 0.001)

        assertEquals(1, h.qDao.queue.size)
        assertEquals(SyncQueueEntity.STATUS_FAILED, h.qDao.queue.values.single().status)
    }
}
