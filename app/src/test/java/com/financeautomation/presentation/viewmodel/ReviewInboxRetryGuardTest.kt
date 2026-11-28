package com.financeautomation.presentation.viewmodel

import androidx.lifecycle.viewModelScope
import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.model.ReviewState
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.dao.SyncQueueDao
import com.financeautomation.data.local.entity.PayableEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.data.remote.AccountingSyncExecutor
import com.financeautomation.data.remote.GoogleDriveClient
import com.financeautomation.data.repository.TransactionRepositoryImpl
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.money.FakeSheetApplier
import com.financeautomation.testutil.InMemoryInflowDao
import com.financeautomation.testutil.InMemoryLineageDao
import com.financeautomation.testutil.InMemoryPayableDao
import com.financeautomation.testutil.InMemoryQueueDao
import com.financeautomation.testutil.InMemoryTransactionDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant

/**
 * Guard tests for the production retry path triggered by the user via ReviewInboxViewModel.retryQueueItem.
 * Proves that when sheet write succeeds but network reply is lost, retrying via ReviewInboxViewModel
 * applies each rupee exactly once without duplicate rows or double deductions.
 * Also proves that if resetQueueItem clears planJson, retry causes double deduction, demonstrating
 * why retry must NEVER clear planJson.
 */
class ReviewInboxRetryGuardTest {

    private val now = Instant.parse("2026-11-22T10:00:00Z").toEpochMilli()
    private val then = now - 3_600_000L

    private class TestHarness(
        val sheet: FakeSheetApplier = FakeSheetApplier(mutableListOf("Nov26", "Config", "Subscriptions", "Trips")),
        val qDao: SyncQueueDao = InMemoryQueueDao()
    ) {
        val tDao = InMemoryTransactionDao()
        val pDao = InMemoryPayableDao()
        val iDao = InMemoryInflowDao()
        val lDao = InMemoryLineageDao()
        val nowMillis = Instant.parse("2026-11-22T10:00:00Z").toEpochMilli()
        val preferences = mutableMapOf<String, String?>()

        @Suppress("UNCHECKED_CAST")
        val prefs: PreferencesRepository = Proxy.newProxyInstance(
            PreferencesRepository::class.java.classLoader,
            arrayOf(PreferencesRepository::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getPreference" -> preferences[args!![0] as String]
                "setPreference" -> { preferences[args!![0] as String] = args[1] as String?; null }
                "getDefaultAccount" -> flowOf("Cash")
                "getDefaultAccountSync" -> "Cash"
                "getGoogleAccountEmailSync" -> "test@example.com"
                "getSpreadsheetIdSync", "getSpreadsheetIdForYearSync" -> "test_sheet_id"
                "getLastSyncTimestamp" -> flowOf(null)
                "isNeedsReviewHintDismissed" -> false
                else -> null
            }
        } as PreferencesRepository

        val sheetsClient = sheet.client()

        val repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = iDao,
            lineageDao = lDao,
            googleSheetsClient = sheetsClient,
            preferencesRepository = prefs,
            accountingSyncExecutor = AccountingSyncExecutor(
                googleSheetsClient = sheetsClient,
                googleDriveClient = GoogleDriveClient(OkHttpClient(), null),
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao,
                payableDao = pDao,
                clock = { nowMillis }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { nowMillis }
        )

        val viewModel = ReviewInboxViewModel(
            transactionRepository = repo,
            syncQueueDao = qDao,
            ioDispatcher = Dispatchers.Unconfined
        )

        suspend fun sync() = repo.syncPendingTransactions(userInitiated = true)

        suspend fun queue(): List<SyncQueueEntity> = qDao.getAllQueueFlow().first()

        fun cell(row: Int, letters: String): String =
            sheet.getCell("Nov26", row, SheetSchemaConstants.columnIndex(letters) + 1)?.toString().orEmpty()

        fun rows(): List<Int> = sheet.grid.getValue("Nov26").keys.filter { it >= 4 }.sorted()
    }

    private fun waitForRetry(viewModel: ReviewInboxViewModel) = runBlocking {
        viewModel.viewModelScope.coroutineContext[Job]?.children?.forEach { it.join() }
    }

