package com.financeautomation.data.remote

import com.financeautomation.core.constants.SheetSchemaConstants
import com.financeautomation.core.model.Result
import com.financeautomation.core.model.ReviewState
import com.financeautomation.core.model.SyncState
import com.financeautomation.core.model.TransactionStatus
import com.financeautomation.core.utils.DateSerialUtils
import com.financeautomation.data.local.entity.PayableEntity
import com.financeautomation.data.local.entity.SyncQueueEntity
import com.financeautomation.data.local.entity.TransactionEntity
import com.financeautomation.data.repository.TransactionRepositoryImpl
import com.financeautomation.domain.model.LogRepaymentRequest
import com.financeautomation.domain.model.VoidExpenseRequest
import com.financeautomation.domain.repository.PreferencesRepository
import com.financeautomation.testutil.InMemoryInflowDao
import com.financeautomation.testutil.InMemoryLineageDao
import com.financeautomation.testutil.InMemoryPayableDao
import com.financeautomation.testutil.InMemoryQueueDao
import com.financeautomation.testutil.InMemoryTransactionDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.URLDecoder
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/**
 * Proves Task A2:
 * 1. Next year repayment waterfall plans across both workbooks before recording any excess.
 * 2. An excess row dated last year but stored in the new year's workbook is found and voided.
 */
class CrossYearRepaymentAndVoidTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class SheetRecorder {
        val requests = mutableListOf<String>()
        val updates = mutableListOf<String>()
    }

    private fun rowToPayableRow(
        tab: String,
        row: Int,
        uuid: String,
        whatFor: String,
        paidBy: String,
        amount: Double,
        status: String,
        dateIncurred: Int = 46380,
        timeSerial: Double = 0.5
    ) = LedgerPayableRow(
        rowNumber = row,
        dateIncurredSerial = dateIncurred,
        timeSerial = timeSerial,
        paidBy = paidBy,
        whatFor = whatFor,
        amountIOwe = amount,
        dateRepaidSerial = null,
        repaymentStatus = status,
        uuid = uuid
    )

    private fun rowToDebitRow(
        tab: String,
        row: Int,
        uuid: String,
        desc: String,
        party: String,
        amount: Double,
        owed: Double,
        status: String,
        dateSerial: Int = 46380,
        timeSerial: Double = 0.5
    ) = LedgerDebitRow(
        rowNumber = row,
        dateSerial = dateSerial,
        timeSerial = timeSerial,
        account = "Cash",
        description = desc,
        tripTag = null,
        category = "Other",
        totalAmount = amount,
        companions = party,
        myShare = amount - owed,
        owedToMe = owed,
        status = status,
        uuid = uuid
    )

    @Test
    fun repaymentSettlesOldYearDebtAndAppliesExcessToNextYearCarriedDebt() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decPayable = rowToPayableRow("Dec26", 4, "pay_dec_1", "Lunch", "Bob", 300.0, "Pending", dateIncurred = decSerial)
        val janCarriedPayable = rowToPayableRow("Jan27", 4, "pay_jan_1", "[Carried from Dec26] Dinner", "Bob", 500.0, "Pending", dateIncurred = decSerial)

        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, emptyList(), listOf(decPayable))),
            isComplete = true
        )

        val snapshot2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(MonthTabSnapshot("Jan27", 2, emptyList(), listOf(janCarriedPayable))),
            isComplete = true
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            val body = when {
                (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    val content = buffer.readUtf8()
                    recorder.updates.add("$url -> $content")
                    """{"responses":[],"updatedRows":1}"""
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}4:") -> {
                    """{"values":[["pay_dec_1"]]}"""
                }
                url.contains("/values/'Jan27'!${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}4:") -> {
                    """{"values":[["pay_jan_1"]]}"""
                }
                url.contains("/values/'") -> """{"values":[["Note"]]}"""
                else -> """{}"""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(jsonMedia))
                .build()
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(snapshot2026)
                "sheet_2027" -> Result.Success(snapshot2027)
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> =
                Result.Success(Unit)
        }

        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val tDao = InMemoryTransactionDao()
        val lDao = InMemoryLineageDao()

        pDao.upsert(
            PayableEntity(
                uuid = "pay_dec_1",
                dateIncurredSerial = decSerial,
                timeSerial = 0.5,
                paidBy = "Bob",
                whatFor = "Lunch",
                amountIOwe = 300.0,
                dateRepaidSerial = null,
                repaymentStatus = "Pending",
                tabName = "Dec26",
                sheetRowIndex = 4
            )
        )
        pDao.upsert(
            PayableEntity(
                uuid = "pay_jan_1",
                dateIncurredSerial = decSerial,
                timeSerial = 0.5,
                paidBy = "Bob",
                whatFor = "[Carried from Dec26] Dinner",
                amountIOwe = 500.0,
                dateRepaidSerial = null,
                repaymentStatus = "Pending",
                tabName = "Jan27",
                sheetRowIndex = 4
            )
        )

        val executor = AccountingSyncExecutor(
            googleSheetsClient = sheets,
            googleDriveClient = GoogleDriveClient(okClient, null),
            syncQueueDao = qDao,
            payableDao = pDao,
            transactionDao = tDao,
            lineageDao = lDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null },
            clock = { decTimestamp }
        )

        val req = LogRepaymentRequest(
            requestId = "repay_req_1",
            creditor = "Bob",
            amount = 800.0,
            timestamp = decTimestamp,
            account = "Cash"
        )
        val queueItem = SyncQueueEntity(
            id = 101L,
            transactionId = "repay_1",
            operationType = SyncQueueEntity.OP_LOG_REPAYMENT,
            payloadJson = AccountingRequestJsonAdapter.repaymentRequestToJson(req)
        )

        val res = executor.executeLogRepayment(queueItem, "sheet_2026", "Dec26")
        assertTrue("Execution should succeed: $res", res is Result.Success)

        // Verify updates occurred in BOTH workbooks
        assertTrue("Must update sheet_2026", recorder.updates.any { it.contains("sheet_2026") && it.contains("Repaid") })
        assertTrue("Must update sheet_2027", recorder.updates.any { it.contains("sheet_2027") && it.contains("Repaid") })

        // Verify local Room payables were both updated to Repaid
        assertEquals("Repaid", pDao.getByUuid("pay_dec_1")?.repaymentStatus)
        assertEquals("Repaid", pDao.getByUuid("pay_jan_1")?.repaymentStatus)
    }

    @Test
    fun repaymentSettlesOldYearDebtAndAppendsRemainingExcessToNextYearWorkbook() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decPayable = rowToPayableRow("Dec26", 4, "pay_dec_1", "Lunch", "Bob", 300.0, "Pending", dateIncurred = decSerial)
        val janCarriedPayable = rowToPayableRow("Jan27", 4, "pay_jan_1", "[Carried from Dec26] Dinner", "Bob", 500.0, "Pending", dateIncurred = decSerial)

        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, emptyList(), listOf(decPayable))),
            isComplete = true
        )

        val snapshot2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(MonthTabSnapshot("Jan27", 2, emptyList(), listOf(janCarriedPayable))),
            isComplete = true
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            val body = when {
                (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    val content = buffer.readUtf8()
                    recorder.updates.add("$url -> $content")
                    """{"responses":[],"updatedRows":1}"""
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}4:") -> {
                    """{"values":[["pay_dec_1"]]}"""
                }
                url.contains("/values/'Jan27'!${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}4:") -> {
                    """{"values":[["pay_jan_1"]]}"""
                }
                url.contains("/values/'") -> """{"values":[["Note"]]}"""
                else -> """{}"""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(jsonMedia))
                .build()
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(snapshot2026)
                "sheet_2027" -> Result.Success(snapshot2027)
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> =
                Result.Success(Unit)
        }

        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val tDao = InMemoryTransactionDao()
        val lDao = InMemoryLineageDao()

        pDao.upsert(
            PayableEntity(
                uuid = "pay_dec_1",
                dateIncurredSerial = decSerial,
                timeSerial = 0.5,
                paidBy = "Bob",
                whatFor = "Lunch",
                amountIOwe = 300.0,
                dateRepaidSerial = null,
                repaymentStatus = "Pending",
                tabName = "Dec26",
                sheetRowIndex = 4
            )
        )
        pDao.upsert(
            PayableEntity(
                uuid = "pay_jan_1",
                dateIncurredSerial = decSerial,
                timeSerial = 0.5,
                paidBy = "Bob",
                whatFor = "[Carried from Dec26] Dinner",
                amountIOwe = 500.0,
                dateRepaidSerial = null,
                repaymentStatus = "Pending",
                tabName = "Jan27",
                sheetRowIndex = 4
            )
        )

        val executor = AccountingSyncExecutor(
            googleSheetsClient = sheets,
            googleDriveClient = GoogleDriveClient(okClient, null),
            syncQueueDao = qDao,
            payableDao = pDao,
            transactionDao = tDao,
            lineageDao = lDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null },
            clock = { decTimestamp }
        )

        // Repaying 1000: 300 in 2026, 500 in 2027, 200 excess remaining
        val req = LogRepaymentRequest(
            requestId = "repay_req_2",
            creditor = "Bob",
            amount = 1000.0,
            timestamp = decTimestamp,
            account = "Cash"
        )
        val queueItem = SyncQueueEntity(
            id = 102L,
            transactionId = "repay_2",
            operationType = SyncQueueEntity.OP_LOG_REPAYMENT,
            payloadJson = AccountingRequestJsonAdapter.repaymentRequestToJson(req)
        )

        val res = executor.executeLogRepayment(queueItem, "sheet_2026", "Dec26")
        assertTrue("Execution should succeed: $res", res is Result.Success)

        // Both debts repaid
        assertTrue("Must update sheet_2026", recorder.updates.any { it.contains("sheet_2026") && it.contains("Repaid") })
        assertTrue("Must update sheet_2027", recorder.updates.any { it.contains("sheet_2027") && it.contains("Repaid") })

        // Excess must be appended to sheet_2027 (NOT sheet_2026)
        assertTrue("Must append excess to sheet_2027", recorder.updates.any { it.contains("sheet_2027") && it.contains("200") })
        assertTrue("Must not append excess to sheet_2026", recorder.updates.none { it.contains("sheet_2026") && it.contains("200") })
    }

    @Test
    fun repaymentRetriesWhenNextWorkbookReadFails() = runBlocking {
        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decPayable = rowToPayableRow("Dec26", 4, "pay_dec_1", "Lunch", "Bob", 300.0, "Pending", dateIncurred = decSerial)

        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, emptyList(), listOf(decPayable))),
            isComplete = true
        )

        val okClient = OkHttpClient.Builder().build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(snapshot2026)
                "sheet_2027" -> Result.Error(IOException("Connection failed reading sheet_2027"))
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> =
                Result.Success(Unit)
        }

        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val tDao = InMemoryTransactionDao()
        val lDao = InMemoryLineageDao()

        val executor = AccountingSyncExecutor(
            googleSheetsClient = sheets,
            googleDriveClient = GoogleDriveClient(okClient, null),
            syncQueueDao = qDao,
            payableDao = pDao,
            transactionDao = tDao,
            lineageDao = lDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null },
            clock = { decTimestamp }
        )

        val req = LogRepaymentRequest(
            requestId = "repay_req_retry",
            creditor = "Bob",
            amount = 500.0,
            timestamp = decTimestamp,
            account = "Cash"
        )
        val queueItem = SyncQueueEntity(
            id = 103L,
            transactionId = "repay_3",
            operationType = SyncQueueEntity.OP_LOG_REPAYMENT,
            payloadJson = AccountingRequestJsonAdapter.repaymentRequestToJson(req)
        )

        val res = executor.executeLogRepayment(queueItem, "sheet_2026", "Dec26")
        assertTrue("Must fail with error to trigger retry: $res", res is Result.Error)
    }

    @Test
    fun voidLocatesAndVoidsExcessDebitStoredInNextYearWorkbook() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        // Excess debit txn_excess_1 dated Dec 2026, stored in Jan27 of sheet_2027 at row 6
        val janExcessDebit = rowToDebitRow(
            tab = "Jan27",
            row = 6,
            uuid = "txn_excess_1",
            desc = "[Carried Over] Excess repayment balance",
            party = "Bob",
            amount = 200.0,
            owed = 200.0,
            status = "Pending",
            dateSerial = decSerial
        )

        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, emptyList(), emptyList())),
            isComplete = true
        )

        val snapshot2027 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2027",
            monthTabs = listOf(MonthTabSnapshot("Jan27", 2, listOf(janExcessDebit), emptyList())),
            isComplete = true
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            val body = when {
                (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    val content = buffer.readUtf8()
                    recorder.updates.add("$url -> $content")
                    """{"responses":[],"updatedRows":1}"""
                }
                url.contains("/values/'Jan27'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}6") -> {
                    """{"values":[["txn_excess_1"]]}"""
                }
                url.contains("/values/'Jan27'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    """{"values":[[""], [""], ["txn_excess_1"]]}"""
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    """{"values":[]}"""
                }
                url.contains("/values/'") -> """{"values":[["Note"]]}"""
                else -> """{}"""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(jsonMedia))
                .build()
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(snapshot2026)
                "sheet_2027" -> Result.Success(snapshot2027)
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(mapOf("Dec26" to 1))
                "sheet_2027" -> Result.Success(mapOf("Jan27" to 2))
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }
        }

        val preferences = mutableMapOf<String, String?>(
            "spreadsheet_id_2026" to "sheet_2026",
            "spreadsheet_id_2027" to "sheet_2027"
        )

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
                "getSpreadsheetIdSync" -> "sheet_2026"
                "getSpreadsheetIdForYearSync" -> {
                    val year = args!![0] as Int
                    if (year == 2026) "sheet_2026" else if (year == 2027) "sheet_2027" else null
                }
                else -> null
            }
        } as PreferencesRepository

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val lDao = InMemoryLineageDao()

        val txnEntity = TransactionEntity(
            id = "txn_excess_1",
            timestamp = decTimestamp,
            totalAmount = 200.0,
            merchant = "[Carried Over] Excess repayment balance",
            category = "Other",
            account = "Cash",
            companions = "Bob",
            myShare = 0.0,
            owedToMe = 200.0,
            status = "Pending",
            syncState = SyncState.SYNCED.name,
            reviewState = ReviewState.CONFIRMED.name,
            dateSerial = decSerial,
            timeSerial = 0.5,
            sheetRowIndex = 6
        )
        tDao.insert(txnEntity)

        val repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = InMemoryInflowDao(),
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountingSyncExecutor = AccountingSyncExecutor(
                googleSheetsClient = sheets,
                googleDriveClient = GoogleDriveClient(okClient, null),
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao,
                payableDao = pDao,
                clock = { decTimestamp }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { decTimestamp }
        )

        val queueItem = SyncQueueEntity(
            id = 201L,
            transactionId = "txn_excess_1",
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(
                VoidExpenseRequest(
                    id = "txn_excess_1",
                    deleteSheetRow = false
                )
            )
        )
        qDao.insert(queueItem)

        // Run syncPendingTransactions which delivers the void
        val result = repo.syncPendingTransactions(userInitiated = true)
        assertTrue("Sync should succeed: $result", result is Result.Success)

        // Must update sheet_2027 (not sheet_2026) with [Void]
        assertTrue("Void update must target sheet_2027", recorder.updates.any { it.contains("sheet_2027") && it.contains("[Void]") })

        // Transaction locally marked as Void
        val updatedTxn = tDao.getById("txn_excess_1")
        assertEquals("Void", updatedTxn?.status)
    }

    @Test
    fun voidMissingInOldYearRetriesWhenNextYearLookupErrors() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        // Snapshot of 2026 where txn_missing_1 does NOT exist
        val snapshot2026 = LedgerWorkbookSnapshot(
            spreadsheetId = "sheet_2026",
            monthTabs = listOf(MonthTabSnapshot("Dec26", 1, emptyList(), emptyList())),
            isComplete = true
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            val body = when {
                (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    val content = buffer.readUtf8()
                    recorder.updates.add("$url -> $content")
                    """{"responses":[],"updatedRows":1}"""
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}") -> {
                    """{"values":[]}"""
                }
                url.contains("/values/'") -> """{"values":[["Note"]]}"""
                else -> """{}"""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(jsonMedia))
                .build()
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(snapshot2026)
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(mapOf("Dec26" to 1))
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }
        }

        val preferences = mutableMapOf<String, String?>(
            "spreadsheet_id_2026" to "sheet_2026"
            // spreadsheet_id_2027 is missing
        )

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
                "getSpreadsheetIdSync" -> "sheet_2026"
                "getSpreadsheetIdForYearSync" -> {
                    val year = args!![0] as Int
                    if (year == 2026) "sheet_2026" else null
                }
                else -> null
            }
        } as PreferencesRepository

        // Mock workbookResolver whose findExisting(2027) fails with IOException
        val resolver = object : WorkbookResolver(
            googleDriveClient = GoogleDriveClient(okClient, null),
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            ioDispatcher = Dispatchers.Unconfined,
            clock = Clock.fixed(Instant.ofEpochMilli(decTimestamp), ZoneId.of("Asia/Kolkata"))
        ) {
            override suspend fun findExisting(year: Int): Result<String?> {
                return if (year == 2027) {
                    Result.Error(IOException("Drive API error looking up 2027 workbook"))
                } else {
                    Result.Success(null)
                }
            }
        }

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val lDao = InMemoryLineageDao()

        val txnEntity = TransactionEntity(
            id = "txn_missing_1",
            timestamp = decTimestamp,
            totalAmount = 200.0,
            merchant = "[Carried Over] Excess repayment balance",
            category = "Other",
            account = "Cash",
            companions = "Bob",
            myShare = 0.0,
            owedToMe = 200.0,
            status = "Pending",
            syncState = SyncState.SYNCED.name,
            reviewState = ReviewState.CONFIRMED.name,
            dateSerial = decSerial,
            timeSerial = 0.5,
            sheetRowIndex = 0
        )
        tDao.insert(txnEntity)

        val queueItem = SyncQueueEntity(
            id = 202L,
            transactionId = "txn_missing_1",
            operationType = SyncQueueEntity.OP_VOID,
            payloadJson = AccountingRequestJsonAdapter.voidExpenseRequestToJson(
                VoidExpenseRequest(
                    id = "txn_missing_1",
                    deleteSheetRow = false
                )
            )
        )
        qDao.insert(queueItem)

        val repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = InMemoryInflowDao(),
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            workbookResolver = resolver,
            accountingSyncExecutor = AccountingSyncExecutor(
                googleSheetsClient = sheets,
                googleDriveClient = GoogleDriveClient(okClient, null),
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao,
                payableDao = pDao,
                clock = { decTimestamp }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { decTimestamp }
        )

        // Run syncPendingTransactions which attempts to deliver the void
        val result = repo.syncPendingTransactions(userInitiated = true)

        // Nothing written to sheets
        assertTrue("Nothing should be written to sheet on next year lookup error", recorder.updates.isEmpty())

        // Item must stay queued (not deleted, not marked delivered!)
        val itemInQueue = qDao.getById(202L)
        assertNotNull("Queue item must remain in syncQueueDao for retry", itemInQueue)

        // Transaction must NOT be marked Void
        val txnInDb = tDao.getById("txn_missing_1")
        assertEquals("Transaction status must NOT be marked Void when delivery failed", "Pending", txnInDb?.status)
    }

    @Test
    fun twoWorkbookRepaymentFirstCallSucceedsSecondFailsThenRetry() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decPayable = rowToPayableRow("Dec26", 4, "pay_dec_1", "Lunch", "Bob", 300.0, "Pending", dateIncurred = decSerial)
        val janCarriedPayable = rowToPayableRow("Jan27", 4, "pay_jan_1", "[Carried from Dec26] Dinner", "Bob", 500.0, "Pending", dateIncurred = decSerial)

        var sheet2026Settled = false
        var sheet2027Settled = false
        var failSheet2027 = true

        var sheet2026BatchCalls = 0
        var sheet2027BatchCalls = 0
        var sheet2026AppendedDebitUuid: String? = null

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            when {
                url.contains("sheet_2026") && (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    sheet2026BatchCalls++
                    sheet2026Settled = true
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    val content = buffer.readUtf8()
                    recorder.updates.add("$url -> $content")
                    val uuidMatch = Regex("""AD\d*".*?"values":\[\["([^"]+)"]]""").find(content)
                        ?: Regex("""values":\[\["([^"]+)"]]""").find(content)
                    if (uuidMatch != null && content.contains("AD")) {
                        sheet2026AppendedDebitUuid = uuidMatch.groupValues[1]
                    }
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"responses":[],"updatedRows":1}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("sheet_2027") && (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    sheet2027BatchCalls++
                    if (failSheet2027) {
                        throw IOException("Connection dropped writing sheet_2027")
                    } else {
                        sheet2027Settled = true
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("""{"responses":[],"updatedRows":1}""".toResponseBody(jsonMedia)).build()
                    }
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}4:") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["pay_dec_1"]]}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'Jan27'!${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}4:") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["pay_jan_1"]]}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:") -> {
                    val resp = if (sheet2026AppendedDebitUuid != null) """{"values":[["$sheet2026AppendedDebitUuid"]]}""" else """{"values":[]}"""
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(resp.toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["Note"]]}""".toResponseBody(jsonMedia)).build()
                }
                else -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{}""".toResponseBody(jsonMedia)).build()
                }
            }
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> {
                    val debits = if (sheet2026AppendedDebitUuid != null) {
                        listOf(rowToDebitRow("Dec26", 4, sheet2026AppendedDebitUuid!!, "Excess repayment", "Bob", 500.0, 500.0, "Pending", dateSerial = decSerial))
                    } else emptyList()
                    val p = if (sheet2026Settled) decPayable.copy(amountIOwe = 0.0, repaymentStatus = "Repaid") else decPayable
                    Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, debits, listOf(p))), isComplete = true))
                }
                "sheet_2027" -> {
                    val p = if (sheet2027Settled) janCarriedPayable.copy(amountIOwe = 0.0, repaymentStatus = "Repaid") else janCarriedPayable
                    Result.Success(LedgerWorkbookSnapshot("sheet_2027", listOf(MonthTabSnapshot("Jan27", 2, emptyList(), listOf(p))), isComplete = true))
                }
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> =
                Result.Success(Unit)
        }

        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val tDao = InMemoryTransactionDao()
        val lDao = InMemoryLineageDao()

        pDao.upsert(PayableEntity(uuid = "pay_dec_1", dateIncurredSerial = decSerial, timeSerial = 0.5, paidBy = "Bob", whatFor = "Lunch", amountIOwe = 300.0, dateRepaidSerial = null, repaymentStatus = "Pending", tabName = "Dec26", sheetRowIndex = 4))
        pDao.upsert(PayableEntity(uuid = "pay_jan_1", dateIncurredSerial = decSerial, timeSerial = 0.5, paidBy = "Bob", whatFor = "[Carried from Dec26] Dinner", amountIOwe = 500.0, dateRepaidSerial = null, repaymentStatus = "Pending", tabName = "Jan27", sheetRowIndex = 4))

        val executor = AccountingSyncExecutor(
            googleSheetsClient = sheets,
            googleDriveClient = GoogleDriveClient(okClient, null),
            syncQueueDao = qDao,
            payableDao = pDao,
            transactionDao = tDao,
            lineageDao = lDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null },
            clock = { decTimestamp }
        )

        val repayReq = LogRepaymentRequest(
            requestId = "repay_two_wb_1",
            creditor = "Bob",
            amount = 800.0, // 300 settles pay_dec_1, 500 settles pay_jan_1
            account = "Cash",
            timestamp = decTimestamp,
            explicitRef = null
        )
        val queueItem = SyncQueueEntity(
            id = 701L,
            transactionId = "repay_two_wb_1",
            operationType = "LOG_REPAYMENT",
            payloadJson = AccountingRequestJsonAdapter.repaymentRequestToJson(repayReq)
        )
        qDao.insert(queueItem)

        // Attempt 1: sheet_2026 succeeds (append + edit = 2 batch calls), sheet_2027 fails
        val result1 = executor.executeLogRepayment(qDao.getById(701L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 1 must fail due to sheet_2027 network error: $result1", result1 is Result.Error)
        assertEquals(2, sheet2026BatchCalls)
        assertEquals(1, sheet2027BatchCalls)

        // Attempt 2 (retry): network restored on sheet_2027
        failSheet2027 = false
        val result2 = executor.executeLogRepayment(qDao.getById(701L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 2 retry must succeed: $result2", result2 is Result.Success)

        // Verify: sheet_2026 was NOT written to again! Exactly 2 total writes!
        assertEquals("sheet_2026 must not have duplicate writes", 2, sheet2026BatchCalls)
        assertEquals("sheet_2027 must be written on retry", 2, sheet2027BatchCalls)

        // Local Room DB updated
        assertEquals("Repaid", pDao.getByUuid("pay_dec_1")?.repaymentStatus)
        assertEquals("Repaid", pDao.getByUuid("pay_jan_1")?.repaymentStatus)
    }

    @Test
    fun twoWorkbookRepaymentFirstCallSucceedsReplyLostThenRetry() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decPayable = rowToPayableRow("Dec26", 4, "pay_dec_1", "Lunch", "Bob", 300.0, "Pending", dateIncurred = decSerial)
        val janCarriedPayable = rowToPayableRow("Jan27", 4, "pay_jan_1", "[Carried from Dec26] Dinner", "Bob", 500.0, "Pending", dateIncurred = decSerial)

        var sheet2026Settled = false
        var sheet2027Settled = false
        var throwOnReplyLost = true

        var sheet2026BatchCalls = 0
        var sheet2027BatchCalls = 0
        var sheet2026AppendedDebitUuid: String? = null

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            when {
                url.contains("sheet_2026") && (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    sheet2026BatchCalls++
                    sheet2026Settled = true
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    val content = buffer.readUtf8()
                    recorder.updates.add("$url -> $content")
                    val uuidMatch = Regex("""AD\d*".*?"values":\[\["([^"]+)"]]""").find(content)
                        ?: Regex("""values":\[\["([^"]+)"]]""").find(content)
                    if (uuidMatch != null && content.contains("AD")) {
                        sheet2026AppendedDebitUuid = uuidMatch.groupValues[1]
                    }
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"responses":[],"updatedRows":1}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("sheet_2027") && (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    sheet2027BatchCalls++
                    sheet2027Settled = true
                    if (throwOnReplyLost) {
                        throw IOException("Server wrote values, but client reply connection timed out")
                    } else {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("""{"responses":[],"updatedRows":1}""".toResponseBody(jsonMedia)).build()
                    }
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}4:") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["pay_dec_1"]]}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'Jan27'!${SheetSchemaConstants.COL_LETTER_PAYABLE_UUID}4:") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["pay_jan_1"]]}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:") -> {
                    val resp = if (sheet2026AppendedDebitUuid != null) """{"values":[["$sheet2026AppendedDebitUuid"]]}""" else """{"values":[]}"""
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(resp.toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["Note"]]}""".toResponseBody(jsonMedia)).build()
                }
                else -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{}""".toResponseBody(jsonMedia)).build()
                }
            }
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> {
                    val debits = if (sheet2026AppendedDebitUuid != null) {
                        listOf(rowToDebitRow("Dec26", 4, sheet2026AppendedDebitUuid!!, "Excess repayment", "Bob", 500.0, 500.0, "Pending", dateSerial = decSerial))
                    } else emptyList()
                    val p = if (sheet2026Settled) decPayable.copy(amountIOwe = 0.0, repaymentStatus = "Repaid") else decPayable
                    Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, debits, listOf(p))), isComplete = true))
                }
                "sheet_2027" -> {
                    val p = if (sheet2027Settled) janCarriedPayable.copy(amountIOwe = 0.0, repaymentStatus = "Repaid") else janCarriedPayable
                    Result.Success(LedgerWorkbookSnapshot("sheet_2027", listOf(MonthTabSnapshot("Jan27", 2, emptyList(), listOf(p))), isComplete = true))
                }
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun ensureMonthTabReady(spreadsheetId: String, tabName: String): Result<Unit> =
                Result.Success(Unit)
        }

        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val tDao = InMemoryTransactionDao()
        val lDao = InMemoryLineageDao()

        pDao.upsert(PayableEntity(uuid = "pay_dec_1", dateIncurredSerial = decSerial, timeSerial = 0.5, paidBy = "Bob", whatFor = "Lunch", amountIOwe = 300.0, dateRepaidSerial = null, repaymentStatus = "Pending", tabName = "Dec26", sheetRowIndex = 4))
        pDao.upsert(PayableEntity(uuid = "pay_jan_1", dateIncurredSerial = decSerial, timeSerial = 0.5, paidBy = "Bob", whatFor = "[Carried from Dec26] Dinner", amountIOwe = 500.0, dateRepaidSerial = null, repaymentStatus = "Pending", tabName = "Jan27", sheetRowIndex = 4))

        val executor = AccountingSyncExecutor(
            googleSheetsClient = sheets,
            googleDriveClient = GoogleDriveClient(okClient, null),
            syncQueueDao = qDao,
            payableDao = pDao,
            transactionDao = tDao,
            lineageDao = lDao,
            nextWorkbookIdProvider = { year -> if (year == 2027) "sheet_2027" else null },
            clock = { decTimestamp }
        )

        val repayReq = LogRepaymentRequest(
            requestId = "repay_two_wb_lost",
            creditor = "Bob",
            amount = 800.0,
            account = "Cash",
            timestamp = decTimestamp,
            explicitRef = null
        )
        val queueItem = SyncQueueEntity(
            id = 702L,
            transactionId = "repay_two_wb_lost",
            operationType = "LOG_REPAYMENT",
            payloadJson = AccountingRequestJsonAdapter.repaymentRequestToJson(repayReq)
        )
        qDao.insert(queueItem)

        // Attempt 1: sheet_2026 written (append + edit = 2 batch calls), sheet_2027 written on server but reply lost
        val result1 = executor.executeLogRepayment(qDao.getById(702L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 1 must fail due to reply lost: $result1", result1 is Result.Error)
        assertEquals(2, sheet2026BatchCalls)
        assertEquals(1, sheet2027BatchCalls)

        // Attempt 2 (retry): both workbooks detect AlreadyWritten, 0 duplicate writes
        throwOnReplyLost = false
        val result2 = executor.executeLogRepayment(qDao.getById(702L)!!, "sheet_2026", "Dec26")
        assertTrue("Attempt 2 retry must succeed: $result2", result2 is Result.Success)

        // Must NOT write duplicate calls to either workbook
        assertEquals("Must not write duplicate to sheet_2026", 2, sheet2026BatchCalls)
        assertEquals("Must not write duplicate to sheet_2027", 1, sheet2027BatchCalls)

        // Local Room DB updated
        assertEquals("Repaid", pDao.getByUuid("pay_dec_1")?.repaymentStatus)
        assertEquals("Repaid", pDao.getByUuid("pay_jan_1")?.repaymentStatus)
    }

    @Test
    fun originalInDecemberOfOneWorkbookVoidsUntouchedCopyInNextYearWorkbook() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        var sheet2026Voided = false
        var sheet2027Voided = false

        val decDebit = rowToDebitRow(
            tab = "Dec26", row = 4, uuid = "txn_dec_orig", desc = "Dinner",
            party = "Bob", amount = 500.0, owed = 500.0, status = "Carried Fwd", dateSerial = decSerial
        )
        val janCarriedDebit = rowToDebitRow(
            tab = "Jan27", row = 4, uuid = "txn_jan_copy", desc = "[Carried from Dec26] Dinner",
            party = "Bob", amount = 500.0, owed = 500.0, status = "Pending", dateSerial = decSerial
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            when {
                url.contains("sheet_2026") && (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    sheet2026Voided = true
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    val content = buffer.readUtf8()
                    recorder.updates.add("$url -> $content")
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"responses":[],"updatedRows":1}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("sheet_2027") && (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    sheet2027Voided = true
                    val buffer = okio.Buffer()
                    req.body?.writeTo(buffer)
                    val content = buffer.readUtf8()
                    recorder.updates.add("$url -> $content")
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"responses":[],"updatedRows":1}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["txn_dec_orig"]]}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'Jan27'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["txn_jan_copy"]]}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["Note"]]}""".toResponseBody(jsonMedia)).build()
                }
                else -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{}""".toResponseBody(jsonMedia)).build()
                }
            }
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> {
                    val d = if (sheet2026Voided) decDebit.copy(status = "Void", description = "[Void] Dinner", owedToMe = 0.0) else decDebit
                    Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, listOf(d), emptyList())), isComplete = true))
                }
                "sheet_2027" -> {
                    val d = if (sheet2027Voided) janCarriedDebit.copy(status = "Void", description = "[Void] [Carried from Dec26] Dinner", owedToMe = 0.0) else janCarriedDebit
                    Result.Success(LedgerWorkbookSnapshot("sheet_2027", listOf(MonthTabSnapshot("Jan27", 2, listOf(d), emptyList())), isComplete = true))
                }
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(mapOf("Dec26" to 1))
                "sheet_2027" -> Result.Success(mapOf("Jan27" to 2))
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }
        }

        val preferences = mutableMapOf<String, String?>(
            "spreadsheet_id_2026" to "sheet_2026",
            "spreadsheet_id_2027" to "sheet_2027"
        )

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
                "getSpreadsheetIdSync" -> "sheet_2026"
                "getSpreadsheetIdForYearSync" -> {
                    val year = args!![0] as Int
                    when (year) {
                        2026 -> "sheet_2026"
                        2027 -> "sheet_2027"
                        else -> null
                    }
                }
                else -> null
            }
        } as PreferencesRepository

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val lDao = InMemoryLineageDao()

        tDao.insert(TransactionEntity(
            id = "txn_dec_orig", timestamp = decTimestamp, totalAmount = 500.0,
            merchant = "Dinner", category = "Other", account = "Cash", companions = "Bob",
            myShare = 0.0, owedToMe = 500.0, status = "Carried Fwd", syncState = SyncState.SYNCED.name,
            reviewState = ReviewState.CONFIRMED.name, dateSerial = decSerial, timeSerial = 0.5, sheetRowIndex = 4
        ))
        val janTimestamp = Instant.parse("2027-01-05T12:00:00Z").toEpochMilli()
        tDao.insert(TransactionEntity(
            id = "txn_jan_copy", timestamp = janTimestamp, totalAmount = 500.0,
            merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Bob",
            myShare = 0.0, owedToMe = 500.0, status = "Pending", syncState = SyncState.SYNCED.name,
            reviewState = ReviewState.CONFIRMED.name, dateSerial = decSerial, timeSerial = 0.5, sheetRowIndex = 4
        ))

        val repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = InMemoryInflowDao(),
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountingSyncExecutor = AccountingSyncExecutor(
                googleSheetsClient = sheets,
                googleDriveClient = GoogleDriveClient(okClient, null),
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao,
                payableDao = pDao,
                clock = { decTimestamp }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { decTimestamp }
        )

        val voidRes = repo.voidTransaction("txn_dec_orig", deleteSheetRow = false)
        assertTrue("Voiding original must succeed", voidRes is Result.Success)
        val syncRes = repo.syncPendingTransactions(userInitiated = true)
        assertTrue("Sync must succeed: $syncRes", syncRes is Result.Success)

        assertTrue("sheet_2026 must be voided", sheet2026Voided)
        assertTrue("sheet_2027 must be voided", sheet2027Voided)

        assertEquals(TransactionStatus.VOID.value, tDao.getById("txn_dec_orig")?.status)
        assertEquals(TransactionStatus.VOID.value, tDao.getById("txn_jan_copy")?.status)
    }

    @Test
    fun nextYearReadFailsNothingWrittenAndRetries() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        val decDebit = rowToDebitRow(
            tab = "Dec26", row = 4, uuid = "txn_dec_fail", desc = "Dinner",
            party = "Bob", amount = 500.0, owed = 500.0, status = "Carried Fwd", dateSerial = decSerial
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            when {
                (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    recorder.updates.add("$url")
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"responses":[],"updatedRows":1}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["txn_dec_fail"]]}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["Note"]]}""".toResponseBody(jsonMedia)).build()
                }
                else -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{}""".toResponseBody(jsonMedia)).build()
                }
            }
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, listOf(decDebit), emptyList())), isComplete = true))
                "sheet_2027" -> Result.Error(IOException("Connection failed reading 2027 snapshot"))
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(mapOf("Dec26" to 1))
                "sheet_2027" -> Result.Success(mapOf("Jan27" to 2))
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }
        }

        val preferences = mutableMapOf<String, String?>(
            "spreadsheet_id_2026" to "sheet_2026",
            "spreadsheet_id_2027" to "sheet_2027"
        )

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
                "getSpreadsheetIdSync" -> "sheet_2026"
                "getSpreadsheetIdForYearSync" -> {
                    val year = args!![0] as Int
                    if (year == 2026) "sheet_2026" else if (year == 2027) "sheet_2027" else null
                }
                else -> null
            }
        } as PreferencesRepository

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val lDao = InMemoryLineageDao()

        tDao.insert(TransactionEntity(
            id = "txn_dec_fail", timestamp = decTimestamp, totalAmount = 500.0,
            merchant = "Dinner", category = "Other", account = "Cash", companions = "Bob",
            myShare = 0.0, owedToMe = 500.0, status = "Carried Fwd", syncState = SyncState.SYNCED.name,
            reviewState = ReviewState.CONFIRMED.name, dateSerial = decSerial, timeSerial = 0.5, sheetRowIndex = 4
        ))

        val repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = InMemoryInflowDao(),
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountingSyncExecutor = AccountingSyncExecutor(
                googleSheetsClient = sheets,
                googleDriveClient = GoogleDriveClient(okClient, null),
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao,
                payableDao = pDao,
                clock = { decTimestamp }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { decTimestamp }
        )

        val voidRes = repo.voidTransaction("txn_dec_fail", deleteSheetRow = false)
        assertTrue(voidRes is Result.Success)

        val syncRes = repo.syncPendingTransactions(userInitiated = true)
        assertTrue("Sync must fail due to 2027 read error: $syncRes", syncRes is Result.Error)

        // Nothing written to sheets
        assertTrue("Nothing should be written to sheet on next year read error", recorder.updates.isEmpty())

        // Item must stay queued for retry
        assertTrue("Queue item must remain in syncQueueDao for retry", qDao.getAllPending().any { it.operationType == SyncQueueEntity.OP_VOID })
    }

    @Test
    fun twoWorkbookVoidConnectionLostBetweenWritesRetriesWithoutStuckOrHalfVoid() = runBlocking {
        val recorder = SheetRecorder()

        val decTimestamp = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val decSerial = DateSerialUtils.toDateSerial(decTimestamp)

        var sheet2026BatchCalls = 0
        var sheet2027BatchCalls = 0
        var failSheet2027 = true

        val decDebit = rowToDebitRow(
            tab = "Dec26", row = 4, uuid = "txn_dec_retry", desc = "Dinner",
            party = "Bob", amount = 500.0, owed = 500.0, status = "Carried Fwd", dateSerial = decSerial
        )
        val janCarriedDebit = rowToDebitRow(
            tab = "Jan27", row = 4, uuid = "txn_jan_retry", desc = "[Carried from Dec26] Dinner",
            party = "Bob", amount = 500.0, owed = 500.0, status = "Pending", dateSerial = decSerial
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = URLDecoder.decode(req.url.toString(), "UTF-8")
            recorder.requests.add("${req.method} $url")
            when {
                url.contains("sheet_2026") && (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    sheet2026BatchCalls++
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"responses":[],"updatedRows":1}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("sheet_2027") && (req.method == "POST" || req.method == "PUT") && url.contains("values") -> {
                    sheet2027BatchCalls++
                    if (failSheet2027) {
                        throw IOException("Connection dropped writing sheet_2027")
                    } else {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("""{"responses":[],"updatedRows":1}""".toResponseBody(jsonMedia)).build()
                    }
                }
                url.contains("/values/'Dec26'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["txn_dec_retry"]]}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'Jan27'!${SheetSchemaConstants.COL_LETTER_DEBIT_UUID}4:") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["txn_jan_retry"]]}""".toResponseBody(jsonMedia)).build()
                }
                url.contains("/values/'") -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"values":[["Note"]]}""".toResponseBody(jsonMedia)).build()
                }
                else -> {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{}""".toResponseBody(jsonMedia)).build()
                }
            }
        }

        val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val sheets = object : GoogleSheetsClient(okClient) {
            override suspend fun readLedgerSnapshot(
                spreadsheetId: String,
                predicate: ((String) -> Boolean)?
            ): Result<LedgerWorkbookSnapshot> = when (spreadsheetId) {
                "sheet_2026" -> {
                    val d = if (sheet2026BatchCalls > 0) decDebit.copy(status = "Void", description = "[Void] Dinner", owedToMe = 0.0) else decDebit
                    Result.Success(LedgerWorkbookSnapshot("sheet_2026", listOf(MonthTabSnapshot("Dec26", 1, listOf(d), emptyList())), isComplete = true))
                }
                "sheet_2027" -> {
                    val d = if (sheet2027BatchCalls > 1) janCarriedDebit.copy(status = "Void", description = "[Void] [Carried from Dec26] Dinner", owedToMe = 0.0) else janCarriedDebit
                    Result.Success(LedgerWorkbookSnapshot("sheet_2027", listOf(MonthTabSnapshot("Jan27", 2, listOf(d), emptyList())), isComplete = true))
                }
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }

            override suspend fun getSheetTabsWithIds(spreadsheetId: String): Result<Map<String, Int>> = when (spreadsheetId) {
                "sheet_2026" -> Result.Success(mapOf("Dec26" to 1))
                "sheet_2027" -> Result.Success(mapOf("Jan27" to 2))
                else -> Result.Error(IOException("Unknown sheet $spreadsheetId"))
            }
        }

        val preferences = mutableMapOf<String, String?>(
            "spreadsheet_id_2026" to "sheet_2026",
            "spreadsheet_id_2027" to "sheet_2027"
        )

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
                "getSpreadsheetIdSync" -> "sheet_2026"
                "getSpreadsheetIdForYearSync" -> {
                    val year = args!![0] as Int
                    if (year == 2026) "sheet_2026" else if (year == 2027) "sheet_2027" else null
                }
                else -> null
            }
        } as PreferencesRepository

        val tDao = InMemoryTransactionDao()
        val qDao = InMemoryQueueDao()
        val pDao = InMemoryPayableDao()
        val lDao = InMemoryLineageDao()

        tDao.insert(TransactionEntity(
            id = "txn_dec_retry", timestamp = decTimestamp, totalAmount = 500.0,
            merchant = "Dinner", category = "Other", account = "Cash", companions = "Bob",
            myShare = 0.0, owedToMe = 500.0, status = "Carried Fwd", syncState = SyncState.SYNCED.name,
            reviewState = ReviewState.CONFIRMED.name, dateSerial = decSerial, timeSerial = 0.5, sheetRowIndex = 4
        ))
        val janTimestamp = Instant.parse("2027-01-05T12:00:00Z").toEpochMilli()
        tDao.insert(TransactionEntity(
            id = "txn_jan_retry", timestamp = janTimestamp, totalAmount = 500.0,
            merchant = "[Carried from Dec26] Dinner", category = "Other", account = "Cash", companions = "Bob",
            myShare = 0.0, owedToMe = 500.0, status = "Pending", syncState = SyncState.SYNCED.name,
            reviewState = ReviewState.CONFIRMED.name, dateSerial = decSerial, timeSerial = 0.5, sheetRowIndex = 4
        ))

        val repo = TransactionRepositoryImpl(
            transactionDao = tDao,
            syncQueueDao = qDao,
            payableDao = pDao,
            inflowDao = InMemoryInflowDao(),
            lineageDao = lDao,
            googleSheetsClient = sheets,
            preferencesRepository = prefs,
            accountingSyncExecutor = AccountingSyncExecutor(
                googleSheetsClient = sheets,
                googleDriveClient = GoogleDriveClient(okClient, null),
                syncQueueDao = qDao,
                lineageDao = lDao,
                transactionDao = tDao,
                payableDao = pDao,
                clock = { decTimestamp }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { decTimestamp }
        )

        val voidRes = repo.voidTransaction("txn_dec_retry", deleteSheetRow = false)
        assertTrue(voidRes is Result.Success)

        // Attempt 1: sheet_2026 succeeds, sheet_2027 fails
        val syncRes1 = repo.syncPendingTransactions(userInitiated = true)
        assertTrue("Attempt 1 must fail due to sheet_2027 connection lost: $syncRes1", syncRes1 is Result.Error)
        assertEquals(1, sheet2026BatchCalls)
        assertEquals(1, sheet2027BatchCalls)

        // Attempt 2 (retry): network restored on sheet_2027
        failSheet2027 = false
        val syncRes2 = repo.syncPendingTransactions(userInitiated = true)
        assertTrue("Attempt 2 retry must succeed: $syncRes2", syncRes2 is Result.Success)

        // sheet_2026 must NOT be written to again! Exactly 1 total write!
        assertEquals("sheet_2026 must not have duplicate writes", 1, sheet2026BatchCalls)
        assertEquals("sheet_2027 must be written on retry", 2, sheet2027BatchCalls)

        // Local Room DB updated
        assertEquals(TransactionStatus.VOID.value, tDao.getById("txn_dec_retry")?.status)
        assertEquals(TransactionStatus.VOID.value, tDao.getById("txn_jan_retry")?.status)
    }
}
