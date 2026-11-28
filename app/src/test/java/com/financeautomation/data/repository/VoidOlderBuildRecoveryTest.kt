package com.financeautomation.data.repository

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.entity.PayableEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.data.remote.AccountingRequestJsonAdapter
import com.financeautomation.data.remote.GoogleSheetsClient
import com.financeautomation.domain.model.VoidExpenseRequest
import com.financeautomation.domain.repository.PreferencesRepository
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.ZoneId

class VoidOlderBuildRecoveryTest {

    private val kolkataZone = ZoneId.of("Asia/Kolkata")
    private val fixedInstant = Instant.parse("2026-11-22T10:00:00Z")
    private val currentTab = "Nov26"
    private val oldTab = "May26"

    private lateinit var fakeSheet: FakeSheetApplier
    private lateinit var sheets: GoogleSheetsClient
    private lateinit var tDao: InMemoryTransactionDao
    private lateinit var qDao: InMemoryQueueDao
    private lateinit var iDao: InMemoryInflowDao
    private lateinit var lDao: InMemoryLineageDao
    private lateinit var pDao: InMemoryPayableDao
    private lateinit var repo: TransactionRepositoryImpl

    private val nowMillis: Long get() = fixedInstant.toEpochMilli()
    private val fixedDateSerial: Int = DateSerialUtils.toDateSerial(nowMillis)
    private val fixedTimeSerial: Double = DateSerialUtils.toTimeSerial(nowMillis)