    /**
     * Seeds an existing debit row on the sheet and local database where Asha owes the user.
     */
    private suspend fun seedOwedToMe(h: TestHarness, person: String, owed: Double, txnId: String = "txn_asha_1") {
        val serial = DateSerialUtils.toDateSerial(then)
        listOf<Any>(
            serial, 0.4, "Cash", "Dinner", "", "Food & Drink", owed, person, 0.0, owed, "Pending"
        ).forEachIndexed { index, value ->
            h.sheet.setCell("Nov26", 4, index + 1, value)
        }
        h.sheet.setCell("Nov26", 4, SheetSchemaConstants.columnIndex("AD") + 1, txnId)
        h.tDao.insert(
            TransactionEntity(
                id = txnId,
                timestamp = then,
                dateSerial = serial,
                timeSerial = 0.4,
                account = "Cash",
                merchant = "Dinner",
                category = "Food & Drink",
                totalAmount = owed,
                companions = person,
                myShare = 0.0,
                owedToMe = owed,
                status = "Pending",
                reviewState = ReviewState.CONFIRMED.name,
                syncState = SyncState.SYNCED.name,
                sheetRowIndex = 4
            )
        )
    }

    /**
     * Seeds an existing payable row on the sheet and local database where the user owes Riya.
     */
    private suspend fun seedIOwe(h: TestHarness, person: String, owed: Double, payId: String = "pay_riya_1") {
        val serial = DateSerialUtils.toDateSerial(then)
        listOf<Any>(serial, 0.4, person, "Tickets", owed, "", "Pending").forEachIndexed { index, value ->
            h.sheet.setCell("Nov26", 4, SheetSchemaConstants.columnIndex("W") + 1 + index, value)
        }
        h.sheet.setCell("Nov26", 4, SheetSchemaConstants.columnIndex("AF") + 1, payId)
        h.pDao.upsert(
            PayableEntity(
                uuid = payId,
                dateIncurredSerial = serial,
                timeSerial = 0.4,
                paidBy = person,
                whatFor = "Tickets",
                amountIOwe = owed,
                dateRepaidSerial = null,
                repaymentStatus = "Pending",
                tabName = "Nov26",
                sheetRowIndex = 4
            )
        )
    }

    @Test
    fun logCredit_retryAfterLostReply_appliedExactlyOnce() = runBlocking {
        val h = TestHarness()
        seedOwedToMe(h, "Asha", 800.0)

        // Asha pays back 300
        val res = h.repo.logCredit("Asha", 300.0, emptyList(), "Cash", "Friend settlement", "Part", then)
        assertTrue(res is Result.Success)

        // The whole settlement reaches the sheet (write 1: append inflow, write 2: edit debt)
        // and only the last reply is lost
        h.sheet.failValueWrite(2, applied = true)
        val syncRes = h.sync()
        assertTrue(syncRes is Result.Error)
        assertTrue(h.sheet.faultWasHit())

        // In production, when server reply is lost, item becomes FAILED
        val pending = h.queue().single()
        h.qDao.setStatusAndRetryCount(pending.id, SyncQueueEntity.STATUS_FAILED, 8)

        // Item is FAILED with planJson intact
        val failed = h.queue().single()
        assertEquals(SyncQueueEntity.STATUS_FAILED, failed.status)
        assertNotNull("planJson must be preserved", failed.planJson)

        // Sheet was already written: debt reduced to 500
        assertEquals(500.0, h.cell(4, "J").toDouble(), 0.001)

        // User presses Retry via ReviewInboxViewModel
        h.viewModel.retryQueueItem(failed.id)
        waitForRetry(h.viewModel)

        // Verify: queue is cleared
        assertTrue("Queue must be empty after successful retry", h.queue().isEmpty())

        // Balance on sheet changed exactly once (500.0, NOT 200.0)
        assertEquals(500.0, h.cell(4, "J").toDouble(), 0.001)

        // Balance on phone changed exactly once (500.0, NOT 200.0)
        assertEquals(500.0, h.tDao.getById("txn_asha_1")!!.owedToMe, 0.001)

        // Inflow table has exactly one row for 300
        val inflowRows = h.rows().filter { h.cell(it, "T").isNotBlank() }
        assertEquals("Exactly one inflow row on sheet", 1, inflowRows.size)
        assertEquals(300.0, h.cell(inflowRows.single(), "T").toDouble(), 0.001)
    }

