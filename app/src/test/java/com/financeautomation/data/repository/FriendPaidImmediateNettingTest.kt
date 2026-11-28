package com.financeautomation.data.repository

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.entity.PayableEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.domain.utils.AccountingUtils
import com.financeautomation.money.FakeSheetApplier
import com.financeautomation.testutil.InMemoryInflowDao
import com.financeautomation.testutil.InMemoryLineageDao
import com.financeautomation.testutil.InMemoryPayableDao
import com.financeautomation.testutil.InMemoryQueueDao
import com.financeautomation.testutil.InMemoryTransactionDao
import com.financeautomation.testutil.createTestAccountingSyncExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.ZoneId

/**
 * Tests verifying that "Friend paid for me" offsets debts at once on the phone,
 * even when offline, and delivers netting cleanly to the sheet exactly once.
 */
class FriendPaidImmediateNettingTest {

    private val currentTab = "Nov26"
    private val fixedInstant = Instant.parse("2026-11-22T10:00:00Z")
    private val nowMillis: Long get() = fixedInstant.toEpochMilli()
    private val fixedDateSerial: Int = DateSerialUtils.toDateSerial(nowMillis)
    private val fixedTimeSerial: Double = DateSerialUtils.toTimeSerial(nowMillis)

    private lateinit var fakeSheet: FakeSheetApplier
    private lateinit var sheets: GoogleSheetsClient
    private lateinit var tDao: InMemoryTransactionDao
    private lateinit var qDao: InMemoryQueueDao
    private lateinit var iDao: InMemoryInflowDao
    private lateinit var lDao: InMemoryLineageDao
    private lateinit var pDao: InMemoryPayableDao
    private lateinit var repo: TransactionRepositoryImpl

    @Before
    fun setUp() {
        com.financeautomation.core.utils.Diagnostics.clear()
        fakeSheet = FakeSheetApplier(mutableListOf(currentTab, "Config", "Subscriptions", "Trips"))
        sheets = fakeSheet.client()
        tDao = InMemoryTransactionDao()
        qDao = InMemoryQueueDao()
        iDao = InMemoryInflowDao()
        lDao = InMemoryLineageDao()
        pDao = InMemoryPayableDao()

        val preferences = mutableMapOf<String, String?>()
        preferences[PreferencesRepository.KEY_DEFAULT_ACCOUNT] = "Cash"
        preferences["spreadsheet_id"] = "test_sheet_id"
        preferences[PreferencesRepository.KEY_LEDGER_CONFIRMED_WORKBOOK_ID] = "test_sheet_id"

        @Suppress("UNCHECKED_CAST")
        val prefs: PreferencesRepository = Proxy.newProxyInstance(
            PreferencesRepository::class.java.classLoader,
            arrayOf(PreferencesRepository::class.java)
        ) { _, method, args ->
            when {
                method.name == "getPreference" -> preferences[args!![0] as String]
                method.name == "setPreference" -> { preferences[args!![0] as String] = args[1] as String?; null }
                method.name == "getDefaultAccount" -> flowOf("Cash")
                method.name == "getDefaultAccountSync" -> "Cash"
                method.name == "getGoogleAccountEmailSync" -> "test@example.com"
                method.name == "getSpreadsheetIdSync" || method.name == "getSpreadsheetIdForYearSync" -> "test_sheet_id"
                else -> null
            }
        } as PreferencesRepository

        repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = iDao,
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountingSyncExecutor = createTestAccountingSyncExecutor(
                sheetsClient = sheets,
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { nowMillis }
        )
    }

    private fun setCell(tab: String, row: Int, colLetter: String, value: Any?) {
        fakeSheet.setCell(tab, row, SheetSchemaConstants.columnIndex(colLetter) + 1, value)
    }

    private suspend fun currentOwedToMeTotal(): Double {
        return tDao.getOpenDebits().sumOf { it.owedToMe }
    }

    private suspend fun currentIOweTotal(): Double {
        return pDao.getAll().filter {
            it.repaymentStatus.equals("Pending", ignoreCase = true) ||
                it.repaymentStatus.equals("Partial", ignoreCase = true)
        }.sumOf { it.amountIOwe }
    }