    @Before
    fun setUp() {
        com.financeautomation.core.utils.Diagnostics.clear()
        fakeSheet = FakeSheetApplier(mutableListOf(currentTab, oldTab, "Config", "Subscriptions", "Trips"))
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

    @Test
    fun olderBuildVoidWithoutPriorState_restoresFromSheetValuesWhenBlocked() = runBlocking {
        val txnId = "legacy_txn_1"
        val payId = "legacy_pay_1"

        // On sheet: live friend-paid transaction and debt
        setCell(currentTab, 4, "D", "Dinner with Bob")
        setCell(currentTab, 4, "G", 600.0)
        setCell(currentTab, 4, "I", 600.0)
        setCell(currentTab, 4, "J", 0.0)
        setCell(currentTab, 4, "K", "Personal")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_PAYABLE_WHAT_FOR, "Dinner with Bob")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_PAYABLE_AMOUNT_I_OWE, 300.0) // reduced debt triggers block
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_PAYABLE_STATUS, "Pending")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_PAYABLE_UUID, payId)

        // In Room: user tried to void, so locally it was set to VOID, but payload has prior = null (older build)
        tDao.insert(TransactionEntity(
            id = txnId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "Cash", merchant = "[Void] Dinner with Bob", tripTag = "", category = "Food",
            totalAmount = 600.0, companions = "Personal", myShare = 600.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 4
        ))
        pDao.upsert(PayableEntity(
            uuid = payId, dateIncurredSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            paidBy = "Bob", whatFor = "[Void] Dinner with Bob", amountIOwe = 0.0, dateRepaidSerial = null,
            repaymentStatus = "Void", tabName = currentTab, sheetRowIndex = 4
        ))

        // Queue void request without prior state (as sent by older builds)
        val req = VoidExpenseRequest(
            id = txnId,
            deleteSheetRow = false,
            linkedPayableId = payId,
            prior = null
        )
        qDao.insert(SyncQueueEntity(
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(req)
        ))

        // Sync runs: void is blocked because debt was reduced on sheet
        repo.syncPendingTransactions(userInitiated = true)

        // Queue item was removed
        assertTrue(qDao.getAllQueueFlow().first().isEmpty())

        // Phone must NOT stay void! It must return to the sheet's values
        val restoredTxn = tDao.getById(txnId)
        assertEquals("Dinner with Bob", restoredTxn?.merchant)
        assertEquals("Personal", restoredTxn?.status)
        assertEquals(SyncState.SYNCED.name, restoredTxn?.syncState)

        val restoredPay = pDao.getByUuid(payId)
        assertEquals("Dinner with Bob", restoredPay?.whatFor)
        assertEquals(300.0, restoredPay?.amountIOwe ?: 0.0, 0.01)
        assertEquals("Pending", restoredPay?.repaymentStatus)
    }

    @Test
    fun olderBuildVoidWithoutPriorState_restoresFromSheetValuesWhenPermanentlyFailed() = runBlocking {
        val txnId = "legacy_txn_failed"

        // On sheet: live transaction
        setCell(currentTab, 4, "D", "Supermarket")
        setCell(currentTab, 4, "G", 1500.0)
        setCell(currentTab, 4, "I", 1500.0)
        setCell(currentTab, 4, "J", 0.0)
        setCell(currentTab, 4, "K", "Personal")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        // In Room: locally set to VOID
        tDao.insert(TransactionEntity(
            id = txnId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "Cash", merchant = "[Void] Supermarket", tripTag = "", category = "Groceries",
            totalAmount = 1500.0, companions = "Personal", myShare = 1500.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 4
        ))

        // Value write fails with 400 (permanent error)
        fakeSheet.forceValueWriteStatus = 400

        val req = VoidExpenseRequest(
            id = txnId,
            deleteSheetRow = false,
            linkedPayableId = null,
            prior = null
        )
        qDao.insert(SyncQueueEntity(
            id = 10,
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(req)
        ))

        repo.syncPendingTransactions(userInitiated = true)

        // The transaction in Room should be restored to sheet values
        val txn = tDao.getById(txnId)
        assertEquals("Supermarket", txn?.merchant)
        assertEquals("Personal", txn?.status)
    }

    @Test
    fun olderBuildVoidInOlderMonthOutsideReconcileWindow_restoresFromSheet() = runBlocking {
        val txnId = "may_txn_outside_window"
        val mayMillis = Instant.parse("2026-05-15T10:00:00Z").toEpochMilli()
        val mayDateSerial = DateSerialUtils.toDateSerial(mayMillis)
        val mayTimeSerial = DateSerialUtils.toTimeSerial(mayMillis)

        // In older month tab "May26":
        setCell(oldTab, 5, "D", "Summer Vacation Hotel")
        setCell(oldTab, 5, "G", 4500.0)
        setCell(oldTab, 5, "I", 4500.0)
        setCell(oldTab, 5, "J", 0.0)
        setCell(oldTab, 5, "K", "Personal")
        setCell(oldTab, 5, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        // In Room: locally marked void
        tDao.insert(TransactionEntity(
            id = txnId, timestamp = mayMillis, dateSerial = mayDateSerial, timeSerial = mayTimeSerial,
            account = "Cash", merchant = "[Void] Summer Vacation Hotel", tripTag = "", category = "Travel",
            totalAmount = 4500.0, companions = "Personal", myShare = 4500.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 5
        ))

        val payId = "may_pay_1"
        setCell(oldTab, 5, SheetSchemaConstants.COL_LETTER_PAYABLE_WHAT_FOR, "Summer Vacation Hotel")
        setCell(oldTab, 5, SheetSchemaConstants.COL_LETTER_PAYABLE_AMOUNT_I_OWE, 2000.0) // reduced debt blocks void
        setCell(oldTab, 5, SheetSchemaConstants.COL_LETTER_PAYABLE_STATUS, "Pending")
        setCell(oldTab, 5, SheetSchemaConstants.COL_LETTER_PAYABLE_UUID, payId)

        val reqBlocked = VoidExpenseRequest(
            id = txnId,
            deleteSheetRow = false,
            linkedPayableId = payId,
            prior = null
        )
        qDao.insert(SyncQueueEntity(
            id = 21,
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(reqBlocked)
        ))

        repo.syncPendingTransactions(userInitiated = true)

        val restored = tDao.getById(txnId)
        assertEquals("Summer Vacation Hotel", restored?.merchant)
        assertEquals("Personal", restored?.status)
    }

    @Test
    fun olderBuildVoidWithoutPriorState_whenReadsFailDuringRestore_itemIsRetainedAndRestoresOnRetry() = runBlocking {
        val txnId = "legacy_txn_retry_fail"

        // On sheet: live transaction
        setCell(currentTab, 4, "D", "Pharmacy")
        setCell(currentTab, 4, "G", 800.0)
        setCell(currentTab, 4, "I", 800.0)
        setCell(currentTab, 4, "J", 0.0)
        setCell(currentTab, 4, "K", "Personal")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        // In Room: locally marked void
        tDao.insert(TransactionEntity(
            id = txnId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "Cash", merchant = "[Void] Pharmacy", tripTag = "", category = "Health",
            totalAmount = 800.0, companions = "Personal", myShare = 800.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 4
        ))

        // Value write fails with 400 (permanent error so void cannot be applied)
        fakeSheet.forceValueWriteStatus = 400

        val req = VoidExpenseRequest(
            id = txnId,
            deleteSheetRow = false,
            linkedPayableId = null,
            prior = null
        )
        qDao.insert(SyncQueueEntity(
            id = 55L,
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(req)
        ))

        // Fail UUID range scans during restore
        fakeSheet.forceFindRowError = true

        repo.syncPendingTransactions(userInitiated = true)

        // Item must NOT be deleted! It must be kept in the queue with clear reason
        val itemStillInQueue = qDao.getById(55L)
        assertNotNull("Queue item must remain in syncQueueDao when restore fails to read", itemStillInQueue)
        assertEquals(SyncQueueEntity.STATUS_PENDING, itemStillInQueue?.status)
        assertTrue("Queue item detail must mention failure on the card: ${itemStillInQueue?.lastErrorDetail}",
            itemStillInQueue?.lastErrorDetail?.contains("500") == true || itemStillInQueue?.lastErrorDetail?.contains("restore") == true)

        // Phone still has not restored because reading the sheet failed
        val unrestoredTxn = tDao.getById(txnId)
        assertEquals("Void", unrestoredTxn?.status)

        // Now fix sheet read: reads succeed on retry
        fakeSheet.forceFindRowError = false
        // Reset queue item for retry
        qDao.resetQueueItem(55L)

        repo.syncPendingTransactions(userInitiated = true)

        // On retry, restore succeeds! Phone now matches the sheet!
        val restoredTxn = tDao.getById(txnId)
        assertEquals("Pharmacy", restoredTxn?.merchant)
        assertEquals("Personal", restoredTxn?.status)
    }

    @Test
    fun olderBuildVoid_finalFailure_restoreReadFails_reasonVisible_andRetriesRestoreOnNextSyncWithoutResendingVoid() = runBlocking<Unit> {
        val txnId = "legacy_final_fail_txn"

        // On sheet: live transaction
        setCell(currentTab, 4, "D", "Pharmacy")
        setCell(currentTab, 4, "G", 800.0)
        setCell(currentTab, 4, "I", 800.0)
        setCell(currentTab, 4, "J", 0.0)
        setCell(currentTab, 4, "K", "Personal")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        // In Room: locally marked void
        tDao.insert(TransactionEntity(
            id = txnId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "Cash", merchant = "[Void] Pharmacy", tripTag = "", category = "Health",
            totalAmount = 800.0, companions = "Personal", myShare = 800.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 4
        ))

        // The void write fails with 400 (permanent final failure), then restore read fails with 500
        var writeFailed = false
        fakeSheet.onRequest = { method, url ->
            if (method == "POST" && (url.contains("values:batchUpdate") || url.contains("values/"))) {
                writeFailed = true
                400 to """{"error":{"code":400,"message":"Simulated 400 write error"}}"""
            } else if (writeFailed && method == "GET" && url.contains("values")) {
                500 to """{"error":{"code":500,"message":"Simulated 500 read error during restore"}}"""
            } else null
        }

        val req = VoidExpenseRequest(
            id = txnId,
            deleteSheetRow = false,
            linkedPayableId = null,
            prior = null
        )
        qDao.insert(SyncQueueEntity(
            id = 56L,
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(req)
        ))

        repo.syncPendingTransactions(userInitiated = true)

        // 1. Queue item must remain in syncQueueDao, marked STATUS_FAILED with retryCount 999 (not reset to 0)
        val itemAfterFail = qDao.getById(56L)
        assertNotNull("Queue item must remain in syncQueueDao when restore fails", itemAfterFail)
        assertEquals(SyncQueueEntity.STATUS_FAILED, itemAfterFail?.status)
        assertEquals("retryCount must remain 999 for permanent failure, not reset to lower value", 999, itemAfterFail?.retryCount)
        assertTrue("Queue item detail must mention original failure",
            itemAfterFail?.lastErrorDetail?.contains("Simulated 400 write error") == true)
        assertFalse("Queue item detail must NOT mention restore failure in text",
            itemAfterFail?.lastErrorDetail?.contains("Could not restore from sheet") == true)
        assertTrue("Restore is pending in payload", TransactionRepositoryImpl.isRestorePending(itemAfterFail!!))

        // 2. Transaction has not restored yet because restore read failed
        val unrestoredTxn = tDao.getById(txnId)
        assertEquals("Void", unrestoredTxn?.status)

        // 3. Fix faults for retry
        fakeSheet.onRequest = null

        val preRetryCalls = fakeSheet.calls.size

        // Run sync again WITHOUT resetting queue item (retryCount is 999!)
        repo.syncPendingTransactions(userInitiated = true)

        val retryCalls = fakeSheet.calls.drop(preRetryCalls)

        // 4. Verify: refused void was NOT resent to the sheet!
        assertEquals("Permanently refused void must not be resent to the sheet", 0, retryCalls.count { it.method == "POST" && it.url.contains("values") })

        // 5. Restore succeeded on retry: phone now matches the sheet and queue item stays FAILED with original reason!
        val restoredTxn = tDao.getById(txnId)
        assertEquals("Pharmacy", restoredTxn?.merchant)
        assertEquals("Personal", restoredTxn?.status)
        val itemAfterRestore = qDao.getById(56L)
        assertNotNull("Item must stay in queue as FAILED after restore succeeds", itemAfterRestore)
        assertEquals(SyncQueueEntity.STATUS_FAILED, itemAfterRestore?.status)
        assertEquals(999, itemAfterRestore?.retryCount)
        assertTrue("Item must keep its original failure reason", itemAfterRestore?.lastErrorDetail?.contains("Simulated 400 write error") == true)
        assertFalse("Restore pending message must be cleared", itemAfterRestore?.lastErrorDetail?.contains("Could not restore from sheet") == true)
    }

    @Test
    fun refusedVoid_restoreFailsThenSucceeds_itemStaysFailedWithOriginalReason() = runBlocking {
        val txnId = "refused_restore_retry_txn"

        // Sheet has live entry
        setCell(currentTab, 4, "D", "Electronics")
        setCell(currentTab, 4, "G", 1200.0)
        setCell(currentTab, 4, "I", 1200.0)
        setCell(currentTab, 4, "J", 0.0)
        setCell(currentTab, 4, "K", "Personal")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        // Room has locally voided entry
        tDao.insert(TransactionEntity(
            id = txnId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "HDFC", merchant = "[Void] Electronics", tripTag = "", category = "Shopping",
            totalAmount = 1200.0, companions = "Personal", myShare = 1200.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 4
        ))

        var voidWriteFailed = false
        fakeSheet.onRequest = { method, url ->
            if (method == "POST" && (url.contains("values:batchUpdate") || url.contains("values/"))) {
                voidWriteFailed = true
                400 to """{"error":{"code":400,"message":"Sheet refused: transaction locked"}}"""
            } else if (voidWriteFailed && method == "GET" && url.contains("values")) {
                500 to """{"error":{"code":500,"message":"Temporary 500 reading values for restore"}}"""
            } else null
        }

        val req = VoidExpenseRequest(id = txnId, deleteSheetRow = false, linkedPayableId = null, prior = null)
        qDao.insert(SyncQueueEntity(
            id = 70L,
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(req)
        ))

        // First sync: void refused (400), restore read fails (500)
        repo.syncPendingTransactions(userInitiated = true)

        val item1 = qDao.getById(70L)
        assertNotNull(item1)
        assertEquals(SyncQueueEntity.STATUS_FAILED, item1?.status)
        assertEquals(999, item1?.retryCount)
        assertTrue("Detail preserves original refusal reason: ${item1?.lastErrorDetail}", item1?.lastErrorDetail?.contains("Sheet refused: transaction locked") == true)
        assertFalse("Error text must NOT be rewritten with restore pending", item1?.lastErrorDetail?.contains("Could not restore from sheet") == true)
        assertTrue("Pending restore tracked in payload", TransactionRepositoryImpl.isRestorePending(item1!!))

        // Second sync: restore succeeds
        fakeSheet.onRequest = null
        val preSync2Calls = fakeSheet.calls.size
        repo.syncPendingTransactions(userInitiated = true)

        val sync2Calls = fakeSheet.calls.drop(preSync2Calls)
        assertEquals("No void write sent on automatic sync", 0, sync2Calls.count { it.method == "POST" && it.url.contains("values") })

        val item2 = qDao.getById(70L)
        assertNotNull("Item must stay FAILED after restore succeeds", item2)
        assertEquals(SyncQueueEntity.STATUS_FAILED, item2?.status)
        assertEquals(999, item2?.retryCount)
        assertTrue("Original refusal reason preserved: ${item2?.lastErrorDetail}", item2?.lastErrorDetail?.contains("Sheet refused: transaction locked") == true)
        assertFalse("Restore pending cleared in payload", TransactionRepositoryImpl.isRestorePending(item2!!))

        val restoredTxn = tDao.getById(txnId)
        assertEquals("Phone matches sheet", "Electronics", restoredTxn?.merchant)
        assertEquals("Phone matches sheet", "Personal", restoredTxn?.status)

        // Third sync: verify NO restore reads made
        val preSync3Calls = fakeSheet.calls.size
        repo.syncPendingTransactions(userInitiated = true)
        val sync3Calls = fakeSheet.calls.drop(preSync3Calls)
        val restoreReads = sync3Calls.filter { it.method == "GET" && it.url.contains("/values/") && it.url.contains("4") }
        assertEquals("Third sync makes no restore reads", 0, restoreReads.size)
    }

    @Test
    fun voidReachingMaxSyncRetriesHttp500_restoreFailsThenSucceeds_itemStays() = runBlocking {
        val txnId = "max_retries_500_txn"

        // Sheet has live entry
        setCell(currentTab, 5, "D", "Books")
        setCell(currentTab, 5, "G", 350.0)
        setCell(currentTab, 5, "I", 350.0)
        setCell(currentTab, 5, "J", 0.0)
        setCell(currentTab, 5, "K", "Personal")
        setCell(currentTab, 5, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        // Room has locally voided entry
        tDao.insert(TransactionEntity(
            id = txnId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "SBI", merchant = "[Void] Books", tripTag = "", category = "Education",
            totalAmount = 350.0, companions = "Personal", myShare = 350.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 5
        ))

        var writeFailed = false
        fakeSheet.onRequest = { method, url ->
            if (method == "POST" && (url.contains("values:batchUpdate") || url.contains("values/"))) {
                writeFailed = true
                500 to """{"error":{"code":500,"message":"Internal Server Error on void write"}}"""
            } else if (writeFailed && method == "GET" && url.contains("values")) {
                500 to """{"error":{"code":500,"message":"Internal Server Error on restore read"}}"""
            } else null
        }

        val req = VoidExpenseRequest(id = txnId, deleteSheetRow = false, linkedPayableId = null, prior = null)
        qDao.insert(SyncQueueEntity(
            id = 71L,
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(req),
            status = SyncQueueEntity.STATUS_PENDING,
            retryCount = 7 // one retry below MAX_SYNC_RETRIES (8)
        ))

        // First sync: write fails with 500, retryCount reaches 8 (MAX_SYNC_RETRIES) -> marks STATUS_FAILED!
        // Then restore read fails with 500.
        repo.syncPendingTransactions(userInitiated = true)

        val item1 = qDao.getById(71L)
        assertNotNull(item1)
        assertEquals(SyncQueueEntity.STATUS_FAILED, item1?.status)
        assertEquals(8, item1?.retryCount)
        assertTrue("Detail preserves original 500 error", item1?.lastErrorDetail?.contains("Internal Server Error on void write") == true)
        assertFalse("Error text must NOT be rewritten with restore pending", item1?.lastErrorDetail?.contains("Could not restore from sheet") == true)
        assertTrue("Restore is pending in payload", TransactionRepositoryImpl.isRestorePending(item1!!))

        // Second sync: fix faults, restore succeeds
        fakeSheet.onRequest = null
        repo.syncPendingTransactions(userInitiated = true)

        val item2 = qDao.getById(71L)
        assertNotNull("Item must stay in queue when restore succeeds", item2)
        assertEquals(SyncQueueEntity.STATUS_FAILED, item2?.status)
        assertEquals(8, item2?.retryCount)
        assertTrue("Preserves original 500 error message", item2?.lastErrorDetail?.contains("Internal Server Error on void write") == true)
        assertFalse("Restore pending cleared in payload", TransactionRepositoryImpl.isRestorePending(item2!!))

        val restoredTxn = tDao.getById(txnId)
        assertEquals("Books", restoredTxn?.merchant)
        assertEquals("Personal", restoredTxn?.status)
    }

    @Test
    fun restorePendingTrackedInPayload_preservesOriginalReasonAndDoesNotOverwriteLaterLocalChange() = runBlocking {
        val txnId = "item2_quoted_err_txn"

        // Sheet has live entry
        setCell(currentTab, 4, "D", "Gadgets")
        setCell(currentTab, 4, "G", 900.0)
        setCell(currentTab, 4, "I", 900.0)
        setCell(currentTab, 4, "J", 0.0)
        setCell(currentTab, 4, "K", "Personal")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        // Room has locally voided entry
        tDao.insert(TransactionEntity(
            id = txnId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "HDFC", merchant = "[Void] Gadgets", tripTag = "", category = "Shopping",
            totalAmount = 900.0, companions = "Personal", myShare = 900.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 4
        ))

        val originalRefusal = "batchUpdate failed for 'Dec26'!K5"
        val restoreError = "Unable to parse range: 'Nov26'!A4:AF4"

        var voidWriteFailed = false
        fakeSheet.onRequest = { method, url ->
            if (method == "POST" && (url.contains("values:batchUpdate") || url.contains("values/"))) {
                voidWriteFailed = true
                400 to """{"error":{"code":400,"message":"$originalRefusal"}}"""
            } else if (voidWriteFailed && method == "GET" && url.contains("values")) {
                400 to """{"error":{"code":400,"message":"$restoreError"}}"""
            } else null
        }

        val req = VoidExpenseRequest(id = txnId, deleteSheetRow = false, linkedPayableId = null, prior = null)
        qDao.insert(SyncQueueEntity(
            id = 80L,
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(req)
        ))

        // 1st sync: void refused with original reason, restore read fails with restoreError
        repo.syncPendingTransactions(userInitiated = true)

        val item1 = qDao.getById(80L)
        assertNotNull(item1)
        assertEquals(SyncQueueEntity.STATUS_FAILED, item1?.status)
        // Original error detail must NOT be rewritten or mangled by restore error or PrivacyScrubber!
        assertTrue("Original refusal reason preserved without rewrite: ${item1?.lastErrorDetail}", item1?.lastErrorDetail?.contains("batchUpdate failed for 'Dec26'!K5") == true)
        assertFalse("Error text must NOT contain restore error", item1?.lastErrorDetail?.contains("Unable to parse range") == true)
        assertFalse("Error text must NOT contain Could not restore prefix", item1?.lastErrorDetail?.contains("Could not restore from sheet") == true)
        assertTrue("Restore pending must be tracked via payload flag", TransactionRepositoryImpl.isRestorePending(item1!!))
        val payload1 = AccountingRequestJsonAdapter.voidExpenseRequestFromJson(item1.payloadJson)
        assertTrue(payload1.restorePending)
        assertTrue(payload1.hasRestorePendingField)

        // 2nd sync: restore succeeds
        fakeSheet.onRequest = null
        val preSync2Calls = fakeSheet.calls.size
        repo.syncPendingTransactions(userInitiated = true)

        val item2 = qDao.getById(80L)
        assertNotNull(item2)
        assertEquals(SyncQueueEntity.STATUS_FAILED, item2?.status)
        assertTrue("Original refusal reason still preserved: ${item2?.lastErrorDetail}", item2?.lastErrorDetail?.contains("batchUpdate failed for 'Dec26'!K5") == true)
        assertFalse("Error text must NOT contain Could not restore prefix", item2?.lastErrorDetail?.contains("Could not restore from sheet") == true)
        assertFalse("Restore pending must be cleared after success", TransactionRepositoryImpl.isRestorePending(item2!!))
        val payload2 = AccountingRequestJsonAdapter.voidExpenseRequestFromJson(item2.payloadJson)
        assertFalse(payload2.restorePending)
        assertTrue(payload2.hasRestorePendingField)

        val restoredTxn = tDao.getById(txnId)
        assertEquals("Gadgets", restoredTxn?.merchant)

        // User makes a later local change to this entry
        tDao.update(restoredTxn!!.copy(merchant = "User Renamed Gadgets"))

        // 3rd sync: verify no restore reads and later local change is NOT overwritten
        val preSync3Calls = fakeSheet.calls.size
        repo.syncPendingTransactions(userInitiated = true)

        val sync3Calls = fakeSheet.calls.drop(preSync3Calls)
        val restoreReads = sync3Calls.filter { it.method == "GET" && it.url.contains("/values/") && it.url.contains("4") }
        assertEquals("Third sync must make zero restore reads", 0, restoreReads.size)

        val preservedTxn = tDao.getById(txnId)
        assertEquals("User Renamed Gadgets", preservedTxn?.merchant)
    }

    @Test
    fun restorePendingTrackedInPayload_handlesEmptyOriginalReason() = runBlocking {
        val txnId = "item2_empty_err_txn"

        setCell(currentTab, 4, "D", "Coffee")
        setCell(currentTab, 4, "G", 150.0)
        setCell(currentTab, 4, "I", 150.0)
        setCell(currentTab, 4, "J", 0.0)
        setCell(currentTab, 4, "K", "Personal")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        tDao.insert(TransactionEntity(
            id = txnId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "Cash", merchant = "[Void] Coffee", tripTag = "", category = "Food",
            totalAmount = 150.0, companions = "Personal", myShare = 150.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 4
        ))

        var voidWriteFailed = false
        fakeSheet.onRequest = { method, url ->
            if (method == "POST" && (url.contains("values:batchUpdate") || url.contains("values/"))) {
                voidWriteFailed = true
                400 to """{"error":{"code":400,"message":""}}"""
            } else if (voidWriteFailed && method == "GET" && url.contains("values")) {
                400 to """{"error":{"code":400,"message":"Restore failed"}}"""
            } else null
        }

        val req = VoidExpenseRequest(id = txnId, deleteSheetRow = false, linkedPayableId = null, prior = null)
        qDao.insert(SyncQueueEntity(
            id = 81L,
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(req)
        ))

        // 1st sync: empty original reason
        repo.syncPendingTransactions(userInitiated = true)

        val item1 = qDao.getById(81L)
        assertNotNull(item1)
        assertEquals(SyncQueueEntity.STATUS_FAILED, item1?.status)
        assertFalse("Error text must NOT contain Could not restore prefix", item1?.lastErrorDetail?.contains("Could not restore from sheet") == true)
        assertTrue("Restore pending must be true", TransactionRepositoryImpl.isRestorePending(item1!!))

        // 2nd sync: restore succeeds
        fakeSheet.onRequest = null
        val preSync2Calls = fakeSheet.calls.size
        repo.syncPendingTransactions(userInitiated = true)

        val item2 = qDao.getById(81L)
        assertNotNull(item2)
        assertEquals(SyncQueueEntity.STATUS_FAILED, item2?.status)
        assertFalse("Error text must NOT contain Could not restore prefix", item2?.lastErrorDetail?.contains("Could not restore from sheet") == true)
        assertFalse("Restore pending cleared", TransactionRepositoryImpl.isRestorePending(item2!!))

        // 3rd sync: makes no restore reads
        val preSync3Calls = fakeSheet.calls.size
        repo.syncPendingTransactions(userInitiated = true)
        val sync3Calls = fakeSheet.calls.drop(preSync3Calls)
        val restoreReads = sync3Calls.filter { it.method == "GET" && it.url.contains("/values/") && it.url.contains("4") }
        assertEquals("Third sync makes no restore reads", 0, restoreReads.size)

        // Also test older item with empty original reason (Could not restore from sheet... without [Original: marker)
        val legacyId = "item2_legacy_empty_orig"
        setCell(currentTab, 5, "D", "Snacks")
        setCell(currentTab, 5, "G", 80.0)
        setCell(currentTab, 5, "I", 80.0)
        setCell(currentTab, 5, "J", 0.0)
        setCell(currentTab, 5, "K", "Personal")
        setCell(currentTab, 5, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, legacyId)

        tDao.insert(TransactionEntity(
            id = legacyId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "Cash", merchant = "[Void] Snacks", tripTag = "", category = "Food",
            totalAmount = 80.0, companions = "Personal", myShare = 80.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 5
        ))

        qDao.insert(SyncQueueEntity(
            id = 85L,
            transactionId = legacyId,
            operationType = SyncQueueEntity.OP_VOID,
            status = SyncQueueEntity.STATUS_FAILED,
            retryCount = 999,
            lastErrorKind = "PERMANENT_ERROR",
            lastErrorDetail = "Could not restore from sheet: Unable to parse range: 'Nov26'!A4:AF4",
            payloadJson = """{"id":"$legacyId","deleteSheetRow":false}"""
        ))
        val legacyItem = qDao.getById(85L)!!
        assertTrue("Older item without suffix counts as restore pending", TransactionRepositoryImpl.isRestorePending(legacyItem))

        repo.syncPendingTransactions(userInitiated = true)

        val restoredLegacy = qDao.getById(85L)!!
        assertEquals("Empty original reason extracted cleanly without prefix", "", restoredLegacy.lastErrorDetail)
        assertFalse("Must not count as restore pending anymore", TransactionRepositoryImpl.isRestorePending(restoredLegacy))

        // Next sync: no restore reads made
        val preLegacyNextCalls = fakeSheet.calls.size
        repo.syncPendingTransactions(userInitiated = true)
        val legacyNextCalls = fakeSheet.calls.drop(preLegacyNextCalls)
        val legacyReads = legacyNextCalls.filter { it.method == "GET" && it.url.contains("/values/") && it.url.contains("5") }
        assertEquals("Makes no restore reads on subsequent sync", 0, legacyReads.size)
    }

    @Test
    fun olderBuildItem_withoutRestorePendingField_isRestoredOnceAndNeverAgain() = runBlocking {
        val txnId = "legacy_item_restore_once"

        setCell(currentTab, 4, "D", "Groceries")
        setCell(currentTab, 4, "G", 500.0)
        setCell(currentTab, 4, "I", 500.0)
        setCell(currentTab, 4, "J", 0.0)
        setCell(currentTab, 4, "K", "Personal")
        setCell(currentTab, 4, SheetSchemaConstants.COL_LETTER_DEBIT_UUID, txnId)

        tDao.insert(TransactionEntity(
            id = txnId, timestamp = nowMillis, dateSerial = fixedDateSerial, timeSerial = fixedTimeSerial,
            account = "Cash", merchant = "[Void] Groceries", tripTag = "", category = "Food",
            totalAmount = 500.0, companions = "Personal", myShare = 500.0, owedToMe = 0.0,
            status = "Void", sourcePackage = "", syncState = SyncState.VOID.name, sheetRowIndex = 4
        ))

        // Older build payload without restorePending field
        val legacyPayload = """{"id":"$txnId","deleteSheetRow":false}"""
        val legacyErrorDetail = "Could not restore from sheet: Unable to parse range: 'Nov26'!A4:AF4 [Original: batchUpdate failed for 'Dec26'!K5]"

        qDao.insert(SyncQueueEntity(
            id = 82L,
            transactionId = txnId,
            operationType = SyncQueueEntity.OP_VOID,
            status = SyncQueueEntity.STATUS_FAILED,
            retryCount = 999,
            lastErrorKind = "PERMANENT_ERROR",
            lastErrorDetail = legacyErrorDetail,
            payloadJson = legacyPayload
        ))

        val legacyItem = qDao.getById(82L)!!
        assertTrue("Older item with prefix must count as restore pending", TransactionRepositoryImpl.isRestorePending(legacyItem))

        // 1st sync: restore succeeds
        val preSync1Calls = fakeSheet.calls.size
        repo.syncPendingTransactions(userInitiated = true)

        val restoredTxn = tDao.getById(txnId)
        assertEquals("Groceries", restoredTxn?.merchant)

        val itemAfterSync = qDao.getById(82L)!!
        assertEquals(SyncQueueEntity.STATUS_FAILED, itemAfterSync.status)
        assertEquals("batchUpdate failed for 'Dec26'!K5", itemAfterSync.lastErrorDetail)
        assertFalse("Must no longer be restore pending", TransactionRepositoryImpl.isRestorePending(itemAfterSync))
        val parsedPayload = AccountingRequestJsonAdapter.voidExpenseRequestFromJson(itemAfterSync.payloadJson)
        assertTrue(parsedPayload.hasRestorePendingField)
        assertFalse(parsedPayload.restorePending)

        // Modify local transaction
        tDao.update(restoredTxn!!.copy(merchant = "User Updated Groceries"))

        // Next sync: no restore reads made, local change kept intact
        val preSync2Calls = fakeSheet.calls.size
        repo.syncPendingTransactions(userInitiated = true)
        val sync2Calls = fakeSheet.calls.drop(preSync2Calls)
        val restoreReads = sync2Calls.filter { it.method == "GET" && it.url.contains("/values/") && it.url.contains("4") }
        assertEquals("Sync makes no restore reads for already-restored legacy item", 0, restoreReads.size)
        assertEquals("User Updated Groceries", tDao.getById(txnId)?.merchant)
    }
}