    @Test
    fun logRepayment_retryAfterLostReply_appliedExactlyOnce() = runBlocking {
        val h = TestHarness()
        seedIOwe(h, "Riya", 800.0)

        // User repays 300 to Riya (1 write: edit payable row)
        val res = h.repo.logRepayment("Riya", 300.0, null, then)
        assertTrue(res is Result.Success)

        // Write reaches sheet, but reply is lost
        h.sheet.failValueWrite(1, applied = true)
        val syncRes = h.sync()
        assertTrue(syncRes is Result.Error)
        assertTrue(h.sheet.faultWasHit())

        // Item becomes FAILED in review queue
        val pending = h.queue().single()
        h.qDao.setStatusAndRetryCount(pending.id, SyncQueueEntity.STATUS_FAILED, 8)

        val failed = h.queue().single()
        assertEquals(SyncQueueEntity.STATUS_FAILED, failed.status)
        assertNotNull("planJson must be preserved", failed.planJson)

        // Sheet was already written: debt reduced to 500
        assertEquals(500.0, h.cell(4, "AA").toDouble(), 0.001)

        // User presses Retry via ReviewInboxViewModel
        h.viewModel.retryQueueItem(failed.id)
        waitForRetry(h.viewModel)

        // Verify: queue is cleared
        assertTrue("Queue must be empty after retry", h.queue().isEmpty())

        // Balance on sheet changed exactly once (500.0, NOT 200.0)
        assertEquals(500.0, h.cell(4, "AA").toDouble(), 0.001)

        // Balance on phone changed exactly once (500.0, NOT 200.0)
        assertEquals(500.0, h.pDao.getByUuid("pay_riya_1")!!.amountIOwe, 0.001)

        // No extra rows added
        val payableRows = h.rows().filter { h.cell(it, "AF").isNotBlank() }
        assertEquals(1, payableRows.size)
    }

    @Test
    fun logPayable_retryAfterLostReply_appliedExactlyOnce() = runBlocking {
        val h = TestHarness()
        seedOwedToMe(h, "Asha", 800.0)

        // Asha pays 300 for user (netted against Asha's 800 debt)
        // Writes: write 1 = append debit, write 2 = append payable, write 3 = edit (debt 800 -> 500)
        val res = h.repo.logPayable("Asha", 300.0, "Dinner", then, "Food & Drink")
        assertTrue(res is Result.Success)

        // The whole payable reaches sheet and only the reply is lost
        h.sheet.failValueWrite(3, applied = true)
        val syncRes = h.sync()
        assertTrue(syncRes is Result.Error)
        assertTrue(h.sheet.faultWasHit())

        // Item becomes FAILED in review queue
        val pending = h.queue().single()
        h.qDao.setStatusAndRetryCount(pending.id, SyncQueueEntity.STATUS_FAILED, 8)

        val failed = h.queue().single()
        assertEquals(SyncQueueEntity.STATUS_FAILED, failed.status)
        assertNotNull("planJson must be preserved", failed.planJson)

        // Sheet was already written: debt reduced to 500
        assertEquals(500.0, h.cell(4, "J").toDouble(), 0.001)

        // User presses Retry via ReviewInboxViewModel
        h.viewModel.retryQueueItem(failed.id)
        waitForRetry(h.viewModel)

        // Verify: queue is cleared
        assertTrue("Queue must be empty after retry", h.queue().isEmpty())

        // Balance on sheet changed exactly once (500.0, NOT 200.0)
        assertEquals(500.0, h.cell(4, "J").toDouble(), 0.001)

        // Balance on phone changed exactly once (500.0, NOT 200.0)
        assertEquals(500.0, h.tDao.getById("txn_asha_1")!!.owedToMe, 0.001)
    }

    private class FaultyQueueDao(val inner: InMemoryQueueDao = InMemoryQueueDao()) : SyncQueueDao by inner {
        override suspend fun resetQueueItem(id: Long) {
            inner.resetQueueItem(id)
            // Clearing planJson on reset causes double deduction (the bug introduced in 0e859d81)
            inner.queue[id]?.let { inner.queue[id] = it.copy(planJson = null) }
        }
    }

    @Test
    fun retryFailsWithDoubleApplicationIfResetClearsPlanJson() = runBlocking {
        val faultyQueueDao = FaultyQueueDao()
        val h = TestHarness(qDao = faultyQueueDao)
        seedOwedToMe(h, "Asha", 800.0)

        // Asha pays back 300
        h.repo.logCredit("Asha", 300.0, emptyList(), "Cash", "Friend settlement", "Part", then)

        // The whole settlement reaches sheet and reply is lost
        h.sheet.failValueWrite(2, applied = true)
        h.sync()

        // Item becomes FAILED in review queue
        val pending = h.queue().single()
        h.qDao.setStatusAndRetryCount(pending.id, SyncQueueEntity.STATUS_FAILED, 8)

        val failed = h.queue().single()
        assertEquals(500.0, h.cell(4, "J").toDouble(), 0.001)

        // User retries with faulty DAO that clears planJson
        h.viewModel.retryQueueItem(failed.id)
        waitForRetry(h.viewModel)

        // PROOF: Clearing planJson on reset caused double subtraction!
        // The sheet debt was reduced by 300 a second time: 500 -> 200!
        assertEquals("Double deduction occurs when planJson is cleared", 200.0, h.cell(4, "J").toDouble(), 0.001)
    }
}