    private suspend fun setupExistingDebitOnSheetAndLocal(
        uuid: String,
        amount: Double,
        creditor: String,
        rowNumber: Int = 4
    ): TransactionEntity {
        val debitTxn = TransactionEntity(
            id = uuid,
            timestamp = nowMillis - 3600_000,
            dateSerial = fixedDateSerial,
            timeSerial = fixedTimeSerial,
            account = "Cash",
            merchant = "Groceries with $creditor",
            tripTag = "",
            category = "Groceries",
            totalAmount = amount * 2,
            companions = creditor,
            myShare = amount,
            owedToMe = amount,
            status = TransactionStatus.PENDING.value,
            sourcePackage = "",
            reviewState = "CONFIRMED",
            syncState = SyncState.SYNCED.name,
            sheetRowIndex = rowNumber
        )
        tDao.insert(debitTxn)

        // Seed sheet with this debit
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_DATE, fixedDateSerial)
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_TIME, fixedTimeSerial)
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_ACCOUNT, "Cash")
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_DESCRIPTION, "Groceries with $creditor")
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_CATEGORY, "Groceries")
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_TOTAL_AMOUNT, amount * 2)
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_COMPANIONS, creditor)
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_MY_SHARE, amount)
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME, amount)
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_STATUS, "Pending")
        setCell(currentTab, rowNumber, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, uuid)

        return debitTxn
    }

    // 1. Friend owes 800 and pays 300 for you: phone shows 500 owed to you and nothing you owe, before and after sync
    @Test
    fun friendOwes800_pays300ForYou_phoneShows500OwedToYou_andNothingYouOwe_beforeAndAfterSync() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        assertEquals(800.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        // Bob pays 300 for me offline
        val logRes = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis)
        assertTrue(logRes is Result.Success)
        val payId = (logRes as Result.Success).data
        val txnId = AccountingUtils.linkedExpenseIdForPayable(payId)!!

        // Phone immediately shows netted balances before any sync
        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        val localDebitBeforeSync = tDao.getById(debitId)!!
        assertEquals(500.0, localDebitBeforeSync.owedToMe, 0.001)
        assertEquals("Pending", localDebitBeforeSync.status)

        val localPayableBeforeSync = pDao.getAll().first { it.uuid == payId }
        assertEquals(0.0, localPayableBeforeSync.amountIOwe, 0.001)
        assertEquals("Repaid", localPayableBeforeSync.repaymentStatus)

        // Sync pending transactions to sheet
        repo.syncPendingTransactions(userInitiated = true)

        // Phone still shows 500 owed to me and nothing I owe after sync
        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        // Sheet verification:
        // Table 1 row 4: owedToMe updated to 500
        val sheetOwedToMe = (fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble()
        assertEquals(500.0, sheetOwedToMe, 0.001)

        // New debit appended for the expense
        val expRow = tDao.getById(txnId)?.sheetRowIndex ?: 5
        assertEquals(300.0, (fakeSheet.getCell(currentTab, expRow, SheetSchemaConstants.COL_LETTER_DEBIT_TOTAL_AMOUNT) as Number).toDouble(), 0.001)
        assertEquals(300.0, (fakeSheet.getCell(currentTab, expRow, SheetSchemaConstants.COL_LETTER_DEBIT_MY_SHARE) as Number).toDouble(), 0.001)
        assertEquals(0.0, (fakeSheet.getCell(currentTab, expRow, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble(), 0.001)

        // New payable appended with amountIOwe = 0.0 and Repaid
        val pRow = pDao.getAll().first { it.uuid == payId }.sheetRowIndex ?: 4
        assertEquals(0.0, (fakeSheet.getCell(currentTab, pRow, SheetSchemaConstants.COL_LETTER_PAYABLE_AMOUNT_I_OWE) as Number).toDouble(), 0.001)
        assertEquals("Repaid", fakeSheet.getCell(currentTab, pRow, SheetSchemaConstants.COL_LETTER_PAYABLE_STATUS))
    }

    // 2. Payment larger than what the friend owes: offsets full debt, remaining goes to I owe
    @Test
    fun paymentLargerThanWhatFriendOwes_offsetsFullDebt_andShowsRemainingIOwe() = runBlocking {
        val debitId = "debit_bob_200"
        setupExistingDebitOnSheetAndLocal(debitId, 200.0, "Bob", rowNumber = 4)

        assertEquals(200.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        // Bob pays 500 for me
        val logRes = repo.logFriendPaid("Bob", 500.0, "Dinner", nowMillis)
        assertTrue(logRes is Result.Success)
        val payId = (logRes as Result.Success).data

        // Phone immediately shows 0 owed to me, and 300 I owe
        assertEquals(0.0, currentOwedToMeTotal(), 0.001)
        assertEquals(300.0, currentIOweTotal(), 0.001)

        val localDebitBeforeSync = tDao.getById(debitId)!!
        assertEquals(0.0, localDebitBeforeSync.owedToMe, 0.001)
        assertEquals("Settled", localDebitBeforeSync.status)

        val localPayableBeforeSync = pDao.getAll().first { it.uuid == payId }
        assertEquals(300.0, localPayableBeforeSync.amountIOwe, 0.001)
        assertEquals("Pending", localPayableBeforeSync.repaymentStatus)

        // Deliver to sheet
        repo.syncPendingTransactions(userInitiated = true)

        // Balances match after sync
        assertEquals(0.0, currentOwedToMeTotal(), 0.001)
        assertEquals(300.0, currentIOweTotal(), 0.001)

        // Sheet verification
        assertEquals(0.0, (fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble(), 0.001)
        assertEquals("Settled", fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_STATUS))

        val pRow = pDao.getAll().first { it.uuid == payId }.sheetRowIndex ?: 4
        assertEquals(300.0, (fakeSheet.getCell(currentTab, pRow, SheetSchemaConstants.COL_LETTER_PAYABLE_AMOUNT_I_OWE) as Number).toDouble(), 0.001)
        assertEquals("Pending", fakeSheet.getCell(currentTab, pRow, SheetSchemaConstants.COL_LETTER_PAYABLE_STATUS))
    }

    // 3. Two entries saved offline in a row: nets sequentially and delivers both cleanly
    @Test
    fun twoEntriesSavedOfflineInARow_netsSequentiallyAndDeliversBoth() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        // Entry 1: Bob pays 300 offline
        val res1 = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis)
        assertTrue(res1 is Result.Success)
        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        // Entry 2: Bob pays 200 offline
        val res2 = repo.logFriendPaid("Bob", 200.0, "Coffee", nowMillis + 60_000)
        assertTrue(res2 is Result.Success)
        assertEquals(300.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        assertEquals(2, qDao.getAllPending().size)

        // Now sync both entries
        repo.syncPendingTransactions(userInitiated = true)

        // Queue emptied
        assertTrue(qDao.getAllQueueFlow().first().isEmpty())

        // Balances maintained
        assertEquals(300.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        // Sheet shows debit netted to 300
        assertEquals(300.0, (fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble(), 0.001)
    }

    // 4. Connection lost after sheet write, then retry: skips duplicate writes
    @Test
    fun connectionLostAfterSheetWrite_thenRetry_skipsDuplicateWrite() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        val logRes = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val payId = logRes.data
        val qItem = qDao.getAllQueueFlow().first().single()

        // Execute delivery directly against the sheet to simulate sheet write completed
        val executor = createTestAccountingSyncExecutor(
            sheetsClient = sheets,
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao
        )
        val firstSync = executor.executeLogPayable(qItem, "test_sheet_id", currentTab)
        assertTrue(firstSync is Result.Success)

        // Simulate lost connection: queue item was NOT deleted, retry count incremented
        qDao.setStatusError(qItem.id, SyncQueueEntity.STATUS_PENDING, 1, "NETWORK_ERROR", "Connection lost")

        val initialSheetRows = fakeSheet.getRows(currentTab).size

        // Retry via repository sync
        repo.syncPendingTransactions(userInitiated = true)

        // Replay detected edits and appends were already written; queue deleted cleanly
        assertTrue(qDao.getAllQueueFlow().first().isEmpty())
        assertEquals(initialSheetRows, fakeSheet.getRows(currentTab).size)

        // Balances match
        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)
    }

    // 5. Reconcile while waiting: does not undo netting or apply twice
    @Test
    fun reconcileWhileWaiting_doesNotUndoNettingOrApplyTwice() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        // Bob pays 300 offline
        val logRes = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val payId = logRes.data

        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        // Reconcile while entry is still queued: sheet still has 800, but local netted value must NOT be undone
        val recOutcome = repo.reconcileWithSheet()
        assertTrue(recOutcome is Result.Success)

        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)
        assertEquals(500.0, tDao.getById(debitId)!!.owedToMe, 0.001)

        // Deliver entry to sheet
        repo.syncPendingTransactions(userInitiated = true)
        assertTrue(qDao.getAllQueueFlow().first().isEmpty())

        // Reconcile after sync
        val recOutcome2 = repo.reconcileWithSheet()
        assertTrue(recOutcome2 is Result.Success)

        // Netting is not applied twice
        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)
    }

    // 6. Discard: puts every local balance back exactly as sheet says
    @Test
    fun discard_putsEveryLocalBalanceBackExactlyAsSheetSays() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        val logRes = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val payId = logRes.data
        val txnId = AccountingUtils.linkedExpenseIdForPayable(payId)!!
        val qItem = qDao.getAllQueueFlow().first().single()

        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        // Discard the queued item
        val discardRes = repo.discardQueueItem(qItem.id)
        assertTrue(discardRes is Result.Success)

        // Queue emptied
        assertTrue(qDao.getAllQueueFlow().first().isEmpty())

        // Balances restored to sheet state (800 owed to me, 0 I owe)
        assertEquals(800.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        val restoredDebit = tDao.getById(debitId)!!
        assertEquals(800.0, restoredDebit.owedToMe, 0.001)
        assertEquals("Pending", restoredDebit.status)

        // Un-synced payable deleted
        assertNull(pDao.getAll().firstOrNull { it.uuid == payId })

        // Expense transaction voided
        assertEquals("Void", tDao.getById(txnId)!!.status)
    }

    // 7. Permanent failure: puts every local balance back exactly as sheet says
    @Test
    fun permanentFailure_putsEveryLocalBalanceBackExactlyAsSheetSays() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        val logRes = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val payId = logRes.data

        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        // Cause permanent failure on sheet write via 400 Bad Request
        fakeSheet.onRequest = { _, url ->
            if (url.contains("batchUpdate") || url.contains("append")) {
                Pair(400, """{"error":{"code":400,"message":"Invalid request: permanent failure"}}""")
            } else null
        }

        repo.syncPendingTransactions(userInitiated = true)

        val failedItem = qDao.getAllQueueFlow().first().single()
        assertEquals(SyncQueueEntity.STATUS_FAILED, failedItem.status)

        // Balances reverted to sheet state: debit restored to 800
        assertEquals(800.0, currentOwedToMeTotal(), 0.001)
        val restoredDebit = tDao.getById(debitId)!!
        assertEquals(800.0, restoredDebit.owedToMe, 0.001)
        assertEquals("Pending", restoredDebit.status)

        // Payable restored to full un-netted amount (300) Pending
        val restoredPayable = pDao.getAll().first { it.uuid == payId }
        assertEquals(300.0, restoredPayable.amountIOwe, 0.001)
        assertEquals("Pending", restoredPayable.repaymentStatus)
    }

    // A1. Sheet changed before delivery: plans against fresh sheet, ends with sheet 400 and phone 400, queue empty
    @Test
    fun sheetChangedBeforeDelivery_plansAgainstFreshSheet_endsWithSheet400AndPhone400_queueEmpty() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        val logRes = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val payId = logRes.data

        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)

        // Someone changed the sheet row 4 owed amount from 800 to 700 before delivery
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME, 700.0)

        // Sync runs: plans fresh against sheet value (700 - 300 = 400), delivers cleanly
        repo.syncPendingTransactions(userInitiated = true)

        // Queue is empty
        assertTrue(qDao.getAllQueueFlow().first().isEmpty())

        // Sheet ends with 400
        val sheetOwed = (fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble()
        assertEquals(400.0, sheetOwed, 0.001)

        // Phone ends with 400
        assertEquals(400.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)
        val localDebit = tDao.getById(debitId)!!
        assertEquals(400.0, localDebit.owedToMe, 0.001)
        assertEquals("Pending", localDebit.status)

        // Payable fully repaid
        val localPayable = pDao.getAll().first { it.uuid == payId }
        assertEquals(0.0, localPayable.amountIOwe, 0.001)
        assertEquals("Repaid", localPayable.repaymentStatus)
    }

    // A2: Two offline entries (300 then 200) on a debt of 800; discard the first while both wait.
    // Right after discard phone shows 600; after sync sheet 600 and phone 600, queue empty.
    @Test
    fun twoOfflineEntries_discardFirstWhileWaiting_phoneShows600_afterSyncSheet600Phone600_queueEmpty() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        // Entry 1: Bob pays 300 offline
        val res1 = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val qItem1 = qDao.getAllPending().first { it.transactionId == res1.data }
        assertEquals(500.0, currentOwedToMeTotal(), 0.001)

        // Entry 2: Bob pays 200 offline
        val res2 = repo.logFriendPaid("Bob", 200.0, "Coffee", nowMillis + 60_000) as Result.Success
        val qItem2 = qDao.getAllPending().first { it.transactionId == res2.data }
        assertEquals(300.0, currentOwedToMeTotal(), 0.001)

        // Discard first entry while waiting
        val discardRes = repo.discardQueueItem(qItem1.id)
        assertTrue(discardRes is Result.Success)

        // Right after discard phone shows 600 (only entry 2 waiting)
        assertEquals(600.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)
        val debitAfterDiscard = tDao.getById(debitId)!!
        assertEquals(600.0, debitAfterDiscard.owedToMe, 0.001)

        // Sync pending transactions
        repo.syncPendingTransactions(userInitiated = true)

        // Queue empty
        assertTrue(qDao.getAllQueueFlow().first().isEmpty())

        // Sheet 600
        val sheetOwed = (fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble()
        assertEquals(600.0, sheetOwed, 0.001)

        // Phone 600
        assertEquals(600.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)
        assertEquals(600.0, tDao.getById(debitId)!!.owedToMe, 0.001)
    }

    // A3: Same two entries (300 then 200), the first write refused with HTTP 400.
    // While first is failed, phone shows 600 (only waiting 200 applied); after retry both deliver, sheet and phone 300.
    @Test
    fun twoOfflineEntries_firstRefusedHttp400_phoneShows600_afterRetryBothDeliverSheetAndPhone300() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        // Entry 1: 300
        val res1 = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val qItem1 = qDao.getAllPending().first { it.transactionId == res1.data }

        // Entry 2: 200
        val res2 = repo.logFriendPaid("Bob", 200.0, "Coffee", nowMillis + 60_000) as Result.Success
        val qItem2 = qDao.getAllPending().first { it.transactionId == res2.data }

        assertEquals(300.0, currentOwedToMeTotal(), 0.001)

        // Cause HTTP 400 failure on first item
        var failFirst = true
        fakeSheet.onRequest = { _, url ->
            if (failFirst && (url.contains("batchUpdate") || url.contains("append"))) {
                failFirst = false
                Pair(400, """{"error":{"code":400,"message":"Bad Request: first write refused"}}""")
            } else null
        }

        repo.syncPendingTransactions(userInitiated = true)

        // First item failed, second waited on it
        val item1AfterSync = qDao.getById(qItem1.id)!!
        assertEquals(SyncQueueEntity.STATUS_FAILED, item1AfterSync.status)

        // Phone shows 600: first item failed (offsets 0), waiting 200 offset stays applied!
        assertEquals(600.0, currentOwedToMeTotal(), 0.001)
        assertEquals(300.0, currentIOweTotal(), 0.001)
        assertEquals(600.0, tDao.getById(debitId)!!.owedToMe, 0.001)

        // Retry the first failed item
        val retryRes = repo.retryQueueItem(qItem1.id)
        assertTrue(retryRes is Result.Success)

        // Phone brings back the offset: 300
        assertEquals(300.0, currentOwedToMeTotal(), 0.001)

        // Sync again: both deliver cleanly
        fakeSheet.onRequest = null
        repo.syncPendingTransactions(userInitiated = true)

        // Queue empty
        assertTrue(qDao.getAllQueueFlow().first().isEmpty())

        // Sheet 300, phone 300
        val sheetOwed = (fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble()
        assertEquals(300.0, sheetOwed, 0.001)
        assertEquals(300.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)
        assertEquals(300.0, tDao.getById(debitId)!!.owedToMe, 0.001)
    }

    // A3 Variant: First fails twice with a newer entry saved in between; does not erase newer offset
    @Test
    fun firstFailsTwiceWithNewerEntrySavedInBetween_doesNotEraseNewerOffset() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        // Entry 1: 300
        val res1 = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val qItem1 = qDao.getAllPending().first { it.transactionId == res1.data }

        // First failure: fail only the first item
        var failFirstOnly = true
        fakeSheet.onRequest = { _, url ->
            if (failFirstOnly && (url.contains("batchUpdate") || url.contains("append"))) {
                failFirstOnly = false
                Pair(400, """{"error":{"code":400,"message":"Refused"}}""")
            } else null
        }
        repo.syncPendingTransactions(userInitiated = true)
        assertEquals(SyncQueueEntity.STATUS_FAILED, qDao.getById(qItem1.id)!!.status)
        assertEquals(800.0, currentOwedToMeTotal(), 0.001)

        // Newer entry saved in between: Bob pays 200
        val res2 = repo.logFriendPaid("Bob", 200.0, "Coffee", nowMillis + 60_000) as Result.Success
        val qItem2 = qDao.getAllPending().first { it.transactionId == res2.data }
        assertEquals(600.0, currentOwedToMeTotal(), 0.001)

        // Retry first entry, but it fails a second time (second item waits behind it)
        failFirstOnly = true
        repo.retryQueueItem(qItem1.id)
        repo.syncPendingTransactions(userInitiated = true)
        assertEquals(SyncQueueEntity.STATUS_FAILED, qDao.getById(qItem1.id)!!.status)

        // Phone MUST still show 600: the second failure does not overwrite newer offset with old snapshot!
        assertEquals(600.0, currentOwedToMeTotal(), 0.001)
        assertEquals(600.0, tDao.getById(debitId)!!.owedToMe, 0.001)

        // When finally retried without failure: both deliver cleanly to 300
        fakeSheet.onRequest = null
        repo.retryQueueItem(qItem1.id)
        repo.syncPendingTransactions(userInitiated = true)

        assertTrue(qDao.getAllQueueFlow().first().isEmpty())
        val sheetOwed = (fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble()
        assertEquals(300.0, sheetOwed, 0.001)
        assertEquals(300.0, currentOwedToMeTotal(), 0.001)
    }

    // A4: A debt from previous year still Pending on phone (carry not yet applied here).
    // The entry is delivered into current workbook, old year row is untouched.
    @Test
    fun debtFromPreviousYearStillPendingLocally_entryDeliveredIntoCurrentWorkbookAndOldYearUntouched() = runBlocking {
        // Old year debit (Dec 2025)
        val oldYearInstant = Instant.parse("2025-12-15T10:00:00Z")
        val oldYearDateSerial = DateSerialUtils.toDateSerial(oldYearInstant.toEpochMilli())
        val oldDebit = TransactionEntity(
            id = "debit_bob_2025",
            timestamp = oldYearInstant.toEpochMilli(),
            dateSerial = oldYearDateSerial,
            timeSerial = 0.5,
            account = "Cash",
            merchant = "Trip 2025 with Bob",
            tripTag = "",
            category = "Travel",
            totalAmount = 1000.0,
            companions = "Bob",
            myShare = 500.0,
            owedToMe = 500.0,
            status = TransactionStatus.PENDING.value,
            sourcePackage = "",
            reviewState = "CONFIRMED",
            syncState = SyncState.SYNCED.name,
            sheetRowIndex = 4
        )
        tDao.insert(oldDebit)

        // Bob pays 300 in 2026 (Nov26)
        val logRes = repo.logFriendPaid("Bob", 300.0, "Lunch 2026", nowMillis) as Result.Success
        val payId = logRes.data

        // Phone netting preview does NOT touch previous year debit
        val oldDebitLocal = tDao.getById("debit_bob_2025")!!
        assertEquals(500.0, oldDebitLocal.owedToMe, 0.001)
        assertEquals("Pending", oldDebitLocal.status)

        // Deliver entry into 2026 sheet
        repo.syncPendingTransactions(userInitiated = true)

        // Queue empty
        assertTrue(qDao.getAllQueueFlow().first().isEmpty())

        // Old year row remains completely untouched (500 owed)
        assertEquals(500.0, tDao.getById("debit_bob_2025")!!.owedToMe, 0.001)

        // 2026 payable delivered as pure payable (since no 2026 candidate debits existed)
        val localPayable = pDao.getAll().first { it.uuid == payId }
        assertEquals(300.0, localPayable.amountIOwe, 0.001)
        assertEquals("Pending", localPayable.repaymentStatus)
    }

    // Write applied but reply lost, then refresh before retry: no double subtraction
    @Test
    fun writeAppliedButReplyLost_refreshBeforeRetry_noDoubleSubtraction() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        val logRes = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val payId = logRes.data
        val qItem = qDao.getAllPending().single()

        assertEquals(500.0, currentOwedToMeTotal(), 0.001)

        // Execute delivery directly to sheet simulating write succeeded on sheet
        val executor = createTestAccountingSyncExecutor(
            sheetsClient = sheets,
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao
        )
        val writeRes = executor.executeLogPayable(qItem, "test_sheet_id", currentTab)
        assertTrue(writeRes is Result.Success)

        // Sheet now has 500
        assertEquals(500.0, (fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble(), 0.001)

        // Reply lost: queue item remains PENDING
        // Refresh / reconcile runs before retry:
        val recRes = repo.reconcileWithSheet()
        assertTrue(recRes is Result.Success)

        // NO double subtraction: phone still shows 500!
        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)
        assertEquals(500.0, tDao.getById(debitId)!!.owedToMe, 0.001)
    }

    // Write applied, replies lost until the item is FAILED, then refresh: phone equals sheet
    @Test
    fun writeApplied_repliesLostUntilFailed_refresh_phoneEqualsSheet() = runBlocking {
        val debitId = "debit_bob_800"
        setupExistingDebitOnSheetAndLocal(debitId, 800.0, "Bob", rowNumber = 4)

        val logRes = repo.logFriendPaid("Bob", 300.0, "Lunch", nowMillis) as Result.Success
        val payId = logRes.data
        val qItem = qDao.getAllPending().single()

        // Write applied to sheet
        val executor = createTestAccountingSyncExecutor(
            sheetsClient = sheets,
            syncQueueDao = qDao,
            lineageDao = lDao,
            transactionDao = tDao
        )
        executor.executeLogPayable(qItem, "test_sheet_id", currentTab)

        // Sheet has 500
        assertEquals(500.0, (fakeSheet.getCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_OWED_TO_ME) as Number).toDouble(), 0.001)

        // Replies lost until item is marked FAILED
        qDao.setStatusError(qItem.id, SyncQueueEntity.STATUS_FAILED, 8, "NETWORK_ERROR", "Max retries exceeded")

        // Reconcile / refresh from sheet
        val recRes = repo.reconcileWithSheet()
        assertTrue(recRes is Result.Success)

        // Phone equals sheet: 500
        assertEquals(500.0, currentOwedToMeTotal(), 0.001)
        assertEquals(0.0, currentIOweTotal(), 0.001)
        assertEquals(500.0, tDao.getById(debitId)!!.owedToMe, 0.001)
    }
}
